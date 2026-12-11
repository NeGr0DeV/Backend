-- Схема сервиса payments.
-- Миграции применяет Flyway при старте приложения. Несколько подов могут стартовать
-- одновременно: Flyway берёт блокировку в БД, и миграцию выполнит только один.
--
-- Правило для будущих миграций (выкладка без простоя): во время выкладки
-- старая и новая версии приложения работают одновременно с одной схемой.
-- Поэтому изменения только обратно совместимые: добавить nullable-колонку, можно;
-- переименовать или удалить колонку, только в несколько выкладок.

CREATE TABLE transfers (
    id                    uuid         PRIMARY KEY,
    user_id               uuid         NOT NULL,
    idempotency_key       uuid         NOT NULL,
    request_hash          varchar(64)  NOT NULL,
    from_account_id       uuid         NOT NULL,
    to_account_id         uuid         NOT NULL,
    -- сумма в копейках, только целые числа
    amount                bigint       NOT NULL CHECK (amount > 0),
    status                varchar(20)  NOT NULL,
    reject_reason         varchar(40),
    fraud_decision_source varchar(20),
    -- последний изменяющий вызов в accounts закончился без ответа
    outcome_unknown       boolean      NOT NULL DEFAULT false,
    attempts              integer      NOT NULL DEFAULT 0,
    next_attempt_at       timestamptz  NOT NULL,
    deadline_at           timestamptz  NOT NULL,
    -- аренда: какой экземпляр сейчас обрабатывает перевод и до какого момента
    locked_by             varchar(100),
    locked_until          timestamptz,
    -- версия для оптимистической блокировки
    version               bigint       NOT NULL DEFAULT 0,
    created_at            timestamptz  NOT NULL,
    updated_at            timestamptz  NOT NULL,
    finished_at           timestamptz,

    CONSTRAINT ck_transfers_not_self CHECK (from_account_id <> to_account_id),
    -- Идемпотентность создания: один ключ на пользователя — один перевод.
    -- Уникальный индекс защищает даже от одновременных запросов,
    -- проверка «SELECT, потом INSERT» в коде от них не защищает.
    CONSTRAINT uq_transfers_idempotency UNIQUE (user_id, idempotency_key)
);

-- Частичный индекс: только незавершённые переводы. Завершённых будут миллионы,
-- а воркер ищет среди незавершённых, поэтому индекс остаётся маленьким и быстрым.
CREATE INDEX ix_transfers_due
    ON transfers (next_attempt_at)
    WHERE status NOT IN ('COMPLETED', 'REJECTED', 'REFUNDED');

CREATE INDEX ix_transfers_user_created
    ON transfers (user_id, created_at DESC);

-- История переходов: как шёл перевод. Только добавление, никаких изменений.
CREATE TABLE transfer_history (
    id           uuid         PRIMARY KEY,
    transfer_id  uuid         NOT NULL REFERENCES transfers (id),
    from_status  varchar(20)  NOT NULL,
    to_status    varchar(20)  NOT NULL,
    reason       varchar(40),
    created_at   timestamptz  NOT NULL
);

CREATE INDEX ix_transfer_history_transfer ON transfer_history (transfer_id, created_at);

-- Transactional outbox: события ждут отправки в RabbitMQ.
CREATE TABLE outbox (
    id            uuid          PRIMARY KEY,
    aggregate_id  uuid          NOT NULL,
    event_type    varchar(50)   NOT NULL,
    routing_key   varchar(100)  NOT NULL,
    payload       jsonb         NOT NULL,
    created_at    timestamptz   NOT NULL,
    published_at  timestamptz
);

-- Частичный индекс по неотправленным: их обычно единицы.
CREATE INDEX ix_outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;
CREATE INDEX ix_outbox_published ON outbox (published_at) WHERE published_at IS NOT NULL;
