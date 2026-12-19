import { Channel, invoke } from '@tauri-apps/api/core'

export const assistanceLabel = (value?: string) => value === 'ASSISTED' ? '辅助作答' : value === 'INDEPENDENT' ? '独立作答' : value === 'UNRESOLVED' ? '展示状态待核对' : ''

export function findingLabel(status?: string) {
  switch (status) {
    case 'COVERED': return '要点已覆盖'
    case 'INCOMPLETE': return '回答不完整'
    case 'INCORRECT': return '存在关键错误'
    default: return '无法可靠判断'
  }
}

export type DailyProgress = { items: string[]; current?: number; followUp?: number; finished: boolean }

export interface CheckPair {
  snapshot: {
    coreInstanceId: string
    streamId: string
    cursor: number
    session: {
      sessionId: string
      draftId: string
      baseSavepointId?: string | null
      contentVersion: number
      checkpointVersion: number
      answerId?: string | null
      attemptId?: string | null
      currentAttempt?: { attemptId: string; answerId?: string; state: string; retryable?: boolean; reason?: string }
      questionId?: string
      adoptedEvaluationId?: string
      status?: string
      progressionPending?: boolean
      presentation: { presentationId: string; elapsedMs: number; phase: string }
    }
  }
  visible: {
    visibleQuestionId: string
    visibleSnapshotVersion: number
    allowedActions: string[]
    questionText: string
    reviews?: { answer: string; evaluation: string; prompt: string; conclusion: string }[]
    itemNumber?: number
    itemTotal?: number
    priorTurns?: { id: string; prompt: string; answer: string; ordinal: number; feedback?: { findings?: { detail?: string }[] } }[]
    followUpIndex?: number
    willFollowUp?: boolean
    hint?: { hintId: string; state: 'SHOWN' | 'UNRESOLVED'; text?: string }
    input: { segmentId: string; inputVersion: number; kind: string; text?: string }
    answerId?: string | null
    questionId?: string
    currentAttempt?: { attemptId: string; answerId?: string; state: string; retryable?: boolean; reason?: string }
    feedback?: { summary?: string; findings?: Array<{ status?: string; title?: string; detail?: string; assistance?: string }> }
  }
}

export type ReceiptState = {
  status: 'NONE' | 'PENDING' | 'ACCEPTED' | 'CONTINUE' | 'EXPIRED_BOOT' | 'REJECTED' | 'CONFLICT' | 'OTHER_ANSWER'
  questionId?: string
  presentationId?: string
  text?: string
  duration?: number
  receipt?: { status?: string; currentAttempt?: { answerId?: string; attemptId?: string; state: string } }
}
export const pendingAnswer = () => invoke<{ project: string; session: string } | null>('pending_answer')
export const answerReceipt = (project: string, session: string, action: 'READ' | 'CONTINUE' | 'DISCARD_EXPIRED' | 'FINISH' = 'READ') =>
  invoke<ReceiptState>('answer_receipt', { project, session, action })
export const submitAnswer = (pair: CheckPair, project: string, text: string, version: number) =>
  invoke<ReceiptState>('submit_answer', { command: {
    ...target(pair, project), text, version, segment: pair.visible.input.segmentId,
    snapshotVersion: pair.visible.visibleSnapshotVersion,
  } })

export interface RetryResult {
  answerId: string
  previousAttemptId: string
  attemptId: string
  status: 'ACCEPTED'
  contentVersion: number
  currentAttempt?: { attemptId: string; answerId?: string; state: string; retryable?: boolean; reason?: string }
  contentVersionAtAcceptance?: number
}

export type RetryReceipt = RetryResult | { receiptStatus: 'PENDING' | 'NOT_FOUND' }

export const retryEvaluation = (pair: CheckPair, project: string, key: string) => {
  const { session } = pair.snapshot
  const answer = pair.visible.answerId ?? session.answerId
  const previousAttempt = pair.visible.currentAttempt?.attemptId ?? session.attemptId
  if (!answer || !previousAttempt) return Promise.reject(new Error('RETRY_STATE_UNAVAILABLE'))
  return invoke<RetryResult>('retry_evaluation', {
    instance: pair.snapshot.coreInstanceId, project, session: session.sessionId, draft: session.draftId,
    contentVersion: session.contentVersion, answer, previousAttempt, key,
  })
}

