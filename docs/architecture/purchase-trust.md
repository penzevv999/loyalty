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

До подтверждения бариста может менять сумму. Отказ по сумме, лимиту или правам оставляет `ACTIVE` и не записывает сумму на разрешение. Принятая сумма и клиентский ключ записываются на `ACTIVE` до вызова Core. Отмена и истечение без проведённой operation требуют нового QR и стирают эту привязку. `COMPLETED` повторно не проводится.

`COMPLETED` на разрешении — восстановленная связь с уже проведённой operation, а не доказательство, что начисление произошло. Доказательство — строка `loyalty.operation`.

## Финансовая истина

Источник истины для квот, частоты, отмены и истечения — `loyalty.operation` с `kind = PURCHASE`, scope `PURCHASE_POINTS` или `PURCHASE_STAMPS` и `idempotency_key`, равным UUID разрешения.

Учитываются `COMPLETED` и `PENDING`. `PENDING` — ещё не известный исход: его сумма входит в квоту, отмена и истечение его не прячут, confirm отвечает `409 PURCHASE_BUSY`. В текущем Core `PENDING` живёт в той же транзакции, что и завершение, поэтому после перезапуска его обычно нет. Если такая строка всё же видна, поведение закрытое.

Время операции для местных суток — `coalesce(committed_at, created_at)` в `organizations.organization.timezone_id`. Восстановление на следующий день не переносит вчерашнюю покупку в сегодняшнюю квоту.

Пока operation ещё нет, непросроченное `ACTIVE` с уже записанными `gross_kopeks` считается временным резервом и входит в дневную сумму. В частоту резерв не входит: интервал начинает только реальная operation. Своё разрешение confirm из резерва исключает, чтобы повтор не посчитал одну сумму дважды. Просроченный резерв без operation в сумму не входит и не переносится в следующие местные сутки.

Отсутствие `COMPLETED` у разрешения не означает, что начисления не было.

## Восстановление

Перед Core, пока строка политики держится `FOR UPDATE`, отдельное соединение коммитит на разрешении клиентский ключ, SHA-256 ключа и суммы и `gross_kopeks`. Затем Core проводит ровно одну operation. Если после этого финализация разрешения не сохранилась, operation и привязка уже лежат в базе.

`PurchaseRecoveryRunner` при старте вызывает `reconcileOutstanding`. Тот же проход делают confirm, cancel, current и открытие следующего скана. Он находит operation `COMPLETED`, у которой разрешение ещё не `COMPLETED`, и при наличии сохранённых ключа и hash переводит строку в `COMPLETED`, пишет `operation_id`, снимок и audit `PURCHASE_COMPLETED`. Повторный POST исходного браузера для этого не нужен.

Одна authorization UUID — не больше одной финансовой operation: ключ Core равен этому UUID, уникальный индекс Core не пускает вторую.

Если клиентский ключ не был сохранён до commit Core, автоматическое `COMPLETED` не подставляет hash запроса Core. Квоты такую operation всё равно учитывают. Следующий confirm с той же суммой записывает предъявленный ключ и восстанавливает результат. Другая сумма — `409 IDEMPOTENCY_CONFLICT`.

Отмена и истечение после commit Core не ставят `CANCELLED` или `EXPIRED` и не вычитают сумму из квот. Cancel возвращает результат operation. Confirm после истечения срока восстанавливает ту же operation, а не `PURCHASE_EXPIRED`.

Потеря `StaffSession` не удаляет operation. Следующая проверка лимитов читает её по `actor_user_id` и `membership_id`.

Отмена и confirm сериализуются на строке разрешения. После записи привязки confirm снова берёт `purchase_authorization FOR UPDATE` и до вызова Core проверяет статус `ACTIVE`, срок, владельца, выбранную точку, привязку ключа, hash и суммы и отсутствие operation. Core вызывается только после этих проверок, и замок строки держится до конца записи `COMPLETED`. Cancel в это окно не может поставить `CANCELLED`. Если cancel уже закоммитил `CANCELLED` до этого замка, confirm Core не вызывает. Если operation уже `COMPLETED`, cancel возвращает её результат и не сообщает отмену без начисления.

