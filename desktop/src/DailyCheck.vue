<script setup lang="ts">
import Glyph from "./Glyph.vue"
import { assistanceLabel, checkHint, findingLabel } from './bridge/checks'
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { reviewCheck, answerReceipt, pendingAnswer, progressCheck, readRetryReceipt, retryEvaluation, submitAnswer, type ReceiptState } from './bridge/checks'
import { checkItems, clock, edit, follow, pauseCheck, present, readCheck, target, type CheckPair, type DailyProgress } from './bridge/checks'
import { closeDraft, readOperationReceipt } from './bridge/session-lifecycle'

const props = defineProps<{ project: string; session: string; ready: boolean }>()
const emit = defineEmits<{ exit: []; insights: []; progress: [value: DailyProgress] }>()
const pair = ref<CheckPair>()
const items = ref<string[]>([])
const editor = ref<HTMLTextAreaElement>()
const scrollBody = ref<HTMLElement>()
watch(() => pair.value?.visible.visibleQuestionId, () => {
  if (scrollBody.value) scrollBody.value.scrollTop = 0
}, { flush: 'post' })
const text = ref('')
const elapsed = ref(0)
const connected = ref(false)
const failure = ref('')
const saving = ref(false)
const saved = ref('')
const lock = ref<'CHECKING' | 'SUBMITTING' | ReceiptState['status']>('CHECKING')
const accepted = ref('')
const retryBusy = ref(false)
const progressBusy = ref(false)
const evaluationMessage = ref('')
const retryKey = ref('')
const progressKey = ref('')
const showExitChoices = ref(false)
const exitChoices = ref<HTMLElement>()
watch(showExitChoices, (open) => {
  if (open) exitChoices.value?.focus()
}, { flush: 'post' })
const lifecycleBusy = ref(false)
const lifecycleMessage = ref('')
const hintBusy = ref(false)
const hintText = ref('')
const hintElement = ref<HTMLElement>()
let closeIntent: { identity: string; key: string; operation: 'SAVE' | 'DISCARD' } | undefined
const retryReceiptPending = ref(false)
const retryFrozen = ref<{ scope: string; key: string }>()
let receiptEpoch = 0
let querying = false
let editorEpoch = 0
const canSubmit = computed(() => lock.value === 'NONE' && connected.value && props.ready
  && !!text.value.trim() && text.value === saved.value && !saving.value && !hintBusy.value
  && pair.value?.snapshot.session.presentation.phase === 'ANSWERING'
  && pair.value.visible.allowedActions.includes('SUBMIT'))
let storedText = ''
let inputVersion = 0
let identity = ''
let composition = false
let compositionEnded = 0
let disposed = false
let timer: ReturnType<typeof setInterval>
let busy = false
let reread = true
let stream = 0
let streaming = false
let online = false
let pending: { key: string; text: string; version: number } | undefined
let showing: { identity: string; key: string } | undefined

function disarm() {
  connected.value = false
  reread = true
  streaming = false
  online = false
  stream++
  void pauseCheck()
}

function install(incoming: CheckPair) {
  const current = pair.value
  const { session, coreInstanceId } = incoming.snapshot
  const presentation = session.presentation
  if (session.sessionId !== props.session) return
  const visibleInput = incoming.visible.input ?? {
    segmentId: '', inputVersion: 0, kind: session.status === 'COMPLETED' || presentation.phase === 'ENDED' ? 'ENDED' : 'NONE', text: '',
  }
  if (current && current.snapshot.coreInstanceId === coreInstanceId
      && session.checkpointVersion < current.snapshot.session.checkpointVersion) return
  const scope = target(incoming, props.project).scope
  const scopeIdentity = JSON.stringify([scope, visibleInput.segmentId])
  const newQuestion = scopeIdentity !== identity
  if (!newQuestion && visibleInput.inputVersion < inputVersion) return
  const dirty = text.value !== storedText
  if (JSON.stringify(incoming.visible.feedback) !== JSON.stringify(pair.value?.visible.feedback)) emit('insights')
  pair.value = incoming
  if (newQuestion) {
    hintText.value = ''
    lock.value = 'NONE'
    accepted.value = ''
    evaluationMessage.value = ''
    retryKey.value = ''
    progressKey.value = ''
    retryReceiptPending.value = false
    retryFrozen.value = undefined
  }
  if (incoming.visible.hint?.state === 'SHOWN' && incoming.visible.hint.text) hintText.value = incoming.visible.hint.text
  if (visibleInput.kind === 'ACCEPTED') {
    lock.value = 'ACCEPTED'
    text.value = visibleInput.text ?? (newQuestion ? '' : text.value)
    const attempt = incoming.visible.currentAttempt ?? session.currentAttempt
    if (attempt && (!attempt.answerId || attempt.answerId === (incoming.visible.answerId ?? session.answerId))) evaluationMessage.value = attempt.state === 'COMPLETED' ? '评价已完成'
      : ['FAILED', 'TIMED_OUT', 'CANCELLED'].includes(attempt.state) ? '评价未完成' : '评价进行中'
  }
  elapsed.value = newQuestion ? presentation.elapsedMs : Math.max(elapsed.value, presentation.elapsedMs)
  const advanced = inputVersion < visibleInput.inputVersion
  const wasAccepted = pending && pending.version + 1 === visibleInput.inputVersion
    && pending.text === visibleInput.text
  if (visibleInput.kind === 'TEXT' && (newQuestion || (!composition && (!dirty || (advanced && !wasAccepted))))) {
    text.value = visibleInput.text ?? ''
  }
  if (newQuestion || inputVersion !== visibleInput.inputVersion) pending = undefined
  if (newQuestion) composition = false
  identity = scopeIdentity
  storedText = visibleInput.text ?? ''
  saved.value = storedText
  inputVersion = visibleInput.inputVersion
}

