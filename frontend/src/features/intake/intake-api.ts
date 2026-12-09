export interface ResumeSummary {
  id: string
  fileName: string
  sha256: string
  coverageWarnings: string[]
}

export interface ResumeBlock {
  id: string
  location: string
  text: string
  editable: boolean
}

export interface JobSnapshot {
  id: string
  text: string
  sourceUrl: string | null
}

export interface IntakeCase {
  id: string
  title?: string | null
  resume: ResumeSummary | null
  job: JobSnapshot | null
}

export interface ConversationTurn {
  id: string
  question: string
  answer: string
  number: number
}

export interface ModelSettings {
  configured: boolean
  baseUrl: string
  model: string
  hasApiKey: boolean
}

interface ModelDraft {
  baseUrl: string
  model: string
  apiKey?: string
}

const modelSettingsPath = '/api/settings/model'

export class IntakeError extends Error {
  readonly status: number

  constructor(status: number, detail: string) {
    super(detail)
    this.status = status
  }
}

export function createIntakeTransport(request: typeof fetch = fetch) {
  async function receive(path: string, init: RequestInit = {}) {
    const response = await request(path, {
      ...init,
      credentials: 'same-origin',
    })
    if (!response.ok) {
      const problem = await response.json().catch(() => null)
      const detail =
        typeof problem?.detail === 'string' && problem.detail.trim()
      throw new IntakeError(
        response.status,
        detail || `请求失败（HTTP ${response.status}）。`,
      )
    }
    return response
  }

  async function send<T>(path: string, init?: RequestInit): Promise<T> {
    const response = await receive(path, init)
    return response.status === 204 ? (undefined as T) : response.json()
  }

  async function mutate<T>(path: string, init: RequestInit): Promise<T> {
    const { token, headerName } = await send<{
      token: string
      headerName: string
    }>('/api/csrf', { signal: init.signal })
    const headers = new Headers(init.headers)
    headers.set(headerName, token)
    return send<T>(path, { ...init, headers })
  }

  return { send, mutate, receive }
}

export const casePath = (id: string) => `/api/cases/${encodeURIComponent(id)}`
const resumePath = (caseId: string, versionId: string) =>
  `${casePath(caseId)}/resumes/${encodeURIComponent(versionId)}`
export const resumeFilePath = (caseId: string, versionId: string) =>
  `${resumePath(caseId, versionId)}/file`

export function createIntakeApi(request: typeof fetch = fetch) {
  const { send, mutate, receive } = createIntakeTransport(request)
  return {
    modelSettings: () => send<ModelSettings>(modelSettingsPath),
    saveModel: (draft: ModelDraft) =>
      mutate<ModelSettings>(modelSettingsPath, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(draft),
      }),
    testModel: (draft: ModelDraft) =>
      mutate<{ message: string }>(`${modelSettingsPath}/test`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(draft),
      }),
    listCases: () => send<IntakeCase[]>('/api/cases'),
    createCase: () => mutate<IntakeCase>('/api/cases', { method: 'POST' }),
    readCase: (id: string) => send<IntakeCase>(casePath(id)),
    conversation: (id: string) =>
      send<ConversationTurn[]>(`${casePath(id)}/conversation`),
    sendMessage: (caseId: string, id: string, text: string) =>
      mutate<ConversationTurn>(`${casePath(caseId)}/conversation`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id, text }),
      }),
    uploadResume: (caseId: string, file: File) => {
      const body = new FormData()
      body.set('file', file)
      return mutate<ResumeSummary>(`${casePath(caseId)}/resumes`, {
        method: 'POST',
        body,
      })
    },
    blocks: (caseId: string, versionId: string) =>
      send<ResumeBlock[]>(`${resumePath(caseId, versionId)}/blocks`),
    previewResume: async (
      caseId: string,
      versionId: string,
      signal: AbortSignal,
    ) => {
      const response = await receive(
        `${resumePath(caseId, versionId)}/preview`,
        { signal },
      )
      if (
        response.headers.get('Content-Type')?.split(';')[0] !==
        'application/pdf'
      ) {
        throw new IntakeError(502, '预览接口返回了非 PDF 内容，请重试。')
      }
      return response.blob()
    },
    saveJob: (caseId: string, text: string, sourceUrl: string | null) =>
      mutate<JobSnapshot>(`${casePath(caseId)}/job`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text, sourceUrl }),
      }),
  }
}
