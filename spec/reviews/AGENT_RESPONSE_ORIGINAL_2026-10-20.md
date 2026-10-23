# Оригинальный ответ агента (для трассировки, НЕ инструкции)

```
Что считается утвержденным

Источник приоритета: spec/AGENTS.md и spec/docs/05_handoff/STATUS_AND_PRIORITIES.md. ТЗ v0.10 и DECISIONS_ADOPTED.md выше инженерных черновиков.

┌───────────────────────┬────────────────────────────────────────────────────────────────────────────────────┬────────────────────────────────────┬────────────────────────────────────────────┐
│ ID                    │ Правило                                                                            │ Источник                           │ Статус                                     │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ TECH-JAVA-01          │ Backend на Java и Spring Boot                                                      │ DECISIONS_ADOPTED.md, AGENTS.md    │ Подтверждено                               │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ ARCH-01               │ Модульный монолит, Wallet последним                                                │ DECISIONS_ADOPTED.md               │ Подтверждено                               │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ ARCH-02               │ Одна PostgreSQL, доменное владение данными, append-only журнал, Transactional      │ DECISIONS_ADOPTED.md               │ Подтверждено                               │
│                       │ Outbox                                                                             │                                    │                                            │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ REL-01                │ Перед публичным запуском нужны Apple Wallet и один Android Wallet. Сейчас PoC не   │ DECISIONS_ADOPTED.md               │ Подтверждено                               │
│                       │ делать                                                                             │                                    │                                            │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ ERD-02                │ Семь таблиц Loyalty плюс общий Outbox. Модель не расширять без доказанного дефекта │ ERD_02_Loyalty_Engine_v1_0_baselin │ Baseline для реализации, не                │
│                       │                                                                                    │ e.md                               │ production-миграция                        │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ Деньги                │ Суммы в копейках. 1 балл = 1 ₽ = 100 копеек при списании                           │ AGENTS.md, API_01_Contract_v0_1.md │ Подтверждено. Это одно правило, не два     │
├───────────────────────┼────────────────────────────────────────────────────────────────────────────────────┼────────────────────────────────────┼────────────────────────────────────────────┤
│ Master данных         │ Этот backend и одна PostgreSQL. Сеть внутри транзакции покупки запрещена           │ AGENTS.md, ARCH-02                 │ Подтверждено как целевая модель. Кода ещё  │
│ лояльности            │                                                                                    │                                    │ нет                                        │
└───────────────────────┴────────────────────────────────────────────────────────────────────────────────────┴────────────────────────────────────┴────────────────────────────────────────────┘

В этот этап не входят API-01, схема Loyalty, Identity, Organizations, Customers, Billing и Wallet. Публичного HTTP-контракта сейчас нет, поэтому первый каркас его не меняет.

Расхождения в документах

Их нельзя закрывать кодом.

1. В ERD-02, API-01 §8, TEST_HISTORY.md и SQL README ещё написано «Kotlin/Spring Boot». Более позднее решение TECH-JAVA-01 это снимает: только Java. Старые формулировки я не правлю.
2. В MVP_Loyalty_Architecture_Proposal ARCH-01 и ARCH-02 подписаны как «предложение». В DECISIONS_ADOPTED.md и STATUS_AND_PRIORITIES.md они уже утверждены. Расходится формулировка файла, не
   само решение.
3. В архитектурной таблице агрегаты названы Order и LoyaltyLedger. В ERD-02 таблиц с такими именами нет: есть operation и ledger_entry, всего семь доменных таблиц. Для схемы данных действует
   ERD-02.
4. Этап 0 архитектурного предложения включает «тестовый Wallet port». Ваше текущее ограничение и REL-01 Wallet сейчас исключают. В каркасе не будет пакета wallet, FakeWalletGateway и
   провайдеров.
5. V1__init_loyalty_schema.sql — кандидат. Через Flyway он не прогонялся. В первую миграцию приложения его не копирую.
6. Открыты и остаются открытыми: точные версии JDK, Spring Boot, Gradle или Maven, production namespace, владелец общего Outbox, схемы соседних доменов, SLA, RPO и RTO.

Предлагаемая структура

Это техническое предложение для каркаса, не новое бизнес-решение.

Один Gradle-модуль. Физические модули — после первого вертикального среза, как допускает JAVA_START_GUIDE.md. Логические границы пакетов — сразу.

Временный namespace dev.loyalty.platform. Это не production reverse-domain: его в документах нет. Замена — отдельное решение.

dev.loyalty.platform
  bootstrap
  identity
  organizations
  customers
  loyalty
    api
    application
    domain
    persistence
    integration
  billing
  documents
  analytics
  infrastructure
    outbox
    observability
    security

Пакет wallet не создаю. Зависимости на этом этапе только внутрь: loyalty не ссылается на billing, documents, analytics. Доменные пакеты не тянут Spring Web.

Стек, который предлагаю зафиксировать в ADR как инженерный выбор bootstrap, не как закрытие OPEN_ITEMS:

┌─────────────────────────────────┬─────────────────────────┬───────────────────────────────────────────────────────────────────────────────────────────────────┐
│ Выбор                           │ Значение                │ Почему                                                                                            │
├─────────────────────────────────┼─────────────────────────┼───────────────────────────────────────────────────────────────────────────────────────────────────┤
│ Сборщик                         │ Gradle                  │ Рекомендация JAVA_START_GUIDE.md, не утвержденное требование                                      │
├─────────────────────────────────┼─────────────────────────┼───────────────────────────────────────────────────────────────────────────────────────────────────┤
│ Язык сборки                     │ Java 21 toolchain       │ Рекомендованный LTS. На машине сейчас JDK 26, компиляция и тесты идут toolchain 21                │
├─────────────────────────────────┼─────────────────────────┼───────────────────────────────────────────────────────────────────────────────────────────────────┤
│ Spring Boot                     │ 3.5.16                  │ Последняя линия 3.x в Maven Central на 20.10.2026. Линия 4.x уже есть, для каркаса её не беру     │
├─────────────────────────────────┼─────────────────────────┼───────────────────────────────────────────────────────────────────────────────────────────────────┤
│ СУБД в Compose и Testcontainers │ PostgreSQL 17           │ Этой версией проходили SQL-прогоны v0.3–v0.5. Целевая версия для production всё ещё не закреплена │
├─────────────────────────────────┼─────────────────────────┼───────────────────────────────────────────────────────────────────────────────────────────────────┤
│ Доступ к БД                     │ JDBC + Flyway           │ JPA не нужна, сущностей ещё нет                                                                   │
├─────────────────────────────────┼─────────────────────────┼───────────────────────────────────────────────────────────────────────────────────────────────────┤
│ Миграция                        │ Пустой V1__baseline.sql │ Так задан PR-1. Кандидат Loyalty DDL не применяется                                               │
└─────────────────────────────────┴─────────────────────────┴───────────────────────────────────────────────────────────────────────────────────────────────────┘

План каркаса

Один этап. После него приложение поднимается, Flyway применяет пустую baseline-миграцию к PostgreSQL 17 в Testcontainers, /actuator/health отвечает UP.

1. ADR bootstrap-стека со статусом «принято для каркаса».
2. Gradle-сборка, wrapper, .gitignore, .env.example, compose.yaml, README локального запуска.
3. Пакеты доменов и ArchUnit-проверка границ.
4. Профили local, test, prod. В prod запрещены профиль local/test и dev-credential. Пароли только из окружения.
5. Actuator: liveness и readiness.
6. Интеграционный тест: Testcontainers PostgreSQL 17, Flyway version 1, health UP.
7. CI: ./gradlew test.

Проверка: ./gradlew test. Ожидание — зелёный ArchUnit-тест и один Testcontainers-тест. Docker на машине есть.

Файлы, которые создам

Новые:

• spec/docs/adr/ADR-0001-bootstrap-stack.md
• settings.gradle.kts
• build.gradle.kts
• gradle.properties
• gradlew, gradlew.bat, gradle/wrapper/gradle-wrapper.properties, gradle/wrapper/gradle-wrapper.jar
• compose.yaml
• .env.example
• README.md
• .github/workflows/ci.yml
• src/main/java/dev/loyalty/platform/bootstrap/LoyaltyPlatformApplication.java
• src/main/java/dev/loyalty/platform/bootstrap/ProductionProfileGuard.java
• src/main/java/dev/loyalty/platform/bootstrap/AppProperties.java
• package-info.java в пакетах identity, organizations, customers, loyalty.api, loyalty.application, loyalty.domain, loyalty.persistence, loyalty.integration, billing, documents, analytics,
  infrastructure.outbox, infrastructure.observability, infrastructure.security
• src/main/resources/application.yml
• src/main/resources/application-local.yml
• src/main/resources/application-test.yml
• src/main/resources/application-prod.yml
• src/main/resources/db/migration/V1__baseline.sql
• src/test/java/dev/loyalty/platform/bootstrap/FlywayHealthIT.java
• src/test/java/dev/loyalty/platform/bootstrap/ModuleBoundaryTest.java
• src/test/java/dev/loyalty/platform/bootstrap/ProductionProfileGuardTest.java

Изменю только .gitignore: Gradle-артефакты и .env.

Не трогаю ТЗ, ERD, API-01, src/Main.java и spec/db/migration-candidate/V1__init_loyalty_schema.sql.

Если namespace dev.loyalty.platform, Gradle и Spring Boot 3.5.16 подходят, напишите — создам эти файлы и прогоню тест.



```