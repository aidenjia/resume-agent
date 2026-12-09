import { casePath, createIntakeTransport } from '../intake/intake-api.ts'
import type { AdviceAction } from './advice-api.ts'

export interface WordSelection {
  runId: string
  requirementId: string
  kind: AdviceAction['kind']
  adviceRevision: number
  reviewVersion: number
}

export interface WordVersion {
  id: string
  baseVersionId: string
  jobSnapshotId: string
  fileName: string
  createdAt: string
  changes: Array<{
    selection: WordSelection
    title: string
    before: string
    after: string
  }>
}

interface ApplyWordVersion {
  baseVersionId: string
  jobSnapshotId: string
  selectedEdits: WordSelection[]
  idempotencyKey: string
}

export function wordFilePath(caseId: string, versionId: string) {
  return `${casePath(caseId)}/versions/${encodeURIComponent(versionId)}/file`
}

export function createWordVersionApi(request: typeof fetch = fetch) {
  const { send, mutate } = createIntakeTransport(request)
  return {
    list: (caseId: string, signal: AbortSignal) =>
      send<WordVersion[]>(`${casePath(caseId)}/versions`, { signal }),
    apply: (caseId: string, input: ApplyWordVersion, signal: AbortSignal) =>
      mutate<WordVersion>(`${casePath(caseId)}/apply`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(input),
        signal,
      }),
  }
}