function applyReceipt(result: ReceiptState) {
  const current = pair.value
  if (result.questionId && current && (current.visible.visibleQuestionId !== result.questionId
      || current.snapshot.session.presentation.presentationId !== result.presentationId)) return
  if (result.status === 'REJECTED' || result.status === 'NONE') {
    lock.value = 'NONE'
    reread = true
    if (result.status === 'REJECTED') failure.value = '原请求未接收，请核对后重新确认。'
    return
  }
  lock.value = result.status
  // A fresh receipt or an authorized recovery choice supersedes the stale offline message.
  if (result.status !== 'PENDING') failure.value = ''
  if (result.text !== undefined && current && current.visible.visibleQuestionId === result.questionId
      && current.snapshot.session.presentation.presentationId === result.presentationId) text.value = result.text
  if (result.duration !== undefined && current && current.visible.visibleQuestionId === result.questionId
      && current.snapshot.session.presentation.presentationId === result.presentationId) elapsed.value = result.duration
  if (result.status === 'OTHER_ANSWER') {
    accepted.value = result.receipt?.status === 'INCOMPLETE' ? '评价未完成，已超时' : '等待评价'
    reread = true
  }
  if (result.status === 'ACCEPTED') {
    accepted.value = result.receipt?.currentAttempt?.state === 'TIMED_OUT' ? '评价未完成，已超时' : '等待评价'
    reread = true
  }
}

async function reconcile(action: 'READ' | 'CONTINUE' | 'DISCARD_EXPIRED' = 'READ') {
  if (querying || disposed || !props.ready) return
  querying = true
  const epoch = editorEpoch
  try {
    const stamp = ++receiptEpoch
    let result = await answerReceipt(props.project, props.session, action)
    if (action === 'CONTINUE' && result.status === 'PENDING') {
      result = await answerReceipt(props.project, props.session, 'READ')
    }
    if (!disposed && stamp === receiptEpoch && epoch === editorEpoch) {
      const before = pair.value
      applyReceipt(result)
      if (result.status === 'ACCEPTED' && before && before.visible.visibleQuestionId === result.questionId
          && before.snapshot.session.presentation.presentationId === result.presentationId) {
        await answerReceipt(props.project, props.session, 'FINISH')
        const after = pair.value
        if (disposed || stamp !== receiptEpoch || !after || after.visible.visibleQuestionId !== result.questionId
            || after.snapshot.session.presentation.presentationId !== result.presentationId) return
        reread = true
      }
    }
  } catch {
    if (!disposed) lock.value = 'PENDING'
  } finally { querying = false }
}