export const readRetryReceipt = async (pair: CheckPair, project: string, key: string) => {
  const { session } = pair.snapshot
  const answer = pair.visible.answerId ?? session.answerId
  if (!answer) return Promise.reject(new Error('RETRY_STATE_UNAVAILABLE'))
  const value = await invoke<RetryResult | { receipt: RetryResult; currentAttempt?: RetryResult['currentAttempt'] }
    | { receiptStatus: 'PENDING' | 'NOT_FOUND' }>('retry_receipt', {
    instance: pair.snapshot.coreInstanceId, project, session: session.sessionId, answer, key,
  })
  if (!('receipt' in value)) return value
  return { ...value.receipt, currentAttempt: value.currentAttempt } as RetryResult
}

export function reviewCheck(pair: CheckPair, project: string, answer: string, prior: string, reason: string) {
  const { session } = pair.snapshot
  return invoke('review_check', {
    instance: pair.snapshot.coreInstanceId, project, session: session.sessionId, draft: session.draftId,
    contentVersion: session.contentVersion, answer, prior, reason, key: crypto.randomUUID(),
  })
}

export const progressCheck = (pair: CheckPair, project: string, key: string) => {
  const { session } = pair.snapshot
  const answer = pair.visible.answerId ?? session.answerId
  if (!answer) return Promise.reject(new Error('ANSWER_UNAVAILABLE'))
  return invoke('progress_check', {
    instance: pair.snapshot.coreInstanceId, project, session: session.sessionId, draft: session.draftId,
    contentVersion: session.contentVersion, question: pair.visible.visibleQuestionId, answer, key,
  })
}

export function target(pair: CheckPair, projectId: string) {
  const { session, coreInstanceId } = pair.snapshot
  return {
    instance: coreInstanceId,
    scope: {
      projectId, sessionId: session.sessionId, draftId: session.draftId,
      expectedContentVersion: session.contentVersion, presentationId: session.presentation.presentationId,
      visibleQuestionId: pair.visible.visibleQuestionId,
    },
  }
}

export const startCheck = (project: string, scopeRef: string, key: string, retestFinding?: string) =>
  invoke<{ sessionId: string }>('start_check', { project, scopeRef, key, retestFinding })
export const readCheck = (project: string, session: string) => invoke<CheckPair>('read_check', { project, session })
export const checkHint = (pair: CheckPair, project: string, key: string, hintId: string | null, state: 'REQUEST' | 'UNRESOLVED' | 'SHOWN') =>
  invoke<{ hintId: string; text: string; contentVersion: number; checkpointVersion: number }>('check_hint', { ...target(pair, project), key, hintId, state })
export const pauseCheck = () => invoke('pause_check_clock').catch(() => undefined)
export const checkItems = (project: string, session: string, instance: string) =>
  invoke<{ items: string[] }>('check_items', { project, session, instance })
export const present = (pair: CheckPair, project: string, key: string) =>
  invoke('present_check', { ...target(pair, project), key, segment: pair.visible.input.segmentId })
export const edit = (pair: CheckPair, project: string, key: string, version: number, text: string) =>
  invoke<{ inputVersion: number }>('edit_check', {
    ...target(pair, project), key, version, text, segment: pair.visible.input.segmentId,
  })
export const clock = (pair: CheckPair, project: string) =>
  invoke<{ elapsedMs: number }>('check_clock', { ...target(pair, project), segment: pair.visible.input.segmentId })
type CheckNotification = { pair?: CheckPair; online?: boolean }
export function follow(project: string, session: string, instance: string, accept: (value: CheckNotification) => void) {
  const events = new Channel<CheckNotification>()
  events.onmessage = accept
  return invoke('follow_check', { project, session, instance, events })
}

