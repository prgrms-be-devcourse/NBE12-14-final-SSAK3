// 강연 종료 화면의 전사 기록을 만든다. 서버에 저장된 기록만 쓰고 새로 추정하지 않는다.
// 채팅은 "그 발언이 시작된 뒤 다음 발언이 시작되기 전"에 들어온 것만 그 발언에 붙인다.
// 같은 시간대의 반응일 뿐 그 발언 때문이라고 단정하지 않는다.

export const highlightCategories = ['QUESTION', 'REQUEST']
export const categoryLabels = {
  QUESTION: '질문', REQUEST: '요청·제안', OPINION: '의견', CONFUSION: '이해 부족', MIXED: '혼합',
}
export const gapReasons = { ERROR: '음성 인식 중단', PERMISSION_DENIED: '마이크 권한 문제', MANUAL_STOP: '수동 중지' }

// 발언 사이가 이만큼 비거나 문단이 이만큼 길어지면 새 문단을 연다.
const pauseMs = 15000
const blockMs = 3 * 60000

const time = value => typeof value === 'number' ? value : Date.parse(value)

export function elapsed(value, start) {
  const seconds = Math.floor((time(value) - time(start)) / 1000)
  if (!Number.isFinite(seconds) || seconds < 0) return '--:--'
  const h = Math.floor(seconds / 3600), m = Math.floor(seconds / 60) % 60, s = seconds % 60
  const pad = n => String(n).padStart(2, '0')
  return h ? `${h}:${pad(m)}:${pad(s)}` : `${pad(m)}:${pad(s)}`
}

// 보고서 본문(완료된 경우) 또는 AI 분석 목록에서 메시지별 AI 분류를 모은다.
export function categoriesFromReport(content) {
  const byMessage = new Map()
  for (const row of content?.timeline || []) {
    for (const opinion of row.audienceOpinions || []) {
      if (opinion.status === 'FAILED' || !opinion.category) continue
      for (const id of opinion.sourceMessageIds || []) {
        if (highlightCategories.includes(byMessage.get(id)?.category)) continue
        byMessage.set(id, { category: opinion.category, topic: opinion.topic, summary: opinion.summary })
      }
    }
  }
  // 전체 강연을 검토할 때 실제 질문으로 확인된 메시지도 전사에 표시한다.
  const addRequest = (id, category, topic) => {
    if (!highlightCategories.includes(byMessage.get(id)?.category)) byMessage.set(id, { category, topic })
  }
  for (const group of content?.followUp?.groups || []) {
    for (const question of group.questions || []) {
      for (const request of question.requests || []) {
        addRequest(request.messageId, request.reexplanation ? 'REQUEST' : 'QUESTION', group.title)
      }
    }
  }
  for (const group of content?.review?.repeatedQuestions || []) {
    for (const id of group.requestIds || []) addRequest(id, 'QUESTION', group.title)
  }
  return byMessage
}

export function categoriesFromAnalyses(analyses) {
  const byMessage = new Map()
  for (const analysis of analyses || []) {
    if (analysis.status !== 'COMPLETED') continue
    for (const group of analysis.topicGroups || []) {
      for (const id of group.sourceMessageIds || []) {
        byMessage.set(id, { category: group.category, topic: group.topic, summary: group.summary })
      }
    }
  }
  return byMessage
}

// lowUnderstanding 인 체크마다, 직전 체크 마감(없으면 강연 시작)부터 이 체크를 연 시각까지를 표시 구간으로 둔다.
export function lowUnderstandingRanges(rounds, startedAt) {
  const ordered = [...(rounds || [])].sort((a, b) => time(a.openedAt) - time(b.openedAt))
  const ranges = []
  let from = time(startedAt)
  for (const round of ordered) {
    const opened = time(round.openedAt)
    if (round.lowUnderstanding && Number.isFinite(opened)) {
      ranges.push({ pollId: round.pollId, from: Number.isFinite(from) ? from : opened, to: opened, round })
    }
    const closed = time(round.closedAt)
    if (Number.isFinite(closed)) from = closed
  }
  return ranges
}

function audience(messages) {
  return (messages || []).filter(message => message.sender?.type === 'PARTICIPANT')
}

