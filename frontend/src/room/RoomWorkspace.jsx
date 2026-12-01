import React, { useRef, useState } from 'react'
import { AudienceRoomPanel } from '../ai/AudienceAnalysisPage.jsx'
import { ChatPanel } from '../chat/ChatPanel.jsx'
import { LiveRoomWorkspace } from './live/LiveRoomWorkspace.jsx'
import { EndedQuestionManagement } from './EndedQuestionManagement.jsx'
import { Fold } from './ended/EndedOverview.jsx'

export function RoomWorkspace(props) {
  if (props.room.status === 'LIVE') {
    return <LiveRoomWorkspace {...props} />
  }

  return <EndedRoomWorkspace {...props} />
}

// 종료된 강연의 아래쪽 영역. 이해도·투표 결과는 위쪽 요약·전사와 회고 보고서에서 보므로 다시 그리지 않는다.
// 채팅 원문은 접어 두고, 펼칠 때 내역을 불러온다.
function EndedRoomWorkspace({ room, userId, onAccessError }) {
  const [chatOpen, setChatOpen] = useState(false)
  const rememberChatPosition = useRef(null)

  return <div className="room-workspace room-ended-workspace">
    <div className="room-insights">
      <AudienceRoomPanel
          roomId={room.roomId}
          onAccessError={onAccessError}
          renderPanel={({ state, actions }) => (
              <EndedQuestionManagement
                  roomId={room.roomId}
                  state={state}
                  actions={actions}
                  // 끝난 강연에서는 실시간 분석 화면보다 남은 질문 처리가 먼저다. 분석은 탭으로 볼 수 있다.
                  initialView="questions"
              />
          )}
      />
    </div>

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
