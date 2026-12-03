import { expect, test } from '@playwright/test'
import { spawn } from 'node:child_process'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { randomUUID } from 'node:crypto'
import { createRoom } from './helpers.js'

const enabled = process.env.RUN_AI_E2E_K6_TWO_ROOM_TEST === 'true'
const token = process.env.AI_E2E_LATENCY_TOKEN
const reports = process.env.AI_E2E_LATENCY_REPORT_DIR
  || path.resolve(process.cwd(), '../backend/build/reports/ai-e2e-latency')

class MeasurementOutcomeError extends Error {
  constructor(status, reason, message) {
    super(message)
    this.name = 'MeasurementOutcomeError'
    this.status = status
    this.reason = reason
  }
}

async function traceRequest(page, pathName) {
  const response = await page.request.get(`/api/v1/internal/ai-e2e-latency${pathName}`, {
    headers: { 'X-AI-E2E-Latency-Token': token },
  })
  if (!response.ok()) throw new Error(`TRACE_HTTP_${response.status()}`)
  return response.json()
}

async function roomTraces(page, roomId) {
  return traceRequest(page, `/rooms/${roomId}/analyses`)
}

async function synchronizeClock(page) {
  const samples = []
  for (let index = 0; index < 5; index += 1) {
    const sample = await page.evaluate(async key => {
      const before = performance.timeOrigin + performance.now()
      const response = await fetch('/api/v1/internal/ai-e2e-latency/time', {
        headers: { 'X-AI-E2E-Latency-Token': key }, credentials: 'include',
      })
      if (!response.ok) throw new Error(`시간 동기화 요청 실패: ${response.status}`)
      const { epochMs } = await response.json()
      const after = performance.timeOrigin + performance.now()
      return { before, after, epochMs }
    }, token)
    const rttMs = sample.after - sample.before
    samples.push({ rttMs, offsetMs: sample.epochMs - ((sample.before + sample.after) / 2) })
  }
  samples.sort((left, right) => left.rttMs - right.rttMs)
  return { ...samples[0], uncertaintyMs: samples[0].rttMs / 2 }
}

async function installRenderObserver(page) {
  await page.evaluate(() => {
    window.__aiK6TwoRoomRenderedAt = Object.create(null)
    window.__aiK6TwoRoomPending = Object.create(null)
    window.__aiK6TwoRoomObserve = () => {
      for (const card of document.querySelectorAll('[data-ai-analysis-id]')) {
        const id = card.dataset.aiAnalysisId
        if (!id || window.__aiK6TwoRoomRenderedAt[id] !== undefined || window.__aiK6TwoRoomPending[id]) continue
        window.__aiK6TwoRoomPending[id] = true
        requestAnimationFrame(() => requestAnimationFrame(() => {
          window.__aiK6TwoRoomPending[id] = false
          if (document.querySelector(`[data-ai-analysis-id="${id}"]`)
            && window.__aiK6TwoRoomRenderedAt[id] === undefined) {
            window.__aiK6TwoRoomRenderedAt[id] = performance.timeOrigin + performance.now()
          }
        }))
      }
    }
    new MutationObserver(() => window.__aiK6TwoRoomObserve()).observe(document.body, {
      childList: true, subtree: true, attributes: true, attributeFilter: ['data-ai-analysis-id'],
    })
    window.__aiK6TwoRoomObserve()
  })
}

function parseAiCompletedFrame(frame) {
  const payload = typeof frame.payload === 'string' ? frame.payload : String(frame.payload)
  const separator = /\r?\n\r?\n/.exec(payload)
  if (!separator || separator.index === undefined) return null
  try {
    const event = JSON.parse(payload.slice(separator.index + separator[0].length).replace(/\0$/, ''))
    return event.type === 'AI_ANALYSIS_COMPLETED' && event.data?.analysisId ? event.data : null
  } catch {
    return null
  }
}

function attachAiEvents(page) {
  const received = new Map()
  page.on('websocket', socket => socket.on('framereceived', frame => {
    const event = parseAiCompletedFrame(frame)
    if (event) received.set(String(event.analysisId), Date.now())
  }))
  return received
}

