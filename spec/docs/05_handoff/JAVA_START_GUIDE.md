# Java Backend — инструкция для начала разработки (актуальная)

**Стек закреплен ADR-0001:** Java21, Spring Boot4.1.1, Gradle9.4.1 Groovy DSL, PostgreSQL17, Flyway, Testcontainers.

**Первый PR:** `PR_001_ACCEPTANCE.md`. Без бизнес-API, Identity, Loyalty, Outbox таблицы и Wallet. Один Gradle module, пакеты по доменам, минимальный bootstrap, Actuator, Flyway schema `infrastructure`, Testcontainers и CI.

**Следующий PR (после проверки первого):** согласование Identity/Organizations/Customers ERD + авторизация, tenancy, контракт короткой сессии обслуживания. Потом инфраструктурный Outbox и сохранение семи Loyalty таблиц с миграциями через Flyway; реализации purchasePoints/purchaseStamps/cancel/redeem, Testcontainers для каждого сложного сценария.

**Wallet** и выбор провайдеров — последняя очередь. Бизнес-функциональность определяется ТЗ и `DECISIONS_ADOPTED.md`, а не техническим skeleton.
