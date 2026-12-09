const analysisEventTypes = [
  'run.started',
  'tool.started',
  'tool.completed',
  'run.completed',
  'run.failed',
] as const

export type AnalysisRunEventType = (typeof analysisEventTypes)[number]

interface AnalysisRunEvent {
  type: AnalysisRunEventType
  runId: string
}

export async function* readEventFrames(body: NonNullable<Response['body']>) {
  const reader = body.pipeThrough(new TextDecoderStream()).getReader()
  let buffer = ''

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break

      buffer += value
      const frames = buffer.split(/\r?\n\r?\n/)
      buffer = frames.pop() ?? ''

      for (const frame of frames) {
        const data = frame
          .split(/\r?\n/)
          .filter((line) => line.startsWith('data:'))
          .map((line) => line.slice(5).replace(/^ /, ''))
          .join('\n')

        if (!data) continue

        const id = frame.split(/\r?\n/).find((line) => line.startsWith('id:'))
        yield { data, id: id?.slice(3).trim() }
      }
    }
  } finally {
    await reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}

export function decodeEvent(data: string): AnalysisRunEvent {
  try {
    const event = JSON.parse(data) as Partial<AnalysisRunEvent> | null
    if (
      event &&
      typeof event.runId === 'string' &&
      event.type &&
      analysisEventTypes.includes(event.type)
    ) {
      return event as AnalysisRunEvent
    }
  } catch {
    // Report protocol errors using the same message as an invalid event shape.
  }

  throw new Error('收到无法识别的运行事件。请重试。')
}
