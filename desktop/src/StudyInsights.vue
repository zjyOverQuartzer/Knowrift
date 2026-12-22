<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import MaterialSearch from './MaterialSearch.vue'
import Glyph from './Glyph.vue'
import { readOriginal, type Material, type Original, type Scope } from './bridge/materials'
import { canRetestFinding, insightStatus, readInsights, type InsightFinding, type InsightPoint, type InsightSnapshot } from './bridge/insights'
import { graphStates, matchingGraphPoints, pointState, visiblePrerequisites, type GraphFilter } from './insight-graph'
import { evidenceFormat, locateEvidence } from './evidence-location'

const props = defineProps<{ project: string; scope?: Scope; materials: Material[]; changed: boolean; refresh: number; practicing: boolean; sourceError: string;
  currentMaterial: string; expanded: boolean; retestBusy: boolean; retestError: string; canStartDaily: boolean }>()
const emit = defineEmits<{ close: []; source: [point: Selection, origin: HTMLButtonElement, original?: Original]; review: [finding: InsightFinding];
  retest: [finding: InsightFinding]; expand: [open: boolean]; startDaily: [] }>()
const tab = ref<'search' | 'graph' | 'findings' | 'sources'>(props.practicing ? 'graph' : 'search')
const query = ref('')
const filter = ref<GraphFilter>('all')
const filters = { all: '全部', ...graphStates }
const expandControl = ref<HTMLButtonElement>()
const expansion = ref<Record<string, boolean>>({})
type Selection = InsightPoint & { wholeMarkdown?: boolean }
const selected = ref<Selection>()
const original = ref<Original>()
const locating = ref(false)
const location = computed(() => original.value && selected.value
  ? locateEvidence(original.value, selected.value.fragment, selected.value.quote)
  : undefined)
const sourceLabel = computed(() => {
  if (selected.value?.wholeMarkdown) return '打开资料原文'
  if (location.value?.pdfPage) return `查看第 ${location.value.pdfPage} 页`
  if (!selected.value?.fragment) return '浏览资料'
  const format = evidenceFormat(selected.value ? name(selected.value.revision) : '')
  if (format === 'markdown' && location.value?.match) {
    const { first, last } = location.value
    return `定位到原文第 ${first === last ? first : `${first}–${last}`} 行`
  }
  if (format === 'pdf' || format === 'word') return '查看解析文本'
  return '打开资料原文'
})
const finding = ref<InsightFinding>()
const snapshot = ref<InsightSnapshot>()
const pending = ref(false)
const failure = ref(false)
const retry = ref(0)
const labels = { search: '资料检索', graph: '知识图谱', findings: '学习盲点', sources: '资料依据' }
const name = (id: string) => props.materials.find(m => m.revisionId === id)?.displayName ?? '资料'
const nodes = computed(() => props.scope?.graph?.nodes.filter(n => props.scope?.ready.includes(n.id)) ?? [])
const current = computed(() => nodes.value.find(n => n.id === props.currentMaterial)?.id ?? nodes.value[0]?.id)
const term = computed(() => query.value.trim().toLowerCase())
const matches = (value: string) => value.toLowerCase().includes(term.value)
const points = (id: string) => snapshot.value?.points.filter(p => p.revision === id) ?? []
const noExtractedPoints = computed(() => nodes.value.length > 0 && !pending.value && !failure.value &&
  snapshot.value?.points.length === 0)
