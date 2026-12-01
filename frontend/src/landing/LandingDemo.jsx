import React, { useEffect, useId, useRef, useState } from 'react'
import { Icon } from '../ui/Icon.jsx'
import './landing-demo.css'

const features = [
  { key: 'question', label: '익명 질문', icon: 'message' },
  { key: 'poll', label: '이해도 체크', icon: 'chart' },
  { key: 'report', label: '회고 보고서', icon: 'file' },
]

const sampleQuestions = [
  '열린 질문을 만들 때 어떤 단어로 시작하면 좋을까요?',
  '닫힌 질문을 열린 질문으로 바꾼 예시를 보고 싶어요.',
]
const sampleVotes = [
  { label: '이해됨', count: 15 },
  { label: '헷갈림', count: 6 },
  { label: '모르겠음', count: 2 },
]
const participantCount = 24
const sampleVoteCount = sampleVotes.reduce((total, option) => total + option.count, 0)

export function LandingDemo({ initialFeature = 'question', onClose }) {
  const [feature, setFeature] = useState(() =>
    features.some(item => item.key === initialFeature) ? initialFeature : 'question')
  const [questions, setQuestions] = useState([])
  const [draft, setDraft] = useState('')
  const [vote, setVote] = useState(null)
  const dialog = useRef(null)
  const tabRefs = useRef([])
  const lastQuestion = useRef(null)
  const id = useId()
  const voteCount = sampleVoteCount + (vote === null ? 0 : 1)

  useEffect(() => {
    const element = dialog.current
    element.showModal()
    return () => element.close()
  }, [])

  useEffect(() => {
    if (questions.length) lastQuestion.current?.scrollIntoView({ block: 'nearest' })
  }, [questions])

  function close() {
    dialog.current.close()
    onClose()
  }

  function switchTab(event, index) {
    const last = features.length - 1
    const next = {
      ArrowRight: index === last ? 0 : index + 1,
      ArrowLeft: index === 0 ? last : index - 1,
      Home: 0,
      End: last,
    }[event.key]
    if (next === undefined) return
    event.preventDefault()
    setFeature(features[next].key)
    tabRefs.current[next].focus()
  }

  function sendQuestion(event) {
    event.preventDefault()
    const question = draft.trim()
    if (!question) return
    setQuestions(previous => [...previous, question])
    setDraft('')
    event.currentTarget.elements.question.focus()
  }

  return <dialog ref={dialog} className="landing-demo" aria-labelledby={id + '-title'}
    onCancel={event => { event.preventDefault(); close() }}
    onClick={event => { if (event.target === event.currentTarget) close() }}>
    <div className="landing-demo__surface">
      <header className="landing-demo__header">
        <div>
          <span className="landing-demo__eyebrow"><i aria-hidden="true" /> RE:ACT STUDIO</span>
          <h2 id={id + '-title'}>강연 스튜디오 체험</h2>
          <p>예시 강연에서 청중의 반응이 어떻게 모이는지 살펴보세요.</p>
        </div>
        <button className="landing-demo__close" type="button" onClick={close} aria-label="체험 닫기">
          <Icon name="x" />
        </button>
      </header>
      <div className="landing-demo__tabs" role="tablist" aria-label="체험할 기능">
        {features.map(({ key, label, icon }, index) => <button key={key} id={id + '-tab-' + key}
          aria-controls={id + '-panel-' + key} aria-selected={feature === key} role="tab"
          ref={element => { tabRefs.current[index] = element }} tabIndex={feature === key ? 0 : -1}
          type="button" onClick={() => setFeature(key)} onKeyDown={event => switchTab(event, index)}>
          <Icon name={icon} size={17} />{label}
        </button>)}
      </div>
      {features.map(({ key }) => <section key={key} role="tabpanel" id={id + '-panel-' + key}
        aria-labelledby={id + '-tab-' + key} hidden={feature !== key} tabIndex={0} className="landing-demo__panel">
        {key === 'question' && <>
          <div className="landing-demo__section-head">
            <h3>청중의 질문</h3>
            <span>좋은 질문을 설계하는 법</span>
          </div>
          <div className="landing-demo__feed" role="log" aria-label="익명 질문 목록" aria-relevant="additions">
            {sampleQuestions.map((text, index) => <div key={text} className="landing-demo__message">
              <i className={'landing-demo__avatar landing-demo__avatar--' + index} aria-hidden="true" />
              <div><span>익명 청중</span><p>{text}</p></div>
            </div>)}
            {questions.map((text, index) => <div key={index} className="landing-demo__message landing-demo__message--mine"
              ref={index === questions.length - 1 ? lastQuestion : null}>
              <i className="landing-demo__avatar" aria-hidden="true" />
              <div><span>나 · 익명</span><p>{text}</p></div>
            </div>)}
          </div>
          <form className="landing-demo__composer" onSubmit={sendQuestion}>
            <input type="text" name="question" aria-label="익명 질문" placeholder="익명으로 질문을 남겨 보세요"
              value={draft} onChange={event => setDraft(event.target.value)} maxLength={300} autoComplete="off" />
            <button type="submit" disabled={!draft.trim()} aria-label="질문 보내기"><Icon name="arrow-right" size={18} /></button>
          </form>
        </>}
        {key === 'poll' && <>
          <div className="landing-demo__section-head">
            <h3>이해도 체크</h3><span>청중 {participantCount}명</span>
          </div>
          <p className="landing-demo__prompt">열린 질문과 닫힌 질문의 차이,<br />어느 정도 이해하셨나요?</p>
          <div className="landing-demo__options" role="group" aria-label="나의 이해도 응답">
            {sampleVotes.map(({ label, count }, index) => {
              const selected = vote === index
              const total = count + (selected ? 1 : 0)
              return <button type="button" key={label} aria-pressed={selected} className="landing-demo__option"
                onClick={() => setVote(index)}>
                <span className="landing-demo__fill" aria-hidden="true" style={{ width: (total / voteCount * 100) + '%' }} />
                <span><i aria-hidden="true">{selected && <Icon name="check" size={13} />}</i>{label}</span>
                <span>{total}명</span>
              </button>
            })}
          </div>
          <p className="landing-demo__footnote" role="status">
            {voteCount}/{participantCount}명 응답 · {vote === null ? '내 응답을 선택해 보세요.' : '‘' + sampleVotes[vote].label + '’에 응답했어요. 다시 선택할 수 있어요.'}
          </p>
        </>}
        {key === 'report' && <>
          <div className="landing-demo__section-head">
            <h3>지난 강연 회고</h3><span>종료된 강연 예시</span>
          </div>
          <div className="landing-demo__insight">
            <span><Icon name="activity" size={15} /> AI 요약</span>
            <h4>개념 다음에는 구체적인 예시를</h4>
            <p>청중은 열린 질문의 예문과 만드는 방법을 물었습니다. 다음 강연에서는 같은 질문을 두 방식으로 바꾸는 실습을 넣어 보세요.</p>
          </div>
          <details className="landing-demo__evidence">
            <summary>요약에 사용한 기록 <Icon name="chevron-right" size={16} /></summary>
            <p><strong>청중 질문</strong> “{sampleQuestions[1]}”</p>
            <p><strong>이해도 체크</strong> 응답 {sampleVoteCount}명 중 6명이 ‘헷갈림’, 2명이 ‘모르겠음’을 선택했습니다.</p>
          </details>
        </>}
      </section>)}
    </div>
  </dialog>
}
