<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { readHost, type HostStatus } from './bridge/host'
import { createProject, materialMessage, type Project } from './bridge/materials'
import ProjectMaterials from './ProjectMaterials.vue'
import ModelSettings from './ModelSettings.vue'
import DailyCheck from './DailyCheck.vue'
import { pendingAnswer, readCheck } from './bridge/checks'
import { readWorkspace, retryCore, type Workspace } from './bridge/workspace'
import { continueSession, listSessionHistory, readSavepoint, restoreDraft, updateSavedSummary, type HistoryPage, type SavepointView } from './bridge/session-lifecycle'

const host = ref<HostStatus>({ state: 'checking' })
const workspace = ref<Workspace>({ phase: 'starting', code: null, projects: [] })
let timer: ReturnType<typeof setInterval> | undefined
let reading = false
let mounted = false
let checkedJournal = false
const project = ref<Project>()
const activeCheckKey = 'knowrift-visible-check'
function readActiveCheck(): { project: string; session: string } | undefined {
  try {
    const data = JSON.parse(sessionStorage.getItem(activeCheckKey) ?? 'null')
    if (typeof data?.project === 'string' && typeof data?.session === 'string') return data
  } catch { /* A stale or malformed reference may be discarded. */ }
}
const activeCheck = ref(readActiveCheck())
const history = ref<HistoryPage>()
const historyLoading = ref(false)
const historyFailure = ref('')
const viewedSavepoint = ref<SavepointView>()
const summaryDraft = ref('')
const summarySavedDraft = ref('')
const summaryBusy = ref(false)
const summaryMessage = ref('')
const historyMode = ref(false)
let continuation: { sessionId: string; savepointId: string; key: string } | undefined
function enterCheck(session: string) {
  if (!project.value) return
  activeCheck.value = { project: project.value.projectId, session }
  sessionStorage.setItem(activeCheckKey, JSON.stringify(activeCheck.value))
}
function exitCheck() {
  project.value = workspace.value.projects.find(entry => entry.projectId === activeCheck.value?.project)
  activeCheck.value = undefined
  sessionStorage.removeItem(activeCheckKey)
}
async function openHistory() {
  if (!project.value || historyLoading.value) return
  historyLoading.value = true
  historyFailure.value = ''
  viewedSavepoint.value = undefined
  historyMode.value = true
  try {
    history.value = await listSessionHistory({ projectId: project.value.projectId, requestId: crypto.randomUUID() })
  } catch {
    historyFailure.value = '历史记录暂时无法读取，请稍后重试。'
  } finally { historyLoading.value = false }
}
async function viewSavepoint(entry: HistoryPage['items'][number]) {
  if (!project.value || !entry.headSavepointId) return
  historyFailure.value = ''
  try {
    viewedSavepoint.value = await readSavepoint(project.value.projectId, entry.sessionId, entry.headSavepointId)
    summaryDraft.value = viewedSavepoint.value.summaryMarkdown ?? ''
    summarySavedDraft.value = summaryDraft.value
    summaryMessage.value = ''
  } catch { historyFailure.value = '保存点暂时无法读取。' }
}
async function loadSummaryIntoView(replaceDraft: boolean) {
  if (!project.value || !viewedSavepoint.value) return false
  summaryMessage.value = ''
  try {
    const current = viewedSavepoint.value
    const latest = await readSavepoint(project.value.projectId, current.sessionId, current.savepointId)
    if (viewedSavepoint.value?.sessionId !== current.sessionId || viewedSavepoint.value?.savepointId !== current.savepointId) return false
    viewedSavepoint.value = latest
    summarySavedDraft.value = latest.summaryMarkdown ?? ''
    if (replaceDraft) summaryDraft.value = summarySavedDraft.value
    return true
  } catch {
    summaryMessage.value = '读取失败，请检查核心连接后重试。'
    return false
  }
}
async function reloadSummary() {
  if (!viewedSavepoint.value || summaryBusy.value) return
  if (summaryDraft.value !== summarySavedDraft.value &&
      !window.confirm('当前编辑尚未保存。刷新会丢弃这些修改，是否继续？')) return
  summaryBusy.value = true
  try {
    if (await loadSummaryIntoView(true)) {
      summaryMessage.value = summaryDraft.value ? '已读取最新本地总结。' : '总结尚未生成，请稍后重试。'
    }
  } finally { summaryBusy.value = false }
}
async function saveSummary() {
  if (!project.value || !viewedSavepoint.value || summaryBusy.value || !summaryDraft.value.trim()) return
  summaryBusy.value = true
  summaryMessage.value = ''
  try {
    await updateSavedSummary({
      projectId: project.value.projectId, sessionId: viewedSavepoint.value.sessionId,
      savepointId: viewedSavepoint.value.savepointId, expectedSummaryVersion: viewedSavepoint.value.summaryVersion,
      action: 'EDIT', markdown: summaryDraft.value,
    })
    const savedText = summaryDraft.value
    if (await loadSummaryIntoView(false)) {
      summarySavedDraft.value = savedText
      summaryDraft.value = savedText
      summaryMessage.value = '总结已保存在本机。'
    } else summaryMessage.value = '总结已提交，但读取新版本失败。请刷新状态核对。'
  } catch {
    summaryMessage.value = '保存未确认。编辑稿已保留，请刷新保存点版本后再决定是否重试。'
    if (project.value && viewedSavepoint.value) {
      const current = viewedSavepoint.value
      const latest = await readSavepoint(project.value.projectId, current.sessionId, current.savepointId).catch(() => null)
      if (latest && viewedSavepoint.value?.sessionId === current.sessionId && viewedSavepoint.value?.savepointId === current.savepointId) {
        viewedSavepoint.value = latest
        summarySavedDraft.value = latest.summaryMarkdown ?? ''
      }
    }
  }
  finally { summaryBusy.value = false }
}
async function retrySummary() {
  if (!project.value || !viewedSavepoint.value || summaryBusy.value) return
  summaryBusy.value = true
  summaryMessage.value = ''
  try {
    await updateSavedSummary({
      projectId: project.value.projectId, sessionId: viewedSavepoint.value.sessionId,
      savepointId: viewedSavepoint.value.savepointId, expectedSummaryVersion: viewedSavepoint.value.summaryVersion,
      action: 'RETRY',
    })
    await loadSummaryIntoView(true)
    summarySavedDraft.value = summaryDraft.value
  } catch {
    summaryMessage.value = '重试未确认。当前编辑稿已保留，请刷新历史中的保存点后核对状态。'
    if (project.value && viewedSavepoint.value) {
      const current = viewedSavepoint.value
      const latest = await readSavepoint(project.value.projectId, current.sessionId, current.savepointId).catch(() => null)
      if (latest && viewedSavepoint.value?.sessionId === current.sessionId && viewedSavepoint.value?.savepointId === current.savepointId) {
        viewedSavepoint.value = latest
      }
    }
  }
  finally { summaryBusy.value = false }
}
async function continueSaved(entry: HistoryPage['items'][number]) {
  if (!project.value || !entry.headSavepointId || entry.status === 'FINISHED' || entry.status === 'CHECK_RECEIPT') return
  historyLoading.value = true
  historyFailure.value = ''
  try {
    if (!continuation || continuation.sessionId !== entry.sessionId || continuation.savepointId !== entry.headSavepointId) {
      continuation = { sessionId: entry.sessionId, savepointId: entry.headSavepointId, key: crypto.randomUUID() }
    }
    const result = await continueSession(project.value.projectId, entry.sessionId, entry.headSavepointId, continuation.key)
    continuation = undefined
    activeCheck.value = { project: project.value.projectId, session: result.sessionId }
    sessionStorage.setItem(activeCheckKey, JSON.stringify(activeCheck.value))
    historyMode.value = false
  } catch { historyFailure.value = '继续未确认；请刷新历史记录核对后再操作。' }
  finally { historyLoading.value = false }
}
async function restoreActive(entry: HistoryPage['items'][number]) {
  if (!project.value || !entry.activeDraftId) return
  historyLoading.value = true
  historyFailure.value = ''
  try {
    const pair = await readCheck(project.value.projectId, entry.sessionId)
    const session = pair.snapshot.session
    const result = await restoreDraft({ projectId: project.value.projectId, sessionId: entry.sessionId,
      draftId: session.draftId, expectedContentVersion: session.contentVersion,
      baseSavepointId: session.baseSavepointId ?? null, expectedCheckpointVersion: session.checkpointVersion,
      idempotencyKey: crypto.randomUUID() })
    activeCheck.value = { project: project.value.projectId, session: result.sessionId }
    sessionStorage.setItem(activeCheckKey, JSON.stringify(activeCheck.value))
    historyMode.value = false
  } catch { historyFailure.value = '恢复未确认，草稿保持原状。请刷新历史记录后重试。' }
  finally { historyLoading.value = false }
}
const showingSettings = ref(false)
const projectName = ref('')
const creating = ref(false)
const createFailure = ref('')
let creation: { name: string; key: string } | undefined