const groups = computed(() => nodes.value.map(node => {
  const topicMatch = matches(node.label) || matches(name(node.id))
  return { node, points: matchingGraphPoints(points(node.id), term.value, topicMatch, filter.value, state), topicMatch }
}).filter(group => group.points.length || (filter.value === 'all' && group.topicMatch)))
const isOpen = (id: string) => expansion.value[id] ?? (props.expanded || Boolean(term.value) || filter.value !== 'all' || current.value === id)
const topic = (id: string) => nodes.value.find(n => n.id === id)?.label ?? name(id)
const prerequisites = computed(() => visiblePrerequisites(
  props.scope?.graph?.edges ?? [], new Set(groups.value.map(group => group.node.id)),
))
const actionable = computed(() => snapshot.value?.findings.filter(f => ['INCORRECT','INCOMPLETE'].includes(f.status)).length ?? 0)
const state = (point: InsightPoint) => pointState(point, snapshot.value?.findings ?? [])
watch([() => props.project, () => props.scope?.scopeRef, () => props.practicing], () => {
  tab.value = props.practicing ? 'graph' : 'search'
  query.value = ''
  filter.value = 'all'
  selected.value = finding.value = undefined
  snapshot.value = undefined
})
watch([current, term, filter, () => props.expanded], () => { expansion.value = {} })
watch(() => props.expanded, () => {
  if (tab.value === 'graph') void nextTick(() => expandControl.value?.focus())
})
watch(() => [tab.value, props.project, props.scope?.scopeVersion, selected.value] as const,
  async ([view, project, version, point], _old, cleanup) => {
    let valid = true
    cleanup(() => { valid = false })
    original.value = undefined
    locating.value = false
    if (view !== 'sources' || version === undefined || !point?.fragment || point.wholeMarkdown) return
    locating.value = true
    try {
      const result = await readOriginal(project, point.revision, version, undefined, point.fragment)
      if (valid) original.value = result
    } catch {
      // Keep the citation visible when its saved location cannot be read.
    } finally {
      if (valid) locating.value = false
    }
  })
watch(() => [props.project, props.scope?.scopeRef, props.refresh, retry.value] as const, async ([project, scope], _old, cleanup) => {
  let valid = true
  cleanup(() => { valid = false })
  pending.value = Boolean(scope)
  failure.value = false
  if (!scope) return
  try {
    const result = await readInsights(project, scope)
    if (result.code) throw result.code
    if (valid) snapshot.value = result
  } catch {
    if (valid) failure.value = true
  } finally {
    if (valid) pending.value = false
  }
}, { immediate: true })
function pick(point: Selection, from?: InsightFinding) {
  selected.value = point
  finding.value = from
  tab.value = 'sources'
}
function pickTopic(id: string) {
  const node = nodes.value.find(item => item.id === id)
  if (node) pick({ id, title: node.label, revision: id, fragment: node.fragment, quote: '', evaluated: false,
    wholeMarkdown: evidenceFormat(name(id)) === 'markdown' })
}
function pickGraphPoint(point: InsightPoint) {
  const related = snapshot.value?.findings.filter(item => item.source.id === point.id) ?? []
  pick(point, related.find(item => item.status !== 'FIXED') ?? related[0])
}
function openSource(event: MouseEvent) {
  if (selected.value && event.currentTarget instanceof HTMLButtonElement) {
    emit('source', selected.value, event.currentTarget, original.value)
  }
}
</script>

