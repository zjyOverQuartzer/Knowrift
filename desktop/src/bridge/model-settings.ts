
import { invoke } from '@tauri-apps/api/core'
import { PracticeError, type PracticeDiagnostic } from '../practice-error'

function modelInvoke<T>(command: string, args?: Record<string, unknown>) {
  return invoke<T & { code?: string; diagnostic?: PracticeDiagnostic }>(command, args).then(result => {
    if (result.code) throw result.diagnostic ? new PracticeError(result.code, result.diagnostic) : result.code
    return result
  })
}

export interface ProbeReceipt {
  requestId: string
  configVersion: number
  endpoint: string
  testedAt: number
  state: string
}

export interface ModelProfile {
  profileId: string
  name: string
  profileRevision: number
  provider: string
  endpoint: string
  model: string
  active: boolean
  practiceSupported: boolean
  keyConfigured: boolean
  credentialProblem?: string
}
export interface ModelProfiles { profiles: ModelProfile[]; activeVersion: number; cleanupPending?: boolean }

export interface ModelSettings {
  profileId?: string
  name?: string
  profileRevision?: number
  active?: boolean
  previousReceipts: ProbeReceipt[]
  configVersion: number
  provider: string
  endpoint: string
  model: string
  enabled: boolean
  keyConfigured: boolean
  credentialProblem?: string
  cleanupPending?: boolean
  testState?: 'DISPATCHING' | 'ACCEPTED' | 'REJECTED' | 'UNKNOWN' | 'NOT_SENT'
  testedAt?: number
}

export interface ModelChange {
  profileId: string
  profileRevision: number
  name: string
  configVersion: number
  provider: string
  endpoint: string
  model: string
  keyAction: 'keep' | 'remove' | 'replace'
  apiKey?: string
}

export const listModelProfiles = () => modelInvoke<ModelProfiles>('manage_model_profiles', { action: 'list' })
export const readModelProfile = (profileId: string) =>
  modelInvoke<ModelSettings>('manage_model_profiles', { action: 'read', profileId })
export const activateModelProfile = (profile: ModelProfile, configVersion: number) =>
  modelInvoke<ModelProfiles>('manage_model_profiles', { action: 'activate', profileId: profile.profileId,
    profileRevision: profile.profileRevision, configVersion })
export const readModelSettings = () => modelInvoke<ModelSettings>('read_model_settings')
export const saveModelSettings = (change: ModelChange) => modelInvoke<ModelSettings>('save_model_settings', { change })
export const toggleModelProbe = (configVersion: number, enabled: boolean) =>
  modelInvoke<ModelSettings>('enable_model_probe', { configVersion, enabled })
export const testModelConnection = (view: ModelSettings, requestId: string, confirmed: boolean) =>
  modelInvoke<{ state: string }>('test_model_connection', { configVersion: view.configVersion, requestId,
    confirmation: { endpoint: view.endpoint, credential: view.keyConfigured, zeroCostConfirmed: confirmed, zeroCostBudget: 0 } })

export const readModelProbeReceipt = (receipt: ProbeReceipt) =>
  modelInvoke<ProbeReceipt>('read_model_probe_receipt', { configVersion: receipt.configVersion, requestId: receipt.requestId })
