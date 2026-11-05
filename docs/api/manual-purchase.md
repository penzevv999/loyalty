# Manual purchase API

Синтетические примеры. Это не учётные данные и не подтверждение кассы.

Флаг по умолчанию: `loyalty.purchase.manual.enabled=false`. Пока он выключен, `GET /staff/purchases/current`, `POST /staff/purchases` и `POST /staff/purchases/cancel` отвечают `404` `PURCHASE_DISABLED`. Новые разрешения при скане не создаются. `POST /staff/qr/verify` и выключенный флаг browser этот контракт не включают.

Общие правила:

- Только browser cookie (`credentials = browser`). Bearer и `CustomerSession` эти ручки не проводят: `401 UNAUTHENTICATED`.
- CSRF cookie `staff-csrf` и заголовок `X-CSRF-TOKEN`.
- `Cache-Control: no-store`.
- Тело не выбирает membership, organization, location и staff. Сумма — строка рублей, не число баллов и не число штампов.
- Источник доверия в данных — `STAFF_ATTESTED`. Ответ не говорит, что оплату проверила касса.

Тексты экрана задаются `loyalty.purchase.manual.ui` (`amount-label`, `confirm`, `cancel`, `remaining`, `success`, `amount-result`, `points-result`, `stamps-result`, `balance-result`, `expired`, `rejected`, `limit`, `policy`).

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
| Успех | `200` и активное разрешение сессии |
| Нет активного | `404 NOT_FOUND` |

```json
{
  "authorizationId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  "status": "ACTIVE",
  "locationId": "55555555-5555-4555-8555-555555555555",
  "locationName": "Северная",
  "organizationName": "Северная чашка",
  "membershipId": "22222222-2222-4222-8222-222222222222",
  "expiresAt": "2026-11-05T16:10:00Z",
  "remainingSeconds": 240
}
```

Телефона и сырого QR нет. Чужая сессия это разрешение не видит. Метод разрешение не завершает и денег не пишет.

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
| 409 | `PURCHASE_EXPIRED` | TTL вышел. Строка становится `EXPIRED` |
| 409 | `PURCHASE_CLOSED` | Уже `CANCELLED` или `EXPIRED`, либо завершение не записалось условным UPDATE |
| 404 | `NOT_FOUND` | Чужая сессия, чужая организация, неизвестный id |
| 401 | `UNAUTHENTICATED` | Нет browser cookie, сессия отозвана или истекла |
| 404 | `PURCHASE_DISABLED` | Флаг выключен |

Код отказа Core `IDEMPOTENCY_KEY_REUSED` наружу — `409 IDEMPOTENCY_CONFLICT`. `INVALID_COMMAND` и `INVALID_IDEMPOTENCY_KEY` — `422`. Остальные коды Core — `409` с именем кода.

## POST /staff/purchases/cancel

| | |
| --- | --- |
| Auth | Та же `StaffSession`, что открыла разрешение |
| Тело | `{ "authorizationId": "..." }` |
| Успех | `200`, статус `CANCELLED` |
| Уже закрыто или истекло | `409 PURCHASE_CLOSED`. Если срок вышел в этот момент, строка помечается `EXPIRED` |

Отмена ledger не пишет. После неё нужен новый QR.

## Экран сканера

Секция покупки в существующей странице `/staff/qr`. Скрипт показывает её только при `data-purchase-enabled=true`. После скана видны клиент (название организации и membership id), точка, поле суммы, «Подтвердить покупку», «Отмена», остаток TTL и результат. Полный телефон не показывается. Кнопка подтверждения отключается на время запроса. Ключ идемпотентности — `crypto.randomUUID()` в `sessionStorage` по ключу `purchase-key:` + id разрешения. Это не токен сессии. Повтор запроса с тем же ключом обязателен на сервере даже если кнопку нажали дважды.
