# Staff browser authentication

Браузерное рабочее место бариста идентифицирует клиента по уже принятому QR. Само по себе оно не меняет баланс, ledger, штампы, награды или outbox. Ручная покупка включается отдельно флагом `loyalty.purchase.manual.enabled` и описана в [purchase trust](purchase-trust.md). Источник этого начисления — `STAFF_ATTESTED`, не касса.

Контракт HTTP — [docs/api/staff-browser.md](../api/staff-browser.md). Таблица — [docs/data/staff-browser.md](../data/staff-browser.md). Решение — [ADR-0004](../../spec/docs/adr/ADR-0004-staff-browser-session.md). Протокол QR не менялся: [customer-qr](customer-qr.md).

## Кто есть кто

| Механизм | Что подтверждает |
| --- | --- |
| `identity.staff_user` | Учётная запись сотрудника. Это не customer |
| Пароль | Доказательство личности. Проверяет уже принятый `StaffIdentityService.login` |
| `StaffSession` | Авторизация сотрудника. В браузере и в Bearer API это одна и та же сессия |
| `identity.staff_browser_session` | Метаданные браузера: последняя активность и выбранная точка. Секрета сессии здесь нет |
| Роль `BARISTA` и assignment | Право работать на точке. MemberContext B1/B2 эту проверку не заменяет |
| `CustomerSession` | Только карта клиента. Staff Workspace она не открывает |
| QR `lq1` | Одно предъявление membership. Staff Workspace он не открывает |

Совпадение телефона customer и сотрудника ничем не считается. У staff нет входа по телефону.

## Как сотрудник доказывает личность

Браузер отправляет `username` и `password` на `POST /staff/login`. Сервер вызывает тот же verifier, что и `POST /v1/staff/sessions`: нормализация имени, BCrypt поверх SHA-256 (`{bcrypt-sha256-v1}`, cost 12), блокировка строки пользователя, общий ответ при неверном пароле, неизвестном имени и статусе `DISABLED`. Пять неудач запирают вход на 15 минут. Пароль в ответ, cookie, аудит и логи не пишется.

После успешной проверки браузерный адаптер оставляет сессию только если есть активная роль `BARISTA` в организации со статусом `APPROVED`. Иначе сессия сразу отзывается, а страница показывает тот же общий текст, что и при неверном пароле. Bearer API при этом не меняется: `POST /v1/staff/sessions` по-прежнему выдаёт сессию без проверки роли. Роль по-прежнему нужна конкретной операции.

Первичный пароль создаёт уже существующий `POST /v1/staff/accounts`. Роль и точку по-прежнему выдаёт администратор организации через приглашение. Смена пароля — `POST /v1/organizations/{organizationId}/staff/{staffUserId}/password` с Bearer `StaffSession` и `X-Admin-Grant`. Метод не создаёт роль и не принимает телефон. Самостоятельного сброса по телефону нет.

`StaffUser` один на все организации. Администратор меняет его глобальный пароль только если действующие роли и assignment этого сотрудника не выходят за его организацию и нет активной platform role. Иначе отказ, без смены hash и без отзыва сессий. Отдельный пароль на организацию не заводится.

## Сессия в браузере

`StaffIdentityService` создаёт `identity.staff_session` на 8 часов и возвращает непрозрачный токен. Браузер кладёт этот токен только в cookie:

- имя `__Host-staff-session`, если `loyalty.staff.browser.cookie-secure=true`, иначе `staff-session`;
- `HttpOnly`, `SameSite=Lax`, `Path=/`, без `Domain`;
- `Secure` включается тем же флагом.

JavaScript, `localStorage`, HTML и URL этот токен не получают. `sessionStorage` может хранить только ключ идемпотентности покупки с префиксом `purchase-key:`. Это не токен сессии и не пароль. Рядом пишется строка `identity.staff_browser_session`: пользователь, время активности и необязательный `selected_location_id`. Это не вторая сессия и не второй секрет.

Абсолютный срок — принятые 8 часов `StaffSession`. Бездействие — `loyalty.staff.browser.idle-timeout`, по умолчанию 30 минут. Ноль или отрицательное значение закрывает все browser cookie. Истечение бездействия отзывает ту же `StaffSession`, поэтому cookie больше нельзя предъявить как Bearer. `TrustedDeviceGrant` к сотруднику не применяется.

Logout (`POST /staff/logout`) вызывает тот же `StaffIdentityService.logout`: сессия и связанные admin grant отзываются, cookie стирается. Повторный logout уже отозванной сессии тоже стирает cookie.

Вход всегда выпускает новую сессию. Cookie, который пришёл вместе с логином, отзывается, если это была живая сессия. Подставленный заранее идентификатор не сохраняется.

