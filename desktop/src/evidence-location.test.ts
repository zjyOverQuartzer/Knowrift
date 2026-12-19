import { describe, expect, it } from 'vitest'
import type { Original } from './bridge/materials'
import { excerptContext, locateEvidence } from './evidence-location'

function original(displayName = '栈与队列.md', body = '# 栈\r\n\r\n栈按后进先出。\r\n执行弹栈。'): Original {
  return {
    revisionId: 'version', displayName, reason: null, nextPage: null,
    fragments: [{ fragmentId: 'fragment', headingPath: ['栈'], lineStart: 8, lineEnd: 11, body }],
  }
}

describe('document evidence location', () => {
  it('keeps three lines on either side and preserves the citation line around the highlight', () => {
    expect(excerptContext({ before: '1\r\n2\r\n3\r\n4\r\n前缀', text: '引文\n第二行', after: '后缀\n7\n8\n9\n10' }))
      .toEqual({ before: '2\n3\n4\n前缀', text: '引文\n第二行', after: '后缀\n7\n8\n9', shortened: true })
    expect(excerptContext({ before: '# 栈\n\n', text: '引文', after: '\n' }).shortened).toBe(false)
  })

  it('locates and preserves a unique verbatim quote across original Markdown lines', () => {
    const source = original()
    const location = locateEvidence(source, 'fragment', '栈按后进先出。\r\n执行弹栈。')
    expect(location?.label).toBe('栈 · 原文第 10–11 行')
    expect(location?.match).toEqual({ before: '# 栈\r\n\r\n', text: '栈按后进先出。\r\n执行弹栈。', after: '' })
  })

  it('uses the recorded PDF page when available and clearly identifies parsed lines', () => {
    const source = original('资料.PDF')
    source.fragments[0].headingPath = ['第 4 页', '栈']
    expect(locateEvidence(source, 'fragment', '执行弹栈。')?.label).toBe('第 4 页 · 栈 · 解析文本第 11 行')
    expect(locateEvidence(source, 'fragment', '')?.pdfPage).toBe(4)
    source.fragments[0].headingPath = ['栈']
    expect(locateEvidence(source, 'fragment', '执行弹栈。')?.label).toBe('栈 · 解析文本第 11 行')
    source.displayName = '资料.docx'
    source.fragments[0].headingPath = ['第 4 页', '栈']
    expect(locateEvidence(source, 'fragment', '执行弹栈。')?.label).toContain('解析文本第 11 行')
    expect(locateEvidence(source, 'fragment', '')?.pdfPage).toBeUndefined()
  })

  it('locates OCR evidence at the original image reference line', () => {
    const source = original('图片.md', '# 图片\n\n量子灯塔使用蓝色光束。')
    source.fragments[0].imageOrigin = { line: 5, index: 2 }
    expect(locateEvidence(source, 'fragment', '量子灯塔')).toMatchObject({
      label: '图片 OCR · 原文第 5 行 · 图片 2', first: 5, last: 5,
      match: { text: '量子灯塔' },
    })
  })

  it('falls back to the fragment range for a missing, repeated, or truncated quote', () => {
    const source = original('资料.md', '# 栈\n\n弹栈弹栈\n入栈')
    for (const quote of ['', '不存在', '弹栈']) {
      expect(locateEvidence(source, 'fragment', quote)).toMatchObject({
        label: '栈 · 原文第 8–11 行（片段范围）', match: undefined,
      })
    }
    source.nextPage = '1-10'
    expect(locateEvidence(source, 'fragment', '入栈')?.match).toBeUndefined()
  })

  it('does not use a different fragment as a fallback location', () => {
    expect(locateEvidence(original(), '', '执行弹栈。')).toBeUndefined()
    expect(locateEvidence(original(), 'missing', '执行弹栈。')).toBeUndefined()
  })
})
