import { invoke } from '@tauri-apps/api/core'
import { PracticeError, type PracticeDiagnostic } from '../practice-error'

export interface PracticeHistory {
  more: boolean
  items: { sessionId?: string; startedAtMs?: number; scopeRef: string; version: number; title: string; done: number; total: number; correct: number; fixed: number; current: boolean; retested: number; retestCorrect: number;
    metrics?: { questionElapsedMs: { available: boolean; reason?: string }; coverage: { available: boolean; reason?: string };
      supportedQuestionRate: { available: boolean; numerator?: number; denominator?: number; ratio?: number; reason?: string };
      checklistProgress: { available: boolean; numerator?: number; denominator?: number }; roundElapsedMs: { available: boolean; reason?: string };
      pending?: { available: boolean; value: number };
      followUpCount: { available: boolean; value?: number }; answerModes: { available: boolean; independent?: number; assisted?: number } } }[]
}
export type InterviewEntry = { id: string; scope: string; scene: string; started: number; count: number; finished: boolean }
export type InterviewHistory = { items: InterviewEntry[]; more: boolean }
export type InterviewAction = 'interview-start' | 'interview-read' | 'interview-list' | 'interview-answer' | 'interview-end' | 'interview-save'
export type Action = InterviewAction | 'history' | 'preview' | 'review' | 'question' | 'evaluate' | 'draft' | 'follow' | 'correct' | 'summary' | 'edit' | 'insights'
  | 'reassess' | 'rollback-review' | 'save-review' | 'retest-question' | 'retest-answer'
  | 'budget-read' | 'budget-save'
  | 'preparation-start' | 'preparation-pause' | 'preparation-list'
export type PreparationProgress = { contextsDone: number; contextsTotal: number; passagesDone: number;
  passagesTotal: number; points: number; requestsRemaining: number; complete: boolean }
export type PreparationTask = { projectId: string; scopeRef: string; updatedAt: number;
  state: 'queued' | 'running' | 'pausing' | 'paused' | 'complete' | 'failed';
  progress?: PreparationProgress; error?: { code: string; diagnostic: PracticeDiagnostic } }
export const listPreparationTasks = () => practice<{ items: PreparationTask[] }>('', '', 'preparation-list', 0)
export const pausePreparationTask = (task: PreparationTask) =>
  practice<{ task?: PreparationTask }>(task.projectId, task.scopeRef, 'preparation-pause', 0)
export const taskActive = (task?: PreparationTask) =>
  task?.state === 'queued' || task?.state === 'running' || task?.state === 'pausing'
export const taskStatus: Record<PreparationTask['state'], string> = {
  queued: '排队中', running: '后台运行中', pausing: '本批结束后暂停', paused: '已暂停',
  complete: '提取完成', failed: '提取失败',
}
export interface LocalBudget { budgetLimit: number; budgetReserved: number; remaining: number }
export const readLocalBudget = () => practice<LocalBudget>('', '', 'budget-read', 0)
export const saveLocalBudget = (limit: number) => practice<LocalBudget>('', '', 'budget-save', 0, 0, '', String(limit))
export const paid = (action: Action) => ['interview-start','interview-answer','question','evaluate','follow','correct','summary','reassess','retest-question','retest-answer','preparation-start'].includes(action)
export function practice<T>(projectId: string, scopeRef: string, action: Action, index: number,
  configVersion = 0, digest = '', answer = '') {
  return invoke<T & { code?: string; diagnostic?: PracticeDiagnostic }>('live_practice', { practice: {
    projectId, scopeRef, action, index, configVersion, digest, answer,
    confirmed: paid(action),
  } }).then(result => {
    if (result.code) throw result.diagnostic ? new PracticeError(result.code, result.diagnostic) : result.code
    return result
  })
}
