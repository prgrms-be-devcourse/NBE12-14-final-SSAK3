import React, { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { Icon } from '../../ui/Icon.jsx'
import {
  categoryLabels, checkSummary, elapsed, fileName, filterItems, gapReasons, lackText, questionTotals, topSentences,
  transcriptText,
} from './transcript.js'
import './transcript.css'

const clock = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hourCycle: 'h23',
  hour: '2-digit', minute: '2-digit', second: '2-digit' })
const at = value => Number.isFinite(value) ? clock.format(new Date(value)) : '시각 확인 필요'
const narrow = () => window.matchMedia('(max-width: 960px)').matches
const filters = [['all', '전체'], ['questions', '질문·요청 있는 발언'], ['low', '이해 부족 구간'], ['markers', '체크·투표 시점']]

function Marked({ text, query }) {
  const needle = query.trim()
  if (!needle) return text
  const parts = text.split(new RegExp(`(${needle.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')})`, 'gi'))
  return parts.map((part, i) => i % 2 ? <mark key={i}>{part}</mark> : part)
}

function Badge({ count, selected, onClick, label }) {
  return <button type="button" className={`lt-badge${selected ? ' lt-badge-selected' : ''}`} aria-pressed={selected}
                 aria-label={label} onClick={onClick}>
    <Icon name="message" size={13} />{count}
  </button>
}

function ChatList({ chats, startedAt }) {
  return <ul className="lt-chats">{chats.map(chat => <li key={chat.messageId}>
    <div className="lt-chat-meta">
      <strong>{chat.sender?.name || '청중'}</strong>
      <time dateTime={chat.receivedAt}>{elapsed(chat.receivedAt, startedAt)}</time>
      {chat.ai && <span className="lt-tag">{categoryLabels[chat.ai.category] || chat.ai.category}</span>}
    </div>
    <p>{chat.content}</p>
  </li>)}</ul>
}

function Panel({ selected, view, startedAt, onSelect, onClose }) {
  if (!selected) {
    const top = topSentences(view.items)
    return <aside className="lt-panel" aria-label="질문 반응">
      <h3>질문 반응</h3>
      <p className="lt-muted">노란 문장이나 말풍선 숫자를 누르면 그 발언 뒤에 들어온 질문·요청과 이해도 체크 결과를 볼 수 있어요.</p>
      <h4>질문·요청이 많이 모인 발언</h4>
      {top.length ? <ol className="lt-top">{top.map(s => <li key={s.key}>
        <button type="button" className="lt-top-item" onClick={() => onSelect(s.key, true)}>
          <span className="lt-badge lt-badge-static"><Icon name="message" size={13} />{s.questions.length}</span>
          <span><time>{elapsed(s.at, startedAt)}</time>{s.text}</span>
        </button>
      </li>)}</ol> : <p className="lt-muted">질문·요청으로 분류된 채팅이 붙은 발언이 없어요.</p>}
      <h4>이해 부족으로 표시된 체크</h4>
      {view.ranges.length ? <ul className="lt-low-list">{view.ranges.map(range => <li key={range.pollId}>
        <strong>{elapsed(range.round.openedAt, startedAt)} 체크</strong>
        <span>{lackText(range.round)}</span>
      </li>)}</ul> : <p className="lt-muted">기준(헷갈림·모르겠음 3명 이상, 응답자의 40% 이상)에 해당한 체크가 없어요.</p>}
    </aside>
  }
  const { target } = selected
  const others = target.chats.filter(chat => !chat.highlight)
  return <aside className="lt-panel" aria-label="질문 반응">
    <div className="lt-panel-head">
      <h3>{target.kind === 'sentence' ? '선택한 발언의 반응' : '선택한 시점의 반응'}</h3>
      <button type="button" className="lt-icon-button" aria-label="선택 해제" onClick={onClose}><Icon name="x" size={16} /></button>
    </div>
    <blockquote className="lt-quote">
      {target.kind !== 'no-speech' && <time>{target.kind === 'before' && '강연 시작 · '}{elapsed(target.at, startedAt)} · {at(target.at)}</time>}
      <p>{target.text}</p>
    </blockquote>
    <p className="lt-muted">{target.kind === 'no-speech' ? '채팅 원문과 작성 시각이 남아 있어요.'
      : target.kind === 'before' ? '첫 발언이 기록되기 전에 들어온 채팅이에요.'
      : '이 기록이 시작된 뒤 다음 발언이 시작되기 전까지 들어온 채팅이에요. 이 발언 때문이라고 단정하지 않아요.'}</p>
    <h4>질문·요청 {target.questions.length}건</h4>
    {target.questions.length ? <ChatList chats={target.questions} startedAt={startedAt} />
      : <p className="lt-muted">질문·요청으로 분류된 채팅이 없어요.</p>}
    {[...new Set(target.questions.map(chat => chat.ai.topic).filter(Boolean))].map(topic =>
        <p key={topic} className="lt-ai-topic"><span>AI 주제</span>{topic}</p>)}
    {others.length > 0 && <details className="lt-others">
      <summary>그 밖의 채팅 {others.length}건</summary>
      <ChatList chats={others} startedAt={startedAt} />
    </details>}
    {target.low && <section className="lt-low-box" aria-label="이해도 체크">
      <h4>이해도 체크 ({elapsed(target.low.round.openedAt, startedAt)})</h4>
      <p>{checkSummary(target.low.round)}</p>
      <p className="lt-low-text">{lackText(target.low.round)}</p>
      <p className="lt-muted">이 발언은 해당 체크 직전 구간에 있었어요. 체크 결과가 이 발언에 대한 응답이라는 뜻은 아니에요.</p>
    </section>}
  </aside>
}

