# Межсервисные контракты (предложение payments)

Требования не задают контракты между сервисами: их нужно согласовать с командами.
Ниже то, что **payments ожидает** от соседей и что **отдаёт** сам.
Если соседняя команда сделает иначе, в коде payments меняется только адаптер
(`adapter/accounts`, `adapter/antifraud`): сценарии перевода работают через интерфейсы
`AccountsPort` и `AntifraudPort`.

Общие правила:
- все id — UUID; суммы — целые копейки (`long`);
- каждый изменяющий запрос несёт `operationId` (в теле и в заголовке `Idempotency-Key`).
  Повтор с тем же `operationId` не проводит операцию второй раз и возвращает тот же результат;
- трейс передаётся заголовком `traceparent` (W3C), его ставит Spring автоматически.

## Что payments нужно от accounts

| Метод | Запрос | Ответ |
|---|---|---|
| `GET /api/v1/accounts/{accountId}` | — | `200 {"id","ownerId","status": "CREATED"/"ACTIVE"/"BLOCKED"/"CLOSED"}` или `404` |
| `POST /api/v1/accounts/{accountId}/reserves` | `{"operationId","amount"}` | операция (см. ниже) |
| `POST /api/v1/reserves/{reserveOperationId}/commit` | `{"operationId"}` | операция |
| `POST /api/v1/reserves/{reserveOperationId}/cancel` | `{"operationId"}` | операция |
| `POST /api/v1/accounts/{accountId}/credits` | `{"operationId","amount"}` | операция |
| `GET /api/v1/operations/{operationId}` | — | операция или `404`, если такой операции не было |

Ответ «операция»:

```json
{ "operationId": "…", "status": "SUCCEEDED" }
{ "operationId": "…", "status": "REJECTED", "code": "INSUFFICIENT_FUNDS" }
```

Бизнес-отказ можно вернуть и как `409`/`422` с телом `{"code": "...", "message": "..."}`.
Любой `5xx`, `429` и таймаут payments считает «результат неизвестен» и выясняет его
через `GET /api/v1/operations/{operationId}`.

Коды отказов, которые payments понимает: `INSUFFICIENT_FUNDS`, `ACCOUNT_NOT_FOUND`,
`ACCOUNT_BLOCKED`, `ACCOUNT_CLOSED`, `ACCOUNT_NOT_ACTIVE`, `RESERVE_NOT_FOUND`,
`RESERVE_EXPIRED`, `RESERVE_CANCELLED`, `RESERVE_ALREADY_COMMITTED`.

Важно для accounts:
- `reserveOperationId` — это `operationId`, с которым создавался резерв;
- отмена уже подтверждённого резерва должна вернуть `RESERVE_ALREADY_COMMITTED`
  (payments тогда вернёт деньги), а подтверждение отменённого — `RESERVE_CANCELLED`;
- TTL резерва должен быть больше `TRANSFER_DEADLINE` payments (по умолчанию 30 с).

## Что payments нужно от antifraud

`POST /api/v1/checks`

```json
{ "transactionId": "<id перевода>", "userId": "…", "fromAccountId": "…", "toAccountId": "…", "amount": 150000 }
```

Ответ: `200 {"decision": "ALLOW"/"DENY", "reasons": ["…"]}`.

`transactionId` = id перевода, поэтому повторный запрос по тому же переводу antifraud
узнаёт и не считает новой транзакцией. payments ждёт ответа не дольше 300 мс.

## Что payments публикует (RabbitMQ)

Exchange `payments.events` (тип topic, durable). Ключи маршрутизации:

| routing key | Когда |
|---|---|
| `transfer.completed` | деньги зачислены получателю |
| `transfer.rejected` | перевод отклонён, деньги не списывались |
| `transfer.refunded` | деньги были списаны, зачислить не удалось, они вернулись отправителю |

Свойства сообщения: `message_id` = `eventId`, `type` = тип события, `content_type` = `application/json`, persistent.

```json
{
  "eventId": "6f1c…",
  "eventType": "TransferCompleted",
  "occurredAt": "2026-10-16T20:15:30.123Z",
  "transferId": "…",
  "userId": "…",
  "fromAccountId": "…",
  "toAccountId": "…",
  "amount": 150000,
  "currency": "RUB",
  "status": "COMPLETED"
}
```

Поле `reason` есть только у `TransferRejected` и `TransferRefunded` (например `"reason": "INSUFFICIENT_FUNDS"`).

Доставка «как минимум один раз»: потребитель обязан отсекать дубли по `eventId`.
Порядок между событиями разных переводов не гарантируется.
