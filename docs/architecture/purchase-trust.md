# Purchase trust

Ручная покупка — это подтверждение бариста, что чек уже оплачен, и одно начисление Loyalty Core. Платформа не проверяет оплату в кассе. Источник этой операции — `STAFF_ATTESTED`. Источник `POS_VERIFIED` не реализован: нет интеграции с POS, нет идентификатора кассового чека и нет сверки paid state.

Решение — [ADR-0005](../../spec/docs/adr/ADR-0005-staff-attested-purchase.md). HTTP — [docs/api/manual-purchase.md](../api/manual-purchase.md). Таблицы — [docs/data/manual-purchase.md](../data/manual-purchase.md). Лимиты задаёт [runbook](../operations/manual-purchase-policy.runbook.sql).

Флаг `loyalty.purchase.manual.enabled` по умолчанию `false`. Пока он выключен, новые разрешения не создаются и `POST /staff/purchases` не проводит покупку. Customer QR и browser workspace продолжают работать. Bearer `POST /staff/qr/verify` разрешение не создаёт.

## Кто что подтверждает

| Механизм | Что подтверждает |
| --- | --- |
| `STAFF_ATTESTED` | Бариста своей организации и своей точки ввёл сумму уже оплаченного, по его словам, чека |
| `POS_VERIFIED` | Не реализован. Будущая сверка с кассой, не этот поток |
| Customer QR | Одно предъявление membership. Само по себе ledger не меняет |
| Purchase Authorization | Право этой `StaffSession` один раз провести покупку по этому QR. Не bearer |
| `HolderProofVerifier` | Финансовое доказательство держателя. В production `verifies` возвращает `false` |
| Loyalty Core | Единственный расчёт баллов или штампов и единственная запись ledger и outbox |

`HolderProofVerifier` к этому потоку не подключён. ProofCheck не описывает одноразовый QR. Подмена verifier на безусловный успех запрещена. Перед Core сервер ещё раз читает разрешение: organization, location, membership, customer, staff user, `StaffSession`, presentation и источник `STAFF_ATTESTED`.

Синтетический demo subject (`LocalDemoFixture`) не открывает и не проводит ручную покупку.

## Один скан — одно разрешение

`POST /staff/qr/scan` при включённом флаге вызывает `CustomerQrService.consume(..., openPurchase=true)`. После успешного consume, в той же транзакции, `PurchaseScanOpener` вставляет `loyalty.purchase_authorization`. Если вставка не прошла, consume откатывается: QR не считается потраченным без возможности восстановить результат.

Разрешение привязано к organization, location, membership, customer, staff user, `StaffSession`, QR presentation и `STAFF_ATTESTED`. TTL — 5 минут: `expires_at = created_at + interval '5 minutes'`. `created_at` и `expires_at` берутся из одного `now()` транзакции.

Одна presentation — не больше одного разрешения (`qr_presentation_id` UNIQUE). Одна `StaffSession` — не больше одного `ACTIVE`. Второй скан при живом разрешении отвечает `409 PURCHASE_PENDING` и откатывает consume. Просроченное `ACTIVE` перед этой проверкой помечается `EXPIRED`.

Если ответ скана потерян, `GET /staff/purchases/current` возвращает активное разрешение той же `StaffSession`. Чужой сессии оно не отдаётся. Повторный consume того же QR не нужен.

Membership, organization, location и сотрудник берутся из серверного контекста. Тело покупки их не выбирает.

## Жизненный цикл

`ACTIVE` → `COMPLETED`, `CANCELLED` или `EXPIRED`.

До подтверждения бариста может менять сумму. Отказ по сумме, лимиту или правам оставляет `ACTIVE`. Отмена и истечение требуют нового QR. `COMPLETED` повторно не проводится.

Разрешение не помечается `COMPLETED`, пока Core не вернул результат и эта же транзакция соединения не записала operation id, сумму, hash запроса и снимок ответа. После успешного начисления строка не остаётся `ACTIVE`.