function Marker({ item, startedAt }) {
  if (item.type === 'gap') {
    const g = item.gap
    return <div className="lt-gap">
      <span>음성 인식 누락 · {elapsed(g.startedAt, startedAt)} ~ {g.endedAt ? elapsed(g.endedAt, startedAt) : '복구 시각 미확인'}
        {' · '}{gapReasons[g.reason] || '전사 누락'} · 발언 기록 없음</span>
    </div>
  }
  if (item.type === 'check') {
    const r = item.data
    return <div className={`lt-marker${item.low ? ' lt-marker-low' : ''}`}>
      <span className="lt-chip lt-chip-dark">이해도 체크</span>
      <strong>{elapsed(r.openedAt, startedAt)}</strong>
      <span>{checkSummary(r)}</span>
      {item.low && <span className="lt-low-text">이해 부족 · {lackText(r)}</span>}
    </div>
  }
  const p = item.data
  const results = p.results
  return <div className="lt-marker">
    <span className="lt-chip">투표</span>
    <strong>{elapsed(p.createdAt, startedAt)} “{p.question}”</strong>
    {results && <span>응답 {results.respondedParticipants}/{results.totalParticipants}명
      {results.options?.length > 0 && ' · ' + results.options.map(o => `${o.content} ${o.count}`).join(' · ')}</span>}
  </div>
}

function ChatRow({ item, startedAt, onSelect, anchor }) {
  const chat = item.data
  return <div className="lt-inline-chat">
    <div className="lt-chat-meta"><strong>청중 {categoryLabels[chat.ai?.category] || '채팅'}</strong>
      <time dateTime={chat.receivedAt}>{elapsed(item.at, startedAt)} · {at(item.at)}</time></div>
    <p>{chat.content}</p>
    <button type="button" className="lt-context-button" onClick={onSelect}>
      {anchor?.kind === 'no-speech' ? '이 시점의 채팅 보기'
        : item.anchorKey === 'before' ? '첫 발언 전 채팅 보기' : '이 시점의 전사 보기'}</button>
  </div>
}

