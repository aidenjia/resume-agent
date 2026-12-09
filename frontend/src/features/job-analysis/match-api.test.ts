import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  confirmedFacts,
  createAdviceApi,
  factFollowUp,
  type AdviceAction,
  type AdviceDocument,
} from './advice-api.ts'
import {
  createMatchApi,
  isCurrentRun,
  summarizeMatch,
  type MatchRun,
} from './match-api.ts'
import { IntakeError } from '../intake/intake-api.ts'
import { createWordVersionApi, wordFilePath } from './word-version-api.ts'

const input = { caseId: 'c', resumeVersionId: 'v', jobSnapshotId: 'j' }
const run: MatchRun = {
  ...input,
  runId: 'r',
  mode: 'EXTERNAL',
  status: 'RUNNING',
  report: null,
  message: null,
}

test('creates an export from saved review IDs and links the version download', async () => {
  const signal = new AbortController().signal
  const applyInput = {
    baseVersionId: 'v',
    jobSnapshotId: 'j',
    selectedEdits: [
      {
        runId: 'r',
        requirementId: 'R1',
        kind: 'REWRITE',
        adviceRevision: 2,
        reviewVersion: 1,
      },
    ],
    idempotencyKey: 'export-33',
  } as const
  const calls: string[] = []
  const client = createWordVersionApi(async (url, init) => {
    const path = String(url)
    calls.push(path)
    if (path === '/api/csrf')
      return Response.json({ token: 'fresh', headerName: 'X-CSRF' })
    if (path.endsWith('/apply')) {
      assert.equal(init?.method, 'POST')
      assert.equal(new Headers(init.headers).get('X-CSRF'), 'fresh')
      assert.deepEqual(JSON.parse(String(init.body)), applyInput)
      return Response.json({ id: 'version' })
    }
    return Response.json([{ id: 'version' }])
  })

  assert.equal(
    (
      await client.apply(
        'c',
        { ...applyInput, selectedEdits: [...applyInput.selectedEdits] },
        signal,
      )
    ).id,
    'version',
  )
  assert.equal((await client.list('c', signal))[0]?.id, 'version')
  assert.equal(
    wordFilePath('c', 'version'),
    '/api/cases/c/versions/version/file',
  )
  assert.deepEqual(calls, [
    '/api/csrf',
    '/api/cases/c/apply',
    '/api/cases/c/versions',
  ])
})

test('saves an edited rewrite for the selected action and reads it back', async () => {
  const calls: string[] = []
  const signal = new AbortController().signal
  const saved = {
    requirementId: 'R1',
    kind: 'CONFIRM',
    decision: 'ACCEPTED',
    text: '分析 GC 日志，定位线上 Full GC。',
    version: 2,
  } as const
  const client = createAdviceApi(async (url, init) => {
    const path = String(url)
    calls.push(path)
    if (path === '/api/csrf') {
      return Response.json({ token: 'fresh', headerName: 'X-CSRF' })
    }
    if (init?.method === 'PUT') {
      assert.equal(new Headers(init.headers).get('X-CSRF'), 'fresh')
      assert.deepEqual(JSON.parse(String(init.body)), {
        decision: 'ACCEPTED',
        text: saved.text,
        adviceRevision: 3,
        reviewVersion: 1,
      })
      return Response.json(saved)
    }
    return Response.json([saved])
  })

  assert.deepEqual(
    await client.saveReview(
      run,
      saved,
      {
        decision: 'ACCEPTED',
        text: saved.text,
        adviceRevision: 3,
        reviewVersion: 1,
      },
      signal,
    ),
    saved,
  )
  assert.deepEqual(await client.reviews(run, signal), [saved])
  assert.deepEqual(calls, [
    '/api/csrf',
    '/api/cases/c/runs/r/advice/reviews/R1/CONFIRM',
    '/api/cases/c/runs/r/advice/reviews',
  ])
})

test('opens only the selected unresolved fact and restores only saved confirmations', () => {
  const action: AdviceAction = {
    requirementId: 'R1',
    kind: 'CONFIRM',
    title: '补充 JVM 排障经历',
    target: '项目经历',
    reason: '缺少线上排障实例',
    source: null,
    draft: null,
    question: '你处理过哪次 JVM 线上问题？',
    resolution: null,
  }
  const resolution = {
    fact: '我负责分析 GC 日志，并定位了频繁 Full GC 的原因。',
    status: 'DIRECT',
    assessment: '已有明确的 JVM 排障实例。',
    draft: null,
  } as const
  const document: AdviceDocument = {
    revision: 3,
    report: {
      summary: '',
      focus: [],
      strengths: [],
      actions: [
        { ...action, kind: 'REWRITE', question: null },
        action,
        { ...action, requirementId: 'R2', resolution },
      ],
    },
  }

  assert.deepEqual(factFollowUp(run.runId, document, 'R1'), {
    runId: run.runId,
    requirementId: 'R1',
    revision: 3,
    title: action.title,
    question: action.question,
  })
  assert.equal(factFollowUp(run.runId, document, 'R2'), undefined)
  assert.equal(factFollowUp(run.runId, document, 'R3'), undefined)
  assert.deepEqual(
    confirmedFacts(document).map(({ requirementId, resolution }) => ({
      requirementId,
      fact: resolution.fact,
      status: resolution.status,
    })),
    [{ requirementId: 'R2', fact: resolution.fact, status: 'DIRECT' }],
  )
})

