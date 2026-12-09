import {
  casePath,
  createIntakeTransport,
  IntakeError,
} from '../intake/intake-api.ts'
import {
  decodeEvent,
  readEventFrames,
  type AnalysisRunEventType,
} from './analysis-events.ts'

export interface MatchInput {
  caseId: string
  resumeVersionId: string
  jobSnapshotId: string
}

export type AnalysisStage =
  | 'idle'
  | 'loading'
  | 'matching'
  | 'match-error'
  | 'advice-pending'
  | 'advising'
  | 'advice-error'
  | 'ready'

export interface MatchRequirement {
  id: string
  kind: 'HARD' | 'CORE' | 'BONUS'
  start: number
  end: number
  text: string
}

export type MatchStatus = 'DIRECT' | 'TRANSFERABLE' | 'UNKNOWN' | 'GAP'

export interface MatchItem {
  requirement: MatchRequirement
  status: MatchStatus
  evidenceIds: string[]
  explanation: string
}

export interface MatchReport {
  items: MatchItem[]
}

export interface MatchRun extends MatchInput {
  runId: string
  mode: 'OFFLINE' | 'EXTERNAL'
  status: 'RUNNING' | 'COMPLETED' | 'FAILED'
  report: MatchReport | null
  message: string | null
}

export interface MatchEvent {
  id: number
  runId: string
  type: AnalysisRunEventType
  toolName: string | null
  message: string | null
}

export function isCurrentRun(run: MatchRun, input: MatchInput) {
  return (
    run.caseId === input.caseId &&
    run.resumeVersionId === input.resumeVersionId &&
    run.jobSnapshotId === input.jobSnapshotId
  )
}

export function summarizeMatch(report: MatchReport) {
  const totals = { directCore: 0, core: 0, unknown: 0, unknownHard: 0, gap: 0 }
  for (const { requirement, status } of report.items) {
    if (requirement.kind === 'CORE') {
      totals.core++
      if (status === 'DIRECT') totals.directCore++
    }
    if (status === 'UNKNOWN') {
      totals.unknown++
      if (requirement.kind === 'HARD') totals.unknownHard++
    }
    if (status === 'GAP') totals.gap++
  }
  return totals
}

function runPath(caseId: string, runId: string) {
  return `${casePath(caseId)}/runs/${encodeURIComponent(runId)}`
}

export function createMatchApi(request: typeof fetch = fetch) {
  const { send, mutate } = createIntakeTransport(request)

  async function stream(
    run: MatchRun,
    onEvent: (event: MatchEvent) => void,
    signal?: AbortSignal,
    lastId = 0,
  ) {
    for (let attempt = 0; attempt < 2; attempt++) {
      signal?.throwIfAborted()
      const headers = new Headers({ Accept: 'text/event-stream' })
      if (lastId) headers.set('Last-Event-ID', String(lastId))
      try {
        const response = await request(
          `${runPath(run.caseId, run.runId)}/events`,
          {
            credentials: 'same-origin',
            headers,
            signal,
          },
        )
        if (!response.ok) {
          throw new IntakeError(response.status, '无法连接分析进度。')
        }
        if (
          !response.body ||
          !response.headers.get('content-type')?.includes('text/event-stream')
        ) {
          throw new Error('服务未返回分析进度。')
        }
        for await (const frame of readEventFrames(response.body)) {
          const decoded = decodeEvent(frame.data) as unknown as MatchEvent
          if (
            decoded.runId !== run.runId ||
            !Number.isSafeInteger(decoded.id) ||
            decoded.id < 1 ||
            frame.id !== String(decoded.id)
          ) {
            throw new Error('收到无效的分析进度。')
          }
          if (decoded.id <= lastId) continue
          lastId = decoded.id
          onEvent(decoded)
          if (decoded.type === 'run.completed' || decoded.type === 'run.failed')
            return
        }
      } catch (cause) {
        if (
          signal?.aborted ||
          (cause instanceof IntakeError && cause.status < 500)
        )
          throw cause
      }
    }
    throw new Error('分析进度连接中断，请重新连接。')
  }

  return {
    latest: (caseId: string, signal?: AbortSignal) =>
      send<MatchRun | undefined>(`${casePath(caseId)}/analyses`, { signal }),
    get: (caseId: string, runId: string, signal?: AbortSignal) =>
      send<MatchRun>(runPath(caseId, runId), { signal }),
    start: (
      { caseId, resumeVersionId, jobSnapshotId }: MatchInput,
      signal?: AbortSignal,
    ) =>
      mutate<MatchRun>(`${casePath(caseId)}/analyses`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ resumeVersionId, jobSnapshotId }),
        signal,
      }),
    stream,
  }
}
