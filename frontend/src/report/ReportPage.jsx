import React from 'react'
import { Link } from 'react-router-dom'
import { Brand } from '../ui/Brand.jsx'
import { Icon } from '../ui/Icon.jsx'
import { ClockTime } from './ReportOriginal.jsx'
import { ReportView, elapsed } from './ReportView.jsx'
import { useReport } from './useReport.js'
import './report.css'

const messages = {
  LOADING: ['보고서를 확인하고 있습니다', '잠시만 기다려 주세요.'],
  LIVE: ['강연이 진행 중입니다', '강연 종료 후 보고서를 생성할 수 있습니다.'],
  NOT_READY: ['강연 기록을 정리하고 있습니다', '발언 저장·투표 집계·청중 분석이 정리되면 생성할 수 있습니다.'],
  NOT_CREATED: ['강연을 돌아볼 준비가 됐어요', '수집된 질문과 반응을 바탕으로 회고 보고서를 생성해 보세요.'],
  PENDING: ['보고서 생성 대기 중', '요청이 접수되었습니다. 화면을 보고 있는 동안 5초마다 상태를 확인합니다.'],
  PROCESSING: ['보고서를 생성하고 있습니다', '질문과 반응의 근거를 연결하고 있습니다. 완료되면 결과를 보여드립니다.'],
  FAILED: ['보고서 생성에 실패했습니다.', '자동 재생성은 하지 않습니다. 기존 발언과 청중 기록은 유지됩니다.'],
  ACCESS_DENIED: ['보고서를 열 수 없습니다', '로그인 상태와 강연방 접근 권한을 확인해 주세요.'],
}
// 브라우저 인쇄로 PDF 를 만든다. 접힌 근거·시간대 기록도 PDF 에 담기도록 인쇄 동안만 모두 펼친다.
export function printReport() {
  const closed = [...document.querySelectorAll('.report-page details:not([open])')]
  closed.forEach(node => { node.open = true })
  const restore = () => {
    closed.forEach(node => { node.open = false })
    window.removeEventListener('afterprint', restore)
  }
  window.addEventListener('afterprint', restore)
  window.print()
}

const lessonDate = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit' })

function LessonHeader({ room, backTo, previewControls }) {
  const start = Date.parse(room.startedAt), end = Date.parse(room.endedAt)
  const startDate = Number.isFinite(start) ? lessonDate.format(start) : ''
  const endDate = Number.isFinite(end) ? lessonDate.format(end) : ''
  return <>
    <nav className="review-topbar" aria-label="서비스">
      <Link className="review-wordmark" to="/" aria-label="RE:ACT 홈"><Brand /></Link>
      <div className="review-crumb"><Link to="/host/rooms/history">강연 기록</Link><span aria-hidden="true">/</span><span aria-current="page">보고서</span></div>
      {backTo && <Link className="review-back" to={backTo} aria-label="강연방으로 돌아가기">
        <Icon name="arrow-right" size={14} /><span>강연방<span className="review-back-detail">으로 돌아가기</span></span>
      </Link>}
      {previewControls}
    </nav>
    <header className="report-header review-mast">
      <span className="review-status">{previewControls ? '예시 강연' : '보고서 완료'}</span>
      <h1>{room.title}</h1>
      {startDate && <p className="review-date" title="한국 시간"><Icon name="calendar" size={15}/>
        <span>{startDate} · <ClockTime value={room.startedAt} minute/>
          {endDate && <>–{endDate !== startDate && endDate + ' '}<ClockTime value={room.endedAt} minute/></>}</span>
      </p>}
    </header>
  </>
}

export function ReportLayout({ room, completed, backTo, lessonSheet, previewControls, children }) {
  if (lessonSheet) return <main className="report-page report-lesson-page" id="report-top">
    <LessonHeader room={room} backTo={backTo} previewControls={previewControls}/>
    {children}
    <footer className="report-footer"><a href="#report-top">맨 위로 <Icon name="arrow-right" size={15} /></a></footer>
  </main>
  const actualDate = room?.startedAt && Number.isFinite(Date.parse(room.startedAt))
    ? new Date(room.startedAt).toLocaleString('ko-KR', { timeZone: 'Asia/Seoul', dateStyle: 'long', timeStyle: 'short' }) : null
  return <main className="report-page" id="report-top">
    <nav className="report-brand" aria-label="서비스">
      <Link className="report-home" to="/" aria-label="RE:ACT 홈"><Brand /></Link>
      <div className="report-brand-actions">
        {backTo && <Link className="report-back" to={backTo}><Icon name="arrow-right" size={16} />강연방으로 돌아가기</Link>}
        {completed && <button type="button" className="report-print" onClick={printReport}
                              title="인쇄 창에서 대상을 ‘PDF로 저장’으로 고르세요.">
          <Icon name="download" size={16} />PDF로 저장</button>}
      </div>
    </nav>
    <header className="report-header">
      {room ? <>
        <div className="report-cover-label"><Icon name="file" size={17} />강연 회고 보고서
          {completed && <span className="report-status-pill"><Icon name="check" size={13} />보고서 완료</span>}
        </div>
        <h1>{room.title}</h1>
        <div className="report-cover-meta">
          {actualDate && <span><Icon name="calendar" size={16} /><time dateTime={room.startedAt}>{actualDate} (한국 시간)</time></span>}
          {room.endedAt && <span><Icon name="clock" size={16} />강연 시간 {elapsed(room.endedAt, room.startedAt)}</span>}
        </div>
      </> : <h1>강연 회고 보고서</h1>}
    </header>
    {children}
    {completed && <footer className="report-footer"><a href="#report-top">맨 위로 <Icon name="arrow-right" size={15} /></a></footer>}
  </main>
}

export function ReportPage({ source, room, previewControls }) {
  const state = useReport(source)
  const message = messages[state.status] || ['보고서 상태를 확인할 수 없습니다', '상태를 다시 확인해 주세요.']
  return <ReportLayout room={room} completed={state.status === 'COMPLETED'} lessonSheet={state.content?.review && state.lessonSheet} previewControls={previewControls}>
    {state.error && <div className="report-error" role="alert"><p>{state.error}</p><button onClick={state.check} disabled={state.busy}>상태 확인</button></div>}
    {state.status === 'COMPLETED' && state.content ? <ReportView content={state.content} room={room} lessonSheet={state.lessonSheet} /> :
      <section className="report-state" aria-live="polite" aria-busy={state.busy}>
        <span className="report-state-symbol"><Icon name={state.status === 'FAILED' || state.error ? 'file' : 'clock'} size={26} /></span>
        <h2>{state.error ? '상태 확인이 필요합니다' : message[0]}</h2>
        {!state.error && <p>{message[1]}</p>}
        {!state.error && ['NOT_CREATED', 'LIVE', 'NOT_READY'].includes(state.status) && <button onClick={state.create} disabled={state.busy || state.status !== 'NOT_CREATED'}>보고서 생성</button>}
        {!state.error && state.status === 'NOT_READY' && <button className="report-secondary" onClick={state.check} disabled={state.busy}>상태 확인</button>}
      </section>}
  </ReportLayout>
}
