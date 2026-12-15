<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { readHost, type HostStatus } from './bridge/host'

const host = ref<HostStatus>({ state: 'checking' })
const checkedAt = ref('')
const checking = computed(() => host.value.state === 'checking')
const label = computed(() => {
  const status = host.value
  switch (status.state) {
    case 'available': return '已响应 · v' + status.version
    case 'checking': return '正在检查…'
    case 'preview': return '浏览器预览'
    case 'failed': return '响应异常'
  }
})

async function check() {
  host.value = { state: 'checking' }
  host.value = await readHost()
  checkedAt.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
}
onMounted(check)
</script>

<template>
  <main>
    <aside>
      <div class="brand"><img src="./mark.svg" alt="" width="43" height="43" />知隙</div>
      <p class="wordmark">Knowrift</p>
      <svg class="pages" viewBox="0 0 360 320" fill="none" aria-hidden="true">
        <g v-for="i in 15" :key="i" :transform="`translate(0 ${i * 5.2})`">
          <path d="M-45 65 Q70 40 173 143 L173 214 Q85 136 -45 143" stroke="#c1d6ff"/>
          <path d="M188 145 Q270 68 404 81 L404 153 Q276 144 188 215" stroke="#98eeee"/>
        </g>
        <path d="M238 29 Q240 56 263 59 Q240 61 238 89 Q235 61 212 59 Q235 56 238 29" fill="#f2ffff"/>
        <path d="M285 13 L288 22 L297 25 L288 28 L285 37 L282 28 L273 25 L282 22Z" fill="#a5f2f0"/>
      </svg>
    </aside>
    <section aria-labelledby="title">
      <h1 id="title">桌面自检</h1>
      <p v-if="host.state === 'failed'" class="notice">未能读取宿主版本，请重新检查或重启桌面程序。</p>
      <p v-else-if="host.state === 'preview'" class="notice">请打开桌面程序检查宿主连接。</p>
      <p v-else class="notice">本次检查仅在本机运行，无需模型或密钥。</p>
      <dl aria-live="polite" :aria-busy="checking">
        <div><dt>前端页面</dt><dd class="available">已加载</dd></div>
        <div><dt>桌面宿主</dt><dd :class="host.state">{{ label }}</dd></div>
        <div><dt>Java 核心</dt><dd>尚未接入</dd></div>
        <div><dt>工作进程</dt><dd>未启动</dd></div>
      </dl>
      <footer>
        <button type="button" :disabled="checking" @click="check">
          <svg viewBox="0 0 24 24" width="17" height="17" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round" fill="none" aria-hidden="true">
            <path d="M20 5v6h-6M20 11a8 8 0 1 0-2 6"/>
          </svg>
          {{ checking ? '检查中…' : '重新检查' }}
        </button>
        <small v-if="checkedAt">上次检查 {{ checkedAt }}</small>
      </footer>
    </section>
  </main>
</template>
