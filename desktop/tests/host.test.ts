import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { invoke, isTauri } from '@tauri-apps/api/core'
import App from '../src/App.vue'
import { readHost } from '../src/bridge/host'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn(), isTauri: vi.fn() }))
beforeEach(() => { vi.mocked(isTauri).mockReturnValue(true) })
afterEach(() => { vi.resetAllMocks(); vi.useRealTimers() })

test('preview does not send any commands', async () => {
  vi.mocked(isTauri).mockReturnValue(false)
  expect(await readHost()).toEqual({ state: 'preview' })
  expect(invoke).not.toHaveBeenCalled()
})

test('the only command is a version read with no user input', async () => {
  vi.mocked(invoke).mockResolvedValue('0.1.0')
  expect(await readHost()).toEqual({ state: 'available', version: '0.1.0' })
  expect(vi.mocked(invoke).mock.calls).toEqual([['host_version']])
})

test('untrusted values and errors are not displayed', async () => {
  vi.mocked(invoke).mockResolvedValueOnce('<script>').mockRejectedValueOnce(new Error('private'))
  expect(await readHost()).toEqual({ state: 'failed' })
  expect(await readHost()).toEqual({ state: 'failed' })
})

test('an unresponsive host can be retried', async () => {
  vi.useFakeTimers()
  vi.mocked(invoke).mockReturnValueOnce(new Promise(() => {})).mockResolvedValueOnce('0.1.0')
  const first = readHost()
  await vi.advanceTimersByTimeAsync(3000)
  expect(await first).toEqual({ state: 'failed' })
  expect((await readHost()).state).toBe('available')
})

test('initial render never claims application readiness', async () => {
  const page = await renderToString(createSSRApp(App))
  expect(page).toContain('正在启动')
  expect(page).not.toContain('工作区已就绪')
  expect(page).toContain('未启动')
  expect(page).not.toContain('已响应')
})
