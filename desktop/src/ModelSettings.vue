
<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { readModelSettings, readModelProbeReceipt, saveModelSettings, testModelConnection, toggleModelProbe,
  type ModelChange, type ModelSettings, type ProbeReceipt } from './bridge/model-settings'

const current = ref<ModelSettings>()
const provider = ref('')
const endpoint = ref('')
const model = ref('')
const keyAction = ref<ModelChange['keyAction']>('keep')
const keyField = ref<HTMLInputElement>()
const busy = ref(false)
const zeroCostConfirmed = ref(false)
const checkedReceipt = ref<ProbeReceipt>()
const error = ref('')
const notice = ref('')
let timer: ReturnType<typeof setInterval>
let refreshing = false

const messages: Record<string, string> = {
  INVALID_MODEL_CONFIG: '请核对服务商、模型及 Base URL 格式。Base URL 不得包含账号、密钥、查询参数或片段。',
  INVALID_CREDENTIAL: '请输入有效的 API Key，或选择保留或删除。',
  CREDENTIAL_PROTECTION_FAILED: 'Windows 无法保护新密钥，原配置仍生效。',
  CREDENTIAL_WRITE_FAILED: '无法写入凭据区，原配置仍生效。',
  CREDENTIAL_UNAVAILABLE: 'Windows 无法读取或解密当前密钥，请重新输入后保存。',
  CREDENTIAL_ACTION_REQUIRED: '接收方已改变，请选择输入新密钥或删除密钥。',
  PROBE_RECEIPT_NOT_FOUND: '未找到该测试回执。',
  STALE_CONFIG: '配置已更新，请重新读取设置。',
  COST_ADMISSION_REQUIRED: '当前接收方缺少费用准入，测试未发送。',
  OUTBOUND_DISABLED: '请先开启主动连接测试。',
  PROBE_ALREADY_PENDING: '已有连接测试正在处理，请稍候。',
  DISPATCH_NOT_CURRENT: '测试资格已失效。',
}

function report(issue: unknown) {
  error.value = messages[String(issue)] ?? '无法操作模型设置，请检查核心服务并重试。'
}

async function run(work: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try { await work() } catch (issue) { report(issue) } finally { busy.value = false }
}

function load(view: ModelSettings) {
  current.value = view
  zeroCostConfirmed.value = false
  provider.value = view.provider
  endpoint.value = view.endpoint
  model.value = view.model
  keyAction.value = 'keep'
  if (keyField.value) keyField.value.value = ''
}

async function refresh() {
  await run(async () => load(await readModelSettings()))
}

async function save() {
  const view = current.value
  if (!view) return
  await run(async () => {
    zeroCostConfirmed.value = false
    const apiKey = keyField.value?.value
    if (keyField.value) keyField.value.value = ''
    load(await saveModelSettings({
      configVersion: view.configVersion, provider: provider.value, endpoint: endpoint.value,
      model: model.value, keyAction: keyAction.value, apiKey: keyAction.value === 'replace' ? apiKey : undefined,
    }))
    notice.value = '模型设置已保存。'
  })
}

async function toggle() {
  const view = current.value
  if (!view) return
  zeroCostConfirmed.value = false
  await run(async () => { current.value = await toggleModelProbe(view.configVersion, !view.enabled) })
}

async function probe() {
  const view = current.value
  if (!view || !zeroCostConfirmed.value) return
  await run(async () => {
    zeroCostConfirmed.value = false
    try {
      await testModelConnection(view, crypto.randomUUID().replaceAll('-', ''), true)
      current.value = await readModelSettings()
    } catch (issue) {
      current.value = await readModelSettings().catch(() => current.value)
      throw issue
    }
  })
}

async function checkReceipt(receipt: ProbeReceipt) {
  await run(async () => {
    checkedReceipt.value = await readModelProbeReceipt(receipt)
    current.value = await readModelSettings()
  })
}

const states: Record<string, string> = {
  DISPATCHING: '测试待确认，可能已发送',
  ACCEPTED: '连接通过',
  REJECTED: '连接失败或测试结果已失效',
  UNKNOWN: '可能已发送，对端是否收到无法确定',
  NOT_SENT: '测试未发送',
}

