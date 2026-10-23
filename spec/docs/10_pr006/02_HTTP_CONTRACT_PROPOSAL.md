# 02 — HTTP contract proposal

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

Ни один endpoint ниже не утверждён. `api-pr006-draft.yaml` повторяет эту классификацию и не является разрешением на реализацию.

Исторические пути API-01 сохранены как имена для сверки. Префикс `/v1`. Актор бариста аутентифицируется bearer. `staffUserId` в JSON не принимается.

## Совместимость публичного контракта

| Поверхность | Текущее поведение | Изменение для клиента | Внутренняя доработка | Решение |
| --- | --- | --- | --- | --- |
| Loyalty HTTP | Маршрутов нет | Будущие route только после gates | Не начинать до приёмки A | Целевое и заблокированное |
| Staff HTTP PR-002 | Bearer и admin grant | Без изменения этим пакетом | Не требуется | Подтверждено |
| PR-005 commands | Java API | Не менять сигнатуры | Будущий adapter снаружи | Подтверждено |
| Request-status | Нет route | Не обещать | Нет service | Открытый вопрос |
| Callback Wallet или POS | Нет | Не добавлять | Нет | Вне scope |

Вывод: публичный Loyalty-контракт сейчас отсутствует. Будущее появление route будет изменением публичного контракта. Внутренняя доработка PR-005 этим draft не разрешена.

## Семь исторических операций

### `POST /v1/organizations/{organizationId}/locations/{locationId}/loyalty/member-contexts`

| Поле | Значение |
| --- | --- |
| Intended actor | BARISTA этой location |
| Authentication | Opaque bearer → `StaffPrincipal` |
| Membership trust | Credential proof обязателен |
| Semantics | Проверить proof и выдать short-lived context |
| PR-005 mapping | Нет. Это не финансовая команда |
| Missing | Verifier, storage или stateless ADR, revocation |
| Errors | 401, 403, 404 по disclosure, 422 syntax, 503 |
| Dependencies | D-01, credential ADR, возможно persistence |
| Status | `BLOCKED BY CREDENTIAL` и `NOT APPROVED` |

### `POST /v1/organizations/{organizationId}/locations/{locationId}/loyalty/member-state`

| Поле | Значение |
| --- | --- |
| Intended actor | BARISTA, держатель context |
| Authentication | Bearer плюс context, привязанный к session |
| Membership trust | Context, не UUID |
| Semantics | Read persisted state одного asset после повторной проверки |
| PR-005 mapping | `LoyaltyCommandService.getAccountState` |
| Missing | Context; ответ API-01 шире шести полей `AccountState` |
| Errors | Как read denial в `03` |
| Dependencies | D-01 и D-04 |
| Status | `DESIGN CANDIDATE` только для persisted balance. `NOT APPROVED` |

`member-state` не является `pointsAvailable` endpoint. Успешный ответ, если его утвердят, содержит ровно шесть полей persisted `AccountState`: `organizationId`, `membershipId`, `assetType`, `accountId`, `balance`, `version`. Все шесть обязательны. `accountId` — строка UUID, когда строка счёта есть, и JSON `null`, когда счёта нет. Для отсутствующего счёта `balance` равен 0 и `version` равен 0. Поле не опускается и не заменяется синтетическим UUID. Persisted `balance` может включать POINTS, чей expiry ещё не материализован. Spendable balance — отдельный нереализованный контракт. В ответе нет `pointsAvailable`, `spendablePoints`, `pointsDebt`, `stampDebt` и нет EXPIRE во время read.

### `POST /v1/organizations/{organizationId}/locations/{locationId}/loyalty/purchases`

| Поле | Значение |
| --- | --- |
| Intended actor | BARISTA |
| Authentication | Bearer |
| Membership trust | Context |
| Semantics | Историческое тело смешивает `pointsToRedeem`, `paidCoffeeUnits` и `rewardIds` |
| PR-005 mapping | Не одна команда |
| Missing | D-02, разделение shape, audit, receipt dedup |
| Errors | Не специфицируются как рабочий контракт |
| Dependencies | D-02 и D-03 |
| Status | `BLOCKED BY PAYMENT DECISION` и `NOT APPROVED` |

Почему не мапится автоматически: D-03 запрещает один HTTP, который вызывает несколько финансовых команд. POINTS и STAMPS — разные команды и разные idempotency scopes. Поля награды в том же теле были бы второй командой `redeemRewards`.

Если позже появятся отдельные route, каждый будет `DESIGN CANDIDATE` только после D-02:

- points purchase → только `recordPointsPurchase`;
- stamps purchase → только `recordStampPurchase`.

До этого они не входят в утверждённый контракт.

