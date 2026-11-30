import assert from 'node:assert/strict'
import test from 'node:test'

import { duration, reportMetrics } from '../src/report/reportMetrics.js'

const t = (m, s = 0) => `2026-11-19T01:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}Z`
const row = (m, extra = {}) => ({ startAt: t(m), endAt: t(m + 1), sttSegments: [], sttGaps: [], chatMessages: [],
  understandingChecks: [], audienceOpinions: [], polls: [], ...extra })

test('여러 분에 걸친 발언·누락은 한 번만 세고 수치를 계산한다', () => {
  const seg = { segmentId: 1, startAt: t(0, 50), endAt: t(1, 10), transcript: 'a' }
  const gap = { gapId: 4, startedAt: t(1, 30), endedAt: t(2, 30) }
  const check = (pollId, m, understood, total, low) => ({ pollId, openedAt: t(m), closedAt: t(m + 1), totalParticipants: total,
    respondedParticipants: 10, counts: { UNDERSTOOD: understood, CONFUSED: 10 - understood, NOT_UNDERSTOOD: 0 }, lowUnderstanding: low })
  const content = { timeline: [
    row(0, { sttSegments: [seg], chatMessages: [{ messageId: 1 }],
      understandingChecks: [check(20, 0, 8, 20, false)],
      audienceOpinions: [{ analysisId: 1, topicGroupIds: [5], category: 'QUESTION', topic: 'x', status: 'COMPLETED' }] }),
    row(1, { sttSegments: [seg], sttGaps: [gap], chatMessages: [{ messageId: 2 }, { messageId: 3 }],
      understandingChecks: [check(21, 1, 4, 10, true)],
      polls: [{ pollId: 30, type: 'GENERAL', totalParticipants: 10, respondedParticipants: 5 }],
      audienceOpinions: [{ analysisId: 2, topicGroupIds: [6], category: 'OPINION', topic: 'y', status: 'COMPLETED' },
        { analysisId: 3, status: 'FAILED' }] }),
    row(2, { sttGaps: [gap] }),
  ] }
  const m = reportMetrics(content, { startedAt: t(0), endedAt: t(3) })
  assert.equal(m.durationMs, 180000)
  assert.deepEqual(m.speech, { segments: 1, gaps: 1, gapMs: 60000 })
  assert.equal(m.chats, 3)
  assert.deepEqual(m.busiest.map(b => b.count), [2, 1])
  assert.deepEqual(m.opinions, { topics: 2, categories: { QUESTION: 1, OPINION: 1 }, failedAnalyses: 1 })
  assert.equal(m.checks.count, 2)
  assert.equal(m.checks.averageResponseRate, 75)
  assert.equal(m.checks.lowCount, 1)
  assert.deepEqual(m.checks.lowest, { openedAt: t(1), understoodRate: 40 })
  assert.deepEqual(m.checks.rounds.map(r => [r.understoodRate, r.low]), [[80, false], [40, true]])
  assert.deepEqual(m.polls, { count: 1, averageResponseRate: 50 })
})

test('기록이 없어도 0과 확인 필요로 표시한다', () => {
  const m = reportMetrics({ timeline: [] }, {})
  assert.equal(m.durationMs, null)
  assert.equal(m.checks.averageResponseRate, null)
  assert.equal(duration(null), '확인 필요')
  assert.equal(duration(65000), '1분 5초')
  assert.equal(duration(3720000), '1시간 2분')
})
