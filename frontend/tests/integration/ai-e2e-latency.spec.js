import { expect, test } from '@playwright/test'
import { mkdir, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { randomUUID } from 'node:crypto'
import { createRoom } from './helpers.js'

const enabled = process.env.RUN_AI_E2E_LATENCY_TEST === 'true'
const traceToken = process.env.AI_E2E_LATENCY_TOKEN
const reportDirectory = process.env.AI_E2E_LATENCY_REPORT_DIR
  || path.resolve(process.cwd(), '../backend/build/reports/ai-e2e-latency')

class MeasurementOutcomeError extends Error {
  constructor(status, reason, message) {
    super(message)
    this.name = 'MeasurementOutcomeError'
    this.status = status
    this.reason = reason
  }
}

function assertRequiredEnvironment() {
  if (!traceToken) throw new Error('AI_E2E_LATENCY_TOKEN 환경변수가 필요합니다.')
}

async function traceRequest(page, pathName) {
  const response = await page.request.get(`/api/v1/internal/ai-e2e-latency${pathName}`, {
    headers: { 'X-AI-E2E-Latency-Token': traceToken },
  })
  expect(response.ok(), `AI E2E trace 조회 실패: ${response.status()}`).toBe(true)
  return response.json()
}

// 브라우저 wall clock을 서버 epoch 기준으로 보정한다. 최저 RTT 샘플의 중앙값을 사용해 오차 상한도 남긴다.
async function synchronizeClock(page) {
  const samples = []
  for (let index = 0; index < 5; index += 1) {
    const sample = await page.evaluate(async token => {
      const sentAtEpochMs = performance.timeOrigin + performance.now()
      const response = await fetch('/api/v1/internal/ai-e2e-latency/time', {
        headers: { 'X-AI-E2E-Latency-Token': token },
        credentials: 'include',
      })
      if (!response.ok) throw new Error(`시간 동기화 요청 실패: ${response.status}`)
      const { epochMs } = await response.json()
      const receivedAtEpochMs = performance.timeOrigin + performance.now()
      return { epochMs, sentAtEpochMs, receivedAtEpochMs }
    }, traceToken)
    const rttMs = sample.receivedAtEpochMs - sample.sentAtEpochMs
    samples.push({
      rttMs,
      offsetMs: sample.epochMs - ((sample.sentAtEpochMs + sample.receivedAtEpochMs) / 2),
    })
  }
  samples.sort((left, right) => left.rttMs - right.rttMs)
  return { offsetMs: samples[0].offsetMs, rttMs: samples[0].rttMs, uncertaintyMs: samples[0].rttMs / 2 }
}

async function joinAudience(page, invitation, nickname, diagnostics, audienceName) {
  const expectedPath = new URL(invitation).pathname
  try {
    await page.goto(invitation, { waitUntil: 'domcontentloaded', timeout: 10_000 })
    const nicknameInput = page.locator('#audience-nickname')
    await expect(nicknameInput).toBeVisible({ timeout: 12_000 })
    await nicknameInput.fill(nickname)
    await page.getByRole('checkbox', { name: /음성 전사와 전사문 저장에 동의/ }).check()
    await page.getByRole('button', { name: '입장', exact: true }).click()
    await expect(page.getByRole('heading', { name: '강연 시작 대기 중' })).toBeVisible({ timeout: 12_000 })
  } catch (error) {
    diagnostics.push(await joinFailureDiagnostic(page, invitation, expectedPath, audienceName))
    throw new MeasurementOutcomeError('FAILED', 'JOIN_FAILED',
      `${audienceName} 청중 입장 화면을 준비하지 못했습니다.`)
  }
}

function assertInvitationOrigin(invitation, expectedOrigin, diagnostics) {
  const actualOrigin = new URL(invitation).origin
  if (actualOrigin === expectedOrigin) return
  diagnostics.push({
    audienceName: 'invitation',
    invitationUrl: invitation,
    expectedOrigin,
    actualOrigin,
    reason: 'INVITATION_ORIGIN_MISMATCH',
  })
  throw new MeasurementOutcomeError('FAILED', 'JOIN_FAILED',
    `초대 URL origin이 테스트 프론트엔드와 다릅니다: expected=${expectedOrigin}, actual=${actualOrigin}`)
}

async function joinFailureDiagnostic(page, invitation, expectedPath, audienceName) {
  const alerts = await page.getByRole('alert').allTextContents().catch(() => [])
  const statuses = await page.getByRole('status').allTextContents().catch(() => [])
  const bodyText = await page.locator('body').innerText().catch(() => '')
  return {
    audienceName,
    invitationUrl: invitation,
    expectedPath,
    actualUrl: page.url(),
    title: await page.title().catch(() => ''),
    alerts,
    statuses,
    bodyText: bodyText.slice(0, 1500),
  }
}

async function sendChat(page, message) {
  const chat = page.getByRole('region', { name: '강연 채팅' })
  await chat.getByRole('textbox', { name: '메시지' }).fill(message)
  await chat.getByRole('button', { name: '보내기', exact: true }).click()
}

function parseAiCompletedFrame(frame) {
  const payload = typeof frame.payload === 'string' ? frame.payload : String(frame.payload)
  const separator = /\r?\n\r?\n/.exec(payload)
  if (!separator || separator.index === undefined) return null
  try {
    const event = JSON.parse(payload.slice(separator.index + separator[0].length).replace(/\0$/, ''))
    if (event.type !== 'AI_ANALYSIS_COMPLETED' || !event.data?.analysisId) return null
    return event.data
  } catch {
    return null
  }
}

async function installTargetRenderObserver(page) {
  await page.evaluate(() => {
    window.__aiE2eRenderedAtByAnalysisId = Object.create(null)
    window.__aiE2ePendingRenderIds = Object.create(null)
    window.__aiE2eCheckRenderedCards = () => {
      const rendered = window.__aiE2eRenderedAtByAnalysisId
      const pending = window.__aiE2ePendingRenderIds
      for (const card of document.querySelectorAll('[data-ai-analysis-id]')) {
        const analysisId = card.dataset.aiAnalysisId
        if (!analysisId || rendered[analysisId] !== undefined || pending[analysisId]) continue
        pending[analysisId] = true
        // analysisId를 아직 모르는 동안에도 모든 카드의 최초 안정 렌더 시각을 보존한다.
        requestAnimationFrame(() => requestAnimationFrame(() => {
          pending[analysisId] = false
          const current = document.querySelector(`[data-ai-analysis-id="${analysisId}"]`)
          if (current && rendered[analysisId] === undefined) {
            rendered[analysisId] = performance.timeOrigin + performance.now()
          }
        }))
      }
    }
    new MutationObserver(() => window.__aiE2eCheckRenderedCards()).observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['data-ai-analysis-id'],
    })
    window.__aiE2eCheckRenderedCards()
  })
}

