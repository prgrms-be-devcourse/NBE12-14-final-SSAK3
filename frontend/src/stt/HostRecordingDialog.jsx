import React, { useEffect, useId, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { RecordingNotice, recordingNoticeVersion } from './RecordingNotice.jsx'
import './host-recording-dialog.css'

export function HostRecordingDialog({ recorder, onClose }) {
  const dialog = useRef(null)
  const title = useId()
  const [confirmed, setConfirmed] = useState(false)

  useEffect(() => {
    const element = dialog.current
    element.showModal()
    return () => element.close()
  }, [])

  function start(event) {
    event.preventDefault()
    if (!confirmed || !recorder.getSnapshot().canStart) return
    onClose()
    void recorder.start(recordingNoticeVersion)
  }

  return createPortal(<dialog ref={dialog} className="host-recording-dialog" aria-labelledby={title}
    onCancel={event => { event.preventDefault(); onClose() }}>
    <form onSubmit={start}>
      <h2 id={title}>녹음 전 현장 동의 확인</h2>
      <p>강연자 마이크에 들어온 발언은 글로 변환되어 강연방에 저장됩니다. QR로 입장하지 않은 분을 포함해 목소리가 들어갈 수 있는 모든 분께 직접 안내해 주세요.</p>
      <RecordingNotice />
      <p>동의를 확인하지 못했거나 거부한 분이 있으면 마이크를 꺼 두세요. 늦게 온 분이 있거나 누군가 동의를 철회하면 즉시 녹음을 멈추세요. 강연방에 입장한 분은 채팅·투표로, 입장하지 않은 분은 메모로 참여할 수 있습니다.</p>
      <label className="host-recording-attestation">
        <input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} />
        <span>현장 참여자 모두에게 안내하고 녹음·전사에 대한 동의를 확인했습니다.</span>
      </label>
      <footer>
        <button type="button" onClick={onClose} autoFocus>취소</button>
        <button type="submit" disabled={!confirmed}>확인 후 녹음</button>
      </footer>
    </form>
  </dialog>, document.body)
}
