# Staff browser API

Синтетические примеры. Это не учётные данные.

Флаг по умолчанию: `loyalty.staff.browser.enabled=false`. Пока он выключен, login, workspace, logout и `POST /staff/qr/scan` отвечают `404` `BROWSER_DISABLED`. `POST /staff/qr/verify` и `POST /v1/staff/sessions` от этого флага не зависят.

Общие правила браузерных страниц:

- `Cache-Control: no-store`.
- CSRF cookie `staff-csrf` (`HttpOnly`, `SameSite=Lax`, `Secure` по `loyalty.staff.browser.cookie-secure`) и поле `_csrf` или заголовок `X-CSRF-TOKEN`. Токен, вшитый в страницу, остаётся действительным для следующих запросов этой страницы: успешный вход в SecurityContext его не заменяет. Токен, вшитый в страницу, остаётся действительным для следующих запросов этой страницы: успешный вход в SecurityContext его не заменяет.
- Session cookie не попадает в URL, HTML и JavaScript.
- Ошибки входа не различают неизвестное имя, неверный пароль, `DISABLED` и отсутствие роли `BARISTA`.

## GET /staff/login

Форма входа.

| | |
| --- | --- |
| Auth | Нет |
| CSRF | Cookie и скрытое поле выдаются вместе со страницей |
| Флаг | `loyalty.staff.browser.enabled` |
| Cookie | Не создаёт `StaffSession`. Если живая browser-сессия уже есть, ответ `302` на `/staff/workspace` |
| Cache-Control | `no-store` |

`?expired=1` показывает текст окончания сессии. Другие query-параметры на страницу не выводятся.

Ошибки: `404 BROWSER_DISABLED`, если флаг выключен.

## POST /staff/login

| | |
| --- | --- |
| Auth | Имя и пароль в теле формы. Query string отклоняется |
| CSRF | Обязателен |
| Флаг | `loyalty.staff.browser.enabled` |
| Проверки | Пароль, статус `ACTIVE`, активная роль `BARISTA` в организации `APPROVED` |
| Успех | `302 /staff/workspace` и session cookie |
| Неуспех | `401` и та же форма с общим текстом. Cookie сессии нет |

Cookie при успехе:

```http
Set-Cookie: __Host-staff-session=<token>; Path=/; Max-Age=...; HttpOnly; Secure; SameSite=Lax
```

Без `Domain`. При `cookie-secure=false` имя `staff-session` и атрибута `Secure` нет: так локальный HTTP может сохранить cookie. `__Host-` требует `Secure`.

Пять неверных паролей известной учётной записи запирают её на 15 минут. Страница и статус остаются теми же `401`, чтобы не подсказывать, существует ли имя. `POST /v1/staff/sessions` по-прежнему отвечает `429` на этой блокировке.

Пароль в `Set-Cookie`, `Location` и теле ответа не возвращается.

## POST /staff/logout

| | |
| --- | --- |
| Auth | Browser cookie |
| CSRF | Обязателен |
| Эффект | `StaffSession` отзывается тем же logout, что и `DELETE /v1/staff/sessions/current`. Cookie стирается |
| Ответ | `302 /staff/login` |

## GET /staff/workspace

| | |
| --- | --- |
| Auth | Browser cookie. Bearer без cookie не входит |
| CSRF | Нужен для форм выбора точки и выхода |
| Ответ | HTML: название кофейни, роль «Бариста», выбранная точка, остаток сессии, ссылка на сканер, выход |
| Cache-Control | `no-store` |

Точки только из активных assignment. Если выбора ещё не было и точка одна, сервер записывает её. Если точек несколько, нужен явный POST. Чужая организация не показывается. Телефон клиента на страницу не выводится.

Если сохранённая точка больше не разрешена, GET оставляет её id, показывает «Прежняя точка недоступна. Выберите точку снова.» и список текущих точек. Другая точка, в том числе последняя оставшаяся, сама не записывается. Ссылка на сканер в этом состоянии скрыта.

Без cookie и с `Accept: application/json` — `401`. Обычный GET документа без сессии — `302 /staff/login`.

## POST /staff/workspace/location

| | |
| --- | --- |
| Auth | Browser cookie |
| CSRF | Обязателен |
| Тело | `locationId` формы |
| Успех | `302 /staff/workspace`, выбор записан |
| Отказ | `403` и та же страница с текстом «Эта точка недоступна». Чужой, архивный и снятый assignment не выбираются |

Записанный id сам по себе право на scan не даёт.

## GET /staff/qr