async function retryEvaluationNow() {
  const current = pair.value
  const attempt = current?.visible.currentAttempt ?? current?.snapshot.session.currentAttempt
  const answer = current?.visible.answerId ?? current?.snapshot.session.answerId
  if (!current || !attempt?.retryable || !answer || retryBusy.value || progressBusy.value) return
  retryBusy.value = true
  const scope = [props.project, props.session, current.snapshot.session.draftId, current.snapshot.session.contentVersion,
    current.visible.visibleQuestionId, current.snapshot.session.presentation.presentationId, answer, attempt.attemptId].join('|')
  const key = retryFrozen.value?.scope === scope ? retryFrozen.value.key
    : retryKey.value.startsWith(scope + '|') ? retryKey.value.slice(scope.length + 1) : crypto.randomUUID()
  retryKey.value = scope + '|' + key
  retryFrozen.value = { scope, key }
  const stamp = ++receiptEpoch
  const answerId = answer
  const questionId = current.visible.visibleQuestionId
  const presentationId = current.snapshot.session.presentation.presentationId
  try {
    let result
    if (retryReceiptPending.value) {
      const receipt = await readRetryReceipt(current, props.project, key)
      if ('receiptStatus' in receipt) {
        retryReceiptPending.value = true
        evaluationMessage.value = receipt.receiptStatus === 'NOT_FOUND'
          ? '未找到重试回执；请刷新核对当前状态后再决定是否重试。' : '正在核对重试回执'
        return
      }
      if (receipt.answerId !== answerId || receipt.attemptId.length === 0
          || (receipt.currentAttempt?.answerId && receipt.currentAttempt.answerId !== answerId)) return
      result = receipt
    } else {
      result = await retryEvaluation(current, props.project, key)
    }
    const afterRetry = pair.value
    if (disposed || stamp !== receiptEpoch || !afterRetry || afterRetry.visible.visibleQuestionId !== questionId
        || afterRetry.snapshot.session.presentation.presentationId !== presentationId
        || (afterRetry.visible.answerId ?? afterRetry.snapshot.session.answerId) !== answerId) return
    evaluationMessage.value = '评价进行中'
    reread = true
    const receipt = await readRetryReceipt(current, props.project, key)
    const latest = pair.value
    if (disposed || stamp !== receiptEpoch || !latest || latest.visible.visibleQuestionId !== questionId
        || latest.snapshot.session.presentation.presentationId !== presentationId
        || (latest.visible.answerId ?? latest.snapshot.session.answerId) !== answerId) return
    if ('receiptStatus' in receipt) {
      retryReceiptPending.value = true
      evaluationMessage.value = receipt.receiptStatus === 'NOT_FOUND' ? '重试结果尚未确认' : '正在核对重试回执'
    } else if (receipt.answerId === answerId && receipt.attemptId === result.attemptId
        && (!receipt.currentAttempt?.answerId || receipt.currentAttempt.answerId === answerId)) {
      retryReceiptPending.value = false
      const status = receipt.currentAttempt?.state
      evaluationMessage.value = status === 'COMPLETED' ? '评价已完成'
        : status && ['FAILED', 'TIMED_OUT', 'CANCELLED'].includes(status) ? '评价未完成' : '评价进行中'
    }
    await pulse()
  } catch {
    if (!disposed && stamp === receiptEpoch) {
      retryReceiptPending.value = true
      evaluationMessage.value = '重试结果尚未确认，正在只读核对回执。'
      try {
        const receipt = await readRetryReceipt(current, props.project, key)
        const latest = pair.value
        if (!disposed && stamp === receiptEpoch && latest
            && latest.visible.visibleQuestionId === questionId
            && latest.snapshot.session.presentation.presentationId === presentationId
            && (latest.visible.answerId ?? latest.snapshot.session.answerId) === answerId) {
          if ('receiptStatus' in receipt) {
            retryReceiptPending.value = true
            evaluationMessage.value = receipt.receiptStatus === 'NOT_FOUND'
              ? '未找到重试回执，请刷新核对当前状态。' : '正在核对重试回执'
          } else if (receipt.answerId === answerId) {
            retryReceiptPending.value = true
            const status = receipt.currentAttempt?.state
            evaluationMessage.value = status === 'COMPLETED' ? '评价已完成'
              : status && ['FAILED', 'TIMED_OUT', 'CANCELLED'].includes(status) ? '评价未完成，结果已核对'
                : '评价进行中，结果已核对'
          }
        }
      } catch {
        if (!disposed && stamp === receiptEpoch) evaluationMessage.value = '重试结果未知，请稍后核对回执。'
      }
    }
  } finally { retryBusy.value = false }
}

