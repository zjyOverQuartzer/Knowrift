<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import Glyph from './Glyph.vue'
import { nextLine, nextPageLine } from './markdown-reader'
import MarkdownReader from './MarkdownReader.vue'
import { cancelMaterialImport, materialMessage, openFileSource, readFileDetail, readFileMarkdown, readFileParsed,
  markdownImageLabels, previewMarkdownImage, readMarkdownImages, type MarkdownImage, type FileDetail, type Material, type Original, type RawMarkdown } from './bridge/materials'

const props = defineProps<{ projectId: string; material: Material; initial: 'progress' | 'parsed' | 'source' }>()
const emit = defineEmits<{ close: []; status: [detail: FileDetail] }>()
const titleId = props.initial === 'source' ? 'source-detail-title' : 'file-detail-title'
const labels = { progress: '处理进度', parsed: '解析结果', source: '原文件' }
const images = ref<MarkdownImage[]>()
const imageListError = ref('')
const imageError = ref('')
const currentImage = ref('')
const imageUrl = ref('')
let imageToken = 0
function clearImage() {
  imageToken++
  if (imageUrl.value) URL.revokeObjectURL(imageUrl.value)
  imageUrl.value = ''
  currentImage.value = ''
  imageError.value = ''
}
async function loadImages() {
  try {
    const result = await readMarkdownImages(props.projectId,props.material.revisionId)
    if (valid) { images.value = result; imageListError.value = '' }
  } catch (error) {
    if (valid) imageListError.value = materialMessage(error)
  }
}
async function openImage(image: MarkdownImage) {
  const key = image.line + '-' + image.index
  const wasOpen = currentImage.value === key
  clearImage()
  if (wasOpen) return
  currentImage.value = key
  const token = imageToken
  try {
    const { jpeg } = await previewMarkdownImage(props.projectId,props.material.revisionId,key)
    if (valid && imageToken === token) {
      const bytes = Uint8Array.from(atob(jpeg), ch => ch.charCodeAt(0))
      imageUrl.value = URL.createObjectURL(new Blob([bytes], { type: 'image/jpeg' }))
    }
  } catch {
    if (valid && imageToken === token) imageError.value = '这张图片暂时无法预览。'
  }
}
const tab = ref<keyof typeof labels>(props.initial)
const status = ref<FileDetail>()
const parsed = ref<Original>()
const original = ref<RawMarkdown>()
const parsedPages = ref<{ cursor?: string; line?: number }[]>([{}])
const rawPages = ref([{ offset: 0, line: 1 }])
const metadataError = ref('')
const previewError = ref('')
const busy = ref(false)
const cancelBusy = ref(false)
const cancelError = ref('')
const reason = computed(() => status.value?.reason ?? props.material.reason)
const cancelling = computed(() => reason.value === 'IMPORT_CANCEL_REQUESTED')
const cancelled = computed(() => reason.value === 'IMPORT_CANCELLED')
async function cancelImport() {
  if (cancelBusy.value || cancelling.value) return
  cancelBusy.value = true
  cancelError.value = ''
  try {
    const detail = await cancelMaterialImport(props.projectId,props.material.revisionId)
    if (valid) { status.value = detail; emit('status',detail) }
  } catch (error) {
    if (valid) cancelError.value = materialMessage(error)
  } finally {
    cancelBusy.value = false
    void poll()
  }
}
const launching = ref(false)
const sourceMessage = ref('')
const ready = computed(() => ['SUCCEEDED','PARTIAL'].includes(status.value?.state ?? props.material.state))
const extension = computed(() => status.value?.extension ?? props.material.displayName.split('.').at(-1)?.toLowerCase() ?? '')
const isMarkdown = computed(() => ['md','markdown'].includes(extension.value))
const stage = computed(() => status.value?.stage ?? props.material.state)
const stages: Record<FileDetail['stage'], string> = { QUEUED: '排队中', PROCESSING: '正在解析', SUCCEEDED: '已完成', PARTIAL: '部分完成', FAILED: '解析失败' }
const headline = ref<HTMLElement>()
let valid = true
let timer: ReturnType<typeof setTimeout> | undefined
let previewToken = 0
let polling = false
async function poll() {
  if (polling || !valid) return
  polling = true
  if (timer) clearTimeout(timer)
  try {
    const result = await readFileDetail(props.projectId,props.material.revisionId)
    if (!valid) return
    status.value = result
    metadataError.value = ''
    emit('status',result)
  } catch (error) {
    if (valid) metadataError.value = materialMessage(error)
  } finally {
    polling = false
    if (valid && (metadataError.value || status.value?.state === 'QUEUED')) timer = setTimeout(poll,1000)
  }
}
void poll()
onUnmounted(() => { valid = false; previewToken++; clearImage(); if (timer) clearTimeout(timer) })
watch([tab,ready,isMarkdown], ([current, available, markdown]) => {
  clearImage()
  if (current !== 'progress' && available && markdown && !images.value) void loadImages()
}, { immediate: true })
async function loadPreview(kind: 'parsed' | 'source', page?: string | number) {
  const token = ++previewToken
  previewError.value = ''
  busy.value = true
  try {
    if (kind === 'parsed') {
      const result = await readFileParsed(props.projectId,props.material.revisionId,page as string | undefined)
      if (valid && token === previewToken) parsed.value = result
    } else {
      const result = await readFileMarkdown(props.projectId,props.material.revisionId,(page as number | undefined) ?? 0)
      if (valid && token === previewToken) original.value = result
    }
    return valid && token === previewToken
  } catch (error) {
    if (valid && token === previewToken) previewError.value = materialMessage(error)
    return false
  } finally {
    if (valid && token === previewToken) busy.value = false
  }
}
async function parsedPage(delta: number) {
  const pages = delta < 0 ? parsedPages.value.slice(0,-1) : [...parsedPages.value, {
    cursor: parsed.value?.nextPage ?? undefined,
    line: parsed.value && nextPageLine(parsed.value, parsedPages.value.at(-1)?.line),
  }]
  if (await loadPreview('parsed',pages.at(-1)?.cursor)) parsedPages.value = pages
}
async function originalPage(delta: number) {
  const pages = delta < 0 ? rawPages.value.slice(0,-1) : [...rawPages.value, {
    offset: original.value?.nextOffset ?? 0,
    line: nextLine(rawPages.value.at(-1)!.line, original.value?.text ?? ''),
  }]
  if (await loadPreview('source',pages.at(-1)?.offset)) rawPages.value = pages
}
watch([tab,ready,isMarkdown], ([current]) => {
  previewToken++
  busy.value = false
  previewError.value = ''
  if (current === 'parsed' && ready.value && !parsed.value) void loadPreview('parsed')
  if (current === 'source' && isMarkdown.value && !original.value) void loadPreview('source',0)
}, { immediate: true })
async function openExternal() {
  if (launching.value) return
  launching.value = true
  sourceMessage.value = ''
  try {
    await openFileSource(props.projectId,props.material.revisionId)
    if (valid) sourceMessage.value = '已交给系统默认应用打开。'
  } catch (error) {
    if (valid) sourceMessage.value = materialMessage(error)
  } finally {
    if (valid) launching.value = false
  }
}
defineExpose({ focus: () => { tab.value = props.initial; headline.value?.focus() } })
</script>