function runK6(environment, summaryPath) {
  const script = path.resolve(process.cwd(), '../infra/k6/chat.js')
  return new Promise((resolve, reject) => {
    const child = spawn('k6', ['run', '--summary-export', summaryPath, script], {
      env: { ...process.env, ...environment }, stdio: ['ignore', 'pipe', 'pipe'],
    })
    let stdout = ''
    let stderr = ''
    child.stdout.on('data', chunk => { stdout += chunk })
    child.stderr.on('data', chunk => { stderr += chunk })
    child.once('error', error => reject(new Error(`k6 실행을 시작하지 못했습니다: ${error.message}`)))
    child.once('close', code => code === 0 ? resolve({ stdout, stderr })
      : reject(new Error(`k6 종료 코드=${code}\n${stderr.slice(-4000)}`)))
  })
}

function metricCount(summary, name) {
  const metric = summary?.metrics?.[name]
  return metric ? (metric.count ?? metric.values?.count ?? null) : null
}

async function sentK6Messages(page, roomId, prefix) {
  const messages = []
  let cursor = null
  do {
    const query = cursor == null ? '?size=100' : `?size=100&cursor=${cursor}`
    const response = await page.request.get(`/api/v1/rooms/${roomId}/messages${query}`)
    if (!response.ok()) throw new MeasurementOutcomeError('FAILED', 'CHAT_HISTORY_REQUERY_FAILED',
      `채팅 이력 REST 재조회가 HTTP ${response.status()}로 실패했습니다.`)
    const pageData = (await response.json())?.data
    if (!pageData || !Array.isArray(pageData.messages)) throw new MeasurementOutcomeError('FAILED',
      'CHAT_HISTORY_INVALID_RESPONSE', '채팅 이력 응답 형식이 올바르지 않습니다.')
    messages.push(...pageData.messages)
    cursor = pageData.hasNext ? pageData.nextCursor : null
  } while (cursor != null)
  return messages.filter(message => message.content?.startsWith(prefix))
}

function coverage(traces, sentIds) {
  const sent = new Set(sentIds.map(String))
  const occurrences = new Map()
  for (const trace of traces) {
    for (const id of trace.sourceMessageIds || []) {
      const key = String(id)
      if (sent.has(key)) occurrences.set(key, (occurrences.get(key) || 0) + 1)
    }
  }
  return {
    excluded: sentIds.filter(id => !occurrences.has(String(id))),
    duplicates: sentIds.filter(id => (occurrences.get(String(id)) || 0) > 1),
  }
}

async function fetchAnalysis(page, roomId, analysisId) {
  const response = await page.request.get(`/api/v1/rooms/${roomId}/ai/analyses?limit=50`)
  if (!response.ok()) throw new MeasurementOutcomeError('FAILED', 'REST_REQUERY_FAILED',
    `AI 분석 REST 재조회가 HTTP ${response.status()}로 실패했습니다.`)
  const analysis = (await response.json())?.data?.analyses?.find(item => String(item.analysisId) === String(analysisId))
  if (!analysis) throw new MeasurementOutcomeError('FAILED', 'REST_RESULT_MISSING',
    'trace의 analysisId가 강연자 AI 분석 조회 응답에 없습니다.')
  return analysis
}

