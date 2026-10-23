# ADR-0001 — Stack and bootstrap baseline

**Дата:** 2026-10-20. **Статус:** ACCEPTED for engineering bootstrap; не меняет продуктовые требования.

## Контекст

Проект стартует как Java модульный монолит. Агент предлагал Spring Boot 3.5.16, но это заключительный OSS-релиз ветки 3.5; предпочтительнее активная поддерживаемая ветка 4.1. Агент сообщил о JDK 26 на рабочей машине.

## Решение

| Область | Однозначное решение |
| --- | --- |
| Backend language | Java **21** source/bytecode/toolchain, без Kotlin |
| Framework | Spring Boot **4.1.1** (стабильная поддерживаемая ветка) |
| Build | Gradle wrapper **9.4.1**, Groovy DSL (`*.gradle`) |
| Packaging | Один Gradle-модуль/одно Spring Boot приложение; строгая логика доменных пакетов |
| Java packages | **`dev.loyalty.platform`** как внутренний namespace кода; не связан с публичным DNS |
| DB | PostgreSQL **17** для local/CI и первоначальной целевой инфраструктуры |
| DB access | JDBC / Spring JdbcClient; без JPA на bootstrap; при необходимости пересмотр через ADR |
| DB schema migrations | Flyway, без Hibernate schema generation |
| Integration tests | JUnit, Testcontainers PostgreSQL 17, Spring Boot test, ArchUnit |
| Infra | Docker Compose только для локальной БД; без Redis, брокеров и microservices в PR-1 |

## Совместимость

- JDK 26 может запускать Gradle 9.4.1; **компилятор и тесты используют Java 21 toolchain**. Надо убедиться, что JDK21 доступен локально и в CI.
- Не переносить старый build.gradle из Boot 3.5: Spring Boot 4 имеет обновленный состав модулей/стартеров.
- Дополнительные версии библиотек управляются Spring Boot BOM, где возможно; ArchUnit закрепить совместимой протестированной версией в PR-1 и отразить её в `build.gradle`.

## Источники проверки (20.10.2026)

1. End OSS support Boot 3.5.16: https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/
2. Boot 4.1.1 release: https://spring.io/blog/2026/08/20/spring-boot-4-1-1-available-now/
3. Boot 4.1 system requirements: https://docs.spring.io/spring-boot/system-requirements.html
4. Gradle 9.4.1 JDK 26: https://docs.gradle.org/9.4.1/release-notes.html
5. Boot 4.1 Flyway docs: https://docs.spring.io/spring-boot/how-to/data-initialization.html

**Проверка исходных версий в документации — это не проверка сборки на машине агента.** Реальный Gradle+Boot build проходит в PR-1.

## Альтернативы

- Spring Boot 3.5.16 отклонен: окончание бесплатной поддержки ветки 3.5.
- Boot 4.1 требует внимательной проверки starter dependencies в PR-1; риск контролируется реальным компиляционным и Testcontainers тестом.
- Многомодульный Gradle на bootstrap отложен: сначала вертикальный срез и enforcement boundaries.
