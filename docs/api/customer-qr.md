# Customer QR API

Синтетические примеры. Это не учётные данные.

Флаги по умолчанию: `loyalty.customer.qr.enabled=false`, `loyalty.staff.qr-scan.enabled=false`. Пока флаг выключен, соответствующий метод отвечает `404` `QR_DISABLED`.

Общие правила:

- Секрет не пишется в URL, query, логи и JSON ошибок.
- Успешная выдача — PNG, не JSON с сырым кодом.
- `Cache-Control: no-store`.
- Один успешный consume на один код.
- Тело verify не выбирает membership. Поля `organizationId` и `membershipId`, если их прислали, игнорируются.

## POST /card/qr

Выдаёт новый одноразовый QR для текущей `CustomerSession`.

| | |
| --- | --- |
| Auth | Cookie клиентской сессии. Имя зависит от `loyalty.customer.cookie-secure` |
| CSRF | Обязателен, cookie `customer-csrf` и поле `_csrf` |
| Флаг | `loyalty.customer.qr.enabled` |
| TTL | `min(issuedAt + loyalty.customer.qr.ttl, customerSession.expiresAt)`. Настроенный TTL по умолчанию `PT60S` |
| Повтор | Предыдущий живой код этой сессии отзывается |
| Лимит | `min-interval` (по умолчанию 5 секунд) и `max-per-window` (30 за `rate-window` 15 минут) на сессию |
| Side effects | Строка `customers.customer_qr_presentation`, событие `QR_ISSUED`. Финансовых записей нет |

Запрос: `POST /card/qr` с form field `_csrf`. Произвольный `membershipId` не меняет владельца кода.

Ответ `200`, `Content-Type: image/png`:

```http
Cache-Control: no-store
X-QR-Expires-At: 2026-10-26T18:00:00Z
X-QR-Server-Time: 2026-10-26T17:59:00Z
X-QR-Ttl-Seconds: 60
X-QR-Refresh-After-Seconds: 45
```

`X-QR-Expires-At` — эффективный срок, уже обрезанный по `CustomerSession`. `X-QR-Server-Time` — тот же `clock_timestamp()`, по которому этот срок посчитан. Оба значения в UTC. Сырого `lq1` в заголовках нет.

`X-QR-Ttl-Seconds` — целые секунды от `X-QR-Server-Time` до `X-QR-Expires-At`. `X-QR-Refresh-After-Seconds` больше нуля только когда ограничивает настроенный TTL, а не конец сессии. Ноль значит: этот код не обновлять новым POST в ту же сессию. Клиент считает остаток как `X-QR-Expires-At − X-QR-Server-Time` минус время запроса и ведёт локальный отсчёт по монотонным часам. В ноль картинка скрывается. Если заголовок обновления равен нулю, страница один раз переходит на `/card`, чтобы существующий trusted-device flow открыл новую сессию. Ошибка запроса убирает прежнюю картинку. Повторный POST выпускает следующий код только пока сессия длиннее этого кода.

Ошибки:

| HTTP | code | Когда |
| --- | --- | --- |
| 403 | CSRF | Нет CSRF |
| 403 | `SESSION_CLOSED` | Нет, истекла, отозвана сессия, или до её конца меньше одной секунды |
| 403 | `QR_UNAVAILABLE` | Membership не ACTIVE, организация не APPROVED, demo subject |
| 404 | `QR_DISABLED` | Флаг выключен |
| 429 | `QR_RATE_LIMITED` | Слишком часто. Текущий код не отзывается |
| 503 | `SERVICE_UNAVAILABLE` | Некорректный TTL или сбой записи |

## POST /staff/qr/verify

Принимает считанный payload и location, в которой работает бариста.

| | |
| --- | --- |
| Auth | `Authorization: Bearer` действующей `StaffSession` |
| CSRF | Не используется: staff API stateless, как остальные `/v1` staff-методы. Защита — bearer |
| Флаги | Оба: customer QR и staff scanner |
| Permission | `BARISTA` в organization кода и ACTIVE assignment на переданный location |
| Side effects | Одна строка помечается consumed. Баланс, ledger, циклы, награды, operation и outbox не меняются. Purchase Authorization этот метод не создаёт |

```json
{
  "payload": "lq1.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
  "locationId": "55555555-5555-4555-8555-555555555555"
}
```

Успех `200`:

```json
{
  "identified": true,
  "membershipId": "22222222-2222-4222-8222-222222222222",
  "organizationId": "11111111-1111-4111-8111-111111111111",
  "membershipState": "ACTIVE",
  "locationId": "55555555-5555-4555-8555-555555555555",
  "organizationName": "Северная чашка"
}
```

В ответе нет телефона, customer session, device grant, recovery-кода и сырого QR.

Ошибки:

| HTTP | code | Кому видно различие |
| --- | --- | --- |
| 401 | `UNAUTHENTICATED` | Нет bearer |
| 404 | `QR_DISABLED` | Флаг выключен, код не потреблён |
| 400 | `QR_REJECTED` | Неизвестный, битый, чужая organization, нет роли или location. Тело одинаковое |
| 409 | `QR_CONSUMED` | Бариста этой organization |
| 422 | `QR_EXPIRED` | Бариста этой organization. Также если сессия клиента истекла по времени |
| 422 | `QR_REVOKED` | Бариста этой organization. Logout, recovery или повторная выдача |
| 422 | `QR_INACTIVE` | Membership не ACTIVE или организация не APPROVED |
| 422 | `VALIDATION_ERROR` | Нет `locationId` |

Повтор того же payload после успеха возвращает `QR_CONSUMED`. Два параллельных consume дают один успех. Если транзакция откатилась и TTL ещё не вышел, следующий verify может пройти.

## GET /staff/qr

HTML сканера. Список точек строится из назначений этого сотрудника, а не из query-параметра. Страница открывается browser cookie или прежним `Authorization: Bearer`. Без сессии — `401`. При выключенном scanner — `404`.

Камера включается кнопкой и только в secure context. Поле «Код со сканера» принимает строку от аппаратного сканера. Скрипт страницы вызывает `POST /staff/qr/scan` (cookie и CSRF). Bearer-контракт `POST /staff/qr/verify` не меняется и из JavaScript не вызывается. Вход в браузер — [staff-browser](staff-browser.md).
