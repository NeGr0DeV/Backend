# payments — сервис переводов между счетами

Java 21, Spring Boot 3.3, PostgreSQL, RabbitMQ.

Перевод = резерв денег у отправителя → решение антифрода → списание → зачисление получателю.
Если что-то пошло не так — отмена резерва или возврат денег. Остатки хранит сервис accounts,
payments хранит только **состояние перевода** и доводит каждый перевод до конца.

## Сборка и запуск

```bash
mvn -B verify                 # тесты + проверка покрытия ≥ 80 %
mvn -B package -DskipTests    # target/payments.jar
java -jar target/payments.jar # нужны Postgres и RabbitMQ, адреса — переменными окружения

# всё окружение одной командой: Postgres, RabbitMQ, Jaeger, заглушки accounts/antifraud
mvn -B package -DskipTests && docker compose up --build
```

После запуска:
- API: `http://localhost:8080/api/v1/transfers`, Swagger UI: `http://localhost:8080/swagger-ui.html`
- метрики: `/actuator/prometheus`, пробы: `/actuator/health/liveness`, `/actuator/health/readiness`
- трейсы (локально): Jaeger `http://localhost:16686`

Сценарии сбоев для ручной проверки — в [stubs/README.md](stubs/README.md).

## Как устроен код

Слои зависят только «внутрь»: адаптеры знают о сценариях, сценарии — о домене,
домен — ни о ком. Благодаря этому логику перевода можно тестировать без БД и сети.

```
ru.kubsu.payments
├── domain/                  ЧИСТАЯ ЛОГИКА, без Spring
│   ├── Transfer             перевод и правила изменения его состояния
│   ├── TransferStatus       стейт-машина: состояния и разрешённые переходы
│   ├── OperationIds         детерминированные id операций в accounts
│   └── RejectReason, ...
├── application/             СЦЕНАРИИ
│   ├── port/                интерфейсы того, что нужно снаружи (accounts, antifraud, БД, брокер)
│   ├── TransferService      API-сценарии: создать перевод, получить статус
│   ├── TransferProcessor    ★ оркестратор: шаг за шагом ведёт перевод по стейт-машине
│   ├── TransferWorker       запускает обработку: сразу после создания и по таймеру
│   ├── AntifraudDecider     решение антифрода с запасным вариантом по лимиту
│   ├── OutboxRelay          доставка событий из таблицы outbox в RabbitMQ
│   └── BackoffPolicy, PaymentsMetrics, ...
├── adapter/                 РЕАЛИЗАЦИИ ПОРТОВ
│   ├── web/                 REST-контроллер, формат ошибок, заголовок trace_id
│   ├── postgres/            SQL: переводы, история, outbox
│   ├── accounts/            HTTP-клиент accounts (таймауты + circuit breaker)
│   ├── antifraud/           HTTP-клиент antifraud
│   └── rabbit/              публикация с подтверждением от брокера
└── config/                  сборка бинов, настройки
```

Начинать читать стоит с `TransferStatus` → `Transfer` → `TransferProcessor`.

## Стейт-машина перевода

```
 CREATED ──► RESERVED ──► APPROVED ──► DEBITED ──► COMPLETED
    │           │            │            │
    │           ▼            │            ▼
    ├──────► CANCELLING ◄────┘        REFUNDING ──► REFUNDED
    │           │    └───────────────────►┘
    ▼           ▼
 REJECTED ◄─────┘
```

Клиент видит упрощённый статус: `PROCESSING`, `COMPLETED`, `REJECTED`, `REFUNDED`.

## Требование → решение → где в коде

