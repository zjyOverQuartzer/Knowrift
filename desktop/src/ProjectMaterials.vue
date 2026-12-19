<script setup lang="ts">
import MaterialDetail from "./MaterialDetail.vue"
import Glyph from "./Glyph.vue"
import { onMounted, onUnmounted, ref, computed, watch, nextTick } from 'vue'
import { startCheck } from './bridge/checks'
import {
  materialMessage, pickMaterial, projectMaterials, readImportTask, readOriginal, searchMaterials as searchMaterialsApi, selectScope,
  type FileDetail, type Material, type GraphEdit, type MaterialSearch, type Original, type Project, type ProjectMaterials,
} from './bridge/materials'

const props = defineProps<{ project: Project }>()
const emit = defineEmits<{ check: [session: string]; live: [scopeRef: string]; scope: [view: ProjectMaterials, changed: boolean]; material: [revision: string] }>()
const detailChoice = ref<{ id: string; tab: 'progress' | 'parsed' }>()
const fileDetail = ref<InstanceType<typeof MaterialDetail>>()
const stages = ref<Record<string,FileDetail['stage']>>({})
let detailTrigger: HTMLElement | undefined
const detailMaterial = computed(() => view.value?.materials.find(item => item.revisionId === detailChoice.value?.id))
async function showDetail(material: Material, tab: 'progress' | 'parsed', event: Event) {
  emit('material', material.revisionId)
  detailTrigger = event.currentTarget as HTMLElement
  detailChoice.value = { id: material.revisionId, tab }
  await nextTick()
  fileDetail.value?.focus()
}
async function closeDetail() {
  detailChoice.value = undefined
  await nextTick()
  detailTrigger?.focus()
}
function updateDetailStatus(detail: FileDetail) {
  stages.value[detail.revisionId] = detail.stage
  const material = view.value?.materials.find(item => item.revisionId === detail.revisionId)
  if (material && detail.state !== material.state) {
    material.state = detail.state
    material.reason = detail.reason
  }
}
const mode = ref<'local' | 'online'>('local')
let start: { scopeRef: string; key: string } | undefined
const view = ref<ProjectMaterials>()
const draft = ref<string[]>([])
const original = ref<Original>()
const searchText = ref('')
const searchResult = ref<MaterialSearch>()
const pages = ref<(string | undefined)[]>([undefined])
const pageNumber = computed(() => pages.value.length)
const busy = ref(false)
const message = ref('')
const failure = ref('')
const changed = computed(() => JSON.stringify(draft.value) !== JSON.stringify(view.value?.scope.ready ?? []))
const stateLabels = { QUEUED: '排队中', SUCCEEDED: '可使用', PARTIAL: '正文可使用，有缺口', FAILED: '导入失败' }
const selected = computed(() => new Set(view.value?.scope.ready ?? []))
watch([view, changed], ([current, dirty]) => { if (current) emit('scope',current,dirty) })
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
    searchResult.value = undefined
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
    if (active) failure.value = error === 'SOURCE_FIXTURE_UNAVAILABLE' ? '当前资料没有可用的离线题。请单独导入随包的同名资料.md。' : materialMessage(error)
  } finally {
    if (active) busy.value = false
  }
}

const refresh = () => act(load)

function importMarkdown() {
  return act(async () => {
    const picked = await pickMaterial(props.project.projectId)
    if (!picked || !active) return
    let waiting = picked.tasks
    const skipped = picked.failed.length ? '未导入 ' + picked.failed.join('、') : ''
    message.value = '已登记 ' + waiting.length + ' 份资料。' + skipped
    await load()
    for (let attempt = 0; active && waiting.length && attempt < 300; attempt++) {
      const previous = waiting.length
      const states = await Promise.all(waiting.map(t => readImportTask(props.project.projectId, t.taskId)))
      waiting = waiting.filter((_, i) => states[i]?.state === 'QUEUED')
      if (active && waiting.length !== previous) await load()
      if (waiting.length) await new Promise(resolve => setTimeout(resolve, 1000))
    }
    message.value = (waiting.length ? '后台仍在解析，请稍后刷新。' : '导入处理结束，请查看各文件状态。') + skipped
    if (active) await load()
  })
}

