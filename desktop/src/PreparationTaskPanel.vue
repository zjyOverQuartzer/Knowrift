<script setup lang="ts">
import { taskActive, taskStatus, type PreparationTask } from './bridge/practice'
import { explainPracticeError, PracticeError } from './practice-error'

defineProps<{ tasks: PreparationTask[]; name: (id: string) => string; error: string; canOpen: boolean }>()
defineEmits<{ open: [PreparationTask]; pause: [PreparationTask]; close: [] }>()
function failure(task: PreparationTask) {
  const error=task.error
  return error ? explainPracticeError(new PracticeError(error.code,error.diagnostic),'提取失败。') : ''
}
</script>

<template>
  <section aria-label="后台任务">
    <header><h2>后台任务</h2><button type="button" class="secondary" @click="$emit('close')">关闭</button></header>
    <p v-if="error" role="alert" class="feedback failed">{{ error }}</p>
    <p v-if="!tasks.length && !error">暂无考点提取任务。</p>
    <ul v-else-if="tasks.length">
      <li v-for="task in tasks" :key="task.projectId + '/' + task.scopeRef">
        <h3>{{ name(task.projectId) }} · 考点提取</h3>
        <p>{{ taskStatus[task.state] }}<template v-if="task.progress"> · 已提取 {{ task.progress.points }} 个考点</template></p>
        <template v-if="task.progress">
          <label>文档理解 {{ task.progress.contextsDone }} / {{ task.progress.contextsTotal }} 节
            <progress :max="task.progress.contextsTotal || 1" :value="task.progress.contextsDone" />
          </label>
          <label>正文提取 {{ task.progress.passagesDone }} / {{ task.progress.passagesTotal }} 段
            <progress :max="task.progress.passagesTotal || 1" :value="task.progress.passagesDone" />
          </label>
        </template>
        <p v-if="task.error" class="feedback failed">{{ failure(task) }}</p>
        <div class="task-actions">
          <button type="button" class="secondary" :disabled="!canOpen" @click="$emit('open',task)">
            {{ task.state === 'complete' && task.progress?.points ? '前往答题' : '查看任务' }}
          </button>
          <button v-if="taskActive(task)" type="button" class="secondary" :disabled="task.state === 'pausing'" @click="$emit('pause',task)">
            {{ task.state === 'queued' ? '暂停排队' : '当前批次后暂停' }}
          </button>
        </div>
      </li>
    </ul>
  </section>
</template>

<style scoped>
header, .task-actions { display: flex; align-items: center; gap: .5rem; flex-wrap: wrap; }
header { justify-content: space-between; }
h2, h3, p, ul { margin: 0; }
section, ul, li, label { display: grid; gap: .55rem; }
ul { list-style: none; padding: 0; }
li { padding: .8rem; border: 1px solid var(--line); border-radius: 8px; background: var(--soft); overflow-wrap: anywhere; }
progress { width: 100%; }
</style>
