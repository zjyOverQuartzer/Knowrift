<script setup lang="ts">
import Glyph from './Glyph.vue'
import MarkdownReader from './MarkdownReader.vue'
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { paid, practice, taskActive, taskStatus, type Action, type PreparationProgress, type PreparationTask } from './bridge/practice'
import { summaryOutputMessage } from './bridge/materials'
import { readModelSettings } from './bridge/model-settings'
import { explainPracticeError, PracticeError } from './practice-error'

const props = defineProps<{ projectId: string; scopeRef: string; review: boolean; initialIndex?: number; initialRetest?: boolean; task?: PreparationTask }>()
const emit = defineEmits<{ exit: []; insights: []; task: [PreparationTask]; tasks: [] }>()
const verdict = { SUPPORTED: '回答正确', INCORRECT: '回答有误', INCOMPLETE: '还需补充', UNCERTAIN: '暂时无法判断' }
type Practice = {
  code?: string
  reviewDraft?: { status: keyof typeof verdict; detail: string; reason: string; token: string }
  reassessment?: { status: keyof typeof verdict; detail: string; reason: string }
  retestQuestion?: { prompt: string }
  retestResult?: { status: keyof typeof verdict; detail: string; answer: string }
  index: number
  total: number
  draft?: string
  pending: number
  pendingRetest: number
  complete: boolean
  follow?: { prompt: string }
  correction?: { answer: string; status: keyof typeof verdict; detail: string }
  summary?: { markdown: string }
  outputStatus?: string
  hasNext?: boolean
  digest: string
  source: string
  remaining: number
  budgetLimit?: number
  questionHold?: number
  semantic?: boolean
  noQuestions?: boolean
  preparation?: PreparationProgress
  filteredQuestion?: boolean
  question?: { title: string; prompt: string; answerBasis?: boolean; evidence?: { quote: string } }
  result?: { answer: string; status: keyof typeof verdict; detail: string }
}
const view = ref<Practice>()
const busy = ref(false)
const preparing = computed(() => !props.review && taskActive(props.task))
const answer = ref('')
const markdown = ref('')
const objection = ref('')
const retestAnswer = ref('')
const saved = ref(false)
const message = ref('')
const modelErrors: Record<string,string> = {
  MODEL_AUTH_REJECTED: 'DeepSeek 拒绝鉴权，请核对当前 API Key 和权限。',
  MODEL_BALANCE_INSUFFICIENT: 'DeepSeek 返回账户余额不足。已停止本次请求。',
  MODEL_REQUEST_REJECTED: 'DeepSeek 拒绝了请求，请核对当前模型和 API 配置。',
  MODEL_RATE_LIMITED: 'DeepSeek 限制了本次请求。请稍后手动重试。',
  MODEL_TIMEOUT: '等待 DeepSeek 响应超时，可能已计费。系统不会自动重发。',
  MODEL_CONNECTION_FAILED: '无法连接 DeepSeek，请检查网络。系统不会自动重发。',
  MODEL_RESPONSE_INVALID: 'DeepSeek 响应未通过格式或用量校验，可能已计费。系统不会自动重发。',
  PRACTICE_FAILED: '模型练习结果未能应用。请核对本地记录，系统不会自动重发。',
}
const panel = ref<HTMLElement>()
const retestSection = ref<HTMLElement>()
const preparation = computed(() => {
  const current = view.value?.preparation
  return !current || view.value?.question ? undefined : preparing.value ? props.task?.progress ?? current : current
})
const taskError = computed(() => {
  const error = props.review ? undefined : props.task?.error
  return error ? explainPracticeError(new PracticeError(error.code,error.diagnostic), '后台提取失败。') : ''
})
const preparationStatus = computed(() => {
  const p = preparation.value
  if (!p) return ''
  if (p.complete) return view.value?.noQuestions ? '提取完成，未找到可检验的考点' : '考点提取完成'
  if (props.task?.state === 'queued' || props.task?.state === 'pausing') return taskStatus[props.task.state]
  if (props.task?.state === 'paused') return '已暂停，进度已保存'
  if (message.value || taskError.value) return '提取已停止，已保存进度可继续'
  if (!preparing.value) return p.contextsDone || p.passagesDone ? '已保存提取进度' : '等待确认提取'
  return p.contextsDone < p.contextsTotal
    ? `正在理解文档 · 第 ${p.contextsDone + 1} / ${p.contextsTotal} 节`
    : `正在提取考点 · 第 ${p.passagesDone + 1} / ${p.passagesTotal} 段`
})
const actionBar = computed(() => {
  const current = view.value
  if (!current || props.review) return undefined
  if (current.noQuestions) return undefined
  if (current.retestQuestion && !current.retestResult) return { kind:'retest-answer' as const, label:'确认提交复测', disabled:!retestAnswer.value.trim() || current.remaining < 50000 }
  if (!current.question) {
    const p = current.preparation
    const label = p?.complete ? (current.index === 0 ? '确认出题并开始答题' : '确认生成本题')
      : p ? (p.contextsDone || p.passagesDone ? '继续提取全部考点' : '确认提取全部考点')
      : '确认发送原文并出题'
    return { kind:p && !p.complete ? 'preparation-start' as const : 'question' as const, label, disabled:current.remaining < (current.questionHold ?? 100000) }
  }
  if (!current.result) return { kind:'evaluate' as const, label:current.question.answerBasis === false ? '保存本题作答' : '确认发送回答并评价', disabled:!answer.value.trim() || (current.question.answerBasis !== false && current.remaining < 50000) }
  if (current.follow && !current.correction) return { kind:'correct' as const, label:'确认发送补答并评价', disabled:!answer.value.trim() || current.remaining < 50000 }
  return undefined
})
onMounted(() => void run(props.review ? 'review' : 'preview', props.initialIndex ?? (props.review ? 0 : -1)))
watch(() => props.task?.state, (state, previous) => {
  if (!props.review && (previous === 'queued' || previous === 'running' || previous === 'pausing') && !preparing.value && state) {
    void run('preview', -1)
    emit('insights')
  }
})
async function run(action: Action, index = view.value?.index ?? -1) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  try {
    let version = 0
    if (paid(action)) {
      const c = await readModelSettings()
      if (c.provider?.toLowerCase() !== 'deepseek' || c.model !== 'deepseek-flash' ||
          c.endpoint !== 'https://api.deepseek.com' || !c.keyConfigured || c.credentialProblem) throw 'PRACTICE_PROFILE_UNAVAILABLE'
      version = c.configVersion
    }
    if (action === 'preparation-start') {
      const { task } = await practice<{ task: PreparationTask }>(props.projectId, props.scopeRef, action, 0, version)
      emit('task', task)
      return
    }
    const data = await practice<Practice>(props.projectId, props.scopeRef, action, index, version,
      view.value?.digest, action === 'save-review' || action === 'rollback-review' ? view.value?.reviewDraft?.token ?? '' : action === 'edit' ? markdown.value : action === 'reassess' ? objection.value
        : action === 'retest-answer' ? retestAnswer.value : ['evaluate','draft','correct'].includes(action) ? answer.value : '')
    view.value = data
    if (action !== 'preview' && action !== 'review') emit('insights')
    saved.value = action === 'edit'
    markdown.value = data.summary?.markdown ?? ''
    answer.value = data.draft ?? ''
    objection.value = ''
    retestAnswer.value = ''
    if (action === 'draft') emit('exit')
  } catch (e) {
    message.value = ['STALE_CONFIG', 'PRACTICE_PROFILE_UNAVAILABLE'].includes(String(e)) ? '请在模型设置中将已配置密钥的 DeepSeek Flash 设为当前，然后重试。'
      : String(e) === 'BUDGET_EXHAUSTED' ? '剩余预算不足，已停止新请求。已完成的答案保留，剩余题目可在预算补充后继续。'
      : explainPracticeError(e, modelErrors[String(e)] ?? (
        action === 'preview' ? '请确认范围内的资料均已完整导入。'
      : action === 'review' ? '无法读取本题记录。'
      : action === 'draft' ? '草稿未能保存，请保留当前回答。'
      : action === 'edit' ? '总结保存失败，请保留编辑内容后重试。'
      : '未能确认结果，可能已计费。请先重新读取记录，系统不会自动重发。'))
    if (paid(action) && (String(e) in modelErrors || String(e) === 'BUDGET_EXHAUSTED')) {
      try { view.value = await practice<Practice>(props.projectId, props.scopeRef, 'preview', action === 'preparation-start' ? -1 : index) }
      catch (refreshError) { message.value += explainPracticeError(refreshError, '重新读取进度失败，页面仍显示上次读取的记录。') }
    }
  } finally {
    busy.value = false
    await nextTick()
    if (action === 'preview' || action === 'review') {
      if (props.initialRetest && retestSection.value) retestSection.value.focus()
      else panel.value?.querySelector('.practice-scroll')?.scrollTo({ top: 0 })
    }
  }
}
</script>