const graph = computed(() => view.value?.scope.graph)
const nodes = computed(() => view.value?.scope.ready.flatMap(id => graph.value?.nodes.filter(n => n.id === id) ?? []) ?? [])
const label = (id: string) => nodes.value.find(n => n.id === id)?.label
const fromNode = ref('')
const toNode = ref('')
const reason = ref('')
function reviseGraph(change: GraphEdit) {
  const scope = view.value?.scope
  if (!scope || changed.value || !change.reason.trim()) return
  return act(async () => {
    await selectScope(props.project.projectId, scope.scopeVersion, scope.ready, crypto.randomUUID(), change)
    await load()
    reason.value = fromNode.value = toNode.value = ''
    message.value = '已保存新范围，历史练习仍使用原版本。'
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
  if (mode.value === 'online') return emit('live', scopeRef)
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

function openOriginal(revisionId: string, targetPages: (string | undefined)[] = [undefined], fragmentId?: string) {
  emit('material', revisionId)
  const version = view.value?.scope.scopeVersion
  if (version === undefined) return
  return act(async () => {
    const result = await readOriginal(props.project.projectId, revisionId, version, targetPages.at(-1), fragmentId)
    if (!active || view.value?.scope.scopeVersion !== version) return
    original.value = result
    pages.value = targetPages
  })
}

function search() {
  const current = view.value?.scope
  if (!current || !searchText.value.trim()) return
  return act(async () => {
    searchResult.value = await searchMaterialsApi(props.project.projectId, current.scopeVersion, searchText.value.trim())
  })
}
</script>

<template>
  <div class="project-materials" aria-labelledby="project-heading">
    <div class="project-actions material-head">
      <h2 id="project-heading">学习资料</h2>
      <button type="button" :disabled="busy || !view" @click="importMarkdown"><Glyph name="upload" />选择学习资料（可多选）</button>
      <button type="button" class="secondary" :disabled="busy" @click="refresh"><Glyph name="refresh" />刷新项目</button>
    </div>
    <p v-if="failure" class="feedback failed" role="alert">{{ failure }}</p>
    <p v-if="message" class="feedback" role="status">{{ message }}</p>
    <template v-if="view">
      <p class="notice">范围版本 {{ view.scope.scopeVersion }} · 已选 {{ view.scope.ready.length }} 份资料</p>
      <div v-if="!view.materials.length" class="empty">
        <Glyph name="file" /><strong>添加第一份资料</strong>
        <p>支持 PDF、DOC、DOCX 和 Markdown。导入后勾选资料，保存检验范围。</p>
        <p>体验离线答题，请只导入演示包里的「同名资料.md」。</p>
      </div>
      <ul v-else class="materials-list" aria-label="项目资料">
        <li v-for="material in view.materials" :key="material.revisionId">
          <div class="material-choice">
            <input v-model="draft" type="checkbox" :value="material.revisionId"
                   :aria-label="material.displayName + ' · ' + material.revisionId.slice(0, 8)"
                   :disabled="busy || !['SUCCEEDED', 'PARTIAL'].includes(material.state)" />
            <button type="button" class="file-name" :aria-expanded="detailChoice?.id===material.revisionId"
                    @click="showDetail(material, ['SUCCEEDED','PARTIAL'].includes(material.state) ? 'parsed' : 'progress', $event)">
              <Glyph name="file" /><span><strong>{{ material.displayName }}</strong><small>版本 {{ material.revisionId.slice(0,8) }}</small></span>
            </button>
          </div>
          <button type="button" class="file-state" :data-state="stages[material.revisionId] ?? material.state"
                  :aria-label="`查看处理进度 · ${material.displayName}`"
                  @click="showDetail(material,'progress',$event)">
            {{ material.state==='QUEUED' && stages[material.revisionId]==='PROCESSING' ? '正在解析' : stateLabels[material.state] }}
          </button>
          <p v-if="material.reason" class="material-gap">{{ materialMessage(material.reason) }}</p>
          <button v-if="selected.has(material.revisionId)" class="secondary" type="button"
                  :disabled="busy" @click="openOriginal(material.revisionId)">查看原文</button>
        </li>
      </ul>
      <MaterialDetail v-if="detailMaterial && detailChoice" ref="fileDetail" :key="detailMaterial.revisionId"
                      :project-id="project.projectId" :material="detailMaterial" :initial="detailChoice.tab"
                      @close="closeDetail" @status="updateDetailStatus" />
      <button v-if="view.materials.length" type="button" :disabled="busy || !changed || !draft.length"
              @click="saveSelection">保存资料范围</button>
      <section v-if="view.scope.ready.length" class="practice-bar">
        <h3><Glyph name="book" />日常检验</h3>
        <div class="project-actions" role="radiogroup" aria-label="检验方式">
          <label><input v-model="mode" type="radio" value="local" /> 离线演示</label>
          <label><input v-model="mode" type="radio" value="online" /> DeepSeek 练习</label>
        </div>
        <p class="notice">{{ mode === 'local' ? '使用随包的同名资料.md，离线完成两题。' : '按资料与标题顺序练习。确认发送后，正文及适用的图片 OCR 文字可用于出题。图片文件留在本地。' }}</p>
        <button type="button" :disabled="busy || changed" @click="beginCheck"><Glyph name="play" />开始日常检验</button>
      </section>
      <details v-if="nodes.length" class="study-graph">
        <summary>知识图谱与学习顺序 · {{ nodes.length }} 个资料主题</summary>
        <p class="notice">按已确认的先修关系排序，同等条件下优先学习重要度高的主题。点击「查看依据」定位原文。</p>
        <p v-if="graph?.cycles.length" class="feedback failed">循环内的先修关系已忽略，涉及 {{ graph.cycles.map(label).join('、') }}。</p>
        <fieldset :disabled="busy || changed">
          <legend>{{ changed ? '请先保存资料范围' : '编辑主题与重要度（0 至 5）' }}</legend>
          <form v-for="(node,i) in nodes" :key="node.id" class="project-actions" @submit.prevent="reviseGraph({action:'NODE',src:node.id,dst:node.id,importance:node.importance,reason:node.label})">
            <button type="button" class="secondary" @click="openOriginal(node.id,[undefined],node.fragment)">{{ i+1 }} · 查看依据</button>
            <input v-model="node.label" aria-label="资料主题" required maxlength="160" />
            <input v-model.number="node.importance" aria-label="重要度" type="number" min="0" max="5" required />
            <button>保存主题</button>
          </form>
          <ul>
            <li v-for="edge in graph?.edges" :key="edge.src+edge.dst">
              {{ label(edge.src) }} → {{ label(edge.dst) }} · {{ edge.status==='VALID'?'已确认':edge.status==='PENDING'?'待确认':'已撤销' }} · {{ edge.reason }}
              <button class="secondary" type="button" @click="reviseGraph({action:edge.status==='VALID'?'REVOKED':'VALID',src:edge.src,dst:edge.dst,importance:0,reason:edge.status==='VALID'?'手动撤销':'手动确认先修关系'})">{{ edge.status==='VALID'?'撤销':'确认先修' }}</button>
            </li>
          </ul>
          <form v-if="nodes.length>1" class="project-actions" @submit.prevent="reviseGraph({action:'VALID',src:fromNode,dst:toNode,importance:0,reason})">
            <label>先学<select v-model="fromNode" required><option v-for="n in nodes" :key="n.id" :value="n.id">{{ n.label }}</option></select></label>
            <label>再学<select v-model="toNode" required><option v-for="n in nodes" :key="n.id" :value="n.id">{{ n.label }}</option></select></label>
            <input v-model="reason" maxlength="160" required placeholder="先修理由" aria-label="先修理由" />
            <button :disabled="fromNode===toNode || !reason.trim()">添加先修关系</button>
          </form>
        </fieldset>
      </details>
      <section v-if="view.scope.ready.length" class="material-search" aria-label="资料关键词检索">
        <h3>资料检索</h3>
        <form class="project-actions" @submit.prevent="search">
          <label><span>检索词</span><input v-model="searchText" maxlength="500" required placeholder="输入要查找的概念或原句" /></label>
          <button type="submit" :disabled="busy || !searchText.trim()">搜索</button>
        </form>
        <p v-if="searchResult" class="notice">{{ searchResult.mode === 'KEYWORD_ONLY' ? '仅关键词检索' : '混合检索 · BM25 + BGE-M3' }} · 结果绑定范围版本 {{ searchResult.scopeVersion }}</p>
        <p v-for="gap in searchResult?.gaps" :key="gap" class="notice">{{ gap }}</p>
        <ul v-if="searchResult?.results.length" aria-label="检索结果">
          <li v-for="item in searchResult.results" :key="item.revisionId + item.fragmentId">
            <strong>{{ item.displayName }} · {{ item.imageOrigin
              ? '原文第 ' + item.imageOrigin.line + ' 行 · 图片 ' + item.imageOrigin.index + ' OCR'
              : '第 ' + item.lineStart + '–' + item.lineEnd + ' 行' }}</strong>
            <pre>{{ item.snippet }}</pre>
            <button type="button" class="secondary" :disabled="busy" @click="openOriginal(item.revisionId,[undefined],item.fragmentId)">回看原文位置</button>
          </li>
        </ul>
        <p v-else-if="searchResult" class="notice">当前范围没有匹配片段。</p>
      </section>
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
        <h4>{{ fragment.imageOrigin ? '图片 OCR · 原文第 ' + fragment.imageOrigin.line + ' 行 · 图片 ' + fragment.imageOrigin.index
          : (fragment.headingPath.join(' / ') || '正文') + ' · 第 ' + fragment.lineStart + '–' + fragment.lineEnd + ' 行' }}</h4>
        <pre tabindex="0">{{ fragment.body }}</pre>
      </div>
    </article>
  </div>
</template>
