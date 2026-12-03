import { expect, test } from '@playwright/test'
import { spawn } from 'node:child_process'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { randomUUID } from 'node:crypto'
import { createRoom } from './helpers.js'

const enabled = process.env.RUN_AI_E2E_K6_THREE_ROOM_TEST === 'true'
const token = process.env.AI_E2E_LATENCY_TOKEN
const reports = process.env.AI_E2E_LATENCY_REPORT_DIR || path.resolve(process.cwd(), '../backend/build/reports/ai-e2e-latency')

class Outcome extends Error { constructor(status, reason, message) { super(message); this.status = status; this.reason = reason } }

async function trace(page, pathname) {
  const response = await page.request.get(`/api/v1/internal/ai-e2e-latency${pathname}`, { headers: { 'X-AI-E2E-Latency-Token': token } })
  if (!response.ok()) throw new Error(`TRACE_HTTP_${response.status()}`)
  return response.json()
}

async function clock(page) {
  const samples = []
  for (let index = 0; index < 5; index += 1) {
    const sample = await page.evaluate(async key => {
      const before = performance.timeOrigin + performance.now()
      const response = await fetch('/api/v1/internal/ai-e2e-latency/time', { headers: { 'X-AI-E2E-Latency-Token': key }, credentials: 'include' })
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

async function observeCards(page) {
  await page.evaluate(() => {
    window.__aiK6ThreeRoomRendered = Object.create(null)
    window.__aiK6ThreeRoomPending = Object.create(null)
    window.__aiK6ThreeRoomCheck = () => document.querySelectorAll('[data-ai-analysis-id]').forEach(card => {
      const id = card.dataset.aiAnalysisId
      if (!id || window.__aiK6ThreeRoomRendered[id] !== undefined || window.__aiK6ThreeRoomPending[id]) return
      window.__aiK6ThreeRoomPending[id] = true
      requestAnimationFrame(() => requestAnimationFrame(() => {
        window.__aiK6ThreeRoomPending[id] = false
        if (document.querySelector(`[data-ai-analysis-id="${id}"]`) && window.__aiK6ThreeRoomRendered[id] === undefined) {
          window.__aiK6ThreeRoomRendered[id] = performance.timeOrigin + performance.now()
        }
      }))
    })
    new MutationObserver(() => window.__aiK6ThreeRoomCheck()).observe(document.body, {
      childList: true, subtree: true, attributes: true, attributeFilter: ['data-ai-analysis-id'],
    })
    window.__aiK6ThreeRoomCheck()
  })
}

function attachEvents(page) {
  const events = new Map()
  page.on('websocket', socket => socket.on('framereceived', frame => {
    const body = typeof frame.payload === 'string' ? frame.payload : String(frame.payload)
    const separator = /\r?\n\r?\n/.exec(body)
    if (!separator || separator.index === undefined) return
    try {
      const event = JSON.parse(body.slice(separator.index + separator[0].length).replace(/\0$/, ''))
      if (event.type === 'AI_ANALYSIS_COMPLETED' && event.data?.analysisId) events.set(String(event.data.analysisId), Date.now())
    } catch { /* STOMP의 AI 이벤트가 아닌 frame은 무시한다. */ }
  }))
  return events
}

function startK6(environment, summaryPath) {
  const child = spawn('k6', ['run', '--summary-export', summaryPath, path.resolve(process.cwd(), '../infra/k6/chat.js')], {
    env: { ...process.env, ...environment }, stdio: ['ignore', 'pipe', 'pipe'],
  })
  let stdout = ''; let stderr = ''
  let closed = false
  let resolveClosed
  const closedResult = new Promise(resolve => { resolveClosed = resolve })
  child.once('close', (code, signal) => { closed = true; resolveClosed({ code, signal }) })
  const done = new Promise((resolve, reject) => {
    child.stdout.on('data', chunk => { stdout += chunk })
    child.stderr.on('data', chunk => { stderr += chunk })
    child.once('error', error => reject(new Error(`k6 실행을 시작하지 못했습니다: ${error.message}`)))
    child.once('close', code => code === 0 ? resolve({ stdout, stderr }) : reject(new Error(`k6 종료 코드=${code}\n${stderr.slice(-4000)}`)))
  })
  return {
    done,
    async stop() {
      if (closed || child.exitCode != null) return
      child.kill('SIGTERM')
      const stopped = await Promise.race([
        closedResult,
        new Promise(resolve => setTimeout(() => resolve(null), 5_000)),
      ])
      if (stopped || closed || child.exitCode != null) return
      child.kill('SIGKILL')
      await Promise.race([
        closedResult,
        new Promise(resolve => setTimeout(resolve, 2_000)),
      ])
    },
  }
}

function count(summary, name) { const metric = summary?.metrics?.[name]; return metric ? (metric.count ?? metric.values?.count ?? null) : null }

async function sentMessages(page, roomId, prefix) {
  const messages = []; let cursor = null
  do {
    const query = cursor == null ? '?size=100' : `?size=100&cursor=${cursor}`
    const response = await page.request.get(`/api/v1/rooms/${roomId}/messages${query}`)
    if (!response.ok()) throw new Outcome('FAILED', 'CHAT_HISTORY_REQUERY_FAILED', `채팅 이력 조회 HTTP ${response.status()}`)
    const data = (await response.json())?.data
    if (!data || !Array.isArray(data.messages)) throw new Outcome('FAILED', 'CHAT_HISTORY_INVALID_RESPONSE', '채팅 이력 응답이 올바르지 않습니다.')
    messages.push(...data.messages); cursor = data.hasNext ? data.nextCursor : null
  } while (cursor != null)
  return messages.filter(message => message.content?.startsWith(prefix))
}

function coverage(traces, ids) {
  const expected = new Set(ids.map(String)); const seen = new Map()
  for (const trace of traces) for (const id of trace.sourceMessageIds || []) {
    const key = String(id); if (expected.has(key)) seen.set(key, (seen.get(key) || 0) + 1)
  }
  return { excluded: ids.filter(id => !seen.has(String(id))), duplicates: ids.filter(id => (seen.get(String(id)) || 0) > 1) }
}

async function analysis(page, roomId, analysisId) {
  const response = await page.request.get(`/api/v1/rooms/${roomId}/ai/analyses?limit=50`)
  if (!response.ok()) throw new Outcome('FAILED', 'REST_REQUERY_FAILED', `AI 분석 조회 HTTP ${response.status()}`)
  const found = (await response.json())?.data?.analyses?.find(item => String(item.analysisId) === String(analysisId))
  if (!found) throw new Outcome('FAILED', 'REST_RESULT_MISSING', 'trace analysisId가 REST 결과에 없습니다.')
  return found
}

async function evaluateRoom(item) {
  const result = { roomId: item.room.roomId, audienceCount: 50, requestedChatCount: 100, status: 'STARTED',
    sentMessageIds: [], excludedSentMessageIds: [], duplicateSentMessageIds: [], windows: [] }
  let messages = []
  try {
    await expect.poll(async () => { messages = await sentMessages(item.host, item.room.roomId, `ai-${item.runId}|`); return messages.length },
      { timeout: 15_000, intervals: [100, 250, 500] }).toBe(100)
  } catch { return { ...result, status: 'TIMEOUT', failureReason: 'SENT_MESSAGE_HISTORY_TIMEOUT' } }
  const ids = messages.map(message => message.messageId); result.sentMessageIds = ids
  let all = []; let targets = []; let covered = coverage([], ids)
  try {
    await expect.poll(async () => {
      all = await trace(item.host, `/rooms/${item.room.roomId}/analyses`)
      targets = all.filter(row => (row.sourceMessageIds || []).some(id => ids.includes(id)))
      covered = coverage(targets, ids); result.excludedSentMessageIds = covered.excluded; result.duplicateSentMessageIds = covered.duplicates
      const terminal = targets.length > 0 && targets.every(row => row.finalStatus === 'COMPLETED' || row.finalStatus === 'FAILED')
      return covered.excluded.length === 0 && covered.duplicates.length === 0 && terminal ? 'READY' : 'WAITING'
    }, { timeout: 80_000, intervals: [500, 1000, 2000] }).toBe('READY')
  } catch { return { ...result, status: 'TIMEOUT', failureReason: 'TARGET_WINDOW_COVERAGE_OR_COMPLETION_TIMEOUT' } }
  result.geminiCallCount = all.reduce((sum, row) => sum + (row.geminiAttempts?.length ?? 0), 0)
  if (result.geminiCallCount > 2) return { ...result, status: 'FAILED', failureReason: 'GEMINI_CALL_BUDGET_EXCEEDED' }

  for (const initial of targets) {
    let row = initial
    const window = { analysisId: row.analysisId, windowStartAtEpochMs: row.windowStartAtEpochMs, windowEndAtEpochMs: row.windowEndAtEpochMs,
      actualSourceMessageCount: row.sourceMessageCount, analysisSourceMessageIds: row.sourceMessageIds || [],
      includedSentMessageIds: (row.sourceMessageIds || []).filter(id => ids.includes(id)), geminiCallCount: row.geminiAttempts?.length ?? 0,
      geminiAttempts: row.geminiAttempts || [], analysisFailureCode: row.failureCode || null,
      analysisValidationFailureStage: row.validationFailureStage || null, analysisValidationFailureCode: row.validationFailureCode || null,
      windowEndToWorkerStartMs: row.workerStartedAtEpochMs != null && row.windowEndAtEpochMs != null ? row.workerStartedAtEpochMs - row.windowEndAtEpochMs : null,
      submissionToWorkerStartMs: row.workerStartedAtEpochMs != null && row.roomSubmittedAtEpochMs != null ? row.workerStartedAtEpochMs - row.roomSubmittedAtEpochMs : null,
      status: row.finalStatus === 'FAILED' ? 'FAILED' : 'STARTED', failureReason: row.finalStatus === 'FAILED' ? `GEMINI_ANALYSIS_FAILED:${row.failureCode || 'UNKNOWN'}` : null }
    result.windows.push(window)
    if (row.finalStatus === 'FAILED') continue
    try {
      const rest = await analysis(item.host, item.room.roomId, row.analysisId)
      if (rest.status !== 'COMPLETED') throw new Outcome('FAILED', 'REST_ANALYSIS_NOT_COMPLETED', `REST 분석 상태=${rest.status}`)
      if (!rest.topicGroups?.length) throw new Outcome('EMPTY', 'COMPLETED_EMPTY_RESULT', 'COMPLETED 분석에 토픽 그룹이 없습니다.')
      await expect.poll(async () => {
        row = (await trace(item.host, `/rooms/${item.room.roomId}/analyses`)).find(candidate => String(candidate.analysisId) === String(row.analysisId))
        return row?.webSocketPublishedAtEpochMs ?? null
      }, { timeout: 5_000, intervals: [100, 250, 500] }).not.toBeNull()
      await expect.poll(() => item.events.has(String(row.analysisId)), {
        timeout: 5_000, intervals: [100, 250, 500],
      }).toBe(true)
      await expect.poll(() => item.host.evaluate(id => window.__aiK6ThreeRoomRendered[String(id)] ?? null, row.analysisId),
        { timeout: 10_000, intervals: [100, 250, 500] }).not.toBeNull()
      const rendered = await item.host.evaluate(id => window.__aiK6ThreeRoomRendered[String(id)], row.analysisId)
      const renderedAtServerEpochMs = rendered + item.clock.offsetMs
      const geminiDurationMs = row.geminiAttempts.reduce((sum, attempt) => sum + ((attempt.finishedAtEpochMs || attempt.startedAtEpochMs) - attempt.startedAtEpochMs), 0)
      const latencyMs = renderedAtServerEpochMs - row.windowEndAtEpochMs
      Object.assign(window, { status: latencyMs <= 15_000 ? 'PASS' : 'SLOW', geminiAttempts: row.geminiAttempts,
        geminiDurationMs, completedCommittedAtEpochMs: row.completedCommittedAtEpochMs,
        webSocketPublishedAtEpochMs: row.webSocketPublishedAtEpochMs,
        webSocketDelivery: 'RECEIVED',
        browserRenderedAtEpochMs: renderedAtServerEpochMs, latencyMs, within15Seconds: latencyMs <= 15_000 })
    } catch (error) {
      window.status = error instanceof Outcome ? error.status : 'TIMEOUT'
      window.failureReason = error instanceof Outcome ? error.reason : 'HOST_RENDER_OR_WEBSOCKET_TIMEOUT'
    }
  }
  if (result.windows.some(window => window.status === 'FAILED')) return { ...result, status: 'FAILED', failureReason: 'TARGET_WINDOW_ANALYSIS_FAILED' }
  if (result.windows.some(window => window.status === 'EMPTY')) return { ...result, status: 'EMPTY', failureReason: 'TARGET_WINDOW_EMPTY_RESULT' }
  if (result.windows.some(window => window.status === 'TIMEOUT')) return { ...result, status: 'TIMEOUT', failureReason: 'TARGET_WINDOW_RENDER_TIMEOUT' }
  if (result.windows.some(window => window.status === 'SLOW')) return { ...result, status: 'SLOW', failureReason: 'LATENCY_TARGET_EXCEEDED' }
  return { ...result, status: 'PASS' }
}

function tripleOverlap(intervalsByRoom) {
  const [first, second, third] = intervalsByRoom
  const overlaps = []
  for (const a of first) for (const b of second) for (const c of third) {
    const startAtEpochMs = Math.max(a.startAtEpochMs, b.startAtEpochMs, c.startAtEpochMs)
    const endAtEpochMs = Math.min(a.endAtEpochMs, b.endAtEpochMs, c.endAtEpochMs)
    if (startAtEpochMs < endAtEpochMs) overlaps.push({ intervals: [a, b, c], startAtEpochMs, endAtEpochMs, durationMs: endAtEpochMs - startAtEpochMs })
  }
  return overlaps
}

test('세 LIVE 강연방의 k6 청중이 동시에 채팅을 전송하고 각 HOST AI 반영 지연을 측정한다', async ({ page: hostOne, browser }) => {
  test.skip(!enabled, 'RUN_AI_E2E_K6_THREE_ROOM_TEST=true일 때만 k6 및 실제 Gemini를 호출합니다.')
  test.setTimeout(260_000)
  if (!token) throw new Error('AI_E2E_LATENCY_TOKEN 환경변수가 필요합니다.')
  const reportId = process.env.AI_E2E_LATENCY_RUN_ID || randomUUID()
  const contextTwo = await browser.newContext({ viewport: { width: 1440, height: 900 } })
  const contextThree = await browser.newContext({ viewport: { width: 1440, height: 900 } })
  const hostTwo = await contextTwo.newPage(); const hostThree = await contextThree.newPage()
  const reportPath = path.join(reports, `k6-three-room-${reportId}.json`)
  const result = { runId: reportId, scenario: 'three-rooms-50-audiences-100-messages-each', status: 'STARTED', rooms: [], overlap: null }
  const k6Processes = []
  try {
    const created = await Promise.all([createRoom(hostOne, `AI k6 세 방 A ${reportId}`), createRoom(hostTwo, `AI k6 세 방 B ${reportId}`), createRoom(hostThree, `AI k6 세 방 C ${reportId}`)])
    const rooms = created.map((room, index) => ({ key: ['A', 'B', 'C'][index], room, host: [hostOne, hostTwo, hostThree][index], runId: `${['a', 'b', 'c'][index]}${Date.now().toString(36).slice(-8)}` }))
    for (const item of rooms) {
      const invitation = new URL(item.room.invitation)
      expect(invitation.origin).toBe(new URL(item.host.url()).origin)
      item.joinCode = invitation.pathname.split('/').filter(Boolean).at(-1)
      item.events = attachEvents(item.host); await observeCards(item.host); item.clock = await clock(item.host)
      await item.host.getByRole('button', { name: '강연 시작', exact: true }).click()
    }
    await mkdir(reports, { recursive: true })
    const backend = process.env.DEV_BACKEND_URL || 'http://127.0.0.1:18080'
    for (const item of rooms) k6Processes.push(startK6({ BASE_URL: backend, WS_URL: backend.replace(/^http/, 'ws') + '/ws', ORIGIN: new URL(item.host.url()).origin,
      JOIN_CODE: item.joinCode, RUN_ID: item.runId, VUS: '50', MESSAGES: '2', INTERVAL_SECONDS: '5', MESSAGE_PROFILE: 'ai' },
    path.join(reports, `k6-three-room-summary-${reportId}-${item.key}.json`)))
    const runs = await Promise.all(k6Processes.map(process => process.done))
    for (let index = 0; index < rooms.length; index += 1) {
      expect(runs[index].stdout + runs[index].stderr).toContain('chat_success')
      const summary = JSON.parse(await readFile(path.join(reports, `k6-three-room-summary-${reportId}-${rooms[index].key}.json`), 'utf8'))
      rooms[index].k6 = { audienceJoinSuccessCount: count(summary, 'chat_success'), chatSendSuccessCount: count(summary, 'chat_sent'), chatReceiveSuccessCount: count(summary, 'chat_received') }
      expect(rooms[index].k6.audienceJoinSuccessCount).toBe(50); expect(rooms[index].k6.chatSendSuccessCount).toBe(100); expect(rooms[index].k6.chatReceiveSuccessCount).toBe(5000)
    }
    result.rooms = await Promise.all(rooms.map(async item => ({ key: item.key, k6: item.k6, ...(await evaluateRoom(item)) })))
    for (const room of result.rooms) {
      const foreign = new Set(result.rooms.filter(other => other.roomId !== room.roomId).flatMap(other => other.sentMessageIds).map(String))
      room.foreignRoomMessageIds = room.windows.flatMap(window => window.analysisSourceMessageIds).filter(id => foreign.has(String(id)))
      if (room.foreignRoomMessageIds.length) { room.status = 'FAILED'; room.failureReason = 'FOREIGN_ROOM_MESSAGE_INCLUDED' }
    }
    result.totalGeminiCallCount = result.rooms.reduce((sum, room) => sum + (room.geminiCallCount || 0), 0)
    if (result.totalGeminiCallCount > 6) throw new Outcome('FAILED', 'GEMINI_TOTAL_CALL_BUDGET_EXCEEDED', '세 방의 Gemini 호출 합계가 6회를 초과했습니다.')
    const intervalsByRoom = result.rooms.map(room => room.windows.flatMap(window => (window.geminiAttempts || []).filter(attempt => attempt.finishedAtEpochMs != null)
      .map(attempt => ({ roomId: room.roomId, analysisId: window.analysisId, startAtEpochMs: attempt.startedAtEpochMs, endAtEpochMs: attempt.finishedAtEpochMs }))))
    const commonIntervals = tripleOverlap(intervalsByRoom)
    result.overlap = { geminiIntervalsByRoom: intervalsByRoom, commonIntervals, allThreeOverlapped: commonIntervals.length > 0,
      maxCommonOverlapMs: commonIntervals.reduce((max, interval) => Math.max(max, interval.durationMs), 0) }
    if (result.rooms.some(room => room.status === 'FAILED')) throw new Outcome('FAILED', 'ROOM_ANALYSIS_FAILED', '세 방 중 하나 이상의 분석이 실패했습니다.')
    if (result.rooms.some(room => room.status === 'EMPTY')) throw new Outcome('EMPTY', 'ROOM_ANALYSIS_EMPTY', '세 방 중 하나 이상의 분석 결과가 비어 있습니다.')
    if (result.rooms.some(room => room.status === 'TIMEOUT')) throw new Outcome('TIMEOUT', 'ROOM_ANALYSIS_TIMEOUT', '세 방 중 하나 이상의 렌더링 측정이 시간 초과했습니다.')
    if (result.rooms.some(room => room.status === 'SLOW')) throw new Outcome('SLOW', 'ROOM_LATENCY_SLOW', '세 방 중 하나 이상의 window가 15초 목표를 초과했습니다.')
    if (!result.overlap.allThreeOverlapped) throw new Outcome('CONCURRENCY_NOT_OBSERVED', 'THREE_ROOM_GEMINI_CONCURRENCY_NOT_OBSERVED', '세 방 Gemini 호출의 공통 중첩 구간이 관측되지 않았습니다.')
    result.status = 'PASS'
  } catch (error) {
    result.status = error instanceof Outcome ? error.status : 'FAILED'
    result.failureReason = error instanceof Outcome ? error.reason : 'TEST_EXECUTION_ERROR'
    result.error = error instanceof Error ? { name: error.name, message: error.message } : String(error)
    throw error
  } finally {
    try {
      const cleanup = await Promise.allSettled(k6Processes.map(process => process.stop()))
      const failedCleanup = cleanup.filter(item => item.status === 'rejected')
      if (failedCleanup.length) result.k6CleanupFailures = failedCleanup.length
      result.finishedAtEpochMs = Date.now()
      await mkdir(reports, { recursive: true })
      await writeFile(reportPath, `${JSON.stringify(result, null, 2)}\n`, 'utf8')
    } finally {
      await Promise.allSettled([contextTwo.close(), contextThree.close()])
    }
  }
})
