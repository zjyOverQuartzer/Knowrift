<script setup lang="ts">
import { onMounted, onUnmounted, ref, computed } from 'vue'
import { startCheck } from './bridge/checks'
import {
  materialMessage, pickMaterial, projectMaterials, readImportTask, readOriginal, selectScope,
  type Original, type Project, type ProjectMaterials,
} from './bridge/materials'

const props = defineProps<{ project: Project }>()
const emit = defineEmits<{ check: [session: string] }>()
let start: { scopeRef: string; key: string } | undefined
const view = ref<ProjectMaterials>()
const draft = ref<string[]>([])
const original = ref<Original>()
const pages = ref<(string | undefined)[]>([undefined])
const pageNumber = computed(() => pages.value.length)
const busy = ref(false)
const message = ref('')
const failure = ref('')
const changed = computed(() => JSON.stringify(draft.value) !== JSON.stringify(view.value?.scope.ready ?? []))
const stateLabels = { QUEUED: '待处理', SUCCEEDED: '可使用', PARTIAL: '正文可使用，有缺口', FAILED: '导入失败' }
const selected = computed(() => new Set(view.value?.scope.ready ?? []))
let active = true
let selection: { signature: string; key: string } | undefined

onMounted(() => void refresh())
onUnmounted(() => { active = false })

async function load() {
  const current = await projectMaterials(props.project.projectId)
  if (!active) return
  if (view.value?.scope.scopeVersion !== current.scope.scopeVersion) {
    draft.value = [...current.scope.ready]
    original.value = undefined
    selection = undefined
  }
  view.value = current
}

async function act(work: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  message.value = ''
  failure.value = ''
  try {
    await work()
  } catch (error) {
    if (active) failure.value = error === 'SOURCE_FIXTURE_UNAVAILABLE' ? '当前资料尚无可用的检验题。' : materialMessage(error)
  } finally {
    if (active) busy.value = false
  }
}

const refresh = () => act(load)

function importMarkdown() {
  return act(async () => {
    const picked = await pickMaterial(props.project.projectId)
    if (!picked || !active) return
    message.value = '文件已登记，正在核对受管副本与正文。'
    for (let attempt = 0; active && attempt < 30; attempt++) {
      const task = await readImportTask(props.project.projectId, picked.taskId)
      if (!active) return
      if (task.state !== 'QUEUED') {
        message.value = stateLabels[task.state]
        await load()
        return
      }
      await new Promise(resolve => setTimeout(resolve, 250))
    }
    if (active) await load()
  })
}

function saveSelection() {
  const current = view.value
  if (!current || !changed.value || !draft.value.length) return
  return act(async () => {
    const revisions = [...draft.value]
    const signature = JSON.stringify([current.scope.scopeVersion, revisions])
    if (selection?.signature !== signature) selection = { signature, key: crypto.randomUUID() }
    await selectScope(props.project.projectId, current.scope.scopeVersion, revisions, selection.key)
    if (!active) return
    await load()
    if (!active) return
    message.value = '资料范围已保存。'
  })
}

function beginCheck() {
  const scopeRef = view.value?.scope.scopeRef
  if (!scopeRef || changed.value) return
  if (start?.scopeRef !== scopeRef) start = { scopeRef, key: crypto.randomUUID() }
  const key = start.key
  return act(async () => {
    const result = await startCheck(props.project.projectId, scopeRef, key)
    if (active) {
      start = undefined
      emit('check', result.sessionId)
    }
  })
}

function openOriginal(revisionId: string, targetPages: (string | undefined)[] = [undefined]) {
  const version = view.value?.scope.scopeVersion
  if (version === undefined) return
  return act(async () => {
    const result = await readOriginal(props.project.projectId, revisionId, version, targetPages.at(-1))
    if (!active || view.value?.scope.scopeVersion !== version) return
    original.value = result
    pages.value = targetPages
  })
}
</script>

<template>
  <div class="project-materials" aria-labelledby="project-heading">
    <h2 id="project-heading">{{ project.name }}</h2>
    <div class="project-actions">
      <button type="button" :disabled="busy || !view" @click="importMarkdown">选择 Markdown 文件</button>
      <button type="button" class="secondary" :disabled="busy" @click="refresh">刷新项目</button>
    </div>
    <p v-if="failure" class="feedback failed" role="alert">{{ failure }}</p>
    <p v-if="message" class="feedback" role="status">{{ message }}</p>
    <template v-if="view">
      <p class="notice">范围版本 {{ view.scope.scopeVersion }} · 已选 {{ view.scope.ready.length }} 份资料</p>
      <p v-if="!view.materials.length" class="notice">暂无资料，请选择一个 Markdown 文件。</p>
      <ul v-else class="materials-list" aria-label="项目资料">
        <li v-for="material in view.materials" :key="material.revisionId">
          <label class="material-choice">
            <input v-model="draft" type="checkbox" :value="material.revisionId"
                   :aria-label="material.displayName + ' · ' + material.revisionId.slice(0, 8)"
                   :disabled="busy || !['SUCCEEDED', 'PARTIAL'].includes(material.state)" />
            <span><strong>{{ material.displayName }}</strong>
              <small>{{ material.revisionId.slice(0, 8) }} · {{ stateLabels[material.state] }}</small>
            </span>
          </label>
          <p v-if="material.reason" class="material-gap">{{ materialMessage(material.reason) }}</p>
          <button v-if="selected.has(material.revisionId)" class="secondary" type="button"
                  :disabled="busy" @click="openOriginal(material.revisionId)">查看原文</button>
        </li>
      </ul>
      <button v-if="view.materials.length" type="button" :disabled="busy || !changed || !draft.length"
              @click="saveSelection">保存资料范围</button>
      <button v-if="view.scope.ready.length" type="button" :disabled="busy || changed" @click="beginCheck">开始日常检验</button>
    </template>
    <article v-if="original" class="material-original" aria-labelledby="original-heading">
      <h3 id="original-heading">原文 · {{ original.displayName }}</h3>
      <nav class="project-actions" aria-label="原文分页">
        <button type="button" class="secondary" :disabled="busy || pageNumber === 1"
                @click="openOriginal(original.revisionId, pages.slice(0, -1))">上一页</button>
        <small>第 {{ pageNumber }} 页</small>
        <button type="button" class="secondary" :disabled="busy || !original.nextPage"
                @click="openOriginal(original.revisionId, [...pages, original.nextPage ?? undefined])">下一页</button>
      </nav>
      <div v-for="fragment in original.fragments" :key="fragment.fragmentId">
        <h4>{{ fragment.headingPath.join(' / ') || '正文' }} · 第 {{ fragment.lineStart }}–{{ fragment.lineEnd }} 行</h4>
        <pre tabindex="0">{{ fragment.body }}</pre>
      </div>
    </article>
  </div>
</template>
