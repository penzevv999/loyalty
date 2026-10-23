# 03 — Errors and idempotency

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

## Структура

Публичная ошибка: `ErrorBody(code, message, traceId)`.

`traceId` создаёт `TraceAndSecurityHeaderFilter`. Он не является idempotency key и не несёт PII.

Запрещено в `message` и `details`: SQLSTATE, секреты, bearer, grant, credential, context token, чужие UUID, balance, response snapshot.

Не каждый `LoyaltyFailure` отображается в HTTP 500. Это не означает, что ни один `LoyaltyFailure` не может быть HTTP 500. Server-owned порча правил или финансового инварианта в таблице ниже намеренно даёт 500 `INTERNAL_ERROR`. Немапленный `LoyaltyFailure` сегодня проваливается в общий `Exception` handler и тоже становится 500, но это ещё не утверждённый покомпонентный маппинг: handler этим draft не изменён.

429 не используется. Rate limiter в приложении нет.

## Классы исходов

| Класс | Когда | HTTP | Публичный code | Retry |
| --- | --- | --- | --- | --- |
| Path type mismatch | `MethodArgumentTypeMismatchException`, включая неверный UUID в path | 400 | `BAD_REQUEST` | Исправить path. Это уже поведение `ApiExceptionHandler` |
| JSON or bean validation | `HttpMessageNotReadableException` или `MethodArgumentNotValidException` | 422 | `VALIDATION_ERROR` | Исправить тело. Не каждый синтаксический отказ является 422 |
| Unauthenticated | Нет или недействителен bearer | 401 | `UNAUTHENTICATED` | Только после нового login |
| Unauthorized | Роль, assignment, org или location не допускают операцию | 403 | `ACCESS_DENIED` | Нет тем же actor |
| Hidden resource | Tenant-scoped объект нельзя подтвердить | 404 | `NOT_FOUND` | Нет |
| Idempotency conflict | Тот же ключ и другой canonical hash | 409 | `IDEMPOTENCY_KEY_REUSED` | Только исходный business payload |
| Client business denial | Клиентское правило PR-005 отвергло команду | 422 | код из таблицы ниже | Нет, кроме случая где правило исчезнет само |
| Server-owned defect | Порча хранимых правил или финансового инварианта | 500 | `INTERNAL_ERROR` | Немедленный автоматический replay не является исправлением |
| Concurrent in-progress | `RETRY_IN_PROGRESS` | 409 | `RETRY_IN_PROGRESS` | Повтор того же ключа позже |
| Transient conflict | `TRANSIENT_CONFLICT` после исчерпания retry PR-005 | 503 | `TRANSIENT_CONFLICT` | Тот же ключ и тот же payload |
| Infrastructure | `DataAccessException` сегодня | 503 | `SERVICE_UNAVAILABLE` | Осторожный повтор того же ключа |

503 используется для известной временной недоступности. Код, возникший на сервере, сам по себе не делает ответ 503.

Текущий `ApiExceptionHandler` уже даёт 400, 422, 404, 503 и 500 для своих типов. 401 и 403 для security задаёт `StaffSecurityConfiguration`. Покомпонентный маппинг `LoyaltyFailure` в коде отсутствует. Для ответа 500 текст общий, `traceId` сохраняется, SQLSTATE, сырые правила, balance, внутренние UUID и financial snapshot не раскрываются.

## LoyaltyErrorCode

Disclosure: сообщение общее. Внутренний code можно отдать как public code, если он не сообщает чужое состояние точнее, чем уже знает вызывающий. Исключение — membership и customer: внутренние `MEMBERSHIP_NOT_ACTIVE` и `CUSTOMER_NOT_ACTIVE` сегодня покрывают и чужой UUID, и неактивное состояние. Публично это `404 NOT_FOUND`, чтобы не подтверждать существование.

