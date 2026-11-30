import React, { useEffect, useRef, useState } from 'react'
import { handleProfileSessionError, profileRequest } from './session.js'
import { ProfileAvatar } from './ProfileAvatar.jsx'

export function PhotoEditor({ user, setUser, nameBusy }) {
  const input = useRef(null)
  const generation = useRef(0)
  const [change, setChange] = useState(null)
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const [checking, setChecking] = useState(false)
  useEffect(() => () => { generation.current++ }, [])
  useEffect(() => () => { if (change?.url) URL.revokeObjectURL(change.url) }, [change])

  async function select(event) {
    const file = event.target.files[0]
    event.target.value = ''
    if (!file) return
    const version = ++generation.current
    setChange(null); setMessage(''); setChecking(false)
    if (!['image/jpeg', 'image/png'].includes(file.type) || !file.size || file.size > 2 * 1024 * 1024) {
      setMessage('2 MB 이하의 JPG 또는 PNG 파일을 선택해 주세요.')
      return
    }
    setChecking(true)
    const url = URL.createObjectURL(file)
    const image = new Image()
    image.src = url
    try {
      await image.decode()
      if (version === generation.current) setChange({ file, url })
      else URL.revokeObjectURL(url)
    } catch {
      URL.revokeObjectURL(url)
      if (version === generation.current) setMessage('사진을 읽을 수 없습니다. 다른 사진을 선택해 주세요.')
    } finally { if (version === generation.current) setChecking(false) }
  }
  async function save() {
    if (busy || !change) return
    setBusy(true); setMessage('')
    try {
      const hasAvatar = !!change.file
      await profileRequest(user.userId, '/auth/me/avatar', { method: hasAvatar ? 'PUT' : 'DELETE', body: change.file })
      setUser(current => ({ ...current, hasAvatar, avatarRevision: (current.avatarRevision || 0) + 1 }))
      setChange(null); setMessage(hasAvatar ? '사진을 저장했습니다.' : '사진을 제거했습니다.')
    } catch (e) {
      if (!(await handleProfileSessionError(e, user.userId))) setMessage(e.status === 400 || e.status === 413 || e.status === 415
        ? '사진 형식이나 크기를 확인한 뒤 다른 사진을 선택해 주세요.'
        : '사진 변경 결과를 확인하지 못했습니다. 연결을 확인하고 다시 시도해 주세요.')
    } finally { setBusy(false) }
  }
  return <div className="profile-row">
    <h2>프로필 사진</h2>
    <div>
      <div className="profile-value">
        <ProfileAvatar user={user} className="profile-photo" preview={change ? change.url : undefined} />
        <div className="profile-actions">
          <input hidden ref={input} type="file" aria-label="프로필 사진 파일" accept="image/jpeg,image/png" onChange={select} />
          <button className="room-secondary" type="button" disabled={busy || nameBusy}
            onClick={() => input.current.click()}>{user.hasAvatar ? '사진 교체' : '사진 등록'}</button>
          {user.hasAvatar && <button className="room-secondary" type="button" disabled={busy || nameBusy}
            onClick={() => { generation.current++; setChecking(false); setChange({ url: null }); setMessage('') }}>사진 제거</button>}
        </div>
      </div>
      <p className="profile-hint">JPG·PNG, 최대 2 MB · 나에게만 보이는 사진입니다.</p>
      {change && <div className="profile-actions"><button type="button" className="room-secondary" disabled={busy} onClick={() => { setChange(null); setMessage('') }}>취소</button>
        <button type="button" disabled={busy || nameBusy} onClick={save}>{busy ? '저장 중…' : '사진 저장'}</button></div>}
      <p role="status" className="profile-status">{checking ? '사진 확인 중…' : message}</p>
    </div>
  </div>
}
