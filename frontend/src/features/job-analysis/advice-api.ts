import { casePath, createIntakeTransport } from '../intake/intake-api.ts'
import type { MatchRun, MatchStatus } from './match-api.ts'

interface Source {
  blockId: string
  quote: string
}

export interface Resolution {
  fact: string
  status: MatchStatus
  assessment: string
  draft: string | null
}

export interface AdviceAction {
  requirementId: string
  kind: 'REWRITE' | 'CONFIRM' | 'GAP'
  title: string
  target: string
  reason: string
  source: Source | null
  draft: string | null
  question: string | null
  resolution: Resolution | null
}

export interface AdviceDocument {
  revision: number
  report: {
    summary: string
    focus: Array<{ requirementId: string; insight: string }>
    strengths: Array<{
      requirementId: string
      title: string
      detail: string
      placement: string
      source: Source
    }>
    actions: AdviceAction[]
  }
}

export interface FactFollowUp {
  runId: string
  requirementId: string
  revision: number
  title: string
  question: string
}

export type ReviewDecision = 'ACCEPTED' | 'SKIPPED'

export interface AdviceReview {
  requirementId: string
  kind: AdviceAction['kind']
  decision: ReviewDecision
  text: string | null
  version: number
}

export interface ReviewChange {
  decision: ReviewDecision
  text: string | null
  adviceRevision: number
  reviewVersion: number
}

export function rewriteDraft(action: AdviceAction) {
  return action.resolution?.draft || action.draft || ''
}

export const factStatusLabels = {
  DIRECT: '直接匹配',
  TRANSFERABLE: '经验可迁移',
  UNKNOWN: '仍待确认',
  GAP: '存在差距',
} satisfies Record<MatchStatus, string>

export function factFollowUp(
  runId: string,
  document: AdviceDocument,
  requirementId: string,
): FactFollowUp | undefined {
  const action = document.report.actions.find(
    (item) => item.kind === 'CONFIRM' && item.requirementId === requirementId,
  )
  if (!action?.question || action.resolution) return undefined
  return {
    runId,
    requirementId,
    revision: document.revision,
    title: action.title,
    question: action.question,
  }
}

export function confirmedFacts(document?: AdviceDocument) {
  return (
    document?.report.actions.filter(
      (action): action is AdviceAction & { resolution: Resolution } =>
        action.kind === 'CONFIRM' && Boolean(action.resolution),
    ) ?? []
  )
}

function advicePath(run: MatchRun) {
  return `${casePath(run.caseId)}/runs/${encodeURIComponent(run.runId)}/advice`
}

export function createAdviceApi(request: typeof fetch = fetch) {
  const { send, mutate } = createIntakeTransport(request)
  return {
    get: (run: MatchRun, signal: AbortSignal) =>
      send<AdviceDocument | undefined>(advicePath(run), { signal }),
    generate: (run: MatchRun, signal: AbortSignal) =>
      mutate<AdviceDocument>(advicePath(run), { method: 'POST', signal }),
    reviews: (run: MatchRun, signal: AbortSignal) =>
      send<AdviceReview[]>(advicePath(run) + '/reviews', { signal }),
    saveReview: (
      run: MatchRun,
      action: Pick<AdviceAction, 'requirementId' | 'kind'>,
      change: ReviewChange,
      signal: AbortSignal,
    ) =>
      mutate<AdviceReview>(
        advicePath(run) +
          '/reviews/' +
          encodeURIComponent(action.requirementId) +
          '/' +
          action.kind,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(change),
          signal,
        },
      ),
    confirm: (
      run: MatchRun,
      requirementId: string,
      fact: string,
      revision: number,
      signal: AbortSignal,
    ) =>
      mutate<AdviceDocument>(
        `${advicePath(run)}/${encodeURIComponent(requirementId)}`,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ fact, revision }),
          signal,
        },
      ),
  }
}
