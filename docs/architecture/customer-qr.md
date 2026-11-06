# Customer QR

QR в этом сервисе идентифицирует клиента перед бариста. Consume сам не пишет баланс, штампы, награды, ledger, operation или outbox и не заменяет `HolderProofVerifier`. При включённом `loyalty.purchase.manual.enabled` браузерный scan в той же транзакции создаёт Purchase Authorization. Начисление делает отдельный запрос через Loyalty Core. Для этого пути D-02 принят как `STAFF_ATTESTED`: [purchase trust](purchase-trust.md). `POS_VERIFIED` не реализован.

Текущий клиентский канал MVP — Web/PWA. Apple, Google и Huawei Wallet отложены. Историческое ТЗ, где Wallet был обязательным носителем, сохранено и помечено как historical: [ТЗ v0.10](../../spec/docs/01_requirements/TZ_MVP_Loyalty_SaaS_Coffee_RU_v0_10_2026-10-20.md). Контракт API — [docs/api/customer-qr.md](../api/customer-qr.md). Таблица — [docs/data/customer-qr.md](../data/customer-qr.md). Решение — [ADR-0003](../../spec/docs/adr/ADR-0003-opaque-short-lived-one-time-customer-qr.md).

## Границы

| Механизм | Что подтверждает |
| --- | --- |
| `CustomerSession` | Доступ клиента к своей Web Card |
| `TrustedDeviceGrant` | Обновление клиентской сессии на устройстве |
| `StaffSession` | Что запрос делает сотрудник |
| MemberContext B1/B2 | Отдельный контекст финансового предъявления membership |
| `HolderProofVerifier` | Финансовое доказательство держателя. В production проверка закрыта |
| Customer QR | Одно конкретное предъявление карты этой сессии |

Эти механизмы не подменяют друг друга. Идентификаторы organization и membership из тела запроса бариста игнорируются.

## Протокол

Payload: `lq1.` и 32 байта из `SecureRandom`, в base64url без padding. В PostgreSQL хранится только SHA-256 этих 32 байт. В payload нет телефона, токенов сессии, устройства, recovery-кода, постоянного credential membership и финансовых данных.

Срок кода не длиннее сессии:

`effectiveExpiresAt = min(issuedAt + loyalty.customer.qr.ttl, customerSession.expiresAt)`

`issuedAt` — это `clock_timestamp()` после замков выдачи. Настроенный TTL по умолчанию 60 секунд. Если до конца `CustomerSession` меньше секунды, выдача отвечает `403 SESSION_CLOSED` и строку не создаёт. Если сессия ещё жива, но короче настроенного TTL, код выдаётся на оставшееся время, а `X-QR-Refresh-After-Seconds` равен `0`: повторный POST в ту же умирающую сессию не планируется. Картинка скрывается по консервативному остатку. Переход на `/card` ждёт, пока истечёт серверный срок, и выполняется один раз. Уже принятый trusted-device lifecycle выпускает новую сессию только когда текущая перестала быть действительной.

Consume заново читает `clock_timestamp()` после своих замков и отклоняет код, когда вышло время presentation или `CustomerSession`. Клиентский таймер это не заменяет. Он берёт разницу `X-QR-Expires-At − X-QR-Server-Time`, вычитает полное время запроса и считает остаток по `performance.now()`. В ноль картинка скрывается сразу. Ошибка обновления тоже убирает прежнюю картинку. Часы телефона в расчёт не входят.

Повторная выдача в той же `CustomerSession` отзывает предыдущий неиспользованный код этой сессии. Живая сессия того же клиента свой код не теряет. Logout и recovery отзывают сессии клиента и их QR в той же транзакции. Обновление сессии через trusted device отзывает QR только у уже истёкших или отозванных сессий.

Успешный consume один. Условный `UPDATE ... WHERE consumed_at IS NULL` меняет ноль или одну строку. Откат транзакции оставляет неистёкший код доступным.

## Поток

```mermaid
sequenceDiagram
    participant PWA
    participant Issue as POST /card/qr
    participant DB as PostgreSQL
    participant Scan as POST /staff/qr/verify
    PWA->>Issue: Cookie CustomerSession и CSRF
    Issue->>DB: FOR UPDATE customer, затем session
    Note over Issue,DB: clock_timestamp() после блокировок
    Issue->>DB: revoke QR этой сессии, insert token_hash
    Issue-->>PWA: PNG, Cache-Control no-store, effective expiry headers
    Scan->>DB: FOR UPDATE customer, затем presentation, затем session, затем staff_session
    Note over Scan,DB: clock_timestamp() после блокировок
    Scan->>DB: проверка barista и location, один UPDATE consume
    Scan-->>Scan: membership, organization, location
```

