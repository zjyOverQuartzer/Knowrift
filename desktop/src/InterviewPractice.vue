<script setup lang="ts">
import { onMounted, ref, nextTick } from 'vue'
import { readModelSettings } from './bridge/model-settings'
import { paid, practice, type InterviewAction } from './bridge/practice'
import Glyph from './Glyph.vue'
import MarkdownReader from './MarkdownReader.vue'
import { explainPracticeError } from './practice-error'

type Turn = { number: number; followUp: boolean; prompt: string; answer: string; feedback: string; suggestion: string }
type Round = { scene: string; position: number; draft: string; follow: string } & (
  { finished: false; count: number; prompt: string; previous: string } |
  { finished: true; turns: Turn[]; questions: { prompt: string; source: string }[] }
)
const props = defineProps<{ projectId: string; scopeRef: string; roundId?: string }>()
const emit = defineEmits<{ exit: [returnToProject: boolean] }>()
const id = props.roundId || crypto.randomUUID()
const scene = ref('技术面试')
const answer = ref('')
const round = ref<Round>()
const busy = ref(false)
const message = ref('')
const content = ref<HTMLElement>()
const ending = ref(false)
const errors: Record<string,string> = {
  INTERVIEW_NO_SOURCE: '资料中未找到可出题的正文，请补充资料再试。',
  STALE_CONFIG: '请在模型设置中配置并启用 DeepSeek Flash。',
  MODEL_BALANCE_INSUFFICIENT: '模型余额不足，请检查账户。',
  MODEL_AUTH_REJECTED: '模型密钥未通过验证，请检查模型设置。',
  BUDGET_EXHAUSTED: '本机模型预算不足，可以保存退出或结束面试。',
  MODEL_TIMEOUT: '模型请求超时，回答仍在此处。可保存后从历史记录继续。',
}
async function run(action: InterviewAction) {
  if (busy.value || round.value?.finished) return
  busy.value = true
  message.value = ''
  try {
    let version = 0
    if (paid(action)) {
      const config = await readModelSettings()
      if (config.provider?.toLowerCase() !== 'deepseek' || config.model !== 'deepseek-flash' ||
          config.endpoint !== 'https://api.deepseek.com' || !config.keyConfigured || config.credentialProblem) throw 'STALE_CONFIG'
      version = config.configVersion
    }
    const result = await practice<{ round: Round }>(props.projectId, props.scopeRef, action, round.value?.count ?? 0,
      version, id, action === 'interview-start' ? scene.value.trim() : answer.value)
    if (action === 'interview-save') return emit('exit', false)
    round.value = result.round
    answer.value = result.round.draft
    ending.value = false
    await nextTick()
    content.value?.scrollTo({ top: 0 })
  } catch (e) {
    message.value = explainPracticeError(e, errors[String(e)] ?? '操作未完成，请核对历史记录后重试。系统不会自动重发。')
  } finally { busy.value = false }
}
onMounted(() => { if (props.roundId) void run('interview-read') })
</script>

