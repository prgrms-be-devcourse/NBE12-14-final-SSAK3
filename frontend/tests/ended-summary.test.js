import assert from 'node:assert/strict'
import test from 'node:test'

import { endedMetrics, messageTargets, todoItems } from '../src/room/ended/endedSummary.js'
import { buildTranscript, categoriesFromAnalyses } from '../src/room/transcript/transcript.js'

const at = (m, s = 0) => `2026-11-19T01:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}Z`
const room = { startedAt: at(0), endedAt: at(10) }
const chat = (id, m, s, type = 'PARTICIPANT') => ({ messageId: id, receivedAt: at(m, s), content: 'c' + id, sender: { type, id, name: 'n' + id } })
const analyses = [{ analysisId: 1, windowStartAt: at(1), windowEndAt: at(1, 30), status: 'COMPLETED', topicGroups: [
  { topicGroupId: 41, topic: '범위', category: 'QUESTION', messageCount: 2, sourceMessageIds: [11, 12] },
  { topicGroupId: 42, topic: '예제', category: 'REQUEST', messageCount: 1, sourceMessageIds: [13] }] }]
const rounds = [
  { pollId: 7, openedAt: at(3), closedAt: at(4), totalParticipants: 9, respondedParticipants: 8,
    counts: { UNDERSTOOD: 2, CONFUSED: 4, NOT_UNDERSTOOD: 2 }, lackCount: 6, lackRatio: 75, lowUnderstanding: true },
  { pollId: 8, openedAt: at(6), closedAt: at(7), totalParticipants: 10, respondedParticipants: 10,
    counts: { UNDERSTOOD: 9, CONFUSED: 1, NOT_UNDERSTOOD: 0 }, lackCount: 1, lackRatio: 10, lowUnderstanding: false },
]
const data = {
  records: { segments: [
    { segmentId: 1, segmentStartAt: at(1), segmentEndAt: at(1, 5), transcript: 'a' },
    { segmentId: 2, segmentStartAt: at(2), segmentEndAt: at(2, 5), transcript: 'b' },
    { segmentId: 3, segmentStartAt: at(8), segmentEndAt: at(8, 5), transcript: 'c' }],
  gaps: [{ gapId: 5, startedAt: at(5), endedAt: at(5, 40) }] },
  messages: [chat(11, 1, 10), chat(12, 1, 20), chat(13, 2, 10), chat(14, 5, 10), chat(15, 2, 20, 'HOST')],
  rounds, polls: [{ pollId: 9, results: { totalParticipants: 12 } }], analyses,
  categories: categoriesFromAnalyses(analyses),
  unanswered: [{ topicGroupId: 41, topic: '범위', messageCount: 2, windowEndAt: at(1, 30) }],
}
const view = buildTranscript({ startedAt: room.startedAt, segments: data.records.segments, gaps: data.records.gaps,
  messages: data.messages, rounds, polls: data.polls, categories: data.categories })

test('수치 요약은 청중 채팅만 세고 참여 인원은 집계된 최대 누적 인원을 쓴다', () => {
  const m = endedMetrics({ room, data, view })
  assert.equal(m.durationMs, 600000)
  assert.equal(m.participants, 12)
  assert.equal(m.chats, 4)
  assert.equal(m.questions, 3)
  assert.deepEqual([m.checks, m.lowChecks, m.polls, m.segments, m.gaps, m.gapMs], [2, 1, 1, 3, 1, 40000])
  assert.deepEqual(m.flow.map(r => [r.understoodRate, r.low]), [[25, true], [90, false]])
})

test('확인할 것은 이해 부족, 답변 필요, 요청, 기록 누락 순이고 메시지가 붙은 발언으로 이동한다', () => {
  const items = todoItems({ room, data, view })
  assert.deepEqual(items.map(i => [i.kind, i.target]), [['low', 's1'], ['question', 's1'], ['request', 's2'], ['gap', 'g5']])
  assert.match(items[0].detail, /헷갈림·모르겠음 6명 \(응답자의 75%\) · 체크 직전 발언 2개 · 그 사이 질문·요청 3건/)
  assert.match(items[3].title, /05:00 음성 인식 누락 \(40초\)/)
  assert.equal(messageTargets(view).get(14), 'g5')
})

test('분석에 없는 질문 그룹은 분석 구간 시각 직전 발언으로 이동한다', () => {
  const items = todoItems({ room, data: { ...data, analyses: [], unanswered: [{ topicGroupId: 99, topic: 'x', messageCount: 1,
    windowEndAt: at(2, 30) }] }, view })
  assert.deepEqual(items.find(i => i.kind === 'question').target, 's2')
})

test('분당 막대는 청중 채팅만 세고 이해 부족·누락 구간과 이동할 발언을 표시한다', async () => {
  const { minuteBars } = await import('../src/room/ended/endedSummary.js')
  const bars = minuteBars({ room, data, view })
  assert.equal(bars.length, 10)
  assert.deepEqual(bars.slice(0, 6).map(b => b.chats), [0, 2, 1, 0, 0, 1])
  // 첫 체크는 직전 체크가 없으므로 강연 시작부터 그 체크를 연 시각까지가 이해 부족 구간이다.
  assert.deepEqual(bars.slice(0, 6).map(b => b.low), [true, true, true, false, false, false])
  assert.equal(bars[5].gap, true)
  assert.deepEqual(bars.slice(0, 4).map(b => b.target), [null, 's1', 's2', 's2'])
})

test('확인할 것 항목에 청중 원문을 붙이고 분석 연결이 없으면 따로 불러오도록 표시한다', () => {
  const items = todoItems({ room, data: { ...data, unanswered: [...data.unanswered,
    { topicGroupId: 77, topic: '오래된 질문', messageCount: 1, windowEndAt: at(0, 30) }] }, view })
  const byKey = Object.fromEntries(items.map(i => [i.key, i]))
  assert.deepEqual(byKey.low7.quotes.map(q => q.content), ['c11', 'c12', 'c13'])
  assert.deepEqual(byKey.q41.quotes.map(q => [q.name, q.content]), [['n11', 'c11'], ['n12', 'c12']])
  assert.equal(byKey.q41.quotesKnown, true)
  assert.deepEqual([byKey.q77.quotes, byKey.q77.quotesKnown], [[], false])
  assert.deepEqual(byKey.r42.quotes.map(q => q.content), ['c13'])
  assert.deepEqual(byKey.g5.quotes, [])
})
