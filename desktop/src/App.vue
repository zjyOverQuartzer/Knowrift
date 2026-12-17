<script setup lang="ts">
import { assistanceLabel, findingLabel } from './bridge/checks'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { readHost, type HostStatus } from './bridge/host'
import { createProject, materialMessage, type Project } from './bridge/materials'
import ProjectMaterials from './ProjectMaterials.vue'
import ModelSettings from './ModelSettings.vue'
import DailyCheck from './DailyCheck.vue'
import LivePractice from './LivePractice.vue'
import { practice, type PracticeHistory } from './bridge/practice'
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
const live = ref<{ scope: string; review: boolean }>()
const liveHistory = ref<PracticeHistory>()
const liveOffset = ref(0)
function openLive(scope: string, review = false) {
  if (!canLeaveSummary()) return
  viewedSavepoint.value = undefined
  live.value = { scope, review }
}
function leaveLive() {
  live.value = undefined
  void openHistory()
}
const historyLoading = ref(false)
const historyFailure = ref('')
const viewedSavepoint = ref<SavepointView>()
const summaryDraft = ref('')
const summarySavedDraft = ref('')
const summaryBusy = ref(false)
const summaryMessage = ref('')
const historyMode = ref(false)
const navigating = computed(() => historyLoading.value || summaryBusy.value || creating.value)
function canLeaveSummary() {
  return !navigating.value && (!viewedSavepoint.value || summaryDraft.value === summarySavedDraft.value ||
    window.confirm('总结还有未保存的修改。放弃修改并离开吗？'))
}
function chooseProject(entry?: Project) {
  if (!canLeaveSummary()) return
  project.value = entry
  historyMode.value = false
  history.value = undefined
  liveHistory.value = undefined
  viewedSavepoint.value = undefined
  showingSettings.value = false
  historyFailure.value = ''
  createFailure.value = ''
}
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
async function openHistory(offset = 0) {
  if (!project.value || historyLoading.value) return
  historyLoading.value = true
  historyFailure.value = ''
  viewedSavepoint.value = undefined
  historyMode.value = true
  try {
    const id = project.value.projectId
    const [local, online] = await Promise.allSettled([
      listSessionHistory({ projectId: id, requestId: crypto.randomUUID() }),
      practice<PracticeHistory>(id, '', 'history', offset),
    ])
    history.value = local.status === 'fulfilled' ? local.value : undefined
    liveHistory.value = online.status === 'fulfilled' ? online.value : undefined
    liveOffset.value = offset
    if (!history.value || !liveHistory.value) historyFailure.value = '部分记录加载失败，请重新进入历史记录。'
  } catch {
    historyFailure.value = '历史记录暂时无法读取，请稍后重试。'
  } finally { historyLoading.value = false }
}
async function viewSavepoint(entry: HistoryPage['items'][number]) {
  if (!project.value || !entry.headSavepointId || !canLeaveSummary()) return
  historyLoading.value = true
  historyFailure.value = ''
  try {
    viewedSavepoint.value = await readSavepoint(project.value.projectId, entry.sessionId, entry.headSavepointId)
    summaryDraft.value = viewedSavepoint.value.summaryMarkdown ?? ''
    summarySavedDraft.value = summaryDraft.value
    summaryMessage.value = ''
  } catch { historyFailure.value = '保存点暂时无法读取。' }
  finally { historyLoading.value = false }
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
  if (!canLeaveSummary()) return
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
    viewedSavepoint.value = undefined
  } catch { historyFailure.value = '继续未确认；请刷新历史记录核对后再操作。' }
  finally { historyLoading.value = false }
}
async function restoreActive(entry: HistoryPage['items'][number]) {
  if (!project.value || !entry.activeDraftId) return
  if (!canLeaveSummary()) return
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
    viewedSavepoint.value = undefined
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
  <main :class="{ focused: activeCheck || live }">
    <aside v-if="!activeCheck && !live">
      <div class="brand"><img src="./mark.svg" alt="" width="36" height="36" />知隙 <span>Knowrift</span></div>
      <template v-if="workspace.phase === 'ready'">
        <button class="new-project" type="button" :disabled="navigating" @click="chooseProject()">
          <span aria-hidden="true">＋</span> 新建项目
        </button>
        <h2 class="shelf">我的项目</h2>
        <ul class="project-list" aria-label="本机项目">
          <li v-for="entry in workspace.projects" :key="entry.projectId">
            <button type="button" :disabled="navigating" :aria-pressed="!showingSettings && project?.projectId === entry.projectId"
                    @click="chooseProject(entry)">
              <svg width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true">
                <path d="M2 5a2 2 0 0 1 2-2h4l2 3h6a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2Z"/>
              </svg>{{ entry.name }}
            </button>
          </li>
        </ul>
        <small v-if="!workspace.projects.length">暂无项目</small>
        <button class="settings-link" type="button" :disabled="navigating"
                @click="showingSettings = !showingSettings">{{ showingSettings ? '返回工作区' : '打开模型设置' }}</button>
      </template>
    </aside>
    <section class="desk" aria-labelledby="title">
      <header class="desk-header">
        <h1 id="title">{{ activeCheck ? (project?.name || '知隙') : showingSettings ? '模型设置' : project ? project.name : '工作区' }}</h1>
        <span :class="{ online: workspace.phase === 'ready' }" role="status">{{ coreLabel }}</span>
      </header>
      <p v-if="host.state === 'failed'" class="notice">未能读取宿主版本，请重新检查或重启桌面程序。</p>
      <p v-else-if="host.state === 'preview'" class="notice">请打开桌面程序检查宿主连接。</p>
      <p v-else-if="workspace.phase === 'starting'" class="notice">正在检查数据库并启动核心服务…</p>
      <p v-else-if="workspace.phase !== 'ready'" class="notice">{{ reason }}</p>
      <DailyCheck v-if="activeCheck" :key="activeCheck.session" :project="activeCheck.project" :session="activeCheck.session"
                  :ready="workspace.phase === 'ready'" @exit="exitCheck" />
      <ModelSettings v-if="workspace.phase === 'ready' && showingSettings" />
      <LivePractice v-if="project && live" :project-id="project.projectId" :scope-ref="live.scope"
                    :review="live.review" @exit="leaveLive" />
      <template v-if="workspace.phase === 'ready' && !showingSettings && !activeCheck && !live">
        <nav v-if="project" class="project-actions tabs" aria-label="项目视图">
          <button type="button" :aria-pressed="!historyMode" :disabled="navigating" @click="historyMode && chooseProject(project)">{{ historyMode ? '返回项目' : '项目资料' }}</button>
          <button type="button" :aria-pressed="historyMode" :disabled="navigating" @click="!historyMode && openHistory()">历史记录</button>
        </nav>
        <div v-else class="welcome">
          <svg class="book" viewBox="0 0 250 154" aria-hidden="true">
            <g v-for="i in 7" :key="i" :transform="'translate(0 ' + (7-i)*4 + ')'">
              <path d="M18 27Q83 18 122 56V122Q72 89 18 98Z" fill="#f7fbff" stroke="#466acc" stroke-width="1.7"/>
              <path d="M128 56Q169 18 232 27V98Q176 89 128 122Z" fill="#cfeaf8" stroke="#3155ac" stroke-width="1.7"/>
            </g>
            <path d="M160 18q16 0 18-17 1 16 18 17-17 3-18 19-3-16-18-19" fill="#254abb"/>
            <path d="M40 46q34 0 63 18M40 60q34 0 63 18M40 74q27 0 42 9" fill="none" stroke="#8aa9e0" stroke-width="3"/>
          </svg>
          <h2>{{ workspace.projects.length ? '继续学习，或创建新项目' : '创建第一个学习项目' }}</h2>
          <p class="notice">{{ workspace.projects.length ? '从项目目录打开资料，或从历史记录继续上次的检验。' : '按课程或主题整理资料，检验后可以回看回答和总结。' }}</p>
        <form class="project-actions project-create" @submit.prevent="addProject">
          <label>
            <span>项目名称</span>
            <input v-model="projectName" maxlength="120" required placeholder="例如，操作系统" />
          </label>
          <button type="submit" :disabled="creating || !projectName.trim()">创建项目</button>
        </form>
        <p v-if="createFailure" class="feedback failed" role="alert">{{ createFailure }}</p>
        </div>
        <ProjectMaterials v-if="project && !historyMode" :key="project.projectId" :project="project" @check="enterCheck" @live="openLive" />
        <section v-if="project && historyMode" aria-label="历史记录" class="session-history">
          <h2>检验历史</h2>
          <p v-if="historyLoading" role="status">正在读取历史记录…</p>
          <p v-if="historyFailure" class="feedback failed" role="alert">{{ historyFailure }}</p>
          <ul v-if="history?.items.length || liveHistory?.items.length" aria-label="检验历史">
            <li v-for="row in liveHistory?.items" :key="row.scopeRef" class="project-actions">
              <span><strong>DeepSeek · {{ row.title }}</strong> · 范围 {{ row.version }}
                <small>{{ row.done === row.total ? '已完成' : `待续 ${row.total - row.done} 题` }} {{ row.done }}/{{ row.total }} · 首答正确 {{ row.correct }} 题 · 纠正 {{ row.fixed }} 题{{ row.current ? '' : ' · 旧范围' }}</small>
                <small v-if="row.retested">复测正确 {{ row.retestCorrect }}/{{ row.retested }} 题</small>
                <small v-if="row.metrics">必备要点覆盖率无法可靠计算 · 答对题比例 {{ row.metrics.supportedQuestionRate.available ? `${(row.metrics.supportedQuestionRate.ratio! * 100).toFixed(0)}%（${row.metrics.supportedQuestionRate.numerator}/${row.metrics.supportedQuestionRate.denominator}）` : '无法计算' }} · 清单进度 {{ row.metrics.checklistProgress.numerator }}/{{ row.metrics.checklistProgress.denominator }} · 追问 {{ row.metrics.followUpCount.value }} 次</small>
                <small v-if="row.metrics">逐题用时与本轮用时 {{ row.metrics.questionElapsedMs.available && row.metrics.roundElapsedMs.available ? '已记录' : '既有数据缺少可靠计时' }} · 独立作答 {{ row.metrics.answerModes.independent }} 次 · 辅助作答 {{ row.metrics.answerModes.assisted }} 次</small>
              </span>
              <button type="button" class="secondary" :disabled="historyLoading" @click="openLive(row.scopeRef,true)">只读查看</button>
              <button v-if="row.current" type="button" :disabled="historyLoading" @click="openLive(row.scopeRef)">{{ row.done < row.total ? '继续此检验' : '纠错与总结' }}</button>
            </li>
            <li v-for="entry in history?.items" :key="entry.sessionId + ':' + entry.headSavepointId" class="project-actions">
              <span><strong>{{ entry.topic }}</strong> · {{ entry.status === 'SAVED_INCOMPLETE' ? '未完成' : entry.status === 'RECOVERABLE' ? '可恢复' : entry.status === 'CHECK_RECEIPT' ? '需核对回执' : '已结束' }}<small v-if="entry.savedAtMs">{{ new Date(entry.savedAtMs).toLocaleString('zh-CN') }}</small></span>
              <button v-if="entry.headSavepointId" type="button" class="secondary"
                      :disabled="historyLoading" @click="viewSavepoint(entry)">只读查看</button>
              <button v-if="entry.activeDraftId" type="button" class="secondary"
                      :disabled="historyLoading" @click="restoreActive(entry)">恢复草稿</button>
              <button v-if="entry.status === 'SAVED_INCOMPLETE' && entry.headSavepointId" type="button"
                      :disabled="historyLoading" @click="continueSaved(entry)">继续此检验</button>
            </li>
          </ul>
          <p v-else-if="history && liveHistory" class="notice">暂无历史记录。</p>
          <div v-if="liveOffset || liveHistory?.more" class="project-actions">
            <button :disabled="!liveOffset || historyLoading" @click="openHistory(liveOffset-20)">较新的模型练习</button>
            <button :disabled="!liveHistory?.more || historyLoading" @click="openHistory(liveOffset+20)">较早的模型练习</button>
          </div>
          <article v-if="viewedSavepoint" aria-label="只读保存点" class="savepoint-view">
            <h3>{{ viewedSavepoint.mode === 'DAILY' ? '日常检验' : '模拟面试' }} · {{ viewedSavepoint.finished ? '已结束' : '进度版' }}</h3>
            <ol>
              <li v-for="question in viewedSavepoint.questions" :key="question.questionId">
                <p v-if="question.followUpIndex">追问 {{ question.followUpIndex }} / 2</p>
                <h4>{{ question.questionText }}</h4>
                <p>回答：{{ question.confirmedText || '未作答' }}</p>
                <p v-if="question.feedback?.summary">评价：{{ question.feedback.summary }}</p>
                <ul v-if="question.feedback?.findings?.length" class="feedback-list">
                  <li v-for="(finding, index) in question.feedback.findings" :key="index">
                    <span class="finding-status">{{ findingLabel(finding.status) }}</span> <span v-if="finding.assistance" class="finding-status">{{ assistanceLabel(finding.assistance) }}</span> <strong>{{ finding.title }}</strong> {{ finding.detail }}
                    <div v-if="viewedSavepoint.audience !== 'PROGRESS'" class="finding-quotes">
                      <p><span>资料原文</span>{{ finding.sourceQuote || '资料原文暂不可用' }}</p>
                      <p v-if="finding.answerQuote"><span>回答引文</span>{{ finding.answerQuote }}</p>
                    </div>
                  </li>
                </ul>
              </li>
            </ol>
            <section class="summary-editor" aria-label="本地 Markdown 总结">
              <h4>本地 Markdown 总结</h4>
              <p v-if="viewedSavepoint.audience === 'PROGRESS'" class="notice">进度版只包含已确认的回答和继续位置。</p>
              <p v-if="!viewedSavepoint.summaryMarkdown" class="notice">总结尚未生成或生成失败，可单独重试。</p>
              <label for="saved-summary">编辑总结</label>
              <textarea id="saved-summary" v-model="summaryDraft" :readonly="summaryBusy" aria-label="编辑总结" rows="12" maxlength="48000"
                        placeholder="总结生成后可在此编辑。" />
              <div class="project-actions">
                <button type="button" :disabled="summaryBusy" @click="reloadSummary">刷新总结状态</button>
                <button type="button" :disabled="summaryBusy || !summaryDraft.trim()" @click="saveSummary">保存总结</button>
                <button v-if="!viewedSavepoint.summaryMarkdown" type="button" class="secondary" :disabled="summaryBusy || !!summaryDraft" @click="retrySummary">重试生成总结</button>
              </div>
              <p v-if="summaryMessage" role="status">{{ summaryMessage }}</p>
            </section>
          </article>
        </section>
      </template>
      <details class="diagnostics" :open="workspace.phase !== 'ready'">
        <summary>运行状态</summary>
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
      </details>
    </section>
  </main>
</template>
