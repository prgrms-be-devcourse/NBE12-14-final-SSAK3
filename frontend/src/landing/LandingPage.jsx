import React, { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { Brand } from '../ui/Brand.jsx'
import { Icon } from '../ui/Icon.jsx'
import { FeatureSection } from './FeatureSection.jsx'
import { LandingDemo } from './LandingDemo.jsx'
import './landing.css'

const navigation = [
  { id: 'intro', label: '서비스 소개' },
  { id: 'features', label: '주요 기능' },
  { id: 'guide', label: '이용 방법' },
]

const signals = [
  { label: '청중 질문', message: '열린 질문의 예시를 하나 더 볼 수 있을까요?', icon: 'message' },
  { label: '이해도 체크', message: '청중 15명이 ‘이해됨’이라고 답했어요.', icon: 'chart' },
  { label: 'AI 강연 회고', message: '열린 질문을 만드는 방법에 질문이 모였어요.', icon: 'file' },
]

const guideSteps = [
  { title: '강연방을 열고', body: '강연자가 강연방을 만들고, 화면에 입장 QR 코드를 띄웁니다.' },
  { title: '청중과 대화하고', body: '청중은 휴대폰으로 입장해 질문을 보내고 이해도 체크에 답합니다.' },
  { title: '다음 강연을 준비하세요.', body: '강연이 끝나면 회고에서 반복된 질문과 그때의 발언을 함께 살펴봅니다.' },
]

function SignalPreview() {
  const [index, setIndex] = useState(0)
  const signal = signals[index]

  function changeSignal(direction) {
    setIndex(current => (current + direction + signals.length) % signals.length)
  }

  return <aside className="stage-signal" aria-label="현장 반응 예시">
    <div className="stage-signal-head">
      <span><i className="stage-status-dot" /> SIGNAL PREVIEW</span>
      <span className="stage-signal-pages">{String(index + 1).padStart(2, '0')} <b>/</b> 03</span>
    </div>
    <div className="stage-signal-body" aria-live="polite" aria-atomic="true">
      <div className="stage-signal-type"><Icon name={signal.icon} size={15} /> {signal.label}</div>
      <p key={index}>{signal.message}</p>
    </div>
    <div className="stage-signal-foot">
      <div className="stage-segments" aria-hidden="true">
        {signals.map((item, i) => <i key={item.label} className={i === index ? 'is-current' : ''} />)}
      </div>
      <div className="stage-signal-controls">
        <button type="button" aria-label="이전 반응 예시" onClick={() => changeSignal(-1)}><Icon name="chevron-right" size={15} /></button>
        <button type="button" aria-label="다음 반응 예시" onClick={() => changeSignal(1)}><Icon name="chevron-right" size={15} /></button>
      </div>
    </div>
  </aside>
}

function StudioNav() {
  const [active, setActive] = useState('intro')
  const [menuOpen, setMenuOpen] = useState(false)

  useEffect(() => {
    const sections = navigation.map(({ id }) => document.getElementById(id))
    function syncSection() {
      if (window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 2) {
        setActive('guide')
        return
      }
      const section = sections.filter(element => element.getBoundingClientRect().top <= window.innerHeight * .35).at(-1)
      setActive(section?.id ?? 'intro')
    }
    syncSection()
    window.addEventListener('scroll', syncSection, { passive: true })
    return () => window.removeEventListener('scroll', syncSection)
  }, [])

  return <header className="stage-header" onKeyDown={event => {
    if (menuOpen && event.key === 'Escape') {
      setMenuOpen(false)
      event.currentTarget.querySelector('.stage-menu-button').focus()
    }
  }}>
    <div className="stage-header-inner stage-wrap">
      <a className="stage-logo" href="#intro" aria-label="RE:ACT 처음으로" onClick={() => setMenuOpen(false)}><Brand /></a>
      <nav id="stage-navigation" className={'stage-nav' + (menuOpen ? ' is-open' : '')} aria-label="서비스 소개 메뉴">
        {navigation.map(link => <a key={link.id} href={'#' + link.id}
          onClick={() => setMenuOpen(false)} aria-current={active === link.id ? 'location' : undefined}>{link.label}</a>)}
      </nav>
      <div className="stage-header-actions">
        <Link className="stage-nav-join" to="/join"><Icon name="qr" size={15} /> 참여 코드 입력</Link>
        <button type="button" className="stage-menu-button" aria-label={menuOpen ? '메뉴 닫기' : '메뉴 열기'}
          aria-expanded={menuOpen} aria-controls="stage-navigation" onClick={() => setMenuOpen(open => !open)}>
          <Icon name={menuOpen ? 'x' : 'menu'} size={21} />
        </button>
      </div>
    </div>
  </header>
}

function SignalStrip() {
  const labels = ['Live Q&A', 'Audience Polling', 'Live Transcription', 'AI Recap']
  return <div className="stage-strip" aria-hidden="true">
    <div className="stage-strip-track">
      {[0, 1].map(group => <div className="stage-strip-group" key={group}>
        {labels.map(label => <span key={label}><i>✳</i>{label}</span>)}
      </div>)}
    </div>
  </div>
}

export default function LandingPage() {
  const [demo, setDemo] = useState(null)

  useEffect(() => {
    const previous = document.title
    document.title = 'RE:ACT | 강연을, 대화로 바꾸다.'
    if (window.location.hash) {
      document.getElementById(window.location.hash.slice(1))?.scrollIntoView()
    }
    return () => { document.title = previous }
  }, [])

  return <div className="studio-stage">
    <a className="stage-skip" href="#main-stage">본문으로 건너뛰기</a>
    <StudioNav />
    <main id="main-stage">
      <section id="intro" className="stage-hero" aria-labelledby="stage-title">
        <img className="stage-photo" src="/images/landing-stage.webp" alt="" fetchpriority="high" width="2020" height="778" />
        <div className="stage-hero-inner stage-wrap">
          <div className="stage-hero-copy">
            <div className="stage-overline"><span className="stage-wave" aria-hidden="true"><i /><i /><i /><i /><i /></span> LIVE AUDIENCE PLATFORM</div>
            <h1 id="stage-title">강연을,<br /><em>대화로 바꾸다.</em></h1>
            <p>청중의 질문과 반응이 강연에 닿는 순간.<br />실시간 소통부터 AI 회고까지, RE:ACT에서.</p>
            <div className="stage-hero-actions">
              <Link className="stage-primary" to="/studio">강연자 스튜디오 <Icon name="arrow-right" size={17} /></Link>
              <Link className="stage-secondary" to="/join">청중으로 참여하기 <Icon name="qr" size={15} /></Link>
            </div>
          </div>
          <SignalPreview />
        </div>
      </section>
      <SignalStrip />
      <FeatureSection onDemo={setDemo} />
      <section id="guide" className="stage-guide" aria-labelledby="stage-guide-title">
        <div className="stage-wrap">
          <div className="stage-guide-heading"><h2 id="stage-guide-title">강연 한 번의 흐름</h2><Icon name="radio" size={34} /></div>
          <ol className="stage-steps">
            {guideSteps.map((step, i) => <li key={step.title}>
              <span className="stage-step-index">0{i + 1}</span><h3>{step.title}</h3><p>{step.body}</p>
            </li>)}
          </ol>
          <Link className="stage-primary" to="/studio">스튜디오에서 시작하기 <Icon name="arrow-right" size={18} /></Link>
        </div>
      </section>
    </main>
    <footer className="stage-footer"><div className="stage-wrap">
      <a href="#intro" className="stage-logo" aria-label="RE:ACT 처음으로"><Brand /></a>
      <span>실시간 강연 소통 플랫폼</span>
      <a href="#intro" className="stage-back">맨 위로 ↑</a>
    </div></footer>
    {demo && <LandingDemo initialFeature={demo} onClose={() => setDemo(null)} />}
  </div>
}
