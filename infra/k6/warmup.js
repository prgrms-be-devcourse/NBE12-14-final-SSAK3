import http from 'k6/http';
import ws from 'k6/ws';
import { check, sleep } from 'k6';

// 기본 실행 환경은 로컬이며 운영 실행은 명시적인 설정을 요구한다.
const PRODUCTION = __ENV.WARMUP_PRODUCTION === 'true';
const BASE_URL = __ENV.WARMUP_BASE_URL || 'http://localhost:8080';
const API = BASE_URL + '/api/v1';
const WS_URL = BASE_URL.replace(/^http/, 'ws') + '/ws';
const ORIGIN = PRODUCTION ? BASE_URL : 'http://localhost:5173';
const EXPECTED_USER_ID = Number(__ENV.WARMUP_EXPECTED_USER_ID || 0);

const EMAIL = __ENV.WARMUP_EMAIL || '';
const PASSWORD = __ENV.WARMUP_PASSWORD || '';
const RUN_ID = String(Date.now());
const TITLE = `WARMUP-${RUN_ID}`;
const ROUNDS = 6;
const NOTICE_VERSION = '2026-12-02';
const WITHDRAWAL_ATTEMPTS = 3;

export const options = {
    scenarios: {
        warmup: {
            executor: 'per-vu-iterations',
            vus: 1,
            iterations: 1,
            maxDuration: '5m',
        },
    },
    thresholds: {
        checks: ['rate==1'],
    },
};

function requireCheck(condition, name) {
    if (!check(condition, { [name]: (value) => value === true })) {
        throw new Error(name);
    }
}

function errorCode(response) {
    try {
        return response.json('code') || 'UNKNOWN';
    } catch (error) {
        return 'UNKNOWN';
    }
}

function request(jar, role, token, method, path, body, status) {
    const headers = {
        'Content-Type': 'application/json',
    };

    if (role) headers['X-Chat-Role'] = role;
    if (token) headers[token.headerName] = token.token;

    const response = http.request(
        method,
        API + path,
        body === null ? null : JSON.stringify(body),
        {
            jar,
            headers,
            timeout: '10s',
            redirects: 0,
        }
    );

    const message = response.status === status
        ? `${method} ${path}: expected ${status}, received ${response.status}`
        : `${method} ${path}: expected ${status}, received ${response.status}, code=${errorCode(response)}`;

    requireCheck(response.status === status, message);

    if (status === 202 || status === 204 || status === 404) {
        return null;
    }

    return response.json('data');
}

function csrf(jar) {
    return request(
        jar, null, null, 'GET',
        '/auth/csrf', null, 200
    );
}

function login() {
    const jar = new http.CookieJar();

    const user = request(
        jar, 'HOST', csrf(jar), 'POST',
        '/auth/login',
        { email: EMAIL, password: PASSWORD },
        200
    );

    requireCheck(
        user.authenticated === true &&
        user.email.toLowerCase() === EMAIL.toLowerCase() &&
        (!PRODUCTION || user.userId === EXPECTED_USER_ID),
        '예열 전용 계정 로그인'
    );

    return {
        jar,
        token: csrf(jar),
        userId: user.userId,
    };
}

function hostRequest(host, method, path, body, status) {
    return request(
        host.jar, 'HOST', host.token,
        method, path, body, status
    );
}

function withdrawalPreview(host) {
    return hostRequest(
        host, 'GET',
        '/auth/me/withdrawal', null, 200
    );
}

function roomCount(preview) {
    return preview.readyCount +
        preview.liveCount +
        preview.endedCount;
}

function join(room, round) {
    const jar = new http.CookieJar();
    const token = csrf(jar);

    const response = http.post(
        `${API}/public/rooms/${room.joinCode}/participants`,
        JSON.stringify({
            nickname: `warmup-${round}`,
            recordingNoticeVersion: NOTICE_VERSION,
        }),
        {
            jar,
            headers: {
                'Content-Type': 'application/json',
                'X-Chat-Role': 'PARTICIPANT',
                [token.headerName]: token.token,
                'Idempotency-Key': crypto.randomUUID(),
            },
            timeout: '10s',
            redirects: 0,
        }
    );

    requireCheck(response.status === 201, '청중 입장 성공');

    const member = response.json('data');

    requireCheck(
        member.roomId === room.roomId,
        '예열 강연방 입장 확인'
    );

    return {
        jar,
        token: csrf(jar),
        participantId: member.participantId,
    };
}

function cookieHeader(jar) {
    const cookies = jar.cookiesForURL(BASE_URL + '/');

    return Object.keys(cookies)
        .map((name) => `${name}=${cookies[name][0]}`)
        .join('; ');
}

function stomp(command, headers, body = '') {
    const lines = Object.entries(headers)
        .map(([key, value]) => `${key}:${value}`);

    return `${command}\n${lines.join('\n')}\n\n${body}\0`;
}

