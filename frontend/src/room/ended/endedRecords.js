import { request } from '../../stt/api.js'
import { readHistory } from '../../chat/history.js'
import { categoriesFromAnalyses } from '../transcript/transcript.js'

// 강연 종료 화면의 수치 요약·확인할 것·전사 기록이 함께 쓰는 기록을 한 번에 읽는다.
// 종료 화면은 보고서 상태만 조회하므로(REPORT-06) 보고서 본문은 읽지 않는다.
export const analysisLimit = 50
const optional = promise => promise.catch(() => null)

async function unansweredQuestions(base) {
  const groups = []
  let cursor = null
  // 질문 그룹은 많아야 수십 개다. 응답이 이상해도 끝나도록 페이지 수를 제한한다.
  for (let page = 0; page < 10; page++) {
    const data = await request(`${base}/ai/question-groups?answerStatus=UNANSWERED&limit=50${cursor ? `&cursor=${cursor}` : ''}`)
    groups.push(...(data?.questionGroups || []))
    if (!data?.nextCursor || data.nextCursor === cursor) break
    cursor = data.nextCursor
  }
  return groups
}

export async function loadEndedRecords(roomId, active) {
  const base = `/rooms/${encodeURIComponent(roomId)}`
  const [records, messages, rounds, closed, analyses, unanswered] = await Promise.all([
    request(`${base}/stt/segments`),
    readHistory(cursor => request(`${base}/messages?size=100${cursor ? `&cursor=${cursor}` : ''}`), 0, active),
    optional(request(`${base}/polls/understanding-rounds`)),
    optional(request(`${base}/polls?status=CLOSED`)),
    optional(request(`${base}/ai/analyses?limit=${analysisLimit}`)),
    optional(unansweredQuestions(base)),
  ])
  if (!Array.isArray(records?.segments) || !Array.isArray(records?.gaps)) throw new Error('INVALID_STT_RECORDS')
  const generals = (closed?.polls || []).filter(poll => poll.type !== 'UNDERSTANDING')
  const polls = await Promise.all(generals.map(async poll => ({ ...poll,
    results: await optional(request(`${base}/polls/${poll.pollId}/results`)) })))
  const analysisList = Array.isArray(analyses?.analyses) ? analyses.analyses : null
  return {
    records, messages, polls,
    rounds: Array.isArray(rounds?.rounds) ? rounds.rounds : [],
    analyses: analysisList || [],
    analysesLoaded: !!analysisList,
    categories: categoriesFromAnalyses(analysisList || []),
    unanswered: Array.isArray(unanswered) ? unanswered : [],
    unansweredLoaded: Array.isArray(unanswered),
  }
}
