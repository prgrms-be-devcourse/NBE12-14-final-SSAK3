import React, { useEffect, useState } from 'react'
import { openRoomSocket } from '../../ws/roomSocket.js'

// 강연방에 지금 접속 중인 청중 수. 서버는 구독하면 1초 안에 현재 인원을 보내고, 이후에는 바뀔 때만 보낸다.
export function AudienceCountIndicator({ roomId }) {
  const [count, setCount] = useState(null)
  const [status, setStatus] = useState('확인 중')

  useEffect(() => {
    function reset(label) {
      setCount(null)
      setStatus(label)
    }

    const socket = openRoomSocket({
      role: 'HOST',
      subscriptions: [{
        destination: `/topic/rooms/${roomId}/status`,
        headers: { 'X-Chat-Role': 'HOST' },
        handler(frame) {
          let event
          try { event = JSON.parse(frame.body) } catch { return }
          if (event?.type !== 'AUDIENCE_COUNT_UPDATED' || event.data?.roomId !== Number(roomId) ||
              !Number.isSafeInteger(event.data.count) || event.data.count < 0) return
          setCount(event.data.count)
        },
      }],
      // 구독 직후 도착한 인원을 지우지 않도록 연결될 때는 안내 문구만 바꾼다.
      onConnect: () => setStatus('확인 중'),
      onDisconnect: () => reset('연결 확인 중'),
      onAuthError: () => reset('확인 불가'),
    })
    return () => socket.close()
  }, [roomId])

  // 입·퇴장마다 화면 낭독기가 읽지 않도록 live region 으로 두지 않는다.
  return <span className="host-audience">
    <span>지금 접속</span>
    <strong>청중 {count === null ? status : `${count}명`}</strong>
  </span>
}