test('starts the exact input pair with a fresh CSRF token', async () => {
  const calls: string[] = []
  const request: typeof fetch = async (path, init) => {
    calls.push(String(path))
    if (calls.length === 1)
      return Response.json({ token: 'fresh', headerName: 'X-CSRF' })
    assert.equal(init?.credentials, 'same-origin')
    assert.equal(init?.method, 'POST')
    assert.equal(new Headers(init.headers).get('X-CSRF'), 'fresh')
    assert.deepEqual(JSON.parse(String(init.body)), {
      resumeVersionId: 'v',
      jobSnapshotId: 'j',
    })
    return Response.json(run, { status: 202 })
  }
  assert.deepEqual(await createMatchApi(request).start(input), run)
  assert.deepEqual(calls, ['/api/csrf', '/api/cases/c/analyses'])
})

test('loads a historical report with its original source', async () => {
  const historicalRun: MatchRun = {
    ...run,
    mode: 'OFFLINE',
    status: 'COMPLETED',
    report: { items: [] },
  }
  const request: typeof fetch = async (path, init) => {
    assert.equal(path, '/api/cases/c/analyses')
    assert.equal(init?.method, undefined)
    return Response.json(historicalRun)
  }
  assert.deepEqual(await createMatchApi(request).latest('c'), historicalRun)
})

test('a disconnected stream resumes once using the last event ID and skips duplicates', async () => {
  let attempts = 0
  const event = (id: number, type: string) =>
    `id: ${id}\nevent: ${type}\ndata: ${JSON.stringify({ id, runId: 'r', type })}\n\n`
  const request: typeof fetch = async (url, init) => {
    assert.equal(url, '/api/cases/c/runs/r/events')
    assert.equal(
      new Headers(init?.headers).get('Last-Event-ID'),
      attempts ? '1' : null,
    )
    const body = attempts++
      ? event(1, 'run.started') + event(2, 'run.completed')
      : event(1, 'run.started')
    return new Response(body, {
      headers: { 'Content-Type': 'text/event-stream' },
    })
  }
  const ids: number[] = []
  await createMatchApi(request).stream(run, (entry) => ids.push(entry.id))
  assert.deepEqual(ids, [1, 2])
  assert.equal(attempts, 2)
})

test('an interrupted stream exhausts its bounded attempts', async () => {
  let attempts = 0
  const request: typeof fetch = async () => {
    attempts++
    return new Response(': keep-alive\n\n', {
      headers: { 'Content-Type': 'text/event-stream' },
    })
  }
  await assert.rejects(
    createMatchApi(request).stream(run, () => {}),
    /中断/,
  )
  assert.equal(attempts, 2)
})

test('a stream client error is surfaced without reconnecting', async () => {
  let attempts = 0
  const request: typeof fetch = async () => {
    attempts++
    return new Response(null, { status: 403 })
  }
  await assert.rejects(
    createMatchApi(request).stream(run, () => {}),
    (cause: unknown) => cause instanceof IntakeError && cause.status === 403,
  )
  assert.equal(attempts, 1)
})

test('latest handles an empty run and only current input IDs are accepted', async () => {
  const request: typeof fetch = async () => new Response(null, { status: 204 })
  assert.equal(await createMatchApi(request).latest('c'), undefined)
  assert.equal(isCurrentRun(run, input), true)
  assert.equal(
    isCurrentRun(run, { ...input, jobSnapshotId: 'previous' }),
    false,
  )
})

test('coverage counts direct core matches against all core items', () => {
  const rows = [
    ['CORE', 'DIRECT'],
    ['CORE', 'TRANSFERABLE'],
    ['BONUS', 'UNKNOWN'],
    ['HARD', 'GAP'],
    ['HARD', 'UNKNOWN'],
  ] as const
  const report = {
    items: rows.map(([kind, status], index) => ({
      requirement: { id: String(index), kind, start: 0, end: 1, text: 'x' },
      status,
      evidenceIds: [],
      explanation: '',
    })),
  }
  assert.deepEqual(summarizeMatch(report), {
    directCore: 1,
    core: 2,
    unknown: 2,
    unknownHard: 1,
    gap: 1,
  })
})
