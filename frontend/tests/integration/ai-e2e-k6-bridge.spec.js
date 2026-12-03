import { expect, test } from '@playwright/test'
import { spawn } from 'node:child_process'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { randomUUID } from 'node:crypto'
import { createRoom } from './helpers.js'

const enabled = process.env.RUN_AI_E2E_K6_BRIDGE_TEST === 'true'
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

// 브라우저 wall clock을 서버 epoch 기준으로 보정한다. 가장 RTT가 작은 표본을 사용한다.
async function synchronizeClock(page) {
  const samples = []
  for (let index = 0; index < 5; index += 1) {
    const sample = await page.evaluate(async key => {
      const before = performance.timeOrigin + performance.now()
      const response = await fetch('/api/v1/internal/ai-e2e-latency/time', {
        headers: { 'X-AI-E2E-Latency-Token': key },
        credentials: 'include',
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
    window.__aiK6RenderedAtByAnalysisId = Object.create(null)
    window.__aiK6PendingRenderIds = Object.create(null)
    window.__aiK6CheckRenderedCards = () => {
      const rendered = window.__aiK6RenderedAtByAnalysisId
      const pending = window.__aiK6PendingRenderIds
      for (const card of document.querySelectorAll('[data-ai-analysis-id]')) {
        const analysisId = card.dataset.aiAnalysisId
        if (!analysisId || rendered[analysisId] !== undefined || pending[analysisId]) continue
        pending[analysisId] = true
        // DOM 삽입 시점 직후 두 frame을 기다려 실제 화면 반영에 가깝게 기록한다.
        requestAnimationFrame(() => requestAnimationFrame(() => {
          pending[analysisId] = false
          const current = document.querySelector(`[data-ai-analysis-id="${analysisId}"]`)
          if (current && rendered[analysisId] === undefined) {
            rendered[analysisId] = performance.timeOrigin + performance.now()
          }
        }))
      }
    }
    new MutationObserver(() => window.__aiK6CheckRenderedCards()).observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['data-ai-analysis-id'],
    })
    window.__aiK6CheckRenderedCards()
  })
}

async function renderedAt(page, analysisId) {
  return page.evaluate(id => window.__aiK6RenderedAtByAnalysisId[String(id)] ?? null, analysisId)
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

async function fetchAnalysis(page, roomId, analysisId) {
  const response = await page.request.get(`/api/v1/rooms/${roomId}/ai/analyses?limit=50`)
  if (!response.ok()) throw new MeasurementOutcomeError('FAILED', 'REST_REQUERY_FAILED',
    `AI 분석 REST 재조회가 HTTP ${response.status()}로 실패했습니다.`)
  const body = await response.json()
  const analysis = body?.data?.analyses?.find(item => String(item.analysisId) === String(analysisId))
  if (!analysis) throw new MeasurementOutcomeError('FAILED', 'REST_RESULT_MISSING',
    'trace의 analysisId가 강연자 AI 분석 조회 응답에 없습니다.')
  return analysis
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
    if (!pageData || !Array.isArray(pageData.messages)) {
      throw new MeasurementOutcomeError('FAILED', 'CHAT_HISTORY_INVALID_RESPONSE', '채팅 이력 응답 형식이 올바르지 않습니다.')
    }
    messages.push(...pageData.messages)
    cursor = pageData.hasNext ? pageData.nextCursor : null
  } while (cursor != null)
  return messages.filter(message => message.content?.startsWith(prefix))
}

function targetWindows(traces, sentMessageIds) {
  const sentIds = new Set(sentMessageIds.map(String))
  return traces.filter(trace => (trace.sourceMessageIds || []).some(id => sentIds.has(String(id))))
}

function coverage(targets, sentMessageIds) {
  const occurrences = new Map()
  for (const trace of targets) {
    for (const messageId of trace.sourceMessageIds || []) {
      const key = String(messageId)
      if (sentMessageIds.some(sentId => String(sentId) === key)) {
        occurrences.set(key, (occurrences.get(key) || 0) + 1)
      }
    }
  }
  const excludedMessageIds = sentMessageIds.filter(id => !occurrences.has(String(id)))
  const duplicateMessageIds = sentMessageIds.filter(id => (occurrences.get(String(id)) || 0) > 1)
  return { excludedMessageIds, duplicateMessageIds }
}

function runK6(environment, summaryPath) {
  const script = path.resolve(process.cwd(), '../infra/k6/chat.js')
  return new Promise((resolve, reject) => {
    const child = spawn('k6', ['run', '--summary-export', summaryPath, script], {
      env: { ...process.env, ...environment },
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    let stdout = ''
    let stderr = ''
    child.stdout.on('data', chunk => { stdout += chunk })
    child.stderr.on('data', chunk => { stderr += chunk })
    child.once('error', error => reject(new Error(`k6 실행을 시작하지 못했습니다: ${error.message}`)))
    child.once('close', code => {
      if (code === 0) resolve({ stdout, stderr })
      else reject(new Error(`k6 종료 코드=${code}\n${stderr.slice(-4000)}`))
    })
  })
}

function metricCount(summary, name) {
  const metric = summary?.metrics?.[name]
  if (!metric) return null
  // k6 --summary-export 형식은 metrics[name].count를 사용한다. 0은 유효한 측정값이다.
  return metric.count ?? metric.values?.count ?? null
}

test('LIVE 강연방에 k6 청중 30명이 STOMP 채팅을 각 2회 전송하고 AI 화면 반영 지연을 측정한다', async ({ page: host }) => {
  test.skip(!enabled, 'RUN_AI_E2E_K6_BRIDGE_TEST=true일 때만 k6 및 실제 Gemini를 호출합니다.')
  test.setTimeout(130_000)
  if (!token) throw new Error('AI_E2E_LATENCY_TOKEN 환경변수가 필요합니다.')

  const reportId = process.env.AI_E2E_LATENCY_RUN_ID || randomUUID()
  const k6RunId = `k${Date.now().toString(36).slice(-8)}`
  const k6SummaryPath = path.join(reports, `k6-summary-${reportId}.json`)
  const reportPath = path.join(reports, `k6-${reportId}.json`)
  const result = {
    runId: reportId,
    scenario: 'one-room-30-audiences-60-messages',
    status: 'STARTED',
    targetLatencyMs: 15_000,
    roomId: null,
    audienceCount: 30,
    requestedChatCount: 60,
    k6: { audienceJoinSuccessCount: null, chatSendSuccessCount: null, chatReceiveSuccessCount: null },
    windows: [],
    sentMessageIds: [],
    excludedSentMessageIds: [],
    duplicateSentMessageIds: [],
    failureReason: null,
    error: null,
  }
  const receivedAiEvents = new Map()
  host.on('websocket', socket => {
    socket.on('framereceived', frame => {
      const event = parseAiCompletedFrame(frame)
      if (event) receivedAiEvents.set(String(event.analysisId), Date.now())
    })
  })

  try {
    await mkdir(reports, { recursive: true })
    const room = await createRoom(host, `AI k6 지연 측정 ${reportId}`)
    result.roomId = room.roomId
    const invitation = new URL(room.invitation)
    const expectedOrigin = new URL(host.url()).origin
    expect(invitation.origin, '초대 URL은 격리 테스트 프론트엔드를 가리켜야 합니다.').toBe(expectedOrigin)
    const joinCode = invitation.pathname.split('/').filter(Boolean).at(-1)
    expect(joinCode).toBeTruthy()

    await installRenderObserver(host)
    const clock = await synchronizeClock(host)
    result.clockSynchronization = clock
    await host.getByRole('button', { name: '강연 시작', exact: true }).click()

    const backend = process.env.DEV_BACKEND_URL || 'http://127.0.0.1:18080'
    const k6 = await runK6({
      BASE_URL: backend,
      WS_URL: backend.replace(/^http/, 'ws') + '/ws',
      ORIGIN: expectedOrigin,
      JOIN_CODE: joinCode,
      RUN_ID: k6RunId,
      VUS: '30',
      MESSAGES: '2',
      INTERVAL_SECONDS: '5',
      MESSAGE_PROFILE: 'ai',
    }, k6SummaryPath)
    expect(k6.stdout + k6.stderr).toContain('chat_success')
    const k6Summary = JSON.parse(await readFile(k6SummaryPath, 'utf8'))
    result.k6 = {
      audienceJoinSuccessCount: metricCount(k6Summary, 'chat_success'),
      chatSendSuccessCount: metricCount(k6Summary, 'chat_sent'),
      chatReceiveSuccessCount: metricCount(k6Summary, 'chat_received'),
    }
    expect(result.k6.audienceJoinSuccessCount).toBe(30)
    expect(result.k6.chatSendSuccessCount).toBe(60)
    expect(result.k6.chatReceiveSuccessCount).toBe(1800)

    const messagePrefix = `ai-${k6RunId}|`
    let transmittedMessages = []
    try {
      await expect.poll(async () => {
        transmittedMessages = await sentK6Messages(host, room.roomId, messagePrefix)
        return transmittedMessages.length
      }, { timeout: 10_000, intervals: [100, 250, 500] }).toBe(60)
    } catch {
      throw new MeasurementOutcomeError('TIMEOUT', 'SENT_MESSAGE_HISTORY_TIMEOUT',
        'k6가 전송한 60개 채팅을 HOST 채팅 이력에서 확인하지 못했습니다.')
    }
    const sentMessageIds = transmittedMessages.map(message => message.messageId)
    result.sentMessageIds = sentMessageIds

    let allTraces = await roomTraces(host, room.roomId)
    let targetTraces = []
    let coverageResult = coverage(targetTraces, sentMessageIds)
    try {
      await expect.poll(async () => {
        allTraces = await roomTraces(host, room.roomId)
        targetTraces = targetWindows(allTraces, sentMessageIds)
        coverageResult = coverage(targetTraces, sentMessageIds)
        result.excludedSentMessageIds = coverageResult.excludedMessageIds
        result.duplicateSentMessageIds = coverageResult.duplicateMessageIds
        const allCoveredExactlyOnce = coverageResult.excludedMessageIds.length === 0
          && coverageResult.duplicateMessageIds.length === 0
        const allTargetWindowsTerminal = targetTraces.length > 0
          && targetTraces.every(trace => trace.finalStatus === 'COMPLETED' || trace.finalStatus === 'FAILED')
        return allCoveredExactlyOnce && allTargetWindowsTerminal ? 'READY' : 'WAITING'
      }, { timeout: 70_000, intervals: [500, 1000, 2000] }).toBe('READY')
    } catch {
      throw new MeasurementOutcomeError('TIMEOUT', 'TARGET_WINDOW_COVERAGE_OR_COMPLETION_TIMEOUT',
        '전송된 모든 채팅의 분석 window 포함 여부 또는 최종 상태를 제한 시간 안에 확인하지 못했습니다.')
    }
    if (allTraces.reduce((sum, trace) => sum + (trace.geminiAttempts?.length ?? 0), 0) > 2) {
      throw new MeasurementOutcomeError('FAILED', 'GEMINI_CALL_BUDGET_EXCEEDED',
        '강연방의 실제 Gemini 호출이 재시도를 포함해 2회를 초과했습니다.')
    }

    for (const initialTrace of targetTraces) {
      let trace = initialTrace
      const windowResult = {
        analysisId: trace.analysisId,
        windowStartAtEpochMs: trace.windowStartAtEpochMs,
        windowEndAtEpochMs: trace.windowEndAtEpochMs,
        actualSourceMessageCount: trace.sourceMessageCount,
        includedSentMessageIds: (trace.sourceMessageIds || []).filter(id => sentMessageIds.includes(id)),
        status: trace.finalStatus === 'FAILED' ? 'FAILED' : 'STARTED',
        failureReason: trace.finalStatus === 'FAILED' ? `GEMINI_ANALYSIS_FAILED:${trace.failureCode || 'UNKNOWN'}` : null,
        geminiCallCount: trace.geminiAttempts?.length ?? 0,
        windowEndToWorkerStartMs: trace.workerStartedAtEpochMs != null && trace.windowEndAtEpochMs != null
          ? trace.workerStartedAtEpochMs - trace.windowEndAtEpochMs : null,
        submissionToWorkerStartMs: trace.workerStartedAtEpochMs != null && trace.roomSubmittedAtEpochMs != null
          ? trace.workerStartedAtEpochMs - trace.roomSubmittedAtEpochMs : null,
      }
      result.windows.push(windowResult)
      if (trace.finalStatus === 'FAILED') continue

      let analysis
      try {
        analysis = await fetchAnalysis(host, room.roomId, trace.analysisId)
      } catch (error) {
        windowResult.status = error instanceof MeasurementOutcomeError ? error.status : 'FAILED'
        windowResult.failureReason = error instanceof MeasurementOutcomeError ? error.reason : 'REST_REQUERY_FAILED'
        continue
      }
      if (analysis.status !== 'COMPLETED') {
        windowResult.status = 'FAILED'
        windowResult.failureReason = `REST_ANALYSIS_NOT_COMPLETED:${analysis.status}`
        continue
      }
      if (!analysis.topicGroups?.length) {
        windowResult.status = 'EMPTY'
        windowResult.failureReason = 'COMPLETED_EMPTY_RESULT'
        continue
      }
      try {
        await expect.poll(async () => {
          const traces = await roomTraces(host, room.roomId)
          trace = traces.find(candidate => String(candidate.analysisId) === String(trace.analysisId))
          return trace?.webSocketPublishedAtEpochMs ?? null
        }, { timeout: 5_000, intervals: [100, 250, 500] }).not.toBeNull()
      } catch {
        windowResult.status = 'FAILED'
        windowResult.failureReason = 'WEBSOCKET_NOT_PUBLISHED'
        continue
      }
      try {
        await expect.poll(() => renderedAt(host, trace.analysisId), {
          timeout: 10_000,
          intervals: [100, 250, 500],
        }).not.toBeNull()
      } catch {
        windowResult.status = 'TIMEOUT'
        windowResult.failureReason = 'DOM_TARGET_RENDER_TIMEOUT'
        continue
      }
      const rendered = await renderedAt(host, trace.analysisId)
      const renderedAtServerEpochMs = rendered + clock.offsetMs
      const geminiDurationMs = trace.geminiAttempts.reduce((total, attempt) =>
        total + ((attempt.finishedAtEpochMs || attempt.startedAtEpochMs) - attempt.startedAtEpochMs), 0)
      const latencyMs = renderedAtServerEpochMs - trace.windowEndAtEpochMs
      Object.assign(windowResult, {
        status: latencyMs <= 15_000 ? 'PASS' : 'SLOW',
        geminiCallCount: trace.geminiAttempts.length,
        geminiDurationMs,
        completedCommittedAtEpochMs: trace.completedCommittedAtEpochMs,
        webSocketPublishedAtEpochMs: trace.webSocketPublishedAtEpochMs,
        webSocketDelivery: receivedAiEvents.has(String(trace.analysisId)) ? 'RECEIVED' : 'NOT_RECEIVED_FALLBACK_POSSIBLE',
        browserRenderedAtEpochMs: renderedAtServerEpochMs,
        latencyMs,
        within15Seconds: latencyMs <= 15_000,
      })
    }

    if (result.excludedSentMessageIds.length || result.duplicateSentMessageIds.length) {
      throw new MeasurementOutcomeError('FAILED', 'SENT_MESSAGE_ANALYSIS_COVERAGE_INVALID',
        '전송된 채팅이 누락되었거나 둘 이상의 분석 window에 중복 포함되었습니다.')
    }
    if (result.windows.some(window => window.status === 'FAILED')) {
      throw new MeasurementOutcomeError('FAILED', 'TARGET_WINDOW_ANALYSIS_FAILED', '대상 분석 window 중 Gemini 또는 결과 조회 실패가 있습니다.')
    }
    if (result.windows.some(window => window.status === 'EMPTY')) {
      throw new MeasurementOutcomeError('EMPTY', 'TARGET_WINDOW_EMPTY_RESULT', '대상 분석 window 중 화면에 표시할 토픽이 없는 결과가 있습니다.')
    }
    if (result.windows.some(window => window.status === 'TIMEOUT')) {
      throw new MeasurementOutcomeError('TIMEOUT', 'TARGET_WINDOW_RENDER_TIMEOUT', '대상 분석 window의 HOST 렌더링 측정 시간이 초과되었습니다.')
    }
    if (result.windows.some(window => window.status === 'SLOW')) {
      throw new MeasurementOutcomeError('SLOW', 'LATENCY_TARGET_EXCEEDED', '대상 분석 window 중 15초 목표를 초과했습니다.')
    }
    result.status = 'PASS'
  } catch (error) {
    if (error instanceof MeasurementOutcomeError) {
      result.status = error.status
      result.failureReason = error.reason
    } else if (error?.name === 'TimeoutError') {
      result.status = 'TIMEOUT'
      result.failureReason = 'PLAYWRIGHT_TEST_TIMEOUT'
    } else {
      result.status = 'FAILED'
      result.failureReason = result.failureReason || 'TEST_EXECUTION_ERROR'
    }
    result.error = error instanceof Error ? { name: error.name, message: error.message } : String(error)
    throw error
  } finally {
    result.finishedAtEpochMs = Date.now()
    await mkdir(reports, { recursive: true })
    await writeFile(reportPath, `${JSON.stringify(result, null, 2)}\n`, 'utf8')
  }
})