// 호출 화면이 읽어 둔 전사만 사용한다. 근거 링크에서 이동하면 검색 조건을 해제한다.
export function TranscriptBody({ room, view, analysisNote, focus }) {
  const [filter, setFilter] = useState('all')
  const [query, setQuery] = useState('')
  const [selectedKey, setSelectedKey] = useState(null)
  const [location, setLocation] = useState(null)
  const [notice, setNotice] = useState('')
  const panelRef = useRef(null)

  const shown = useMemo(() => filterItems(view.items, { filter, query }), [view, filter, query])
  const totals = useMemo(() => questionTotals(view.items), [view])

  const targets = useMemo(() => {
    const map = new Map()
    for (const item of view.items) {
      if (item.type === 'block') item.sentences.forEach(s => map.set(s.key, { ...s, kind: 'sentence' }))
      if (item.type === 'gap') map.set(item.key, { ...item, kind: 'gap', text: '음성 인식 누락 구간 (발언 기록 없음)', low: null })
    }
    if (view.before.length) {
      const hasSpeech = view.items.some(item => item.type === 'block')
      map.set('before', { key: 'before', kind: hasSpeech ? 'before' : 'no-speech', at: Date.parse(room.startedAt),
        text: hasSpeech ? '첫 발언 전' : '강사 발언 기록 없음',
        chats: view.before, questions: view.before.filter(chat => chat.highlight), low: null })
    }
    return map
  }, [view, room.startedAt])
  const selected = selectedKey && targets.get(selectedKey) ? { target: targets.get(selectedKey) } : null

  function select(key, scroll) {
    setSelectedKey(key === selectedKey && !scroll ? null : key)
    if (scroll) {
      setFilter('all')
      setQuery('')
      setLocation({ key })
    } else {
      setLocation(null)
      if (narrow()) requestAnimationFrame(() => panelRef.current?.scrollIntoView({ block: 'start' }))
    }
  }

  const text = () => transcriptText({ title: room.title, startedAt: room.startedAt, items: view.items })
  async function copy() {
    try {
      await navigator.clipboard.writeText(text())
      setNotice('전사 기록을 복사했어요.')
    } catch {
      setNotice('복사하지 못했어요. .txt 다운로드를 이용해 주세요.')
    }
  }
  function download() {
    const url = URL.createObjectURL(new Blob([text()], { type: 'text/plain;charset=utf-8' }))
    const link = Object.assign(document.createElement('a'), { href: url, download: fileName(room.title) })
    document.body.append(link)
    link.click()
    link.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    setNotice('.txt 파일을 내려받았어요.')
  }

  useEffect(() => {
    if (!focus?.key) return
    setFilter('all')
    setQuery('')
    setSelectedKey(focus.anchorKey || (targets.has(focus.key) ? focus.key : null))
    setLocation(focus)
  }, [focus, targets])

  useLayoutEffect(() => {
    if (!location) return
    const row = document.getElementById(`lt-${location.key}`)
    row?.scrollIntoView({ block: 'center' })
    row?.focus({ preventScroll: true })
  }, [location])

  if (!view.items.length && !view.before.length) return <p>저장된 발언이나 누락 구간이 없습니다.</p>
  return <div className="lt">
    <>
        <div className="lt-toolbar">
          <label className="lt-search">
            <span className="lt-visually-hidden">발언 검색</span>
            <input type="search" placeholder="발언 검색" value={query} onChange={event => setQuery(event.target.value)} />
          </label>
          <div className="lt-actions">
            <button type="button" className="room-secondary" onClick={copy}>전체 복사</button>
            <button type="button" className="room-secondary" onClick={download}><Icon name="download" size={15} />.txt 다운로드</button>
          </div>
        </div>
        <p role="status" className="lt-notice">{notice}</p>
        <ul className="lt-legend" aria-label="표시 안내">
          <li><span className="lt-swatch lt-swatch-question" />질문·요청 채팅이 붙은 발언 ({totals.markedSentences})</li>
          <li><span className="lt-swatch lt-swatch-low" />이해 부족 체크 직전 구간 ({totals.lowSentences})</li>
          <li><span className="lt-chip lt-chip-dark">이해도 체크</span><span className="lt-chip">투표</span>연 시점</li>
          <li><span className="lt-swatch lt-swatch-gap" />음성 인식 누락</li>
        </ul>
        <p className="lt-muted">{analysisNote}</p>
        <div className="lt-filters" role="group" aria-label="전사 필터">
          {filters.map(([id, label]) => <button key={id} type="button" aria-pressed={filter === id}
                                                className={filter === id ? 'lt-filter lt-filter-on' : 'lt-filter'}
                                                onClick={() => setFilter(id)}>{label}</button>)}
        </div>
        <div className="lt-body">
          <div className="lt-main">
            {view.before.length > 0 && filter === 'all' && !query && <p className="lt-before" id="lt-before" tabIndex={-1}>
              {targets.get('before').text} · 채팅 {view.before.length}건
              {targets.get('before').questions.length > 0 && <Badge count={targets.get('before').questions.length}
                selected={selectedKey === 'before'} label={`${targets.get('before').text} 질문·요청 ${targets.get('before').questions.length}건 보기`}
                onClick={() => select('before')} />}
            </p>}
            {!shown.length ? <p className="lt-muted">조건에 맞는 발언이 없어요.</p>
              : <ol className="lt-list" aria-label="강연 전사 기록">{shown.map(item => <li key={item.key} className="lt-item">
                {item.type === 'block' ? <article className="lt-block">
                  <span className="lt-avatar" aria-hidden="true">강</span>
                  <div>
                    <p className="lt-block-head"><strong>강연자</strong><time dateTime={new Date(item.at).toISOString()}>
                      {elapsed(item.at, room.startedAt)} · {at(item.at)}</time></p>
                    {item.sentences.map(s => <p key={s.key} id={`lt-${s.key}`} className="lt-line" tabIndex={-1}>
                      <span className={['lt-sentence', s.questions.length && 'lt-q', s.low && 'lt-low',
                        selectedKey === s.key && 'lt-selected'].filter(Boolean).join(' ')}
                            title={s.low ? `이해 부족 체크(${elapsed(s.low.round.openedAt, room.startedAt)}) 직전 구간` : undefined}>
                        <Marked text={s.text} query={query} />
                      </span>
                      {s.questions.length > 0 && <Badge count={s.questions.length} selected={selectedKey === s.key}
                        label={`${elapsed(s.at, room.startedAt)} 발언의 질문·요청 ${s.questions.length}건 보기`}
                        onClick={() => select(s.key)} />}
                    </p>)}
                  </div>
                </article> : <div id={`lt-${item.key}`} tabIndex={-1}
                  className={`lt-marker-row${location?.key === item.key ? ' lt-focused-record' : ''}`}>
                  {item.type === 'chat' ? <ChatRow item={item} anchor={targets.get(item.anchorKey)} startedAt={room.startedAt}
                    onSelect={() => select(item.anchorKey, true)} /> : <Marker item={item} startedAt={room.startedAt} />}
                  {item.type === 'gap' && item.questions.length > 0 && <Badge count={item.questions.length}
                    selected={selectedKey === item.key} label={`누락 구간의 질문·요청 ${item.questions.length}건 보기`}
                    onClick={() => select(item.key)} />}
                </div>}
              </li>)}</ol>}
          </div>
          <div ref={panelRef} className="lt-panel-wrap">
            <Panel selected={selected} view={view} startedAt={room.startedAt}
                   onSelect={select} onClose={() => { setSelectedKey(null); setLocation(null) }} />
          </div>
        </div>
    </>
  </div>
}
