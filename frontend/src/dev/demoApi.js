// 개발 서버 전용 데모 모드. /host/rooms/9999 와 그 보고서 화면에서만 백엔드 대신 가짜 응답을 돌려준다.
// main.jsx 가 import.meta.env.DEV 일 때만 불러오므로 운영 빌드에는 들어가지 않는다.
import {
  analyses, answered, demoLessonSheet, demoRoom, demoRoomId, demoUser, gaps, messages, pollResults, polls, reportContent, rounds, segments,
  topicGroups,
} from './demoData.js'

const demoPath = `/host/rooms/${demoRoomId}`
const active = () => location.pathname === demoPath || location.pathname.startsWith(demoPath + '/')
const json = (data, status = 200) => new Response(JSON.stringify(status < 400 ? { data } : data),
  { status, headers: { 'Content-Type': 'application/json' } })
const notFound = path => {
  console.warn('[demo] 처리하지 않은 요청', path)
  return json({ code: 'NOT_FOUND', message: '데모 데이터 없음', details: null, timestamp: new Date().toISOString() }, 404)
}

function respond(method, url, body) {
  const path = url.pathname.replace(/^\/api\/v1/, '')
  const q = url.searchParams
  if (path === '/auth/csrf') return json({ headerName: 'X-CSRF-TOKEN', token: 'demo-token' })
  if (path === '/auth/me') return json(demoUser)
  if (path === '/rooms/home') return json({ liveRooms: [], readyRooms: { rooms: [], nextCursor: null } })
  const base = `/rooms/${demoRoomId}`
  if (!path.startsWith(base)) return notFound(path)
  const rest = path.slice(base.length)
  if (rest === '') return json(demoRoom)
  if (rest === '/stt/segments') return json({ roomId: demoRoomId, segments, gaps })
  if (rest === '/messages') {
    const cursor = Number(q.get('cursor')) || Infinity
    const size = Math.min(100, Number(q.get('size')) || 30)
    const older = messages.filter(m => m.messageId < cursor)
    const page = older.slice(-size)
    const hasNext = older.length > page.length
    return json({ messages: page, nextCursor: hasNext ? page[0].messageId : null, hasNext })
  }
  if (rest === '/ai/analyses') {
    const limit = Math.min(50, Number(q.get('limit')) || 10)
    const list = [...analyses].reverse().slice(0, limit)
    return json({ roomId: demoRoomId, analyses: list, lastCompletedAt: analyses.at(-1).completedAt })
  }
  if (rest === '/ai/question-groups') {
    const wanted = q.get('answerStatus') || 'UNANSWERED'
    const groups = topicGroups.filter(g => ['QUESTION', 'REQUEST', 'MIXED'].includes(g.category)).map(g => ({ topicGroupId: g.topicGroupId,
      analysisId: g.analysisId, topic: g.topic, summary: g.summary, messageCount: g.messageCount, windowEndAt: g.windowEndAt,
      category: g.category,
      answerStatus: answered.has(g.topicGroupId) ? 'ANSWERED' : 'UNANSWERED',
      answeredAt: answered.has(g.topicGroupId) ? g.windowEndAt : null }))
      .filter(g => g.answerStatus === wanted)
    return json({ roomId: demoRoomId, questionGroups: groups, nextCursor: null })
  }
  let match = /^\/ai\/topic-groups\/(\d+)\/messages$/.exec(rest)
  if (match) {
    const group = topicGroups.find(g => g.topicGroupId === Number(match[1]))
    if (!group) return notFound(path)
    return json({ topicGroupId: group.topicGroupId, topic: group.topic, messages: messages
      .filter(m => group.sourceMessageIds.includes(m.messageId))
      .map(m => ({ messageId: m.messageId, participantId: m.sender.id, nickname: m.sender.name, content: m.content, receivedAt: m.receivedAt })) })
  }
  match = /^\/ai\/topic-groups\/(\d+)\/answer-status$/.exec(rest)
  if (match && method === 'PUT') {
    const group = topicGroups.find(g => g.topicGroupId === Number(match[1]))
    if (!group) return notFound(path)
    const requested = typeof body === 'string' ? JSON.parse(body) : body
    const isAnswered = requested?.answered === true
    if (isAnswered) answered.add(group.topicGroupId)
    else answered.delete(group.topicGroupId)
    return json({ topicGroupId: group.topicGroupId, analysisId: group.analysisId, topic: group.topic, summary: group.summary,
      messageCount: group.messageCount, windowEndAt: group.windowEndAt, category: group.category,
      answerStatus: isAnswered ? 'ANSWERED' : 'UNANSWERED', answeredAt: isAnswered ? new Date().toISOString() : null })
  }
  if (rest === '/polls') {
    const status = q.get('status')
    const list = polls.filter(p => !status || p.status === status).map(({ results, ...poll }) => poll)
    return json({ polls: list, serverTime: new Date().toISOString() })
  }
  if (rest === '/polls/understanding-rounds') {
    return json({ roomId: demoRoomId, ratio: Number(q.get('ratio')) || 40, minCount: Number(q.get('minCount')) || 3,
      rounds: rounds({ minCount: Number(q.get('minCount')) || 3, ratio: Number(q.get('ratio')) || 40 }) })
  }
  match = /^\/polls\/(\d+)\/results$/.exec(rest)
  if (match) {
    const poll = polls.find(p => p.pollId === Number(match[1]))
    return poll ? json(pollResults(poll)) : notFound(path)
  }
  if (rest === '/reports/status') return json({ status: 'COMPLETED', retryAvailable: false, delayed: false, failureCategory: null })
  if (rest === '/reports') {
    const content = reportContent()
    return json({ reportId: 9601, roomId: demoRoomId, status: 'COMPLETED', createdAt: demoRoom.endedAt,
      generatedAt: new Date(Date.parse(demoRoom.endedAt) + 95000).toISOString(), content, lessonSheet: demoLessonSheet(content) })
  }
  return notFound(path)
}

