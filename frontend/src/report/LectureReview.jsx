import React, { useState } from 'react'
import { Icon } from '../ui/Icon.jsx'
import { ClockTime } from './ReportOriginal.jsx'
import './lectureReview.css'
import '../poll/understandingRounds.css'

const checkChoices = { UNDERSTOOD: '이해됨', CONFUSED: '헷갈림', NOT_UNDERSTOOD: '모르겠음' }
const reportTabs = [['review', '강연 회고'], ['sheet', '수업 보고서 (PDF 미리보기)']]
const sources = (type, ids) => ids.map(id => ({ type, id }))
const percent = (count, total) => total > 0 ? `${Math.round(count * 1000 / total) / 10}%` : '—'

function PollDistribution({ poll, title, round }) {
  const { counts, options, respondedParticipants: responses, totalParticipants: total } = poll
  const choices = poll.type === 'UNDERSTANDING'
    ? Object.entries(checkChoices).map(([status, label]) => ({
      label, color: `understanding-rounds-${status.toLowerCase()}`,
      count: counts?.[status] ?? options?.find(o => o.understandingStatus === status)?.count ?? 0,
    }))
    : options?.map(o => ({ label: o.content, count: o.count, id: o.optionId }))
      ?? Object.entries(counts || {}).map(([label, count]) => ({ label, count }))
  return <div className="review-poll">
    <div className="review-measure-heading"><h4>{title}{round && ` · ${round}회차`}</h4><ClockTime value={poll.openedAt} minute /></div>
    <p className="review-caption">{poll.question}</p>
    <p className="review-response-rate">{responses === 0 ? '응답 없음 · ' : ''}응답 {responses}/{total}명 ({percent(responses, total)}) · 미응답 {poll.unrespondedParticipants}명</p>
    {responses > 0 && <div className="review-stack" aria-hidden="true">{choices.map(({ label, count, id, color }, i) => count > 0 &&
      <i key={id ?? label} style={{ flexGrow: count }} className={color ?? `review-color-${i % 4}`}/>)}</div>}
    <ul className="review-options" aria-label="응답자 기준 선택지 분포">{choices.map(({ label, count, id, color }, i) =>
      <li key={id ?? label}><span><i aria-hidden="true" className={`review-dot ${color ?? `review-color-${i % 4}`}`}/>{label}</span>
        <strong>{count}명 · {percent(count, responses)}</strong></li>)}</ul>
  </div>
}

function Responses({ polls }) {
  return <aside className="review-responses" aria-label="투표·이해도 기록">
    <h3 className="review-rail-title"><span className="review-heading-icon"><Icon name="chart" size={18}/></span>투표·이해도 기록</h3>
    {[['GENERAL', '일반 투표'], ['UNDERSTANDING', '이해도 체크']].map(([type, title]) => {
      const items = polls.filter(poll => poll.type === type)
      return <section key={type} className="review-poll-group" aria-label={title}>
        {items.length ? <><PollDistribution poll={items[0]} title={title} round={items.length > 1 ? 1 : null}/>
          {items.length > 1 && <details className="review-more-rounds"><summary>다른 회차 {items.length - 1}개 보기</summary>
            {items.slice(1).map((poll, i) => <PollDistribution key={poll.pollId} poll={poll} title={title} round={i + 2}/>)}
          </details>}</>
          : <><h4>{title}</h4><p className="report-muted">미실시</p></>}
      </section>
    })}
    {polls.length > 0 && <details className="review-measure-help"><summary>집계 기준</summary>
      <p>응답률은 회차 마감 시 입장 인원 기준, 선택지 비율은 해당 회차 응답자 기준입니다.</p>
    </details>}
  </aside>
}

function SectionHeading({ title, icon, draft = true }) {
  return <header className="review-heading"><span className="review-heading-icon"><Icon name={icon} size={18}/></span>
    <h2>{title}</h2>{draft && <span className="review-draft">AI 초안</span>}</header>
}

