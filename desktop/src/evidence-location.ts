import type { Original } from './bridge/materials'

export function excerptContext(match: { before: string; text: string; after: string }) {
  const before = match.before.split(/\r\n|\r|\n/)
  const after = match.after.split(/\r\n|\r|\n/)
  // The partial lines alongside the match also count as parts of the citation line.
  return {
    before: before.slice(-4).join('\n'),
    text: match.text,
    after: after.slice(0, 4).join('\n'),
    shortened: before.length > 4 || after.length > 4,
  }
}

export function locateEvidence(original: Original, fragmentId: string, quote: string) {
  const fragment = fragmentId && original.fragments.find(row => row.fragmentId === fragmentId)
  if (!fragment) return undefined

  const excerpt = quote.trim()
  const start = excerpt && !original.nextPage ? fragment.body.indexOf(excerpt) : -1
  const match = start >= 0 && fragment.body.indexOf(excerpt, start + 1) < 0
    ? { before: fragment.body.slice(0, start), text: excerpt, after: fragment.body.slice(start + excerpt.length) }
    : undefined
  if (fragment.imageOrigin) {
    const { line, index } = fragment.imageOrigin
    return { label: '图片 OCR · 原文第 ' + line + ' 行 · 图片 ' + index,
      first: line, last: line, pdfPage: undefined, match }
  }
  const breaks = (text: string) => text.match(/\r\n|\r|\n/g)?.length ?? 0
  const first = fragment.lineStart + (match ? breaks(match.before) : 0)
  const last = match ? first + breaks(match.text) : fragment.lineEnd
  const lines = first === last ? `第 ${first} 行` : `第 ${first}–${last} 行`
  const format = evidenceFormat(original.displayName)
  const page = format === 'pdf' ? Number(/^第 ([1-9]\d{0,9}) 页$/.exec(fragment.headingPath[0] ?? '')?.[1]) : 0
  const pdfPage = page > 0 && page <= 0xffff_ffff ? page : undefined
  const headings = pdfPage ? fragment.headingPath.slice(1) : fragment.headingPath
  return {
    label: [pdfPage && `第 ${pdfPage} 页`, headings.join(' / '), `${format === 'markdown' ? '原文' : '解析文本'}${lines}${match ? '' : '（片段范围）'}`].filter(Boolean).join(' · '),
    pdfPage, first, last,
    match,
  }
}

export function evidenceFormat(name: string) {
  if (/\.pdf$/i.test(name)) return 'pdf'
  if (/\.docx?$/i.test(name)) return 'word'
  if (/\.(?:md|markdown)$/i.test(name)) return 'markdown'
  return 'unknown'
}
