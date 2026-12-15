import { invoke, isTauri } from '@tauri-apps/api/core'

export type HostStatus =
  | { state: 'checking' | 'preview' | 'failed' }
  | { state: 'available'; version: string }

export async function readHost(): Promise<HostStatus> {
  if (!isTauri()) return { state: 'preview' }
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    const reply = await Promise.race([
      invoke<unknown>('host_version'),
      new Promise<null>((resolve) => { timer = setTimeout(() => resolve(null), 3000) }),
    ])
    if (typeof reply !== 'string' || !/^\d+\.\d+\.\d+$/.test(reply)) return { state: 'failed' }
    return { state: 'available', version: reply }
  } catch {
    return { state: 'failed' }
  } finally {
    clearTimeout(timer)
  }
}
