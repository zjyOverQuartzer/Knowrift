
import { invoke } from '@tauri-apps/api/core'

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

export const listModelProfiles = () => invoke<ModelProfiles>('manage_model_profiles', { action: 'list' })
export const readModelProfile = (profileId: string) =>
  invoke<ModelSettings>('manage_model_profiles', { action: 'read', profileId })
export const activateModelProfile = (profile: ModelProfile, configVersion: number) =>
  invoke<ModelProfiles>('manage_model_profiles', { action: 'activate', profileId: profile.profileId,
    profileRevision: profile.profileRevision, configVersion })
export const readModelSettings = () => invoke<ModelSettings>('read_model_settings')
export const saveModelSettings = (change: ModelChange) => invoke<ModelSettings>('save_model_settings', { change })
export const toggleModelProbe = (configVersion: number, enabled: boolean) =>
  invoke<ModelSettings>('enable_model_probe', { configVersion, enabled })
export const testModelConnection = (view: ModelSettings, requestId: string, confirmed: boolean) =>
  invoke<{ state: string }>('test_model_connection', { configVersion: view.configVersion, requestId,
    confirmation: { endpoint: view.endpoint, credential: view.keyConfigured, zeroCostConfirmed: confirmed, zeroCostBudget: 0 } })

export const readModelProbeReceipt = (receipt: ProbeReceipt) =>
  invoke<ProbeReceipt>('read_model_probe_receipt', { configVersion: receipt.configVersion, requestId: receipt.requestId })
