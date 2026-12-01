import React, { useEffect, useRef, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { returnPath } from '../room/state.js'
import { request } from '../stt/api.js'
import { Icon } from '../ui/Icon.jsx'
import { StudioLayout } from './StudioLayout.jsx'
import { validateAuth } from './validation.js'

const flows = {
  find: {
    title: '아이디 찾기', hint: '강연자 아이디는 이메일입니다. 가입에 사용했을 만한 이메일을 입력해 주세요.',
    action: '가입 안내 메일 받기', path: '/auth/account/find',
    done: '가입한 주소라면 로그인 이메일을 안내하는 메일이 도착합니다.',
  },
  forgot: {
    title: '비밀번호 찾기', hint: '가입한 이메일을 입력하면 새 비밀번호를 설정할 링크를 보내드립니다.',
    action: '재설정 링크 받기', path: '/auth/password/forgot',
    done: '가입한 주소라면 재설정 링크가 도착합니다. 받은 링크는 15분 동안 사용할 수 있습니다.',
  },
  reset: {
    title: '새 비밀번호 설정', hint: '앞으로 로그인할 때 사용할 비밀번호를 입력해 주세요.',
    action: '비밀번호 변경', path: '/auth/password/reset', done: '비밀번호를 변경했습니다. 새 비밀번호로 로그인해 주세요.',
  },
}

export function RecoveryPage({ mode }) {
  const location = useLocation()
  return <StudioLayout>{mode === 'reset' ? <ResetLinkEntry location={location} />
    : <RecoveryForm key={location.key} mode={mode} location={location} />}</StudioLayout>
}

function ResetLinkEntry({ location }) {
  const navigate = useNavigate()
  const [link, setLink] = useState(() => ({
    token: new URLSearchParams(location.hash.slice(1)).get('token'), revision: 0,
  }))
  useEffect(() => {
    if (!location.hash) return
    const token = new URLSearchParams(location.hash.slice(1)).get('token')
    setLink(previous => ({ token, revision: previous.revision + 1 }))
    navigate(location.pathname + location.search, { replace: true })
  }, [location.hash, location.pathname, location.search, navigate])
  return <RecoveryForm key={link.revision} mode="reset" location={location} token={link.token} />
}

function RecoveryForm({ mode, location, token }) {
  const flow = flows[mode]
  const reset = mode === 'reset'
  const back = returnPath(new URLSearchParams(location.search).get('returnTo'))
  const suffix = back ? `?returnTo=${encodeURIComponent(back)}` : ''
  const [values, setValues] = useState({ email: '', name: '', password: '', confirm: '' })
  const [invalidLink, setInvalidLink] = useState(reset && !token)
  const [fieldErrors, setFieldErrors] = useState({})
  const [error, setError] = useState('')
  const [sent, setSent] = useState(false)
  const [busy, setBusy] = useState(false)
  const locked = useRef(false)
  const mounted = useRef(false)
  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])

  async function submit(event) {
    event.preventDefault()
    if (locked.current) return
    const errors = validateAuth(values, reset)
    const invalid = (reset ? ['password', 'confirm'] : ['email']).find(name => errors[name])
    if (invalid) {
      setFieldErrors(errors)
      event.currentTarget.elements[invalid].focus()
      return
    }
    locked.current = true
    setBusy(true)
    setError('')
    try {
      const body = reset ? { token, password: values.password } : { email: values.email.trim() }
      await request(flow.path, { method: 'POST', body })
      if (mounted.current) {
        setValues({ ...values, password: '', confirm: '' })
        setSent(true)
      }
    } catch (e) {
      if (!mounted.current) return
      if (e.code === 'INVALID_RESET_TOKEN') setInvalidLink(true)
      else if (e.status === 429) setError('요청이 많습니다. 잠시 후 다시 시도해 주세요.')
      else if (e.code === 'MAIL_UNAVAILABLE') setError('현재 메일을 보낼 수 없습니다. 잠시 후 다시 시도해 주세요.')
      else setError('요청 결과를 확인하지 못했습니다. 연결 상태를 확인하고 다시 시도해 주세요.')
    } finally {
      locked.current = false
      if (mounted.current) setBusy(false)
    }
  }

  function field(name, label, type, autoComplete) {
    const id = `recovery-${name}`
    return <div className="auth-field"><label htmlFor={id}>{label}</label>
      <div className="auth-input"><Icon name={type === 'email' ? 'mail' : 'lock'} size={18} />
        <input id={id} name={name} type={type} autoComplete={autoComplete}
          placeholder={type === 'email' ? 'name@example.com' : undefined} required disabled={busy}
          maxLength={type === 'email' ? 255 : undefined} value={values[name]}
          aria-invalid={!!fieldErrors[name]} aria-describedby={fieldErrors[name] ? id + '-error' : undefined}
          onChange={event => {
            setValues({ ...values, [name]: event.target.value })
            setFieldErrors({ ...fieldErrors, [name]: '' })
            setError('')
          }} />
      </div>
      {fieldErrors[name] && <p id={id + '-error'} className="auth-field-error" role="alert">{fieldErrors[name]}</p>}
    </div>
  }
  return <>
    <div className="auth-heading"><h1>{flow.title}</h1>
      {sent ? <p role="status">{flow.done}</p> : !invalidLink && <p>{flow.hint}</p>}
      {mode === 'forgot' && <p>소셜 계정의 첫 비밀번호를 설정하려면 먼저 가입할 때 사용한 소셜 계정으로 로그인해 주세요. 로그인한 브라우저에서 링크를 요청하고 열어 주세요.</p>}
    </div>
    {invalidLink ? <div className="studio-form">
      <p role="alert" className="auth-field-error">이 브라우저에서 재설정 링크를 사용할 수 없습니다. 링크가 만료됐거나 이미 사용했다면 새 링크를 요청해 주세요.</p>
      {token && <p className="auth-session-note">소셜 계정의 첫 비밀번호라면 가입할 때 사용한 소셜 계정으로 로그인한 뒤 같은 링크를 다시 열어 주세요.</p>}
      <Link className="auth-text-button" to={'/forgot-password' + suffix}>재설정 링크 다시 받기</Link>
    </div> : !sent ? <form className="studio-form" noValidate onSubmit={submit}>
      {reset ? <>{field('password', '새 비밀번호', 'password', 'new-password')}
        {field('confirm', '새 비밀번호 확인', 'password', 'new-password')}</> : field('email', '이메일', 'email', 'email')}
      {error && <p role="alert" className="auth-field-error">{error}</p>}
      <button className="auth-submit" disabled={busy}>{busy ? '처리 중…' : flow.action}<Icon name="arrow-right" size={18} /></button>
    </form> : !reset && <button type="button" className="auth-text-button" onClick={() => setSent(false)}>이메일 다시 입력</button>}
    <nav className="auth-recovery recovery-back"><Link to={'/login' + suffix}>로그인으로 돌아가기</Link></nav>
  </>
}