<template>
  <div class="insight-panel">
    <header class="insight-head">
      <span class="insight-brand"><Glyph name="graph" /></span>
      <div><h2 id="insight-title">{{ expanded ? '全屏知识图谱' : '学习洞察' }}</h2><small>当前资料范围<span v-if="scope"> · 版本 {{ scope.scopeVersion }}</span></small></div>
      <button class="icon-only" aria-label="关闭学习洞察" @click="emit('close')"><Glyph name="close" /></button>
    </header>
    <nav v-if="!expanded" class="insight-tabs" aria-label="学习洞察视图">
      <button v-for="(label, key) in labels" :key="key" :aria-pressed="tab === key" @click="tab = key">{{ label }}<span v-if="key === 'findings' && actionable" class="insight-count">{{ actionable }}</span></button>
    </nav>
    <div class="insight-body" v-show="tab === 'search'">
      <p v-if="changed" class="insight-note">当前检索使用已保存的资料范围。</p>
      <MaterialSearch :key="project + ':' + scope?.scopeVersion" :project="project" :scope="scope" :source-error="sourceError"
                      @source="(point, origin) => emit('source', point, origin)" />
    </div>
    <div v-show="tab !== 'search'" class="insight-body">
      <p v-if="changed" class="insight-note">勾选有变动。保存资料范围后，洞察会随之更新。</p>
      <p v-if="pending && !snapshot" class="insight-note" role="status">正在读取本地学习记录…</p>
      <p v-if="failure" class="insight-note" role="status">学习记录暂时无法读取。 <button class="secondary" @click="retry++">重试</button></p>
      <template v-if="tab === 'graph'">
        <div v-if="nodes.length" class="graph-tools">
          <label class="insight-search"><Glyph name="search" /><input v-model="query" type="search" aria-label="搜索知识图谱" placeholder="搜索主题或知识点" /></label>
          <button ref="expandControl" class="secondary" :aria-pressed="expanded" @click="emit('expand', !expanded)">{{ expanded ? '退出全屏' : '全屏图谱' }}</button>
          <nav class="graph-filters" aria-label="筛选知识点状态">
            <button v-for="(label, key) in filters" :key="key" type="button" :aria-pressed="filter === key" @click="filter = key">{{ label }}</button>
          </nav>
        </div>
        <p class="insight-note" v-if="!nodes.length">保存资料范围后，可在这里查看资料主题和提取出的知识点。</p>
        <p class="insight-note" v-else-if="!groups.length && !noExtractedPoints">未找到符合筛选条件的知识点。</p>
        <p class="insight-caption" v-else>资料主题 {{ nodes.length }}<template v-if="snapshot"> · 已有知识点 {{ snapshot.points.length }}</template></p>
        <div v-if="noExtractedPoints" class="graph-empty-state">
          <strong>资料已解析，尚未提取知识点</strong>
          <p v-if="practicing">在日常检验中按提示确认处理，已保存的知识点会显示在图谱里。</p>
          <p v-else-if="changed">请先保存资料范围，再开始日常检验。</p>
          <p v-else>进入日常检验后，按提示确认处理资料，已保存的知识点会显示在图谱里。</p>
          <button v-if="!practicing && !changed" type="button" class="secondary" :disabled="!canStartDaily" @click="emit('startDaily')">
            <Glyph name="play" />开始日常检验
          </button>
        </div>
        <section v-if="groups.length" class="knowledge-map" aria-label="资料与知识点关系图">
          <header class="map-header">
            <strong>资料关系图</strong>
            <small>点击节点查看依据</small>
          </header>
          <div class="map-groups">
          <section v-for="{ node, points: visible } in groups" :key="node.id" class="map-group"
                   :aria-label="name(node.id) + ' 的知识点'">
            <div class="map-branch" :class="{ 'has-points': isOpen(node.id) && visible.length }">
              <button type="button" class="map-node map-document" :title="name(node.id)"
                      :aria-label="'查看资料主题依据 · ' + node.label" @click="pickTopic(node.id)">
                <Glyph name="folder" /><span><small>资料主题</small><strong>{{ node.label }}</strong></span>
              </button>
              <ul v-if="isOpen(node.id) && visible.length" class="map-points">
                <li v-for="point in visible" :key="point.id">
                  <button type="button" class="map-node map-point" :data-state="state(point)" :title="point.title"
                          :aria-label="'查看知识点依据 · ' + point.title + ' · ' + graphStates[state(point)]"
                          @click="pickGraphPoint(point)">
                    <span><strong>{{ point.title }}</strong><small class="map-state">{{ graphStates[state(point)] }}</small></span>
                  </button>
                </li>
              </ul>
            </div>
            <button v-if="visible.length" type="button" class="graph-fold" :aria-expanded="isOpen(node.id)"
                    :aria-label="(isOpen(node.id) ? '折叠' : '展开') + ' ' + name(node.id) + ' 的知识点'"
                    @click="expansion[node.id] = !isOpen(node.id)">{{ isOpen(node.id) ? '折叠' : '展开' }} {{ visible.length }} 个知识点</button>
            <p v-else-if="!pending && !failure && snapshot && !noExtractedPoints" class="map-empty">
              {{ points(node.id).length ? '此资料没有匹配当前筛选的知识点。' : '此资料尚无已保存的知识点。' }}
            </p>
          </section>
          </div>
          <section v-if="prerequisites.length" class="map-prerequisites" aria-label="已记录的先修关系">
            <h3>先修关系</h3>
            <ul>
              <li v-for="edge in prerequisites" :key="JSON.stringify([edge.src, edge.dst])">
                <div class="map-edge" :data-status="edge.status">
                  <button type="button" class="map-node" @click="pickTopic(edge.src)">{{ topic(edge.src) }}</button>
                  <span class="map-arrow" aria-label="先修指向"></span>
                  <button type="button" class="map-node" @click="pickTopic(edge.dst)">{{ topic(edge.dst) }}</button>
                </div>
                <small>{{ edge.status === 'VALID' ? '已确认' : '待确认' }} · {{ edge.reason }}</small>
              </li>
            </ul>
          </section>
        </section>
      </template>
      <template v-else-if="tab === 'findings'">
        <p v-if="snapshot && !snapshot.findings.length" class="insight-note">暂无盲点记录。完成评价后，答错、漏答和待核对的结果会显示在这里。</p>
        <ul class="insight-tree findings-list">
          <li v-for="row in snapshot?.findings" :key="row.id">
            <article class="finding-card">
              <header><h3>{{ row.title }}</h3><span class="state-chip" :data-state="row.status">{{ insightStatus(row.status) }}</span></header>
              <p class="finding-prompt">{{ row.prompt }}</p>
              <dl class="finding-comparison">
                <div><dt>我的回答</dt><dd>{{ row.answer || '暂无记录' }}</dd></div>
                <div><dt>遗漏或答错的点</dt><dd>{{ row.detail || '暂无评价说明' }}</dd></div>
                <div><dt>资料原句</dt><dd>{{ row.source.quote || '暂无已核实引文' }}</dd></div>
              </dl>
              <footer>
                <button type="button" class="secondary" @click="pick(row.source,row)">查看依据</button>
                <button v-if="canRetestFinding(row)" type="button" :disabled="practicing || retestBusy" @click="emit('retest', row)">复测这条</button>
              </footer>
            </article>
          </li>
        </ul>
        <p v-if="practicing && snapshot?.findings.some(canRetestFinding)" class="insight-note">请先保存并退出当前练习，再开始单题复测。</p>
        <p v-if="retestError" class="feedback failed" role="alert">{{ retestError }}</p>
      </template>
      <template v-else-if="tab === 'sources'">
        <p v-if="!selected" class="insight-note">从图谱或盲点选择一项，这里会显示对应资料和原文依据。</p>
        <article v-else class="insight-evidence">
          <h3>{{ selected.title }}</h3>
          <p class="insight-caption">{{ name(selected.revision) }}</p>
          <div class="evidence-location" role="status" :aria-busy="locating">
            <strong>文档位置</strong>
            <span v-if="selected.wholeMarkdown">从文件开头阅读 Markdown 原文</span>
            <span v-else>{{ locating ? '正在核对位置…' : location?.label ?? (selected.fragment ? '暂时无法核对位置。' : '此条依据没有记录具体位置。') }}</span>
          </div>
          <template v-if="finding">
            <span class="state-chip" :data-state="finding.status">{{ insightStatus(finding.status) }}</span>
            <p>{{ finding.prompt }}</p>
            <p v-if="finding.answer"><small>作答记录</small>{{ finding.answer }}</p>
            <p v-if="finding.detail"><small>评价依据</small>{{ finding.detail }}</p>
          </template>
          <blockquote v-if="selected.quote">{{ selected.quote }}</blockquote>
          <button :key="selected.id" class="secondary" :disabled="locating" @click="openSource"><Glyph name="file" />{{ sourceLabel }}</button>
          <p v-if="sourceError" class="feedback failed" role="alert">{{ sourceError }}</p>
          <button v-if="!practicing && finding && (finding.savepoint || finding.index !== null)" class="insight-link" @click="emit('review',finding)">{{ finding.savepoint ? '查看历史作答' : '打开复核与复测' }}</button>
          <button v-if="finding && canRetestFinding(finding)" type="button" :disabled="practicing || retestBusy" @click="emit('retest', finding)">复测这条</button>
          <p v-if="retestError" class="feedback failed" role="alert">{{ retestError }}</p>
        </article>
      </template>
    </div>
  </div>