| Требование | Решение | Где |
|---|---|---|
| Перевод дольше, чем клиент готов ждать | `POST` отвечает `202`, статус — через `GET` | `TransferController`, `TransferService` |
| Повторная отправка не списывает дважды | `Idempotency-Key` + уникальный индекс `(user_id, idempotency_key)` + `ON CONFLICT DO NOTHING` | `TransferService.create`, `PostgresTransferStore.createIfAbsent` |
| Деньги недоступны, пока перевод идёт | резерв в accounts до антифрода | `TransferProcessor.stepCreated` |
| Списали, но не зачислили → вернуть | сага с компенсацией: REFUNDING | `stepDebited`, `stepRefunding` |
| Нет ответа accounts → выяснить, а не гадать | флаг `outcome_unknown` + `GET /operations/{id}` перед повтором | `TransferProcessor.executeMutation` |
| Повтор шага не проводит операцию дважды | id операции = f(id перевода, шаг) | `OperationIds` |
| Падение пода не оставляет перевод «висеть» | состояние в БД после каждого шага + аренда с истечением + фоновый опрос | `TransferWorker`, `claimDue` |
| Два пода не обрабатывают один перевод | `FOR UPDATE SKIP LOCKED` + версия строки | `PostgresTransferStore` |
| Предельное время перевода | `TRANSFER_DEADLINE`, отмена только до списания | `shouldCancelByDeadline` |
| Антифрод недоступен → разрешить до суммы | таймаут 300 мс + circuit breaker + `ANTIFRAUD_FALLBACK_LIMIT` | `AntifraudDecider`, `AntifraudHttpClient` |
| Соседи медленные, с ошибками | таймауты, circuit breaker, повторы с экспонентой и jitter | `HttpClientsConfig`, `BackoffPolicy` |
| Уведомления не теряются при лежащем брокере | transactional outbox + publisher confirms | `PostgresTransferStore.save`, `OutboxRelay`, `RabbitEventPublisher` |
| Нельзя самому себе / на закрытый / больше остатка | проверка в API, проверка счетов, отказ резерва | `TransferService`, `validateAccounts` |
| Переподключение к БД и RabbitMQ | Hikari и CachingConnectionFactory делают это сами; readiness зависит только от БД | `application.yml` |
| Логи в Kibana, trace_id | JSON-логи в stdout, поле `trace_id`, заголовок ответа `trace_id` | `logback-spring.xml`, `TraceIdResponseFilter` |
| Трейсы в Jaeger | Micrometer Tracing → OTLP | `pom.xml`, `application.yml` |
| Метрики, дашборды RED/USE и бизнес | Micrometer + Prometheus | `PaymentsMetrics`, `deploy/grafana/*.json` |
| Деплой без простоя | RollingUpdate `maxUnavailable: 0`, readiness, preStop, graceful shutdown | `deploy/helm`, `application.yml` |
| Автомасштабирование | HPA по CPU | `templates/hpa.yaml` |
| Токены команды не всем | секреты только в маскированных переменных GitLab → Kubernetes Secret | `.gitlab-ci.yml`, `templates/secret.yaml` |
| OpenAPI | рукописная спецификация | `src/main/resources/static/openapi.yaml` |
| SLO/SLA, нагрузка | документ + k6 с порогами из SLA | `docs/slo.md`, `loadtest/` |

Контракты с accounts, antifraud и формат событий — в [docs/contracts.md](docs/contracts.md).
Их нужно согласовать с соседними командами.

## Настройки

Все параметры — в `src/main/resources/application.yml`, каждый переопределяется переменной окружения.
Главные:

| Переменная | По умолчанию | Смысл |
|---|---|---|
| `TRANSFER_DEADLINE` | `30s` | предельное время перевода до списания (меньше TTL резерва в accounts!) |
| `ANTIFRAUD_FALLBACK_LIMIT` | `1000000` | до какой суммы (копейки) переводим без антифрода |
| `ANTIFRAUD_READ_TIMEOUT` | `300ms` | сколько ждём антифрод |
| `ACCOUNTS_READ_TIMEOUT` | `2s` | сколько ждём accounts |
| `RETRY_BASE_DELAY` / `RETRY_MAX_DELAY` | `200ms` / `30s` | пауза между повторами шага |
| `WORKER_THREADS` | `16` | сколько переводов один под ведёт параллельно |
| `WORKER_LEASE` | `30s` | через сколько чужой под подхватит перевод упавшего |

## CI/CD

`.gitlab-ci.yml`: **build** (jar) → **test** (тесты, покрытие в GitLab, образ через kaniko) →
**deploy** (ручная кнопка в любой ветке, `helm upgrade --install --atomic`).
Список нужных переменных GitLab — в начале файла.

Дашборды импортируются в Grafana из `deploy/grafana/` (Dashboards → New → Import).

## Тесты

- `domain/*Test` — стейт-машина и инварианты перевода;
- `TransferProcessorTest` — все сценарии саги: успех, отказы, таймауты с выяснением исхода,
  компенсации, дедлайн, гонка подов. Accounts и antifraud — моки, БД — в памяти, время — ручные часы;
- `adapter/*Test` — HTTP-клиенты на `MockRestServiceServer` (в том числе таймауты и 5xx),
  контроллер на `@WebMvcTest`.

SQL-репозитории (`adapter/postgres`) исключены из подсчёта покрытия unit-тестами:
моки БД ничего не доказывают про SQL. Следующий шаг — интеграционные тесты на Testcontainers
с настоящим PostgreSQL.