<template>
  <section class="practice-page interview" aria-label="面试模拟">
    <header class="question-toolbar">
      <div class="question-heading"><span class="question-logo"><Glyph name="book" /></span>
        <div><h2>{{ round?.finished ? '面试复盘' : '面试模拟' }}</h2><small>{{ round?.scene ?? 'DeepSeek Flash · 文字面试' }}</small></div>
      </div>
      <strong v-if="round && !round.finished">第 {{ round.position + 1 }} / 3 题{{ round.follow ? ' · 追问' : '' }}</strong>
    </header>
    <div class="practice-scroll" ref="content">
      <template v-if="!round && !roundId">
        <h3>你想模拟什么场景？</h3>
        <label>岗位、场景与考察重点
          <input v-model="scene" maxlength="100" :disabled="busy" placeholder="例如 Java 后端实习，重点考察数据库连接池" />
        </label>
        <p>根据已保存的资料范围单独出 3 道主问题。面试官会根据回答决定是否追问，每题最多追问 1 次。</p>
        <p>每轮独立保存，结束后查看逐题点评、改进建议与资料依据。</p>
        <p class="notice">确认后将场景和选取的资料片段（可能含图片识别文字）发送至 api.deepseek.com。图片文件留在本机。出题和每次提交各预留 0.05 元。</p>
      </template>
      <template v-else-if="round && !round.finished">
        <p v-if="round.follow" class="notice">上次回答 · {{ round.previous }}</p>
        <h3 class="question-stem">{{ round.prompt }}</h3>
        <label>你的回答<textarea v-model="answer" rows="6" maxlength="500" :disabled="busy || ending" placeholder="请用自己的话回答…"></textarea></label>
        <p class="notice">{{ answer.length }}/500 · 确认提交后将场景、相关资料和本题问答发送至 api.deepseek.com，预留 0.05 元。</p>
        <p v-if="ending" role="status">结束后不能继续本轮。未提交内容仅保留为草稿，不参与点评。</p>
      </template>
      <template v-else-if="round?.finished">
        <h3>已作答 {{ round.turns.filter(t => !t.followUp).length }} 道主问题，{{ round.turns.filter(t => t.followUp).length }} 次追问</h3>
        <p class="notice">{{ round.turns.length ? '以下点评由模型根据本轮实际问答生成，供复盘参考。' : '本轮未提交回答，没有可评价的内容。' }}</p>
        <article v-for="(turn, i) in round.turns" :key="i">
          <h3>第 {{ turn.number }} 题{{ turn.followUp ? '追问' : '' }} · {{ turn.prompt }}</h3>
          <p><strong>你的回答</strong> {{ turn.answer }}</p>
          <p><strong>面试点评</strong> {{ turn.feedback }}</p>
          <p><strong>改进建议</strong> {{ turn.suggestion }}</p>
          <details><summary>查看出题依据</summary><MarkdownReader :text="round.questions[turn.number-1].source" /></details>
        </article>
        <article v-if="round.draft"><h3>未提交草稿 · {{ round.follow || round.questions[round.position]?.prompt }}</h3><p>{{ round.draft }}</p></article>
      </template>
    </div>
    <p v-if="message" role="alert" class="feedback failed">{{ message }}</p>
    <div class="practice-actions">
      <span role="status">{{ busy ? '正在处理…' : round?.finished ? '已保存至面试历史' : '仅确认发送时调用模型' }}</span>
      <div class="project-actions">
        <template v-if="round && !round.finished">
          <template v-if="ending">
            <button class="secondary" :disabled="busy" @click="ending=false">继续作答</button>
            <button :disabled="busy" @click="run('interview-end')">确认结束并复盘</button>
          </template>
          <template v-else>
            <button class="secondary" :disabled="busy" @click="run('interview-save')">保存并退出</button>
            <button class="secondary" :disabled="busy" @click="ending=true">结束面试</button>
            <button :disabled="busy || !answer.trim()" @click="run('interview-answer')">确认发送回答</button>
          </template>
        </template>
        <template v-else>
          <button class="secondary" :disabled="busy" @click="emit('exit', !roundId && !round)">{{ roundId || round ? '返回历史记录' : '返回项目' }}</button>
          <button v-if="!round && !roundId" :disabled="busy || !scene.trim()" @click="run('interview-start')">确认发送资料并出题</button>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped>
.interview { line-height: 1.7; overflow-wrap: anywhere; }
.interview label, .interview p { display: block; margin-block: 14px; white-space: pre-wrap; }
.interview input, .interview textarea { display: block; width: 100%; margin-top: 8px; padding: 12px; border: 1px solid var(--line); border-radius: 8px; resize: vertical; }
.interview article { border-top: 1px solid var(--line); padding: 18px 0; }
.interview summary { color: var(--blue); }
.interview .feedback { margin: 8px 20px; }
</style>