const objection = ref('')
const reviewAnswer = ref('')
const reviewNotice = ref('')
const conclusions: Record<string,string> = { COMPLETE:'已覆盖', INCOMPLETE:'不完整', ASSISTED:'辅助作答', UNRESOLVED:'待核对', INCORRECT:'有错误', UNCERTAIN:'待确认' }
async function reviewLocal() {
  const current = pair.value
  const selected = current?.visible.reviews?.find(r => r.answer === reviewAnswer.value)
  if (!current || !selected || !objection.value.trim() || progressBusy.value) return
  progressBusy.value = true
  reviewNotice.value = ''
  try {
    await reviewCheck(current, props.project, selected.answer, selected.evaluation, objection.value.trim())
    const updated = await readCheck(props.project, props.session)
    if (disposed) return
    install(updated)
    const result = updated.visible.reviews?.find(r => r.answer === selected.answer)
    reviewNotice.value = '复核后 · ' + (conclusions[result?.conclusion ?? ''] ?? '请刷新核对') + '。保存退出会保留本次复核，放弃本轮将回到上次保存点。'
    objection.value = ''
  } catch { reviewNotice.value = '复核未确认，请刷新并核对采用版本。' }
  finally { progressBusy.value = false }
}

async function nextQuestion() {
  const current = pair.value
  const answer = current?.visible.answerId ?? current?.snapshot.session.answerId
  if (!current || !answer || progressBusy.value || retryBusy.value) return
  progressBusy.value = true
  const stamp = ++receiptEpoch
  const oldQuestion = current.visible.visibleQuestionId
  const oldPresentation = current.snapshot.session.presentation.presentationId
  const oldAnswer = answer
  const scope = [props.project, props.session, current.snapshot.session.draftId, current.snapshot.session.contentVersion,
    oldQuestion, oldPresentation, oldAnswer].join('|')
  const key = progressKey.value.startsWith(scope + '|') ? progressKey.value.slice(scope.length + 1) : crypto.randomUUID()
  progressKey.value = scope + '|' + key
  try {
    await progressCheck(current, props.project, key)
    const afterProgress = pair.value
    if (disposed || stamp !== receiptEpoch || !afterProgress || afterProgress.visible.visibleQuestionId !== oldQuestion
        || afterProgress.snapshot.session.presentation.presentationId !== oldPresentation) return
    const refreshed = await readCheck(props.project, props.session)
    if (disposed || stamp !== receiptEpoch) return
    if (refreshed.snapshot.session.presentation.phase !== 'ENDED'
        && refreshed.visible.visibleQuestionId !== oldQuestion && refreshed.snapshot.session.presentation.presentationId === oldPresentation) {
      throw new Error('PROGRESSION_SNAPSHOT_MISMATCH')
    }
    install(refreshed)
    reread = false
    await pulse()
  } catch {
    if (!disposed && stamp === receiptEpoch) failure.value = '未能推进到下一题，请刷新当前状态后重试。'
  } finally { progressBusy.value = false }
}

const checkFinished = computed(() => pair.value?.snapshot.session.status === 'COMPLETED'
  || pair.value?.snapshot.session.presentation.phase === 'ENDED')
watch([items, checkFinished, () => pair.value?.visible.itemNumber, () => pair.value?.visible.followUpIndex],
  ([list, finished, current, followUp]) => emit('progress', { items: list, finished, current, followUp }),
  { immediate: true })


async function confirmAnswer() {
  const current = pair.value
  if (!current || !canSubmit.value || composition || performance.now() - compositionEnded < 85) return
  lock.value = 'SUBMITTING'
  const epoch = ++editorEpoch
  const original = text.value
  try {
    const result = await submitAnswer(current, props.project, original, inputVersion)
    if (disposed || epoch !== editorEpoch) return
    applyReceipt(result)
  } catch {
    if (disposed || epoch !== editorEpoch) return
    lock.value = 'PENDING'
  }
  await reconcile()
}

async function showHint() {
  const current = pair.value
  if (!current || hintBusy.value || lock.value !== 'NONE' || !connected.value || !props.ready || current.snapshot.session.presentation.phase !== 'ANSWERING' || current.visible.input.kind !== 'TEXT') return
  hintBusy.value = true
  const originalIdentity = identity
  try {
    const requested = await checkHint(current, props.project, crypto.randomUUID(), null, 'REQUEST')
    await checkHint(current, props.project, crypto.randomUUID(), requested.hintId, 'UNRESOLVED')
    if (disposed || identity !== originalIdentity) return
    hintText.value = requested.text
    await nextTick()
    hintElement.value?.scrollIntoView({ block: 'nearest' })
    await new Promise(requestAnimationFrame)
    await new Promise(requestAnimationFrame)
    if (disposed || identity !== originalIdentity || document.hidden || !props.ready || !hintElement.value?.isConnected || hintElement.value.getBoundingClientRect().height === 0) return
    await checkHint(current, props.project, crypto.randomUUID(), requested.hintId, 'SHOWN')
  } catch {
    failure.value = '提示状态尚未确认，请重新查看提示核对。'
  } finally {
    try { if (!disposed) install(await readCheck(props.project, props.session)) } catch { reread = true }
    hintBusy.value = false
  }
}

