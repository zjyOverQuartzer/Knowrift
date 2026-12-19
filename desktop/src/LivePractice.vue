<script setup lang="ts">
import Glyph from './Glyph.vue'
import { computed, nextTick, onMounted, ref } from 'vue'
import { paid, practice, type Action } from './bridge/practice'
import { readModelSettings } from './bridge/model-settings'

const props = defineProps<{ projectId: string; scopeRef: string; review: boolean; initialIndex?: number; initialRetest?: boolean }>()
const emit = defineEmits<{ exit: []; insights: [] }>()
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
  hasNext?: boolean
  digest: string
  source: string
  remaining: number
  questionHold?: number
  question?: { title: string; prompt: string }
  result?: { answer: string; status: keyof typeof verdict; detail: string }
}
const view = ref<Practice>()
const busy = ref(false)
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
const actionBar = computed(() => {
  const current = view.value
  if (!current || props.review) return undefined
  if (current.retestQuestion && !current.retestResult) return { kind:'retest-answer' as const, label:'确认提交复测', disabled:!retestAnswer.value.trim() || current.remaining < 50000 }
  if (!current.question) return { kind:'question' as const, label:'确认发送原文并出题', disabled:current.remaining < (current.questionHold ?? 100000) }
  if (!current.result) return { kind:'evaluate' as const, label:'确认发送回答并评价', disabled:!answer.value.trim() || current.remaining < 50000 }
  if (current.follow && !current.correction) return { kind:'correct' as const, label:'确认发送补答并评价', disabled:!answer.value.trim() || current.remaining < 50000 }
  return undefined
})
onMounted(() => void run(props.review ? 'review' : 'preview', props.initialIndex ?? (props.review ? 0 : -1)))
async function run(action: Action, index = view.value?.index ?? -1) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  try {
    let version = 0
    if (paid(action)) {
      const c = await readModelSettings()
      if (c.provider !== 'DeepSeek' || c.model !== 'deepseek-flash' ||
          c.endpoint !== 'https://api.deepseek.com' || !c.keyConfigured || c.credentialProblem) throw 'PRACTICE_PROFILE_UNAVAILABLE'
      version = c.configVersion
    }
    const data = await practice<Practice>(props.projectId, props.scopeRef, action, index, version,
      view.value?.digest, action === 'save-review' || action === 'rollback-review' ? view.value?.reviewDraft?.token ?? '' : action === 'edit' ? markdown.value : action === 'reassess' ? objection.value
        : action === 'retest-answer' ? retestAnswer.value : ['evaluate','draft','correct'].includes(action) ? answer.value : '')
    if (data.code) {
      message.value = data.code === 'BUDGET_EXHAUSTED'
        ? '预算预留已用完，本机已保存的知识点和作答仍可继续查看。补充预算前不会继续调用模型。'
        : '本步没有完成，请重新读取历史确认是否已保存，再继续。'
      if (['BUDGET_EXHAUSTED','PRACTICE_FAILED'].includes(data.code)) {
        view.value = await practice<Practice>(props.projectId, props.scopeRef, 'preview', index)
      }
      return
    }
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
      : modelErrors[String(e)] ?? (
        action === 'preview' ? '请确认范围内的资料均已完整导入。系统会将长片段切分后逐段出题，题目数量按资料确定。'
      : action === 'review' ? '无法读取本题记录。'
      : action === 'draft' ? '草稿未能保存，请保留当前回答。'
      : action === 'edit' ? '总结保存失败，请保留编辑内容后重试。'
      : '未能确认结果，可能已计费。请先重新读取记录，系统不会自动重发。')
    if (paid(action) && (String(e) in modelErrors || String(e) === 'BUDGET_EXHAUSTED')) {
      view.value = await practice<Practice>(props.projectId, props.scopeRef, 'preview', index).catch(() => view.value)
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
      <div v-if="view" class="question-progress">
        <strong>第 {{ view.index+1 }} / {{ view.total }} 题</strong>
        <progress :max="view.total" :value="view.index + (view.result ? 1 : 0)" aria-label="已完成题数" />
      </div>
    </header>
    <div class="practice-scroll">
    <p v-if="message" class="feedback failed" role="alert">{{ message }}</p>
    <div v-if="view" class="question-card">
      <p v-if="!review" class="notice">本机联调预算共 5 元，扣除预留后剩余 {{ (view.remaining / 1e6).toFixed(2) }} 元。</p>
      <p v-if="!review && view.remaining < (view.question ? 50000 : view.questionHold ?? 100000) && !view.complete" class="notice" role="status">
        剩余预算不足，已暂停新的模型请求。已完成的作答和已提取的知识点仍保留，可从这里继续。
      </p>
      <template v-if="review || !view.retestQuestion || view.retestResult">
      <details v-if="view.source" :key="view.index" :open="!view.question || review">
        <summary>本题资料原文</summary>
        <pre>{{ view.source }}</pre>
      </details>
      <template v-if="!view.question && !review">
        <p>先从本段资料提取全部知识点，再逐点出题。提取和每道题分别预留 0.05 元。题目数量由资料决定，预算不足时保留待续项。</p>
      </template>
      <template v-else-if="view.question">
        <span class="question-tag">{{ view.question.title }}</span>
        <h3 class="question-stem">{{ view.question.prompt }}</h3>
        <template v-if="view.result">
          <strong>你的回答</strong>
          <pre>{{ view.result.answer }}</pre>
          <h4>首答原判 · {{ verdict[view.result.status] }}</h4>
          <p>{{ view.result.detail }}</p>
          <section class="evaluation-review" aria-label="评价复核">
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
          <details v-if="!review && !view.retestQuestion && (initialRetest || (view.pending < 0 && view.pendingRetest < 0))"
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
          <template v-else-if="!review && !view.summary && view.result.status !== 'SUPPORTED' && view.pending < 0">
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
          <p class="notice">{{ answer.length }}/300 · 将原文、知识点、问题和回答发送至 api.deepseek.com 评价，预留 0.05 元。也可保存草稿后退出。</p>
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
      <template v-if="review && view">
        <button class="secondary" :disabled="busy || !view.index" @click="run('review',view.index-1)">上一题</button>
        <button class="secondary" :disabled="busy || !view.hasNext" @click="run('review',view.index+1)">下一题</button>
      </template>
      <button v-if="!review && view?.question" class="secondary" :disabled="busy" @click="run('draft')">保存并退出</button>
      <button v-else class="secondary" :disabled="busy || (view?.summary && markdown !== view.summary.markdown)" @click="emit('exit')">{{ !review && view?.result && view.index+1 < view.total ? '保存并退出' : '返回历史记录' }}</button>
      <button v-if="actionBar" type="button" :disabled="busy || actionBar.disabled" @click="run(actionBar.kind)">{{ actionBar.label }}</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.live-practice { overflow-wrap: anywhere; line-height: 1.65; }
.evaluation-review, .retest-panel { margin: 14px 0; padding: 14px 16px; border: 1px solid #cadbea; border-radius: 10px; background: #f5f9fd; }
.live-practice details { margin: 8px 0 14px; }
h3, h4 { margin: 6px 0; color: #183a72; }
summary { cursor: pointer; color: var(--blue); }
.project-actions { margin-top: 14px; }
pre { white-space: pre-wrap; font: inherit; background: white; padding: 12px; border-radius: 8px; }
textarea { display: block; width: 100%; margin: 6px 0; resize: vertical; font: inherit; padding: 10px; border: 1px solid #bdc9e1; border-radius: 8px; }
</style>
