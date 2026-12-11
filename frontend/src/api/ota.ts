import { get, post } from './http'

export interface OtaSimulatorState {
  enabled: boolean
  channel_open: boolean
  robot_type: string | null
  robot_sn: string | null
  active_version: string | null
  current_manifest: Record<string, unknown>[]
  staged_package: Record<string, unknown> | null
  staged_action_id: string | null
  current_action: Record<string, unknown> | null
  current_action_status: string | null
  queued_actions: Record<string, unknown>[]
  history: string[]
  last_download_urls: Record<string, unknown>[]
  last_error: string | null
}

export const getOtaState = () => get<OtaSimulatorState>('/rms/ota/state')
export const pullOtaTasks = () => post<OtaSimulatorState>('/rms/ota/pull')
export const completeOtaAction = () => post<OtaSimulatorState>('/rms/ota/complete')

export const failOtaAction = (detail?: string) => {
  const suffix = detail ? `?detail=${encodeURIComponent(detail)}` : ''
  return post<OtaSimulatorState>(`/rms/ota/fail${suffix}`)
}

export const reportOtaManifest = () => post<OtaSimulatorState>('/rms/ota/manifest/report')
export const queryOtaDownloadUrl = () => post<OtaSimulatorState>('/rms/ota/download-url')