async function pulse() {
  if (disposed || busy || !props.ready || document.hidden) return
  busy = true
  const generation = stream
  try {
    if (lock.value === 'CHECKING') {
      const frozen = await pendingAnswer()
      if (disposed || generation !== stream) return
      lock.value = frozen ? 'PENDING' : 'NONE'
    }
    if (lock.value === 'PENDING') await reconcile()
    if (reread || !pair.value) {
      const current = await readCheck(props.project, props.session)
      if (disposed || generation !== stream || !props.ready) return
      install(current)
      reread = false
    }
    const current = pair.value
    if (!current) return
    const phase = current.snapshot.session.presentation.phase
    if (phase === 'WAITING') {
      // Material is not ready yet: keep polling without presenting or starting the answer clock.
      reread = true
      failure.value = ''
      return
    }
    const attemptState = (current.visible.currentAttempt ?? current.snapshot.session.currentAttempt)?.state
    if (current.snapshot.session.presentation.phase === 'REVIEWING'
        || (current.visible.input?.kind === 'ACCEPTED' && ['QUEUED', 'RUNNING', 'PENDING'].includes(attemptState ?? ''))) {
      // Worker completion is not guaranteed to produce an SSE event. Keep the accepted answer locked
      // and refresh only while its evaluation is still active.
      reread = true
    }
    const instance = current.snapshot.coreInstanceId
    if (items.value.length === 0) {
      const result = await checkItems(props.project, props.session, instance)
      if (disposed || generation !== stream) return
      items.value = result.items
    }
    if (!streaming) {
      streaming = true
      void follow(props.project, props.session, instance, notification => {
        if (disposed || stream !== generation) return
        if (notification.pair) { install(notification.pair); reread = false }
        else if (notification.online) online = true
        else reread = true
      }).finally(() => {
        if (!disposed && stream === generation) disarm()
      }).catch(() => undefined)
    }
    if (!online || lock.value !== 'NONE') return
    connected.value = true
    if (phase === 'PRESENTING') {
      await nextTick()
      await new Promise(requestAnimationFrame)
      await new Promise(requestAnimationFrame)
      if (disposed || generation !== stream || document.hidden || !props.ready || !editor.value?.isConnected
          || editor.value.disabled || editor.value.getBoundingClientRect().height === 0) return
      if (showing?.identity !== identity) showing = { identity, key: crypto.randomUUID() }
      await present(current, props.project, showing.key)
      reread = true
    } else if (phase === 'ANSWERING') {
      const timed = await clock(current, props.project)
      if (disposed || generation !== stream) return
      elapsed.value = timed.elapsedMs
      if (lock.value !== 'NONE') return
      if (!composition && text.value !== storedText) {
        pending ??= { key: crypto.randomUUID(), text: text.value, version: inputVersion }
        const command = pending
        saving.value = true
        const result = await edit(current, props.project, command.key, command.version, command.text)
        if (disposed || generation !== stream) return
        inputVersion = result.inputVersion
        storedText = command.text
        saved.value = storedText
        pending = undefined
      }
    }
    failure.value = ''
  } catch (error) {
    if (disposed || generation !== stream) return
    if (error === 'STALE_VERSION' || error === 'CONTENT_CONFLICT') {
      pending = undefined
      reread = true
    } else {
      disarm()
      if (lock.value === 'NONE') failure.value = '正在核对连接，题目计时已暂停。'
    }
  } finally {
    saving.value = false
    busy = false
  }
}