### `POST /v1/organizations/{organizationId}/locations/{locationId}/loyalty/reward-redemptions`

| Поле | Значение |
| --- | --- |
| Intended actor | BARISTA |
| Authentication | Bearer |
| Membership trust | Context |
| Semantics | Одна команда погашения без начисления |
| PR-005 mapping | `LoyaltyCommandService.redeemRewards` |
| Missing | Context и решение, считается ли это purchase write для D-02 |
| Errors | Бизнес-отказы PR-005 без snapshot в теле |
| Dependencies | D-01. D-02 не выбирает оплату, но redemption меняет reward state |
| Status | `BLOCKED BY CREDENTIAL`. `NOT APPROVED` |

Redemption — финансовая команда PR-005, хотя не принимает деньги. Её HTTP не открывается вместе с обходом credential. Отдельного продуктового разрешения «redemption раньше purchase» этот draft не даёт: gate C требует credential и принятый mapping.

### `POST /v1/organizations/{organizationId}/loyalty/operations/{operationId}/cancellations`

| Поле | Значение |
| --- | --- |
| Intended actor | Исторически barista или org admin |
| Authentication | Bearer; admin ещё и grant |
| Membership trust | Не заменяет отсутствующую команду |
| Semantics | Компенсирующая отмена |
| PR-005 mapping | Нет executor |
| Missing | Домен CANCEL, окно 5 минут, причина admin |
| Errors | Не обещать `CANCEL_WINDOW_EXPIRED` |
| Dependencies | Новый доменный PR, не этот контракт |
| Status | `BLOCKED BY MISSING DOMAIN COMMAND` и `DEFERRED` |

Подключить cancellations к отсутствующему executor нельзя. Наличие `kind = CANCEL` в CHECK таблицы не является реализацией.

### `GET /v1/organizations/{organizationId}/loyalty/operations/{operationId}`

| Поле | Значение |
| --- | --- |
| Intended actor | Сотрудник с правом видеть операцию своей organization |
| Authentication | Bearer |
| Membership trust | Чтение не должно раскрывать чужую operation |
| Semantics | Статус строки operation |
| PR-005 mapping | Таблица есть, HTTP reader нет |
| Missing | Политика, кто читает; `effectiveStatus=CANCELLED` нечем вычислить |
| Errors | 404 без утечки чужого id |
| Dependencies | Отдельное решение, не финансовая команда |
| Status | `DESIGN CANDIDATE` и `NOT APPROVED` |

### `POST /v1/organizations/{organizationId}/loyalty/requests/status`

| Поле | Значение |
| --- | --- |
| Intended actor | Тот же сотрудник и scope |
| Authentication | Bearer |
| Membership trust | Lookup не должен обходить context |
| Semantics | Диагностика после обрыва сети |
| PR-005 mapping | Нет публичного метода |
| Missing | Контракт `IN_PROGRESS`, `COMPLETED`, `FAILED`, `NOT_FOUND` |
| Errors | `NOT_FOUND` не доказывает, что первая команда не исполнялась |
| Dependencies | Отдельный read-service, если его утвердят |
| Status | `NOT APPROVED` |

Request-status не равен внутреннему replay. Replay — повтор той же команды с тем же ключом и тем же hash внутри PR-005. Status lookup был бы другим read и не должен заново исполнять бизнес-алгоритм. Такого service нет, и этот draft его не создаёт.

## Общие правила будущего write

Каждая утверждённая позже HTTP-команда:

- берёт staff identity из `StaffPrincipal`;
- не принимает правила программы от клиента;
- не считает cashback и FEFO;
- не меняет `loyalty.account` напрямую;
- не пишет ledger, operation и outbox;
- делегирует ровно одну команду PR-005;
- сохраняет scope и canonical hash, включая `staffUserId`;
- не делает внешний вызов внутри транзакции PR-005.

Негативный контрактный тест: одно HTTP-тело, которое требует и purchase, и redemption, отклоняется до первого вызова financial executor. Число вызовов всех финансовых команд равно нулю. Committed operation, ledger и outbox не меняются. Правило не сводится к запрету только второго вызова.

## Входы и выходы, которые можно описать уже сейчас

Persisted read, если его когда-либо утвердят, отдаёт ровно те же шесть полей и тот же null-контракт `accountId`, что описаны для `member-state` выше и в `api-pr006-draft.yaml`. Bearer на этой операции аутентифицирует staff и не заменяет credential proof.

Финансовый успех, если его когда-либо утвердят, отдаёт результат соответствующей команды PR-005 без пересчёта. Точный JSON стабилизируется отдельным утверждением, потому что byte-for-byte replay ещё не утверждён как публичная гарантия.
