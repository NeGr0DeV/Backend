package ru.kubsu.payments.domain;

/** Кто принял решение «можно ли переводить»: сам антифрод или наш запасной вариант. */
public enum FraudDecisionSource {
    /** Решение пришло от сервиса antifraud. */
    ANTIFRAUD,
    /** Антифрод был недоступен, решили сами по лимиту суммы. */
    FALLBACK
}
