# PR-003 — операционный runbook и ограничения безопасности

## 1. Проверки после развертывания

- Убедиться, что V1/V2/V3 SUCCESS и повторный Flyway startup не добавляет новых версий.
- Убедиться, что `dispatch.enabled=false` до подключения настоящего транспорта и нет bean, который ложно ACK'ает delivery. Это **не production-ready event integration**.
- Измерить очередь через SQL из `03_WORKER_ARCHITECTURE.md`; pending допустим, опубликование без реального adapter запрещено.
- Для новых event types документировать producer, consumer, tenant routing, payload schema/version, data minimization и idempotent handling.
- Инцидент внешнего transport не должен откатывать уже committed бизнес-команды; повтор допускается, не дублирует business side effect.

## 2. DEAD triage

1. Собрать `id`, `producer`, `event_type`, `created_at`, `attempt_count`, `last_error_code`, `dead_at`, без payload и PII в тикете.
2. Определить, исправлена ли причина недоставки и есть ли идемпотентность конечного потребителя по eventId.
3. Подтвердить полномочия оператора по отдельной production DB policy/approvals (PR-003 не реализует JIT Platform Admin поддержку).
4. Выполнить контролируемый requeue **одного event ID** с append-only audit в той же транзакции. Не выполнять массовый SQL replay всех событий.
5. Отследить результат и count sent/retried/dead. Если downstream already accepted, повтор того же event ID не должен создать повтор бизнес-эффекта.

## 3. Пример ручной транзакции для одобренной операции

Это **операторский шаблон**, не публичный API и не автоматический сервис. Запуск только в защищенной SQL-сессии под контролируемой DB ролью после проверки идентификаторов. Заполнять параметры через bind variables (не конкатенацией произвольных строк). Оператор должен быть зарегистрированным `identity.staff_user` с полномочиями по утвержденному процессу.

```sql
BEGIN;
WITH reset_event AS (
  UPDATE infrastructure.outbox_event
  SET dead_at = NULL,
      next_attempt_at = clock_timestamp(),
      attempt_count = 0,
      lease_owner = NULL,
      lease_token = NULL,
      lease_until = NULL,
      last_error_code = NULL
  WHERE id = :event_id
    AND dead_at IS NOT NULL
    AND published_at IS NULL
    AND lease_token IS NULL
  RETURNING id, organization_id
)
INSERT INTO infrastructure.audit_event
  (organization_id, actor_user_id, action, target_type,
   target_id, correlation_id, metadata)
SELECT organization_id, :approved_operator_user_id,
       'OUTBOX_REQUEUED', 'OUTBOX_EVENT', id, :incident_correlation_id,
       jsonb_build_object('reasonCode', :approved_reason_code)
FROM reset_event
RETURNING id;
-- Operator MUST confirm exactly one audit row returned; otherwise ROLLBACK.
COMMIT;
```

Транзакция аудирует ровно те события, которые реально сброшены. Перед COMMIT оператор проверяет результат. Никакого сохранения произвольного incident text или PII в metadata. В production обеспечить SQL least privilege и журнал DB действий; это deployment gate, а не реализация PR-003.

## 4. Crash/restore recovery

1. После восстановления БД убедиться в целостности Flyway и отсутствие незавершенных миграций.
2. Не очищать `lease_until` массово: после истечения lease система сама reclaim'ит eligible rows. Если `max_attempts` исчерпан — reaper помечает DEAD.
3. Проверить oldest pending и dead counts, потом постепенно включать настоящий transport только с valid downstream idempotency.
4. Сравнить event IDs на producer и consumer стороне; не приписывать “exactly once” Outbox.
5. При массовой ошибке адаптера отключить dispatcher feature flag, не удалять события и не менять committed business data.

## 5. Production security gates, не закрываемые этим PR

- TLS между сервисами/БД, отдельные runtime/migration роли, резервное копирование, data retention, доступ DBA/JIT, monitoring alert thresholds и SLA/RPO/RTO ещё определяются в deployment.
- Публичные операции с Customer не доступны до SMS OTP и правовой проверки. Ни одно outbox событие не служит доказательством подтверждения телефона.
- External transports, source-specific consumer auth, DLQ handling within broker, regional delivery and data residency требуют отдельного архитектурного решения.
