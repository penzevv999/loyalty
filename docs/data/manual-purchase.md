# Manual purchase data model

Миграции `V9__manual_purchase_authorization.sql` и `V10__purchase_authorization_binding.sql`. V1–V9 не изменяются. V10 только ослабляет `ck_purchase_auth_state`: `ACTIVE` может хранить клиентский ключ, hash и сумму вместе, пока operation ещё нет.

Покупка как финансовая операция остаётся `loyalty.operation`. Новые таблицы не дублируют ledger, лоты, циклы и outbox. Они хранят право провести одну ручную покупку и политику лимитов.

## loyalty.manual_purchase_policy

Одна строка на организацию. Пока строки нет, ручное начисление запрещено. Значения по умолчанию миграция не вставляет.

| Колонка | Смысл |
| --- | --- |
| `organization_id` | PK и FK на `organizations.organization` |
| `currency_code` | Только `RUB` |
| `max_check_kopeks` | Потолок одного чека, `> 0` |
| `max_staff_daily_kopeks` | Потолок суммы проведённых покупок этого бариста за местные сутки, `> 0` |
| `max_membership_daily_kopeks` | Потолок суммы проведённых покупок этого membership за местные сутки, `> 0` |
| `min_interval` | Минимальный промежуток между проведёнными покупками того же бариста или того же membership. `>= 0`. Ноль значит «без ожидания» и должен быть записан явно |
| `updated_at`, `updated_by_user_id` | Кто последним записал политику. FK на `identity.staff_user` |

Сутки считаются по `organizations.organization.timezone_id`:

`date_trunc('day', clock_timestamp() AT TIME ZONE timezone_id) AT TIME ZONE timezone_id`

до следующего местного полуночи. В сумму входят `loyalty.operation` со статусом `COMPLETED` или `PENDING`, время — `coalesce(committed_at, created_at)`. Туда же входит чужое `ACTIVE` разрешение, на котором уже записана сумма, но operation ещё нет. Своё разрешение в эту резервную сумму не входит. Статус `COMPLETED` у разрешения для квоты не требуется.

Перед проверкой строка политики блокируется `FOR UPDATE` и держится до конца Core. Под этим замком закрываются чужие просроченные резервы организации, затем считается сумма. Конкурентные confirm одной организации сериализуются на этой строке и не могут вместе превысить потолок. Отказ по лимиту до записи суммы финансовую строку не создаёт и `ACTIVE` не закрывает.

В дневную сумму входит только непросроченный резерв: `ACTIVE`, `gross_kopeks` заполнен, `expires_at` ещё в будущем, своей operation нет. Просроченный резерв без operation закрывается в `EXPIRED` при старте и перед проверкой квоты. Исходная `StaffSession` для этого может быть уже отозвана. Если operation уже есть, резерв не освобождается и сумма остаётся в квоте по времени operation, а не по дню очистки. Очистка ledger не пишет.

Настройка — [runbook](../operations/manual-purchase-policy.runbook.sql). Административного экрана нет.

## loyalty.purchase_authorization

| Колонка | Смысл |
| --- | --- |
| `id` | PK. Он же idempotency key Core |
| `organization_id`, `location_id` | Точка скана. FK `(organization_id, location_id)` → `organizations.location` |
| `membership_id`, `customer_id` | FK `(organization_id, membership_id, customer_id)` → `customers.membership` |
| `staff_user_id`, `staff_session_id` | Кто сканировал. FK на `identity.staff_user` и `identity.staff_session` |
| `qr_presentation_id` | UNIQUE FK на `customers.customer_qr_presentation (presentation_id)` |
| `source` | Только `STAFF_ATTESTED` |
| `status` | `ACTIVE`, `COMPLETED`, `CANCELLED`, `EXPIRED` |
| `created_at`, `expires_at` | `expires_at = created_at + interval '5 minutes'` |
| `completed_at`, `cancelled_at`, `expired_at` | Ровно одна метка, соответствующая статусу |
| `operation_id` | FK `(organization_id, operation_id)` → `loyalty.operation (organization_id, id)`. Только у `COMPLETED` |
| `idempotency_key` | Клиентский ключ HTTP, 1–128 символов. У `ACTIVE` после принятия суммы и у `COMPLETED` |
| `request_hash` | SHA-256 ключа и суммы, 32 байта. Вместе с ключом и суммой |
| `gross_kopeks` | Сумма чека в копейках, `> 0`. У `ACTIVE` это резерв до operation, у `COMPLETED` — сумма проведённой покупки |
| `program_type` | `POINTS` или `STAMPS`, только у `COMPLETED` |
| `response_snapshot` | JSON-объект результата Core, только у `COMPLETED` |