## Где проверяются права

Список точек строит сервер: активные assignment `BARISTA`, активная локация, организация `APPROVED`. Чужие организации в список не попадают. Единственная точка записывается сама только если в этой browser-сессии выбора ещё не было. Несколько точек требуют явного `POST /staff/workspace/location`. Сохранённый `locationId` правом не является. Если ранее выбранная точка стала недоступна, её id остаётся в строке, сканер закрыт, а другая точка не подставляется даже когда она одна. Новый выбор записывает только этот POST после повторной проверки assignment.

`POST /staff/qr/scan` проверяет browser cookie и CSRF. Рабочая точка — `selected_location_id` текущей browser-сессии. Перед consume сервер снова проверяет сессию, роль `BARISTA`, организацию, статус точки и assignment. Если выбор пуст или уже недоступен, scan отвечает `409` и не переходит на другую точку. `locationId` в теле может только совпасть с этим выбором; другой id — `403`, выбор не переписывается. Затем вызывается тот же `CustomerQrService.consume`, что и у Bearer `POST /staff/qr/verify`. У verify `locationId` по-прежнему приходит от клиента. Токен CSRF, выданный вместе со страницей, не сменяется из-за установки staff authentication, поэтому следующая проверка и выход используют тот же токен. Логика одноразового QR, формат `lq1` и TTL не дублируются и не меняются.

Пока scanner выключен, consume отвечает `404 QR_DISABLED`. Пока выключен `loyalty.staff.browser.enabled`, login, workspace, logout и scan закрыты `404`. Bearer verify от этого флага не зависит.

## Поток

```mermaid
sequenceDiagram
    participant Barista
    participant Browser
    participant Login as POST /staff/login
    participant Session as StaffSession
    participant Workspace
    participant Scan as POST /staff/qr/scan
    participant QR as CustomerQrService

    Barista->>Browser: Открывает /staff/login
    Browser->>Login: username + password + CSRF
    Login->>Session: Проверка пароля и роли BARISTA
    Session-->>Browser: HttpOnly cookie, 8 часов
    Browser->>Workspace: GET /staff/workspace
    Workspace-->>Barista: Кофейня, роль, точка
    Barista->>Browser: Сканер и QR клиента
    Browser->>Scan: payload, cookie, CSRF
    Scan->>Session: Сохранённая точка, роль и assignment
    Scan->>QR: Тот же consume, что у Bearer verify
    QR-->>Barista: Membership своей организации
```

## Транзакции

Проверка пароля коммитится в своей транзакции `StaffIdentityService`. Если роли `BARISTA` нет, следующая транзакция пишет отказ в аудит и откатывает вставку browser-строки; отзыв только что выданной сессии идёт отдельно.

На живом запросе browser-строка блокируется `FOR UPDATE`, затем при простое или потере роли вызывается logout, который блокирует `identity.staff_session`. Consume QR блокирует клиента, presentation, customer session и staff session и browser-строку не трогает. Эти два порядка не перекрёстные.

Отзыв роли по-прежнему не даёт гарантии сильнее контракта B2: role и assignment в consume читаются без `FOR SHARE`. Финансовый commit ручной покупки идёт отдельным соединением и описан в [purchase trust](purchase-trust.md). Порядок замков сброса пароля он не переворачивает.

Сброс пароля блокирует строку организации, затем `identity.staff_user`, затем активные роли, assignment и platform role этого пользователя. Принятие приглашения берёт ту же строку `identity.staff_user` до записи `staff_role` и assignment: принимающий сотрудник одновременно является субъектом роли, `granted_by` и `accepted_by`. Поэтому reset и accept не образуют цикл «роль, затем пользователь» против «пользователь, затем роль». Вставка роли не фиксируется между проверкой и сменой hash. Это не блокирует организации, в которые пользователя добавят уже после commit reset.

## Ограничения пилота

- Флаг `loyalty.staff.browser.enabled` по умолчанию выключен.
- `POST /v1/staff/accounts` остаётся прежним публичным способом задать первый пароль. Его вызывает оператор и передаёт пароль сотруднику вне системы.
- Полноценной панели администратора нет. Сброс пароля есть только у администратора организации с действующим admin grant и только для учётной записи, чьи действующие права не выходят за эту организацию.
- Browser-строка не удаляется каскадом вместе с сотрудником, сессией или точкой. FK в V8 — `NO ACTION`.
- Камера по-прежнему требует secure context. Физический телефон этим репозиторием не подтверждается.
- QR по-прежнему не начисление. Одно разрешение и один commit Core возможны только при включённом флаге ручной покупки и настроенной политике организации.