Резерв без operation не переживает срок разрешения. `reconcileOutstanding` при старте и проверка квот перед суммой закрывают просроченное `ACTIVE` с суммой, если нет `COMPLETED` или `PENDING` operation: строка становится `EXPIRED`, ключ, hash и сумма обнуляются. Действительность исходной `StaffSession` для этого не нужна. Если operation уже есть и сохранённые ключ, hash и сумма совпадают, та же процедура восстанавливает `COMPLETED` и сумму из квот не убирает. Пока confirm держит замок строки, очистка ждёт и не освобождает резерв раньше исхода Core. Ledger очистка не меняет. Состояние «Core committed, разрешение `CANCELLED`, привязка стёрта» на этом пути не создаётся. Если такая строка уже есть, operation не удаляется и остаётся в квотах; неизвестный клиентский ключ не синтезируется, а повтор с другой суммой конфликтует.

Exactly-once здесь означает: один UUID разрешения даёт не больше одной operation Core. Доставка HTTP-ответа exactly-once не обещается. Потерянный ответ восстанавливается повтором того же ключа и той же суммы или серверным reconciliation.

## Финансовый commit

`POST /staff/purchases` не аннотирован `@Transactional`. Core отказывается работать внутри чужой Spring-транзакции и открывает свою. Confirm вызывает ровно одну команду:

- последняя `loyalty.program_version` этой организации имеет `POINTS` — `recordPointsPurchase`, `pointsToRedeem = 0`;
- `STAMPS` — `recordStampPurchase`, `paidCoffeeUnits = 1`.

Баллы считает `PointsCalculator` внутри Core. Число штампов бариста не вводит. Сумма хранится в копейках (`grossKopeks`, целое). Для штампов сумма нужна лимитам и операции; порог цикла применяет Core. Один чек штамповой программы даёт одну единицу прогресса. Это ограничение MVP, не второй движок.

Порядок замков. Короткое чтение берёт `purchase_authorization FOR UPDATE` и отпускает его до замка политики. Затем соединение лимитов берёт `manual_purchase_policy FOR UPDATE` и держит его до конца Core. Под этим замком оно закрывает чужие просроченные резервы этой организации и считает квоту. Второе соединение пишет привязку: `purchase_authorization FOR UPDATE`, затем `staff_session` и `staff_browser_session FOR UPDATE`, коммитит и отпускает эти замки. Соединение лимитов снова берёт то же разрешение `FOR UPDATE` и держит его вместе с политикой на время Core. Повторная проверка статуса, срока, контекста и привязки делается уже под этим замком. Сессия на время Core читается без `FOR UPDATE`. Cancel и очистка резерва берут только `purchase_authorization FOR UPDATE` и политику не ждут, поэтому не встают в цикл с confirm. Confirm не берёт `FOR UPDATE` на organization и `staff_user`: сброс пароля блокирует их раньше. Удержание сессии на время Core вернуло бы цикл ожидания со сбросом пароля. `lock_timeout` после уже проведённой operation не создаёт вторую: повтор находит ту же operation.

`lock_timeout` 2 секунды, `statement_timeout` 10 секунд. Ожидание замка и serialization failure — `409 PURCHASE_BUSY`. Другой сбой SQL — `503`. Отказ до вызова Core не пишет operation. Если Core уже закоммитил, а финализация разрешения упала, соединение лимитов откатывается, operation остаётся, и следующий расчёт квоты её видит.

Ключ идемпотентности Core — UUID разрешения. Клиентский `Idempotency-Key` и сумма дают SHA-256 в `request_hash`. Тот же ключ и та же сумма возвращают сохранённый результат, `replayed=true`, без второй операции. Другая сумма с тем же ключом — `409 IDEMPOTENCY_CONFLICT`.

`GET /staff/purchases/current` для той же сессии сначала восстанавливает незавершённую связь. Если активного разрешения нет, десять минут после `completed_at` он отдаёт восстановленный `COMPLETED` вместе с результатом. Денег этот метод не пишет.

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
    Confirm->>Auth: политика FOR UPDATE, затем привязка суммы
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
