import { invoke } from '@tauri-apps/api/core'

export type SavepointReference = string | null
export type DraftOperation = 'SAVE' | 'DISCARD' | 'RESTORE'

export interface SessionHistoryItem {
  sessionId: string
  mode: 'DAILY' | 'INTERVIEW'
  topic: string
  headSavepointId: SavepointReference
  activeDraftId: string | null
  status: 'CHECK_RECEIPT' | 'RECOVERABLE' | 'SAVED_INCOMPLETE' | 'FINISHED'
  savedAtMs: number | null
  answeredAtMs?: number | null
}

export interface HistoryPage {
  items: SessionHistoryItem[]
  nextCursor: string | null
}

export interface SavepointQuestion {
  questionId: string
  questionText: string
  followUpIndex?: number
  confirmedText: string | null
  answerDurationMs: number | null
  feedback?: { summary?: string; findings?: Array<{ status?: string; title?: string; detail?: string; sourceQuote?: string; answerQuote?: string; assistance?: string }> } | null
}

export interface SavepointView {
  progressOnly?: boolean
  outputStatus?: string
  sessionId: string
  savepointId: string
  mode: 'DAILY' | 'INTERVIEW'
  finished: boolean
  audience: 'PROGRESS' | 'FULL'
  questions: SavepointQuestion[]
  summaryVersion: number
  summaryMarkdown: string | null
}

export type OperationReceipt =
  | { receiptStatus: 'ACCEPTED'; result: Record<string, unknown> }
  | { receiptStatus: 'PENDING' | 'NOT_FOUND' }

export interface CloseResult {
  operation: 'SAVE' | 'DISCARD'
  savepointId?: string
  summaryTaskId?: string
  baseSavepointId?: SavepointReference
}

export interface DraftIdentity {
  sessionId: string
  draftId: string
  contentVersion: number
  checkpointVersion: number
  baseSavepointId: SavepointReference
}

export interface HistoryQuery {
  projectId: string
  cursor?: string
  requestId: string
}

export interface CloseDraftCommand {
  projectId: string
  sessionId: string
  draftId: string
  expectedContentVersion: number
  baseSavepointId: SavepointReference
  operation: 'SAVE' | 'DISCARD'
  idempotencyKey: string
}

export interface RestoreDraftCommand {
  projectId: string
  sessionId: string
  draftId: string
  expectedContentVersion: number
  baseSavepointId: SavepointReference
  expectedCheckpointVersion: number
  idempotencyKey: string
}

export interface OperationReceiptQuery {
  projectId: string
  sessionId: string
  operation: DraftOperation
  draftId: string
  idempotencyKey?: string
  sourceCheckpointVersion?: number
}

export const listSessionHistory = async (query: HistoryQuery) => {
  const result = await invoke<HistoryPage | { data: HistoryPage }>(
    'list_session_history', { projectId: query.projectId, cursor: query.cursor },
  )
  return unwrap(result)
}

export const readSavepoint = async (projectId: string, sessionId: string, savepointId: string) =>
  unwrap(await invoke<SavepointView | { data: SavepointView }>(
    'read_session_savepoint', { projectId, session: sessionId, savepoint: savepointId },
  ))

export const updateSavedSummary = async (command: {
  projectId: string
  sessionId: string
  savepointId: string
  expectedSummaryVersion: number
  action: 'EDIT' | 'RETRY'
  markdown?: string
}) => unwrap(await invoke<Record<string, unknown> | { data: Record<string, unknown> }>(
  'update_session_summary', { session: command.sessionId, body: {
    requestId: crypto.randomUUID(),
    idempotencyKey: crypto.randomUUID(),
    projectId: command.projectId,
    savepointId: command.savepointId,
    expectedSummaryVersion: command.expectedSummaryVersion,
    action: command.action,
    ...(command.action === 'EDIT' ? { markdown: command.markdown } : {}),
  } },
))

export const closeDraft = async (command: CloseDraftCommand) =>
  unwrap(await invoke<CloseResult | { data: CloseResult }>('close_session_draft', { session: command.sessionId, body: {
    requestId: crypto.randomUUID(), idempotencyKey: command.idempotencyKey, projectId: command.projectId,
    draftId: command.draftId, expectedContentVersion: command.expectedContentVersion,
    baseSavepointId: command.baseSavepointId, operation: command.operation,
  } }))

export const restoreDraft = async (command: RestoreDraftCommand) =>
  unwrap(await invoke<DraftIdentity | { data: DraftIdentity }>('restore_session_draft', { session: command.sessionId, body: {
    requestId: crypto.randomUUID(), idempotencyKey: command.idempotencyKey, projectId: command.projectId,
    draftId: command.draftId, expectedContentVersion: command.expectedContentVersion,
    baseSavepointId: command.baseSavepointId, expectedCheckpointVersion: command.expectedCheckpointVersion,
  } }))

export const continueSession = async (projectId: string, sessionId: string, baseSavepointId: string, idempotencyKey: string) => {
  const result = unwrap(await invoke<DraftIdentity | {
    sessionId: string; draftId: string; baseSavepointId: string;
    initialContentVersion: number; initialCheckpointVersion: number
  } | { data: DraftIdentity }>('continue_session', { session: sessionId, body: {
    requestId: crypto.randomUUID(), idempotencyKey, projectId, baseSavepointId,
  } }))
  if ('initialContentVersion' in result) return {
    sessionId: result.sessionId, draftId: result.draftId, baseSavepointId: result.baseSavepointId,
    contentVersion: result.initialContentVersion, checkpointVersion: result.initialCheckpointVersion,
  }
  return result
}

export const readOperationReceipt = async (query: OperationReceiptQuery) =>
  unwrap(await invoke<OperationReceipt | { data: OperationReceipt }>('read_session_operation_receipt', {
    session: query.sessionId, projectId: query.projectId, operation: query.operation, draftId: query.draftId,
    idempotencyKey: query.idempotencyKey, sourceCheckpointVersion: query.sourceCheckpointVersion,
  }))

function unwrap<T>(value: T | { data: T }): T {
  return value && typeof value === 'object' && 'data' in value ? value.data : value as T
}
