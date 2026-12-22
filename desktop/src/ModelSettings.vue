
<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { activateModelProfile, listModelProfiles, readModelProfile, readModelProbeReceipt, saveModelSettings, testModelConnection, toggleModelProbe,
  type ModelChange, type ModelProfile, type ModelProfiles, type ModelSettings, type ProbeReceipt } from './bridge/model-settings'
import { readLocalBudget, saveLocalBudget, type LocalBudget } from './bridge/practice'
import { explainPracticeError } from './practice-error'

const current = ref<ModelSettings>()
const listing = ref<ModelProfiles>()
const screen = ref<'list' | 'edit' | 'new'>('list')
const heading = ref<HTMLElement>()
const name = ref('')
let returnFocus: HTMLElement | undefined
const dirty = computed(() => name.value !== (current.value?.name ?? '') ||
  provider.value !== (current.value?.provider ?? '') || endpoint.value !== (current.value?.endpoint ?? '') ||
  model.value !== (current.value?.model ?? '') || keyAction.value !== 'keep')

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
const budget = ref<LocalBudget>()
const budgetMode = ref<'limited' | 'unlimited'>('limited')
const budgetAmount = ref('5.00')
const budgetError = ref('')
const budgetNotice = ref('')
const budgetBusy = ref(false)
const yuan = (micro: number) => (micro / 1e6).toFixed(2)
let timer: ReturnType<typeof setInterval>
let refreshing = false

const messages: Record<string, string> = {
  INVALID_MODEL_CONFIG: '请核对服务商、模型及 Base URL 格式。Base URL 不得包含账号、密钥、查询参数或片段。',
  INVALID_CREDENTIAL: '请输入有效的 API Key，或选择保留或删除。',
  CREDENTIAL_PROTECTION_FAILED: 'Windows 无法保护新密钥，原配置仍生效。',
  CREDENTIAL_WRITE_FAILED: '无法写入凭据区，原配置仍生效。',
  CREDENTIAL_UNAVAILABLE: 'Windows 无法读取或解密当前密钥，请重新输入后保存。',
  CREDENTIAL_ACTION_REQUIRED: '接收方已改变，请选择输入新密钥或删除密钥。',
  PRACTICE_PROFILE_UNAVAILABLE: '这条配置无法用于真实练习，请选择已配置密钥的 DeepSeek Flash。',
  PROBE_RECEIPT_NOT_FOUND: '未找到该测试回执。',
  STALE_CONFIG: '配置已更新，请重新读取设置。',
  COST_ADMISSION_REQUIRED: '当前接收方缺少费用准入，测试未发送。',
  OUTBOUND_DISABLED: '请先开启主动连接测试。',
  PROBE_ALREADY_PENDING: '已有连接测试正在处理，请稍候。',
  DISPATCH_NOT_CURRENT: '测试资格已失效。',
}

function report(issue: unknown) {
  error.value = explainPracticeError(issue, messages[String(issue)] ?? '无法操作模型设置，请检查核心服务并重试。')
}

function loadBudget(value: LocalBudget) {
  budget.value = value
  budgetMode.value = value.budgetLimit === 0 ? 'unlimited' : 'limited'
  if (value.budgetLimit) budgetAmount.value = yuan(value.budgetLimit)
}

async function updateBudget(save = false) {
  if (budgetBusy.value) return
  budgetError.value = budgetNotice.value = ''
  let limit = 0
  if (save && budgetMode.value === 'limited') {
    const amount = budgetAmount.value.trim()
    const [whole, fraction = ''] = amount.split('.')
    limit = (Number(whole) * 100 + Number(fraction.padEnd(2, '0'))) * 10_000
    if (!/^\d+(\.\d{1,2})?$/.test(amount) || !Number.isSafeInteger(limit) || limit <= 0) {
      budgetError.value = '请输入大于零的金额，最多保留两位小数。'
      return
    }
  }
  budgetBusy.value = true
  try {
    loadBudget(save ? await saveLocalBudget(limit) : await readLocalBudget())
    if (save) budgetNotice.value = '本机预算已保存。'
  } catch (issue) {
    budgetError.value = explainPracticeError(issue, save ? '无法保存本机预算，请重新读取后再试。' : '无法读取本机预算，请重试。')
  } finally { budgetBusy.value = false }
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
  name.value = view.name ?? ''
  zeroCostConfirmed.value = false
  provider.value = view.provider
  endpoint.value = view.endpoint
  model.value = view.model
  keyAction.value = 'keep'
  if (keyField.value) keyField.value.value = ''
}