| LoyaltyErrorCode | HTTP | Public code | Disclosure | Retry |
| --- | --- | --- | --- | --- |
| `INVALID_COMMAND` | 422 | `VALIDATION_ERROR` | Общая ошибка формы | Исправить запрос |
| `INVALID_IDEMPOTENCY_KEY` | 422 | `VALIDATION_ERROR` | Не эхо ключа в сообщении, если ключ может быть секретом канала | Новый корректный ключ |
| `INVALID_RULES` | 500 | `INTERNAL_ERROR` | Порча server-owned stored rules. Без текста правил | Не рекомендовать немедленный автоматический replay |
| `PROGRAM_NOT_CONFIGURED` | 422 | `PROGRAM_NOT_CONFIGURED` | Без чужих версий | Нет |
| `PROGRAM_SWITCH_UNSUPPORTED` | 422 | `PROGRAM_SWITCH_UNSUPPORTED` | Без истории чужой программы | Нет |
| `COMMAND_MODE_UNSUPPORTED` | 422 | `COMMAND_MODE_UNSUPPORTED` | Asset не совпал с программой | Нет |
| `ORGANIZATION_NOT_APPROVED` | 403 | `ACCESS_DENIED` | Не различать SUSPENDED и чужую org в тексте | Нет |
| `LOCATION_NOT_ACTIVE` | 403 | `ACCESS_DENIED` | Не различать archive и чужую location | Нет |
| `MEMBERSHIP_NOT_ACTIVE` | 404 | `NOT_FOUND` | Не подтверждать UUID | Нет |
| `CUSTOMER_NOT_ACTIVE` | 404 | `NOT_FOUND` | Не подтверждать customer | Нет |
| `STAFF_NOT_ACTIVE` | 403 | `ACCESS_DENIED` | Без статуса staff в тексте | Нет |
| `BARISTA_ROLE_REQUIRED` | 403 | `ACCESS_DENIED` | Без списка ролей | Нет |
| `LOCATION_ASSIGNMENT_REQUIRED` | 403 | `ACCESS_DENIED` | Без чужих assignment | Нет |
| `IDEMPOTENCY_KEY_REUSED` | 409 | `IDEMPOTENCY_KEY_REUSED` | Без snapshot и operation id в ошибке | Только исходное тело |
| `RETRY_IN_PROGRESS` | 409 | `RETRY_IN_PROGRESS` | Без промежуточного snapshot | Тот же ключ позже |
| `ACCOUNT_DEBT_NOT_SUPPORTED` | 422 | `ACCOUNT_DEBT_NOT_SUPPORTED` | Без величины debt | Нет |
| `ACCOUNT_RECONCILIATION_REQUIRED` | 500 | `INTERNAL_ERROR` | Расхождение server-owned инварианта. Без сумм | Не рекомендовать немедленный автоматический replay |
| `MULTIPLE_ACTIVE_STAMP_CYCLES` | 500 | `INTERNAL_ERROR` | Недопустимое сохранённое состояние циклов. Без id циклов | Не рекомендовать немедленный автоматический replay |
| `HISTORICAL_CYCLE_REOPEN_UNSUPPORTED` | 422 | `HISTORICAL_CYCLE_REOPEN_UNSUPPORTED` | Без ordinal | Нет |
| `REWARD_NOT_AVAILABLE` | 422 | `REWARD_NOT_AVAILABLE` | Без чужого reward id в тексте, если id не был во входе | Нет |
| `INSUFFICIENT_POINTS` | 422 | `INSUFFICIENT_POINTS` | Без текущего balance | Нет |
| `REDEMPTION_LIMIT_EXCEEDED` | 422 | `REDEMPTION_LIMIT_EXCEEDED` | Без вычисленного максимума, если он раскрывает правило сверх контракта | Нет |
| `OVERFLOW` | 422 | `OVERFLOW` | Без внутренних величин | Нет |
| `TRANSIENT_CONFLICT` | 503 | `TRANSIENT_CONFLICT` | Известный временный конфликт после исчерпания принятой retry-политики PR-005. Без SQLSTATE | Тот же ключ и тот же canonical payload |

