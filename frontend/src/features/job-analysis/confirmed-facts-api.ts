import { createIntakeTransport } from '../intake/intake-api.ts'

export interface FactSource {
  caseId: string
  runId: string
  requirementId: string
  adviceRevision: number
}

export interface ConfirmedFact {
  id: string
  source: FactSource
  requirementText: string
  sourceText: string
  text: string
  version: number
  revoked: boolean
}

export function isFactEvidence(id?: string) {
  return id?.startsWith('fact:') === true
}

export function createConfirmedFactsApi(request: typeof fetch = fetch) {
  const { send, mutate } = createIntakeTransport(request)
  const path = '/api/memory/facts'
  const headers = { 'Content-Type': 'application/json' }
  return {
    list: () => send<ConfirmedFact[]>(path),
    save: (source: FactSource) =>
      mutate<ConfirmedFact>(path, {
        method: 'POST',
        headers,
        body: JSON.stringify(source),
      }),
    revise: (fact: ConfirmedFact, text: string) =>
      mutate<ConfirmedFact>(`${path}/${encodeURIComponent(fact.id)}`, {
        method: 'PATCH',
        headers,
        body: JSON.stringify({ text, version: fact.version }),
      }),
    revoke: (fact: ConfirmedFact) =>
      mutate<ConfirmedFact>(
        `${path}/${encodeURIComponent(fact.id)}?version=${fact.version}`,
        { method: 'DELETE' },
      ),
  }
}