## Финансовый commit

`POST /staff/purchases` не аннотирован `@Transactional`. Core отказывается работать внутри чужой Spring-транзакции и открывает свою. Confirm держит замки на отдельном JDBC-соединении (`autoCommit=false`), затем вызывает ровно одну команду:

- последняя `loyalty.program_version` этой организации имеет `POINTS` — `recordPointsPurchase`, `pointsToRedeem = 0`;
- `STAMPS` — `recordStampPurchase`, `paidCoffeeUnits = 1`.

Баллы считает `PointsCalculator` внутри Core. Число штампов бариста не вводит. Сумма хранится в копейках (`grossKopeks`, целое). Для штампов сумма нужна лимитам и операции; порог цикла применяет Core. Один чек штамповой программы даёт одну единицу прогресса. Это ограничение MVP, не второй движок.

Порядок замков confirm, до вызова Core: `purchase_authorization FOR UPDATE`, `identity.staff_session FOR UPDATE`, `identity.staff_browser_session FOR UPDATE`, `loyalty.manual_purchase_policy FOR UPDATE`. Core дальше берёт свои share-замки eligibility и `FOR UPDATE` счёта. С организацией и `staff_user` confirm в `FOR UPDATE` не входит: сброс пароля блокирует их раньше ролей.

`lock_timeout` 2 секунды, `statement_timeout` 10 секунд. Ожидание замка и serialization failure — `409 PURCHASE_BUSY`. Другой сбой SQL — `503`. Отказ до вызова Core не пишет operation. Отказ Core откатывает соединение разрешения, строка остаётся `ACTIVE`.

Ключ идемпотентности Core — UUID разрешения. Клиентский `Idempotency-Key` и сумма дают SHA-256 в `request_hash`. Тот же ключ и та же сумма возвращают сохранённый результат, `replayed=true`, без второй операции. Другая сумма с тем же ключом — `409 IDEMPOTENCY_CONFLICT`.

Если Core уже закоммитил operation, а обновление разрешения не сохранилось, следующий confirm находит operation по organization и ключу, равному id разрешения. Совпавшая сумма повторяет команду Core и затем ставит `COMPLETED`. Другая сумма конфликтует и оставляет `ACTIVE`, чтобы исходную сумму ещё можно было дописать. `GET /staff/purchases/current` строку не завершает.

Выбранная точка browser-сессии должна совпасть с точкой разрешения. Иначе `409 LOCATION_MISMATCH`, операция не создаётся, разрешение остаётся `ACTIVE`. Тело запроса точку не передаёт.

## Поток

```mermaid
sequenceDiagram
    participant PWA as Customer PWA
    participant Scan as POST /staff/qr/scan
    participant Auth as purchase_authorization
    participant Confirm as POST /staff/purchases
    participant Core as Loyalty Core
    participant Card as GET /card

    PWA->>Scan: QR lq1
    Scan->>Auth: consume и insert в одной транзакции
    Auth-->>Scan: ACTIVE, TTL 5 минут
    Confirm->>Auth: FOR UPDATE, сессия, точка, лимиты
    Confirm->>Core: одна команда POINTS или STAMPS
    Core-->>Confirm: operation, ledger, outbox
    Confirm->>Auth: COMPLETED после ответа Core
    PWA->>Card: повторное открытие карты
    Card-->>PWA: read model баланса
```

Карта не хранит финансовое состояние в service worker. Достаточно открыть `/card` снова. Отдельного канала realtime нет.

## Чего этот поток не делает

- Не возвращает покупку и не сторнирует ledger.
- Не принимает идентификатор фискального чека. Два разных QR могут начислить дважды за один бумажный чек. Дедупликация — presentation, затем одно разрешение, затем одна operation, плюс дневные и частотные лимиты.
- Не включает ручные операции для demo subject.
- Не заменяет Bearer verify и не ослабляет `HolderProofVerifier`.
