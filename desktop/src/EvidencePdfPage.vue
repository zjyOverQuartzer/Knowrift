<script setup lang="ts">
import { ref, watch } from 'vue'
import { renderMaterialPdfPage } from './bridge/materials'

const props = defineProps<{ project: string; revision: string; page: number }>()
const image = ref('')
const ready = ref(false)
const failed = ref(false)

watch(() => [props.project, props.revision, props.page] as const, async ([project, revision, page], _, cleanup) => {
  let current = true
  let url = ''
  cleanup(() => {
    current = false
    if (url) URL.revokeObjectURL(url)
  })
  image.value = ''
  ready.value = failed.value = false
  try {
    const bytes = await renderMaterialPdfPage(project, revision, page)
    if (current) image.value = url = URL.createObjectURL(new Blob([bytes], { type: 'image/png' }))
  } catch {
    if (current) failed.value = true
  }
}, { immediate: true })
</script>

<template>
  <figure class="evidence-pdf">
    <figcaption>PDF 原件 · 第 {{ page }} 页</figcaption>
    <p v-if="failed" class="notice" role="status">该页暂时无法预览。可打开 PDF 原件并手动翻页，或核对下方解析文本。</p>
    <p v-else-if="!ready" class="notice" role="status">正在读取 PDF 第 {{ page }} 页…</p>
    <img v-if="image && !failed" v-show="ready" :src="image" :alt="`PDF 第 ${page} 页预览`"
         @load="ready = true" @error="failed = true" />
  </figure>
</template>

<style scoped>
.evidence-pdf { margin: 12px 0; }
.evidence-pdf figcaption { margin-bottom: 8px; font-weight: 600; }
.evidence-pdf img { display: block; width: min(100%, 850px); height: auto; border: 1px solid var(--line); }
</style>