const realFetch = window.fetch.bind(window)
window.fetch = (input, init = {}) => {
  const url = new URL(typeof input === 'string' ? input : input.url, location.origin)
  if (!active() || !url.pathname.startsWith('/api/v1/')) return realFetch(input, init)
  return Promise.resolve(respond((init.method || 'GET').toUpperCase(), url, init.body))
}

// 실시간 연결은 STOMP CONNECTED 만 돌려주는 가짜 소켓으로 대신한다. 종료된 강연이라 이벤트는 오지 않는다.
const RealWebSocket = window.WebSocket
class DemoSocket extends EventTarget {
  static CONNECTING = 0
  static OPEN = 1
  static CLOSING = 2
  static CLOSED = 3
  constructor(url) {
    super()
    this.url = url
    this.protocol = 'v12.stomp'
    this.readyState = 0
    this.binaryType = 'blob'
    setTimeout(() => { this.readyState = 1; this.#emit('open', new Event('open')) }, 10)
  }
  #emit(type, event) {
    this.dispatchEvent(event)
    this['on' + type]?.(event)
  }
  send(frame) {
    if (String(frame).startsWith('CONNECT') || String(frame).startsWith('STOMP')) {
      setTimeout(() => this.#emit('message', new MessageEvent('message', { data: 'CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0' })), 10)
    }
  }
  close() {
    if (this.readyState === 3) return
    this.readyState = 3
    setTimeout(() => this.#emit('close', new CloseEvent('close', { code: 1000, wasClean: true })), 0)
  }
}
window.WebSocket = function DemoAwareWebSocket(url, protocols) {
  return active() && String(url).endsWith('/ws') ? new DemoSocket(url) : new RealWebSocket(url, protocols)
}
Object.assign(window.WebSocket, { CONNECTING: 0, OPEN: 1, CLOSING: 2, CLOSED: 3, prototype: RealWebSocket.prototype })
