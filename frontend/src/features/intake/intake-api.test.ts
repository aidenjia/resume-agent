import assert from 'node:assert/strict'
import { it } from 'node:test'
import * as api from './intake-api.ts'

it('loads a version-scoped PDF preview as binary and preserves errors', async () => {
  const paths: string[] = []
  const controller = new AbortController()
  const client = api.createIntakeApi(async (url, init) => {
    const pathname = String(url)
    paths.push(pathname)
    assert.equal(init?.signal, controller.signal)
    assert.equal(init?.credentials, 'same-origin')
    if (pathname.includes('unavailable')) {
      return Response.json({ detail: '无法生成版式预览。' }, { status: 422 })
    }
    return new Response('%PDF-1.7', {
      headers: { 'Content-Type': 'application/pdf' },
    })
  })
  const pdf = await client.previewResume(
    'case/1',
    'version 2',
    controller.signal,
  )
  assert.equal(pdf.type, 'application/pdf')
  assert.equal(await pdf.text(), '%PDF-1.7')
  await assert.rejects(
    client.previewResume('case/1', 'unavailable', controller.signal),
    { status: 422, message: '无法生成版式预览。' },
  )
  assert.equal(paths[0], '/api/cases/case%2F1/resumes/version%202/preview')
  assert.equal(
    api.resumeFilePath('case/1', 'version 2'),
    '/api/cases/case%2F1/resumes/version%202/file',
  )
})

it('reads model status and protects draft testing and saving with fresh tokens', async () => {
  const model = { baseUrl: 'https://example.org/v1', model: 'example-model' }
  const saved = { ...model, configured: true, hasApiKey: true }
  const unconfigured = {
    baseUrl: '',
    model: '',
    configured: false,
    hasApiKey: false,
  }
  const calls: string[] = []
  let tokens = 0
  const client = api.createIntakeApi(async (url, init) => {
    const path = String(url)
    const method = init?.method ?? 'GET'
    calls.push(`${method} ${path}`)
    assert.equal(init?.credentials, 'same-origin')
    if (path === '/api/csrf') {
      return Response.json({
        token: String(++tokens),
        headerName: 'X-Local-CSRF',
      })
    }
    if (method === 'GET') return Response.json(unconfigured)

    const headers = new Headers(init?.headers)
    assert.equal(headers.get('X-Local-CSRF'), String(tokens))
    assert.equal(headers.get('Content-Type'), 'application/json')
    assert.deepEqual(
      JSON.parse(String(init?.body)),
      method === 'POST' ? { ...model, apiKey: 'example-key' } : model,
    )
    return Response.json(method === 'POST' ? { message: '可连接' } : saved)
  })

  assert.deepEqual(await client.modelSettings(), unconfigured)
  assert.deepEqual(
    await client.testModel({ ...model, apiKey: 'example-key' }),
    {
      message: '可连接',
    },
  )
  assert.deepEqual(await client.saveModel(model), saved)
  assert.deepEqual(calls, [
    'GET /api/settings/model',
    'GET /api/csrf',
    'POST /api/settings/model/test',
    'GET /api/csrf',
    'PUT /api/settings/model',
  ])
})

it('gets a fresh token for each unsafe request and sends the expected body', async () => {
  const calls: string[] = []
  let tokens = 0
  const request: typeof fetch = async (url, init) => {
    const path = String(url)
    calls.push(path)
    assert.equal(init?.credentials, 'same-origin')
    const headers = new Headers(init.headers)
    if (path === '/api/csrf') {
      tokens += 1
      return Response.json({
        token: `token-${tokens}`,
        headerName: 'X-Local-CSRF',
      })
    }

    assert.equal(headers.get('X-Local-CSRF'), `token-${tokens}`)
    if (path.endsWith('resumes')) {
      assert.equal(headers.has('Content-Type'), false)
      assert.equal((init.body as FormData).get('file') instanceof File, true)
      return Response.json({ id: 'v1' })
    }
    assert.equal(init.method, 'PUT')
    assert.deepEqual(JSON.parse(String(init.body)), {
      text: '岗位正文',
      sourceUrl: null,
    })
    return Response.json({ id: 'j1' })
  }

  const client = api.createIntakeApi(request)
  assert.equal(
    (await client.uploadResume('c/1', new File(['doc'], 'resume.docx'))).id,
    'v1',
  )
  assert.equal((await client.saveJob('c/1', '岗位正文', null)).id, 'j1')
  assert.deepEqual(calls, [
    '/api/csrf',
    '/api/cases/c%2F1/resumes',
    '/api/csrf',
    '/api/cases/c%2F1/job',
  ])
})

it('exposes ProblemDetail and provides a status fallback', async () => {
  const problem = api.createIntakeApi(async () =>
    Response.json({ detail: '无法打开文件' }, { status: 422 }),
  )
  const unavailable = api.createIntakeApi(
    async () => new Response(null, { status: 503 }),
  )
  await assert.rejects(problem.listCases(), {
    message: '无法打开文件',
    status: 422,
  })
  await assert.rejects(unavailable.listCases(), {
    message: '请求失败（HTTP 503）。',
    status: 503,
  })
})

it('reads case-specific conversation history and keeps the message id when retrying', async () => {
  const path = '/api/cases/c%2F1/conversation'
  const turn = {
    id: 'message-id',
    question: '这份简历如何改写？',
    answer: '先写清职责。',
    number: 1,
  }
  let tokens = 0
  const client = api.createIntakeApi(async (url, init) => {
    if (url === '/api/csrf') {
      return Response.json({
        token: String(++tokens),
        headerName: 'X-Local-CSRF',
      })
    }
    assert.equal(url, path)
    if (init?.method !== 'POST') return Response.json([turn])
    assert.equal(new Headers(init.headers).get('X-Local-CSRF'), String(tokens))
    assert.deepEqual(JSON.parse(String(init.body)), {
      id: turn.id,
      text: turn.question,
    })
    return tokens === 1
      ? new Response(null, { status: 503 })
      : Response.json(turn)
  })

  await assert.rejects(client.sendMessage('c/1', turn.id, turn.question), {
    status: 503,
  })
  assert.deepEqual(
    await client.sendMessage('c/1', turn.id, turn.question),
    turn,
  )
  assert.deepEqual(await client.conversation('c/1'), [turn])
  assert.equal(tokens, 2)
})
