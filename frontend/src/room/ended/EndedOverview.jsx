import React, { useEffect, useMemo, useRef, useState } from 'react'
import { Icon } from '../../ui/Icon.jsx'
import { buildTranscript, elapsed } from '../transcript/transcript.js'
import { TranscriptBody } from '../transcript/TranscriptBody.jsx'
import { analysisLimit, loadEndedRecords } from './endedRecords.js'
import { endedMetrics, minuteBars, todoItems } from './endedSummary.js'
import { request } from '../../stt/api.js'
import './ended.css'

const foldKey = 'react:ended-folds:v1'
const sections = { summary: true, todo: true, transcript: true }

function readFolds() {
  try { return { ...sections, ...JSON.parse(localStorage.getItem(foldKey)) } } catch { return { ...sections } }
}

function duration(ms) {
  if (ms === null || !Number.isFinite(ms)) return '—'
  const minutes = Math.floor(ms / 60000), seconds = Math.round(ms / 1000) % 60
  return minutes >= 60 ? `${Math.floor(minutes / 60)}시간 ${minutes % 60}분` : `${minutes}분 ${seconds}초`
}

// 머리글 버튼으로 접고 펴는 종료 화면 섹션. 접어도 내용은 남겨 두어 다시 펼칠 때 위치·선택을 유지한다.
export function Fold({ id, title, hint, toggleName, open, onToggle, children }) {
  return <section className={`room-card ended-fold${open ? '' : ' ended-fold-closed'}`} aria-labelledby={`${id}-title`}>
    <div className="ended-fold-head">
      <div>
        <h2 id={`${id}-title`}>{title}</h2>
        {hint && <p className="ended-muted">{hint}</p>}
      </div>
      <button type="button" className="room-secondary ended-toggle" aria-expanded={open} aria-controls={`${id}-body`}
              aria-label={`${toggleName || title} ${open ? '접기' : '보기'}`} onClick={onToggle}>
        {open ? '접기' : '펼치기'}<Icon name="chevron-right" size={15} className={open ? 'ended-chevron-open' : ''} />
      </button>
    </div>
    <div id={`${id}-body`} hidden={!open}>{children}</div>
  </section>
}

function MinuteBars({ bars, startedAt, onJump }) {
  if (!bars.length) return null
  const max = Math.max(1, ...bars.map(bar => bar.chats))
  return <div className="ended-minutes">
    <p className="ended-muted">분당 청중 채팅 · 빨강 = 이해 부족 체크 직전 구간 · 점선 = 음성 인식 누락. 막대를 누르면 그 시각의 발언으로 이동해요.</p>
    <div className="ended-minute-bars" role="group" aria-label="분당 청중 채팅">
      {bars.map(bar => <button key={bar.index} type="button"
                               className={['ended-minute', bar.low && 'ended-minute-low', bar.gap && 'ended-minute-gap'].filter(Boolean).join(' ')}
                               aria-label={`${elapsed(bar.from, startedAt)} 채팅 ${bar.chats}건${bar.low ? ' · 이해 부족 구간' : ''}${bar.gap ? ' · 음성 인식 누락' : ''}`}
                               title={`${elapsed(bar.from, startedAt)} · 채팅 ${bar.chats}건`}
                               disabled={!bar.target} onClick={() => onJump(bar.target)}>
        <i style={{ height: `${Math.max(6, bar.chats / max * 100)}%` }} />
      </button>)}
    </div>
    <div className="ended-minute-axis" aria-hidden="true">
      <span>00:00</span><span>{elapsed(bars.at(-1).to, startedAt)}</span>
    </div>
  </div>
}

