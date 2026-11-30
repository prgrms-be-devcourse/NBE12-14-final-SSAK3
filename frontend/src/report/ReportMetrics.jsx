import React from 'react'
import { Icon } from '../ui/Icon.jsx'
import { categoryNames, duration, reportMetrics } from './reportMetrics.js'

function offset(value, start) {
  const seconds = Math.floor((Date.parse(value) - Date.parse(start)) / 1000)
  if (!Number.isFinite(seconds) || seconds < 0) return '시각 확인 필요'
  return `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`
}
const percent = value => value === null || value === undefined ? '—' : `${value}%`

function Tile({ icon, label, value, detail }) {
  return <div className="report-metric">
    <span className="report-metric-label"><Icon name={icon} size={15} />{label}</span>
    <strong>{value}</strong>
    {detail && <span className="report-metric-detail">{detail}</span>}
  </div>
}

export function ReportMetrics({ content, room }) {
  const m = reportMetrics(content, room)
  const categories = Object.entries(categoryNames).filter(([key]) => m.opinions.categories[key])
  return <section className="report-metrics" aria-labelledby="report-metrics-title">
    <div className="report-section-heading">
      <h2 id="report-metrics-title" tabIndex={-1}>강연 수치</h2>
      <span className="report-tag">실제 기록 · 저장된 집계</span>
    </div>
    <div className="report-metric-grid">
      <Tile icon="clock" label="강연 시간" value={duration(m.durationMs)} />
      <Tile icon="mic" label="발언 기록" value={`${m.speech.segments}건`}
            detail={m.speech.gaps ? `음성 인식 누락 ${m.speech.gaps}구간 · ${duration(m.speech.gapMs)}` : '누락 구간 없음'} />
      <Tile icon="message" label="청중 채팅" value={`${m.chats}건`}
            detail={m.opinions.topics ? `AI 의견 주제 ${m.opinions.topics}개` : 'AI 의견 주제 없음'} />
      <Tile icon="activity" label="이해도 체크" value={`${m.checks.count}회`}
            detail={m.checks.count ? `평균 응답률 ${percent(m.checks.averageResponseRate)} · 이해 부족 ${m.checks.lowCount}회` : '연 체크 없음'} />
      <Tile icon="chart" label="일반 투표" value={`${m.polls.count}회`}
            detail={m.polls.count ? `평균 응답률 ${percent(m.polls.averageResponseRate)}` : '연 투표 없음'} />
    </div>
    <div className="report-metric-columns">
      <section aria-label="이해도 체크별 이해됨 비율">
        <h3>이해도 체크별 ‘이해됨’ 비율 <small>응답자 기준</small></h3>
        {m.checks.rounds.length ? <ol className="report-metric-bars">{m.checks.rounds.map((r, i) => <li key={r.pollId}>
          <span>{i + 1}회차 · {offset(r.openedAt, room.startedAt)}</span>
          <span className="report-metric-track" aria-hidden="true">
            <span className={r.low ? 'report-metric-fill report-metric-low' : 'report-metric-fill'} style={{ width: `${r.understoodRate ?? 0}%` }} />
          </span>
          <strong>{percent(r.understoodRate)}{r.low && <em> 이해 부족</em>}</strong>
        </li>)}</ol> : <p className="report-muted">이 강연에서는 이해도 체크를 열지 않았습니다. 체크가 없던 구간의 이해도는 알 수 없습니다.</p>}
      </section>
      <section aria-label="반응이 많았던 시간대">
        <h3>채팅이 많았던 시간대</h3>
        {m.busiest.length ? <ol className="report-metric-list">{m.busiest.map(row => <li key={row.startAt}>
          <span>{offset(row.startAt, room.startedAt)}–{offset(row.endAt, room.startedAt)}</span><strong>{row.count}건</strong>
        </li>)}</ol> : <p className="report-muted">청중 채팅이 없었습니다.</p>}
        {categories.length > 0 && <>
          <h3>AI 의견 주제 유형 <small>AI 분류</small></h3>
          <ul className="report-metric-chips">{categories.map(([key, name]) =>
              <li key={key}>{name} <strong>{m.opinions.categories[key]}</strong></li>)}</ul>
        </>}
        {m.opinions.failedAnalyses > 0 && <p className="report-muted">청중 의견 AI 분석 실패 {m.opinions.failedAnalyses}구간은 주제 수에서 빠져 있습니다.</p>}
      </section>
    </div>
  </section>
}