// 발언·누락 구간을 시간순 앵커로 두고 채팅을 직전 앵커에 붙인다.
export function attachChats(segments, gaps, messages, categories = new Map()) {
  const anchors = [
    ...segments.map(s => ({ kind: 'segment', key: 's' + s.segmentId, at: time(s.segmentStartAt), chats: [] })),
    ...gaps.map(g => ({ kind: 'gap', key: 'g' + g.gapId, at: time(g.startedAt), chats: [] })),
  ].filter(anchor => Number.isFinite(anchor.at)).sort((a, b) => a.at - b.at)
  const before = []
  for (const message of audience(messages).sort((a, b) => time(a.receivedAt) - time(b.receivedAt) || a.messageId - b.messageId)) {
    const at = time(message.receivedAt)
    const ai = categories.get(message.messageId) || null
    const chat = { ...message, ai, highlight: !!ai && highlightCategories.includes(ai.category) }
    let target = null
    for (const anchor of anchors) {
      if (anchor.at <= at) target = anchor
      else break
    }
    ;(target ? target.chats : before).push(chat)
  }
  return { byKey: new Map(anchors.map(anchor => [anchor.key, anchor.chats])), before }
}

export function buildTranscript({ startedAt, segments = [], gaps = [], messages = [], rounds = [], polls = [],
  categories = new Map(), inlineQuestions = false, focusedMessageId }) {
  const { byKey, before } = attachChats(segments, gaps, messages, categories)
  const ranges = lowUnderstandingRanges(rounds, startedAt)
  const lowFor = at => ranges.find(range => at >= range.from && at < range.to) || null

  const events = [
    ...segments.map(s => ({ type: 'segment', at: time(s.segmentStartAt), data: s })),
    ...gaps.map(g => ({ type: 'gap', at: time(g.startedAt), data: g })),
    ...(rounds || []).map(r => ({ type: 'check', at: time(r.openedAt), data: r })),
    ...(polls || []).map(p => ({ type: 'poll', at: time(p.openedAt ?? p.createdAt), data: p })),
  ].filter(event => Number.isFinite(event.at))
  if (inlineQuestions) {
    for (const [anchorKey, chats] of [['before', before], ...byKey]) {
      for (const chat of chats) {
        const at = time(chat.receivedAt)
        if (Number.isFinite(at) && (chat.highlight || chat.messageId === focusedMessageId)) {
          events.push({ type: 'chat', at, data: chat, anchorKey })
        }
      }
    }
  }
  const order = { gap: 0, check: 1, poll: 2, segment: 3, chat: 4 }
  events.sort((a, b) => a.at - b.at || order[a.type] - order[b.type])

  const items = []
  let block = null
  for (const event of events) {
    if (event.type !== 'segment') {
      block = null
      if (event.type === 'gap') {
        const chats = byKey.get('g' + event.data.gapId) || []
        items.push({ type: 'gap', key: 'g' + event.data.gapId, at: event.at, gap: event.data, chats,
          questions: chats.filter(chat => chat.highlight) })
      } else if (event.type === 'chat') {
        items.push({ ...event, key: 'chat-' + event.data.messageId })
      } else {
        items.push({ type: event.type, key: event.type + event.data.pollId, at: event.at, data: event.data,
          low: event.type === 'check' && !!event.data.lowUnderstanding })
      }
      continue
    }
    const s = event.data
    const end = time(s.segmentEndAt)
    const chats = byKey.get('s' + s.segmentId) || []
    const sentence = { key: 's' + s.segmentId, segmentId: s.segmentId, at: event.at,
      endAt: Number.isFinite(end) ? end : event.at, text: s.transcript || '', chats,
      questions: chats.filter(chat => chat.highlight), low: lowFor(event.at) }
    const lastEnd = block?.sentences.at(-1).endAt
    if (!block || event.at - lastEnd >= pauseMs || event.at - block.at >= blockMs) {
      block = { type: 'block', key: 'b' + s.segmentId, at: event.at, sentences: [] }
      items.push(block)
    }
    block.sentences.push(sentence)
  }
  return { items, before, ranges }
}

