package ru.kubsu.payments.adapter.web;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Добавляет в каждый ответ заголовок trace_id.
 *
 * Сам трейс создаёт Spring Boot (Micrometer Tracing): входящий запрос с заголовком
 * traceparent продолжает трейс вызывающей стороны, без него начинается новый.
 * Тот же trace_id попадает в каждую строку лога (поле trace_id в JSON) и в Jaeger.
 * Получив его в ответе, легко найти и логи в Kibana, и трейс в Jaeger.
 *
 * Tracer берём через ObjectProvider: в тестах-срезах (@WebMvcTest) трейсинга может
 * не быть, и тогда фильтр просто ничего не делает.
 */
@Component
public class TraceIdResponseFilter extends OncePerRequestFilter {

    static final String TRACE_HEADER = "trace_id";

    private final ObjectProvider<Tracer> tracerProvider;

    public TraceIdResponseFilter(ObjectProvider<Tracer> tracerProvider) {
        this.tracerProvider = tracerProvider;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Tracer tracer = tracerProvider.getIfAvailable();
        if (tracer != null) {
            Span span = tracer.currentSpan();
            if (span != null) {
                // Ставим до chain.doFilter: после него ответ может быть уже отправлен.
                response.setHeader(TRACE_HEADER, span.context().traceId());
            }
        }
        chain.doFilter(request, response);
    }
}
