import React, { useEffect, useRef, useState } from 'react'
import { Icon } from '../ui/Icon.jsx'
import { validateAuth } from './validation.js'
import { request } from '../stt/api.js'
import { RecordingNotice } from '../stt/RecordingNotice.jsx'
import './signup.css'

export const signupTermsVersion = '2026-12-02'

function emailRequestError(error, fallback) {
  if (error.status === 429) return '요청이 많습니다. 잠시 후 다시 시도해 주세요.'
  if (error.code === 'MAIL_UNAVAILABLE') return '현재 인증 메일을 보낼 수 없습니다. 잠시 후 다시 시도해 주세요.'
  if (error.status === 403) return '요청을 처리할 수 없습니다. 다시 시도해 주세요.'
  return fallback
}

const terms = [
  {
    key: 'service',
    title: '서비스 이용약관',
    content: '강연자는 RE:ACT에서 강연방을 만들고 청중의 질문과 투표를 관리할 수 있습니다. 강연방에 공유할 권한이 있는 자료를 사용하고, 다른 사람의 개인정보를 허락 없이 공개하지 않아야 합니다. 음성 전사를 사용할 때에는 목소리가 마이크에 들어갈 수 있는 사람에게 기록 목적과 보관 방법을 먼저 알리고 동의를 확인해야 합니다. QR로 입장하지 않은 현장 참석자와 늦게 합류한 사람도 포함합니다. 동의 여부가 불분명하거나 누군가 중지를 요청하면 녹음을 멈춰 주세요.',
  },
  {
    key: 'privacy',
    title: '개인정보 수집·이용 동의',
    content: '강연자 계정 관리와 본인 확인을 위해 이름과 이메일을 수집합니다. 이메일 가입 시 비밀번호를 해시하여 보관하며, 소셜 가입 시 선택한 서비스의 계정 식별자를 보관합니다. 계정 정보는 탈퇴 시까지 보관합니다. 계정 정보 수집에 동의하지 않으면 가입할 수 없습니다. 강연자는 녹음을 켜지 않고도 강연방을 이용할 수 있습니다. 전사를 켜면 강연자 마이크의 발언을 텍스트로 저장하여 발언 기록과 회고 보고서에 사용합니다.',
  },
]

export function SignupTerms({ accepted, onChange, showError = false, disabled = false }) {
  const [expanded, setExpanded] = useState({})
  const agreed = terms.every(({ key }) => accepted[key])
  return <fieldset disabled={disabled} className="signup-terms" aria-describedby={showError && !agreed ? 'signup-terms-error' : undefined}>
    <legend>약관 동의</legend>
    <div className="signup-terms-box">
      {terms.map(({ key, title, content }) => <div className="signup-term" key={key}>
        <div className="signup-term-row">
          <label>
            <input type="checkbox" name={key} required checked={!!accepted[key]}
                   onChange={event => onChange({ ...accepted, [key]: event.target.checked })} />
            <span><span className="signup-required">[필수]</span> {title}</span>
          </label>
          <button type="button" className="signup-terms-toggle"
                  aria-label={`${title} 내용 ${expanded[key] ? '닫기' : '보기'}`}
                  aria-expanded={!!expanded[key]} aria-controls={`signup-term-${key}`}
                  onClick={() => setExpanded(current => ({ ...current, [key]: !current[key] }))}>
            {expanded[key] ? '닫기' : '보기'}
          </button>
        </div>
        <div id={`signup-term-${key}`} className="signup-term-content" hidden={!expanded[key]}>
          <p>{content}</p>
          {key === 'privacy' && <RecordingNotice />}
        </div>
      </div>)}
    </div>
    {showError && !agreed && <p id="signup-terms-error" className="auth-field-error" role="alert">가입하려면 필수 약관 두 항목에 동의해 주세요.</p>}
  </fieldset>
}

