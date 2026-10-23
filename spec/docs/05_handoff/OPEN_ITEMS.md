# Открытые вопросы после handoff v2

**Для PR-1 блокирующих вопросов нет.** Смотри `RESOLVED_ITEMS_AND_GATES.md`.

До первого кода Loyalty Engine (PR2+):
- Две продуктно-пограничные трактовки **закрыты как проектные implementation defaults** в `RESOLVED_ITEMS_AND_GATES.md`: запрет reward redemption при stamp-долге и целиком legacy-штамповая переходная покупка с сохранением остатка. Воспроизвести тестами. Если Product Owner впоследствии потребует другой политики, оформить отдельное решение и миграцию поведения.
- Проверить конкретный server-side QR credential/member-session model и OTP rate-limit при реализации безопасности (не Wallet PoC).
- Консолидировать междоменные Identity/Organization/Customer/Membership ERD и Flyway миграции.
- Воспроизвести SQL v0.3/v0.4/v0.5 тесты на реальном Java + Testcontainers + HTTP service, особенно idempotency, late cancel, cross-tenant and outbox.

До production:
- Юридическая модель персональных данных/локализации/retention (Россия), роли оператора/обработчика, удаление и правомерность восстановления накоплений.
- Бухгалтерско-налоговая схема с реальными платежами, возвратами, НДС и ККТ/54-ФЗ.
- SaaS тарифные суммы, договоры, провайдеры, их счетчики и пределы.
- Backup/recovery, проверенный restore drill, определенные и реалистично достижимые RPO/RTO/SLO; не обещать RPO0.
- **Последним этапом** Wallet PoC и поддержка Apple Wallet плюс как минимум одного Android провайдера.
