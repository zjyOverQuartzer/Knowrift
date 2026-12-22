<script setup lang="ts">
import { ref } from 'vue'
import MarkdownReader from './MarkdownReader.vue'
import { materialMessage, searchMaterials, type MaterialSearch, type Scope, type SearchResult, type SearchMode } from './bridge/materials'
import type { InsightPoint } from './bridge/insights'

const props = defineProps<{ project: string; scope?: Scope; sourceError: string }>()
const emit = defineEmits<{ source: [point: InsightPoint, origin: HTMLButtonElement] }>()
const error = ref('')
const searchText = ref('')
const searchMode = ref<SearchMode>('KEYWORD_ONLY')
const searching = ref(false)
const searchLabels = { KEYWORD_ONLY: '关键词检索 · BM25', HYBRID: '混合检索 · BM25 + BGE-M3', SEMANTIC_ONLY: '语义检索 · BGE-M3' }
const searchResult = ref<MaterialSearch>()

async function search() {
  const scope = props.scope
  if (!scope || searching.value || !searchText.value.trim()) return
  searching.value = true
  error.value = ''
  searchResult.value = undefined
  try {
    searchResult.value = await searchMaterials(props.project, scope.scopeVersion, searchText.value.trim(), searchMode.value)
  } catch (cause) {
    error.value = materialMessage(cause)
  } finally {
    searching.value = false
  }
}

function openResult(item: SearchResult, event: MouseEvent) {
  if (!(event.currentTarget instanceof HTMLButtonElement)) return
  emit('source', { id: item.revisionId + item.fragmentId, title: item.displayName,
    revision: item.revisionId, fragment: item.fragmentId, quote: '', evaluated: false }, event.currentTarget)
}
</script>

<template>
  <section v-if="scope?.ready.length" class="material-search" aria-label="资料检索">

    <form class="project-actions" @submit.prevent="search">
      <fieldset class="search-mode" :disabled="searching">
        <legend>检索方式</legend>
        <label><input v-model="searchMode" name="material-search-mode" type="radio" value="KEYWORD_ONLY" />关键词检索</label>
        <label><input v-model="searchMode" name="material-search-mode" type="radio" value="HYBRID" />混合检索</label>
        <label><input v-model="searchMode" name="material-search-mode" type="radio" value="SEMANTIC_ONLY" />语义检索</label>
      </fieldset>
      <label><input aria-label="检索词" v-model="searchText" :disabled="searching" maxlength="500" required placeholder="输入要查找的概念或原句" /></label>
      <button type="submit" :disabled="searching || !searchText.trim()">搜索</button>
    </form>
    <p v-if="error || sourceError" class="feedback failed" role="alert">{{ error || sourceError }}</p>
    <p v-if="searching" class="notice" role="status">{{ searchMode === 'KEYWORD_ONLY' ? '正在查找关键词…' : '正在使用本地向量模型检索…' }}</p>
    <p v-if="searchResult" class="notice">{{ searchLabels[searchResult.mode] }} · 结果绑定范围版本 {{ searchResult.scopeVersion }}</p>
    <p v-for="gap in searchResult?.gaps" :key="gap" class="notice">{{ gap }}</p>
    <ul v-if="searchResult?.results.length" class="search-results" aria-label="检索结果">
      <li v-for="item in searchResult.results" :key="item.revisionId + item.fragmentId">
        <strong>{{ item.displayName }} · {{ item.imageOrigin
          ? '原文第 ' + item.imageOrigin.line + ' 行 · 图片 ' + item.imageOrigin.index + ' OCR'
          : '第 ' + item.lineStart + '–' + item.lineEnd + ' 行' }}</strong>
        <MarkdownReader v-if="/\.(md|markdown)$/i.test(item.displayName)" :text="item.snippet"
                        :project="project" :revision="item.revisionId"
                        :first-line="item.lineStart" :image-origin="item.imageOrigin" />
        <pre v-else>{{ item.snippet }}</pre>
        <button type="button" class="secondary" :disabled="searching" @click="openResult(item, $event)">回看原文位置</button>
      </li>
    </ul>
    <p v-else-if="searchResult" class="notice">当前范围没有匹配片段。</p>
  </section>
  <p v-else class="insight-note">勾选学习资料并保存范围后，即可检索。</p>
</template>
