import type { ImageOrigin, Original } from './bridge/materials'
import MarkdownIt from 'markdown-it'

const parser = new MarkdownIt({ html: false, linkify: false })
const escape = parser.utils.escapeHtml

function previewSlot(id: string) {
  return `<span class="markdown-preview" data-image="${escape(id)}">正在读取图片…</span>`
}

export function renderImageEvidence(text: string, origin: ImageOrigin) {
  // OCR text is literal. The result header already identifies the image.
  const body = text.replace(/^\s*# 图片 OCR · 原文第 \d+ 行 · 图片 \d+\s+OCR：/, '').trim()
  return previewSlot(`${origin.line}-${origin.index}`) +
    `<p class="ocr-text"><strong>识别文字</strong> ${escape(body)}</p>`
}

// Reading a document must never open links or fetch its image references.
parser.renderer.rules.link_open = () => '<span class="markdown-link">'
parser.renderer.rules.link_close = () => '</span>'
parser.renderer.rules.image = (tokens, index) => {
  const token = tokens[index]!
  if (typeof token.meta?.imageId === 'string') {
    return previewSlot(token.meta.imageId)
  }
  const label = token.content.trim()
  return '<span class="markdown-image-note">图片引用' + (label ? ' · ' + escape(label) : '') + '</span>'
}

export function nextLine(start: number, text: string) {
  return start + (text.match(/\r\n|\r|\n/g)?.length ?? 0)
}

// A page cursor with a nonzero character offset continues the last fragment.
// Its stored lineStart still refers to the beginning of that fragment.
export function nextPageLine(page: Original, firstLine?: number) {
  const last = page.fragments.at(-1)
  if (!last || !page.nextPage || page.nextPage.endsWith('-0')) return undefined
  const start = page.fragments.length === 1 ? firstLine ?? last.lineStart : last.lineStart
  return nextLine(start, last.body)
}

// The importer numbers references per physical line, including unavailable images.
// Keep ambiguous lines inert instead of showing another image at the wrong position.
function mapImages(tokens: ReturnType<typeof parser.parse>, text: string, firstLine: number) {
  const rows = text.split(/\r\n|\r|\n/)
  const byLine = new Map<number, typeof tokens>()
  let tableRow: number | undefined
  for (const block of tokens) {
    if (block.type === 'tr_open') tableRow = block.map?.[0]
    if (block.type === 'tr_close') tableRow = undefined
    if (block.type !== 'inline' || !block.children) continue
    let line = block.map?.[0] ?? tableRow
    if (line === undefined) continue
    for (const token of block.children) {
      if (token.type === 'softbreak' || token.type === 'hardbreak') line++
      if (token.type === 'image') {
        if (!byLine.has(line)) byLine.set(line, [])
        byLine.get(line)!.push(token)
      }
    }
  }
  for (const [row, images] of byLine) {
    const references = rows[row]?.match(/!\s*\[|<img\b/gi)
    if (references?.length !== images.length) continue
    images.forEach((token, i) => { token.meta = { imageId: `${firstLine + row}-${i + 1}` } })
  }
}

export function renderMarkdown(text: string, citation?: { before: string; text: string }, firstLine?: number) {
  const env = {}
  const tokens = parser.parse(text, env)
  if (firstLine && Number.isSafeInteger(firstLine) && firstLine > 0) mapImages(tokens, text, firstLine)
  if (citation?.text) {
    const lineCount = (value: string) => value.split(/\r\n|\r|\n/).length
    const start = lineCount(citation.before) - 1
    const end = lineCount(citation.before + citation.text.trimEnd())
    for (const token of tokens) {
      if (token.map && !token.hidden && token.map[0] < end && token.map[1] > start &&
          ['paragraph_open', 'heading_open', 'tr_open', 'list_item_open'].includes(token.type)) {
        token.attrJoin('class', 'markdown-citation')
      }
    }
    // Fenced code does not render block attributes through the default rule.
    for (const token of tokens) {
      if (token.map && token.map[0] < end && token.map[1] > start &&
          ['fence', 'code_block'].includes(token.type)) {
        token.meta = { citation: true }
      }
    }
  }
  return parser.renderer.render(tokens, parser.options, env)
}

for (const type of ['fence', 'code_block']) {
  const render = parser.renderer.rules[type]!
  parser.renderer.rules[type] = (tokens, index, options, env, self) => {
    const code = render(tokens, index, options, env, self)
    return tokens[index]?.meta?.citation ? '<div class="markdown-citation">' + code + '</div>' : code
  }
}
