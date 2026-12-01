import React, { useMemo } from 'react'
import { TranscriptBody } from '../room/transcript/TranscriptBody.jsx'
import { buildTranscript, categoriesFromReport } from '../room/transcript/transcript.js'
import './reportTranscript.css'

// 시간대를 걸치는 발언과 누락은 같은 원문 ID로 여러 구간에 저장될 수 있다.
function uniqueRecords(timeline, field, id) {
  const records = new Map()
  for (const window of timeline) {
    for (const record of window[field] || []) {
      if (!records.has(record[id])) records.set(record[id], record)
    }
  }
  return Array.from(records.values())
}

function reportTranscript(content, startedAt, focusedMessageId) {
  const timeline = content.timeline || []
  const segments = uniqueRecords(timeline, 'sttSegments', 'segmentId').map(s => ({
    segmentId: s.segmentId, transcript: s.transcript, segmentStartAt: s.startAt, segmentEndAt: s.endAt,
  }))
  const messages = uniqueRecords(timeline, 'chatMessages', 'messageId').map(m => ({
    messageId: m.messageId, content: m.text, receivedAt: m.createdAt, sender: { type: 'PARTICIPANT' },
  }))
  const polls = uniqueRecords(timeline, 'polls', 'pollId').map(p => ({ ...p, createdAt: p.openedAt, results: p }))
  return buildTranscript({ startedAt, segments, messages, polls, gaps: uniqueRecords(timeline, 'sttGaps', 'gapId'),
    rounds: uniqueRecords(timeline, 'understandingChecks', 'pollId'), categories: categoriesFromReport(content),
    inlineQuestions: true, focusedMessageId })
}

export function ReportTranscript({ content, room, focus }) {
  const messageId = focus?.type === 'CHAT_MESSAGE' ? focus.id : undefined
  const view = useMemo(() => reportTranscript(content, room.startedAt, messageId), [content, room.startedAt, messageId])
  const destination = useMemo(() => {
    if (!focus) return null
    if (focus.type === 'STT_SEGMENT') return { key: 's' + focus.id }
    if (focus.type === 'CHAT_MESSAGE') {
      const chat = view.items.find(item => item.key === 'chat-' + focus.id)
      return chat && { key: chat.key, anchorKey: chat.anchorKey }
    }
    const poll = view.items.find(item => (item.type === 'poll' || item.type === 'check') && item.data.pollId === focus.id)
    return poll && { key: poll.key }
  }, [focus, view])

  return <section className="report-transcript" aria-labelledby="report-transcript-title">
    <h2 id="report-transcript-title">강연 전사 기록</h2>
    <p className="report-transcript-intro">강연 시작부터의 경과 시간에 따라 강사 발언과 청중 질문을 함께 읽을 수 있습니다.</p>
    <TranscriptBody room={room} view={view} focus={destination}
      analysisNote="질문·요청은 강연 중 분석과 보고서에 연결된 채팅 원문을 기준으로 표시합니다."/>
  </section>
}
