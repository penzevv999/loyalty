# Manual purchase API

Синтетические примеры. Это не учётные данные и не подтверждение кассы.

Флаг по умолчанию: `loyalty.purchase.manual.enabled=false`. Пока он выключен, `GET /staff/purchases/current`, `POST /staff/purchases` и `POST /staff/purchases/cancel` отвечают `404` `PURCHASE_DISABLED`. Новые разрешения при скане не создаются. `POST /staff/qr/verify` и выключенный флаг browser этот контракт не включают.

Общие правила:

- Только browser cookie (`credentials = browser`). Bearer и `CustomerSession` эти ручки не проводят: `401 UNAUTHENTICATED`.
- CSRF cookie `staff-csrf` и заголовок `X-CSRF-TOKEN`.
- `Cache-Control: no-store`.
- Тело не выбирает membership, organization, location и staff. Сумма — строка рублей, не число баллов и не число штампов.
- Источник доверия в данных — `STAFF_ATTESTED`. Ответ не говорит, что оплату проверила касса.

Тексты экрана задаются `loyalty.purchase.manual.ui` (`amount-label`, `confirm`, `cancel`, `remaining`, `success`, `amount-result`, `points-result`, `stamps-result`, `balance-result`, `expired`, `rejected`, `limit`, `policy`, `next-customer`).

## Что добавляет POST /staff/qr/scan

При включённом флаге успешный scan, кроме прежнего JSON идентификации, возвращает:

```json
{
  "identified": true,
  "purchaseAuthorizationId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "purchaseExpiresAt": "2026-11-05T16:10:00Z"
}
```

Эти поля есть только если разрешение создано. Bearer verify их не возвращает и строку не создаёт. Второй scan при уже `ACTIVE` разрешении этой сессии — `409 PURCHASE_PENDING`, QR не потреблён.

Если ответ потерян, то же разрешение читается так:

## GET /staff/purchases/current

| | |
| --- | --- |
| Auth | Browser cookie этой `StaffSession` |
| Флаг | `loyalty.purchase.manual.enabled` |
| Успех | `200` и активное разрешение сессии, либо восстановленный `COMPLETED` этой сессии за последние 10 минут |
| Нет ни активного, ни недавнего проведённого | `404 NOT_FOUND` |

```json
{
  "authorizationId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "status": "ACTIVE",
  "locationId": "55555555-5555-4555-8555-555555555555",
  "locationName": "Северная",
  "organizationName": "Северная чашка",
  "membershipId": "22222222-2222-4222-8222-222222222222",
  "expiresAt": "2026-11-05T16:10:00Z",
  "remainingSeconds": 240,
  "operationId": null,
  "programType": null,
  "grossKopeks": null,
  "pointsEarned": null,
  "stampsEarned": null,
  "balance": null,
  "replayed": null
}
```

У восстановленного `COMPLETED` заполнены `operationId`, программа, сумма, начисление и `balance`, `replayed` равен `true`. Телефона и сырого QR нет. Чужая сессия это разрешение не видит. Метод может дописать связь разрешения с уже проведённой operation. Новую operation он не создаёт.

## POST /staff/purchases

| | |
| --- | --- |
| Auth | Browser cookie. Сессия, роль `BARISTA`, assignment и выбранная точка проверяются снова |
| CSRF | Обязателен |
| Заголовок | `Idempotency-Key`, 1–128 символов `0x21`–`0x7E` |
| Тело | `authorizationId`, `amount`, `confirmed: true` |
| Сумма | Строка `^[0-9]{1,12}(\\.[0-9]{1,2})?$`. `100` — 100 рублей, 10000 копеек. Ноль, запятая, экспонента и знак минус — `422` |
| Успех | `200`, одно начисление Core, разрешение `COMPLETED` |

```json
{
  "authorizationId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "amount": "200.00",
  "confirmed": true
}
```

Ответ POINTS:

```json
{
  "operationId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
  "programType": "POINTS",
  "grossKopeks": 20000,
  "pointsEarned": 10,
  "stampsEarned": null,
  "balance": 10,
  "replayed": false
}
```

