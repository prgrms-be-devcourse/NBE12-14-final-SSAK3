import assert from 'node:assert/strict'
import test from 'node:test'

import {
  attachChats, buildTranscript, categoriesFromReport, elapsed, fileName, filterItems, lowUnderstandingRanges,
  questionTotals, topSentences, transcriptText,
} from '../src/room/transcript/transcript.js'

const at = (m, s = 0) => `2026-11-19T01:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}Z`
const startedAt = at(0)
const segment = (id, m, s, text, len = 5) => ({ segmentId: id, segmentStartAt: at(m, s), segmentEndAt: at(m, s + len), transcript: text })
const chat = (id, m, s, content, type = 'PARTICIPANT') => ({ messageId: id, receivedAt: at(m, s), content,
  sender: { type, id, name: '청중' + id } })

test('채팅은 그 시각 직전에 시작한 발언이나 누락 구간에 붙고, 첫 발언 전 채팅은 따로 모은다', () => {
  const segments = [segment(1, 1, 0, '첫 발언'), segment(2, 2, 0, '둘째 발언')]
  const gaps = [{ gapId: 9, startedAt: at(3, 0), endedAt: at(3, 30) }]
  const messages = [chat(10, 0, 30, '시작 전'), chat(11, 1, 30, 'A'), chat(12, 2, 0, 'B'), chat(13, 3, 10, 'C'),
    chat(14, 1, 40, '강사 채팅', 'HOST')]
  const { byKey, before } = attachChats(segments, gaps, messages)
  assert.deepEqual(before.map(c => c.messageId), [10])
  assert.deepEqual(byKey.get('s1').map(c => c.messageId), [11])
  assert.deepEqual(byKey.get('s2').map(c => c.messageId), [12])
  assert.deepEqual(byKey.get('g9').map(c => c.messageId), [13])
})

test('질문·요청으로 분류된 채팅만 강조하고 의견은 강조하지 않는다', () => {
  const categories = categoriesFromReport({ timeline: [{ audienceOpinions: [
    { status: 'COMPLETED', category: 'QUESTION', topic: '롤백', sourceMessageIds: [11] },
    { status: 'COMPLETED', category: 'OPINION', topic: '글씨', sourceMessageIds: [12] },
    { status: 'COMPLETED', category: 'REQUEST', topic: '예제', sourceMessageIds: [13] },
    { status: 'FAILED', category: 'QUESTION', sourceMessageIds: [14] },
  ] }] })
  const view = buildTranscript({ startedAt, segments: [segment(1, 1, 0, '롤백 설명')],
    messages: [chat(11, 1, 10, '왜요?'), chat(12, 1, 20, '글씨 작아요'), chat(13, 1, 30, '예제 다시'), chat(14, 1, 40, '?')],
    categories })
  const sentence = view.items[0].sentences[0]
  assert.equal(sentence.chats.length, 4)
  assert.deepEqual(sentence.questions.map(c => c.messageId), [11, 13])
  assert.deepEqual(questionTotals(view.items), { questions: 2, markedSentences: 1, lowSentences: 0 })
  assert.equal(topSentences(view.items)[0].key, 's1')
})

test('이해 부족 체크는 직전 체크 마감부터 그 체크를 연 시각까지의 발언에 표시한다', () => {
  const rounds = [
    { pollId: 1, openedAt: at(2), closedAt: at(3), lowUnderstanding: false },
    { pollId: 2, openedAt: at(6), closedAt: at(7), lowUnderstanding: true, counts: { CONFUSED: 3, NOT_UNDERSTOOD: 1 }, respondedParticipants: 8 },
  ]
  const ranges = lowUnderstandingRanges(rounds, startedAt)
  assert.equal(ranges.length, 1)
  assert.equal(ranges[0].from, Date.parse(at(3)))
  assert.equal(ranges[0].to, Date.parse(at(6)))
  const view = buildTranscript({ startedAt, rounds, segments: [segment(1, 2, 30, '체크 중'), segment(2, 4, 0, '구간 안'), segment(3, 6, 10, '체크 뒤')] })
  const lows = view.items.filter(i => i.type === 'block').flatMap(b => b.sentences).map(s => [s.key, !!s.low])
  assert.deepEqual(lows, [['s1', false], ['s2', true], ['s3', false]])
  assert.ok(view.items.some(i => i.type === 'check' && i.low))
})

test('15초 넘게 쉬거나 체크·누락이 끼면 새 문단을 연다', () => {
  const view = buildTranscript({ startedAt, segments: [segment(1, 1, 0, 'a', 3), segment(2, 1, 5, 'b', 3), segment(3, 1, 30, 'c'),
    segment(4, 2, 10, 'd')], rounds: [{ pollId: 5, openedAt: at(2, 0), closedAt: at(2, 30) }] })
  assert.deepEqual(view.items.map(i => i.type === 'block' ? i.sentences.map(s => s.text).join('') : i.type), ['ab', 'c', 'check', 'd'])
})

test('필터와 검색, 텍스트 내보내기', () => {
  const view = buildTranscript({ startedAt, segments: [segment(1, 1, 0, '트랜잭션 롤백'), segment(2, 1, 6, '전파 방식')],
    gaps: [{ gapId: 3, startedAt: at(2), endedAt: null }], polls: [{ pollId: 7, createdAt: at(3), question: '어떤 예제?' }] })
  assert.deepEqual(filterItems(view.items, { query: '전파' }).map(i => i.type), ['block'])
  assert.deepEqual(filterItems(view.items, { query: '전파' })[0].sentences.map(s => s.key), ['s2'])
  assert.deepEqual(filterItems(view.items, { filter: 'markers' }).map(i => i.type), ['poll'])
  assert.deepEqual(filterItems(view.items, { filter: 'questions' }), [])
  const text = transcriptText({ title: '강연', startedAt, items: view.items })
  assert.match(text, /\[01:00\] 강연자\n트랜잭션 롤백\n전파 방식/)
  assert.match(text, /\[02:00\] \(음성 인식 누락 · 발언 기록 없음\)/)
  assert.match(text, /\[03:00\] \(투표 · 어떤 예제\?\)/)
})

test('시각과 파일 이름', () => {
  assert.equal(elapsed(at(1, 5), startedAt), '01:05')
  assert.equal(elapsed('2026-11-19T02:01:05Z', startedAt), '1:01:05')
  assert.equal(elapsed(at(0), at(1)), '--:--')
  assert.equal(fileName('A/B: 강연?'), 'A B 강연_전사기록.txt')
})
