package ru.kubsu.payments.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ru.kubsu.payments.application.port.AntifraudPort;
import ru.kubsu.payments.application.port.ExternalServiceUnavailableException;
import ru.kubsu.payments.config.PaymentsProperties;
import ru.kubsu.payments.domain.FraudDecisionSource;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.Transfer;

/**
 * Принимает решение «можно ли переводить» с учётом недоступности антифрода.
 *
 * Обычный путь: спрашиваем антифрод. Время ожидания жёстко ограничено таймаутом
 * HTTP-клиента, поэтому медленный антифрод не затягивает перевод.
 *
 * Запасной путь (fallback): антифрод не ответил, или circuit breaker открыт.
 * Тогда небольшие суммы (до лимита из конфигурации) разрешаем сами, крупные отклоняем.
 * Риск мошенничества на мелких суммах меньше, чем вред от полной остановки переводов.
 */
@Component
public class AntifraudDecider {

    private static final Logger log = LoggerFactory.getLogger(AntifraudDecider.class);

    private final AntifraudPort antifraud;
    private final PaymentsMetrics metrics;
    private final long fallbackLimit;

    public AntifraudDecider(AntifraudPort antifraud, PaymentsMetrics metrics, PaymentsProperties properties) {
        this.antifraud = antifraud;
        this.metrics = metrics;
        this.fallbackLimit = properties.antifraud().fallbackLimit();
    }

    /** Никогда не бросает исключение из-за недоступности антифрода: всегда возвращает решение. */
    public Decision decide(Transfer transfer) {
        try {
            AntifraudPort.CheckResult result = antifraud.check(new AntifraudPort.CheckRequest(
                    transfer.getId(),
                    transfer.getUserId(),
                    transfer.getFromAccountId(),
                    transfer.getToAccountId(),
                    transfer.getAmount()));
            metrics.antifraudDecision(FraudDecisionSource.ANTIFRAUD, result.allowed());
            if (result.allowed()) {
                return Decision.allow(FraudDecisionSource.ANTIFRAUD);
            }
            log.info("Антифрод отклонил перевод, причины: {}", result.reasons());
            return Decision.deny(FraudDecisionSource.ANTIFRAUD, RejectReason.FRAUD_DENIED);
        } catch (ExternalServiceUnavailableException e) {
            boolean allowed = transfer.getAmount() <= fallbackLimit;
            log.warn("Антифрод недоступен ({}), решение по лимиту {}: {}",
                    e.getMessage(), fallbackLimit, allowed ? "разрешить" : "отказать");
            metrics.antifraudDecision(FraudDecisionSource.FALLBACK, allowed);
            return allowed
                    ? Decision.allow(FraudDecisionSource.FALLBACK)
                    : Decision.deny(FraudDecisionSource.FALLBACK, RejectReason.ANTIFRAUD_UNAVAILABLE);
        }
    }

    /**
     * @param allowed разрешён ли перевод
     * @param source  кто принял решение
     * @param reason  причина отказа (null, если разрешён)
     */
    public record Decision(boolean allowed, FraudDecisionSource source, RejectReason reason) {

        static Decision allow(FraudDecisionSource source) {
            return new Decision(true, source, null);
        }

        static Decision deny(FraudDecisionSource source, RejectReason reason) {
            return new Decision(false, source, reason);
        }
    }
}