<template>
  <section class="file-detail" :aria-labelledby="titleId">
    <header class="file-detail-header">
      <span class="file-detail-icon"><Glyph name="file" /></span>
      <div><p>文件详情 · {{ extension.toUpperCase() }}</p><h3 :id="titleId" ref="headline" tabindex="-1">{{ material.displayName }}</h3></div>
      <button type="button" class="secondary" @click="emit('close')">{{ initial === 'source' ? '关闭原文' : '关闭详情' }}</button>
    </header>
    <nav class="file-detail-tabs" aria-label="文件详情视图">
      <button v-for="(label,key) in labels" :key="key" type="button" :aria-pressed="tab===key" @click="tab=key">{{ label }}</button>
    </nav>
    <div class="file-detail-body">
      <template v-if="tab==='progress'">
        <div class="file-stage" role="status" :data-stage="stage"><Glyph :name="stage==='PROCESSING' ? 'refresh' : 'history'" /><strong>{{ cancelled ? '已取消解析' : cancelling ? '正在停止解析…' : stages[stage] }}</strong></div>
        <ol class="file-steps">
          <li><strong>文件已导入</strong><small>已保留原文件副本。</small></li>
          <li :aria-current="stage==='QUEUED' || stage==='PROCESSING' ? 'step' : undefined">
            <strong>本地解析</strong><small>{{ stage==='QUEUED' ? '等待解析任务开始。' : stage==='PROCESSING' ? '正在识别正文与结构，完成后自动更新。' : stage==='FAILED' ? '没有生成可查看的解析正文。' : '解析任务已结束。' }}</small>
          </li>
          <li><strong>解析结果</strong><small>{{ ready ? '可在「解析结果」中查看正文。' : '解析结果尚不可用，仍可尝试查看原件。' }}</small></li>
        </ol>
        <button v-if="(stage==='QUEUED' || stage==='PROCESSING') && !cancelling" class="secondary" type="button" :disabled="cancelBusy" @click="cancelImport">取消解析</button>
        <p v-if="cancelled" class="notice">原件副本已保留。需要解析时，可重新导入原文件。</p>
        <p v-else-if="reason && !cancelling" class="feedback">{{ materialMessage(reason) }}</p>
        <p v-if="cancelError" role="alert" class="feedback failed">取消暂未确认。{{ cancelError }}</p>
        <p v-if="metadataError" role="alert" class="feedback failed">进度暂时无法更新。{{ metadataError }}</p>
      </template>
      <template v-else-if="tab==='parsed'">
        <p v-if="!ready" class="notice">{{ stage==='FAILED' ? '解析没有生成可用正文。可切换到「原文件」。' : '解析结果尚未生成。可切换到「处理进度」查看状态。' }}</p>
        <template v-if="parsed">
          <p v-if="parsed.reason" class="feedback">{{ materialMessage(parsed.reason) }}</p>
          <div class="project-actions file-pagination">
            <small>解析结果 · 第 {{ parsedPages.length }} 段预览</small>
            <button class="secondary" :disabled="busy || parsedPages.length===1" @click="parsedPage(-1)">上一段</button>
            <button class="secondary" :disabled="busy || !parsed.nextPage" @click="parsedPage(1)">下一段</button>
          </div>
          <article v-for="(fragment, index) in parsed.fragments" :key="fragment.fragmentId">
            <h4>{{ fragment.imageOrigin ? '图片 OCR · 原文第 ' + fragment.imageOrigin.line + ' 行 · 图片 ' + fragment.imageOrigin.index
              : (fragment.headingPath.join(' / ') || '正文') + ' · 第 ' + fragment.lineStart + '–' + fragment.lineEnd + ' 行' }}</h4>
            <MarkdownReader v-if="isMarkdown && !fragment.imageOrigin" :text="fragment.body"
                            :project="projectId" :revision="material.revisionId" :first-line="index === 0 ? parsedPages.at(-1)?.line ?? fragment.lineStart : fragment.lineStart" />
            <pre v-else tabindex="0">{{ fragment.body }}</pre>
          </article>
        </template>
      </template>
      <template v-else>
        <template v-if="isMarkdown">
          <p class="notice">导入时保留的 Markdown 原始文本。</p>
          <template v-if="original">
            <div class="project-actions file-pagination">
              <small>原文件 · 第 {{ rawPages.length }} 段预览</small>
              <button class="secondary" :disabled="busy || rawPages.length===1" @click="originalPage(-1)">上一段</button>
              <button class="secondary" :disabled="busy || original.nextOffset===null" @click="originalPage(1)">下一段</button>
            </div>
            <MarkdownReader :text="original.text" :project="projectId" :revision="material.revisionId"
                            :first-line="rawPages.at(-1)?.line" />
          </template>
        </template>
        <template v-else>
          <p class="notice">通过 Windows 默认应用打开导入时保留的原件副本。如需保留外部编辑，请另存为。</p>
          <button type="button" :disabled="launching" @click="openExternal"><Glyph name="file" />{{ launching ? '正在打开…' : '用系统默认应用打开原文件' }}</button>
          <p v-if="sourceMessage" class="notice" role="status">{{ sourceMessage }}</p>
        </template>
      </template>
      <details v-if="isMarkdown && tab !== 'progress' && (images?.length || imageListError)" class="file-images" aria-label="文档图片">
        <summary>文档图片与识别状态（{{ images?.length ?? 0 }}）</summary>
        <p class="notice">图片在本地预览和识别。选择 DeepSeek 练习时，识别出的文字可作为练习资料发送。</p>
        <p v-if="imageListError" role="alert">{{ imageListError }} <button class="secondary" @click="loadImages">重试读取图片</button></p>
        <article v-for="image in images" :key="image.line + '-' + image.index">
          <div class="project-actions">
            <strong>原文第 {{ image.line }} 行 · 图片 {{ image.index }}</strong>
            <span>{{ markdownImageLabels[image.state] }}</span>
            <button v-if="['RECOGNIZED','PREVIEW_ONLY'].includes(image.state)" type="button" class="secondary"
                    :aria-expanded="currentImage === image.line + '-' + image.index" @click="openImage(image)">
              {{ currentImage === image.line + '-' + image.index ? '收起预览' : '预览图片' }}
            </button>
          </div>
          <template v-if="currentImage === image.line + '-' + image.index">
            <img v-if="imageUrl" :src="imageUrl" :alt="'原文第 ' + image.line + ' 行的图片'" />
            <p v-else-if="imageError" role="alert">{{ imageError }}</p>
            <p v-else role="status">正在读取预览…</p>
          </template>
        </article>
      </details>
      <p v-if="busy" class="notice" role="status">正在读取文件…</p>
      <div v-if="previewError" class="project-actions">
        <p class="feedback failed" role="alert">{{ previewError }}</p>
        <button class="secondary" @click="tab==='parsed' ? loadPreview('parsed',parsedPages.at(-1)?.cursor) : loadPreview('source',rawPages.at(-1)?.offset)">重试读取</button>
      </div>
    </div>
  </section>
</template>
