import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const EMAIL = __ENV.LOGIN_EMAIL;
const RATE = Number(__ENV.RATE || 5);

const unauthorized = new Counter('login_401');
const limited = new Counter('login_429');
const unexpected = new Counter('login_unexpected');

const unauthorizedDuration = new Trend('login_401_duration', true);
const limitedDuration = new Trend('login_429_duration', true);

export const options = {
    scenarios: {
        login: {
            executor: 'constant-arrival-rate',
            rate: RATE,
            timeUnit: '1s',
            duration: __ENV.DURATION || '30s',
            preAllocatedVUs: 10,
            maxVUs: 30,
        },
    },
    thresholds: {
        login_unexpected: ['count==0'],
        dropped_iterations: ['count==0'],
        checks: ['rate==1'],
    },
};

export function setup() {
    if (!EMAIL) {
        throw new Error('LOGIN_EMAIL을 설정해야 합니다.');
    }

    if (http.get(`${BASE_URL}/actuator/health`).status !== 200) {
        throw new Error('백엔드 서버 상태를 확인하세요.');
    }
}

export default function () {
    const csrfResponse = http.get(
        `${BASE_URL}/api/v1/auth/csrf`,
        { tags: { name: 'csrf' } }
    );

    if (!check(csrfResponse, {
        'CSRF 발급 성공': (r) => r.status === 200,
    })) {
        return;
    }

    const csrf = csrfResponse.json('data');

    const response = http.post(
        `${BASE_URL}/api/v1/auth/login`,
        JSON.stringify({
            email: EMAIL,
            password: 'InvalidLoadTestPassword123!',
        }),
        {
            headers: {
                'Content-Type': 'application/json',
                [csrf.headerName]: csrf.token,
            },
            tags: { name: 'password_login' },
            responseCallback: http.expectedStatuses(401, 429),
        }
    );

    unauthorized.add(response.status === 401 ? 1 : 0);
    limited.add(response.status === 429 ? 1 : 0);
    unexpected.add(
        [401, 429].includes(response.status) ? 0 : 1
    );

    if (response.status === 401) {
        unauthorizedDuration.add(response.timings.duration);
    } else if (response.status === 429) {
        limitedDuration.add(response.timings.duration);
    }

    check(response, {
        '정상적인 인증 실패 또는 제한 응답':
            (r) => [401, 429].includes(r.status),
    });
}
