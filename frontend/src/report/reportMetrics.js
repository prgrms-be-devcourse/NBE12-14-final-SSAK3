// 완료된 보고서 본문(timeline)만으로 강연 수치를 계산한다. LLM 이나 추가 API 를 부르지 않는다.
// 한 발언·누락 구간이 여러 분에 걸쳐 보이므로 ID 로 중복을 없앤다.

const time = value => Date.parse(value)
const round1 = value => Math.round(value * 10) / 10

function uniqueBy(rows, key) {
  const byKey = new Map()
  for (const row of rows) {
    const id = key(row)
    if (id !== undefined && id !== null && !byKey.has(id)) byKey.set(id, row)
  }
  return [...byKey.values()]
}

export const categoryNames = { QUESTION: '질문', REQUEST: '요청·제안', OPINION: '의견', CONFUSION: '이해 부족', MIXED: '혼합' }

export function reportMetrics(content, room = {}) {
  const timeline = content?.timeline || []
  const all = field => timeline.flatMap(row => row[field] || [])
  const segments = uniqueBy(all('sttSegments'), s => s.segmentId)
  const gaps = uniqueBy(all('sttGaps'), g => g.gapId ?? g.id ?? `${g.startedAt ?? g.startAt}`)
  const chats = uniqueBy(all('chatMessages'), m => m.messageId)
  const checks = uniqueBy(all('understandingChecks'), c => c.pollId)
  const polls = uniqueBy(all('polls'), p => p.pollId).filter(p => p.type !== 'UNDERSTANDING')
  const opinions = all('audienceOpinions')

  const started = time(room.startedAt), ended = time(room.endedAt)
  const durationMs = Number.isFinite(started) && Number.isFinite(ended) && ended >= started ? ended - started : null
  const gapMs = gaps.reduce((sum, g) => {
    const from = time(g.startedAt ?? g.startAt)
    const to = time(g.endedAt ?? g.endAt) || ended
    return Number.isFinite(from) && Number.isFinite(to) && to > from ? sum + (to - from) : sum
  }, 0)

  const categories = {}
  const topicIds = new Set()
  for (const o of opinions) {
    if (o.status === 'FAILED' || !o.category) continue
    const key = (o.topicGroupIds || []).join(',') || `${o.analysisId}:${o.topic}`
    if (topicIds.has(key)) continue
    topicIds.add(key)
    categories[o.category] = (categories[o.category] || 0) + 1
  }
  const failedAnalyses = opinions.filter(o => o.status === 'FAILED').length

  const rate = p => p.totalParticipants > 0 ? p.respondedParticipants / p.totalParticipants * 100 : null
  const average = rows => {
    const rates = rows.map(rate).filter(v => v !== null)
    return rates.length ? round1(rates.reduce((a, b) => a + b, 0) / rates.length) : null
  }
  const understood = c => c.respondedParticipants > 0 ? round1((c.counts?.UNDERSTOOD ?? 0) / c.respondedParticipants * 100) : null
  const orderedChecks = [...checks].sort((a, b) => time(a.openedAt) - time(b.openedAt))
  const lowest = orderedChecks.filter(c => understood(c) !== null)
    .sort((a, b) => understood(a) - understood(b) || time(a.openedAt) - time(b.openedAt))[0] || null

  // 채팅이 많았던 1분 구간. 같은 수면 이른 구간을 먼저 둔다.
  const busiest = timeline.map(row => ({ startAt: row.startAt, endAt: row.endAt, count: (row.chatMessages || []).length }))
    .filter(row => row.count > 0).sort((a, b) => b.count - a.count || time(a.startAt) - time(b.startAt)).slice(0, 3)

  return {
    durationMs,
    speech: { segments: segments.length, gaps: gaps.length, gapMs },
    chats: chats.length,
    busiest,
    opinions: { topics: topicIds.size, categories, failedAnalyses },
    checks: {
      count: checks.length,
      averageResponseRate: average(checks),
      lowCount: checks.filter(c => c.lowUnderstanding).length,
      lowest: lowest && { openedAt: lowest.openedAt, understoodRate: understood(lowest) },
      rounds: orderedChecks.map(c => ({ pollId: c.pollId, openedAt: c.openedAt, understoodRate: understood(c),
        responseRate: rate(c) === null ? null : round1(rate(c)), low: !!c.lowUnderstanding })),
    },
    polls: { count: polls.length, averageResponseRate: average(polls) },
  }
}

export function duration(ms) {
  if (ms === null || !Number.isFinite(ms)) return '확인 필요'
  const total = Math.round(ms / 1000)
  const h = Math.floor(total / 3600), m = Math.floor(total / 60) % 60, s = total % 60
  if (h) return `${h}시간 ${m}분`
  if (m) return s ? `${m}분 ${s}초` : `${m}분`
  return `${s}초`
}
