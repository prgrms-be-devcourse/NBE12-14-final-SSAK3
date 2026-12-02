import { recordingNoticeVersion } from '../../src/stt/recordingNoticeVersion.js'

export async function confirmRecording(page) {
  const dialog = page.getByRole('dialog', { name: '녹음 전 현장 동의 확인' })
  await dialog.getByRole('checkbox').check()
  await dialog.getByRole('button', { name: '확인 후 녹음' }).click()
}

export async function installTestSpeech(context) {
  await context.addInitScript(() => {
    class SpeechRecognition {
      constructor() { window.testSpeech = this; this.results = [] }
      start() { setTimeout(() => this.onstart?.(), 5) }
      stop() { setTimeout(() => this.onend?.(), 5) }
      abort() { setTimeout(() => this.onend?.(), 0) }
      emit(text, final = true) {
        const result = Object.assign([{ transcript: text }], { isFinal: final })
        if (this.results.length && !this.results.at(-1).isFinal) this.results[this.results.length - 1] = result
        else this.results.push(result)
        this.onresult?.({ resultIndex: this.results.length - 1, results: this.results })
      }
    }
    window.SpeechRecognition = SpeechRecognition
  })
}

export async function setup(context) {
  const state = {
    sends: [],
    batches: [],
    keys: [],
    stopped: false,
    offline: false,
    serverTime: () => new Date().toISOString(),
    account: 1,
    gaps: [],
    csrfToken: 'test-csrf-token',
    csrfRequests: 0,
    csrfWrites: [],
  }
  await installTestSpeech(context)

  await context.route('**/api/v1/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const method = request.method()
    const body = request.postDataJSON()
    const ok = data => route.fulfill({ json: { data } })

    if (path.endsWith('/auth/csrf')) {
      state.csrfRequests++
      return ok({
        headerName: 'X-CSRF-TOKEN',
        token: state.csrfToken,
      })
    }

    if (['POST', 'PUT', 'PATCH', 'DELETE'].includes(method)) {
      const token = request.headers()['x-csrf-token']

      if (token !== state.csrfToken) {
        return route.fulfill({
          status: 403,
          json: { code: 'FORBIDDEN' },
        })
      }

      state.csrfWrites.push({ path, method, token })
    }

    if (path.endsWith('/auth/me')) return ok({ userId: state.account, name: '문강사', email: 'host@example.test' })
    if (path.endsWith('/auth/login')) return ok({ authenticated: true })
    if (path.endsWith('/stt/segments')) return ok({ roomId: 10, segments: [], gaps: state.gaps })
    if (path.endsWith('/sessions')) {
      if (body.recordingNoticeVersion !== recordingNoticeVersion) {
        return route.fulfill({ status: 400, json: { code: 'INVALID_INPUT' } })
      }
      state.keys.push(body.startKey)
      return ok({ sttSessionId: 7, status: state.stopped ? 'STOPPED' : 'RECORDING',
        canRecord: !state.stopped, recordingNoticeVersion, serverTime: state.serverTime() })
    }
    if (path.endsWith('/sessions/lookup')) {
      if (!state.keys.includes(body.startKey)) return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
      return ok({ sttSessionId: 7, status: state.stopped ? 'STOPPED' : 'RECORDING',
        canRecord: !state.stopped, recordingNoticeVersion, serverTime: state.serverTime() })
    }
    if (path.endsWith('/segments')) {
      state.sends.push(body)
      if (state.offline) return route.abort()
      return ok({ segmentId: state.sends.length, sttSessionId: 7, segmentKey: body.segmentKey })
    }
    if (path.endsWith('/segments/batch')) {
      state.batches.push(body)
      if (state.offline) return route.abort()
      return ok({ segments: body.segments.map(({ segmentKey }, i) => ({
        segmentId: (state.batches.length - 1) * 5 + i + 1, sttSessionId: 7, segmentKey,
      })) })
    }
    if (path.endsWith('/gaps')) {
      state.gaps = [{ gapId: 9, sessionId: 7, startedAt: body.startedAt, endedAt: null }]
      return ok({ gapId: 9 })
    }
    if (path.endsWith('/close')) { state.gaps = []; return ok({ gapId: 9 }) }
    if (path.endsWith('/stop')) { state.stopped = true; return ok({ sttSessionId: 7, status: 'STOPPED', canRecord: false }) }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND' } })
  })

  return state
}
