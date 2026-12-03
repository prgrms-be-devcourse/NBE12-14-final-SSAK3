import http from 'k6/http';
import ws from 'k6/ws';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// One room of the six-room production chat and poll measurement. The runner supplies the shared clock.
const BASE_URL = 'https://www.re-act.site';
const WS_URL = 'wss://www.re-act.site/ws';
const ORIGIN = BASE_URL;
const STOMP_HOST = 'www.re-act.site';
const JOIN_CODE = __ENV.JOIN_CODE;
const RUN_ID = __ENV.RUN_ID;
const EXPECTED_ROOM_ID = Number(__ENV.EXPECTED_ROOM_ID);
const REQUESTED_START = __ENV.START_AT_MS === undefined ? null : Number(__ENV.START_AT_MS);
const FIRST_POLL_TYPE = __ENV.FIRST_POLL_TYPE || '';
const VUS = 50;
const MESSAGES = 12;
const INTERVAL_SECONDS = 5;
const ROOM_SLOT = Number(__ENV.ROOM_SLOT);
const DRAIN_SECONDS = 10;

const EXPECTED_SENT = VUS * MESSAGES;
const EXPECTED_RECEIVED = VUS * MESSAGES * VUS;

const chatSent = new Counter('chat_sent');
const chatReceived = new Counter('chat_received');
const chatOwnReceived = new Counter('chat_own_received');
const chatSuccess = new Counter('chat_success');

const chatBroadcastDuration = new Trend(
    'chat_broadcast_duration',
    true
);

const pollSeen = new Counter('poll_seen');
const voteAttempts = new Counter('vote_attempts');
const votesSucceeded = new Counter('vote_success');
const votesFailed = new Counter('vote_failed');
const duplicatePolls = new Counter('duplicate_poll_events');
const invalidPolls = new Counter('invalid_poll_events');
const voteDuration = new Trend('vote_duration', true);
const pollTypes = ['GENERAL', 'UNDERSTANDING'];
const typeThresholds = {};
for (const type of pollTypes) {
    for (const name of ['poll_seen', 'vote_attempts', 'vote_success']) {
        typeThresholds[name + '{poll_type:' + type + '}'] = ['count==50'];
    }
    typeThresholds['vote_failed{poll_type:' + type + '}'] = ['count==0'];
    typeThresholds['vote_duration{poll_type:' + type + '}'] = ['min>=0'];
}

