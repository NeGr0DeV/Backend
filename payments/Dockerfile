# Образ сервиса payments.
#
# jar собирается до docker build (в CI — на стадии build, локально — `mvn package`),
# поэтому образ получается маленьким: только JRE и наш jar, без Maven и исходников.
#
#   mvn -B package -DskipTests
#   docker build -t payments:local .

FROM eclipse-temurin:21-jre

# Запускаем не от root: если приложение взломают, у атакующего не будет прав root в контейнере
RUN useradd --system --uid 1001 --no-create-home app

WORKDIR /app
COPY target/payments.jar /app/payments.jar

USER 1001
EXPOSE 8080

# MaxRAMPercentage: JVM берёт под heap 75% лимита памяти контейнера,
# остальное — под стек потоков, metaspace и прочее.
# exec-форма ENTRYPOINT: java получает SIGTERM напрямую и корректно завершается (graceful shutdown).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/payments.jar"]
