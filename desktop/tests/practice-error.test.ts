import { describe, expect, it } from 'vitest'
import { explainPracticeError, PracticeError } from '../src/practice-error'

describe('practice diagnostics', () => {
  it('shows the failed document batch, field and measured limit', () => {
    const error = new PracticeError('PRACTICE_FAILED', {
      stage: 'document-context', batch: 14, reason: 'FIELD_TOO_LONG', field: 'summary', actual: 241, limit: 240,
    })
    expect(String(error)).toBe('PRACTICE_FAILED')
    expect(explainPracticeError(error, '')).toBe('文档理解第 14 节失败。模型回复的 summary 字段有 241 个字符单位，上限为 240（FIELD_TOO_LONG）。')
  })
  it('preserves the HTTP status and distinguishes SQLite failures from model failures', () => {
    expect(explainPracticeError(new PracticeError('MODEL_RATE_LIMITED', {
      reason: 'MODEL_RATE_LIMITED', stage: 'interview-answer', httpStatus: 429,
    }), '')).toContain('HTTP 429')
    expect(explainPracticeError(new PracticeError('PRACTICE_FAILED', {
      reason: 'LOCAL_DATABASE_ERROR', stage: 'document-context-save', batch: 14, databaseCode: 5,
    }), '')).toContain('保存文档理解进度第 14 节失败。访问本地数据库失败（LOCAL_DATABASE_ERROR · SQLite 5）')
  })
  it('does not display arbitrary exception messages', () => {
    expect(explainPracticeError(new Error('private text'), '安全提示')).toBe('安全提示')
  })
  it('distinguishes unmatched and ambiguous quotes and reports preserved points', () => {
    const error = new PracticeError('PRACTICE_FAILED', {
      stage: 'point-extract', batch: 36, item: 2, reason: 'POINT_EVIDENCE_AMBIGUOUS', accepted: 3, remaining: 1,
    })
    expect(explainPracticeError(error, '')).toContain('第 2 项，模型引用在当前段落匹配多处')
    expect(explainPracticeError(error, '')).toContain('本段已保留 3 个考点，继续时只修正剩余 1 项引用。')
    expect(explainPracticeError(new PracticeError('PRACTICE_FAILED', {
      reason: 'POINT_EVIDENCE_NOT_FOUND',
    }), '')).toContain('找不到与模型引用逐字一致的文本')
  })
})