function endComposition(event: CompositionEvent) {
  composition = false
  compositionEnded = performance.now()
  text.value = (event.target as HTMLTextAreaElement).value
}
function onKey(event: KeyboardEvent) {
  if (event.isComposing || composition || event.keyCode === 229 || performance.now() - compositionEnded < 85) return
  if (event.key === 'Enter' && event.ctrlKey) {
    event.preventDefault()
    if (!event.repeat) void confirmAnswer()
  }
}
function visibility() {
  if (document.hidden) disarm()
  else void pulse()
}
function pagehide() { void pauseCheck() }
async function exit() {
  showExitChoices.value = true
}
async function leaveCheck(operation: 'SAVE' | 'DISCARD') {
  const current = pair.value
  if (!current || hintBusy.value || lifecycleBusy.value || lock.value === 'PENDING' || lock.value === 'SUBMITTING'
      || lock.value === 'CHECKING' || retryBusy.value || progressBusy.value) return
  lifecycleBusy.value = true
  lifecycleMessage.value = ''
  const original = current.snapshot.session
  const close = async (session: typeof original, retryStale: boolean): Promise<boolean> => {
    const identity = [props.project, props.session, session.draftId, session.contentVersion,
      session.baseSavepointId ?? '', operation].join('|')
    if (closeIntent?.identity !== identity || closeIntent.operation !== operation) {
      closeIntent = { identity, key: crypto.randomUUID(), operation }
    }
    const operationKey = closeIntent.key
    try {
      await closeDraft({ projectId: props.project, sessionId: props.session, draftId: session.draftId,
        expectedContentVersion: session.contentVersion, baseSavepointId: session.baseSavepointId ?? null,
        operation, idempotencyKey: operationKey })
      return true
    } catch (error) {
      const receipt = await readOperationReceipt({ projectId: props.project, sessionId: props.session,
        operation, draftId: session.draftId, idempotencyKey: operationKey }).catch(() => undefined)
      if (receipt?.receiptStatus === 'ACCEPTED') return true
      if (String(error) === 'STALE_VERSION') {
        const refreshed = await readCheck(props.project, props.session).catch(() => undefined)
        if (refreshed && !disposed) {
          install(refreshed)
          const latest = refreshed.snapshot.session
          if (retryStale && receipt?.receiptStatus === 'NOT_FOUND' && operation === 'SAVE'
              && original.answerId && latest.answerId === original.answerId
              && latest.draftId === original.draftId && latest.sessionId === original.sessionId
              && latest.baseSavepointId === original.baseSavepointId && latest.questionId === original.questionId
              && latest.presentation.presentationId === original.presentation.presentationId
              && latest.presentation.phase === original.presentation.phase
              && latest.contentVersion > original.contentVersion) {
            return close(latest, false)
          }
        }
        lifecycleMessage.value = '检验已变化，请核对当前题目后重新确认。'
      } else if (receipt?.receiptStatus === 'NOT_FOUND') {
        lifecycleMessage.value = '未找到退出回执，当前草稿仍保留；可以安全重试。'
      } else {
        lifecycleMessage.value = '退出结果尚未确认，当前草稿仍保留；请稍后核对。'
      }
      reread = true
      return false
    }
  }
  try {
    if (await close(original, true)) {
      closeIntent = undefined
      emit('exit')
    }
  } finally { lifecycleBusy.value = false }
}
watch(() => props.ready, ready => ready ? void pulse() : disarm())
onMounted(() => {
  void pulse()
  timer = setInterval(() => void pulse(), 850)
  document.addEventListener('visibilitychange', visibility)
  window.addEventListener('pagehide', pagehide)
})
onUnmounted(() => {
  disposed = true
  clearInterval(timer)
  document.removeEventListener('visibilitychange', visibility)
  window.removeEventListener('pagehide', pagehide)
  void pauseCheck()
})
</script>