Проверка `ck_purchase_auth_state` после V10: у `ACTIVE` нет operation, снимка и меток закрытия. Ключ, hash и сумма либо все пустые, либо все заполнены. У `COMPLETED` они заполнены, меток отмены и истечения нет. У `CANCELLED` и `EXPIRED` нет `operation_id`, суммы и снимка. Отмена и истечение без operation обнуляют ключ, hash и сумму, иначе проверка не пропускает строку.

Индексы:

- `uq_purchase_auth_one_active_session` — одно `ACTIVE` на `staff_session_id`.
- `idx_purchase_auth_staff_day` и `idx_purchase_auth_member_day` — суммы `COMPLETED` по бариста и membership.

## Идемпотентность и транзакции

Клиентский ключ и сумма коммитятся на `ACTIVE` до вызова Core, пока держится замок политики. Hash сравнивается при повторе. Совпадение ключа и суммы возвращает снимок. Несовпадение — конфликт, новая operation не создаётся.

Core и финализация разрешения — разные соединения. Инвариант квот не требует, чтобы строка разрешения уже была `COMPLETED`: проведённая operation учитывается сразу. Если процесс умер после commit Core и до `COMPLETED`, старт приложения и следующий confirm, cancel или current дописывают строку и не создают вторую operation. Другая сумма конфликтует.

`COMPLETED` не ставится до ответа Core. Откат соединения confirm не оставляет `COMPLETED` без зафиксированной operation. Уже зафиксированную operation этот откат не удаляет и не вычитает из квот.

Перед вызовом Core confirm повторно блокирует то же разрешение и проверяет `ACTIVE`, срок, владельца, точку и полную привязку. Cancel решает исход в той же блокировке строки и политику не берёт. Если cancel уже закоммитил `CANCELLED`, Core не вызывается. Если Core уже закоммитил operation, cancel возвращает её и не ставит `CANCELLED`.

Условный `UPDATE ... WHERE status = 'ACTIVE'` не даёт двум confirm завершить одну строку. Второй ждёт `FOR UPDATE` и видит уже `COMPLETED`.

## Аудит

В `infrastructure.audit_event`, append-only:

| action | Когда |
| --- | --- |
| `PURCHASE_AUTHORIZATION_OPENED` | Вставка в транзакции consume |
| `PURCHASE_COMPLETED` | Вместе с переводом в `COMPLETED`, до commit соединения confirm |
| `PURCHASE_CANCELLED` | Успешная отмена |

`target_type` — `PURCHASE_AUTHORIZATION`. В metadata завершения только `operationId` и `programType`. Телефона и пароля нет. Истечение отдельного audit action не пишет: статус строки — `EXPIRED`.

## Хранение

`COMPLETED` — финансовый след рядом с неизменяемой `loyalty.operation`. Автоматически эти строки не удаляются. Отмена и истечение тоже остаются: по ним видно, что QR был связан с попыткой.

`qr_presentation_id` не даёт удалить presentation, на которую ссылается разрешение. Runbook очистки QR такие строки пропускает. Сырого QR в разрешении нет.

Политика живёт, пока организация её не сменит тем же SQL. Снятие строки снова запрещает ручные начисления. Уже `COMPLETED` операции это не откатывает.
