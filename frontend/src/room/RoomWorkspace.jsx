import React, { useRef, useState } from 'react'
import { ChatPanel } from '../chat/ChatPanel.jsx'
import { LiveRoomWorkspace } from './live/LiveRoomWorkspace.jsx'
import { Fold } from './ended/EndedOverview.jsx'

export function RoomWorkspace(props) {
  if (props.room.status === 'LIVE') {
    return <LiveRoomWorkspace {...props} />
  }

  return <EndedRoomWorkspace {...props} />
}

// 종료된 강연의 아래쪽 영역. 이해도·투표·남은 질문은 위쪽 요약·확인할 것·전사와 회고 보고서에서 본다.
// 끝난 강연에서는 청중에게 답할 통로가 없으므로 질문 답변 관리를 두지 않는다.
// 채팅 원문은 접어 두고, 펼칠 때 내역을 불러온다.
function EndedRoomWorkspace({ room, userId, onAccessError }) {
  const [chatOpen, setChatOpen] = useState(false)
  const rememberChatPosition = useRef(null)

  return <div className="room-workspace room-ended-workspace">
    <Fold id="room-chat-all" title="채팅 전체 보기" open={chatOpen} onToggle={() => setChatOpen(open => !open)}
          hint="AI가 분류하지 않은 채팅까지 원문 그대로 볼 수 있어요.">
      {chatOpen && <div className="room-chat">
        <ChatPanel roomId={room.roomId} live={false} visible rememberPositionRef={rememberChatPosition}
                   viewer={{ type: 'HOST', id: userId }}
                   since={room.startedAt} onAccessError={onAccessError} />
      </div>}
    </Fold>
  </div>
}