onMounted(() => {
  void refresh()
  timer = setInterval(async () => {
    const pending = current.value?.testState === 'DISPATCHING'
      || current.value?.previousReceipts.some(receipt => receipt.state === 'DISPATCHING')
    if (busy.value || refreshing || !pending) return
    const original = current.value
    refreshing = true
    try {
      const updated = await readModelSettings()
      if (current.value === original && !busy.value) current.value = updated
    } catch (issue) { report(issue) } finally { refreshing = false }
  }, 350)
})
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <article class="model-settings" aria-labelledby="model-settings-heading">
    <h2 id="model-settings-heading">模型设置</h2>
    <form v-if="current" class="model-form" @submit.prevent="save">
      <label>服务商<input v-model="provider" required maxlength="80" /></label>
      <label>Base URL<input v-model="endpoint" required maxlength="512"
        placeholder="https://example.com/v1" spellcheck="false" /></label>
      <label>模型<input v-model="model" required maxlength="128" spellcheck="false" /></label>
      <label>API Key 操作
        <select v-model="keyAction">
          <option value="keep">保留现状</option>
          <option value="replace">输入新密钥</option>
          <option value="remove">删除密钥</option>
        </select>
      </label>
      <label v-if="keyAction === 'replace'">新的 API Key
        <input ref="keyField" type="password" required maxlength="1024" autocomplete="new-password" />
      </label>
      <p>API Key {{ current.keyConfigured ? '已配置' : '未配置' }}</p>
      <button type="submit" :disabled="busy">保存模型设置</button>
    </form>
    <p v-if="error" class="feedback failed" role="alert">{{ error }}</p>
    <p v-if="notice" class="feedback" role="status">{{ notice }}</p>
    <p v-if="current?.credentialProblem" class="feedback failed">{{ messages.CREDENTIAL_UNAVAILABLE }}</p>
    <p v-if="current?.cleanupPending" class="feedback">有旧密文等待清理。</p>
    <button v-if="!current || error === messages.STALE_CONFIG" type="button" class="secondary"
      :disabled="busy" @click="refresh">重新读取设置</button>
    <template v-if="current?.configVersion">
      <h3>主动连接测试</h3>
      <p class="probe-target">接收地址 {{ current.endpoint }} · 配置版本 {{ current.configVersion }}</p>
      <p>固定合成请求{{ current.keyConfigured ? '将附带已保存的 API Key' : '不附带 API Key' }}。</p>
      <label v-if="current.enabled">
        <input v-model="zeroCostConfirmed" type="checkbox" :disabled="busy" />
        我确认此接收方的本次测试零费用
      </label>
      <div class="probe-actions">
        <button type="button" class="secondary" :disabled="busy" @click="toggle">
          {{ current.enabled ? '关闭主动连接测试' : '开启主动连接测试' }}
        </button>
        <button type="button" :disabled="busy || !current.enabled || !zeroCostConfirmed || current.testState === 'DISPATCHING'"
          @click="probe">发送一条测试请求</button>
      </div>
      <p role="status">
        {{ states[current.testState ?? ''] ?? '未测试' }}
        <time v-if="current.testedAt">{{ new Date(current.testedAt).toLocaleString('zh-CN') }}</time>
      </p>
      <section v-if="current.previousReceipts.length" aria-label="旧配置的测试回执">
        <h3>旧配置的测试回执</h3>
        <ul>
          <li v-for="receipt in current.previousReceipts" :key="receipt.requestId" class="probe-target">
            旧配置版本 {{ receipt.configVersion }} · {{ states[receipt.state] }} · {{ receipt.endpoint }}
            <button type="button" class="secondary" :disabled="busy" @click="checkReceipt(receipt)">刷新此回执</button>
          </li>
        </ul>
        <p v-if="checkedReceipt" role="status">
          已读取配置版本 {{ checkedReceipt.configVersion }} 的回执 · {{ states[checkedReceipt.state] }}
        </p>
      </section>
    </template>
  </article>
</template>

<style scoped>
.model-settings { max-width: 42rem; padding-block: 0.5rem; }
.model-form { display: grid; gap: 0.65rem; }
.model-form label { display: grid; gap: 0.3rem; }
.model-form input, .model-form select {
  width: 100%; min-height: 2.3rem; padding: 0.35rem 0.55rem;
  border: 1px solid #98a8bc; border-radius: 0.4rem; background: white; color: #12233a;
}
.model-form button { justify-self: start; }
.model-form p { margin: 0; }
.probe-target { overflow-wrap: anywhere; }
.probe-actions { display: flex; flex-wrap: wrap; gap: 0.55rem; }
</style>
