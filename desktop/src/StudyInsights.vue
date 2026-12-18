<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import Glyph from './Glyph.vue'
import { type Material, type Scope } from './bridge/materials'
import { insightStatus, readInsights, type InsightFinding, type InsightPoint, type InsightSnapshot } from './bridge/insights'

const props = defineProps<{ project: string; scope?: Scope; materials: Material[]; changed: boolean; refresh: number; practicing: boolean }>()
const emit = defineEmits<{ close: []; source: [point: InsightPoint]; review: [finding: InsightFinding] }>()
const tab = ref<'graph' | 'findings' | 'sources'>('graph')
const query = ref('')
const selected = ref<InsightPoint>()
const finding = ref<InsightFinding>()
const expanded = ref('')
const snapshot = ref<InsightSnapshot>()
const pending = ref(false)
const failure = ref(false)
const retry = ref(0)
const labels = { graph: '知识图谱', findings: '学习盲点', sources: '资料依据' }
const name = (id: string) => props.materials.find(m => m.revisionId === id)?.displayName ?? '资料'
const nodes = computed(() => props.scope?.graph?.nodes.filter(n => props.scope?.ready.includes(n.id)) ?? [])
const matches = (value: string) => value.toLowerCase().includes(query.value.trim().toLowerCase())
const points = (id: string) => snapshot.value?.points.filter(p => p.revision === id) ?? []
const visibleNodes = computed(() => nodes.value.filter(n => matches(n.label) || matches(name(n.id)) || points(n.id).some(p => matches(p.title))))
const relevantPoints = (id: string) => points(id).filter(p => matches(p.title) || matches(name(id)) || matches(nodes.value.find(n => n.id === id)?.label ?? ''))
const topic = (id: string) => nodes.value.find(n => n.id === id)?.label ?? name(id)
const actionable = computed(() => snapshot.value?.findings.filter(f => ['INCORRECT','INCOMPLETE'].includes(f.status)).length ?? 0)
const status = (id: string) => snapshot.value?.findings.find(f => f.source.id === id)?.status
watch(() => [props.project, props.scope?.scopeRef], () => {
  tab.value = 'graph'
  query.value = ''
  selected.value = finding.value = undefined
  expanded.value = ''
  snapshot.value = undefined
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
function pick(point: InsightPoint, from?: InsightFinding) {
  selected.value = point
  finding.value = from
  tab.value = 'sources'
}
</script>

<template>
  <div class="insight-panel">
    <header class="insight-head">
      <span class="insight-brand"><Glyph name="graph" /></span>
      <div><h2 id="insight-title">学习洞察</h2><small>当前资料范围<span v-if="scope"> · 版本 {{ scope.scopeVersion }}</span></small></div>
      <button class="icon-only" aria-label="关闭学习洞察" @click="emit('close')"><Glyph name="close" /></button>
    </header>
    <nav class="insight-tabs" aria-label="学习洞察视图">
      <button v-for="(label, key) in labels" :key="key" :aria-pressed="tab === key" @click="tab = key">{{ label }}<span v-if="key === 'findings' && actionable" class="insight-count">{{ actionable }}</span></button>
    </nav>
    <div class="insight-body">
      <p v-if="changed" class="insight-note">勾选有变动。保存资料范围后，洞察会随之更新。</p>
      <p v-if="pending && !snapshot" class="insight-note" role="status">正在读取本地学习记录…</p>
      <p v-if="failure" class="insight-note" role="status">学习记录暂时无法读取。 <button class="secondary" @click="retry++">重试</button></p>
      <template v-if="tab === 'graph'">
        <label v-if="nodes.length" class="insight-search"><Glyph name="search" /><input v-model="query" type="search" aria-label="搜索知识图谱" placeholder="搜索主题或知识点" /></label>
        <p class="insight-note" v-if="!nodes.length">保存资料范围后，可在这里查看资料主题和提取出的知识点。</p>
        <p class="insight-note" v-else-if="!visibleNodes.length">未找到匹配的主题或知识点。</p>
        <p class="insight-caption" v-else>资料主题 {{ nodes.length }}<template v-if="snapshot"> · 已有知识点 {{ snapshot.points.length }}</template></p>
        <ul class="insight-tree">
          <li v-for="node in visibleNodes" :key="node.id">
            <button class="node-button" :aria-expanded="expanded === node.id" @click="expanded = expanded === node.id ? '' : node.id">
              <Glyph name="folder" /><span><strong>{{ node.label }}</strong><small>{{ name(node.id) }}</small></span><Glyph name="arrow" />
            </button>
            <div v-if="expanded === node.id || query.trim()" class="insight-branch">
              <button class="insight-link" @click="pick({id:node.id,title:node.label,revision:node.id,fragment:node.fragment,quote:'',evaluated:false})">查看主题依据</button>
              <button v-for="point in relevantPoints(node.id)" :key="point.id" class="node-button point" @click="pick(point)">
                <Glyph name="file" /><span><strong>{{ point.title }}</strong><small v-if="status(point.id)">{{ insightStatus(status(point.id)!) }}</small><small v-else>{{ point.evaluated ? '已评价' : '未检验' }}</small></span>
              </button>
              <p v-if="snapshot && !points(node.id).length" class="insight-note">当前只有资料主题，暂无已保存的知识点。</p>
              <ul class="insight-relations">
                <li v-for="edge in scope?.graph?.edges.filter(e => e.status !== 'REVOKED' && (e.src === node.id || e.dst === node.id))" :key="edge.src+edge.dst">
                  {{ topic(edge.src) }} → {{ topic(edge.dst) }}
                  <small>{{ edge.status === 'VALID' ? '已确认' : '待确认' }} · {{ edge.reason }}</small>
                </li>
              </ul>
            </div>
          </li>
        </ul>
      </template>
      <template v-else-if="tab === 'findings'">
        <p v-if="snapshot && !snapshot.findings.length" class="insight-note">暂无盲点记录。完成评价后，答错、漏答和待核对的结果会显示在这里。</p>
        <ul class="insight-tree">
          <li v-for="row in snapshot?.findings" :key="row.id">
            <button class="node-button" @click="pick(row.source,row)"><span><small class="state-chip" :data-state="row.status">{{ insightStatus(row.status) }}</small><strong>{{ row.title }}</strong><small>{{ row.prompt }}</small></span><Glyph name="arrow" /></button>
          </li>
        </ul>
      </template>
      <template v-else>
        <p v-if="!selected" class="insight-note">从图谱或盲点选择一项，这里会显示对应资料和原文依据。</p>
        <article v-else class="insight-evidence">
          <h3>{{ selected.title }}</h3>
          <p class="insight-caption">{{ name(selected.revision) }}</p>
          <template v-if="finding">
            <span class="state-chip" :data-state="finding.status">{{ insightStatus(finding.status) }}</span>
            <p>{{ finding.prompt }}</p>
            <p v-if="finding.answer"><small>作答记录</small>{{ finding.answer }}</p>
            <p v-if="finding.detail"><small>评价依据</small>{{ finding.detail }}</p>
          </template>
          <blockquote v-if="selected.quote">{{ selected.quote }}</blockquote>
          <button class="secondary" @click="emit('source',selected)"><Glyph name="file" />打开资料原文</button>
          <button v-if="!practicing && finding && (finding.savepoint || finding.index !== null)" class="insight-link" @click="emit('review',finding)">{{ finding.savepoint ? '查看历史作答' : '打开复核与复测' }}</button>
        </article>
      </template>
    </div>
  </div>
</template>
