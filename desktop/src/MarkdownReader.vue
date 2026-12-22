<script setup lang="ts">
import { computed, ref, watchPostEffect } from 'vue'
import { previewMarkdownImage, type ImageOrigin } from './bridge/materials'
import { renderImageEvidence, renderMarkdown } from './markdown-reader'

const props = defineProps<{
  text: string
  citation?: { before: string; text: string }
  project?: string
  revision?: string
  firstLine?: number
  imageOrigin?: ImageOrigin | null
}>()
const root = ref<HTMLElement>()
const html = computed(() => props.imageOrigin
  ? renderImageEvidence(props.text, props.imageOrigin)
  : renderMarkdown(props.text, props.citation, props.project && props.revision ? props.firstLine : undefined))

watchPostEffect(cleanup => {
  const { project, revision } = props
  if (!project || !revision || !html.value || !root.value) return
  const slots = root.value.querySelectorAll<HTMLElement>('[data-image]')
  if (!slots.length) return
  const urls: string[] = []
  let active = true
  async function load(slot: HTMLElement, projectId: string, revisionId: string) {
    const key = slot.dataset.image!
    const [line, index] = key.split('-')
    try {
      const { jpeg } = await previewMarkdownImage(projectId, revisionId, key)
      if (!active) return
      const bytes = Uint8Array.from(atob(jpeg), c => c.charCodeAt(0))
      const url = URL.createObjectURL(new Blob([bytes], { type: 'image/jpeg' }))
      urls.push(url)
      const img = new Image()
      img.alt = `原文第 ${line} 行的图片` + (index === '1' ? '' : `（第 ${index} 张）`)
      img.src = url
      slot.replaceChildren(img)
    } catch {
      if (active) slot.textContent = `第 ${line} 行的图片暂时无法预览`
    }
  }
  // Each thumbnail request reads the managed image bundle. Limit simultaneous decodes.
  const pending = new Set<HTMLElement>()
  let loading = 0
  function drain() {
    while (active && loading < 2 && pending.size) {
      const slot = pending.values().next().value!
      pending.delete(slot)
      observer.unobserve(slot)
      loading++
      void load(slot, project!, revision!).finally(() => { loading--; drain() })
    }
  }
  const observer = new IntersectionObserver(entries => {
    for (const entry of entries) {
      const slot = entry.target as HTMLElement
      if (entry.isIntersecting) pending.add(slot)
      else pending.delete(slot)
    }
    drain()
  }, { rootMargin: '400px' })
  slots.forEach(slot => observer.observe(slot))
  cleanup(() => {
    active = false
    observer.disconnect()
    urls.forEach(url => URL.revokeObjectURL(url))
  })
})
</script>

<template>
  <div ref="root" class="markdown-reader" tabindex="0" aria-label="Markdown 正文" v-html="html"></div>
</template>

<style scoped>
.markdown-reader { line-height: 1.7; overflow-x: auto; overflow-wrap: anywhere; }
.markdown-reader :deep(h1), .markdown-reader :deep(h2) { border-bottom: 1px solid var(--line, #dce4ef); padding-bottom: .3em; }
.markdown-reader :deep(h1) { font-size: 1.5rem; }
.markdown-reader :deep(h2) { font-size: 1.25rem; }
.markdown-reader :deep(h3) { font-size: 1.1rem; }
.markdown-reader :deep(blockquote) { margin-inline: 0; border-inline-start: 3px solid #a7bde4; padding-inline: 1em; color: var(--muted); }
.markdown-reader :deep(pre) { max-height: none; padding: 12px; background: var(--soft); white-space: pre; overflow-x: auto; border-radius: 6px; }
.markdown-reader :deep(code) { font-family: Consolas, monospace; }
.markdown-reader :deep(:not(pre) > code) { background: var(--soft); padding: 1px 4px; border-radius: 4px; }
.markdown-reader :deep(table) { border-collapse: collapse; }
.markdown-reader :deep(td), .markdown-reader :deep(th) { border: 1px solid var(--line, #dce4ef); padding: 5px 10px; }
.markdown-reader :deep(th) { background: var(--soft); }
.markdown-reader :deep(.markdown-citation) { background: #fff0be; color: #352400; border-radius: 3px; }
.markdown-reader :deep(.markdown-image-note), .markdown-reader :deep(.markdown-link) { color: var(--muted); }
.markdown-reader :deep(.markdown-preview) { display: block; margin: 12px 0; color: var(--muted); font-size: .9em; }
.markdown-reader :deep(.markdown-preview:not(:has(img))) { padding: 10px 0; }
.markdown-reader :deep(.markdown-preview img) { display: block; max-width: 100%; height: auto; border-radius: 6px; }
.markdown-reader :deep(.ocr-text) { white-space: pre-wrap; margin: 8px 0; }
.markdown-reader :deep(.ocr-text strong) { color: var(--muted); margin-right: 4px; }
</style>
