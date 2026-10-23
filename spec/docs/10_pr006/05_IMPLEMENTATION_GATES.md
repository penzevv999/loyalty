# 05 — Implementation gates

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

Этот файл не открывает PR-006-B. Он задаёт условия, при которых будущий исполнитель обязан остановиться.

## PR-006-B — Trusted boundary

Разрешается только после явной приёмки PR-006-A архитектором.

Разрешённый контур, если приёмка случится: identity и context boundary, отдельно согласованная persistence и маппинг ошибок. Production financial endpoints в B не открываются.

Вход:

- документы этого каталога приняты, а не остаются draft;
- отдельный ADR R-10 задал storage или stateless-модель, expiry, replay, checkpoint, владельца security state и допустимую гонку отзыва;
- dev credential отделён от production и по умолчанию выключен;
- список таблиц, если они нужны, утверждён отдельно. V5 этим gate не создаётся заранее.

STOP, если выполнено любое условие:

- PR-006-A всё ещё `DRAFT`;
- D-01 properties не закрыты ADR там, где этот пакет оставил их открытыми;
- предлагается fallback на membership UUID;
- verifier отсутствует, а код выбирает fail-open;
- в тот же срез попадает purchase, redemption или cancellation route;
- меняются сигнатуры `LoyaltyCommandService` или executors PR-005;
- строгое исключение in-flight финансовой команды после отзыва реализуется без отдельного утверждения Policy B. Policy B не принята;
- production credential включается без подтверждённого держателя ключа, enrollment, схемы Identity, одноразового challenge, атомарной замены context, правила epoch, отдельных TTL, контроля злоупотреблений, R-14 и будущих тестов PostgreSQL и HTTP;
- остаточный риск Policy A считается принятым для production без отдельного gate;
- появляется V5 или иная миграция без отдельного разрешения.

## PR-006-C — Operational endpoints

Только после всех условий:

- trusted membership proof из B принят и проверен негативными тестами PR6-AC-10–PR6-AC-21;
- D-02 закрыт владельцем продукта одним из вариантов A, B или C;
- endpoint и ровно одна команда сопоставлены и утверждены;
- acceptance matrix для выбранных route принята;
- audit действия, если они нужны, добавлены явным разрешением, а не обходом allowlist;
- replay-правила `03_ERRORS_AND_IDEMPOTENCY.md` подтверждены.

Если D-02 = C, purchase write в C не входит. Redemption всё равно требует отдельного утверждения: это финансовая команда.

STOP, если выполнено любое условие:

- D-02 остаётся `PRODUCT DECISION OPEN`;
- один HTTP вызывает `recordPointsPurchase` и `redeemRewards`;
- `getAccountState` начинают называть `pointsAvailable` или исполнять из него EXPIRE;
- request-status объявлен существующим сервисом;
- CANCEL подключается к CHECK-ограничению без executor;
- внутри транзакции PR-005 появляется вызов POS, Wallet или HTTP.

## PR-006-D — Final verification

Только после реализованного и ограниченного среза B и, если он был разрешён, C.

Проверки:

- свежий полный PostgreSQL regression, включая прежний PR-005 suite;
- security negative tests из матрицы для фактически открытых route;
- сверка поведения с утверждённым, не draft, OpenAPI;
- целостность исходников и JAR;
- независимый Codex READ-ONLY review.

## HTTP integration evidence

Финальная приёмка требует тесты через реальную цепочку Spring Web и Spring Security filter chain. Для сценариев с состоянием используется PostgreSQL 17 и Testcontainers.

Негативные случаи проверяют фактические HTTP status и body, эффективную аутентификацию, распространение `StaffPrincipal`, tenant и context authorization, отсутствие финансовых эффектов по структурному снимку из `04_ACCEPTANCE_MATRIX.md` и сохранение границы транзакции.

Unit-тесты контроллера вместе с отдельными тестами ядра не заменяют это сквозное доказательство HTTP-границы. Mocked controller test не доказывает атомарность базы.

STOP, если:

- draft OpenAPI этого каталога используют как утверждённый контракт;
- V1–V4 изменены;
- есть V5 без отдельного разрешения;
- публичный Loyalty route доступен без bearer;
- регрессия PR-005 не прогонялась на чистой базе;
- приёмка HTTP опирается только на unit-тесты контроллера и отдельные тесты ядра.

## Что не является gate

Инвентаризация PR-006-D0 и этот пакет документов не являются разрешением писать Java. Исторический API-01 не является gate. `spec/AGENTS.md` с пометкой активного PR-004 не переводит проект назад и не утверждает API-01.