Для `STAMPS` заполнен `stampsEarned` (всегда 1 на этот чек), `pointsEarned` пуст, `balance` — прогресс цикла, который вернул Core. Повтор того же ключа и той же суммы: `replayed: true` и те же идентификаторы. Вторая operation не создаётся.

Ошибки, при которых `ACTIVE` сохраняется, если разрешение ещё не истекло и не отменено:

| HTTP | code | Когда |
| --- | --- | --- |
| 422 | `VALIDATION_ERROR` | Нет подтверждения, плохая сумма или ключ |
| 403 | `POLICY_REQUIRED` | Нет строки политики организации |
| 403 | `ACCESS_DENIED` | Нет роли, assignment, membership или organization недействительны, demo subject |
| 409 | `LIMIT_EXCEEDED` | Чек, дневной потолок бариста, дневной потолок membership или частота |
| 409 | `LOCATION_MISMATCH` | Выбранная точка browser-сессии не точка разрешения |
| 409 | `IDEMPOTENCY_CONFLICT` | Тот же ключ и другая сумма, либо Core уже записал другую сумму |
| 409 | `PROGRAM_NOT_CONFIGURED` | Нет поддерживаемой версии программы |
| 409 | `PURCHASE_BUSY` | Конкурентный замок |

Закрытое разрешение:

| HTTP | code | Когда |
| --- | --- | --- |
| 409 | `PURCHASE_EXPIRED` | TTL вышел, и проведённой operation нет. Строка становится `EXPIRED` |
| 409 | `PURCHASE_CLOSED` | Уже `CANCELLED` или `EXPIRED`, и проведённой operation нет |
| 503 | `SERVICE_UNAVAILABLE` | Сбой после commit Core, пока связь разрешения не записана. Operation остаётся и учитывается в лимитах |
| 404 | `NOT_FOUND` | Чужая сессия, чужая организация, неизвестный id |
| 401 | `UNAUTHENTICATED` | Нет browser cookie, сессия отозвана или истекла |
| 404 | `PURCHASE_DISABLED` | Флаг выключен |

Код отказа Core `IDEMPOTENCY_KEY_REUSED` наружу — `409 IDEMPOTENCY_CONFLICT`. `INVALID_COMMAND` и `INVALID_IDEMPOTENCY_KEY` — `422`. Остальные коды Core — `409` с именем кода.

## POST /staff/purchases/cancel

| | |
| --- | --- |
| Auth | Та же `StaffSession`, что открыла разрешение |
| Тело | `{ "authorizationId": "..." }` |
| Успех без operation | `200` и пустое тело, статус `CANCELLED` |
| Уже есть проведённая operation | `200` и то же тело, что у confirm: `operationId` и результат. Статус становится `COMPLETED`, покупка не скрывается |
| Operation ещё `PENDING` | `409 PURCHASE_BUSY`. Строка не отменяется |
| Уже закрыто или истекло, operation нет | `409 PURCHASE_CLOSED`. Если срок вышел в этот момент, строка помечается `EXPIRED` |
| 409 или 5xx | Покупка не считается отменённой. Экран форму не прячет |

Отмена ledger не пишет. После отмены без operation нужен новый QR. `409` и `5xx` успешную отмену не означают.

## Экран сканера

Секция покупки в существующей странице `/staff/qr`. Скрипт показывает её только при `data-purchase-enabled=true`. После скана видны клиент (название организации и membership id), точка, поле суммы, «Подтвердить покупку», «Отмена», остаток TTL и результат. Полный телефон не показывается. Кнопка подтверждения отключается на время запроса и снова включается для нового разрешения. После успеха остаётся результат и кнопка «Следующий клиент» (`next-customer`). Она очищает сумму, разрешение и сообщения и возвращает сканер к готовности. Подтверждение следующего клиента не требует перезагрузки страницы.

Отмена смотрит HTTP-статус. `409` и `5xx` не прячут форму и не показывают успешную отмену. Если сервер вернул `operationId`, экран показывает проведённый результат, а не отмену.

Ключ идемпотентности — `crypto.randomUUID()` в `sessionStorage` по ключу `purchase-key:` + id разрешения. Это не токен сессии. Повтор запроса с тем же ключом обязателен на сервере даже если кнопку нажали дважды.