async function evaluateRoom({ host, roomId, runId, clock, receivedAiEvents }) {
  const result = {
    roomId, audienceCount: 30, requestedChatCount: 60, status: 'STARTED', sentMessageIds: [],
    excludedSentMessageIds: [], duplicateSentMessageIds: [], windows: [],
  }
  let messages = []
  try {
    await expect.poll(async () => {
      messages = await sentK6Messages(host, roomId, `ai-${runId}|`)
      return messages.length
    }, { timeout: 10_000, intervals: [100, 250, 500] }).toBe(60)
  } catch {
    result.status = 'TIMEOUT'
    result.failureReason = 'SENT_MESSAGE_HISTORY_TIMEOUT'
    return result
  }
  const sentIds = messages.map(message => message.messageId)
  result.sentMessageIds = sentIds
  let allTraces = []
  let targets = []
  let check = coverage([], sentIds)
  try {
    await expect.poll(async () => {
      allTraces = await roomTraces(host, roomId)
      targets = allTraces.filter(trace => (trace.sourceMessageIds || []).some(id => sentIds.includes(id)))
      check = coverage(targets, sentIds)
      result.excludedSentMessageIds = check.excluded
      result.duplicateSentMessageIds = check.duplicates
      const terminal = targets.length > 0 && targets.every(trace => trace.finalStatus === 'COMPLETED' || trace.finalStatus === 'FAILED')
      return check.excluded.length === 0 && check.duplicates.length === 0 && terminal ? 'READY' : 'WAITING'
    }, { timeout: 70_000, intervals: [500, 1000, 2000] }).toBe('READY')
  } catch {
    result.status = 'TIMEOUT'
    result.failureReason = 'TARGET_WINDOW_COVERAGE_OR_COMPLETION_TIMEOUT'
    return result
  }
  result.geminiCallCount = allTraces.reduce((sum, trace) => sum + (trace.geminiAttempts?.length ?? 0), 0)
  if (result.geminiCallCount > 2) {
    result.status = 'FAILED'
    result.failureReason = 'GEMINI_CALL_BUDGET_EXCEEDED'
    return result
  }

  for (const original of targets) {
    let trace = original
    const window = {
      analysisId: trace.analysisId, windowStartAtEpochMs: trace.windowStartAtEpochMs,
      windowEndAtEpochMs: trace.windowEndAtEpochMs, actualSourceMessageCount: trace.sourceMessageCount,
      analysisSourceMessageIds: trace.sourceMessageIds || [],
      includedSentMessageIds: (trace.sourceMessageIds || []).filter(id => sentIds.includes(id)),
      geminiCallCount: trace.geminiAttempts?.length ?? 0,
      geminiAttempts: trace.geminiAttempts || [],
      analysisFailureCode: trace.failureCode || null,
      analysisValidationFailureStage: trace.validationFailureStage || null,
      analysisValidationFailureCode: trace.validationFailureCode || null,
      windowEndToWorkerStartMs: trace.workerStartedAtEpochMs != null && trace.windowEndAtEpochMs != null
        ? trace.workerStartedAtEpochMs - trace.windowEndAtEpochMs : null,
      submissionToWorkerStartMs: trace.workerStartedAtEpochMs != null && trace.roomSubmittedAtEpochMs != null
        ? trace.workerStartedAtEpochMs - trace.roomSubmittedAtEpochMs : null,
      status: trace.finalStatus === 'FAILED' ? 'FAILED' : 'STARTED',
      failureReason: trace.finalStatus === 'FAILED' ? `GEMINI_ANALYSIS_FAILED:${trace.failureCode || 'UNKNOWN'}` : null,
    }
    result.windows.push(window)
    if (trace.finalStatus === 'FAILED') continue
    try {
      const analysis = await fetchAnalysis(host, roomId, trace.analysisId)
      if (analysis.status !== 'COMPLETED') throw new MeasurementOutcomeError('FAILED',
        'REST_ANALYSIS_NOT_COMPLETED', `REST 분석 상태=${analysis.status}`)
      if (!analysis.topicGroups?.length) throw new MeasurementOutcomeError('EMPTY',
        'COMPLETED_EMPTY_RESULT', 'COMPLETED 분석에 토픽 그룹이 없습니다.')
      await expect.poll(async () => {
        trace = (await roomTraces(host, roomId)).find(item => String(item.analysisId) === String(trace.analysisId))
        return trace?.webSocketPublishedAtEpochMs ?? null
      }, { timeout: 5_000, intervals: [100, 250, 500] }).not.toBeNull()
      await expect.poll(() => host.evaluate(id => window.__aiK6TwoRoomRenderedAt[String(id)] ?? null, trace.analysisId), {
        timeout: 10_000, intervals: [100, 250, 500],
      }).not.toBeNull()
      const renderedAtEpochMs = await host.evaluate(id => window.__aiK6TwoRoomRenderedAt[String(id)], trace.analysisId)
      const renderedAtServerEpochMs = renderedAtEpochMs + clock.offsetMs
      const latencyMs = renderedAtServerEpochMs - trace.windowEndAtEpochMs
      Object.assign(window, {
        status: latencyMs <= 15_000 ? 'PASS' : 'SLOW',
        geminiDurationMs: trace.geminiAttempts.reduce((sum, attempt) =>
          sum + ((attempt.finishedAtEpochMs || attempt.startedAtEpochMs) - attempt.startedAtEpochMs), 0),
        geminiAttempts: trace.geminiAttempts,
        completedCommittedAtEpochMs: trace.completedCommittedAtEpochMs,
        webSocketPublishedAtEpochMs: trace.webSocketPublishedAtEpochMs,
        webSocketDelivery: receivedAiEvents.has(String(trace.analysisId)) ? 'RECEIVED' : 'NOT_RECEIVED_FALLBACK_POSSIBLE',
        browserRenderedAtEpochMs: renderedAtServerEpochMs, latencyMs, within15Seconds: latencyMs <= 15_000,
      })
    } catch (error) {
      window.status = error instanceof MeasurementOutcomeError ? error.status : 'TIMEOUT'
      window.failureReason = error instanceof MeasurementOutcomeError ? error.reason : 'HOST_RENDER_OR_WEBSOCKET_TIMEOUT'
    }
  }
  if (result.windows.some(window => window.status === 'FAILED')) {
    result.status = 'FAILED'; result.failureReason = 'TARGET_WINDOW_ANALYSIS_FAILED'
  } else if (result.windows.some(window => window.status === 'EMPTY')) {
    result.status = 'EMPTY'; result.failureReason = 'TARGET_WINDOW_EMPTY_RESULT'
  } else if (result.windows.some(window => window.status === 'TIMEOUT')) {
    result.status = 'TIMEOUT'; result.failureReason = 'TARGET_WINDOW_RENDER_TIMEOUT'
  } else if (result.windows.some(window => window.status === 'SLOW')) {
    result.status = 'SLOW'; result.failureReason = 'LATENCY_TARGET_EXCEEDED'
  } else {
    result.status = 'PASS'
  }
  return result
}

