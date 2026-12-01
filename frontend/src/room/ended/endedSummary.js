import { elapsed, lackText, sentencesOf } from '../transcript/transcript.js'

// 종료 화면의 수치 요약과 '확인할 것' 목록을 저장된 기록만으로 만든다.
const time = value => typeof value === 'number' ? value : Date.parse(value)
const pct = (part, whole) => whole > 0 ? Math.round(part / whole * 1000) / 10 : null

export function endedMetrics({ room, data, view }) {
  const started = time(room.startedAt), ended = time(room.endedAt)
  const durationMs = Number.isFinite(started) && Number.isFinite(ended) && ended >= started ? ended - started : null
  const totals = [...data.rounds.map(r => r.totalParticipants), ...data.polls.map(p => p.results?.totalParticipants)]
    .filter(Number.isFinite)
  const gapMs = data.records.gaps.reduce((sum, g) => {
    const from = time(g.startedAt), to = g.endedAt ? time(g.endedAt) : ended
    return Number.isFinite(from) && Number.isFinite(to) && to > from ? sum + to - from : sum
  }, 0)
  const rounds = [...data.rounds].sort((a, b) => time(a.openedAt) - time(b.openedAt))
  return {
    durationMs,
    participants: totals.length ? Math.max(...totals) : null,
    chats: data.messages.filter(m => m.sender?.type === 'PARTICIPANT').length,
    questions: sentencesOf(view.items).reduce((sum, s) => sum + s.questions.length, 0)
      + view.items.filter(i => i.type === 'gap').reduce((sum, g) => sum + g.questions.length, 0)
      + view.before.filter(chat => chat.highlight).length,
    checks: rounds.length,
    lowChecks: rounds.filter(r => r.lowUnderstanding).length,
    polls: data.polls.length,
    segments: data.records.segments.length,
    gaps: data.records.gaps.length,
    gapMs,
    flow: rounds.map(r => ({ pollId: r.pollId, openedAt: r.openedAt, low: !!r.lowUnderstanding,
      understoodRate: pct(r.counts?.UNDERSTOOD ?? 0, r.respondedParticipants), responded: r.respondedParticipants,
      total: r.totalParticipants })),
  }
}

// 메시지가 붙은 전사 위치(발언·누락 구간·첫 발언 전)를 찾는다.
export function messageTargets(view) {
  const byMessage = new Map()
  for (const item of view.items) {
    if (item.type === 'block') item.sentences.forEach(s => s.chats.forEach(chat => byMessage.set(chat.messageId, s.key)))
    if (item.type === 'gap') item.chats.forEach(chat => byMessage.set(chat.messageId, item.key))
  }
  view.before.forEach(chat => byMessage.set(chat.messageId, 'before'))
  return byMessage
}

// 메시지 연결이 없으면 그 시각 직전에 시작한 발언으로 이동한다.
function keyAt(view, at) {
  let key = null
  for (const s of sentencesOf(view.items)) {
    if (s.at <= at) key = s.key
    else break
  }
  return key
}

// 강연 시작부터 1분 단위로 청중 채팅 수, 이해 부족 구간, 음성 인식 누락을 모은다. 막대를 누르면 그 분의 첫 발언으로 간다.
export function minuteBars({ room, data, view }) {
  const start = time(room.startedAt), end = time(room.endedAt)
  if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start) return []
  const minutes = Math.ceil((end - start) / 60000)
  const bars = Array.from({ length: minutes }, (_, i) => ({ index: i, from: start + i * 60000,
    to: Math.min(end, start + (i + 1) * 60000), chats: 0, low: false, gap: false, target: null }))
  for (const message of data.messages) {
    if (message.sender?.type !== 'PARTICIPANT') continue
    const at = time(message.receivedAt)
    const i = Math.floor((at - start) / 60000)
    if (i >= 0 && i < minutes) bars[i].chats++
  }
  for (const bar of bars) {
    bar.low = view.ranges.some(range => range.from < bar.to && range.to > bar.from)
    bar.gap = data.records.gaps.some(g => time(g.startedAt) < bar.to && (g.endedAt ? time(g.endedAt) : end) > bar.from)
  }
  // 그 분에 시작한 첫 발언, 없으면 그 분까지 이어진 직전 발언으로 이동한다.
  for (const bar of bars) {
    const inside = sentencesOf(view.items).find(s => s.at >= bar.from && s.at < bar.to)
    bar.target = inside?.key ?? keyAt(view, bar.to - 1)
  }
  return bars
}

