package ru.kubsu.payments.adapter.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import ru.kubsu.payments.application.TransferService;
import ru.kubsu.payments.application.exception.BusinessValidationException;
import ru.kubsu.payments.application.exception.IdempotencyConflictException;
import ru.kubsu.payments.application.exception.TransferNotFoundException;
import ru.kubsu.payments.domain.RejectReason;
import ru.kubsu.payments.domain.Transfer;
import ru.kubsu.payments.domain.TransferStatus;
import ru.kubsu.payments.support.Transfers;

import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Тест HTTP-слоя. @WebMvcTest поднимает только веб-часть Spring
 * (контроллер, обработчик ошибок, фильтры, Jackson) без БД и брокера.
 * Сервис заменён моком: здесь проверяем разбор запроса и формат ответов.
 */
@WebMvcTest(TransferController.class)
class TransferControllerTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private static final String USER = Transfers.USER.toString();

    @Autowired
    private MockMvc mvc;

    @MockBean
    private TransferService service;

    private static String body(UUID from, UUID to, Object amount) {
        return "{\"fromAccountId\":\"" + from + "\",\"toAccountId\":\"" + to + "\",\"amount\":" + amount + "}";
    }

    @Test
    void createReturns202WithLocation() throws Exception {
        Transfer t = Transfers.newTransfer(NOW, 1500);
        when(service.create(any())).thenReturn(new TransferService.CreateResult(t, true));
        UUID key = UUID.randomUUID();

        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .header("Idempotency-Key", key.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.TO, 1500)))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/v1/transfers/" + t.getId()))
                .andExpect(jsonPath("$.id").value(t.getId().toString()))
                .andExpect(jsonPath("$.status").value("PROCESSING"))
                .andExpect(jsonPath("$.amount").value(1500))
                .andExpect(jsonPath("$.reason").doesNotExist());

        verify(service).create(eq(new TransferService.CreateTransferCommand(
                Transfers.USER, key, Transfers.FROM, Transfers.TO, 1500)));
    }

    @Test
    void missingUserHeader() throws Exception {
        mvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.TO, 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_HEADER"));
    }

    @Test
    void missingIdempotencyKey() throws Exception {
        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.TO, 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_HEADER"))
                .andExpect(jsonPath("$.message").value(containsString("Idempotency-Key")));
    }

    @Test
    void idempotencyKeyMustBeUuid() throws Exception {
        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .header("Idempotency-Key", "not-a-uuid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.TO, 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
    }

    @Test
    void negativeAmountFailsValidation() throws Exception {
        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.TO, -5)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value(containsString("amount")));
    }

    @Test
    void malformedJson() throws Exception {
        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_BODY"));
    }

    @Test
    void businessRuleViolationIs422() throws Exception {
        when(service.create(any())).thenThrow(new BusinessValidationException("SELF_TRANSFER", "same account"));

        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.FROM, 1)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("SELF_TRANSFER"));
    }

    @Test
    void reusedIdempotencyKeyIs422() throws Exception {
        when(service.create(any())).thenThrow(new IdempotencyConflictException());

        mvc.perform(post("/api/v1/transfers")
                        .header("user_id", USER)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Transfers.FROM, Transfers.TO, 1)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void getFinishedTransfer() throws Exception {
        Transfer t = Transfers.newTransfer(NOW);
        t.transitionTo(TransferStatus.REJECTED, RejectReason.INSUFFICIENT_FUNDS, NOW.plusSeconds(1));
        when(service.get(t.getId(), Transfers.USER)).thenReturn(t);

        mvc.perform(get("/api/v1/transfers/{id}", t.getId()).header("user_id", USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.reason").value("INSUFFICIENT_FUNDS"))
                .andExpect(jsonPath("$.finishedAt").exists());
    }

    @Test
    void getUnknownTransfer() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.get(id, Transfers.USER)).thenThrow(new TransferNotFoundException());

        mvc.perform(get("/api/v1/transfers/{id}", id).header("user_id", USER))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRANSFER_NOT_FOUND"));
    }

    @Test
    void internalErrorHidesDetails() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.get(any(), any())).thenThrow(new IllegalStateException("jdbc:postgresql://10.0.0.5 секрет"));

        mvc.perform(get("/api/v1/transfers/{id}", id).header("user_id", USER))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("postgresql"))));
    }

    @Test
    void unsupportedMethod() throws Exception {
        mvc.perform(put("/api/v1/transfers").header("user_id", USER))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }
}