function intervalsOverlap(left, right) {
  return left.startAtEpochMs != null && left.endAtEpochMs != null && right.startAtEpochMs != null && right.endAtEpochMs != null
    && Math.max(left.startAtEpochMs, right.startAtEpochMs) < Math.min(left.endAtEpochMs, right.endAtEpochMs)
}

test('두 LIVE 강연방의 k6 청중이 동시에 채팅을 전송하고 각 HOST AI 반영 지연을 측정한다', async ({ page: hostOne, browser }) => {
  test.skip(!enabled, 'RUN_AI_E2E_K6_TWO_ROOM_TEST=true일 때만 k6 및 실제 Gemini를 호출합니다.')
  test.setTimeout(210_000)
  if (!token) throw new Error('AI_E2E_LATENCY_TOKEN 환경변수가 필요합니다.')

  const reportId = process.env.AI_E2E_LATENCY_RUN_ID || randomUUID()
  const hostTwoContext = await browser.newContext({ viewport: { width: 1440, height: 900 } })
  const hostTwo = await hostTwoContext.newPage()
  const reportPath = path.join(reports, `k6-two-room-${reportId}.json`)
  const result = { runId: reportId, scenario: 'two-rooms-30-audiences-60-messages-each', status: 'STARTED', rooms: [], overlap: null }
  try {
    const [roomOne, roomTwo] = await Promise.all([
      createRoom(hostOne, `AI k6 두 방 A ${reportId}`),
      createRoom(hostTwo, `AI k6 두 방 B ${reportId}`),
    ])
    const rooms = [
      { key: 'A', host: hostOne, room: roomOne, runId: `a${Date.now().toString(36).slice(-8)}` },
      { key: 'B', host: hostTwo, room: roomTwo, runId: `b${Date.now().toString(36).slice(-8)}` },
    ]
    for (const item of rooms) {
      const invitation = new URL(item.room.invitation)
      expect(invitation.origin).toBe(new URL(item.host.url()).origin)
      item.joinCode = invitation.pathname.split('/').filter(Boolean).at(-1)
      item.receivedAiEvents = attachAiEvents(item.host)
      await installRenderObserver(item.host)
      item.clock = await synchronizeClock(item.host)
      await item.host.getByRole('button', { name: '강연 시작', exact: true }).click()
    }
    const backend = process.env.DEV_BACKEND_URL || 'http://127.0.0.1:18080'
    await mkdir(reports, { recursive: true })
    const k6Runs = await Promise.all(rooms.map(item => runK6({
      BASE_URL: backend, WS_URL: backend.replace(/^http/, 'ws') + '/ws', ORIGIN: new URL(item.host.url()).origin,
      JOIN_CODE: item.joinCode, RUN_ID: item.runId, VUS: '30', MESSAGES: '2', INTERVAL_SECONDS: '5', MESSAGE_PROFILE: 'ai',
    }, path.join(reports, `k6-two-room-summary-${reportId}-${item.key}.json`))))
    for (let index = 0; index < rooms.length; index += 1) {
      expect(k6Runs[index].stdout + k6Runs[index].stderr).toContain('chat_success')
      const summary = JSON.parse(await readFile(path.join(reports, `k6-two-room-summary-${reportId}-${rooms[index].key}.json`), 'utf8'))
      rooms[index].k6 = { audienceJoinSuccessCount: metricCount(summary, 'chat_success'), chatSendSuccessCount: metricCount(summary, 'chat_sent'), chatReceiveSuccessCount: metricCount(summary, 'chat_received') }
      expect(rooms[index].k6.audienceJoinSuccessCount).toBe(30)
      expect(rooms[index].k6.chatSendSuccessCount).toBe(60)
      expect(rooms[index].k6.chatReceiveSuccessCount).toBe(1800)
    }
    result.rooms = await Promise.all(rooms.map(async item => ({
      key: item.key, k6: item.k6,
      ...(await evaluateRoom({ host: item.host, roomId: item.room.roomId, runId: item.runId, clock: item.clock, receivedAiEvents: item.receivedAiEvents })),
    })))
    for (const room of result.rooms) {
      const otherSentIds = new Set(result.rooms.filter(other => other.roomId !== room.roomId)
        .flatMap(other => other.sentMessageIds).map(String))
      room.foreignRoomMessageIds = room.windows.flatMap(window => window.analysisSourceMessageIds)
        .filter(messageId => otherSentIds.has(String(messageId)))
      if (room.foreignRoomMessageIds.length > 0) {
        room.status = 'FAILED'
        room.failureReason = 'FOREIGN_ROOM_MESSAGE_INCLUDED'
      }
    }
    const geminiIntervals = result.rooms.flatMap(room => room.windows.flatMap(window => (window.geminiAttempts || [])
      .filter(attempt => attempt.finishedAtEpochMs != null)
      .map(attempt => ({ roomId: room.roomId, analysisId: window.analysisId,
        startAtEpochMs: attempt.startedAtEpochMs, endAtEpochMs: attempt.finishedAtEpochMs }))))
    const overlappingPairs = geminiIntervals.flatMap((left, index) => geminiIntervals.slice(index + 1)
      .filter(right => left.roomId !== right.roomId && intervalsOverlap(left, right))
      .map(right => ({ left, right })))
    result.overlap = { geminiIntervals, overlappingPairs, overlapped: overlappingPairs.length > 0 }
    result.totalGeminiCallCount = result.rooms.reduce((sum, room) => sum + (room.geminiCallCount || 0), 0)
    if (result.totalGeminiCallCount > 4) throw new MeasurementOutcomeError('FAILED',
      'GEMINI_TOTAL_CALL_BUDGET_EXCEEDED', '두 강연방의 Gemini 호출 합계가 4회를 초과했습니다.')
    if (result.rooms.some(room => room.status === 'FAILED')) throw new MeasurementOutcomeError('FAILED', 'ROOM_ANALYSIS_FAILED', '두 방 중 하나 이상의 분석이 실패했습니다.')
    if (result.rooms.some(room => room.status === 'EMPTY')) throw new MeasurementOutcomeError('EMPTY', 'ROOM_ANALYSIS_EMPTY', '두 방 중 하나 이상의 분석 결과가 비어 있습니다.')
    if (result.rooms.some(room => room.status === 'TIMEOUT')) throw new MeasurementOutcomeError('TIMEOUT', 'ROOM_ANALYSIS_TIMEOUT', '두 방 중 하나 이상의 렌더링 측정이 시간 초과했습니다.')
    if (result.rooms.some(room => room.status === 'SLOW')) throw new MeasurementOutcomeError('SLOW', 'ROOM_LATENCY_SLOW', '두 방 중 하나 이상의 window가 15초 목표를 초과했습니다.')
    if (!result.overlap.overlapped) throw new MeasurementOutcomeError('CONCURRENCY_NOT_OBSERVED',
      'GEMINI_CONCURRENCY_NOT_OBSERVED', '두 강연방의 실제 Gemini 호출 구간이 겹치지 않아 동시 분석 성능을 검증하지 못했습니다.')
    result.status = 'PASS'
  } catch (error) {
    result.status = error instanceof MeasurementOutcomeError ? error.status : 'FAILED'
    result.failureReason = error instanceof MeasurementOutcomeError ? error.reason : 'TEST_EXECUTION_ERROR'
    result.error = error instanceof Error ? { name: error.name, message: error.message } : String(error)
    throw error
  } finally {
    result.finishedAtEpochMs = Date.now()
    await mkdir(reports, { recursive: true })
    await writeFile(reportPath, `${JSON.stringify(result, null, 2)}\n`, 'utf8')
    await hostTwoContext.close()
  }
})