export function SignupForm({ onLogin, initialEmail = '', social, onSocialSuccess }) {
  const providerEmail = social?.email?.trim()
  const [useOtherEmail, setUseOtherEmail] = useState(false)
  const useProviderEmail = !!providerEmail && !useOtherEmail
  const [values, setValues] = useState({ email: social?.email || initialEmail, name: social?.name || '', password: '', confirm: '' })
  const [touched, setTouched] = useState({})
  const [sent, setSent] = useState(false)
  const [code, setCode] = useState('')
  const [token, setToken] = useState('')
  const [sendError, setSendError] = useState('')
  const [codeError, setCodeError] = useState('')
  const [accepted, setAccepted] = useState({ service: false, privacy: false })
  const [submitError, setSubmitError] = useState('')
  const [submitted, setSubmitted] = useState(false)
  const [visible, setVisible] = useState({})
  const [busy, setBusy] = useState('')
  const [pendingFocus, setPendingFocus] = useState(null)
  const [duplicate, setDuplicate] = useState(false)
  const [socialRegistered, setSocialRegistered] = useState(false)
  const [uncertain, setUncertain] = useState(false)
  const mounted = useRef(false)
  const locked = useRef(false)
  const form = useRef(null)
  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])

  useEffect(() => {
    if (busy || !pendingFocus) return
    form.current?.elements.namedItem(pendingFocus)?.focus()
    setPendingFocus(null)
  }, [busy, pendingFocus])

  const email = values.email.trim().toLowerCase()
  const errors = validateAuth(values, true)

  function change(name, value) {
    setValues(current => ({ ...current, [name]: value }))
    setSubmitError('')
    if (name === 'email') {
      setSent(false)
      setDuplicate(false)
      setToken('')
      setCode('')
      setCodeError('')
      setSendError('')
    }
  }

  function begin(action) {
    if (locked.current) return false
    locked.current = true
    setBusy(action)
    return true
  }

  function finish() {
    locked.current = false
    if (mounted.current) setBusy('')
  }

  function focus(name) {
    setPendingFocus(name)
  }

  async function sendCode() {
    setTouched(current => ({ ...current, email: true }))
    if (errors.email) {
      form.current.elements.email.focus()
      return
    }
    if (!begin('send')) return
    setSendError('')
    setDuplicate(false)
    try {
      await request('/auth/email/send', { method: 'POST', body: { email } })
      if (!mounted.current) return
      setSent(true)
      setCode('')
      setCodeError('')
      setSubmitError('')
      focus('code')
    } catch (e) {
      if (!mounted.current) return
      if (e.code === 'EMAIL_ALREADY_EXISTS') {
        setDuplicate(true)
        setSendError('이미 가입된 이메일입니다.')
      } else setSendError(emailRequestError(e, '인증번호를 보내지 못했습니다. 다시 시도해 주세요.'))
    } finally { finish() }
  }

  async function verifyCode() {
    if (!/^\d{6}$/.test(code)) {
      setCodeError('인증번호 6자리를 입력해 주세요.')
      focus('code')
      return
    }
    if (!begin('verify')) return
    setCodeError('')
    try {
      const result = await request('/auth/email/verify', { method: 'POST', body: { email, code } })
      if (!mounted.current) return
      if (!result?.verificationToken) throw new Error('Missing verification token')
      setToken(result.verificationToken)
      setCode('')
      setSendError('')
      setSubmitError('')
      focus(social ? 'service' : 'password')
    } catch (e) {
      if (!mounted.current) return
      const fallback = [400, 410].includes(e.status)
          ? '인증번호가 일치하지 않거나 만료되었습니다. 최신 번호를 확인하거나 재발송해 주세요.'
          : '인증 결과를 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.'
      setCodeError(emailRequestError(e, fallback))
      focus('code')
    } finally { finish() }
  }

  async function submit(event) {
    event.preventDefault()
    setSubmitted(true)
    setTouched({ name: true, email: true, password: true, confirm: true })
    const names = social ? ['name', 'email'] : ['name', 'email', 'password', 'confirm']
    const first = names.find(name => errors[name] && !(name === 'email' && useProviderEmail))
    if (first) {
      form.current.elements[first].focus()
      return
    }
    if (!useProviderEmail && !token) {
      if (sent) {
        setCodeError('이메일로 받은 인증번호를 확인해 주세요.')
        form.current.elements.code.focus()
      } else {
        setSendError('이메일 인증을 먼저 진행해 주세요.')
        form.current.elements.sendCode.focus()
      }
      return
    }
    const missing = terms.find(({ key }) => !accepted[key])
    if (missing) {
      form.current.elements[missing.key].focus()
      return
    }
    if (!begin('signup')) return
    setSubmitError('')
    setUncertain(false)
    try {
      const body = {
        name: values.name.trim(),
        termsVersion: signupTermsVersion, privacyVersion: signupTermsVersion,
      }
      if (!useProviderEmail) {
        body.email = email
        body.verificationToken = token
      }
      if (social) body.pendingToken = social.pendingToken
      else body.password = values.password
      const result = await request(social ? '/auth/social/complete' : '/auth/signup', { method: 'POST', body })
      if (!mounted.current) return
      if (social) onSocialSuccess(result)
      else onLogin(email, true)
    } catch (e) {
      if (!mounted.current) return
      if (e.code === 'EMAIL_ALREADY_EXISTS') {
        setDuplicate(true)
        setSendError('이미 가입된 이메일입니다.')
        setToken('')
        setSent(false)
        focus('email')
      } else if (social && e.code === 'SOCIAL_ALREADY_REGISTERED') {
        setSocialRegistered(true)
      } else if (e.code === 'INVALID_EMAIL_VERIFICATION') {
        setToken('')
        setSent(false)
        setSendError('이메일 인증이 만료되었습니다. 인증번호를 다시 받아 주세요.')
        focus('sendCode')
      } else if (e.code === 'TERMS_VERSION_CHANGED') {
        setAccepted({ service: false, privacy: false })
        setSubmitError('약관이 변경되었습니다. 새로고침한 뒤 최신 약관을 확인해 주세요.')
      } else if (social && e.status === 401) {
        setSubmitError('소셜 로그인 시간이 만료되었습니다. 로그인 화면에서 다시 시작해 주세요.')
      } else if (!e.status || e.status >= 500) setUncertain(true)
      else setSubmitError(emailRequestError(e, '입력 내용을 확인하고 다시 시도해 주세요.'))
    } finally { finish() }
  }

  function field(name, title, type, autoComplete, placeholder) {
    const isPassword = type === 'password'
    const error = touched[name] && errors[name]
    return <div className="auth-field">
      <label htmlFor={`signup-${name}`}>{title}</label>
      <div className="auth-input">
        <Icon name={isPassword ? 'lock' : 'users'} size={18} />
        <input id={`signup-${name}`} name={name} type={visible[name] ? 'text' : type}
               value={values[name]} autoComplete={autoComplete} placeholder={placeholder} required
               maxLength={name === 'name' ? 100 : undefined} aria-invalid={!!error}
               aria-describedby={error ? `signup-${name}-error` : undefined}
               onBlur={() => setTouched(current => ({ ...current, [name]: true }))}
               disabled={!!busy} onChange={event => change(name, event.target.value)} />
        {isPassword && <button type="button" disabled={!!busy} className="auth-reveal"
                               aria-label={name === 'confirm' ? '재입력한 암호 표시' : '입력한 암호 표시'}
                               aria-pressed={!!visible[name]} onClick={() => setVisible(current => ({ ...current, [name]: !current[name] }))}>
          <Icon name={visible[name] ? 'eye-off' : 'eye'} size={18} />
        </button>}
      </div>
      {error && <p id={`signup-${name}-error`} className="auth-field-error" aria-live="polite">{error}</p>}
    </div>
  }

  const emailError = (!useProviderEmail && touched.email && errors.email) || sendError
  const emailHint = useProviderEmail
      ? `${social.provider === 'naver' ? '네이버' : 'Google'} 계정에서 받은 이메일로 가입합니다.`
      : social && (useOtherEmail ? '새 계정에 사용할 이메일을 인증해 주세요.'
      : '소셜 계정에서 사용할 수 있는 이메일을 받지 못했습니다. 가입에 사용할 이메일을 인증해 주세요.')
  if (socialRegistered) return <>
    <div className="auth-heading"><h1>이미 가입한 계정입니다</h1>
      <p role="status">로그인 화면에서 같은 소셜 계정으로 계속해 주세요.</p></div>
    <button type="button" className="auth-submit" onClick={() => onLogin(email, false)}>로그인으로 이동</button>
  </>
  return <>
    <div className="auth-heading"><h1>{social ? '소셜 회원가입' : '강연자 회원가입'}</h1>
      <p>{social ? '첫 로그인입니다. 강연에 사용할 정보를 확인해 주세요.' : '강연에 사용할 계정을 만들어 주세요.'}</p></div>
    <form className="studio-form signup-form" ref={form} noValidate onSubmit={submit}>
      {field('name', '이름', 'text', 'name', '강연자 이름')}
      <div className="auth-field">
        <label htmlFor="signup-email">이메일</label>
        <div className={useProviderEmail ? undefined : 'signup-line'}>
          <div className="auth-input"><Icon name="mail" size={18} />
            <input id="signup-email" name="email" type="email" autoComplete="email" maxLength={255}
                   value={values.email} placeholder="name@example.com" required readOnly={useProviderEmail} aria-invalid={!!emailError}
                   aria-describedby={[emailHint && 'signup-email-hint', emailError && 'signup-email-error'].filter(Boolean).join(' ') || undefined}
                   onBlur={() => setTouched(current => ({ ...current, email: true }))}
                   disabled={!!busy} onChange={event => change('email', event.target.value)} />
          </div>
          {!useProviderEmail && (token ? <span className="signup-email-verified" role="status"><Icon name="check" size={14} />인증 완료</span>
              : <button type="button" disabled={!!busy} name="sendCode" className="signup-action" onClick={sendCode}>
                {busy === 'send' ? '발송 중…' : sent ? '재발송' : '인증번호 받기'}
              </button>)}
        </div>
        {emailHint && <p id="signup-email-hint" className="signup-code-hint">{emailHint}</p>}
        {emailError && <p className="auth-field-error" id="signup-email-error" role="alert">{emailError}</p>}
        {duplicate && <button type="button" className="auth-text-button" onClick={() => onLogin(email, false)}>
          {social ? '기존 가입 방법으로 로그인' : '이 이메일로 로그인'}</button>}
        {duplicate && useProviderEmail && <button type="button" className="auth-text-button" onClick={() => {
          setUseOtherEmail(true)
          change('email', '')
          setTouched(current => ({ ...current, email: false }))
          focus('email')
        }}>다른 이메일로 가입</button>}
      </div>
      {sent && !token && <div className="auth-field signup-code-panel">
        <label htmlFor="signup-code">인증번호</label>
        <div className="signup-line">
          <div className="auth-input"><input id="signup-code" name="code" type="text" inputMode="numeric"
                                             maxLength={6} disabled={!!busy} autoComplete="one-time-code" placeholder="숫자 6자리" value={code}
                                             aria-invalid={!!codeError} aria-describedby={codeError ? 'signup-code-hint signup-code-error' : 'signup-code-hint'}
                                             onChange={event => { setCode(event.target.value.replace(/\D/g, '')); setCodeError('') }}
                                             onKeyDown={event => { if (event.key === 'Enter') { event.preventDefault(); verifyCode() } }} /></div>
          <button type="button" disabled={!!busy} className="signup-action" onClick={verifyCode}>{busy === 'verify' ? '확인 중…' : '인증 확인'}</button>
        </div>
        <p className="signup-code-hint" id="signup-code-hint">이메일로 받은 최신 인증번호를 10분 안에 입력해 주세요. 1분 후 재발송할 수 있습니다.</p>
        {codeError && <p className="auth-field-error" id="signup-code-error" role="alert">{codeError}</p>}
      </div>}
      {!social && field('password', '비밀번호', 'password', 'new-password', '비밀번호 입력')}
      {!social && field('confirm', '비밀번호 확인', 'password', 'new-password', '비밀번호 다시 입력')}
      <SignupTerms accepted={accepted} onChange={setAccepted} showError={submitted} disabled={!!busy} />
      {submitError && <p className="auth-field-error" role="alert">{submitError}</p>}
      {uncertain && <div className="room-warning" role="alert"><strong>가입 여부를 확인하지 못했습니다.</strong>
        <p>계정이 만들어졌을 수 있습니다. 로그인으로 확인하거나 가입을 다시 시도해 주세요.</p>
        <button type="button" className="room-secondary" disabled={!!busy} onClick={() => onLogin(email, false)}>로그인으로 확인</button></div>}
      <button className="auth-submit" type="submit" disabled={!!busy}>{busy === 'signup' ? '처리 중…' : '회원가입'}<Icon name="arrow-right" size={18} /></button>
      <p className="auth-switch">이미 계정이 있나요? <button type="button" className="auth-text-button" disabled={!!busy} onClick={() => onLogin(email, false)}>로그인으로 이동</button></p>
    </form>
  </>
}
