package ru.kubsu.payments.adapter.web;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.kubsu.payments.adapter.web.dto.CreateTransferRequest;
import ru.kubsu.payments.adapter.web.dto.TransferResponse;
import ru.kubsu.payments.application.TransferService;
import ru.kubsu.payments.domain.Transfer;

import java.net.URI;
import java.util.UUID;

/**
 * HTTP API переводов. Спецификация — src/main/resources/static/openapi.yaml.
 *
 * Контроллер тонкий: разобрать запрос, вызвать сервис, собрать ответ.
 * Никакой бизнес-логики здесь нет.
 *
 * Кто пользователь, узнаём из заголовка user_id. Его ставит gateway после
 * проверки токена; напрямую снаружи сервис недоступен.
 */
@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {

    static final String USER_HEADER = "user_id";
    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    /**
     * Создать перевод.
     *
     * Отвечаем 202 Accepted: «запрос принят, выполняется». Итог узнаётся через GET
     * по ссылке из заголовка Location. Повтор с тем же Idempotency-Key возвращает
     * тот же перевод, а не создаёт новый.
     */
    @PostMapping
    public ResponseEntity<TransferResponse> create(@RequestHeader(USER_HEADER) UUID userId,
                                                   @RequestHeader(IDEMPOTENCY_HEADER) UUID idempotencyKey,
                                                   @Valid @RequestBody CreateTransferRequest request) {
        TransferService.CreateResult result = transferService.create(new TransferService.CreateTransferCommand(
                userId,
                idempotencyKey,
                request.fromAccountId(),
                request.toAccountId(),
                request.amount()));
        Transfer transfer = result.transfer();
        return ResponseEntity
                .accepted()
                .location(URI.create("/api/v1/transfers/" + transfer.getId()))
                .body(TransferResponse.from(transfer));
    }

    /** Статус перевода. Только свои переводы; чужой выглядит как несуществующий (404). */
    @GetMapping("/{id}")
    public TransferResponse get(@RequestHeader(USER_HEADER) UUID userId,
                                @PathVariable("id") UUID id) {
        return TransferResponse.from(transferService.get(id, userId));
    }
}