function parseFrame(raw) {
    const text = raw.trimStart();
    const split = text.indexOf('\n\n');

    if (split < 0) return null;

    const [command, ...lines] = text.slice(0, split).split('\n');
    const headers = {};

    for (const line of lines) {
        const i = line.indexOf(':');

        if (i > 0) {
            headers[line.slice(0, i)] = line.slice(i + 1);
        }
    }

    return {
        command,
        headers,
        body: text.slice(split + 2),
    };
}

function vote(host, participant, room, round) {
    const path = `/rooms/${room.roomId}/polls`;

    const poll = hostRequest(
        host, 'POST', path,
        {
            type: 'GENERAL',
            question: `WARMUP-${round}`,
            options: ['선택 1', '선택 2'],
            durationSeconds: 30,
        },
        201
    );

    const optionId = poll.options[0].optionId;

    const result = request(
        participant.jar,
        'PARTICIPANT',
        participant.token,
        'PUT',
        `${path}/${poll.pollId}/responses/me`,
        { optionId },
        200
    );

    requireCheck(
        result.pollId === poll.pollId &&
        result.optionId === optionId &&
        result.participantId === participant.participantId,
        '투표 응답 데이터 확인'
    );

    hostRequest(
        host, 'POST',
        `${path}/${poll.pollId}/close`,
        {},
        200
    );
}

function warmupRound(host, room, round) {
    const participant = join(room, round);
    const path = `/rooms/${room.roomId}`;
    const content = `${TITLE}-chat-${round}`;

    let connected = false;
    let received = false;
    let voted = false;
    let failure = null;

    const response = ws.connect(
        WS_URL,
        {
            headers: {
                Cookie: cookieHeader(participant.jar),
                Origin: ORIGIN,
                'Sec-WebSocket-Protocol': 'v12.stomp',
            },
        },
        (socket) => {
            function finishIfComplete() {
                if (received && voted) socket.close();
            }

            socket.on('open', () => {
                socket.send(stomp('CONNECT', {
                    'accept-version': '1.2',
                    'heart-beat': '0,0',
                    'X-Chat-Role': 'PARTICIPANT',
                    [participant.token.headerName]: participant.token.token,
                }));
            });

            socket.on('message', (raw) => {
                try {
                    for (const part of String(raw).split('\0')) {
                        const frame = parseFrame(part);

                        if (!frame) continue;

                        if (frame.command === 'CONNECTED' && !connected) {
                            connected = true;

                            socket.send(stomp('SUBSCRIBE', {
                                id: 'chat',
                                destination: `/topic${path}/chat`,
                                ack: 'auto',
                                'X-Chat-Role': 'PARTICIPANT',
                            }));

                            socket.send(stomp('SUBSCRIBE', {
                                id: 'polls',
                                destination: `/topic${path}/polls`,
                                ack: 'auto',
                                'X-Chat-Role': 'PARTICIPANT',
                            }));

                            socket.send(stomp('SUBSCRIBE', {
                                id: 'errors',
                                destination: '/user/queue/errors',
                            }));

                            socket.setTimeout(() => {
                                try {
                                    socket.send(stomp('SEND', {
                                        destination: `/app${path}/chat`,
                                        'content-type': 'application/json',
                                        'X-Chat-Role': 'PARTICIPANT',
                                        'X-Chat-Attempt': crypto.randomUUID(),
                                    }, JSON.stringify({ content })));

                                    vote(host, participant, room, round);

                                    voted = true;
                                    finishIfComplete();
                                } catch (error) {
                                    failure = error;
                                    socket.close();
                                }
                            }, 500);

                            continue;
                        }

                        if (frame.command === 'ERROR') {
                            throw new Error('STOMP ERROR');
                        }

                        if (frame.command !== 'MESSAGE') continue;

                        if (frame.headers.destination === '/user/queue/errors') {
                            throw new Error('STOMP 요청 오류');
                        }

                        const event = JSON.parse(frame.body);

                        for (const message of event.data?.messages || []) {
                            if (message.content === content &&
                                message.roomId === room.roomId) {
                                received = true;
                            }
                        }

                        finishIfComplete();
                    }
                } catch (error) {
                    failure = error;
                    socket.close();
                }
            });

            socket.on('error', () => {
                failure = new Error('WebSocket 연결 오류');
                socket.close();
            });

            socket.setTimeout(() => {
                failure = new Error('예열 회차 시간 초과');
                socket.close();
            }, 20000);
        }
    );

    requireCheck(
        response && response.status === 101,
        'WebSocket 연결 성공'
    );

    if (failure) throw failure;

    requireCheck(connected, 'STOMP 연결 성공');
    requireCheck(received, '채팅 전송 및 수신 성공');
    requireCheck(voted, '투표 생성·응답·마감 성공');

    console.log(`예열 ${round}/${ROUNDS} 완료`);
}

