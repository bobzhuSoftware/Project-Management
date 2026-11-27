import axios from 'axios'
import type { AppSettings, BuildRecordDto, GitDiffDto, GitFileChange, GitStatusDto, GitSyncResultDto, ProjectCategory, ProjectDto, Reach, ScaffoldDraft, ScaffoldRuleDto } from './types'

const api = axios.create({ baseURL: '/api', timeout: 30000 })

/**
 * For calls whose duration the backend already bounds itself (command timeout, stop command +
 * process/port kill, per-step git timeouts, tunnel start timeout). A client-side cut-off would
 * report a failure while the work is still running on the server.
 */
const SERVER_BOUNDED = { timeout: 0 }

export interface LaunchPayload {
  id?: string
  name: string
  startCommand: string
  stopCommand?: string
  ports: number[]
}

export interface ProjectCommandPayload {
  id?: string
  name: string
  command: string
  requireStopped?: boolean
  script?: boolean
  timeoutSeconds?: number | null
  buildForLaunchId?: string | null
  /** Index into the request's launches, for linking a launch that is created by the same save. */
  buildForLaunchIndex?: number | null
}

export interface ProjectPayload {
  name: string
  rootDirectory: string
  description?: string
  category: ProjectCategory
  pushEnabled?: boolean
  launches: LaunchPayload[]
  commands: ProjectCommandPayload[]
}

export const projectsApi = {
  list: () => api.get<ProjectDto[]>('/projects').then(r => r.data),
  create: (p: ProjectPayload) => api.post<ProjectDto>('/projects', p).then(r => r.data),
  update: (id: string, p: ProjectPayload) => api.put<ProjectDto>(`/projects/${id}`, p).then(r => r.data),
  remove: (id: string) => api.delete(`/projects/${id}`),
  runCommand: (id: string, commandId: string) =>
    api.post<string>(`/projects/${id}/commands/${commandId}/run`, null, SERVER_BOUNDED).then(r => r.data),
  stopCommand: (id: string, commandId: string) =>
    api.post<boolean>(`/projects/${id}/commands/${commandId}/stop`).then(r => r.data),
  reorder: (orderedIds: string[]) => api.put('/projects/reorder', orderedIds),
  openFolder: (id: string) => api.post(`/projects/${id}/open-folder`),
  setPushEnabled: (id: string, enabled: boolean) =>
    api.put<ProjectDto>(`/projects/${id}/push-enabled`, { enabled }).then(r => r.data),
}

export const launchesApi = {
  start: (launchId: string) => api.post<ProjectDto>(`/launches/${launchId}/start`).then(r => r.data),
  stop: (launchId: string) => api.post<ProjectDto>(`/launches/${launchId}/stop`, null, SERVER_BOUNDED).then(r => r.data),
  setReach: (launchId: string, reach: Reach, shareTtlMinutes?: number | null) =>
    api.put<ProjectDto>(`/launches/${launchId}/reach`, { reach, shareTtlMinutes }, SERVER_BOUNDED).then(r => r.data),
  builds: (launchId: string) => api.get<BuildRecordDto[]>(`/launches/${launchId}/builds`).then(r => r.data),
}

export interface LogFileEntry {
  filename: string
  size: number
  modifiedAt: string
}

export const gitApi = {
  status: (id: string, refresh = false, checkRemote = false) =>
    api.get<GitStatusDto>(`/projects/${id}/git/status`, { params: { refresh, checkRemote } }).then(r => r.data),
  sync: (id: string, message: string, paths?: string[]) =>
    api.post<GitSyncResultDto>(`/projects/${id}/git/sync`, { message, paths }, SERVER_BOUNDED).then(r => r.data),
  pull: (id: string, force = false) =>
    api.post<GitSyncResultDto>(`/projects/${id}/git/pull`, null, { ...SERVER_BOUNDED, params: { force } }).then(r => r.data),
  diff: (id: string, path: string, staged: boolean) =>
    api.get<GitDiffDto>(`/projects/${id}/git/diff`, { params: { path, staged } }).then(r => r.data),
  incoming: (id: string) =>
    api.get<GitFileChange[]>(`/projects/${id}/git/incoming`).then(r => r.data),
  incomingDiff: (id: string, path: string) =>
    api.get<GitDiffDto>(`/projects/${id}/git/incoming-diff`, { params: { path } }).then(r => r.data),
}

export const settingsApi = {
  get: () => api.get<AppSettings>('/settings').then(r => r.data),
  save: (s: AppSettings) => api.put<AppSettings>('/settings', s).then(r => r.data),
}

export const scaffoldApi = {
  preview: (rootDirectory: string, copyFromProjectId?: string | null) =>
    api.post<ScaffoldDraft>('/scaffold/preview', { rootDirectory, copyFromProjectId: copyFromProjectId || null })
      .then(r => r.data),
  rules: () => api.get<ScaffoldRuleDto[]>('/scaffold/rules').then(r => r.data),
  saveRules: (rules: ScaffoldRuleDto[]) => api.put<ScaffoldRuleDto[]>('/scaffold/rules', rules).then(r => r.data),
  defaultRules: () => api.get<ScaffoldRuleDto[]>('/scaffold/rules/defaults').then(r => r.data),
  learnRules: () => api.get<ScaffoldRuleDto[]>('/scaffold/rules/learn').then(r => r.data),
}

export const logsApi = {
  streamUrl: (kind: LogKind, id: string) => `/api${logsBasePath(kind, id)}/stream`,
  history: (kind: LogKind, id: string) =>
    api.get<LogFileEntry[]>(`${logsBasePath(kind, id)}/history`).then(r => r.data),
  historyContent: (kind: LogKind, id: string, filename: string, tail?: number) =>
    api.get<string>(`${logsBasePath(kind, id)}/history/${encodeURIComponent(filename)}`,
      { params: tail ? { tail } : undefined, responseType: 'text', transformResponse: x => x }).then(r => r.data),
  downloadLatestUrl: (kind: LogKind, id: string) => `/api${logsBasePath(kind, id)}/download`,
  latestContent: (kind: LogKind, id: string) =>
    api.get<string>(`${logsBasePath(kind, id)}/download`,
      { responseType: 'text', transformResponse: x => x }).then(r => r.data),
  historyDownloadUrl: (kind: LogKind, id: string, filename: string) =>
    `/api${logsBasePath(kind, id)}/history/${encodeURIComponent(filename)}?download=true`,
}

export type LogKind = 'launch' | 'command'

const logsBasePath = (kind: LogKind, id: string) =>
  kind === 'command' ? `/commands/${id}/logs` : `/launches/${id}/logs`

export const logSourceApi = logsApi

/** Mirrors the backend's com.pm.config.ErrorCode, returned as `code` in every API error body. */
export type ApiErrorCode =
  | 'NOT_FOUND' | 'BAD_REQUEST' | 'CONFLICT'
  | 'COMMAND_FAILED' | 'COMMAND_CANCELLED' | 'COMMAND_TIMEOUT'
  | 'INTERNAL'

interface ApiErrorBody { code?: ApiErrorCode; error?: string }

export function extractError(err: unknown): string {
  if (axios.isAxiosError(err)) {
    const data = err.response?.data as ApiErrorBody | undefined
    return data?.error || err.message
  }
  return err instanceof Error ? err.message : String(err)
}

/** The API error code, or undefined for network errors / non-API failures. */
export function extractErrorCode(err: unknown): ApiErrorCode | undefined {
  if (!axios.isAxiosError(err)) return undefined
  return (err.response?.data as ApiErrorBody | undefined)?.code
}
