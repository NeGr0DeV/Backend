// Нагрузочный тест payments на k6 (https://k6.io).
//
//   k6 run loadtest/transfers.js
//   k6 run -e BASE_URL=http://payments.my-namespace:8080 loadtest/transfers.js
//
// Пороги (thresholds) взяты из docs/slo.md. Если хоть один порог нарушен,
// k6 завершится с ненулевым кодом — тест «красный».
//
// Сценарии:
//   create_transfers  — постоянный поток новых переводов (основная нагрузка);
//   retries           — клиенты, которые повторяют запрос с тем же ключом (идемпотентность);
//   status_polling    — опрос статуса переводов.

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';
import { uuidv4 } from 'https://jslib.k6.io/k6-utils/1.4.0/index.js';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
// Демо-пользователь заглушки accounts: ему принадлежит любой счёт
const USER = __ENV.USER_ID || '11111111-1111-1111-1111-111111111111';

// Время от создания перевода до итогового статуса (наш собственный замер)
const endToEnd = new Trend('transfer_end_to_end', true);
const notFinished = new Counter('transfer_not_finished');
const duplicates = new Counter('idempotency_duplicates');

export const options = {
    scenarios: {
        create_transfers: {
            executor: 'constant-arrival-rate',
            rate: Number(__ENV.RATE || 50),       // переводов в секунду
            timeUnit: '1s',
            duration: __ENV.DURATION || '2m',
            preAllocatedVUs: 50,
            maxVUs: 200,
            exec: 'createAndWait',
        },
        retries: {
            executor: 'constant-arrival-rate',
            rate: 5,
            timeUnit: '1s',
            duration: __ENV.DURATION || '2m',
            preAllocatedVUs: 10,
            exec: 'retrySameKey',
        },
    },
    thresholds: {
        // SLO: POST /transfers p99 < 200 мс
        'http_req_duration{name:create}': ['p(99)<200'],
        // SLO: GET /transfers/{id} p99 < 100 мс
        'http_req_duration{name:status}': ['p(99)<100'],
        // SLO: 99% переводов завершаются за 5 с
        'transfer_end_to_end': ['p(99)<5000'],
        // Ошибок 5xx почти нет
        'http_req_failed': ['rate<0.001'],
        // Повтор с тем же ключом не должен создать второй перевод
        'idempotency_duplicates': ['count==0'],
    },
};

function headers(key) {
    return {
        'Content-Type': 'application/json',
        'user_id': USER,
        'Idempotency-Key': key,
    };
}

function newTransferBody() {
    return JSON.stringify({
        fromAccountId: uuidv4(),
        toAccountId: uuidv4(),
        amount: 1000 + Math.floor(Math.random() * 100000),
    });
}

function create(key, body) {
    return http.post(`${BASE_URL}/api/v1/transfers`, body, {
        headers: headers(key),
        tags: { name: 'create' },
    });
}

function getStatus(id) {
    return http.get(`${BASE_URL}/api/v1/transfers/${id}`, {
        headers: { 'user_id': USER },
        tags: { name: 'status' },
    });
}

// Создать перевод и дождаться итогового статуса
export function createAndWait() {
    const started = Date.now();
    const res = create(uuidv4(), newTransferBody());
    if (!check(res, { 'create: 202': (r) => r.status === 202 })) {
        return;
    }
    const id = res.json('id');

    for (let i = 0; i < 50; i++) {
        sleep(0.1);
        const st = getStatus(id);
        check(st, { 'status: 200': (r) => r.status === 200 });
        const status = st.json('status');
        if (status !== 'PROCESSING') {
            endToEnd.add(Date.now() - started);
            check(st, { 'transfer completed': () => status === 'COMPLETED' });
            return;
        }
    }
    notFinished.add(1);
}

// Повторная отправка: тот же ключ и тело должны вернуть тот же перевод
export function retrySameKey() {
    const key = uuidv4();
    const body = newTransferBody();
    const first = create(key, body);
    const second = create(key, body);
    check(second, { 'retry: 202': (r) => r.status === 202 });
    if (first.status === 202 && second.status === 202 && first.json('id') !== second.json('id')) {
        duplicates.add(1);
    }
}
