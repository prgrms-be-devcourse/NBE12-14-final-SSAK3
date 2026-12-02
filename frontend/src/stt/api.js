export class ApiError extends Error {
  constructor(status, code, timestamp) {
    super(code || `HTTP_${status}`)
    this.status = status
    this.code = code
    this.timestamp = timestamp
  }
}

let csrfPromise = null

export function getCsrfToken(timeout = 10000, refresh = false) {
  if (refresh) csrfPromise = null

  if (!csrfPromise) {
    csrfPromise = fetch('/api/v1/auth/csrf', {
      credentials: 'same-origin',
      cache: 'no-store',
      signal: AbortSignal.timeout(timeout),
    }).then(async response => {
      const json = await response.json().catch(() => null)

      if (!response.ok) {
        throw new ApiError(response.status, json?.code)
      }

      const { headerName, token } = json?.data ?? {}

      if (!headerName || !token) {
        throw new Error('CSRF_TOKEN_MISSING')
      }

      return { headerName, token }
    }).catch(error => {
      csrfPromise = null
      throw error
    })
  }

  return csrfPromise
}

export async function request(path, { method = 'GET', body, headers: extraHeaders, timeout = 10000 } = {}) {
  const normalizedMethod = method.toUpperCase()
  const needsCsrf = !['GET', 'HEAD', 'OPTIONS', 'TRACE'].includes(normalizedMethod)

  // 로그인·회원가입 시 현재 세션에 유효한 토큰을 다시 확인한다.
  if (path === '/auth/login' || path === '/auth/signup') {
    csrfPromise = null
  }

  const headers = { ...extraHeaders }
  const file = body instanceof Blob
  if (body !== undefined) headers['Content-Type'] = file ? body.type : 'application/json'

  if (needsCsrf) {
    const { headerName, token } = await getCsrfToken(timeout)
    headers[headerName] = token
  }

  const response = await fetch(`/api/v1${path}`, {
    method: normalizedMethod,
    credentials: 'same-origin',
    headers,
    body: body === undefined || file ? body : JSON.stringify(body),
    signal: AbortSignal.timeout(timeout),
  })

  const json = await response.json().catch(() => null)

  // 세션 만료, 권한 거부, 로그아웃 시 캐시된 토큰을 폐기한다.
  if (
      response.status === 401 ||
      response.status === 403 ||
      (path === '/auth/logout' && response.ok)
  ) {
    csrfPromise = null
  }

  if (!response.ok) {
    throw new ApiError(response.status, json?.code, json?.timestamp)
  }

  return json?.data
}

function hasSegmentAck(row, sessionId, segmentKey) {
  return row?.segmentId > 0 && row.sttSessionId === sessionId && row.segmentKey === segmentKey
}

export function sttApi(roomId) {
  const base = `/rooms/${encodeURIComponent(roomId)}/stt`
  return {
    me: () => request('/auth/me'),
    records: () => request(`${base}/segments`),
    start: (startKey, recordingNoticeVersion) => request(`${base}/sessions`, { method: 'POST', body: { startKey, recordingNoticeVersion } }),
    lookup: async startKey => {
      try { return await request(`${base}/sessions/lookup`, { method: 'POST', body: { startKey } }) }
      catch (error) {
        if (error.status === 404 && error.code === 'NOT_FOUND') return null
        throw error
      }
    },
    send: async (sessionId, item) => {
      const session = `${base}/sessions/${sessionId}`
      const path = item.kind === 'segment' ? `${session}/segments`
          : item.kind === 'gapOpen' ? `${session}/gaps`
              : `${session}/gaps/${item.gapId}/close`
      const result = await request(path, { method: item.kind === 'gapClose' ? 'PATCH' : 'POST', body: item.body })
      if (item.kind === 'segment' && !hasSegmentAck(result, sessionId, item.body.segmentKey)) {
        throw new Error('STT_SEGMENT_ACK_MISSING')
      }
      return result
    },
    sendBatch: async (sessionId, items) => {
      const startKey = items[0].body.startKey
      const segments = items.map(({ body: { segmentKey, transcript, segmentStartAt, segmentEndAt } }) =>
        ({ segmentKey, transcript, segmentStartAt, segmentEndAt }))
      const result = await request(`${base}/sessions/${sessionId}/segments/batch`, {
        method: 'POST', body: { startKey, segments },
      })
      if (!Array.isArray(result?.segments) || result.segments.length !== segments.length
          || !segments.every((item, i) => hasSegmentAck(result.segments[i], sessionId, item.segmentKey))) {
        throw new Error('STT_SEGMENT_ACK_MISSING')
      }
    },
    stop: (sessionId, reason) => request(`${base}/sessions/${sessionId}/stop`, {
      method: 'POST', body: { reason },
    }),
  }
}

export const isTemporary = error => !error.status || error.status >= 500 || error.status === 429

// SCRUM-164: STOMP beforeConnect 실패는 reconnectDelay가 적용되지 않을 수 있다.
// CSRF 발급의 일시 오류는 재시도하고, 영구 오류 및 잘못된 토큰 응답은 그대로 전달한다.
// 연결이 해제된 경우 추가 요청 없이 종료한다.
export async function getCsrfTokenForStomp(isActive, onTemporaryError, retryDelay = 3000) {
  while (isActive()) {
    try {
      return await getCsrfToken(10000, true)
    } catch (error) {
      if (!isActive()) return null
      if (error.message === 'CSRF_TOKEN_MISSING' || !isTemporary(error)) throw error
      onTemporaryError?.(error)
      await new Promise(resolve => setTimeout(resolve, retryDelay))
    }
  }
  return null
}
