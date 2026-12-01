import React, { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { request } from '../stt/api.js'
import { JoinCodeForm } from '../auth/JoinCodeForm.jsx'
import { Brand } from '../ui/Brand.jsx'
import { Icon } from '../ui/Icon.jsx'
import '../auth/auth.css'
import './landing.css'

const problems = [
  ['질문할 타이밍을 놓쳐요', '흐름을 끊기 부담스러워 궁금한 점을 그냥 넘기게 됩니다.'],
  ['채팅에 질문이 묻혀요', '메시지가 쌓이면 정말 중요한 질문을 찾기 어렵습니다.'],
  ['끝나면 기억이 흐려져요', '어느 설명에서 나온 질문이었는지 강연 후에는 떠올리기 어렵습니다.'],
]

const steps = [
  ['mic', '강연방 열기', '강연방을 만들고 QR 코드나 참여 코드를 화면에 띄웁니다. 발언은 STT 로 기록됩니다.'],
  ['message', '청중 반응 모으기', '청중은 가입 없이 입장해 질문을 남기고, 이해도 체크에 이해됨·헷갈림·모르겠음으로 답합니다.'],
  ['file', '회고 보고서 받기', '강연이 끝나면 AI 가 비슷한 의견을 주제별로 묶어 다음 강연에서 보완할 부분을 정리합니다.'],
]

const features = [
  ['activity', '실시간 대시보드', '새 질문과 시간대별 이해 상태를 한 화면에서 확인하고 바로 보충 설명할 수 있어요.'],
  ['chart', '투표와 이해도 체크', '원하는 순간에 이해도 체크나 투표를 열고 결과를 실시간으로 봅니다.'],
  ['radio', '발언 기록', '강연자의 발언을 STT 로 기록해 질문이 나온 맥락과 함께 돌아볼 수 있어요.'],
  ['file', 'AI 회고 보고서', '청중 의견을 주제별로 묶어 요약하고, 실제 기록과 AI 요약을 구분해 보여 줍니다.'],
]

const reportQuestions = [
  '청중이 무엇을 더 알고 싶어 했나요?',
  '어느 대목에서 보충 설명이 필요했나요?',
  '다음 강연에서는 무엇을 하면 좋을까요?',
]

const faqs = [
  ['청중도 회원가입을 해야 하나요?', '아니요. 청중은 QR 코드를 스캔하거나 참여 코드를 입력하면 바로 입장할 수 있습니다. 회원가입은 강연방을 여는 강연자만 하면 됩니다.'],
  ['한 강연에 몇 명까지 참여할 수 있나요?', '현재는 강연방 하나에 청중 50명까지, 강연 시간은 최대 180분까지 운영합니다.'],
  ['강연이 끝나면 어떻게 되나요?', '종료된 강연방은 새 채팅과 투표 응답을 받지 않습니다. 강연자는 발언 기록, 채팅, 이해도 집계와 AI 회고 보고서를 다시 볼 수 있습니다.'],
  ['AI 가 내용을 지어내지는 않나요?', '보고서는 AI 요약과 실제 기록(발언 기록·채팅·집계)을 구분해 보여 줍니다. 발언 기록이 없는 구간은 채워 넣지 않습니다.'],
]

export function LandingPage() {
  // 로그인 여부는 헤더 버튼만 바꾼다. 확인 전이나 실패해도 메인화면은 그대로 보여 준다.
  const [signedIn, setSignedIn] = useState(false)

  useEffect(() => {
    let active = true
    request('/auth/me')
        .then(() => { if (active) setSignedIn(true) })
        .catch(() => {})
    return () => { active = false }
  }, [])

  const start = signedIn ? '/host/rooms' : '/signup'

  return <div className="auth-app landing-app">
    <header className="studio-header"><div className="studio-header-inner">
      <Link to="/" className="studio-logo" aria-label="RE:ACT 홈"><Brand /></Link>
      <span className="studio-descriptor">라이브 강연 스튜디오</span>
      <nav className="landing-nav" aria-label="계정">
        {signedIn
            ? <Link className="landing-button landing-button-primary" to="/host/rooms">내 강연방<Icon name="arrow-right" size={16} /></Link>
            : <>
              <Link className="landing-button landing-button-ghost" to="/login">로그인</Link>
              <Link className="landing-button landing-button-primary" to="/signup">시작하기</Link>
            </>}
      </nav>
    </div></header>

    <main className="landing-main">
      <section className="landing-hero" aria-labelledby="landing-title">
        <div className="landing-hero-copy">
          <div className="studio-eyebrow"><Icon name="radio" size={17} /> LIVE LECTURE STUDIO</div>
          <h1 id="landing-title">청중의 반응이<br /><em>강연을 바꿉니다.</em></h1>
          <p>질문과 이해도를 실시간으로 모으고, 강연이 끝나면 AI 회고 보고서로 다음 강연을 준비하세요.</p>
          <div className="landing-actions">
            <Link className="landing-button landing-button-lime" to={start}>강연 시작하기<Icon name="arrow-right" size={18} /></Link>
            <a className="landing-button landing-button-outline" href="#landing-how">어떻게 쓰나요?</a>
          </div>
        </div>
        <aside className="landing-join" aria-labelledby="landing-join-title">
          <h2 id="landing-join-title"><Icon name="users" size={20} />청중으로 참여하기</h2>
          <p>강연자가 공유한 참여 코드를 입력하세요. 가입은 필요 없어요.</p>
          <JoinCodeForm heading={false} />
        </aside>
      </section>

      <section className="landing-section" aria-labelledby="landing-problem">
        <div className="landing-section-head">
          <span className="landing-kicker">WHY RE:ACT</span>
          <h2 id="landing-problem">강연장에서 이런 일, 자주 있지 않나요?</h2>
        </div>
        <ul className="landing-problems">
          {problems.map(([title, text], index) => <li key={title}>
            <span className="landing-index">0{index + 1}</span>
            <h3>{title}</h3>
            <p>{text}</p>
          </li>)}
        </ul>
      </section>

      <section className="landing-section" id="landing-how" aria-labelledby="landing-how-title">
        <div className="landing-section-head">
          <span className="landing-kicker">HOW IT WORKS</span>
          <h2 id="landing-how-title">세 단계면 충분합니다</h2>
        </div>
        <ol className="landing-steps">
          {steps.map(([icon, title, text], index) => <li key={title}>
            <span className="studio-feature-icon"><Icon name={icon} size={23} /></span>
            <span className="landing-step-number">STEP {index + 1}</span>
            <h3>{title}</h3>
            <p>{text}</p>
          </li>)}
        </ol>
      </section>

      <section className="landing-section" aria-labelledby="landing-features">
        <div className="landing-section-head">
          <span className="landing-kicker">FEATURES</span>
          <h2 id="landing-features">강연자는 강연에만 집중하세요</h2>
        </div>
        <div className="landing-feature-grid">
          <ul className="landing-features">
            {features.map(([icon, title, text]) => <li key={title}>
              <span className="studio-feature-icon"><Icon name={icon} size={21} /></span>
              <div><h3>{title}</h3><p>{text}</p></div>
            </li>)}
          </ul>
          <figure className="landing-report" aria-label="회고 보고서 첫 장 구성">
            <div className="landing-report-head"><Icon name="file" size={18} />강연 회고 보고서</div>
            <ol>
              {reportQuestions.map(question => <li key={question}><Icon name="check" size={16} />{question}</li>)}
            </ol>
            <figcaption>
              <span className="landing-tag landing-tag-ai">AI 요약</span>
              <span className="landing-tag">실제 기록</span>
              AI 가 정리한 내용과 실제 발언·채팅·집계를 구분해 보여 줍니다.
            </figcaption>
          </figure>
        </div>
      </section>

      <section className="landing-section" aria-labelledby="landing-faq">
        <div className="landing-section-head">
          <span className="landing-kicker">FAQ</span>
          <h2 id="landing-faq">자주 묻는 질문</h2>
        </div>
        <div className="landing-faqs">
          {faqs.map(([question, answer]) => <details key={question}>
            <summary>{question}<Icon name="chevron-right" size={18} /></summary>
            <p>{answer}</p>
          </details>)}
        </div>
      </section>

      <section className="landing-cta" aria-labelledby="landing-cta-title">
        <h2 id="landing-cta-title">다음 강연, 청중의 목소리와 함께 시작하세요.</h2>
        <Link className="landing-button landing-button-lime" to={start}>{signedIn ? '내 강연방으로' : '강연 시작하기'}<Icon name="arrow-right" size={18} /></Link>
      </section>
    </main>

    <footer className="studio-footer"><span>RE:ACT</span><span>실시간 강연 스튜디오</span></footer>
  </div>
}
