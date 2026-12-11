# Заглушки accounts и antifraud

Зачёт принимается по каждому сервису отдельно, поэтому payments проверяется
с заглушками на [WireMock](https://wiremock.org/). Поведение выбирается
«магическими» значениями в запросе — так любой сценарий сбоя воспроизводится
одним curl без перенастройки.

Демо-пользователь (владелец любого счёта в заглушке): `11111111-1111-1111-1111-111111111111`.

## accounts (порт 8081)

| Что в запросе | Поведение заглушки | Что должен сделать payments |
|---|---|---|
| счёт `...000000000404` | 404 на чтение | REJECTED, `SENDER/RECEIVER_ACCOUNT_NOT_FOUND` |
| счёт `...00000000b10c` | счёт BLOCKED | REJECTED, `..._UNAVAILABLE` |
| счёт `...00000000c105` | счёт CLOSED | REJECTED, `..._UNAVAILABLE` |
| amount `99999999` | резерв отклонён: нет денег | REJECTED, `INSUFFICIENT_FUNDS` |
| amount `777` | ответ на резерв через 5 с (payments ждёт 2 с) | таймаут, затем запрос статуса операции, перевод COMPLETED |
| amount `503` | 503 на резерв | исход неизвестен: пауза, запрос статуса операции (заглушка отвечает «проведена»), COMPLETED |
| amount `13` | обрыв соединения на резерве | как таймаут: выяснение исхода, COMPLETED |
| получатель `...00000000fa11` | зачисление отклонено | REFUNDING, затем REFUNDED, `CREDIT_FAILED` |

## antifraud (порт 8082)

| amount | Поведение | Что должен сделать payments |
|---|---|---|
| `666` | DENY | отмена резерва, REJECTED `FRAUD_DENIED` |
| `888` | ответ через 2 с (payments ждёт 300 мс) | решение по лимиту: разрешить (сумма мала), COMPLETED |
| `555` | 500 | решение по лимиту: разрешить |
| `444` | обрыв соединения | решение по лимиту: разрешить |
| `5000000` | 503 | сумма выше лимита: REJECTED `ANTIFRAUD_UNAVAILABLE` |

Метрика `payments_antifraud_decisions_total{source="FALLBACK"}` показывает,
сколько решений принято без антифрода.

## Пример

```bash
USER=11111111-1111-1111-1111-111111111111
curl -i -X POST localhost:8080/api/v1/transfers \
  -H "user_id: $USER" -H "Idempotency-Key: $(uuidgen)" -H 'Content-Type: application/json' \
  -d '{"fromAccountId":"aaaaaaaa-0000-0000-0000-000000000001","toAccountId":"aaaaaaaa-0000-0000-0000-000000000002","amount":777}'

# затем по ссылке из Location:
curl -s localhost:8080/api/v1/transfers/<id> -H "user_id: $USER"
```
