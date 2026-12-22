<script setup lang="ts">
import { computed, ref, shallowReactive, watch } from 'vue'
import Glyph from './Glyph.vue'
import { projectMaterials, type Project } from './bridge/materials'
import { projectHistory } from './project-history'
import type { HistoryRow } from './history'

const props = defineProps<{ projects: Project[]; recent: string[]; busy: boolean }>()
defineEmits<{ create: []; open: [Project]; activity: [Project, HistoryRow] }>()
const recentOnly = ref(false)
const asList = ref(false)
try { asList.value = localStorage.getItem('knowrift-layout') === 'list' } catch { /* Storage unavailable. */ }
watch(asList, list => {
  try { localStorage.setItem('knowrift-layout', list ? 'list' : 'grid') } catch { /* Storage unavailable. */ }
})
const query = ref('')
const ordered = computed(() => {
  const rank = new Map(props.recent.map((id, i) => [id, i]))
  const position = (p: Project) => rank.get(p.projectId) ?? Infinity
  return props.projects.filter(p => !recentOnly.value || position(p) < 12)
    .sort((a,b) => position(a) - position(b))
})
async function overview(id: string) {
  const [count, history] = await Promise.all([
    projectMaterials(id).then(view => view.materials.length).catch(() => undefined),
    projectHistory(id),
  ])
  const daily = history.rows.find(row => row.kind === 'daily')
  const round = history.rows.find(row => row.interview)
  const practice = daily?.practice
  const session = daily?.session
  const dailyLabel = history.dailyFailed ? '读取失败' : practice
    ? (practice.current ? '' : '旧范围 · ') + practice.done + ' / ' + practice.total
    : session ? ({ FINISHED: '已结束', SAVED_INCOMPLETE: '未完成', RECOVERABLE: '可恢复', CHECK_RECEIPT: '需核对' }[session.status])
    : '暂无记录'
  const dailyAction = history.dailyFailed ? '' : practice
    ? !practice.current ? '只读查看' : practice.done < practice.total ? '继续检验' : '纠错与总结'
    : session?.activeDraftId ? '恢复草稿' : session?.headSavepointId
      ? session.status === 'SAVED_INCOMPLETE' ? '继续检验' : '查看记录' : ''
  return { count, daily, dailyLabel, dailyAction, round, practice: history.dailyFailed ? undefined : practice,
    last: history.rows[0]?.time ? history.rows[0].date.slice(0,16) : '',
    interviewLabel: history.interviewFailed ? '读取失败' : round ? round.interview?.finished ? '已结束' : '待继续' : '暂无记录' }
}
const summaries = shallowReactive(new Map<string, Awaited<ReturnType<typeof overview>>>())
const cards = computed(() => ordered.value.filter(p => p.name.toLowerCase().includes(query.value.trim().toLowerCase()))
  .map(entry => ({ entry, info: summaries.get(entry.projectId) })))

// Workspace status polls frequently. Only enqueue new projects and bound concurrent reads.
watch(() => JSON.stringify(ordered.value.map(p => p.projectId)), async (_, __, cleanup) => {
  let stopped = false
  cleanup(() => { stopped = true })
  const queue = ordered.value.filter(p => !summaries.has(p.projectId))
  async function load() {
    while (!stopped && queue.length) {
      const id = queue.shift()!.projectId
      const info = await overview(id)
      if (!stopped) summaries.set(id, info)
    }
  }
  await Promise.all([load(), load()])
}, { immediate: true })
</script>

<template>
  <div class="welcome">
    <header class="library-title">
      <h2>我的项目 <small>{{ projects.length }}</small></h2>
      <button v-if="projects.length" :disabled="busy" @click="$emit('create')"><Glyph name="plus" />新建项目</button>
    </header>
    <div v-if="projects.length" class="library">
      <div class="switch" role="group" aria-label="项目范围">
        <button :aria-pressed="!recentOnly" @click="recentOnly=false">全部项目</button>
        <button :aria-pressed="recentOnly" title="最近打开的 12 个项目" @click="recentOnly=true">最近访问</button>
      </div>
      <label><Glyph name="search" /><input v-model="query" type="search" aria-label="搜索项目" placeholder="搜索项目" /></label>
      <div class="switch" role="group" aria-label="项目布局">
        <button v-for="list in [false,true]" :key="String(list)" :aria-label="list ? '列表视图' : '卡片视图'" :aria-pressed="asList === list" @click="asList=list"><Glyph :name="list ? 'list' : 'grid'" /></button>
      </div>
    </div>
    <ul v-if="cards.length" class="library-grid" :class="{ rows: asList }">
      <li v-for="{entry,info} in cards" :key="entry.projectId">
        <button class="project-link" :disabled="busy" @click="$emit('open',entry)">
          <span class="tile"><Glyph name="book" /></span>
          <span class="project-title"><strong>{{ entry.name }}</strong>
            <small>{{ !info ? '读取中…' : info.count == null ? '资料数未知' : info.count + ' 份资料' }}</small>
          </span>
          <Glyph name="arrow" />
        </button>
        <div class="activity">
          <div>日常检验 <span>{{ info?.dailyLabel ?? '…' }}</span></div>
          <progress v-if="info?.practice?.total" aria-label="日常检验进度" :value="info.practice.done" :max="info.practice.total" />
          <div>面试模拟 <span>{{ info?.interviewLabel ?? '…' }}</span></div>
          <small v-if="info?.last">最近学习 {{ info.last }}</small>
        </div>
        <div class="card-actions">
          <button v-if="info?.round" class="secondary" :disabled="busy" @click="$emit('activity',entry,info.round)">
            {{ info.round.interview?.finished ? '查看复盘' : '继续面试' }}
          </button>
          <button v-if="info?.daily && info.dailyAction" :class="{secondary: !info.practice?.current}" :disabled="busy"
            @click="$emit('activity',entry,info.daily)">{{ info.dailyAction }}</button>
          <button v-else class="secondary" :disabled="busy" @click="$emit('open',entry)">进入项目</button>
        </div>
      </li>
    </ul>
    <div v-else-if="!projects.length" class="empty">
      <Glyph name="folder" /><strong>创建第一个学习项目</strong>
      <p>按课程或主题整理资料，开始日常检验或面试模拟。</p>
      <button :disabled="busy" @click="$emit('create')"><Glyph name="plus" />新建项目</button>
    </div>
    <div v-else class="empty">
      <Glyph name="search" /><strong>{{ ordered.length ? '没有匹配的项目' : '暂无最近访问的项目' }}</strong>
      <button v-if="ordered.length" class="secondary" @click="query=''">清空搜索</button>
      <button v-else class="secondary" @click="recentOnly=false">查看全部项目</button>
    </div>
  </div>
</template>
