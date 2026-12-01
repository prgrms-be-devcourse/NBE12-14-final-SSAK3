import React, { useEffect, useRef, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { request } from '../stt/api.js'
import { returnPath } from '../room/state.js'
import { validateAuth } from './validation.js'
import { StudioLayout } from './StudioLayout.jsx'
import { SignupForm } from './SignupForm.jsx'
import { Icon } from '../ui/Icon.jsx'

const socialErrors = {
  unavailable: '이 소셜 로그인은 아직 연결되지 않았습니다. 다른 로그인 방법을 선택해 주세요.',
  cancelled: '소셜 로그인을 취소했습니다.',
  expired: '소셜 로그인 요청이 만료되었습니다. 다시 시작해 주세요.',
  failed: '소셜 로그인을 완료하지 못했습니다. 다시 시도해 주세요.',
}
const providers = [['naver', '네이버'], ['google', 'Google']]

export function AuthPage() {
  const location = useLocation()
  return <AuthEntry key={location.key} location={location} />
}

function AuthEntry({ location }) {
  const navigate = useNavigate()
  const signup = location.pathname === '/signup'
  const socialSignup = location.pathname === '/social-signup'
  const query = new URLSearchParams(location.search)
  const returnTo = returnPath(query.get('returnTo'))
  const target = returnTo || '/host/rooms'
  const suffix = returnTo ? `?returnTo=${encodeURIComponent(returnTo)}` : ''
  const [session, setSession] = useState('checking')
  const [social, setSocial] = useState(null)
  const [revision, setRevision] = useState(0)

  useEffect(() => {
    let active = true
    async function load() {
      try {
        await request('/auth/me')
        if (active) navigate(target, { replace: true })
        return
      } catch (error) {
        if (!active) return
        if (error.status !== 401) { setSession('error'); return }
      }
      if (socialSignup) {
        try {
          const pending = await request('/auth/social/pending')
          if (!active) return
          setSocial(pending)
        } catch (error) {
          if (!active) return
          if (error.status === 401) navigate('/login?socialError=expired', { replace: true })
          else setSession('error')
          return
        }
      }
      setSession('ready')
    }
    load()
    return () => { active = false }
  }, [navigate, revision, socialSignup, target])

  function login(email, signupSuccess) {
    navigate(`/login${suffix}`, { replace: signupSuccess, state: { email, signupSuccess } })
  }
  return <StudioLayout>
    {session === 'checking' ? <p className="auth-session-note" role="status">로그인 상태를 확인하고 있습니다.</p>
      : session === 'error' ? <div className="auth-session-note">
        <p role="alert">로그인 상태를 확인하지 못했습니다. 서버 연결을 확인해 주세요.</p>
        <button type="button" className="auth-text-button" onClick={() => { setSession('checking'); setRevision(v => v + 1) }}>다시 확인</button>
      </div>
      : signup || socialSignup ? <SignupForm initialEmail={location.state?.email} social={social} onLogin={login}
          onSocialSuccess={data => navigate(returnPath(data?.returnTo) || target, { replace: true })} />
      : <LoginForm location={location} suffix={suffix} target={target} />}
  </StudioLayout>
}

function LoginForm({ location, suffix, target }) {
  const navigate = useNavigate()
  const [values, setValues] = useState({ email: location.state?.email || '', password: '' })
  const [touched, setTouched] = useState({})
  const [visible, setVisible] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const lock = useRef(false)
  const errors = validateAuth(values, false)
  const socialErrorCode = new URLSearchParams(location.search).get('socialError')
  const socialError = Object.hasOwn(socialErrors, socialErrorCode) ? socialErrors[socialErrorCode] : null

  async function submit(event) {
    event.preventDefault()
    if (lock.current) return
    setTouched({ email: true, password: true })
    const invalid = ['email', 'password'].find(field => errors[field])
    if (invalid) { event.currentTarget.elements[invalid].focus(); return }
    lock.current = true
    setBusy(true)
    setError('')
    try {
      await request('/auth/login', { method: 'POST', body: { email: values.email.trim(), password: values.password } })
      await request('/auth/me')
      navigate(target, { replace: true })
    } catch (e) {
      if (e.status === 401) setError('이메일 또는 비밀번호를 확인해 주세요.')
      else if (e.status === 429) setError('요청이 많습니다. 잠시 후 다시 시도해 주세요.')
      else if (e.status === 400 || e.status === 403) setError('입력 내용을 확인하고 다시 시도해 주세요.')
      else setError('로그인 결과를 확인하지 못했습니다. 연결 상태를 확인하고 다시 시도해 주세요.')
    } finally { lock.current = false; setBusy(false) }
  }

  return <>
    <div className="auth-heading"><h1>강연자 로그인</h1><p>로그인하고 나의 강연을 시작하세요.</p></div>
    <form className="studio-form" noValidate onSubmit={submit}>
      {location.state?.signupSuccess && <p className="room-note" role="status">가입이 완료되었습니다. 로그인해 주세요.</p>}
      {location.state?.withdrawalAccepted && <p className="room-note" role="status">회원 탈퇴가 접수되었습니다.{location.state.cleanupFailed && ' 이 브라우저의 임시 데이터를 모두 정리하지 못했습니다.'}</p>}
      {['email', 'password'].map(name => {
        const password = name === 'password'
        const message = touched[name] && errors[name]
        return <div className="auth-field" key={name}>
          <label htmlFor={`auth-${name}`}>{password ? '비밀번호' : '이메일'}</label>
          <div className="auth-input">
            <Icon name={password ? 'lock' : 'mail'} size={18} />
            <input id={`auth-${name}`} name={name} type={password ? (visible ? 'text' : 'password') : 'email'}
              autoComplete={password ? 'current-password' : 'username'} maxLength={password ? undefined : 255}
              value={values[name]} required disabled={busy} placeholder={password ? '비밀번호 입력' : 'name@example.com'}
              aria-invalid={!!message} aria-describedby={message ? `auth-${name}-error` : undefined}
              onBlur={() => setTouched(t => ({ ...t, [name]: true }))}
              onChange={e => { setValues({ ...values, [name]: e.target.value }); setError('') }} />
            {password && <button type="button" className="auth-reveal" aria-label="입력한 암호 표시" aria-pressed={visible}
              onClick={() => setVisible(!visible)}><Icon name={visible ? 'eye-off' : 'eye'} size={18} /></button>}
          </div>
          {message && <p className="auth-field-error" id={`auth-${name}-error`} role="alert">{message}</p>}
        </div>
      })}
      {error && <p role="alert" className="auth-field-error">{error}</p>}
      <button className="auth-submit" disabled={busy}>{busy ? '처리 중…' : '로그인'}<Icon name="arrow-right" size={18} /></button>
      <nav className="auth-recovery" aria-label="계정 찾기">
        <Link to={`/find-account${suffix}`}>아이디 찾기</Link><span aria-hidden="true">·</span>
        <Link to={`/forgot-password${suffix}`}>비밀번호 찾기</Link>
      </nav>
    </form>
    <div className="auth-social">
      <p className="auth-divider">간편 로그인</p>
      {socialError && <p role="alert" className="auth-field-error">{socialError}</p>}
      <div className="auth-providers">{providers.map(([id, label]) =>
        <a key={id} className={`auth-provider auth-provider-${id}`} href={`/api/v1/auth/social/${id}/start${suffix}`}>
          <span className="auth-provider-mark" aria-hidden="true" />{label}로 계속하기
        </a>
      )}</div>
    </div>
    <p className="auth-switch">아직 계정이 없나요? <button type="button" className="auth-text-button"
      onClick={() => navigate(`/signup${suffix}`)}>회원가입</button></p>
  </>
}
