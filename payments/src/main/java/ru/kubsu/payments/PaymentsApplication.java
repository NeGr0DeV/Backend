package ru.kubsu.payments;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Точка входа. @SpringBootApplication включает автоконфигурацию и сканирование
 * компонентов в этом пакете и всех вложенных.
 *
 * Специально здесь нет @EnableScheduling и прочего: они в config/AppConfig.
 * Тестовые срезы (@WebMvcTest) тоже читают этот класс, и лишние аннотации здесь
 * тянули бы в тесты фоновые задачи и настройки.
 */
@SpringBootApplication
public class PaymentsApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentsApplication.class, args);
    }
}