async function refresh() {
  await run(async () => { listing.value = await listModelProfiles() })
}
async function focusHeading() { await nextTick(); heading.value?.focus() }
async function showList(focusId?: string) {
  if (keyField.value) keyField.value.value = ''
  current.value = undefined
  checkedReceipt.value = undefined
  screen.value = 'list'
  await nextTick()
  const editButton = focusId && document.getElementById('edit-model-' + focusId)
  if (editButton) editButton.focus()
  else if (returnFocus?.isConnected) returnFocus.focus()
  else heading.value?.focus()
}
async function back() {
  if (busy.value || (dirty.value && !window.confirm('放弃未保存的修改？'))) return
  error.value = ''
  notice.value = ''
  await showList(current.value?.profileId)
}
async function edit(profile: ModelProfile) {
  await run(async () => {
    const view = await readModelProfile(profile.profileId)
    load(view)
    checkedReceipt.value = undefined
    screen.value = 'edit'
    await focusHeading()
  })
}
async function add(event: MouseEvent) {
  returnFocus = event.currentTarget as HTMLElement
  name.value = provider.value = endpoint.value = model.value = ''
  keyAction.value = 'keep'
  current.value = undefined
  error.value = notice.value = ''
  screen.value = 'new'
  await focusHeading()
}
async function activate(profile: ModelProfile) {
  if (!listing.value) return
  await run(async () => {
    listing.value = await activateModelProfile(profile, listing.value!.activeVersion)
    notice.value = `当前练习配置已切换为「${profile.name}」。`
    await nextTick()
    document.getElementById('edit-model-' + profile.profileId)?.focus()
  })
}
async function save() {
  const view = current.value
  await run(async () => {
    zeroCostConfirmed.value = false
    const apiKey = keyField.value?.value
    if (keyField.value) keyField.value.value = ''
    const saved = await saveModelSettings({
      configVersion: view?.configVersion ?? 0, profileId: view?.profileId ?? '',
      profileRevision: view?.profileRevision ?? 0, name: name.value,
      provider: provider.value, endpoint: endpoint.value,
      model: model.value, keyAction: keyAction.value, apiKey: keyAction.value === 'replace' ? apiKey : undefined,
    })
    screen.value = 'list'
    current.value = undefined
    listing.value = undefined
    await showList()
    listing.value = await listModelProfiles()
    await nextTick()
    if (saved.profileId) document.getElementById('edit-model-' + saved.profileId)?.focus()
    notice.value = '模型配置已保存。'
  })
}
async function reloadEdit() {
  const id = current.value?.profileId
  if (id && (!dirty.value || window.confirm('重新读取会放弃未保存的修改，是否继续？'))) {
    await run(async () => load(await readModelProfile(id)))
  }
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
      current.value = await readModelProfile(view.profileId!)
    } catch (issue) {
      current.value = await readModelProfile(view.profileId!).catch(() => current.value)
      throw issue
    }
  })
}

