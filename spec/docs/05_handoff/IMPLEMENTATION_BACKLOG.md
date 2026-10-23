# Предлагаемый backlog запуска разработки (Java)

**P0 / foundation**

1. Создать Java21/Spring Boot4.1.1 проект по ADR-0001 (Gradle9.4.1 Groovy DSL), CI, архитектурный тест модульных границ; Docker PostgreSQL и Testcontainers.
2. Identity + Organizations + Location + Staff Assignment + Customers/Membership, tenant isolation и роли; разрешение на операции исходя из подписки (тестовая реализация до готовности Billing).
3. Встроить Flyway с согласованными междоменными таблицами, согласовать owner Outbox; развернуть loyalty baseline и SQL-level защиты.
4. Реализовать серверную идемпотентность и member-context authorization; dev credential adapter только в dev/test.
5. Реализовать Points purchase + FEFO + срок действия + Ledger + Outbox в одной транзакции; тесты в Testcontainers.
6. Реализовать Stamp purchase + StampCycle + Reward; конкуренция и отмены, отрицательные долги, переключение программ.

**P1 / product completion**

7. Интерфейс бариста и Organization Admin; управление сотрудниками, инцидентами/отменами; аналитические события.
8. Billing по BILL-01–66 с отдельной финансовой книгой, документами и фискализацией только после проверки юристом/бухгалтером.
9. Analytics snapshots, отчеты и XLSX/CSV согласно AN-01..31; точность и lag <= 5min в целевом SLO.
10. Privacy lifecycle, MFA, JIT support, backups/restore, security audit, monitoring.

**Последний этап / release gate**

11. Wallet adapter + версии шаблонов, issuance/update/revoke, только после выбора реально работоспособных провайдеров; REL-01: Apple и один Android.

Каждую историю привязывать к ID в ТЗ и интеграционным тестам. Приоритизация — **предложение**, не новое изменение границ MVP.