export const options = {
    maxRedirects: 0,
    summaryTrendStats: ['count', 'min', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
    systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
    scenarios: {
        chat_load: {
            executor: 'per-vu-iterations',
            vus: VUS,
            iterations: 1,
            maxDuration: `${Math.max(120, Math.ceil(((REQUESTED_START || 0) - Date.now()) / 1000) + 120) || 120}s`,
            gracefulStop: '5s',
        },
    },

    thresholds: {
        ...typeThresholds,
        duplicate_poll_events: ['count==0'], invalid_poll_events: ['count==0'],
        checks: ['rate==1'],
        http_req_failed: ['rate==0'],
        chat_sent: [`count==${EXPECTED_SENT}`],
        chat_received: [`count==${EXPECTED_RECEIVED}`],
        chat_own_received: [`count==${EXPECTED_SENT}`],
        chat_success: [`count==${VUS}`],
    },
};

export function setup() {
    if (!Number.isSafeInteger(EXPECTED_ROOM_ID) || EXPECTED_ROOM_ID < 1 ||
        !/^[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{12}$/.test(JOIN_CODE || '')) {
        throw new Error('Provide the expected test room ID and its 12-character invitation code.');
    }
    if (!pollTypes.includes(FIRST_POLL_TYPE) || !Number.isInteger(ROOM_SLOT) || ROOM_SLOT < 0 || ROOM_SLOT > 5) {
        throw new Error('Provide a valid first poll type and a room slot between 0 and 5.');
    }
    if (!Number.isSafeInteger(REQUESTED_START) || REQUESTED_START <= Date.now()) {
        throw new Error('START_AT_MS must be a future epoch timestamp in milliseconds.');
    }
    if (!/^[a-zA-Z0-9]{1,10}$/.test(RUN_ID || '')) {
        throw new Error('RUN_ID는 1~10자의 영문 또는 숫자여야 합니다.');
    }

    const response = http.get(
        `${BASE_URL}/api/v1/public/rooms/${JOIN_CODE}`, { tags: { name: 'lookup_test_room' } }
    );

    if (response.status !== 200) {
        throw new Error('강연방 조회 실패');
    }

    const room = response.json('data');

    // 채팅 전송은 LIVE 상태에서만 가능하다.
    if (room?.roomId !== EXPECTED_ROOM_ID || !room.canJoin || room.status !== 'LIVE') {
        throw new Error('LIVE 상태의 테스트 방이 필요합니다.');
    }

    const startAt = REQUESTED_START;
    if (startAt <= Date.now()) throw new Error('Start time passed during room verification.');
    console.log('MAIN300_START ' + JSON.stringify({ roomId: room.roomId, runId: RUN_ID, startAtMs: startAt }));
    return {
        roomId: room.roomId,

        // 모든 VU가 같은 전송 시작 시각을 사용한다.
        startAt,
    };
}

// STOMP 명령어, 헤더, 본문을 프레임으로 변환한다.
function stompFrame(command, headers = {}, body = '') {
    const lines = [
        command,
        ...Object.entries(headers).map(
            ([key, value]) => `${key}:${value}`
        ),
        '',
        '',
    ];

    return `${lines.join('\n')}${body}\x00`;
}

export default function (data) {
    const nickname = `k6-${RUN_ID}-${__VU}`;
    // Spread all 300 registrations across the first eight seconds before the shared start.
    sleep(((__VU - 1) * 6 + ROOM_SLOT) * 8 / 300);

    // 1. CSRF 토큰 발급
    const csrfResponse = http.get(
        `${BASE_URL}/api/v1/auth/csrf`
    );

    if (!check(csrfResponse, {
        'CSRF 발급 성공': (r) => r.status === 200,
    })) {
        return;
    }

    const csrf = csrfResponse.json('data');

    // 2. 신규 청중 입장
    const joinResponse = http.post(
        `${BASE_URL}/api/v1/public/rooms/${JOIN_CODE}/participants`,
        JSON.stringify({
            nickname: nickname,
            recordingNoticeVersion: '2026-12-02',
        }),
        {
            tags: { name: 'join_test_room' },
            headers: {
                'Content-Type': 'application/json',
                [csrf.headerName]: csrf.token,
                'Idempotency-Key': crypto.randomUUID(),
            },
        }
    );

    if (!check(joinResponse, {
        '신규 청중 입장 성공': (r) => r.status === 201,
    })) {
        return;
    }

    const participant = joinResponse.json('data');

    if (!check(participant, {
        '올바른 강연방 입장': (p) =>
            p.roomId === data.roomId,

        '닉네임 일치': (p) =>
            p.nickname === nickname,

        '참여자 ID 발급': (p) =>
            p.participantId > 0,
    })) {
        return;
    }

    // 3. 청중 세션 인증
    const meResponse = http.get(
        `${BASE_URL}/api/v1/rooms/${data.roomId}/participants/me`
    );

    if (!check(meResponse, {
        '청중 세션 인증 성공': (r) => r.status === 200,
    })) {
        return;
    }

    const me = meResponse.json('data');

    if (!check(me, {
        '참여자 ID 일치': (p) =>
            p.participantId === participant.participantId,

        '참여자 닉네임 일치': (p) =>
            p.nickname === nickname,
    })) {
        return;
    }

    // 4. STOMP 연결용 CSRF 토큰 발급
    const stompCsrfResponse = http.get(
        `${BASE_URL}/api/v1/auth/csrf`
    );

    if (!check(stompCsrfResponse, {
        'STOMP CSRF 발급 성공': (r) => r.status === 200,
    })) {
        return;
    }

    const stompCsrf = stompCsrfResponse.json('data');

    const polls = new Map();
    const usedPollIds = new Set();
    const chatSendOffsetsMs = [];
    const chatReceiveOffsetsMs = [];
    let invalidPollCount = 0;
    let duplicatePollCount = 0;
    duplicatePolls.add(0);
    invalidPolls.add(0);
    for (const type of pollTypes) votesFailed.add(0, { poll_type: type });

    function invalidPoll() {
        invalidPollCount++;
        invalidPolls.add(1);
    }

    function onPollCreated(socket, poll) {
        const seenAtMs = Date.now();
        if (!poll || poll.roomId !== data.roomId || !pollTypes.includes(poll.type) ||
            poll.question !== '[QA ' + RUN_ID + '] ' + (poll.type === 'GENERAL' ? '일반 투표' : '이해도 체크') ||
            !Number.isSafeInteger(poll.pollId) || poll.pollId < 1 || poll.status !== 'OPEN' ||
            seenAtMs < data.startAt || seenAtMs >= data.startAt + 60000) {
            invalidPoll();
            return;
        }
        if (polls.has(poll.type) || usedPollIds.has(poll.pollId)) {
            duplicatePollCount++;
            duplicatePolls.add(1);
            return;
        }
        const options = poll.options;
        if ((polls.size === 0 && FIRST_POLL_TYPE && poll.type !== FIRST_POLL_TYPE) ||
            !Array.isArray(options) || options.length < 2 || options.length > 5 ||
            options.some(o => !Number.isSafeInteger(o?.optionId) || o.optionId < 1) ||
            new Set(options.map(o => o.optionId)).size !== options.length ||
            (poll.type === 'UNDERSTANDING' && options.length !== 3)) {
            invalidPoll();
            return;
        }
        const pollRemaining = Date.parse(poll.closesAt) - Date.parse(poll.serverTime);
        if (!Number.isFinite(pollRemaining) || pollRemaining <= 0) { invalidPoll(); return; }
        const optionId = options[(__VU - 1) % options.length].optionId;
        const result = {
            type: poll.type, pollId: poll.pollId, optionId, seenAtMs,
            sentAtMs: null, completedAtMs: null, status: null, ok: false,
        };
        polls.set(poll.type, result);
        usedPollIds.add(poll.pollId);
        const tags = { poll_type: poll.type };
        pollSeen.add(1, tags);
        // Spread participant PUTs over four seconds while chat continues in every room.
        socket.setTimeout(() => {
            const sent = Date.now();
            if (sent >= seenAtMs + Math.min(pollRemaining, 15000) || sent >= data.startAt + 60000) {
                votesFailed.add(1, tags);
                return;
            }
            result.sentAtMs = sent;
            voteAttempts.add(1, tags);
            const response = http.put(
                BASE_URL + '/api/v1/rooms/' + data.roomId + '/polls/' + poll.pollId + '/responses/me',
                JSON.stringify({ optionId }), {
                    jar: http.cookieJar(), redirects: 0, timeout: '10s',
                    headers: { 'Content-Type': 'application/json', [stompCsrf.headerName]: stompCsrf.token },
                    tags: { name: 'participant_vote', ...tags },
                });
            result.completedAtMs = Date.now();
            result.status = response.status;
            voteDuration.add(response.timings.duration, tags);
            let body;
            try { body = response.json('data'); } catch { /* The status and failed vote are recorded below. */ }
            result.ok = response.status === 200 && body?.pollId === poll.pollId &&
                body.participantId === participant.participantId && body.optionId === optionId &&
                body.changed === true && result.completedAtMs <= seenAtMs + 15000 &&
                result.completedAtMs <= data.startAt + 60000;
            (result.ok ? votesSucceeded : votesFailed).add(1, tags);
        }, Math.max(1, Math.floor((__VU - 1) * 4000 / VUS)));
    }

    let connected = false;
    let subscribeSent = false;
    let completed = false;
    let connectionError = false;

    let sentCount = 0;
    let ownReceivedCount = 0;
    let duplicateCount = 0;
    let invalidCount = 0;

    // 송신자와 메시지 순번을 기준으로 중복 수신을 검사한다.
    const receivedKeys = new Set();

    // 서버가 발급한 메시지 ID의 중복도 확인한다.
    const receivedMessageIds = new Set();

    const expectedPerParticipant = VUS * MESSAGES;

    const endAt =
        data.startAt
        + MESSAGES * INTERVAL_SECONDS * 1000
        + DRAIN_SECONDS * 1000;

    // 5. WebSocket 연결
    const response = ws.connect(
        WS_URL,
        {
            jar: http.cookieJar(),
            headers: {
                Origin: ORIGIN,
                'Sec-WebSocket-Protocol': 'v12.stomp',
            },
        },
        function (socket) {
            socket.on('open', function () {
                socket.send(
                    stompFrame('CONNECT', {
                        'accept-version': '1.2',
                        host: STOMP_HOST,
                        'heart-beat': '0,0',
                        'X-Chat-Role': 'PARTICIPANT',
                        [stompCsrf.headerName]: stompCsrf.token,
                    })
                );
            });

            socket.on('message', function (message) {
                const frames = message.split('\x00');

                for (const rawFrame of frames) {
                    const frame = rawFrame.trimStart();

                    if (!frame) {
                        continue;
                    }

                    const command = frame
                        .split('\n')[0]
                        .trim();

                    // STOMP 인증 완료 후 채팅 채널을 구독한다.
                    if (command === 'CONNECTED' && !connected) {
                        connected = true;

                        if (Date.now() >= data.startAt) {
                            connectionError = true;

                            console.error(
                                `VU ${__VU}: 연결 준비 시간 초과`
                            );

                            socket.close();
                            return;
                        }

                        socket.send(
                            stompFrame('SUBSCRIBE', {
                                id: 'chat',
                                destination:
                                    `/topic/rooms/${data.roomId}/chat`,
                                ack: 'auto',
                                'X-Chat-Role': 'PARTICIPANT',
                            })
                        );

                        socket.send(
                            stompFrame('SUBSCRIBE', {
                                id: 'errors',
                                destination: '/user/queue/errors',
                                ack: 'auto',
                            })
                        );

                        socket.send(stompFrame('SUBSCRIBE', {
                            id: 'polls', destination: '/topic/rooms/' + data.roomId + '/polls',
                            ack: 'auto', 'X-Chat-Role': 'PARTICIPANT',
                        }));
                        subscribeSent = true;
                        console.log('MAIN300_VU_READY ' + JSON.stringify({
                            roomId: data.roomId, runId: RUN_ID, vu: __VU, startAtMs: data.startAt,
                        }));

                        // 청중별 전송 시점을 분산한다.
                        const offset = Math.floor(
                            ((__VU - 1) / VUS)
                            * INTERVAL_SECONDS * 1000
                        );

                        // 6. 지정된 횟수만큼 채팅을 전송한다.
                        for (let seq = 1; seq <= MESSAGES; seq++) {
                            const sendAt =
                                data.startAt
                                + offset
                                + (seq - 1)
                                * INTERVAL_SECONDS * 1000;

                            socket.setTimeout(function () {
                                // 실행 ID, 송신자, 순번, 전송 시각을
                                // 메시지 본문에 포함한다.
                                const sentAt = Date.now();
                                const content =
                                    `k6-${RUN_ID}|${__VU}|${seq}|${sentAt}`;

                                socket.send(
                                    stompFrame(
                                        'SEND',
                                        {
                                            destination:
                                                `/app/rooms/${data.roomId}/chat`,
                                            'content-type': 'application/json',
                                            'X-Chat-Role': 'PARTICIPANT',
                                            'X-Chat-Attempt': crypto.randomUUID(),
                                        },
                                        JSON.stringify({
                                            content: content,
                                        })
                                    )
                                );

                                chatSendOffsetsMs.push(sentAt - data.startAt);
                                sentCount++;
                                chatSent.add(1);

                            }, Math.max(1, sendAt - Date.now()));
                        }

                        // 마지막 메시지 전송 후에도 일정 시간 수신을 기다린다.
                        socket.setTimeout(function () {
                            completed = true;

                            socket.send(
                                stompFrame('DISCONNECT')
                            );

                            socket.close();

                        }, Math.max(1, endAt - Date.now()));
                    }

                    // 7. 서버에서 전달한 메시지를 검증한다.
                    if (command === 'MESSAGE') {
                        const separator = /\r?\n\r?\n/.exec(frame);

                        if (!separator) {
                            invalidCount++;
                            continue;
                        }

                        const body = frame.substring(
                            separator.index + separator[0].length
                        );

                        let event;

                        try {
                            event = JSON.parse(body);
                        } catch (error) {
                            invalidCount++;
                            continue;
                        }

                        // 개인 오류 채널에서 수신한 오류
                        if (event.type === 'ERROR') {
                            connectionError = true;

                            console.error(
                                `VU ${__VU}: 채팅 오류 ${event.code}`
                            );

                            continue;
                        }

                        if (event?.type === 'POLL_CREATED') {
                            const expectedDestination = '/topic/rooms/' + data.roomId + '/polls';
                            const frameHeaders = frame.slice(0, separator.index).split(/\r?\n/);
                            if (!frameHeaders.includes('destination:' + expectedDestination)) invalidPoll();
                            else onPollCreated(socket, event.data);
                            continue;
                        }
                        if (event.type !== 'CHAT_BATCH') {
                            continue;
                        }

                        if (event.data?.roomId !== data.roomId || !Array.isArray(event.data.messages)) {
                            invalidCount++;
                            continue;
                        }

                        for (const chat of event.data.messages) {
                            // 이번 테스트에서 생성한 메시지만 확인한다.
                            if (typeof chat?.content !== 'string' || !chat.content.startsWith(`k6-${RUN_ID}|`)) {
                                invalidCount++;
                                continue;
                            }

                            const parts = chat.content.split('|');

                            const senderVu = Number(parts[1]);
                            const sequence = Number(parts[2]);
                            const sentAt = Number(parts[3]);
                            const latency = Date.now() - sentAt;

                            const expectedNickname =
                                `k6-${RUN_ID}-${senderVu}`;

                            // 강연방, 송신자, 순번, 메시지 ID를 검증한다.
                            const valid =
                                parts.length === 4
                                && chat.roomId === data.roomId
                                && chat.messageId > 0
                                && chat.sender?.type === 'PARTICIPANT'
                                && chat.sender?.name === expectedNickname
                                && chat.sender?.id > 0
                                && Number.isInteger(senderVu)
                                && senderVu >= 1
                                && senderVu <= VUS
                                && Number.isInteger(sequence)
                                && sequence >= 1
                                && sequence <= MESSAGES
                                && Number.isFinite(latency)
                                && latency >= 0
                                && (
                                    senderVu !== __VU
                                    || chat.sender.id === participant.participantId
                                );

                            if (!valid) {
                                invalidCount++;
                                continue;
                            }

                            const key = `${senderVu}-${sequence}`;

                            // 동일한 메시지를 두 번 수신했는지 검사한다.
                            if (
                                receivedKeys.has(key)
                                || receivedMessageIds.has(chat.messageId)
                            ) {
                                duplicateCount++;
                                continue;
                            }

                            receivedKeys.add(key);
                            receivedMessageIds.add(chat.messageId);

                            chatReceived.add(1);
                            chatBroadcastDuration.add(latency);
                            chatReceiveOffsetsMs.push(sentAt + latency - data.startAt);

                            // 본인이 전송한 메시지도 수신하는지 확인한다.
                            if (senderVu === __VU) {
                                ownReceivedCount++;
                                chatOwnReceived.add(1);
                            }
                        }
                    }

                    if (command === 'ERROR') {
                        connectionError = true;

                        console.error(
                            `VU ${__VU}: STOMP 오류 발생`
                        );

                        socket.close();
                        return;
                    }
                }
            });

            socket.on('error', function () {
                connectionError = true;

                console.error(
                    `VU ${__VU}: WebSocket 오류 발생`
                );
            });

            // STOMP 인증 시간 초과 처리
            socket.setTimeout(function () {
                if (!connected) {
                    connectionError = true;

                    console.error(
                        `VU ${__VU}: STOMP 연결 시간 초과`
                    );

                    socket.close();
                }
            }, 10000);
        }
    );

    // 8. 최종 메시지 전송 및 수신 정합성을 검증한다.
    const success = check(response, {
        'WebSocket 핸드셰이크 성공': (r) =>
            r && r.status === 101,

        'STOMP 연결 성공': () =>
            connected,

        '채팅 및 오류 채널 구독 요청 완료': () =>
            subscribeSent,

        '지정된 테스트 시간 완료': () =>
            completed,

        '예상 메시지 전송 건수 일치': () =>
            sentCount === MESSAGES,

        '전체 메시지 수신 건수 일치': () =>
            receivedKeys.size === expectedPerParticipant,

        '본인 메시지 수신 건수 일치': () =>
            ownReceivedCount === MESSAGES,

        '다른 청중 메시지 수신 건수 일치': () =>
            receivedKeys.size - ownReceivedCount
            === (VUS - 1) * MESSAGES,

        '두 투표 유형에 각각 한 번 응답하고 성공': () =>
            polls.size === 2 && usedPollIds.size === 2 && [...polls.values()].every(poll => poll.ok),
        '중복 또는 잘못된 투표 이벤트 없음': () => duplicatePollCount === 0 && invalidPollCount === 0,
        '채팅 전송 60초 안에 완료': () => chatSendOffsetsMs.length === MESSAGES &&
            chatSendOffsetsMs.every(offset => offset >= 0 && offset < 60000),

        '메시지 중복 수신 없음': () =>
            duplicateCount === 0,

        '잘못된 메시지 수신 없음': () =>
            invalidCount === 0,

        'WebSocket 및 STOMP 오류 없음': () =>
            !connectionError,
    });

    console.log('MAIN300_VU_RESULT ' + JSON.stringify({
        roomId: data.roomId, runId: RUN_ID, vu: __VU, participantId: participant.participantId,
        startAtMs: data.startAt, chatSendOffsetsMs, chatReceiveOffsetsMs,
        missingChat: expectedPerParticipant - receivedKeys.size, duplicateChat: duplicateCount,
        invalidChat: invalidCount, duplicatePollCount, invalidPollCount,
        polls: [...polls.values()], passed: success,
    }));
    if (success) {
        chatSuccess.add(1);
    } else {
        console.error(
            `VU ${__VU}: `
            + `전송=${sentCount}/${MESSAGES}, `
            + `수신=${receivedKeys.size}/${expectedPerParticipant}, `
            + `중복=${duplicateCount}, `
            + `잘못된 메시지=${invalidCount}`
        );
    }
}
