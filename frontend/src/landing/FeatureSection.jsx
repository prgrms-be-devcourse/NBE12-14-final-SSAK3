import React from 'react'
import { Icon } from '../ui/Icon.jsx'
import './landing-features.css'

function QuestionArt() {
  return <span className="lf-art lf-art-question" aria-hidden="true">
    <span className="lf-question-bubble">
      <span className="lf-question-mark">?</span>
      <span className="lf-question-lines"><i /><i /></span>
    </span>
    <span className="lf-reply-bubble"><i /><i /><i /></span>
    <span className="lf-question-accent"><i /><i /><i /></span>
  </span>
}

function PollArt() {
  return <span className="lf-art lf-art-poll" aria-hidden="true">
    <span className="lf-chart-grid" />
    <span className="lf-chart">
      <i className="lf-bar lf-bar-first" />
      <i className="lf-bar lf-bar-second" />
      <i className="lf-bar lf-bar-third" />
    </span>
  </span>
}

function ReportArt() {
  return <span className="lf-art lf-art-report" aria-hidden="true">
    <span className="lf-paper lf-back-sheet" />
    <span className="lf-paper lf-front-sheet">
      <span className="lf-paper-emblem">✳</span>
      <span className="lf-paper-line lf-paper-title" />
      <span className="lf-paper-line lf-paper-text" />
      <span className="lf-paper-chart"><i /><i /><i /><i /><i /></span>
    </span>
    <span className="lf-report-spark" />
    <span className="lf-report-spark lf-report-spark-small" />
  </span>
}

const features = [
  { demo: 'question', title: '실시간 질문', description: '청중이 남긴 질문을 강연 중에 바로 확인하세요.', Art: QuestionArt },
  { demo: 'poll', title: '이해도 체크', description: '세 가지 응답으로 지금 설명이 어땠는지 확인하세요.', Art: PollArt },
  { demo: 'report', title: 'AI 강연 회고', description: '발언과 반복 질문을 되짚고 다음 강연을 준비하세요.', Art: ReportArt },
]

export function FeatureSection({ onDemo }) {
  return <section className="lf-section" id="features" aria-labelledby="lf-heading">
    <div className="lf-inner">
      <div className="lf-heading-row">
        <h2 id="lf-heading">강연의 흐름을 바꾸는 도구들</h2>
        <button className="lf-try-demo" type="button" onClick={() => onDemo('question')}>데모 체험하기 <Icon name="arrow-up-right" size={15} /></button>
      </div>
      <div className="lf-cards">
        {features.map(({ demo, title, description, Art }) =>
          <article className="lf-card" key={demo}>
            <Art />
            <div className="lf-card-copy">
              <h3>
                <button type="button" className="lf-card-trigger" onClick={() => onDemo(demo)}>
                  {title}<span className="lf-visually-hidden"> 체험하기</span>
                </button>
              </h3>
              <p>{description}</p>
              <span className="lf-card-arrow" aria-hidden="true"><Icon name="arrow-up-right" size={19} /></span>
            </div>
          </article>
        )}
      </div>
    </div>
  </section>
}

