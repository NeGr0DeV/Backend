# Нагрузочные тесты

Скрипт `transfers.js` проверяет SLA из [docs/slo.md](../docs/slo.md).

```bash
# локально (docker compose up)
k6 run loadtest/transfers.js

# на стенде, с другой интенсивностью
k6 run -e BASE_URL=http://payments.<namespace>:8080 -e RATE=100 -e DURATION=5m loadtest/transfers.js
```

Что стоит прогнать для приёмки:

1. **Обычная нагрузка** — все пороги зелёные.
2. **Антифрод тормозит.** Замените в заглушке antifraud правило по умолчанию
   на ответ с `fixedDelayMilliseconds: 2000`. Ожидание: время ответа API не меняется,
   переводы проходят по лимиту (растёт `payments_antifraud_decisions_total{source="FALLBACK"}`),
   circuit breaker размыкается.
3. **Выкладка под нагрузкой.** Во время теста выполните `helm upgrade` (или
   `kubectl rollout restart deployment/payments`). Ожидание: `http_req_failed` остаётся ~0 —
   это проверка выкладки без простоя.
4. **Падение пода.** Во время теста убейте под без мягкой остановки
   (`kubectl delete pod <имя> --grace-period=0 --force`). Переводы, которые он обрабатывал,
   ждут истечения аренды (`payments.worker.lease`, 30 с) и доводятся другим подом. Поэтому
   несколько из них попадут в `transfer_not_finished` у k6, но график
   `payments_transfers_in_progress` в Grafana вернётся к фону, а зависших переводов
   (`payments_transfers_overdue`) не останется.
5. **Автомасштабирование.** Поднимите `RATE` и наблюдайте `kubectl get hpa -w`.