async function addProject() {
  const name = projectName.value.trim()
  if (!name || creating.value) return
  creating.value = true
  createFailure.value = ''
  try {
    if (creation?.name !== name) creation = { name, key: crypto.randomUUID() }
    project.value = await createProject(name, creation.key)
    projectName.value = ''
    creation = undefined
    await retryCore()
    await refreshWorkspace()
  } catch (error) {
    createFailure.value = materialMessage(error)
  } finally {
    creating.value = false
  }
}
const coreLabel = computed(() => ({
  starting: '正在启动', ready: '已就绪', interrupted: '已中断',
  disconnected: '连接异常', blocked: '启动受阻', preview: '未启动',
}[workspace.value.phase]))
const reason = computed(() => {
  const messages: Record<string, string> = {
    INSTANCE_IN_USE: '此工作区已在另一个知隙窗口中打开。',
    CORE_FILES_MISSING: '缺少核心 JAR 或 Java 运行时，请检查构建目录。',
    INVALID_HANDSHAKE: '核心启动握手失败，请核对桌面与核心版本。',
    DATABASE_UNAVAILABLE: '工作区数据库未通过检查，请查看开发说明。',
    RECLAIM_FAILED: '上次核心进程尚未完全回收。',
    START_TIMEOUT: '等待核心启动超时。',
    LISTEN_FAILED: '无法启动本机通信服务。',
    CORE_EXITED: '核心服务已退出，可以重新启动。',
    SPAWN_FAILED: '无法启动 Java 核心。',
  }
  return messages[workspace.value.code ?? ''] ?? '无法连接核心服务，请重试。'
})
const checkedAt = ref('')
const checking = computed(() => host.value.state === 'checking')
const label = computed(() => {
  const status = host.value
  switch (status.state) {
    case 'available': return '已响应 · v' + status.version
    case 'checking': return '正在检查…'
    case 'preview': return '浏览器预览'
    case 'failed': return '响应异常'
  }
})

