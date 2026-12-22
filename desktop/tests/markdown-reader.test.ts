import { describe, expect, it } from 'vitest'
import { nextLine, nextPageLine, renderImageEvidence, renderMarkdown } from '../src/markdown-reader'

describe('Markdown reader', () => {
  it('renders structured notes', () => {
    const html = renderMarkdown('# JDBC\n\n- **连接池**\n\n> 原文\n\n| 列 |\n|---|\n| 值 |\n\n```java\nconn.close();\n```')
    for (const tag of ['<h1>', '<ul>', '<strong>', '<blockquote>', '<table>', '<pre>']) expect(html).toContain(tag)
    expect(html).toContain('conn.close();')
  })

  it('highlights the mapped passage and preserves its Markdown', () => {
    const before = '# JDBC\r\n\r\n'
    const text = '从 **连接池** 获取连接。'
    expect(renderMarkdown(before + text + '\r\n\r\n下一段', { before, text }))
      .toContain('<p class="markdown-citation">从 <strong>连接池</strong> 获取连接。</p>')
    expect(renderMarkdown(before + text)).not.toContain('markdown-citation')
  })

  it('maps actual source rows and same-line image numbers without exposing paths', () => {
    const html = renderMarkdown('# JDBC\r\n\r\n![a](a.png) ![b](b.png)\r\n![c](c.png)', undefined, 3)
    expect(html.match(/data-image="[^"]+"/g)).toEqual(['data-image="5-1"', 'data-image="5-2"', 'data-image="6-1"'])
    expect(html).not.toMatch(/\.png|src=|href=/)
  })

  it('keeps code inert and maps table cells in source order', () => {
    const html = renderMarkdown('`![x](x)`\n\n~~~\n![y](y)\n~~~\n\n| A | B |\n|---|---|\n| ![a](a) | ![b](b) |', undefined, 1)
    expect(html.match(/data-image="[^"]+"/g)).toEqual(['data-image="9-1"', 'data-image="9-2"'])
  })

  it('continues line numbering across raw pages and split fragments', () => {
    expect(nextLine(2,'abc\r\ndef\nghi')).toBe(4)
    const page = { revisionId:'r', displayName:'a.md', reason:null, nextPage:'1-48000',
      fragments:[{ fragmentId:'f2', lineStart:4, lineEnd:99, headingPath:[], body:'x\ny\nz' }] }
    expect(nextPageLine(page, 40)).toBe(42)
    expect(nextPageLine({ ...page, nextPage:'2-0' }, 40)).toBeUndefined()
  })

  it('shows the original OCR image and literal recognition text without duplicate headings', () => {
    const html = renderImageEvidence('# 图片 OCR · 原文第 5 行 · 图片 2\n\nOCR：数据库 <img src=x> ![图](x)', { line: 5, index: 2 })
    expect(html).toContain('data-image="5-2"')
    expect(html).toContain('数据库 &lt;img src=x&gt; ![图](x)')
    expect(html).not.toMatch(/# 图片 OCR|OCR：|<img/)
  })

  it('renders a Markdown search excerpt using the source line offset', () => {
    const html = renderMarkdown('## 数据库连接池\n\n> * 资源重用\n\n![连接池](a.png)', undefined, 105)
    expect(html).toContain('<h2>数据库连接池</h2>')
    expect(html).toContain('<blockquote>')
    expect(html).toContain('data-image="109-1"')
  })

  it('keeps markup, remote images and links inert', () => {
    const html = renderMarkdown('<script>alert(1)</script>\n\n![远程图](https://example.com/track.png)\n\n[链接](https://example.com)')
    expect(html).toContain('&lt;script&gt;')
    expect(html).toContain('图片引用 · 远程图')
    expect(html).not.toMatch(/<script|<img|\bhref=|\bsrc=/)
  })
})
