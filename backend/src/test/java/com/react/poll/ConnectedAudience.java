package com.react.poll;

import com.react.global.websocket.RoomSubscriptions;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.HashSet;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

/**
 * 투표 분모는 접속 중인 청중을 센다. 청중을 DB 에만 넣고 WebSocket 으로 연결하지 않는 테스트에서
 * "입장한 청중은 모두 접속 중"으로 두어, 분모 규칙이 아닌 다른 것(동시성·마감·집계 정합성)을 검증할 수 있게 한다.
 */
public final class ConnectedAudience {
    private ConnectedAudience() {
    }

    /** 스파이로 바꾼 RoomSubscriptions 가 강연방에 입장한 청중 전원을 접속 중으로 돌려주게 한다. */
    public static void everyJoinedParticipant(RoomSubscriptions spy, JdbcClient jdbc) {
        doAnswer(invocation -> new HashSet<>(jdbc.sql("SELECT id FROM lecture_participants WHERE lecture_room_id = ?")
                .param((long) invocation.getArgument(0))
                .query(Long.class)
                .list()))
                .when(spy).connectedParticipants(anyLong());
    }
}
