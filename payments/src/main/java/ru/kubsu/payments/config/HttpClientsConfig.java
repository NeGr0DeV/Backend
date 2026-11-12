package ru.kubsu.payments.config;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import ru.kubsu.payments.adapter.accounts.AccountsHttpClient;
import ru.kubsu.payments.adapter.antifraud.AntifraudHttpClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * HTTP-клиенты к соседним сервисам.
 *
 * Главное здесь — таймауты. Без них один зависший сервис занял бы все наши потоки
 * навсегда. connectTimeout — сколько ждём установки соединения,
 * readTimeout — сколько ждём ответа на отправленный запрос.
 *
 * RestClient.Builder берём у Spring Boot: он уже настроен на трейсинг,
 * то есть в каждый исходящий запрос добавляется заголовок traceparent,
 * и в Jaeger весь перевод виден одним деревом вызовов.
 */
@Configuration
public class HttpClientsConfig {

    @Bean
    public AccountsHttpClient accountsHttpClient(RestClient.Builder builder,
                                                 CircuitBreakerRegistry breakers,
                                                 PaymentsProperties properties) {
        PaymentsProperties.Accounts cfg = properties.accounts();
        RestClient client = builder.clone()
                .baseUrl(cfg.baseUrl())
                .requestFactory(requestFactory(cfg.connectTimeout(), cfg.readTimeout()))
                .build();
        return new AccountsHttpClient(client, breakers.circuitBreaker("accounts"));
    }

    @Bean
    public AntifraudHttpClient antifraudHttpClient(RestClient.Builder builder,
                                                   CircuitBreakerRegistry breakers,
                                                   PaymentsProperties properties) {
        PaymentsProperties.Antifraud cfg = properties.antifraud();
        RestClient client = builder.clone()
                .baseUrl(cfg.baseUrl())
                .requestFactory(requestFactory(cfg.connectTimeout(), cfg.readTimeout()))
                .build();
        return new AntifraudHttpClient(client, breakers.circuitBreaker("antifraud"));
    }

    private static JdkClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                // HTTP/1.1 явно: иначе клиент пытается перейти на HTTP/2 через upgrade,
                // что лишний раз усложняет общение с простыми серверами и заглушками.
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return factory;
    }
}
