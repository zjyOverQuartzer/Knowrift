import { invoke } from '@tauri-apps/api/core'

export interface PracticeHistory {
  more: boolean
  items: { scopeRef: string; version: number; title: string; done: number; total: number; correct: number; fixed: number; current: boolean; retested: number; retestCorrect: number;
    metrics?: { questionElapsedMs: { available: boolean; reason?: string }; coverage: { available: boolean; reason?: string };
      supportedQuestionRate: { available: boolean; numerator?: number; denominator?: number; ratio?: number; reason?: string };
      checklistProgress: { available: boolean; numerator?: number; denominator?: number }; roundElapsedMs: { available: boolean; reason?: string };
      pending?: { available: boolean; value: number };
      followUpCount: { available: boolean; value?: number }; answerModes: { available: boolean; independent?: number; assisted?: number } } }[]
}
export type Action = 'history' | 'preview' | 'review' | 'question' | 'evaluate' | 'draft' | 'follow' | 'correct' | 'summary' | 'edit' | 'insights'
  | 'reassess' | 'rollback-review' | 'save-review' | 'retest-question' | 'retest-answer'
export const paid = (action: Action) => ['question','evaluate','follow','correct','summary','reassess','retest-question','retest-answer'].includes(action)
export function practice<T>(projectId: string, scopeRef: string, action: Action, index: number,
  configVersion = 0, digest = '', answer = '') {
  return invoke<T>('live_practice', { practice: {
    projectId, scopeRef, action, index, configVersion, digest, answer,
    confirmed: paid(action),
  } })
}