</template>

<style scoped>
.knowledge-map {
  --connector: var(--graph-connector, #8ca9cf);
  padding: 12px;
  border: 1px solid var(--graph-edge, #d9e4f3);
  border-radius: 12px;
  background: var(--graph-canvas, #f7faff) radial-gradient(var(--graph-dot, #dae5f4) 1px, transparent 1px) 0 0 / 14px 14px;
}
.map-header { display: flex; gap: 4px 8px; flex-wrap: wrap; align-items: baseline; justify-content: space-between; }
.map-header strong, .map-prerequisites h3 { color: var(--graph-heading, #203e68); font-size: 14px; }
.map-header small, .map-prerequisites small, .map-empty { color: var(--graph-muted, #52637b); }
.map-legend, .map-points, .map-prerequisites ul { margin: 0; padding: 0; list-style: none; }
.map-legend { display: flex; gap: 4px 9px; flex-wrap: wrap; margin: 10px 0; }
.map-legend li, .map-state { display: flex; align-items: center; gap: 5px; color: var(--state-ink); font-size: 12px; }
.knowledge-map [data-state=mastered] { --dot: var(--graph-good-dot, #087d59); --state-ink: var(--graph-good, #176348); }
.knowledge-map [data-state=review] { --dot: var(--graph-warn-dot, #ae5b07); --state-ink: var(--graph-warn, #854700); }
.knowledge-map [data-state=unchecked] { --dot: var(--graph-quiet-dot, #687a92); --state-ink: var(--graph-muted, #52637b); }
.map-legend li::before, .map-state::before { content: ""; width: 7px; height: 7px; flex: none; border-radius: 50%; background: var(--dot); }
.map-group { margin-top: 10px; padding: 9px; border: 1px solid #e0e8f4; border-radius: 9px; background: var(--graph-group, #ffffffd9); }
.map-branch { display: grid; align-items: start; }
.map-branch.has-points { grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); gap: 16px; }
.map-node {
  display: flex; align-items: center; justify-content: flex-start; gap: 5px; width: 100%; min-width: 0; min-height: 48px;
  padding: 5px 7px; background: var(--surface-raised); color: var(--graph-text, #20334e); text-align: start;
  border: 1px solid var(--graph-node-border, #c7d7ec); border-radius: 7px; overflow-wrap: anywhere;
}
.map-node:enabled:hover { color: var(--graph-accent, #1746aa); background: var(--graph-tint, #eaf2ff); border-color: var(--graph-hover-border, #8eb1eb); }
.map-node > span { min-width: 0; }
.map-node strong { display: block; font-size: 13px; line-height: 1.35; }
.map-document { position: relative; background: var(--graph-tint, #eaf2ff); color: var(--graph-accent, #214c99); }
.map-document small { display: block; font-size: 11px; }
.map-document .glyph { width: 14px; height: 14px; }
.has-points .map-document::after {
  content: ""; position: absolute; inset-inline-start: 100%; top: 23px; width: 17px; border-top: 1px solid var(--connector);
}
.map-points li { position: relative; padding-inline-start: 9px; padding-bottom: 6px; }
.map-points li:last-child { padding-bottom: 0; }
.map-points li::before {
  content: ""; position: absolute; inset-inline-start: 0; top: 0; bottom: 0; border-inline-start: 1px solid var(--connector);
}
.map-points li:first-child::before { top: 24px; }
.map-points li:last-child::before { bottom: auto; height: 24px; }
.map-points li:only-child::before { display: none; }
.map-points li::after {
  content: ""; position: absolute; inset-inline-start: 0; top: 24px; width: 9px; border-top: 1px solid var(--connector);
}
.map-empty { margin: 7px 0 0; font-size: 12px; }
.graph-empty-state { display: grid; justify-items: start; gap: 8px; margin: 10px 0; padding: 12px; border: 1px solid var(--graph-edge, #dce7f7); border-radius: 10px; background: var(--graph-group, #f5f8ff); }
.graph-empty-state p { color: var(--muted); font-size: 13px; }
.map-prerequisites { border-top: 1px solid var(--graph-edge, #dbe6f5); margin-top: 12px; padding-top: 10px; }
.map-prerequisites h3 { margin: 0 0 8px; }
.map-prerequisites li + li { margin-top: 8px; }
.map-edge { display: grid; grid-template-columns: minmax(0, 1fr) 22px minmax(0, 1fr); align-items: center; }
.map-arrow { position: relative; border-top: 1px solid var(--graph-connector, #6185b8); }
.map-edge[data-status=PENDING] .map-arrow { border-top-style: dashed; }
.map-arrow::after {
  content: ""; position: absolute; right: 1px; top: -3px; width: 5px; height: 5px;
  border-top: 1px solid var(--graph-connector, #6185b8); border-right: 1px solid var(--graph-connector, #6185b8); transform: rotate(45deg);
}
.insight-search input { min-width: 0; }
.graph-tools { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; }
.graph-filters { grid-column: 1 / -1; display: flex; flex-wrap: wrap; gap: 5px; }
.graph-filters button, .graph-fold { min-height: 36px; background: var(--graph-control, #e9eff8); color: var(--graph-control-ink, #344e73); padding: 4px 9px; font-size: 12px; }
.graph-filters button:hover, .graph-fold:hover { background: var(--graph-hover, #dce8fa); }
.graph-filters button[aria-pressed=true] { background: var(--graph-selected, #dce9ff); color: var(--graph-accent, #1745a1); box-shadow: inset 0 0 0 1px var(--graph-selected-border, #95b4ec); }
.graph-fold { margin-top: 7px; }
.finding-card { padding: 13px; border: 1px solid var(--graph-edge, #dbe4f2); border-radius: 10px; background: var(--surface-raised); }
.finding-card header, .finding-card footer { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.finding-card header { justify-content: space-between; }
.finding-card h3 { font-size: 15px; }
.finding-prompt { margin: 6px 0; color: var(--muted); font-size: 13px; }
.finding-comparison { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; margin: 10px 0; }
.finding-comparison > div { display: block; padding: 8px; border: 0; border-radius: 6px; background: var(--graph-control, #f2f6fc); min-width: 0; }
.finding-comparison > div:last-child { grid-column: 1 / -1; background: var(--graph-tint, #edf5ff); }
.finding-comparison dt { font-size: 12px; color: var(--graph-control-ink, #3a557d); font-weight: 650; }
.finding-comparison dd { margin: 4px 0 0; font-size: 13px; white-space: pre-wrap; }
.finding-comparison dd::before { display: none; }
:global(.insight-expanded) .insight-body { width: min(100%, 1540px); margin-inline: auto; padding: clamp(12px, 3vw, 40px); }
:global(.insight-expanded) .map-groups { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 330px), 1fr)); gap: 12px; align-items: start; }
.evidence-location {
  display: grid; gap: 3px; padding: 8px 10px; border-radius: 8px;
  background: var(--graph-tint, #eaf2ff); color: var(--graph-accent, #214c83); font-size: 13px; overflow-wrap: anywhere;
}
</style>
