<script setup lang="ts">
import { assistanceLabel, findingLabel } from './bridge/checks'
import Glyph from "./Glyph.vue"
import { nextTick, computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { readHost, type HostStatus } from './bridge/host'
import { createProject, materialMessage, pickProjectFolder, projectOutputFolder, summaryOutputMessage, type ProjectFolderSelection, type Project } from './bridge/materials'
import MaterialDetail from './MaterialDetail.vue'
import { filterHistory, type HistoryKind, type HistoryRow } from './history'
import InterviewPractice from './InterviewPractice.vue'
import ProjectMaterials from './ProjectMaterials.vue'
import ModelSettings from './ModelSettings.vue'
import StudyInsights from './StudyInsights.vue'
import EvidencePdfPage from './EvidencePdfPage.vue'
import { openFileSource } from './bridge/materials'
import { projectMaterials, readOriginal, type ProjectMaterials as MaterialsView, type Material, type Original } from './bridge/materials'
import { canRetestFinding, type InsightFinding, type InsightPoint } from './bridge/insights'
import { evidenceFormat, excerptContext, locateEvidence } from './evidence-location'
import DailyCheck from './DailyCheck.vue'
import LivePractice from './LivePractice.vue'
import PreparationTaskPanel from './PreparationTaskPanel.vue'
import { listPreparationTasks, pausePreparationTask, taskActive, type PreparationTask } from './bridge/practice'
import { explainPracticeError } from './practice-error'
import MarkdownReader from './MarkdownReader.vue'
import { projectHistory } from './project-history'
import ProjectLibrary from './ProjectLibrary.vue'
import { pendingAnswer, readCheck, startCheck, type DailyProgress } from './bridge/checks'
import { readWorkspace, retryCore, type Workspace } from './bridge/workspace'
import { continueSession, readSavepoint, restoreDraft, updateSavedSummary, type HistoryPage, type SavepointView } from './bridge/session-lifecycle'

const host = ref<HostStatus>({ state: 'checking' })
const workspace = ref<Workspace>({ phase: 'starting', code: null, projects: [] })
let timer: ReturnType<typeof setInterval> | undefined
let reading = false
let mounted = false
let checkedJournal = false
const project = ref<Project>()
const insightView = ref<MaterialsView>()
const editedScope = ref(false)
const insightOpen = ref(true)
const graphExpanded = ref(false)
const currentMaterial = ref('')
const retestBusy = ref(false)
const retestError = ref('')
let localRetestKey: { finding: string; key: string } | undefined
const dailyProgress = ref<DailyProgress>()
const insightRefresh = ref(0)
const insightTrigger = ref<HTMLButtonElement>()
const evidence = ref<Original | Material>()
const evidencePoint = ref<InsightPoint>()
const evidenceLocation = computed(() => evidence.value && 'fragments' in evidence.value && evidencePoint.value
  ? locateEvidence(evidence.value, evidencePoint.value.fragment, evidencePoint.value.quote)
  : undefined)
const evidenceExpanded = ref(false)
const evidenceExcerpt = computed(() => {
  const match = evidenceLocation.value?.match
  if (!match) return
  const context = excerptContext(match)
  return { ...(evidenceExpanded.value ? match : context), shortened: context.shortened }
})
const evidenceTarget = ref<HTMLElement>()
const previewFormat = computed(() => evidenceFormat(evidence.value?.displayName ?? ''))
const externalStatus = ref('')
const externalBusy = ref(false)
const desk = ref<HTMLElement>()
const evidenceError = ref('')
let evidenceOrigin: HTMLButtonElement | undefined
let evidenceScroll = 0
const drawer = ref<HTMLDialogElement>()
function setDrawer(el: unknown) { drawer.value = el instanceof HTMLDialogElement ? el : undefined }
const media = typeof window === 'undefined' ? undefined : window.matchMedia('(max-width: 1160px)')
const compact = ref(media?.matches ?? false)
const updateMedia = () => { compact.value = media?.matches ?? false; insightOpen.value = !compact.value }
onMounted(() => { updateMedia(); media?.addEventListener('change',updateMedia) })
onUnmounted(() => media?.removeEventListener('change',updateMedia))
let evidenceRequest = 0
function toggleInsights(open: boolean) {
  insightOpen.value = open
  if (!open) {
    graphExpanded.value = false
    void nextTick(() => insightTrigger.value?.focus())
  }
}
function cancelInsights() {
  if (graphExpanded.value) graphExpanded.value = false
  else toggleInsights(false)
}
function readScope(view: MaterialsView, changed: boolean) {
  insightView.value = view
  editedScope.value = changed
}
async function openEvidence(point: InsightPoint & { wholeMarkdown?: boolean }, origin: HTMLButtonElement, original?: Original) {
  const id = insightProject.value
  const version = insightView.value?.scope.scopeVersion
  if (!id || version === undefined) return
  const request = ++evidenceRequest
  evidenceError.value = ''
  try {
    const result = point.wholeMarkdown
      ? insightView.value?.materials.find(item => item.revisionId === point.revision)
      : original ?? await readOriginal(id, point.revision, version, undefined, point.fragment || undefined)
    if (request !== evidenceRequest || !origin.isConnected) return
    if (!result) throw new Error('Missing material')
    if (!evidence.value) evidenceScroll = desk.value?.scrollTop ?? 0
    evidenceOrigin = origin
    graphExpanded.value = false
    evidenceExpanded.value = false
    externalStatus.value = ''
    externalBusy.value = false
    evidence.value = result
    evidencePoint.value = point
    await nextTick()
    if (request === evidenceRequest) {
      evidenceTarget.value?.focus({ preventScroll: true })
      evidenceTarget.value?.scrollIntoView({ block: 'start' })
      if (previewFormat.value === 'markdown') {
        evidenceTarget.value?.querySelector('.markdown-citation, mark')?.scrollIntoView({ block: 'nearest' })
      }
    }
  } catch {
    if (request !== evidenceRequest) return
    evidenceError.value = '暂时无法定位原文，请核对资料范围后重试。'
  }
}
async function openEvidenceFile() {
  const current = evidence.value
  if (!current || externalBusy.value) return
  externalBusy.value = true
  externalStatus.value = ''
  const request = evidenceRequest
  try {
    await openFileSource(insightProject.value, current.revisionId)
    if (request === evidenceRequest) externalStatus.value = '已交给 Windows 默认应用打开。'
  } catch (error) {
    if (request === evidenceRequest) externalStatus.value = materialMessage(error)
  } finally {
    if (request === evidenceRequest) externalBusy.value = false
  }
}
async function closeEvidence() {
  const origin = evidenceOrigin
  evidenceRequest++
  evidenceOrigin = undefined
  evidence.value = evidencePoint.value = undefined
  evidenceError.value = ''
  insightOpen.value = true
  await nextTick()
  if (desk.value) desk.value.scrollTop = evidenceScroll
  if (origin?.isConnected) origin.focus()
  else insightTrigger.value?.focus()
}

const activeCheckKey = 'knowrift-visible-check'
function readActiveCheck(): { project: string; session: string } | undefined {
  try {
    const data = JSON.parse(sessionStorage.getItem(activeCheckKey) ?? 'null')
    if (typeof data?.project === 'string' && typeof data?.session === 'string') return data
  } catch { /* A stale or malformed reference may be discarded. */ }
}
const activeCheck = ref(readActiveCheck())
const records = ref<HistoryRow[]>([])
const historyKind = ref<HistoryKind>('daily')
const historyQuery = ref('')
const historyPage = ref(0)
const pageSize = 20
const filtered = computed(() => filterHistory(records.value, historyKind.value, historyQuery.value))
const visibleRecords = computed(() => filtered.value.slice(historyPage.value * pageSize, (historyPage.value + 1) * pageSize))
watch(historyQuery, () => { historyPage.value = 0 })
function changeHistory(kind: HistoryKind) {
  if (kind === historyKind.value || !canLeaveSummary()) return
  historyKind.value = kind
  historyQuery.value = ''
  historyPage.value = 0
  viewedSavepoint.value = undefined
}
const live = ref<{ interview?: boolean; roundId?: string; scope: string; review: boolean; index?: number; retest?: boolean }>()
const tasks = ref<PreparationTask[]>([])
const taskError = ref('')
const taskPanel = ref<HTMLElement>()
const activeTaskCount = computed(() => tasks.value.filter(taskActive).length)
const liveTask = computed(() => tasks.value.find(task => task.projectId === project.value?.projectId && task.scopeRef === live.value?.scope))
let taskTimer: ReturnType<typeof setInterval> | undefined
let taskRead = false
let taskEpoch = 0
function rememberTask(task: PreparationTask) {
  taskEpoch++
  tasks.value = [task, ...tasks.value.filter(entry => entry.projectId !== task.projectId || entry.scopeRef !== task.scopeRef)]
}
async function refreshTasks() {
  if (workspace.value.phase !== 'ready' || taskRead) return
  taskRead = true
  const epoch = taskEpoch
  try {
    const { items } = await listPreparationTasks()
    if (epoch !== taskEpoch) return
    const completed = items.some(item => item.state === 'complete' && tasks.value.some(prior =>
      prior.projectId === item.projectId && prior.scopeRef === item.scopeRef && taskActive(prior)))
    tasks.value = items
    taskError.value = ''
    if (completed) insightRefresh.value++
  } catch (error) {
    taskError.value = explainPracticeError(error, '无法读取后台任务。')
  } finally { taskRead = false }
}
function openTasks() {
  taskPanel.value?.showPopover()
  void refreshTasks()
}
async function pauseTask(task: PreparationTask) {
  try {
    const result = await pausePreparationTask(task)
    if (result.task) rememberTask(result.task)
    void refreshTasks()
  } catch (error) { taskError.value = explainPracticeError(error, '无法暂停任务。') }
}
function openTask(task: PreparationTask) {
  if (activeCheck.value || (live.value && (live.value.review || live.value.interview || !taskActive(liveTask.value))) || !canLeaveSummary()) return
  const entry = workspace.value.projects.find(p => p.projectId === task.projectId)
  if (!entry) { taskError.value = '找不到任务对应的项目。'; return }
  taskPanel.value?.hidePopover()
  if (live.value && liveTask.value === task) return
  showProject(entry)
  openLive(task.scopeRef)
}
const insightProject = computed(() => activeCheck.value?.project ?? project.value?.projectId ?? '')
const canShowInsights = computed(() => Boolean(insightProject.value && !showingSettings.value &&
  workspace.value.phase === 'ready' && (!live.value || (!live.value.interview && !live.value.review && live.value.scope === insightView.value?.scope.scopeRef))))
watch(insightProject, async (id, _previous, cleanup) => {
  currentMaterial.value = ''
  retestError.value = ''
  graphExpanded.value = false
  insightView.value = undefined
  editedScope.value = false
  let valid = true
  cleanup(() => { valid = false })
  if (!id) return
  try {
    const data = await projectMaterials(id)
    if (valid && !insightView.value) insightView.value = data
  } catch { /* Project materials may still be loading. */ }
}, { immediate: true })
let modalInsights = false
watch([drawer, insightOpen, evidence, compact, graphExpanded], ([dialog, open, preview, narrow, expanded]) => {
  if (!dialog) return
  const modal = narrow || expanded
  const visible = open && (!narrow || !preview)
  if (dialog.open && (!visible || modalInsights !== modal)) dialog.close()
  if (visible && !dialog.open) {
    if (modal) dialog.showModal()
    else dialog.show()
    modalInsights = modal
  }
}, { flush: 'post' })
function openLive(scope: string, review = false, index?: number, retest = false) {
  if (!canLeaveSummary()) return
  viewedSavepoint.value = undefined
  live.value = { scope, review, index, retest }
}
const canStartDailyFromInsights = computed(() => Boolean(project.value && !activeCheck.value && !live.value &&
  !editedScope.value && !navigating.value && insightView.value?.scope.ready.length))
function startDailyFromInsights() {
  const scope = insightView.value?.scope
  if (!scope || !canStartDailyFromInsights.value) return
  openLive(scope.scopeRef)
  if (live.value && (compact.value || graphExpanded.value)) {
    graphExpanded.value = false
    if (compact.value) toggleInsights(false)
  }
}
function openInterview(scope: string, roundId?: string, review = false) {
  if (!canLeaveSummary()) return
  viewedSavepoint.value = undefined
  live.value = { scope, roundId, interview: true, review }
}
function leaveInterview(returnToProject: boolean) {
  if (returnToProject) live.value = undefined
  else leaveLive()
}
function leaveLive() {
  const kind = live.value?.interview ? 'interview' : 'daily'
  live.value = undefined
  void openHistory(kind, historyMode.value)
}
const historyLoading = ref(false)
const historyFailure = ref('')
const viewedSavepoint = ref<SavepointView>()
const summaryDraft = ref('')
const summarySavedDraft = ref('')
const summaryBusy = ref(false)
const summaryMessage = ref('')
const historyMode = ref(false)
watch(() => [Boolean(activeCheck.value || live.value), historyMode.value] as const, () => {
  insightOpen.value = !compact.value
  insightRefresh.value++
})
const navigating = computed(() => historyLoading.value || summaryBusy.value || creating.value)
function canLeaveSummary() {
  return !navigating.value && (!viewedSavepoint.value || summaryDraft.value === summarySavedDraft.value ||
    window.confirm('总结还有未保存的修改。放弃修改并离开吗？'))
}
function chooseProject(entry?: Project) {
  if (!canLeaveSummary()) return
  showProject(entry)
}
function showProject(entry?: Project) {
  project.value = entry
  historyMode.value = false
  records.value = []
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
async function openHistory(kind: HistoryKind = 'daily', preserve = false) {
  if (!project.value || historyLoading.value) return
  if (!preserve || kind !== historyKind.value) {
    historyQuery.value = ''
    historyPage.value = 0
  }
  historyKind.value = kind
  historyLoading.value = true
  historyFailure.value = ''
  viewedSavepoint.value = undefined
  historyMode.value = true
  records.value = []
  try {
    const id = project.value.projectId
    const result = await projectHistory(id)
    records.value = result.rows
    historyPage.value = Math.min(historyPage.value, Math.max(0, Math.ceil(filtered.value.length / pageSize) - 1))
    if (result.dailyFailed || result.interviewFailed) historyFailure.value = '部分记录加载失败，请重新进入历史记录。'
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
    await nextTick()
    desk.value?.querySelector('.savepoint-view')?.scrollIntoView({ block: 'start' })
  } catch { historyFailure.value = '保存点暂时无法读取。' }
  finally { historyLoading.value = false }
}
async function openInsightReview(finding: InsightFinding) {
  if (activeCheck.value || live.value) return
  if (finding.savepoint && finding.session) {
    if (!canLeaveSummary()) return
    if (compact.value) insightOpen.value = false
    await openHistory()
    await viewSavepoint({ sessionId: finding.session, headSavepointId: finding.savepoint,
      topic: finding.title, mode: 'DAILY', activeDraftId: null, savedAtMs: null, status: 'FINISHED' })
  } else if (finding.index !== null && insightView.value?.scope.scopeRef) {
    openLive(insightView.value.scope.scopeRef, false, finding.index)
  }
}

async function retestInsight(finding: InsightFinding) {
  const scope = insightView.value?.scope.scopeRef
  const id = insightProject.value
  if (!id || !scope || retestBusy.value || activeCheck.value || live.value || !canRetestFinding(finding) || !canLeaveSummary()) return
  retestError.value = ''
  if (finding.index !== null) {
    openLive(scope, false, finding.index, true)
    if (compact.value) toggleInsights(false)
    return
  }
  retestBusy.value = true
  try {
    if (localRetestKey?.finding !== finding.id) localRetestKey = { finding: finding.id, key: crypto.randomUUID() }
    const result = await startCheck(id, scope, localRetestKey.key, finding.id)
    if (insightProject.value === id && insightView.value?.scope.scopeRef === scope && !activeCheck.value && !live.value) {
      localRetestKey = undefined
      enterCheck(result.sessionId)
      if (compact.value) toggleInsights(false)
    }
  } catch {
    if (insightProject.value === id) retestError.value = '暂时无法开始这条复测。请确认原资料仍在当前范围内，然后重试。'
  } finally {
    retestBusy.value = false
  }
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
      summaryMessage.value = summaryDraft.value ? summaryOutputMessage(viewedSavepoint.value?.outputStatus) || '已读取最新本地总结。' : '总结尚未生成，请稍后重试。'
    }
  } finally { summaryBusy.value = false }
}
async function saveSummary() {
  if (!project.value || !viewedSavepoint.value || summaryBusy.value || !summaryDraft.value.trim()) return
  summaryBusy.value = true
  summaryMessage.value = ''
  try {
    const updated = await updateSavedSummary({
      projectId: project.value.projectId, sessionId: viewedSavepoint.value.sessionId,
      savepointId: viewedSavepoint.value.savepointId, expectedSummaryVersion: viewedSavepoint.value.summaryVersion,
      action: 'EDIT', markdown: summaryDraft.value,
    })
    const savedText = summaryDraft.value
    if (await loadSummaryIntoView(false)) {
      summarySavedDraft.value = savedText
      summaryDraft.value = savedText
      summaryMessage.value = summaryOutputMessage(updated.outputStatus) || '总结已保存在本机。'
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
watch(() => [insightProject.value, insightView.value?.scope.scopeRef, activeCheck.value?.session, live.value, canShowInsights.value], () => {
  evidenceRequest++
  evidence.value = evidencePoint.value = undefined
  evidenceOrigin = undefined
  evidenceError.value = ''
})
const projectName = ref('')
const createDialog = ref<HTMLDialogElement>()
const sidebar = ref(true)
type ThemeMode = 'system' | 'light' | 'dark'
const themeMode = ref<ThemeMode>('system')
const themeMedia = typeof window === 'undefined' ? undefined : window.matchMedia('(prefers-color-scheme: dark)')
function applyTheme() {
  if (typeof document === 'undefined') return
  const dark = themeMode.value === 'dark' || (themeMode.value === 'system' && Boolean(themeMedia?.matches))
  document.documentElement.dataset.theme = dark ? 'dark' : 'light'
  document.documentElement.dataset.themeMode = themeMode.value
}
try {
  const savedTheme = localStorage.getItem('knowrift-theme')
  if (savedTheme === 'system' || savedTheme === 'light' || savedTheme === 'dark') themeMode.value = savedTheme
} catch { /* Use system theme when storage is unavailable. */ }
watch(themeMode, mode => {
  try { localStorage.setItem('knowrift-theme', mode) } catch { /* Theme still applies for this session. */ }
  applyTheme()
})
function followSystemTheme() { if (themeMode.value === 'system') applyTheme() }
applyTheme()
onMounted(() => themeMedia?.addEventListener('change', followSystemTheme))
onUnmounted(() => themeMedia?.removeEventListener('change', followSystemTheme))
const recentIds = ref<string[]>([])
try {
  const saved = JSON.parse(localStorage.getItem('knowrift-recent-projects') ?? '[]')
  if (Array.isArray(saved)) recentIds.value = saved.filter(id => typeof id === 'string')
} catch { /* Use the default project order. */ }
watch(project, entry => {
  if (!entry) return
  recentIds.value = [entry.projectId, ...recentIds.value.filter(id => id !== entry.projectId)]
  try { localStorage.setItem('knowrift-recent-projects', JSON.stringify(recentIds.value)) } catch { /* Storage unavailable. */ }
}, { flush: 'sync' })

async function openActivity(entry: Project, row: HistoryRow) {
  chooseProject(entry)
  if (project.value?.projectId !== entry.projectId) return
  const { interview, practice, session } = row
  if (interview) openInterview(interview.scope, interview.id, interview.finished)
  else if (practice) openLive(practice.scopeRef, !practice.current)
  else if (session) {
    await openHistory(row.kind)
    if (session.activeDraftId) void restoreActive(session)
    else if (session.status === 'SAVED_INCOMPLETE') void continueSaved(session)
    else void viewSavepoint(session)
  }
}
function newProject() {
  createFailure.value = ''
  createDialog.value?.showModal()
}
function cancelCreation() {
  if (creating.value || choosingProjectFolder.value) return
  createDialog.value?.close()
  projectName.value = ''
  projectFolder.value = undefined
}
const creating = ref(false)
const createFailure = ref('')
const projectFolder = ref<ProjectFolderSelection>()
const choosingProjectFolder = ref(false)
const outputFolder = ref<string | null>(null)
const outputError = ref('')
let creation: { name: string; key: string; token?: string } | undefined
watch(() => project.value?.projectId, async (projectId, _prior, cleanup) => {
  let current = true
  cleanup(() => { current = false })
  outputFolder.value = null
  outputError.value = ''
  if (!projectId) return
  try {
    const folder = await projectOutputFolder(projectId)
    if (current) outputFolder.value = folder
  } catch (error) {
    if (current) outputError.value = materialMessage(error)
  }
})
async function selectProjectFolder() {
  if (choosingProjectFolder.value || creating.value) return
  choosingProjectFolder.value = true
  createFailure.value = ''
  try {
    const selected = await pickProjectFolder()
    if (selected) projectFolder.value = selected
  } catch (error) {
    createFailure.value = materialMessage(error)
  } finally { choosingProjectFolder.value = false }
}
async function openProjectOutput() {
  const projectId = project.value?.projectId
  if (!projectId) return
  outputError.value = ''
  try { await projectOutputFolder(projectId,true) }
  catch (error) {
    if (project.value?.projectId === projectId) outputError.value = materialMessage(error)
  }
}

async function addProject() {
  const name = projectName.value.trim()
  if (!name || choosingProjectFolder.value || !canLeaveSummary()) return
  creating.value = true
  createFailure.value = ''
  try {
    const token = projectFolder.value?.token
    if (creation?.name !== name || creation.token !== token) creation = { name, token, key: crypto.randomUUID() }
    const created = await createProject(name, creation.key, token)
    showProject(created)
    createDialog.value?.close()
    projectName.value = ''
    projectFolder.value = undefined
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
  taskTimer = setInterval(() => void refreshTasks(), 1500)
})
onUnmounted(() => {
  mounted = false
  clearInterval(timer)
  clearInterval(taskTimer)
})
</script>

<template>
  <main :class="{ focused: activeCheck || live, collapsed: !sidebar, 'with-insights': canShowInsights && insightOpen && !compact, 'wide-practice': Boolean(activeCheck || (live && !live.review)) && !compact }">
    <aside v-if="!activeCheck && !live && sidebar" class="workspace-sidebar">
      <div class="brand"><img src="./brand.png" alt="" width="36" height="36" />知隙 <span>Knowrift</span></div>
      <template v-if="workspace.phase === 'ready'">
        <nav aria-label="工作区导航">
          <button class="sidebar-home" :disabled="navigating" :aria-current="!project && !showingSettings ? 'page' : undefined" @click="chooseProject()"><Glyph name="home" />工作台</button>
          <button class="sidebar-create" :disabled="navigating" @click="newProject"><Glyph name="plus" />新建项目</button>
        </nav>
        <h2 class="shelf">我的项目 <small>{{ workspace.projects.length }}</small></h2>
        <ul class="project-list" aria-label="本机项目">
          <li v-for="entry in workspace.projects" :key="entry.projectId">
            <button :disabled="navigating" :title="entry.name" :aria-current="!showingSettings && project?.projectId === entry.projectId ? 'page' : undefined" @click="chooseProject(entry)">
              <Glyph name="folder" /><span>{{ entry.name }}</span>
            </button>
          </li>
        </ul>
        <small v-if="!workspace.projects.length" class="empty-side">暂无项目</small>
        <button class="settings-link" :disabled="navigating" :aria-current="showingSettings ? 'page' : undefined"
                @click="showingSettings = !showingSettings"><Glyph name="settings" />{{ showingSettings ? '返回工作区' : '打开模型设置' }}</button>
        <label class="theme-control"><Glyph name="moon" /><span>外观</span>
          <select v-model="themeMode" aria-label="外观主题">
            <option value="system">跟随系统</option>
            <option value="light">浅色</option>
            <option value="dark">深色</option>
          </select>
        </label>
      </template>
    </aside>
    <aside v-if="!compact && (activeCheck || (live && !live.review))" class="practice-rail" aria-label="本轮导航">
      <div class="brand"><img src="./brand.png" alt="" width="38" height="38" />知隙 <span>Knowrift</span></div>
      <div class="practice-rail-heading"><Glyph name="list" /><h2>本轮进度</h2></div>
      <template v-if="activeCheck">
        <ol v-if="dailyProgress?.items.length" class="rail-steps">
          <li v-for="(item, index) in dailyProgress.items" :key="index"
              :aria-current="dailyProgress.current === index + 1 && !dailyProgress.finished ? 'step' : undefined">
            <span class="rail-number" aria-hidden="true">{{ index + 1 }}</span>
            <div><strong>{{ item }}</strong>
              <small v-if="dailyProgress.finished || (dailyProgress.current ?? 0) > index + 1">已完成</small>
              <small v-else-if="dailyProgress.current === index + 1">{{ dailyProgress.followUp ? `追问 ${dailyProgress.followUp} / 2` : '当前题' }}</small>
              <small v-else>待作答</small>
            </div>
          </li>
        </ol>
        <p v-else class="rail-note">资料就绪后显示题目进度。</p>
        <p class="rail-note">追问仍属于当前题。保存并退出后，可从历史继续。</p>
      </template>
      <template v-else-if="live?.interview">
        <p class="rail-note">面试模拟 · 3 道主问题，每题最多追问一次。</p>
        <p class="rail-note">可随时保存退出。结束面试后查看回答、点评与资料依据。</p>
      </template>
      <template v-else>
        <p class="rail-note">DeepSeek 逐题练习。可在中间查看题号和本段原文。</p>
        <p class="rail-note">发送原文或回答前会要求确认。</p>
      </template>
    </aside>
    <section ref="desk" class="desk" :class="{ 'practice-desk': activeCheck || live }" aria-labelledby="title">
      <header class="desk-header">
        <button v-if="!activeCheck && !live" class="icon-only" :aria-label="sidebar ? '收起侧栏' : '展开侧栏'" :aria-expanded="sidebar" @click="sidebar = !sidebar"><Glyph name="side" /></button>
        <img v-else src="./brand.png" alt="" width="26" height="26" />
        <button v-if="!activeCheck && !live && (project || showingSettings)" class="crumb" :disabled="navigating" @click="chooseProject()">工作台</button>
        <Glyph v-if="!activeCheck && !live && (project || showingSettings)" name="arrow" />
        <h1 id="title">{{ activeCheck ? (project?.name || '知隙') : showingSettings ? '模型设置' : project ? project.name : '工作台' }}</h1>
        <button class="runtime-toggle" popovertarget="runtime" title="运行状态" :class="{ online: workspace.phase === 'ready' }">{{ coreLabel }}</button>
        <button v-if="workspace.phase === 'ready'" class="tasks-trigger" type="button" popovertarget="preparation-tasks"
          :aria-label="activeTaskCount ? `后台任务，${activeTaskCount} 个进行中` : undefined" @click="refreshTasks">
          <Glyph name="list" />后台任务<span v-if="activeTaskCount" class="tasks-count" aria-hidden="true">{{ activeTaskCount }}</span>
        </button>
        <button v-if="canShowInsights" ref="insightTrigger" class="insight-trigger" :aria-expanded="insightOpen && (!compact || !evidence)" :disabled="compact && !!evidence" @click="toggleInsights(!insightOpen)"><Glyph name="graph" />学习洞察</button>
      </header>
      <div id="preparation-tasks" ref="taskPanel" popover class="task-popover">
        <PreparationTaskPanel :tasks="tasks" :name="id => workspace.projects.find(p => p.projectId === id)?.name ?? '项目不可用'"
          :error="taskError" :can-open="!activeCheck && (!live || Boolean(liveTask && !live.interview && !live.review && taskActive(liveTask)))"
          @open="openTask" @pause="pauseTask" @close="taskPanel?.hidePopover()" />
      </div>
      <div v-if="evidence && !('fragments' in evidence)" ref="evidenceTarget" tabindex="-1" @keydown.esc.stop.prevent="closeEvidence">
        <MaterialDetail :key="evidence.revisionId" :project-id="insightProject" :material="evidence"
                        initial="source" @close="closeEvidence" />
      </div>
      <article v-else-if="evidence" ref="evidenceTarget" tabindex="-1" class="material-original evidence-reader"
               aria-labelledby="evidence-title" @keydown.esc.stop.prevent="closeEvidence">
        <header class="project-actions">
          <div><small>{{ previewFormat === 'pdf' || previewFormat === 'word' ? '文件依据' : '资料原文' }}</small><h2 id="evidence-title">{{ evidence.displayName }}</h2></div>
          <div class="project-actions">
            <button v-if="previewFormat === 'pdf' || previewFormat === 'word'" class="secondary" type="button"
                    :disabled="externalBusy" @click="openEvidenceFile">{{ previewFormat === 'pdf' ? '打开 PDF 原件' : '打开 Word 原件' }}</button>
            <button class="secondary" type="button" @click="closeEvidence">关闭原文</button>
          </div>
        </header>
        <p v-if="externalStatus" role="status">{{ externalStatus }}</p>
        <EvidencePdfPage v-if="evidenceLocation?.pdfPage" :project="insightProject"
                         :revision="evidence.revisionId" :page="evidenceLocation.pdfPage" />
        <section v-for="fragment in evidence.fragments" :key="fragment.fragmentId">
          <h3>{{ fragment.fragmentId === evidencePoint?.fragment && evidenceLocation
            ? evidenceLocation.label : fragment.headingPath.join(' / ') || '正文' }}</h3>
          <MarkdownReader v-if="previewFormat === 'markdown'" :image-origin="fragment.imageOrigin"
                          :text="fragment.body" :project="insightProject" :revision="evidence.revisionId"
                          :first-line="fragment.lineStart" :citation="fragment.fragmentId === evidencePoint?.fragment ? evidenceLocation?.match : undefined" />
          <template v-else-if="fragment.fragmentId === evidencePoint?.fragment && evidenceExcerpt">
            <pre>{{ evidenceExcerpt.before }}<mark>{{ evidenceExcerpt.text }}</mark>{{ evidenceExcerpt.after }}</pre>
            <button v-if="evidenceExcerpt.shortened" class="secondary" type="button" :aria-expanded="evidenceExpanded"
                    @click="evidenceExpanded = !evidenceExpanded">{{ evidenceExpanded ? '只看引文附近' : '展开整个片段' }}</button>
          </template>
          <pre v-else>{{ fragment.body }}</pre>
        </section>
      </article>
      <div v-show="!evidence" class="desk-content">
      <p v-if="host.state === 'failed'" class="notice">未能读取宿主版本，请重新检查或重启桌面程序。</p>
      <p v-else-if="host.state === 'preview'" class="notice">请打开桌面程序检查宿主连接。</p>
      <p v-else-if="workspace.phase === 'starting'" class="notice">正在检查数据库并启动核心服务…</p>
      <p v-else-if="workspace.phase !== 'ready'" class="notice">{{ reason }}</p>
      <DailyCheck v-if="activeCheck" :key="activeCheck.session" :project="activeCheck.project" :session="activeCheck.session"
                  :ready="workspace.phase === 'ready'" @exit="exitCheck" @insights="insightRefresh++" @progress="dailyProgress = $event" />
      <ModelSettings v-if="workspace.phase === 'ready' && showingSettings" />
      <InterviewPractice v-if="project && live?.interview" :project-id="project.projectId" :scope-ref="live.scope"
                         :round-id="live.roundId" @exit="leaveInterview" />
      <LivePractice v-else-if="project && live" :project-id="project.projectId" :scope-ref="live.scope"
                    :key="project.projectId + '/' + live.scope" :task="liveTask"
                    :review="live.review" :initial-index="live.index" :initial-retest="live.retest" @exit="leaveLive" @insights="insightRefresh++"
                    @task="rememberTask" @tasks="openTasks" />
      <template v-if="workspace.phase === 'ready' && !showingSettings && !activeCheck && !live">
        <nav v-if="project" class="project-actions tabs" aria-label="项目视图">
          <button type="button" :aria-pressed="!historyMode" :disabled="navigating" @click="historyMode && chooseProject(project)"><Glyph name="folder" />{{ historyMode ? '返回项目' : '项目资料' }}</button>
          <button type="button" :aria-pressed="historyMode" :disabled="navigating" @click="!historyMode && openHistory()"><Glyph name="history" />历史记录</button>
          <button v-if="outputFolder" type="button" :title="outputFolder" @click="openProjectOutput"><Glyph name="folder" />打开知隙输出</button>
        </nav>
        <ProjectLibrary v-else :projects="workspace.projects" :recent="recentIds" :busy="navigating"
                        @create="newProject" @open="chooseProject" @activity="openActivity" />
        <div v-if="project && outputError" class="project-actions project-output-choice">
          <p v-if="outputError" class="feedback failed" role="alert">{{ outputError }}</p>
        </div>
        <ProjectMaterials v-if="project && !historyMode" :key="project.projectId" :project="project" @interview="openInterview" @live="openLive" @scope="readScope" @material="currentMaterial = $event" />
        <section v-if="project && historyMode" aria-label="历史记录" class="session-history">
          <div class="history-tools">
            <div class="history-switch" role="group" aria-label="记录类型">
              <button type="button" :aria-pressed="historyKind === 'daily'" @click="changeHistory('daily')">检验历史</button>
              <button type="button" :aria-pressed="historyKind === 'interview'" @click="changeHistory('interview')">面试历史</button>
            </div>
            <label class="history-search">
              <Glyph name="search" />
              <input type="search" v-model="historyQuery" aria-label="搜索历史记录" placeholder="按名称、日期或时间搜索" />
            </label>
          </div>
          <p v-if="historyLoading" role="status">正在读取历史记录…</p>
          <p v-if="historyFailure" class="feedback failed" role="alert">{{ historyFailure }}</p>
          <p v-if="!historyLoading" class="notice" role="status">{{ historyQuery.trim() ? '匹配' : '共' }} {{ filtered.length }} 条 · 最新在前</p>
          <ul v-if="visibleRecords.length" :aria-label="historyKind === 'daily' ? '检验历史' : '面试历史'">
            <li v-for="{ key, name, date, interview, practice: row, session: entry } in visibleRecords" :key="key" class="project-actions">
              <div class="history-info">
                <strong>{{ name }}</strong>
                <template v-if="interview"> · {{ interview.finished ? '已结束' : '待继续' }}</template>
                <template v-else-if="row"> · DeepSeek · 范围 {{ row.version }}</template>
                <template v-else-if="entry"> · {{ entry.status === 'SAVED_INCOMPLETE' ? '未完成' : entry.status === 'RECOVERABLE' ? '可恢复' : entry.status === 'CHECK_RECEIPT' ? '需核对回执' : '已结束' }}</template>
                <small>{{ date }}<template v-if="interview"> · 已回答 {{ interview.count }} 次（含追问）</template></small>
                <template v-if="row">
                  <small>{{ row.done === row.total ? '已完成' : `待续 ${row.total - row.done} 题` }} {{ row.done }}/{{ row.total }} · 首答正确 {{ row.correct }} 题 · 纠正 {{ row.fixed }} 题{{ row.current ? '' : ' · 旧范围' }}</small>
                  <details v-if="row.metrics || row.retested" class="history-metrics">
                    <summary>检验详情</summary>
                    <small v-if="row.retested">复测正确 {{ row.retestCorrect }}/{{ row.retested }} 题</small>
                    <small v-if="row.metrics">必备要点覆盖率无法可靠计算 · 答对题比例 {{ row.metrics.supportedQuestionRate.available ? `${(row.metrics.supportedQuestionRate.ratio! * 100).toFixed(0)}%（${row.metrics.supportedQuestionRate.numerator}/${row.metrics.supportedQuestionRate.denominator}）` : '无法计算' }} · 清单进度 {{ row.metrics.checklistProgress.numerator }}/{{ row.metrics.checklistProgress.denominator }} · 追问 {{ row.metrics.followUpCount.value }} 次</small>
                    <small v-if="row.metrics">逐题用时与本轮用时 {{ row.metrics.questionElapsedMs.available && row.metrics.roundElapsedMs.available ? '已记录' : '既有数据缺少可靠计时' }} · 独立作答 {{ row.metrics.answerModes.independent }} 次 · 辅助作答 {{ row.metrics.answerModes.assisted }} 次</small>
                  </details>
                </template>
              </div>
              <button v-if="interview" class="secondary" :disabled="historyLoading" @click="openInterview(interview.scope,interview.id,interview.finished)">
                {{ interview.finished ? '查看面试复盘' : '继续面试' }}
              </button>
              <template v-if="row">
                <button class="secondary" :disabled="historyLoading" @click="openLive(row.scopeRef,true)">只读查看</button>
                <button v-if="row.current" :disabled="historyLoading" @click="openLive(row.scopeRef)">{{ row.done < row.total ? '继续此检验' : '纠错与总结' }}</button>
              </template>
              <template v-if="entry">
                <button v-if="entry.headSavepointId" class="secondary" :disabled="historyLoading" @click="viewSavepoint(entry)">{{ row ? '查看保存点' : '只读查看' }}</button>
                <button v-if="entry.activeDraftId && !row?.current" class="secondary" :disabled="historyLoading" @click="restoreActive(entry)">恢复草稿</button>
                <button v-if="entry.status === 'SAVED_INCOMPLETE' && entry.headSavepointId && !row?.current"
                        :disabled="historyLoading" @click="continueSaved(entry)">继续此检验</button>
              </template>
            </li>
          </ul>
          <p v-else-if="!historyLoading && !historyFailure" class="insight-note">{{ historyQuery.trim() ? '没有匹配的历史记录，请换个名称或时间试试。' : historyKind === 'daily' ? '暂无检验记录。' : '暂无面试记录。' }}</p>
          <div v-if="filtered.length > pageSize" class="project-actions history-pages">
            <button class="secondary" :disabled="!historyPage" @click="historyPage--">上一页</button>
            <small>第 {{ historyPage + 1 }} / {{ Math.ceil(filtered.length / pageSize) }} 页</small>
            <button class="secondary" :disabled="(historyPage + 1) * pageSize >= filtered.length" @click="historyPage++">下一页</button>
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
            <section v-if="!viewedSavepoint.progressOnly" class="summary-editor" aria-label="本地 Markdown 总结">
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
      <div class="diagnostics" id="runtime" popover="auto">
      <strong>运行状态</strong>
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
      </div>
      </div>
    </section>
    <dialog ref="createDialog" class="create-dialog" aria-labelledby="create-title" @cancel.prevent="cancelCreation">
      <form @submit.prevent="addProject">
        <header><h2 id="create-title">新建项目</h2>
          <button type="button" class="secondary icon-only" aria-label="关闭" :disabled="creating || choosingProjectFolder" @click="cancelCreation"><Glyph name="close" /></button>
        </header>
        <label>项目名称<input autofocus aria-label="项目名称" v-model="projectName" maxlength="120" required
          :disabled="creating || choosingProjectFolder" placeholder="例如操作系统" /></label>
        <div class="project-actions project-output-choice">
          <button type="button" class="secondary" :disabled="creating || choosingProjectFolder" @click="selectProjectFolder">
            <Glyph name="folder" />{{ projectFolder ? '更换项目文件夹' : '选择项目文件夹（可选）' }}
          </button>
          <button v-if="projectFolder" type="button" class="secondary" :disabled="creating || choosingProjectFolder" @click="projectFolder = undefined">取消选择</button>
          <p class="notice">{{ projectFolder?.path ?? '选定文件夹后，总结和导出会保存到里面的「知隙输出」。' }}</p>
        </div>
        <p v-if="createFailure" class="feedback failed" role="alert">{{ createFailure }}</p>
        <footer>
          <button type="button" class="secondary" :disabled="creating || choosingProjectFolder" @click="cancelCreation">取消</button>
          <button type="submit" :disabled="creating || choosingProjectFolder || !projectName.trim()">{{ creating ? '创建中…' : '创建项目' }}</button>
        </footer>
      </form>
    </dialog>
    <dialog v-if="canShowInsights" :ref="setDrawer"
               class="insight-shell" :class="{ 'insight-modal': compact || graphExpanded, 'insight-expanded': graphExpanded }"
               aria-labelledby="insight-title" @cancel.prevent="cancelInsights">
      <StudyInsights :project="insightProject" :scope="insightView?.scope" :materials="insightView?.materials ?? []"
                     :current-material="currentMaterial" :expanded="graphExpanded" :retest-busy="retestBusy" :retest-error="retestError"
                     :changed="editedScope" :refresh="insightRefresh" :practicing="Boolean(activeCheck || live)" :source-error="evidenceError"
                     @close="toggleInsights(false)" @source="openEvidence" @review="openInsightReview"
                     :can-start-daily="canStartDailyFromInsights"
                     @retest="retestInsight" @expand="graphExpanded = $event" @start-daily="startDailyFromInsights" />
    </dialog>
  </main>
</template>