HTML сканера. Открывается и browser cookie, и прежним `Authorization: Bearer`. Без сессии — `401`. При выключенном `loyalty.staff.qr-scan.enabled` — `404 QR_DISABLED`. Выключенный browser flag bearer-доступ к этой странице не закрывает.

Для browser cookie страница показывает точку из `staff_browser_session.selected_location_id` и не берёт её из query. Выбор заново проверяется по assignment. Если точек несколько и ничего не выбрано, страница просит выбрать точку в смене и не показывает сканер. Если точка одна и выбора ещё не было, сервер записывает её в browser-сессию. Недоступный сохранённый выбор не подменяется другой точкой. Bearer-страница по-прежнему строит список из assignment: `POST /staff/qr/verify` получает `locationId` от клиента.

Камера включается кнопкой и только в secure context. Поле принимает код аппаратного сканера. Скрипт страницы отправляет payload на `POST /staff/qr/scan` с cookie и `X-CSRF-TOKEN`. Bearer в JavaScript не подставляется. При `401` скрипт останавливается и уходит на `/staff/login`.

## POST /staff/qr/scan

Cookie-версия проверки QR. Логику consume не копирует: вызывает тот же сервис, что `POST /staff/qr/verify`.

| | |
| --- | --- |
| Auth | Browser cookie. Заголовок Bearer эту ручку не авторизует |
| CSRF | Обязателен |
| Флаги | `loyalty.staff.browser.enabled`, `loyalty.customer.qr.enabled`, `loyalty.staff.qr-scan.enabled` |
| Тело | `payload`. `locationId` необязателен и может только повторить сохранённый выбор. `organizationId` и `membershipId` игнорируются |
| Cache-Control | `no-store` |
| Side effects | Одна presentation помечается consumed. `consumed_at_location_id` равен проверенному выбору browser-сессии. Ledger, operation и outbox не пишутся. При `loyalty.purchase.manual.enabled=true` в той же транзакции создаётся одно Purchase Authorization. Контракт — [manual purchase](manual-purchase.md) |

Рабочая точка читается из текущей `StaffBrowserSession`, а не из первой точки списка. Перед `consume` сервер снова проверяет сессию, роль `BARISTA`, организацию, статус точки и действующее назначение. Сохранённый id сам права не даёт. Запрос не меняет выбранную точку.

Успех `200` — тот же JSON, что у verify: `identified`, `membershipId`, `organizationId`, `membershipState`, `locationId`, `organizationName`. Телефона и сырого QR в ответе нет. Если ручная покупка включена и разрешение создано, добавляются `purchaseAuthorizationId` и `purchaseExpiresAt`. Bearer verify эти поля не возвращает.

Нет сохранённого или он уже недоступен — `409 LOCATION_REQUIRED`, QR не потреблён. `locationId` в теле не совпал с выбором — `403 ACCESS_DENIED`, выбор и QR не меняются. Ошибки consume те же: `400 QR_REJECTED`, `409 QR_CONSUMED`, `422 QR_EXPIRED`, `422 QR_REVOKED`, `422 QR_INACTIVE`, `422 VALIDATION_ERROR`, `404 QR_DISABLED`. Нет cookie, сессия отозвана или истекла — `401`. Нет CSRF — `403`. Флаг browser выключен — `404 BROWSER_DISABLED`.

## POST /staff/qr/verify

Контракт Bearer не изменился. CSRF нет, потому что браузер этот токен сам не прикладывает. Cookie без заголовка `Authorization` на эту ручку не входит. Описание ответа — [customer-qr](customer-qr.md).

## POST /v1/organizations/{organizationId}/staff/{staffUserId}/password

Смена пароля уже существующего сотрудника этой организации.

| | |
| --- | --- |
| Auth | Bearer `StaffSession` администратора и `X-Admin-Grant` |
| CSRF | Нет, это stateless staff API |
| Тело | `{ "password": "..." }`. Длина 12–128 кодовых точек |
| Эффект | Новый verifier `{bcrypt-sha256-v1}`, счётчик неудач сброшен, все `StaffSession` этого сотрудника отозваны |
| Ответ | `204`. Пароль в теле нет |

Учётная запись глобальная. Сброс разрешён только когда все её активные роли и активные assignment находятся в этой организации и нет активной `identity.platform_role`. Общая учётная запись или platform admin — `403 ACCESS_DENIED`: hash, сессии и browser-строка не меняются. Сотрудник без активной роли в этой организации — `404`. Нет сессии — `401`. Нет admin grant или он не для этой организации — `403 MFA_REQUIRED`. Нет прав администратора — `403`. Слишком короткий пароль — `422`. Отдельного пароля на организацию нет. Анонимный вызов и сброс по телефону невозможны.