async function readTargetRender(page, analysisId) {
  return page.evaluate(id => window.__aiE2eRenderedAtByAnalysisId[String(id)] ?? null, analysisId)
}

async function waitForFinalTrace(page, roomId) {
  let trace
  try {
    await expect.poll(async () => {
      trace = await traceRequest(page, `/rooms/${roomId}`)
      return trace.finalStatus || ''
    }, { timeout: 75_000, intervals: [500, 1000, 2000] }).not.toBe('')
  } catch (error) {
    throw new MeasurementOutcomeError('TIMEOUT', 'ANALYSIS_FINAL_STATE_TIMEOUT',
      '분석이 제한 시간 안에 COMPLETED 또는 FAILED 상태에 도달하지 않았습니다.')
  }
  if (trace.finalStatus === 'FAILED') {
    throw new MeasurementOutcomeError('FAILED', 'GEMINI_ANALYSIS_FAILED',
      `Gemini 분석이 실패했습니다: ${trace.failureCode || 'UNKNOWN'}`)
  }
  return trace
}

async function fetchAnalysis(page, roomId, analysisId) {
  let response
  try {
    response = await page.request.get(`/api/v1/rooms/${roomId}/ai/analyses?limit=50`)
  } catch {
    throw new MeasurementOutcomeError('FAILED', 'REST_REQUERY_FAILED', 'AI 분석 REST 재조회 요청에 실패했습니다.')
  }
  if (!response.ok()) {
    throw new MeasurementOutcomeError('FAILED', 'REST_REQUERY_FAILED',
      `AI 분석 REST 재조회가 HTTP ${response.status()}로 실패했습니다.`)
  }
  const body = await response.json()
  const analysis = body?.data?.analyses?.find(item => String(item.analysisId) === String(analysisId))
  if (!analysis) {
    throw new MeasurementOutcomeError('FAILED', 'REST_RESULT_MISSING',
      'COMPLETED trace의 analysisId가 강연자 분석 조회 응답에 없습니다.')
  }
  return analysis
}