function Summary({ metrics, bars, startedAt, onJump }) {
  const tiles = [
    ['clock', '강연 시간', duration(metrics.durationMs)],
    ['users', '참여', metrics.participants === null ? '—' : `${metrics.participants}명`],
    ['message', '청중 채팅', `${metrics.chats}건`],
    ['message', '질문·요청', `${metrics.questions}건`],
    ['activity', '이해도 체크', `${metrics.checks}회`, metrics.lowChecks ? `이해 부족 ${metrics.lowChecks}회` : null],
    ['chart', '투표', `${metrics.polls}회`],
  ]
  return <>
    <ul className="ended-tiles">{tiles.map(([icon, label, value, warn]) => <li key={label}>
      <span className="ended-tile-label"><Icon name={icon} size={14} />{label}</span>
      <strong>{value}</strong>
      {warn && <span className="ended-warn">{warn}</span>}
    </li>)}</ul>
    <MinuteBars bars={bars} startedAt={startedAt} onJump={onJump} />
    {metrics.flow.length > 0 ?<div className="ended-flow" aria-label="이해도 체크별 이해됨 비율">
      <p className="ended-muted">이해도 체크별 ‘이해됨’ 비율 (응답자 기준)</p>
      <ol>{metrics.flow.map(r => <li key={r.pollId}>
        <span className="ended-flow-bar" aria-hidden="true"><i className={r.low ? 'ended-low' : ''}
                                                               style={{ height: `${Math.max(4, r.understoodRate ?? 0)}%` }} /></span>
        <strong>{r.understoodRate === null ? '—' : `${r.understoodRate}%`}</strong>
        <span>{elapsed(r.openedAt, startedAt)}{r.low && ' · 이해 부족'}</span>
      </li>)}</ol>
    </div> : <p className="ended-muted">이 강연에서는 이해도 체크를 열지 않았어요.</p>}
    <p className="ended-muted">발언 기록 {metrics.segments}건{metrics.gaps > 0 && ` · 음성 인식 누락 ${metrics.gaps}구간(${duration(metrics.gapMs)})`}</p>
  </>
}

const kinds = { low: ['이해 부족', 'ended-tag-low'], question: ['남은 질문', 'ended-tag-question'],
  request: ['요청', 'ended-tag-request'], gap: ['기록 누락', 'ended-tag-gap'] }

// 종류마다 앞의 3건만 보여 주고 나머지는 '더 보기'로 펼친다.
const visiblePerKind = 3

const quotesShown = 2

// 항목에 붙은 청중 원문. 분석 연결이 없는 오래된 질문은 '질문 원문 불러오기'로 원문 조회 API 를 부른다.
function Quotes({ item, roomId, startedAt }) {
  const [all, setAll] = useState(false)
  const [loaded, setLoaded] = useState(null)
  const [state, setState] = useState('idle')
  const quotes = item.quotesKnown ? item.quotes : loaded
  async function load() {
    setState('loading')
    try {
      const data = await request(`/rooms/${encodeURIComponent(roomId)}/ai/topic-groups/${item.topicGroupId}/messages`)
      setLoaded((data?.messages || []).map(m => ({ messageId: m.messageId, name: m.nickname || '청중', content: m.content,
        receivedAt: m.receivedAt })))
      setState('idle')
    } catch {
      setState('error')
    }
  }
  if (!quotes) {
    if (!item.topicGroupId) return null
    return <p className="ended-quote-load">
      <button type="button" className="ended-more-button" onClick={load} disabled={state === 'loading'}>
        {state === 'loading' ? '불러오는 중…' : '질문 원문 불러오기'}</button>
      {state === 'error' && <span role="alert"> 원문을 불러오지 못했어요.</span>}
    </p>
  }
  if (!quotes.length) return null
  const shown = all ? quotes : quotes.slice(0, quotesShown)
  return <>
    <ul className="ended-quotes" aria-label={`${item.title} 청중 원문`}>{shown.map(q => <li key={q.messageId}>
      <q>{q.content}</q>
      <span>{q.name} · {elapsed(q.receivedAt, startedAt)}</span>
    </li>)}</ul>
    {quotes.length > quotesShown && <button type="button" className="ended-more-button" aria-expanded={all}
                                            onClick={() => setAll(!all)}>
      {all ? '원문 접기' : `원문 ${quotes.length - quotesShown}건 더 보기`}</button>}
  </>
}

function Todo({ items, onJump, roomId, startedAt }) {
  const [expanded, setExpanded] = useState(() => new Set())
  if (!items.length) return <p className="ended-muted">이해 부족 체크, 남은 질문, 요청, 기록 누락이 없어요.</p>
  const rows = []
  for (const kind of Object.keys(kinds)) {
    const group = items.filter(item => item.kind === kind)
    const open = expanded.has(kind)
    group.slice(0, open ? group.length : visiblePerKind).forEach(item => rows.push(<li key={item.key}>
      <span className={`ended-tag ${kinds[kind][1]}`}>{kinds[kind][0]}</span>
      <div>
        <strong>{item.title}</strong>
        <p>{item.detail}</p>
        <Quotes item={item} roomId={roomId} startedAt={startedAt} />
      </div>
      {item.target && <button type="button" className="room-secondary ended-jump" onClick={() => onJump(item.target)}
                              aria-label={`${item.title} 전사에서 보기`}>전사에서 보기</button>}
    </li>))
    if (group.length > visiblePerKind) {
      rows.push(<li key={kind + '-more'} className="ended-more">
        <button type="button" className="ended-more-button" aria-expanded={open}
                onClick={() => setExpanded(previous => {
                  const next = new Set(previous)
                  if (open) next.delete(kind)
                  else next.add(kind)
                  return next
                })}>
          {open ? `${kinds[kind][0]} 접기` : `${kinds[kind][0]} ${group.length - visiblePerKind}건 더 보기`}
        </button>
      </li>)
    }
  }
  return <ul className="ended-todo">{rows}</ul>
}

