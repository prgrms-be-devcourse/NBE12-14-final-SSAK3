import React, { useEffect, useState } from 'react'
import { request } from '../../stt/api.js'
import { openRoomSocket } from '../../ws/roomSocket.js'

const highlightThreshold = 3
const highlightDuration = 2500

export function ConfusionIndicator({ roomId }) {
  const [count, setCount] = useState(null)
  const [status, setStatus] = useState('확인 중')
  const [highlighted, setHighlighted] = useState(false)

  useEffect(() => {
    const path = `/rooms/${encodeURIComponent(roomId)}/confusion-signals`
    let connected = false
    // 재접속 전의 REST 응답은 서버 재시작 후 받은 새 revision과 비교할 수 없다.
    let connection = 0
    let revision = -1
    let highlightHandledThrough = -1
    let previousCount = null
    let timer

    function clearHighlight() {
      window.clearTimeout(timer)
      setHighlighted(false)
    }

    function display(data, thresholdReached = false) {
      if (!connected || data?.roomId !== Number(roomId) ||
          !Number.isSafeInteger(data.count) || data.count < 0 ||
          !Number.isSafeInteger(data.revision) || data.revision < 0) return

      const newer = data.revision > revision
      const crossedOnScreen = newer && previousCount !== null &&
        previousCount < highlightThreshold && data.count >= highlightThreshold
      if (newer) {
        revision = data.revision
        previousCount = data.count
        setCount(data.count)
        if (data.count < highlightThreshold) {
          highlightHandledThrough = revision
          clearHighlight()
        }
      }

      // 4명 집계 뒤에 3명 도달 이벤트가 올 수 있다. 인원은 그대로 두고 해당 도달만 한 번 알린다.
      if ((thresholdReached || crossedOnScreen) && previousCount >= highlightThreshold &&
          data.revision > highlightHandledThrough) {
        highlightHandledThrough = data.revision
        window.clearTimeout(timer)
        setHighlighted(true)
        timer = window.setTimeout(() => setHighlighted(false), highlightDuration)
      }
    }

    function clearDisplay(label) {
      previousCount = null
      highlightHandledThrough = revision
      clearHighlight()
      setCount(null)
      setStatus(label)
    }

    async function sync() {
      if (!connected) return
      const startedOn = connection
      const revisionAtStart = revision
      try {
        const data = await request(path)
        if (startedOn === connection) display(data)
      } catch {
        if (startedOn === connection && revisionAtStart === revision) clearDisplay('확인 불가')
      }
    }

    function reset(label) {
      connected = false
      connection++
      revision = -1
      clearDisplay(label)
    }

    const socket = openRoomSocket({
      role: 'HOST',
      subscriptions: [{
        destination: `/topic${path}`,
        headers: { 'X-Chat-Role': 'HOST' },
        handler(frame) {
          let event
          try { event = JSON.parse(frame.body) } catch { return }
          if (event?.type === 'CONFUSION_SIGNALS_UPDATED') display(event.data, event.thresholdReached === true)
        },
      }],
      onConnect() {
        reset('확인 중')
        connected = true
        void sync()
      },
      onDisconnect: () => reset('연결 확인 중'),
      onAuthError: () => reset('확인 불가'),
      refresh: sync,
    })
    return () => {
      connected = false
      connection++
      window.clearTimeout(timer)
      socket.close()
    }
  }, [roomId])

  return <span className={`host-confusion${highlighted ? ' is-highlighted' : ''}`}
      role="status" aria-atomic="true">
    <span>최근 1분</span>
    <strong>헷갈려요 {count === null ? status : `${count}명`}</strong>
  </span>
}