async function refreshWorkspace() {
  if (reading) return
  reading = true
  try {
    const status = await readWorkspace()
    if (!checkedJournal && status.phase === 'ready') {
      const pending = await pendingAnswer().catch(() => null)
      checkedJournal = true
      if (mounted && pending) {
        activeCheck.value = pending
        sessionStorage.setItem(activeCheckKey, JSON.stringify(pending))
      }
    }
    if (mounted) workspace.value = status
  } finally {
    reading = false
  }
}

async function check(retry = false) {
  host.value = { state: 'checking' }
  if (retry) await retryCore().catch(() => undefined)
  host.value = await readHost()
  await refreshWorkspace()
  checkedAt.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
}
onMounted(() => {
  mounted = true
  void check()
  timer = setInterval(() => void refreshWorkspace(), 750)
})
onUnmounted(() => {
  mounted = false
  clearInterval(timer)
})
</script>

<template>
  <main>
    <aside>
      <div class="brand"><img src="./mark.svg" alt="" width="43" height="43" />知隙</div>
      <p class="wordmark">Knowrift</p>
      <svg class="pages" viewBox="0 0 360 320" fill="none" aria-hidden="true">
        <g v-for="i in 15" :key="i" :transform="`translate(0 ${i * 5.2})`">
          <path d="M-45 65 Q70 40 173 143 L173 214 Q85 136 -45 143" stroke="#c1d6ff"/>
          <path d="M188 145 Q270 68 404 81 L404 153 Q276 144 188 215" stroke="#98eeee"/>
        </g>
        <path d="M238 29 Q240 56 263 59 Q240 61 238 89 Q235 61 212 59 Q235 56 238 29" fill="#f2ffff"/>
        <path d="M285 13 L288 22 L297 25 L288 28 L285 37 L282 28 L273 25 L282 22Z" fill="#a5f2f0"/>
      </svg>
    </aside>
    <section :class="{ 'has-project': activeCheck || ((project || showingSettings) && workspace.phase === 'ready') }" aria-labelledby="title">
      <h1 id="title">工作区</h1>
      <p v-if="host.state === 'failed'" class="notice">未能读取宿主版本，请重新检查或重启桌面程序。</p>
      <p v-else-if="host.state === 'preview'" class="notice">请打开桌面程序检查宿主连接。</p>
      <p v-else-if="workspace.phase === 'ready'" class="notice">
        {{ workspace.projects.length ? '本机项目' : '工作区已就绪，暂无项目。' }}
      </p>
      <p v-else-if="workspace.phase === 'starting'" class="notice">正在检查数据库并启动核心服务…</p>
      <p v-else class="notice">{{ reason }}</p>
      <DailyCheck v-if="activeCheck" :key="activeCheck.session" :project="activeCheck.project" :session="activeCheck.session"
                  :ready="workspace.phase === 'ready'" @exit="exitCheck" />
      <button v-if="workspace.phase === 'ready' && !activeCheck" type="button" class="secondary"
              @click="showingSettings = !showingSettings">{{ showingSettings ? '返回工作区' : '打开模型设置' }}</button>
      <ModelSettings v-if="workspace.phase === 'ready' && showingSettings" />
      <template v-if="workspace.phase === 'ready' && !showingSettings && !activeCheck">
        <button v-if="project && !historyMode" type="button" class="secondary" @click="openHistory">历史记录</button>
        <button v-if="project && historyMode" type="button" class="secondary" @click="historyMode = false; viewedSavepoint = undefined">返回项目</button>
        <form class="project-actions project-create" @submit.prevent="addProject">
          <label>
            <span>项目名称</span>
            <input v-model="projectName" maxlength="120" required placeholder="输入项目名称" />
          </label>
          <button type="submit" :disabled="creating || !projectName.trim()">创建项目</button>
        </form>
        <p v-if="createFailure" class="feedback failed" role="alert">{{ createFailure }}</p>
        <ul v-if="workspace.projects.length" class="project-list" aria-label="本机项目">
          <li v-for="entry in workspace.projects" :key="entry.projectId">
            <button type="button" class="secondary" :aria-pressed="project?.projectId === entry.projectId"
                    @click="project = entry">{{ entry.name }}</button>
          </li>
        </ul>
        <ProjectMaterials v-if="project && !historyMode" :key="project.projectId" :project="project" @check="enterCheck" />
        <section v-if="project && historyMode" aria-label="历史记录" class="session-history">
          <h2>历史记录 · {{ project.name }}</h2>
          <p v-if="historyLoading" role="status">正在读取历史记录…</p>
          <p v-if="historyFailure" class="feedback failed" role="alert">{{ historyFailure }}</p>
          <ul v-if="history?.items.length" aria-label="检验历史">
            <li v-for="entry in history.items" :key="entry.sessionId + ':' + entry.headSavepointId" class="project-actions">
              <span>{{ entry.topic }} · {{ entry.status === 'SAVED_INCOMPLETE' ? '未完成' : entry.status === 'RECOVERABLE' ? '可恢复' : entry.status === 'CHECK_RECEIPT' ? '需核对回执' : '已结束' }}</span>
              <button v-if="entry.headSavepointId" type="button" class="secondary"
                      :disabled="historyLoading" @click="viewSavepoint(entry)">只读查看</button>
              <button v-if="entry.activeDraftId" type="button" class="secondary"
                      :disabled="historyLoading" @click="restoreActive(entry)">恢复草稿</button>
              <button v-if="entry.status === 'SAVED_INCOMPLETE' && entry.headSavepointId" type="button"
                      :disabled="historyLoading" @click="continueSaved(entry)">继续此检验</button>
            </li>
          </ul>
          <p v-else-if="history && !history.items.length" class="notice">暂无历史记录。</p>
          <article v-if="viewedSavepoint" aria-label="只读保存点" class="savepoint-view">
            <h3>{{ viewedSavepoint.mode === 'DAILY' ? '日常检验' : '模拟面试' }} · {{ viewedSavepoint.finished ? '已结束' : '进度版' }}</h3>
            <ol>
              <li v-for="question in viewedSavepoint.questions" :key="question.questionId">
                <h4>{{ question.questionText }}</h4>
                <p>回答：{{ question.confirmedText || '未作答' }}</p>
                <p v-if="question.feedback?.summary">评价：{{ question.feedback.summary }}</p>
              </li>
            </ol>
            <section class="summary-editor" aria-label="本地 Markdown 总结">
              <h4>本地 Markdown 总结</h4>
              <p v-if="viewedSavepoint.audience === 'PROGRESS'" class="notice">进度版只包含已确认的回答和继续位置。</p>
              <p v-if="!viewedSavepoint.summaryMarkdown" class="notice">总结尚未生成或生成失败，可单独重试。</p>
              <label for="saved-summary">编辑总结</label>
              <textarea id="saved-summary" v-model="summaryDraft" aria-label="编辑总结" rows="12" maxlength="48000"
                        placeholder="总结生成后可在此编辑。" />
              <div class="project-actions">
                <button type="button" :disabled="summaryBusy" @click="reloadSummary">刷新总结状态</button>
                <button type="button" :disabled="summaryBusy || !summaryDraft.trim()" @click="saveSummary">保存总结</button>
                <button type="button" class="secondary" :disabled="summaryBusy" @click="retrySummary">重试生成总结</button>
              </div>
              <p v-if="summaryMessage" role="status">{{ summaryMessage }}</p>
            </section>
          </article>
        </section>
      </template>
      <dl aria-live="polite" :aria-busy="checking">
        <div><dt>前端页面</dt><dd class="available">已加载</dd></div>
        <div><dt>桌面宿主</dt><dd :class="host.state">{{ label }}</dd></div>
        <div><dt>Java 核心</dt><dd :class="workspace.phase === 'ready' ? 'available' : ''">{{ coreLabel }}</dd></div>
        <div><dt>工作进程</dt><dd>未启动</dd></div>
      </dl>
      <footer>
        <button type="button" :disabled="checking || workspace.phase === 'starting'" @click="check(true)">
          <svg viewBox="0 0 24 24" width="17" height="17" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round" fill="none" aria-hidden="true">
            <path d="M20 5v6h-6M20 11a8 8 0 1 0-2 6"/>
          </svg>
          {{ checking ? '检查中…' : workspace.phase === 'ready' ? '重新检查' : '重试核心' }}
        </button>
        <small v-if="checkedAt">上次检查 {{ checkedAt }}</small>
      </footer>
    </section>
  </main>
</template>