function withdraw(host, room) {
    const path = `/rooms/${room.roomId}`;

    for (let attempt = 1; attempt <= WITHDRAWAL_ATTEMPTS; attempt++) {
        const detail = hostRequest(
            host, 'GET', path, null, 200
        );

        requireCheck(
            detail.roomId === room.roomId &&
            detail.title === TITLE &&
            (detail.status === 'READY' || detail.status === 'ENDED'),
            '탈퇴 요청 전 정리 대상 강연방 확인'
        );

        const preview = withdrawalPreview(host);

        requireCheck(
            preview.socialProvider === null &&
            preview.liveCount === 0 &&
            roomCount(preview) === 1 &&
            !!preview.confirmationToken,
            '일회용 계정 삭제 범위 확인'
        );

        // 운영 예열에서는 보고서가 생성되지 않아야 한다.
        // 검증 실패를 기록하되 회원 탈퇴는 계속 진행한다.
        check(preview.reportCount, {
            '예열 보고서 생성 여부 확인': (count) =>
                PRODUCTION ? count === 0 : count >= 0 && count <= 1,
        });

        host.token = csrf(host.jar);

        const response = http.post(
            `${API}/auth/me/withdrawal`,
            JSON.stringify({
                confirmationToken: preview.confirmationToken,
                password: PASSWORD,
            }),
            {
                jar: host.jar,
                headers: {
                    'Content-Type': 'application/json',
                    'X-Chat-Role': 'HOST',
                    [host.token.headerName]: host.token.token,
                },
                timeout: '10s',
                redirects: 0,
            }
        );

        if (response.status === 202) {
            requireCheck(true, '예열 전용 계정 탈퇴 성공');
            return;
        }

        const code = errorCode(response);

        // 비동기 보고서 접수로 삭제 범위가 변경된 경우에만 재확인한다.
        if (response.status === 409 &&
            code === 'WITHDRAWAL_CHANGED' &&
            attempt < WITHDRAWAL_ATTEMPTS) {
            console.warn(
                `탈퇴 대상 변경: ${attempt}/${WITHDRAWAL_ATTEMPTS}, 삭제 범위 재확인`
            );

            sleep(1);
            continue;
        }

        requireCheck(
            false,
            `POST /auth/me/withdrawal: expected 202, received ${response.status}, code=${code}`
        );
    }
}

function cleanup(host, room) {
    // 이번 실행에서 생성한 방과 계정의 삭제 범위를 확인한다.
    const path = `/rooms/${room.roomId}`;

    const detail = hostRequest(
        host, 'GET', path, null, 200
    );

    requireCheck(
        detail.roomId === room.roomId &&
        detail.title === TITLE,
        '정리 대상 강연방 확인'
    );

    if (detail.status === 'LIVE') {
        hostRequest(
            host, 'POST', `${path}/end`, {}, 200
        );
    }

    withdraw(host, room);

    request(
        new http.CookieJar(),
        null,
        null,
        'GET',
        `/public/rooms/${room.joinCode}`,
        null,
        404
    );

    console.log(`예열 계정 및 강연방 정리 완료: roomId=${room.roomId}`);
}

export default function () {
    let host = null;
    let room = null;

    try {
        requireCheck(
            /^warmup-[a-z0-9-]+@example\.test$/.test(EMAIL) &&
            PASSWORD.length > 0,
            '일회용 예열 계정 환경변수 확인'
        );

        requireCheck(
            PRODUCTION
                ? BASE_URL === 'https://www.re-act.site' &&
                Number.isSafeInteger(EXPECTED_USER_ID) &&
                EXPECTED_USER_ID > 0
                : BASE_URL === 'http://localhost:8080',
            '예열 실행 환경 확인'
        );

        host = login();

        const preview = withdrawalPreview(host);

        requireCheck(
            roomCount(preview) === 0 &&
            preview.reportCount === 0 &&
            preview.socialProvider === null,
            '기존 데이터가 없는 일회용 계정 확인'
        );

        room = hostRequest(
            host, 'POST', '/rooms',
            {
                title: TITLE,
                description: 'JVM 예열 검증 전용',
            },
            201
        );

        requireCheck(
            room.title === TITLE &&
            room.status === 'READY',
            '예열 강연방 생성 확인'
        );

        console.log(`예열 시작: roomId=${room.roomId}`);

        hostRequest(
            host, 'POST',
            `/rooms/${room.roomId}/start`,
            {},
            200
        );

        for (let round = 1; round <= ROUNDS; round++) {
            if (round > 1) {
                const nextHost = login();

                requireCheck(
                    nextHost.userId === host.userId,
                    '예열 계정 일치 확인'
                );

                host = nextHost;
            }

            warmupRound(host, room, round);
            sleep(10);
        }
    } catch (error) {
        check(false, { '예열 정상 완료': (value) => value });
        console.error(`예열 실패: ${error.message}`);
    } finally {
        if (host && room) {
            try {
                cleanup(host, room);
            } catch (error) {
                check(false, { '예열 데이터 정리': (value) => value });
                console.error(`정리 실패: roomId=${room.roomId}, ${error.message}`);
            }
        }
    }
}