async function waitForTargetRender(page, analysisId) {
  try {
    await expect.poll(async () => readTargetRender(page, analysisId), {
      timeout: 10_000,
      intervals: [100, 250, 500],
    }).not.toBeNull()
    return readTargetRender(page, analysisId)
  } catch {
    throw new MeasurementOutcomeError('FAILED', 'DOM_TARGET_NOT_RENDERED',
      '대상 analysisId의 토픽 카드가 강연자 화면에 렌더링되지 않았습니다.')
  }
}

test('실제 Gemini 분석 결과가 15초 이내 HOST 화면에 렌더링된다', async ({ page: host, browser }) => {
  test.skip(!enabled, 'RUN_AI_E2E_LATENCY_TEST=true일 때만 실제 Gemini를 호출합니다.')
  test.setTimeout(110_000)
  assertRequiredEnvironment()

  const runId = process.env.AI_E2E_LATENCY_RUN_ID || randomUUID()
  const reportPath = path.join(reportDirectory, `${runId}.json`)
  const result = {
    runId,
    status: 'STARTED',
    targetLatencyMs: 15_000,
    geminiModel: process.env.GEMINI_MODEL || null,
    startedAtEpochMs: Date.now(),
    roomId: null,
    trace: null,
    browserRenderedAtEpochMs: null,
    browserRenderedAtServerEpochMs: null,
    latencyMs: null,
    withinTarget: null,
    failureReason: null,
    joinFailures: [],
    webSocket: {
      serverPublishedAtEpochMs: null,
      browserReceivedAtEpochMs: null,
      delivery: 'UNKNOWN',
    },
    error: null,
  }
  const audienceOneContext = await browser.newContext({ viewport: { width: 390, height: 844 } })
  const audienceTwoContext = await browser.newContext({ viewport: { width: 390, height: 844 } })
  const audienceOne = await audienceOneContext.newPage()
  const audienceTwo = await audienceTwoContext.newPage()
  const receivedAiEvents = new Map()
  host.on('websocket', socket => {
    socket.on('framereceived', frame => {
      const event = parseAiCompletedFrame(frame)
      if (event) receivedAiEvents.set(String(event.analysisId), Date.now())
    })
  })

  try {
    const room = await createRoom(host, `AI E2E 지연 측정 ${runId}`)
    result.roomId = room.roomId
    assertInvitationOrigin(room.invitation, new URL(host.url()).origin, result.joinFailures)
    const joins = await Promise.allSettled([
      joinAudience(audienceOne, room.invitation, '측정 청중 하나', result.joinFailures, 'audience-1'),
      joinAudience(audienceTwo, room.invitation, '측정 청중 둘', result.joinFailures, 'audience-2'),
    ])
    const failedJoin = joins.find(join => join.status === 'rejected')
    if (failedJoin) throw failedJoin.reason

    await installTargetRenderObserver(host)
    const clock = await synchronizeClock(host)
    result.clockSynchronization = clock

    await host.getByRole('button', { name: '강연 시작', exact: true }).click()
    await Promise.all([
      expect(audienceOne.getByRole('heading', { name: '강연 진행 중' })).toBeVisible(),
      expect(audienceTwo.getByRole('heading', { name: '강연 진행 중' })).toBeVisible(),
    ])

    const firstQuestion = '트랜잭션 전파 옵션별 실제 사용 시점이 궁금합니다.'
    const secondQuestion = 'REQUIRES_NEW 예제를 한 번 더 설명해 주실 수 있나요?'
    await Promise.all([sendChat(audienceOne, firstQuestion), sendChat(audienceTwo, secondQuestion)])
    const hostChat = host.getByRole('region', { name: '강연 채팅' })
    await expect(hostChat.getByText(firstQuestion, { exact: true })).toBeVisible()
    await expect(hostChat.getByText(secondQuestion, { exact: true })).toBeVisible()

    const trace = await waitForFinalTrace(host, room.roomId)
    result.trace = trace
    expect(trace.analysisId, 'COMPLETED 분석의 analysisId가 기록되어야 합니다.').not.toBeNull()
    const analysis = await fetchAnalysis(host, room.roomId, trace.analysisId)
    result.restAnalysisStatus = analysis.status
    result.restTopicGroupCount = analysis.topicGroups?.length ?? null
    if (analysis.status !== 'COMPLETED') {
      throw new MeasurementOutcomeError('FAILED', 'REST_ANALYSIS_NOT_COMPLETED',
        `REST 재조회 분석 상태가 COMPLETED가 아닙니다: ${analysis.status}`)
    }
    if (!analysis.topicGroups?.length) {
      throw new MeasurementOutcomeError('EMPTY', 'COMPLETED_EMPTY_RESULT',
        'Gemini 분석은 COMPLETED지만 화면에 표시할 토픽 그룹이 없습니다.')
    }
    let publishedTrace = trace
    if (trace.topicGroupCount !== null && trace.topicGroupCount !== analysis.topicGroups.length) {
      throw new MeasurementOutcomeError('FAILED', 'TOPIC_GROUP_COUNT_MISMATCH',
        'WebSocket 발행 시점의 토픽 수와 REST 재조회 토픽 수가 일치하지 않습니다.')
    }
    try {
      await expect.poll(async () => {
        publishedTrace = await traceRequest(host, `/rooms/${room.roomId}`)
        return publishedTrace.webSocketPublishedAtEpochMs ?? null
      }, {
        timeout: 5_000,
        intervals: [100, 250, 500],
      }).not.toBeNull()
    } catch {
      throw new MeasurementOutcomeError('FAILED', 'WEBSOCKET_NOT_PUBLISHED',
        '분석은 완료됐지만 서버의 AI_ANALYSIS_COMPLETED 발행 trace가 없습니다.')
    }
    result.trace = publishedTrace
    if (publishedTrace.topicGroupCount !== null
      && publishedTrace.topicGroupCount !== analysis.topicGroups.length) {
      throw new MeasurementOutcomeError('FAILED', 'TOPIC_GROUP_COUNT_MISMATCH',
        'WebSocket 발행 시점의 토픽 수와 REST 재조회 토픽 수가 일치하지 않습니다.')
    }
    try {
      await expect.poll(() => receivedAiEvents.get(String(trace.analysisId)) ?? null, {
        timeout: 5_000,
        intervals: [100, 250, 500],
      }).not.toBeNull()
      result.webSocket.delivery = 'RECEIVED'
    } catch {
      result.webSocket.delivery = 'NOT_RECEIVED_FALLBACK_POSSIBLE'
    }
    result.webSocket.serverPublishedAtEpochMs = publishedTrace.webSocketPublishedAtEpochMs
    result.webSocket.browserReceivedAtEpochMs = receivedAiEvents.get(String(trace.analysisId)) ?? null
    const renderedAtEpochMs = await waitForTargetRender(host, trace.analysisId)
    result.browserRenderedAtEpochMs = renderedAtEpochMs
    result.browserRenderedAtServerEpochMs = result.browserRenderedAtEpochMs + clock.offsetMs
    expect(trace.windowEndAtEpochMs, '분석 window 종료 시각이 기록되어야 합니다.').not.toBeNull()
    result.latencyMs = result.browserRenderedAtServerEpochMs - trace.windowEndAtEpochMs
    result.withinTarget = result.latencyMs <= result.targetLatencyMs
    result.status = result.withinTarget ? 'PASS' : 'SLOW'

    expect(trace.geminiAttempts.length, '실제 Gemini 호출은 재시도를 포함해 2회를 넘을 수 없습니다.').toBeLessThanOrEqual(2)
    expect(trace.completedCommittedAtEpochMs, 'AI 결과 DB 커밋 시각이 기록되어야 합니다.').not.toBeNull()
    if (!result.withinTarget) {
      throw new MeasurementOutcomeError('SLOW', 'LATENCY_TARGET_EXCEEDED',
        `AI 화면 반영 지연: ${result.latencyMs}ms`)
    }
  } catch (error) {
    if (error instanceof MeasurementOutcomeError) {
      result.status = error.status
      result.failureReason = error.reason
    } else if (error?.name === 'TimeoutError') {
      result.status = 'TIMEOUT'
      result.failureReason = 'PLAYWRIGHT_TEST_TIMEOUT'
    } else if (result.status !== 'SLOW') {
      result.status = 'FAILED'
      result.failureReason = result.failureReason || 'TEST_EXECUTION_ERROR'
    }
    result.error = error instanceof Error ? { name: error.name, message: error.message } : String(error)
    if (result.roomId !== null) {
      try {
        result.trace = await traceRequest(host, `/rooms/${result.roomId}`)
      } catch (traceError) {
        result.traceLookupError = traceError instanceof Error ? traceError.message : String(traceError)
      }
    }
    throw error
  } finally {
    result.finishedAtEpochMs = Date.now()
    await mkdir(reportDirectory, { recursive: true })
    await writeFile(reportPath, `${JSON.stringify(result, null, 2)}\n`, 'utf8')
    await audienceOneContext.close()
    await audienceTwoContext.close()
  }
})