<template>
  <section ref="panel" class="live-practice practice-page" aria-label="DeepSeek 日常检验">
    <header class="question-toolbar">
      <div class="question-heading"><span class="question-logo"><Glyph name="book" /></span>
        <div><h2>{{ review ? '只读回看' : '日常检验' }}</h2><small>DeepSeek Flash</small></div>
      </div>
      <div v-if="preparation && !preparation.complete" class="question-progress"><strong>考点准备</strong></div>
      <div v-else-if="view && !view.noQuestions" class="question-progress">
        <strong>第 {{ view.index+1 }} / {{ view.total }} 题</strong>
        <progress :max="view.total" :value="view.index + (view.result ? 1 : 0)" aria-label="已完成题数" />
      </div>
    </header>
    <div class="practice-scroll">
    <p v-if="message || (preparation && taskError)" class="feedback failed" role="alert">{{ message || taskError }}</p>
    <div v-if="view" class="question-card">
      <p v-if="!review" class="notice">
        <template v-if="view.budgetLimit === 0">本机模型预算不限额，实际费用由 DeepSeek 计费。</template>
        <template v-else>本机预算上限 {{ ((view.budgetLimit ?? 5000000) / 1e6).toFixed(2) }} 元，剩余 {{ (view.remaining / 1e6).toFixed(2) }} 元。</template>
      </p>
      <p v-if="!review && view.remaining < (view.question?.answerBasis === false && !view.result ? 0 : view.question ? 50000 : view.questionHold ?? 100000) && !view.complete" class="notice" role="status">
        剩余预算不足，已暂停新的模型请求。已完成的作答和已提取的知识点仍保留，可从这里继续。
      </p>
      <section v-if="!review && preparation" class="preparation-panel" aria-label="考点提取进度">
        <h3 role="status">{{ preparationStatus }}</h3>
        <label>文档理解 · {{ preparation.contextsDone }} / {{ preparation.contextsTotal }} 节
          <progress :max="preparation.contextsTotal" :value="preparation.contextsDone" />
        </label>
        <label>正文提取 · {{ preparation.passagesDone }} / {{ preparation.passagesTotal }} 段
          <progress :max="preparation.passagesTotal" :value="preparation.passagesDone" />
        </label>
        <p>已提取 {{ preparation.points }} 个考点<span v-if="!preparation.complete">，全部提取后开始出题</span>。</p>
        <p v-if="preparing" class="notice">可以离开此页，应用开启时任务会继续。可在顶部「后台任务」查看进度或暂停。</p>
        <p v-if="!preparation.complete && !preparing" class="notice">确认后会自动分批将当前范围内的资料片段发送至 api.deepseek.com。每次模型请求预留 0.05 元，每批完成后保存进度。</p>
        <p v-if="!preparation.complete && !preparing && preparation.requestsRemaining * 50000 > view.remaining" class="notice">完成提取预计还需预留 {{ (preparation.requestsRemaining * 0.05).toFixed(2) }} 元。本机预算不足时会暂停，已保存进度会保留。</p>
        <p v-if="preparation.complete && !view.noQuestions" class="notice">确认出题后，将本题的考点和资料依据发送至 api.deepseek.com，每次模型请求预留 0.05 元。</p>
      </section>
      <template v-if="!preparation && (review || !view.retestQuestion || view.retestResult)">
      <details v-if="view.source" :key="view.index" :open="!view.question || review">
        <summary>本题资料原文</summary>
        <MarkdownReader :text="view.source" />
        <template v-if="view.question?.evidence?.quote && view.question.evidence.quote !== view.source">
          <strong>本题引用</strong>
          <MarkdownReader :text="view.question.evidence.quote" />
        </template>
      </details>
      <p v-if="view.filteredQuestion" class="notice" role="status">已跳过一条未通过检查的题目。</p>
      <p v-if="view.noQuestions" class="notice" role="status">所选资料中没有找到可用于出题的考点。</p>
      <template v-else-if="!view.question && !review">
        <template v-if="!view.semantic">
        <p>先从本段资料提取全部知识点，再逐点出题。提取和每道题分别预留 0.05 元。题目数量由资料决定，预算不足时保留待续项。</p>
        </template>
      </template>
      <template v-else-if="view.question">
        <span class="question-tag">{{ view.question.title }}</span>
        <h3 class="question-stem">{{ view.question.prompt }}</h3>
        <p v-if="view.question.answerBasis === false" class="notice">资料未提供答案依据。可保存作答，系统不会发送回答或判对错。</p>
        <template v-if="view.result">
          <strong>你的回答</strong>
          <pre>{{ view.result.answer }}</pre>
          <h4>首答原判 · {{ verdict[view.result.status] }}</h4>
          <p>{{ view.result.detail }}</p>
          <section v-if="view.question.answerBasis !== false && (!review || view.reassessment)" class="evaluation-review" aria-label="评价复核">
            <template v-if="view.reassessment">
              <h4>已采用复核 · {{ verdict[view.reassessment.status] }}</h4>
              <p>{{ view.reassessment.detail }}</p>
              <p>复核理由 · {{ view.reassessment.reason }}</p>
            </template>
            <template v-else-if="view.reviewDraft && !review">
              <h4>复核草稿 · {{ verdict[view.reviewDraft.status] }}</h4>
              <p>{{ view.reviewDraft.detail }}</p>
              <button :disabled="busy" @click="run('save-review')">保存并采用复核</button>
              <button class="secondary" :disabled="busy" @click="run('rollback-review')">放弃草稿并保留首判</button>
            </template>
            <details v-else-if="!review">
              <summary>对评价有异议</summary>
              <label>复核理由<textarea v-model="objection" aria-label="复核理由" rows="2" maxlength="300" :disabled="busy"></textarea></label>
              <p class="notice">向 DeepSeek 发送本题原文、题目、首答和复核理由，预留 0.05 元。</p>
              <button :disabled="busy || !objection.trim() || view.remaining < 50000" @click="run('reassess')">确认申请评价复核</button>
            </details>
          </section>
          <details v-if="!review && view.question.answerBasis !== false && !view.retestQuestion && (initialRetest || (view.pending < 0 && view.pendingRetest < 0))"
                   ref="retestSection" tabindex="-1" :open="initialRetest">
            <summary>主动复测</summary>
            <p class="notice">向 DeepSeek 发送原文、知识点和原题，换一道题检验同一知识点，预留 0.05 元。</p>
            <p v-if="view.pending >= 0 || view.pendingRetest >= 0" class="notice">请先完成当前范围中待提交的题目或复测。</p>
            <button :disabled="busy || view.remaining < 50000 || view.pending >= 0 || view.pendingRetest >= 0" @click="run('retest-question')">确认开始复测</button>
          </details>
          <section v-if="view.follow" class="prior-turns practice-detail" aria-label="本题追问">
            <h4>针对性追问</h4>
            <p>{{ view.follow.prompt }}</p>
            <template v-if="view.correction">
              <strong>你的补答</strong>
              <pre>{{ view.correction.answer }}</pre>
              <h4>补答评价 · {{ verdict[view.correction.status] }}</h4>
              <p>{{ view.correction.detail }}</p>
            </template>
            <p v-else-if="review">尚未提交补答。</p>
            <template v-else>
              <label>你的补答<textarea v-model="answer" aria-label="纠错补答" rows="3" maxlength="300" :disabled="busy"></textarea></label>
              <p class="notice">将本段原文、知识点、追问和补答发至 api.deepseek.com，预留 0.05 元。首答记录不变。</p>
            </template>
          </section>
          <template v-else-if="!review && view.question.answerBasis !== false && !view.summary && view.result.status !== 'SUPPORTED' && view.pending < 0">
            <p class="notice">可将本段原文、原题、首答及判定发送至 api.deepseek.com，生成一次追问，预留 0.05 元。</p>
            <button :disabled="busy || view.remaining < 50000" @click="run('follow')">确认发送并追问</button>
          </template>
          <template v-if="!review && view.pending < 0">
            <p>{{ view.index+1 === view.total ? '本次检验已完成。' : '本题已保存，可从历史记录继续。' }}</p>
            <div class="project-actions">
              <button v-if="view.index > 0" class="secondary" :disabled="busy || (view.summary && markdown !== view.summary.markdown)" @click="run('preview',view.index-1)">上一题</button>
              <button v-if="view.index+1 < view.total" :disabled="busy" @click="run('preview',view.index+1)">下一题</button>
            </div>
          </template>
          <template v-if="view.index+1 === view.total">
            <section v-if="view.summary" class="summary-editor">
              <h4>学习总结 · Markdown</h4>
              <small>总结记录生成时的判定，当前判定见评价记录。</small>
              <p v-if="summaryOutputMessage(view.outputStatus)" class="notice" role="status">{{ summaryOutputMessage(view.outputStatus) }}</p>
              <pre v-if="review">{{ view.summary.markdown }}</pre>
              <template v-else>
                <textarea v-model="markdown" aria-label="学习总结" :disabled="busy" rows="9" maxlength="800" @input="saved=false"></textarea>
                <button :disabled="busy || !markdown.trim() || markdown === view.summary.markdown" @click="run('edit')">保存本地总结</button>
                <small role="status">{{ saved ? '总结已保存到本机。' : '编辑内容只保存在本机。请保存后再离开。' }}</small>
              </template>
            </section>
            <template v-else-if="!review && view.complete && view.pending < 0">
              <p class="notice">向 api.deepseek.com 发送全部知识点名称和首答、补答判定，预留 0.05 元。生成后本轮不再追加追问。</p>
              <button :disabled="busy || view.remaining < 50000" @click="run('summary')">确认生成学习总结</button>
            </template>
          </template>
        </template>
        <p v-else-if="review">本题尚未提交。</p>
        <template v-else>
          <label>你的回答
            <textarea v-model="answer" rows="6" maxlength="300" :disabled="busy" aria-label="练习回答" placeholder="在这里输入你的回答…"></textarea>
          </label>
          <p class="notice">{{ answer.length }}/300 · {{ view.question.answerBasis === false ? '作答仅保存在本机。' : '将原文、知识点、问题和回答发送至 api.deepseek.com 评价，预留 0.05 元。' }}也可保存草稿后退出。</p>
        </template>
      </template>
      </template>
      <section v-if="view.retestQuestion" ref="retestSection" tabindex="-1" class="retest-panel" aria-label="主动复测">
        <h4>主动复测</h4>
        <p>{{ view.retestQuestion.prompt }}</p>
        <template v-if="view.retestResult">
          <pre>{{ view.retestResult.answer }}</pre>
          <h4>复测评价 · {{ verdict[view.retestResult.status] }}</h4>
          <p>{{ view.retestResult.detail }}</p>
        </template>
        <p v-else-if="review">复测尚未提交。</p>
        <template v-else>
          <label>复测回答<textarea v-model="retestAnswer" aria-label="复测回答" rows="3" maxlength="300" :disabled="busy"></textarea></label>
          <p class="notice">向 DeepSeek 发送原文、知识点、复测题与回答，预留 0.05 元。</p>
        </template>
      </section>
    </div>
    <p v-if="!view && busy" role="status">正在读取本题…</p>
    </div>
    <div class="practice-actions">
      <p v-if="busy" role="status">正在处理，请稍候…</p>
      <p v-else>{{ review ? '历史记录 · 只读' : '仅在确认发送后调用模型' }}</p>
      <div class="project-actions">
      <button v-if="preparing" type="button" class="secondary" @click="emit('tasks')">查看后台任务</button>
      <template v-if="review && view">
        <button class="secondary" :disabled="busy || !view.index" @click="run('review',view.index-1)">上一题</button>
        <button class="secondary" :disabled="busy || !view.hasNext" @click="run('review',view.index+1)">下一题</button>
      </template>
      <button v-if="!review && view?.question" class="secondary" :disabled="busy" @click="run('draft')">保存并退出</button>
      <button v-else class="secondary" :disabled="busy || (view?.summary && markdown !== view.summary.markdown)" @click="emit('exit')">{{ !review && view?.result && view.index+1 < view.total ? '保存并退出' : '返回历史记录' }}</button>
      <button v-if="actionBar && !preparing" type="button" :disabled="busy || actionBar.disabled" @click="run(actionBar.kind)">{{ actionBar.label }}</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.live-practice { overflow-wrap: anywhere; line-height: 1.65; }
.evaluation-review, .retest-panel { margin: 14px 0; padding: 14px 16px; border: 1px solid var(--line); border-radius: 10px; background: var(--soft); }
.preparation-panel { display: grid; gap: 10px; margin: 16px 0; padding: 16px 20px; border: 1px solid var(--line); border-radius: 10px; background: var(--soft); }
.preparation-panel h3, .preparation-panel p { margin: 0; }
.preparation-panel label { display: grid; gap: 4px; }
.preparation-panel progress { width: 100%; }
.live-practice details { margin: 8px 0 14px; }
h3, h4 { margin: 6px 0; color: var(--blue); }
summary { cursor: pointer; color: var(--blue); }
.project-actions { margin-top: 14px; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; font: inherit; color: var(--ink); background: var(--control); border: 1px solid var(--line); padding: 12px; border-radius: 8px; }
textarea { display: block; width: 100%; margin: 6px 0; resize: vertical; font: inherit; padding: 10px; border: 1px solid #bdc9e1; border-radius: 8px; }
</style>