export const sentencesOf = items => items.flatMap(item => item.type === 'block' ? item.sentences : [])

export function questionTotals(items) {
  const sentences = sentencesOf(items)
  return {
    questions: sentences.reduce((sum, s) => sum + s.questions.length, 0)
      + items.filter(i => i.type === 'gap').reduce((sum, g) => sum + g.questions.length, 0),
    markedSentences: sentences.filter(s => s.questions.length).length,
    lowSentences: sentences.filter(s => s.low).length,
  }
}

export function topSentences(items, limit = 3) {
  return sentencesOf(items).filter(s => s.questions.length)
    .sort((a, b) => b.questions.length - a.questions.length || a.at - b.at).slice(0, limit)
}

// 필터·검색을 적용한다. 문단 안에서 남는 문장이 없으면 문단을 뺀다.
export function filterItems(items, { filter = 'all', query = '' } = {}) {
  const needle = query.trim().toLowerCase()
  const keep = sentence => (!needle || sentence.text.toLowerCase().includes(needle))
    && (filter === 'all' || (filter === 'questions' && sentence.questions.length > 0)
      || (filter === 'low' && !!sentence.low))
  const markers = filter === 'all' || filter === 'markers'
  const result = []
  for (const item of items) {
    if (item.type === 'block') {
      if (filter === 'markers') continue
      const sentences = item.sentences.filter(keep)
      if (sentences.length) result.push({ ...item, sentences })
    } else if (item.type === 'gap') {
      if (!needle && (filter === 'all' || (filter === 'questions' && item.questions.length))) result.push(item)
    } else if (item.type === 'chat') {
      if ((filter === 'all' || (filter === 'questions' && item.data.highlight))
          && (!needle || item.data.content.toLowerCase().includes(needle))) result.push(item)
    } else if (!needle && (markers || (filter === 'low' && item.low))) result.push(item)
  }
  return result
}

const pct = (part, whole) => whole > 0 ? Math.round(part / whole * 1000) / 10 : 0

export function checkSummary(round) {
  const counts = round.counts || {}
  return `응답 ${round.respondedParticipants ?? 0}/${round.totalParticipants ?? 0}명 · 이해됨 ${counts.UNDERSTOOD ?? 0} · `
    + `헷갈림 ${counts.CONFUSED ?? 0} · 모르겠음 ${counts.NOT_UNDERSTOOD ?? 0} · 미응답 ${round.unrespondedParticipants
      ?? Math.max(0, (round.totalParticipants ?? 0) - (round.respondedParticipants ?? 0))}`
}

export function lackText(round) {
  const lack = round.lackCount ?? ((round.counts?.CONFUSED ?? 0) + (round.counts?.NOT_UNDERSTOOD ?? 0))
  const ratio = round.lackRatio ?? pct(lack, round.respondedParticipants ?? 0)
  return `헷갈림·모르겠음 ${lack}명 (응답자의 ${ratio}%)`
}

export function transcriptText({ title, startedAt, items }) {
  const lines = [`${title || '강연'} — 강연 전사 기록`, '']
  for (const item of items) {
    if (item.type === 'block') {
      lines.push(`[${elapsed(item.at, startedAt)}] 강연자`)
      for (const s of item.sentences) lines.push(s.text)
      lines.push('')
    } else if (item.type === 'gap') {
      lines.push(`[${elapsed(item.at, startedAt)}] (음성 인식 누락 · 발언 기록 없음)`, '')
    } else if (item.type === 'check') {
      lines.push(`[${elapsed(item.at, startedAt)}] (이해도 체크 · ${checkSummary(item.data)})`, '')
    } else if (item.type === 'chat') {
      lines.push(`[${elapsed(item.at, startedAt)}] 청중 · ${categoryLabels[item.data.ai?.category] || '채팅'}`, item.data.content, '')
    } else {
      lines.push(`[${elapsed(item.at, startedAt)}] (투표 · ${item.data.question || ''})`, '')
    }
  }
  return lines.join('\n').trimEnd() + '\n'
}

export function fileName(title) {
  const safe = (title || '강연').replace(/[\\/:*?"<>|\n\r\t]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 60) || '강연'
  return `${safe}_전사기록.txt`
}
