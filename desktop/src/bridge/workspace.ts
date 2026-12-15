import { invoke, isTauri } from '@tauri-apps/api/core'

const phases = ['starting', 'ready', 'blocked', 'interrupted', 'disconnected', 'preview'] as const
export type Workspace = {
  phase: typeof phases[number]
  code: string | null
  projects: { projectId: string; name: string }[]
}

export async function readWorkspace(): Promise<Workspace> {
  if (!isTauri()) return { phase: 'preview', code: null, projects: [] }
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    const value = await Promise.race([
      invoke<Workspace>('workspace_state'),
      new Promise<null>((resolve) => { timer = setTimeout(() => resolve(null), 3000) }),
    ])
    if (!value || !phases.includes(value.phase) || !Array.isArray(value.projects)
      || value.projects.some((project) => typeof project?.projectId !== 'string' || typeof project?.name !== 'string')) {
      throw new Error('Invalid status')
    }
    return value
  } catch {
    return { phase: 'disconnected', code: 'CONNECTION_INTERRUPTED', projects: [] }
  } finally {
    clearTimeout(timer)
  }
}

export async function retryCore() {
  if (isTauri()) await invoke('retry_core')
}