function ReviewBody({ content, recordIndex, evidence, onLocate, transcript }) {
  const { summary, repeatedQuestions, evaluation } = content.review
  const rows = Array.from(recordIndex.values(), matches => matches[0].record)
  const polls = rows.filter(row => row.type === 'POLL_RESULT').map(row => row.data)
  const hasSpeech = rows.some(row => row.type === 'STT_SEGMENT')
  const hasReactions = rows.some(row => row.type === 'CHAT_MESSAGE') || polls.some(poll => poll.respondedParticipants > 0)
  const failedAnalysis = content.followUp?.status === 'UNAVAILABLE'
  const emptyQuestions = failedAnalysis ? '반복 질문을 확인할 수 없습니다.'
    : hasReactions ? '두 번 이상 나온 질문이 없습니다.' : '확인할 청중 반응이 없습니다.'
  return <>
    {content.dataLimitations?.length > 0 && <details className="report-global-limit">
      <summary>기록 범위와 한계 <span>{content.dataLimitations.length}건</span></summary>
      <ul>{content.dataLimitations.map((line, i) => <li key={i}>{line}</li>)}</ul>
    </details>}
    <div className="review-columns"><div className="review-narrative">
      <section className="review-section">
        <SectionHeading title="강연 내용 요약" icon="file"/>
        {summary.length ? summary.map((item, i) => <div key={i} className="review-entry"><p>{item.text}</p>
          {evidence(sources('STT_SEGMENT', item.segmentIds), '강연자 발언 보기')}</div>)
          : <p className="report-muted">{hasSpeech ? '강연 요약을 확인할 수 없습니다.' : '강연 시간대에서 확인할 강연자 발언이 없습니다.'}</p>}
      </section>
      <section className="review-section">
        <SectionHeading title="반복 질문과 강연 보완점" icon="message" draft={false}/>
        {repeatedQuestions.length ? repeatedQuestions.map((group, i) => {
          const answer = group.answerSegmentIds[0]
          const at = recordIndex.get(`STT_SEGMENT:${answer}`)?.[0]?.record.time
          const firstQuestionId = group.requestIds.find(id => recordIndex.has(`CHAT_MESSAGE:${id}`))
          return <article className="review-entry review-question" key={i}><h3>{group.title}</h3>
            <div className="review-answer-tools">
              <p className="report-muted">질문한 수강생 {group.participantCount}명 · 관련 질문 {group.requestIds.length}건</p>
              {group.answerSegmentIds.length > 0 ? evidence(sources('STT_SEGMENT', group.answerSegmentIds),
                <>{at && <><ClockTime value={at} minute/> </>}답변 발언 보기</>) : <span className="report-muted">답변 확인 필요</span>}
            </div>
            <p className="review-suggestion"><strong>AI 보완 제안</strong>{group.suggestion}</p>
            <div className="review-question-tools">
              {evidence(sources('CHAT_MESSAGE', group.requestIds), '질문 원문 보기')}
              {firstQuestionId != null && <button type="button" className="review-locate"
                onClick={() => onLocate('CHAT_MESSAGE', firstQuestionId)}>전사에서 질문 보기 <Icon name="arrow-right" size={12}/></button>}
            </div>
          </article>
        }) : <p className="report-muted">{emptyQuestions}</p>}
      </section>
      <section className="review-section">
        <SectionHeading title="수업 평가" icon="activity"/>
        {!hasReactions && <p className="report-muted">확인할 청중 반응이 없습니다.</p>}
        {hasReactions && <dl className="review-assessment">{[['understood', '이해한 부분'], ['difficult', '어려워한 부분']].map(([key, title]) =>
          <React.Fragment key={key}><dt>{title}</dt><dd>
            {evaluation[key].length ? evaluation[key].map((item, i) => <div key={i}><p>{item.text}</p>
              {evidence(item.evidence, '평가 근거 보기')}</div>)
              : <p className="report-muted">이 항목을 판단할 반응 근거가 부족합니다.</p>}
          </dd></React.Fragment>)}</dl>}
      </section>
    </div><Responses polls={polls}/></div>
    {transcript}
  </>
}

function BasicFacts({ lines }) {
  return <div className="review-facts">{lines.map((line, i) => {
    const separator = line.indexOf(' · ')
    if (separator < 0) return <p key={i}>{line}</p>
    return <p className="review-fact" key={i}>
      <span>{line.slice(0, separator)}<span className="review-fact-divider"> · </span></span>
      <span>{line.slice(separator + 3)}</span>
    </p>
  })}</div>
}

function LessonSheet({ sheet }) {
  return <div className="review-sheet-desk">
    <div className="review-sheet-actions"><button type="button" className="report-print" onClick={() => window.print()}>
      <Icon name="download" size={16}/>PDF로 저장</button></div>
    <article className="review-sheet"><header><p className="review-paper-brand">RE:ACT</p><h2>수업 보고서</h2>
      <p className="review-sheet-source">수업 기록을 바탕으로 AI가 작성한 초안</p></header>
      {sheet.sections.map(section => <section key={section.title}><h3>{section.title}</h3>
        {section.title === '기본 정보' ? <BasicFacts lines={section.lines}/> :
          <div>{section.lines.map((line, i) => <p key={i}>{line}</p>)}</div>}
      </section>)}
      {sheet.recordNote && <aside className="review-record-note" aria-label="기록 참고">
        <strong>기록 참고</strong><p>{sheet.recordNote}</p>
      </aside>}
    </article>
  </div>
}

export function LectureReview({ lessonSheet, ...props }) {
  const [tab, setTab] = useState('review')
  function handleKey(event) {
    const keys = { ArrowRight: tab === 'review' ? 'sheet' : 'review', ArrowLeft: tab === 'review' ? 'sheet' : 'review',
      Home: 'review', End: 'sheet' }
    const next = keys[event.key]
    if (!next) return
    event.preventDefault()
    setTab(next)
    document.getElementById(`report-tab-${next}`)?.focus()
  }
  return <>
    <div className="review-tabs" role="tablist" aria-label="보고서 보기" onKeyDown={handleKey}>
      {reportTabs.map(([id, label]) => <button key={id} type="button" role="tab" id={`report-tab-${id}`}
        aria-controls={`report-panel-${id}`} aria-selected={tab === id} tabIndex={tab === id ? 0 : -1}
        onClick={() => setTab(id)}><Icon name={id === 'review' ? 'history' : 'file'} size={16}/>{label}</button>)}
    </div>
    <div id="report-panel-review" role="tabpanel" aria-labelledby="report-tab-review" tabIndex={0} hidden={tab !== 'review'}>
      <ReviewBody {...props}/>
    </div>
    <div id="report-panel-sheet" role="tabpanel" aria-labelledby="report-tab-sheet" tabIndex={0} hidden={tab !== 'sheet'}>
      <LessonSheet sheet={lessonSheet}/>
    </div>
  </>
}
