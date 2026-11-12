package ru.kubsu.payments.application.port;

/**
 * Коды отказа, которые мы ожидаем от сервиса счетов.
 * Это часть межсервисного контракта: список нужно согласовать с командой accounts
 * (см. docs/contracts.md). Незнакомый код не ломает сервис, он превращается в ACCOUNTS_REJECTED.
 */
public final class AccountsErrorCodes {

    public static final String INSUFFICIENT_FUNDS = "INSUFFICIENT_FUNDS";
    public static final String ACCOUNT_NOT_FOUND = "ACCOUNT_NOT_FOUND";
    public static final String ACCOUNT_BLOCKED = "ACCOUNT_BLOCKED";
    public static final String ACCOUNT_CLOSED = "ACCOUNT_CLOSED";
    public static final String ACCOUNT_NOT_ACTIVE = "ACCOUNT_NOT_ACTIVE";
    public static final String RESERVE_NOT_FOUND = "RESERVE_NOT_FOUND";
    public static final String RESERVE_EXPIRED = "RESERVE_EXPIRED";
    public static final String RESERVE_CANCELLED = "RESERVE_CANCELLED";
    public static final String RESERVE_ALREADY_COMMITTED = "RESERVE_ALREADY_COMMITTED";

    private AccountsErrorCodes() {
    }
}