Bearer verify финансовые таблицы не изменяет. Browser scan при выключенном флаге ручной покупки тоже. При включённом флаге та же транзакция consume вставляет одну `loyalty.purchase_authorization` и откатывает consume, если вставка не прошла. Ledger, operation и outbox этот запрос не пишет.

## Блокировки

Оба пути сначала ищут строку по hash без блокировки и затем берут `customers.customer` `FOR UPDATE`. Это тот же первый замок, что у refresh, logout и recovery в PR-007-B. Дальше порядки разные, и это не один общий список.

Выдача: `Customer → CustomerSession → QR presentation`.

1. `customers.customer` `FOR UPDATE`.
2. `customers.customer_session` `FOR UPDATE`.
3. Отзыв прежнего кода этой сессии и `INSERT` новой presentation. Новая строка и `StaffSession` здесь не блокируются.

Consume: `Customer → QR presentation → CustomerSession → StaffSession`.

1. `customers.customer` `FOR UPDATE`.
2. `customers.customer_qr_presentation` `FOR UPDATE`.
3. `customers.customer_session` `FOR UPDATE`.
4. `identity.staff_session` `FOR UPDATE`.

Presentation на consume берётся раньше сессии, потому что сессия известна только из уже заблокированной строки кода. На выдаче сессия известна из cookie, поэтому она блокируется до вставки presentation. Менять рабочий порядок ради одного списка не нужно.

Organization, location, membership и role читаются без `FOR SHARE` / `FOR UPDATE`. MemberContext берёт share-блокировки организации раньше клиента. Повторять этот порядок после замка клиента нельзя: получится deadlock. Поэтому одновременный отзыв роли бариста не даёт гарантии сильнее уже принятого контракта B2. Отзыв `CustomerSession` и `StaffSession` сериализуется этими замками. Транзакция не обещает сериализацию с ролью или организацией.

Время TTL и срока сессий читается после ожидания замка, а не в начале транзакции: `now()` заморожен на старте транзакции и врёт, пока запрос ждёт.

## Кто может получить и принять код

Выдача требует живую `CustomerSession`, флаг `loyalty.customer.qr.enabled`, customer `ACTIVE`, membership `ACTIVE`, organization `APPROVED`. Фаза витрины `incomplete` («Баланс ещё не открыт») код не запрещает. `FROZEN` и синтетический demo subject (`LocalDemoFixture`) код не получают. Чужой membership из формы не читается.

Приём требует флаг `loyalty.staff.qr-scan.enabled`, живую `StaffSession`, активную роль `BARISTA` и активное назначение на location этой же organization. Чужая organization получает тот же `QR_REJECTED`, что и неизвестный код, без идентификатора membership. Телефон и сырой payload в ответ не входят.

Пока scanner выключен, `GET /staff/qr`, verify и scan отвечают 404. Браузерный вход бариста описан отдельно: [staff-browser](staff-browser.md). Страница сканера шлёт payload на `POST /staff/qr/scan` с cookie. Bearer `POST /staff/qr/verify` остаётся прежним контрактом.

## Ошибки

Неизвестный, чужой и неавторизованный код: `400 QR_REJECTED`. Для бариста своей организации: `409 QR_CONSUMED`, `422 QR_EXPIRED`, `422 QR_REVOKED`, `422 QR_INACTIVE`. Выключенный флаг: `404 QR_DISABLED`. Нет клиентской сессии: `403 SESSION_CLOSED`. Слишком частая выдача: `429 QR_RATE_LIMITED`, предыдущий код остаётся. Ошибка записи: `503`, транзакция откатывается.

## Ограничения

- Флаги по умолчанию выключены. Пилот включает их явно.
- Нет автоматической очистки строк. Пока её нет, действует [runbook](../operations/customer-qr-retention.runbook.sql).
- Лимит выдачи считается по строкам в PostgreSQL и работает на нескольких инстансах. Отзыв роли без блокировки role-строки — гонка уровня B2.
- Камера проверяется в secure context. Если `BarcodeDetector` нет, страница использует vendored jsQR. Аппаратный сканер вводит текст в поле на странице. Физическая камера этим репозиторием не подтверждена.
- Сам QR не является начислением. Разрешение на одну покупку и финансовый commit описаны в [purchase trust](purchase-trust.md). Bearer verify разрешение не создаёт.
