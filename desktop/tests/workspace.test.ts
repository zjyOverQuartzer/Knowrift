import { afterEach, expect, test, vi } from 'vitest'
import { invoke, isTauri } from '@tauri-apps/api/core'
import { readWorkspace, retryCore } from '../src/bridge/workspace'

vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn(), isTauri: vi.fn() }))
afterEach(() => { vi.resetAllMocks(); vi.useRealTimers() })

test('browser preview never asks for local workspace access', async () => {
  expect((await readWorkspace()).phase).toBe('preview')
  await retryCore()
  expect(invoke).not.toHaveBeenCalled()
})

test('uses only the workspace status and core retry commands', async () => {
  vi.mocked(isTauri).mockReturnValue(true)
  vi.mocked(invoke).mockResolvedValueOnce({ phase: 'ready', code: null, projects: [] })
  expect(await readWorkspace()).toEqual({ phase: 'ready', code: null, projects: [] })
  await retryCore()
  expect(vi.mocked(invoke).mock.calls).toEqual([['workspace_state'], ['retry_core']])
})

test('a timed out or malformed workspace reply is reported as disconnected', async () => {
  vi.mocked(isTauri).mockReturnValue(true)
  vi.useFakeTimers()
  vi.mocked(invoke).mockReturnValueOnce(new Promise(() => {}))
    .mockResolvedValueOnce({ phase: 'ready', code: null, projects: [null] })
  const pending = readWorkspace()
  await vi.advanceTimersByTimeAsync(3000)
  expect((await pending).phase).toBe('disconnected')
  expect((await readWorkspace()).phase).toBe('disconnected')
})