// 화면에 보여 줄 청중 원문. 작성 시각순이다.
const quote = message => ({ messageId: message.messageId, name: message.sender?.name || message.nickname || '청중',
  content: message.content, receivedAt: message.receivedAt })
const byTime = (a, b) => time(a.receivedAt) - time(b.receivedAt) || a.messageId - b.messageId

export function todoItems({ room, data, view }) {
  const targets = messageTargets(view)
  const start = room.startedAt
  const items = []
  const sentences = sentencesOf(view.items)
  const messages = new Map(data.messages.filter(m => m.sender?.type === 'PARTICIPANT').map(m => [m.messageId, m]))

  for (const range of view.ranges) {
    const inRange = sentences.filter(s => s.low?.pollId === range.pollId)
    const questions = inRange.flatMap(s => s.questions)
    items.push({ kind: 'low', key: 'low' + range.pollId, target: inRange[0]?.key ?? keyAt(view, range.to),
      title: `${elapsed(range.round.openedAt, start)} 이해도 체크에서 이해 부족`,
      detail: `${lackText(range.round)} · 체크 직전 발언 ${inRange.length}개 · 그 사이 질문·요청 ${questions.length}건`,
      quotes: questions.map(quote).sort(byTime), quotesKnown: true })
  }

  const groupMessages = new Map()
  for (const analysis of data.analyses) {
    for (const group of analysis.topicGroups || []) groupMessages.set(group.topicGroupId, group.sourceMessageIds || [])
  }
  // 저장된 분석에 원문 연결이 있으면 바로 보여 주고, 없으면(오래된 분석 구간) 화면에서 따로 불러온다.
  const quotesOf = topicGroupId => {
    if (!groupMessages.has(topicGroupId)) return { quotes: [], quotesKnown: false }
    const found = groupMessages.get(topicGroupId).map(id => messages.get(id)).filter(Boolean)
    return { quotes: found.map(quote).sort(byTime), quotesKnown: true }
  }
  const targetOf = (topicGroupId, fallbackAt) => {
    const id = (groupMessages.get(topicGroupId) || []).find(messageId => targets.has(messageId))
    return id !== undefined ? targets.get(id) : keyAt(view, fallbackAt)
  }

  for (const group of data.unanswered) {
    const windowEnd = time(group.windowEndAt)
    items.push({ kind: 'question', key: 'q' + group.topicGroupId, topicGroupId: group.topicGroupId,
      target: targetOf(group.topicGroupId, windowEnd - 30000),
      title: group.topic, detail: `강연 중 답변 완료로 표시하지 않은 질문 ${group.messageCount ?? 0}건 · ${elapsed(windowEnd - 30000, start)} 무렵 · 다음 강연이나 보충 자료에서 다뤄 보세요`,
      ...quotesOf(group.topicGroupId) })
  }

  for (const analysis of data.analyses) {
    for (const group of analysis.topicGroups || []) {
      if (group.category !== 'REQUEST') continue
      items.push({ kind: 'request', key: 'r' + group.topicGroupId, topicGroupId: group.topicGroupId,
        target: targetOf(group.topicGroupId, time(analysis.windowStartAt)),
        at: time(analysis.windowStartAt), title: group.topic,
        detail: `요청 ${group.messageCount ?? 0}건 · ${elapsed(analysis.windowStartAt, start)} 무렵`,
        ...quotesOf(group.topicGroupId) })
    }
  }

  for (const item of view.items.filter(i => i.type === 'gap')) {
    const g = item.gap
    const end = g.endedAt ? time(g.endedAt) : time(room.endedAt)
    const seconds = Number.isFinite(end) ? Math.max(0, Math.round((end - item.at) / 1000)) : null
    items.push({ kind: 'gap', key: item.key, target: item.key,
      title: `${elapsed(item.at, start)} 음성 인식 누락${seconds !== null ? ` (${seconds}초)` : ''}`,
      detail: `이 구간의 발언은 확인할 수 없어요 · 그 사이 질문·요청 ${item.questions.length}건`,
      quotes: item.questions.map(quote).sort(byTime), quotesKnown: true })
  }

  const order = { low: 0, question: 1, request: 2, gap: 3 }
  return items.sort((a, b) => order[a.kind] - order[b.kind] || (a.at ?? 0) - (b.at ?? 0))
}