<template>
  <article class="daily-check">
    <header class="question-toolbar">
      <div class="question-heading"><span class="question-logo"><Glyph name="book" /></span>
        <div><h2>日常检验</h2><small>离线练习</small></div>
      </div>
      <div v-if="pair?.visible.itemTotal" class="question-progress">
        <strong>第 {{ pair.visible.itemNumber }} / {{ pair.visible.itemTotal }} 题</strong>
        <progress :max="pair.visible.itemTotal" :value="checkFinished ? pair.visible.itemTotal : Math.max(0,(pair.visible.itemNumber ?? 1)-1)" aria-label="已完成主问题数" />
      </div>
      <button type="button" class="secondary" :disabled="hintBusy || !['NONE', 'ACCEPTED', 'OTHER_ANSWER'].includes(lock)" @click="exit">返回项目</button>
    </header>
    <div ref="scrollBody" class="practice-scroll">
    <div v-if="pair" class="practice-stack">
      <section class="question-card" aria-label="当前题">
        <template v-if="checkFinished">
          <h3 role="status">{{ pair.visible.itemTotal === 1 ? '单题复测已完成' : '两题检验已完成' }}</h3>
          <p>点击「返回项目」，选择「保存并退出」，即可在历史中回看作答并编辑总结。</p>
        </template>
        <template v-else-if="pair.snapshot.session.presentation.phase === 'WAITING'">
          <h3 role="status">等待资料就绪</h3>
          <p class="check-time">所需资料尚未就绪，暂不展示题目，也不开始作答计时。就绪后会自动进入本题。</p>
        </template>
        <template v-else>
        <div class="question-meta">
          <span class="question-tag">{{ pair.visible.followUpIndex ? `追问 ${pair.visible.followUpIndex} / 2` : '主问题' }}</span>
          <span v-if="!['NONE', 'CHECKING'].includes(lock)" class="check-time">本题用时 {{ (elapsed / 1000).toFixed(1) }} 秒</span>
          <span v-else-if="connected" class="check-time">作答计时 {{ (elapsed / 1000).toFixed(1) }} 秒</span>
          <span v-else class="check-time">计时暂停 · {{ (elapsed / 1000).toFixed(1) }} 秒</span>
        </div>
        <details v-if="pair.visible.priorTurns?.length" :key="pair.visible.visibleQuestionId" class="practice-detail prior-turns" open>
          <summary>本题前面的问答</summary>
          <article v-for="turn in pair.visible.priorTurns" :key="turn.id" class="prior-turn">
            <small>{{ turn.ordinal ? `追问 ${turn.ordinal}` : '首问' }}</small>
            <strong>{{ turn.prompt }}</strong>
            <p class="answer-quote">{{ turn.answer }}</p>
            <p v-for="(finding,i) in turn.feedback?.findings" :key="i" class="notice">{{ finding.detail }}</p>
          </article>
        </details>
        <h3 class="question-stem">{{ pair.visible.questionText }}</h3>
        <template v-if="lock === 'NONE' && pair.snapshot.session.presentation.phase === 'ANSWERING' && pair.visible.input?.kind === 'TEXT'">
          <button v-if="pair.visible.hint?.state !== 'SHOWN'" class="secondary" type="button" :disabled="hintBusy || !connected || !ready" @click="showHint"><Glyph name="bulb" />{{ hintBusy ? '正在核对提示…' : '查看提示' }}</button>
          <p v-if="!hintBusy && pair.visible.hint?.state === 'UNRESOLVED'" role="status">展示状态待核对，请重新查看提示。本题暂不计独立作答。</p>
          <p v-else-if="!hintBusy && pair.visible.hint?.state === 'SHOWN'" role="status">已查看提示，本题计为辅助作答。</p>
          <p v-else-if="!hintBusy" class="check-time">查看后本题计为辅助作答。</p>
        </template>
        <p v-if="hintText" ref="hintElement" class="feedback">{{ hintText }}</p>
        <label class="practice-label" v-if="pair.visible.input" for="daily-answer">{{ lock === 'ACCEPTED' ? '已提交的回答（只读）' : '文字作答' }}</label>
        <textarea v-if="pair.visible.input" id="daily-answer" :key="pair.snapshot.session.presentation.presentationId" ref="editor"
                  rows="6" placeholder="在这里输入你的回答…" maxlength="4000" v-model="text" :readonly="lock !== 'NONE' || pair.visible.input?.kind !== 'TEXT'" :disabled="!connected && lock === 'NONE'"
                  @compositionstart="composition = true" @compositionend="endComposition" @keydown="onKey" />
        <section v-if="lock === 'ACCEPTED'" class="question-feedback" aria-label="本题评价">
          <p role="status">回答已接收 · {{ evaluationMessage || accepted || '正在核对评价状态' }}</p>
          <p v-if="pair.visible.feedback?.summary" class="notice">{{ pair.visible.feedback.summary }}</p>
          <ul v-if="pair.visible.feedback?.findings?.length" class="feedback-list">
            <li v-for="(finding, index) in pair.visible.feedback.findings" :key="index">
              <span class="finding-status" :data-state="finding.status">{{ findingLabel(finding.status) }}</span> <span v-if="finding.assistance" class="finding-status">{{ assistanceLabel(finding.assistance) }}</span> {{ finding.detail }}
            </li>
          </ul>
        </section>
        <p v-else-if="lock === 'OTHER_ANSWER'" role="status">本稿未接收。同题已有另一份回答 · {{ accepted }}。返回项目将结束本次提交。</p>
        <p v-else-if="lock === 'CONTINUE'" role="status">核心已重启，原回答未接收。
          <button type="button" @click="reconcile('CONTINUE')">继续原提交</button>
        </p>
        <p v-else-if="lock === 'EXPIRED_BOOT'" role="status">无法核实原开机周期，不能沿用原时限。
          <button type="button" @click="reconcile('DISCARD_EXPIRED')">撤销旧意图并核对稿件</button>
        </p>
        <p v-else-if="lock === 'CONFLICT'" role="status">当前题或稿件已变化，原提交保持锁定。</p>
        <p v-else-if="lock !== 'NONE'" role="status">{{ lock === 'SUBMITTING' ? '正在提交，原稿已锁定' : '正在核对接收结果，原稿已锁定' }}</p>
        </template>
      </section>
      <details class="practice-detail">
        <summary><Glyph name="list" />检验清单与说明</summary>
        <ol><li v-for="item in items" :key="item">{{ item }}</li></ol>
        <p class="notice">共两项主问，每项最多追问两次。回答「不会」可直接转到下一项。离线演示使用固定示例和判定规则。</p>
      </details>
      <details class="practice-detail" v-if="pair.visible.reviews?.length && (checkFinished || lock === 'ACCEPTED')">
        <summary>复核已评价的回答</summary>
        <form class="project-actions" @submit.prevent="reviewLocal">
          <label>选择回答<select v-model="reviewAnswer" required @change="reviewNotice = ''">
            <option v-for="entry in pair.visible.reviews" :key="entry.answer" :value="entry.answer">{{ entry.prompt }} · {{ conclusions[entry.conclusion] }}</option>
          </select></label>
          <label>异议理由<input v-model="objection" required maxlength="300" /></label>
          <button :disabled="progressBusy || !objection.trim() || !reviewAnswer || !connected">按固定规则重新核对</button>
        </form>
        <p class="notice" role="status">{{ reviewNotice || '本地演示会按原资料与评分要点复算，理由随复核记录保存。' }}</p>
      </details>
    </div>
    <p v-else role="status">正在加载当前题…</p>
    <p v-if="failure && !checkFinished && ['NONE', 'ACCEPTED'].includes(lock)" class="notice" role="status">{{ failure }}</p>
    <section v-if="showExitChoices" ref="exitChoices" tabindex="-1" class="practice-detail exit-choices" aria-label="结束检验">
      <p>选择如何处理当前检验与未保存进度。</p>
      <button type="button" :disabled="hintBusy || lifecycleBusy || !pair || !['NONE', 'ACCEPTED', 'OTHER_ANSWER'].includes(lock)"
              @click="leaveCheck('SAVE')">{{ lifecycleBusy ? '正在保存…' : '保存并退出' }}</button>
      <button type="button" class="secondary" :disabled="hintBusy || lifecycleBusy || !pair || !['NONE', 'ACCEPTED', 'OTHER_ANSWER'].includes(lock)"
              @click="leaveCheck('DISCARD')">放弃并退出</button>
      <button type="button" class="secondary" :disabled="lifecycleBusy" @click="showExitChoices = false">继续检验</button>
      <p v-if="lifecycleMessage" role="status">{{ lifecycleMessage }}</p>
    </section>
    </div>
    <div v-if="pair && !checkFinished && pair.snapshot.session.presentation.phase !== 'WAITING' && !showExitChoices && ['NONE','ACCEPTED'].includes(lock)" class="practice-actions">
      <p v-if="lock === 'NONE'" role="status">{{ saving || text !== saved ? '正在保存文字' : connected ? '文字已保存，可用 Ctrl+Enter 提交' : '待重连后继续' }}</p>
      <p v-else>{{ pair.visible.willFollowUp ? '同一题内继续补答' : '已记录本次回答' }}</p>
      <div class="project-actions">
        <button v-if="lock === 'NONE'" type="button" :disabled="!canSubmit" @click="confirmAnswer">确认提交</button>
        <button v-if="lock === 'ACCEPTED' && (pair.visible.currentAttempt?.retryable || pair.snapshot.session.currentAttempt?.retryable)"
                type="button" aria-label="retry-evaluation" :disabled="retryBusy || progressBusy" @click="retryEvaluationNow">
          {{ retryBusy ? '正在重试评价…' : retryReceiptPending ? '核对重试回执' : '重试评价' }}
        </button>
        <button v-if="lock === 'ACCEPTED' && (pair.visible.allowedActions.includes('PROGRESS') || pair.snapshot.session.progressionPending)"
                type="button" aria-label="next-question" :disabled="progressBusy || retryBusy || retryReceiptPending" @click="nextQuestion">
          {{ progressBusy ? '正在推进…' : pair.visible.willFollowUp ? '继续追问' : '下一题' }}
        </button>
      </div>
    </div>
  </article>
</template>