async function checkReceipt(receipt: ProbeReceipt) {
  await run(async () => {
    checkedReceipt.value = await readModelProbeReceipt(receipt)
    if (current.value?.profileId) current.value = await readModelProfile(current.value.profileId)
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
  void updateBudget()
  timer = setInterval(async () => {
    const pending = current.value?.testState === 'DISPATCHING'
      || current.value?.previousReceipts.some(receipt => receipt.state === 'DISPATCHING')
    if (busy.value || refreshing || !pending) return
    const original = current.value
    refreshing = true
    try {
      const updated = original?.profileId ? await readModelProfile(original.profileId) : original
      if (current.value === original && !busy.value) current.value = updated
    } catch (issue) { report(issue) } finally { refreshing = false }
  }, 350)
})
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <article class="model-settings" :class="{ 'model-list': screen === 'list' }" aria-labelledby="model-settings-heading">
    <template v-if="screen === 'list'">
      <header class="model-list-head">
        <div><h2 id="model-settings-heading" ref="heading" tabindex="-1">模型设置</h2>
          <p>管理 API 配置，选择练习时使用的模型。</p></div>
        <button type="button" :disabled="busy || !listing" @click="add">新增 API</button>
      </header>
      <p v-if="!listing && busy" role="status">正在读取模型配置…</p>
      <button v-if="!listing || error" class="secondary" type="button" :disabled="busy" @click="refresh">重新读取列表</button>
      <div v-if="listing && !listing.profiles.length" class="empty">
        <strong>还没有 API 配置</strong><p>新增配置后，可在这里编辑并选择当前练习模型。</p>
      </div>
      <div v-if="listing?.profiles.length" class="model-table" tabindex="0" role="region" aria-label="API 配置列表">
        <table>
          <thead><tr><th scope="col">配置</th><th scope="col">Base URL</th><th scope="col">API Key</th><th scope="col">操作</th></tr></thead>
          <tbody><tr v-for="profile in listing.profiles" :key="profile.profileId">
            <td><strong>{{ profile.name }}</strong><small>{{ profile.provider }} · {{ profile.model }}</small></td>
            <td class="probe-target">{{ profile.endpoint }}</td>
            <td>{{ profile.credentialProblem ? '不可用' : profile.keyConfigured ? '已配置' : '未配置' }}</td>
            <td><div class="model-row-actions">
              <span v-if="profile.active" class="model-badge">当前使用</span>
              <span v-else-if="!profile.practiceSupported" class="model-muted">暂不支持真实练习</span>
              <button v-else type="button" class="secondary" :disabled="busy || !profile.keyConfigured || !!profile.credentialProblem"
                :aria-label="'设为当前 · ' + profile.name" @click="activate(profile)">设为当前</button>
              <button :id="'edit-model-' + profile.profileId" type="button" class="secondary" :disabled="busy"
                :aria-label="'编辑 · ' + profile.name" @click="edit(profile)">编辑</button>
            </div></td>
          </tr></tbody>
        </table>
      </div>
      <p v-if="listing?.cleanupPending" class="feedback">有旧密文等待清理。</p>
      <section class="local-budget" aria-labelledby="local-budget-heading">
        <h3 id="local-budget-heading">本机模型预算</h3>
        <p>日常检验和面试模拟共用本机预算。实际费用由模型服务商计费。</p>
        <form v-if="budget" @submit.prevent="updateBudget(true)">
          <p class="budget-status">
            当前{{ budget.budgetLimit === 0 ? '不限额' : '上限 ' + yuan(budget.budgetLimit) + ' 元' }}
            · 已预留 {{ yuan(budget.budgetReserved) }} 元
            <template v-if="budget.budgetLimit > 0"> · 剩余 {{ yuan(budget.remaining) }} 元</template>
          </p>
          <div class="budget-fields">
            <label>预算模式
              <select v-model="budgetMode" :disabled="budgetBusy">
                <option value="limited">自定义上限</option>
                <option value="unlimited">不限额</option>
              </select>
            </label>
            <label v-if="budgetMode === 'limited'">预算上限（元）
              <input v-model="budgetAmount" inputmode="decimal" :disabled="budgetBusy" required />
            </label>
            <button type="submit" :disabled="budgetBusy">保存预算</button>
          </div>
          <p v-if="budgetMode === 'unlimited'">不限额时，本机不会因预算停止请求。发送前仍需确认，服务商仍会计费。</p>
        </form>
        <p v-else-if="budgetBusy" role="status">正在读取本机预算…</p>
        <button v-else type="button" class="secondary" @click="updateBudget()">重新读取预算</button>
        <p v-if="budgetError" class="feedback failed" role="alert">{{ budgetError }}</p>
        <p v-if="budgetNotice" role="status">{{ budgetNotice }}</p>
      </section>
    </template>
    <template v-else>
    <button type="button" class="secondary model-back" :disabled="busy" @click="back">返回列表</button>
    <h2 id="model-settings-heading" ref="heading" tabindex="-1">{{ screen === 'new' ? '新增 API' : '编辑 API 配置' }}</h2>
    <form class="model-form" @submit.prevent="save">
      <label>配置名称<input v-model="name" required maxlength="80" /></label>
      <label>服务商<input v-model="provider" required maxlength="80" /></label>
      <label>Base URL<input v-model="endpoint" required maxlength="512"
        placeholder="https://example.com/v1" spellcheck="false" /></label>
      <label>模型<input v-model="model" required maxlength="128" spellcheck="false" /></label>
      <label>API Key 操作
        <select v-model="keyAction">
          <option value="keep">保留现状</option>
          <option value="replace">输入新密钥</option>
          <option v-if="screen === 'edit'" value="remove">删除密钥</option>
        </select>
      </label>
      <label v-if="keyAction === 'replace'">新的 API Key
        <input ref="keyField" type="password" required maxlength="1024" autocomplete="new-password" />
      </label>
      <p>API Key {{ current?.keyConfigured ? '已配置' : '未配置' }}</p>
      <button type="submit" :disabled="busy">保存模型设置</button>
    </form>
    <p v-if="current?.credentialProblem" class="feedback failed">{{ messages.CREDENTIAL_UNAVAILABLE }}</p>
    <p v-if="current?.cleanupPending" class="feedback">有旧密文等待清理。</p>
    <button v-if="current && error === messages.STALE_CONFIG" type="button" class="secondary"
      :disabled="busy" @click="reloadEdit">重新读取设置</button>
    <template v-if="current?.active && current.configVersion">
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
    </template>
      <section v-if="current?.previousReceipts.length" aria-label="旧配置的测试回执">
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
    <p v-if="error" class="feedback failed" role="alert">{{ error }}</p>
    <p v-if="notice" class="feedback" role="status">{{ notice }}</p>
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
.desk .model-settings.model-list { width: min(100%, 66rem); max-width: 66rem; }
.model-list-head { display:flex; justify-content:space-between; align-items:center; gap:1rem; margin-bottom:1rem; flex-wrap:wrap; }
.model-list-head h2 { margin-bottom:0; }
.model-list-head p, .model-muted, td small { color:#52637a; }
.model-table { overflow-x:auto; border:1px solid #dce4ef; border-radius:10px; }
.model-table table { width:100%; border-collapse:collapse; min-width:37rem; text-align:left; }
.model-table :is(th,td) { padding:.75rem; border-bottom:1px solid #e6edf6; }
.model-table th { background:#f4f7fb; }
.model-table tbody tr:last-child td { border-bottom:0; }
.model-table td small { display:block; overflow-wrap:anywhere; }
.model-row-actions { display:flex; gap:.5rem; align-items:center; flex-wrap:wrap; }
.model-badge { background:#e4f5eb; color:#21644c; border-radius:5px; padding:.25rem .45rem; white-space:nowrap; }
.model-back { margin-bottom:.8rem; }
.probe-target { overflow-wrap: anywhere; }
.probe-actions { display: flex; flex-wrap: wrap; gap: 0.55rem; }
.local-budget { margin-top: 1rem; padding: 1rem; border: 1px solid var(--line); border-radius: 10px; background: var(--soft); color: var(--ink); }
.local-budget h3 { margin: 0; }
.local-budget p { margin: 0.5rem 0; }
.budget-fields { display: flex; gap: 0.75rem; flex-wrap: wrap; align-items: end; }
.budget-fields label { display: grid; gap: 0.25rem; }
.budget-fields :is(input,select) { min-height: 2.3rem; width: 10rem; padding: 0.35rem 0.55rem; border: 1px solid var(--line); border-radius: 6px; background: var(--control); color: var(--ink); }
</style>