Коды `UNAUTHENTICATED` и `ACCESS_DENIED` остаются кодами PR-002, не элементами `LoyaltyErrorCode`.

## Idempotency-Key и scope

Внешний заголовок `Idempotency-Key` становится `idempotencyKey` одной команды. Действующий `IdempotencyKey` принимает длину 1..128 и символы U+0021..U+007E. Пробел и управляющие символы отклоняются. Значение `A B` недействительно. Схема заголовка в draft OpenAPI использует pattern `^[!-~]{1,128}$`. Production-проверка этим документом не меняется. Scope выбирает сервер по операции, не клиент:

| HTTP, если будет утверждён | Scope |
| --- | --- |
| POINTS purchase | `PURCHASE_POINTS` |
| STAMPS purchase | `PURCHASE_STAMPS` |
| Reward redemption | `REWARD_ONLY` |

`EXPIRE_LOT` клиентским ключом не управляется.

Canonical hash уже включает `staffUserId` из `StaffPrincipal`, а также organization, location, membership и поля одной команды. Для POINTS это `grossKopeks` и `pointsToRedeem`. Для STAMPS это `grossKopeks` и `paidCoffeeUnits`. Для REWARD_ONLY это отсортированные `rewardIds`. Context token в `CanonicalRequestHasher` не входит.

Смена только context token не является сама по себе сменой canonical business payload. Проверка context на границе отделена от финансовой идемпотентности. Новый валидный context с теми же business bindings может дойти до replay прежнего результата, если actor и поля команды совпали. Истёкший или отозванный на checkpoint context останавливает запрос до PR-005, даже если ключ иначе был бы replay. Новая session того же staff не меняет hash, потому что в hash входит `staffUserId`, а не `sessionId`. Другой staff меняет hash.

## Правила повтора

| Ситуация | Правило |
| --- | --- |
| Тот же ключ и тот же canonical business payload | Replay сохранённого business result. Текущий balance счёта может уже отличаться из-за позже законно выполненной другой команды. Ответ сравнивается с сохранённым snapshot первой команды |
| Изменённый financial payload | 409 `IDEMPOTENCY_KEY_REUSED` без выдачи чужого snapshot |
| Только другой context token при тех же bindings и том же payload | Не автоматический conflict hash. Сначала отдельная проверка context |
| Параллельный тот же ключ | Одна фиксация и один replay либо контролируемый in-progress. Второй committed operation с тем же ключом нет |
| Другой actor | Conflict без раскрытия snapshot первого actor |
| Context недействителен на checkpoint | Отказ до PR-005. Это не атомарный запрет для отзыва, зафиксированного после checkpoint |
| Потеря HTTP-ответа после commit | Повтор только прежним ключом и прежним payload. Новый Idempotency-Key не выдаётся как инструкция восстановления |
| Вызывающий сознательно сменил ключ | Дедупликация не обещается. Это другая команда |

## Byte-for-byte HTTP replay

Внутренний PR-005 replay сравнивает сохранённый JSON snapshot команды. Это не автоматически тот же HTTP bytes: traceId, заголовки и будущая оболочка ответа могут отличаться.

Публичная гарантия byte-for-byte всего HTTP-ответа, включая `traceId` и заголовки, этим draft не утверждается. Совпадают business-поля с сохранённым результатом команды. Точный список полей — R-11, не закрытый этим пакетом.

## Request-status

Сервиса request-status нет. Его нельзя считать синонимом replay. Пока сервиса нет, `NOT_FOUND` не является установленным публичным ответом этого сервиса. Потеря HTTP-ответа не разрешает клиенту сгенерировать новый Idempotency-Key. Повтор использует исходный ключ. Смена ключа не даёт обещания дедупликации.

Статусы строки `loyalty.operation` сегодня: `PENDING`, `COMPLETED`, `FAILED`. Публичные имена `IN_PROGRESS` и `NOT_FOUND` из API-01 в код не перенесены.