export function EndedOverview({ room, onAccessError }) {
  const [data, setData] = useState(null)
  const [error, setError] = useState(false)
  const [attempt, setAttempt] = useState(0)
  const [folds, setFolds] = useState(readFolds)
  const [focus, setFocus] = useState(null)
  const access = useRef(onAccessError)
  access.current = onAccessError

  useEffect(() => {
    let active = true
    // React StrictMode 가 첫 effect 를 바로 정리하므로 다음 작업에서 읽어 중복 요청을 막는다.
    queueMicrotask(() => {
      if (!active) return
      setError(false)
      loadEndedRecords(room.roomId, () => active).then(value => { if (active) setData(value) }).catch(e => {
        if (!active) return
        // 방 접근 권한은 강연방 화면이 따로 확인한다. 여기서는 로그인 만료만 넘기고 나머지는 이 영역에만 표시한다.
        if (e.status === 401) access.current(e)
        else setError(true)
      })
    })
    return () => { active = false }
  }, [room.roomId, attempt])

  const view = useMemo(() => data && buildTranscript({ startedAt: room.startedAt, segments: data.records.segments,
    gaps: data.records.gaps, messages: data.messages, rounds: data.rounds, polls: data.polls,
    categories: data.categories }), [data, room.startedAt])
  const metrics = useMemo(() => view && endedMetrics({ room, data, view }), [view, data, room])
  const bars = useMemo(() => view ? minuteBars({ room, data, view }) : [], [view, data, room])
  const todo = useMemo(() => view && todoItems({ room, data, view }), [view, data, room])

  function toggle(name) {
    setFolds(previous => {
      const next = { ...previous, [name]: !previous[name] }
      try { localStorage.setItem(foldKey, JSON.stringify(next)) } catch { /* 접힘 상태 저장은 선택 기능이다. */ }
      return next
    })
  }
  function jump(target) {
    if (!folds.transcript) toggle('transcript')
    setFocus({ key: target })
  }

  const longLecture = Date.parse(room.endedAt) - Date.parse(room.startedAt) > analysisLimit * 30000
  const analysisNote = !data?.analysesLoaded ? 'AI 분석 결과를 불러오지 못해 질문·요청 표시 없이 전사만 보여 줘요.'
    : longLecture ? `질문·요청 분류는 저장된 AI 분석 중 최근 ${analysisLimit}개 구간(약 ${analysisLimit / 2}분)까지만 반영돼요.`
      : '질문·요청 분류는 강연 중 저장된 AI 분석 결과를 사용했어요.'
  const status = error ? <p role="alert">강연 기록을 불러오지 못했습니다.{' '}
      <button type="button" onClick={() => { setData(null); setAttempt(n => n + 1) }}>다시 불러오기</button></p>
    : <p role="status">강연 기록을 불러오고 있습니다.</p>

  return <div className="ended-overview">
    <Fold id="ended-summary" title="강연 수치 요약" open={folds.summary} onToggle={() => toggle('summary')}
          hint="저장된 기록으로 센 숫자예요.">
      {view ? <Summary metrics={metrics} bars={bars} startedAt={room.startedAt} onJump={jump} /> : status}
    </Fold>
    <Fold id="ended-todo" title={`확인할 것${todo ? ` ${todo.length}` : ''}`} toggleName="확인할 것" open={folds.todo} onToggle={() => toggle('todo')}
          hint="다음 강연을 준비할 때 볼 이해 부족 체크, 남은 질문, 요청, 기록 누락을 모았어요.">
      {view ? <Todo items={todo} onJump={jump} roomId={room.roomId} startedAt={room.startedAt} /> : status}
    </Fold>
    <Fold id="ended-transcript" title="강연 전사 기록" toggleName="저장된 발언" open={folds.transcript}
          onToggle={() => toggle('transcript')} hint="음성 인식으로 저장된 발언을 강연 시작 기준 시각과 함께 보여 줘요.">
      {view ? <TranscriptBody room={room} view={view} focus={focus}
        analysisNote={`${analysisNote} 의견은 표시하지 않아요. 같은 시간대의 반응일 뿐 원인으로 단정하지 않아요.`} /> : status}
    </Fold>
  </div>
}
