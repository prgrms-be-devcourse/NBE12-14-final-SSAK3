import React, { useState } from 'react'
import { handleProfileSessionError, profileRequest } from './session.js'

export function ProfileAvatar({ user, className, preview }) {
  const [failed, setFailed] = useState(null)
  const source = preview !== undefined ? preview : user.hasAvatar
    ? `/api/v1/auth/me/avatar?expectedUserId=${user.userId}&v=${user.avatarRevision || 0}` : null
  function unavailable() {
    setFailed(source)
    if (preview === undefined) {
      // img에서는 HTTP 상태를 읽을 수 없어 계정 변경 여부를 별도로 확인한다.
      profileRequest(user.userId, '/auth/me').catch(error => handleProfileSessionError(error, user.userId))
    }
  }
  return <span className={className} aria-hidden="true">
    {source && source !== failed
      ? <img src={source} alt="" onError={unavailable} />
      : Array.from(user.name?.trim() || '?')[0]}
  </span>
}
