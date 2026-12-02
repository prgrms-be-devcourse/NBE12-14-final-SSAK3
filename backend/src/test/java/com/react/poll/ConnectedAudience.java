package com.react.poll;

import com.react.global.websocket.RoomSubscriptions;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 투표 분모는 접속 중인 청중을 센다. 청중을 DB 에만 넣고 WebSocket 으로 연결하지 않는 테스트에서
 * "입장한 청중은 모두 접속 중"으로 두어, 분모 규칙이 아닌 다른 것(동시성·마감·집계 정합성)을 검증할 수 있게 한다.
 *
 * <p>Mockito 스파이로 바꾸지 않고 하위 클래스를 쓴다. 접속 인원 방송 스케줄러가 1초마다 이 빈을 부르므로,
 * 테스트 스레드가 스텁을 만드는 사이에 스케줄러 호출이 끼어들면 스텁이 깨질 수 있기 때문이다.
 */
@TestConfiguration(proxyBeanMethods = false)
public class ConnectedAudience {

    @Bean
    @Primary
    EveryJoinedParticipant everyJoinedParticipant(JdbcClient jdbc) {
        return new EveryJoinedParticipant(jdbc);
    }

    /** 강연방에 입장한 청중 전원을 접속 중으로 돌려준다. 테스트가 정한 강연방은 정한 청중만 돌려준다. */
    public static class EveryJoinedParticipant extends RoomSubscriptions {
        private final JdbcClient jdbc;
        private final Map<Long, Set<Long>> fixed = new ConcurrentHashMap<>();

        EveryJoinedParticipant(JdbcClient jdbc) {
            this.jdbc = jdbc;
        }

        /** 이 강연방에 지금 접속 중인 청중을 정한다. */
        public void connect(long roomId, Set<Long> participantIds) {
            fixed.put(roomId, Set.copyOf(participantIds));
        }

        /** 테스트마다 정한 값을 비운다. */
        public void reset() {
            fixed.clear();
        }

        @Override
        public Set<Long> connectedParticipants(long roomId) {
            Set<Long> chosen = fixed.get(roomId);
            if (chosen != null) {
                return new HashSet<>(chosen);
            }
            return new HashSet<>(jdbc.sql("SELECT id FROM lecture_participants WHERE lecture_room_id = ?")
                    .param(roomId)
                    .query(Long.class)
                    .list());
        }
    }
}
