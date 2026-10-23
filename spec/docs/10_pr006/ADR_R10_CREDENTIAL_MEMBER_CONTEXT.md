# ADR R-10 — Credential presentation and MemberContext

**Статус:** `ACCEPTED WITH CONDITIONS — ARCHITECTURE ONLY`

**Реализация не разрешена.** Этот статус не открывает код, миграцию, V5, operational endpoints и PR-006-B.

Архитектор принял R-10 с условиями после R10.R2 и независимого ревью `APPROVED WITH COMMENTS`. Принята только архитектура: условный протокол C, обязательный production fail-closed D, реестр credential у Identity, связка `credentialId` и `credentialEpoch`, claim только проверенного challenge, один победитель потребления, атомарная выдача и замена context, сериализация на `StaffSession`, Policy A с явным остаточным риском после checkpoint, независимые TTL challenge и context.

Открыты production holder channel, конкретные числа TTL, принятие остаточного риска Policy A для production, миграция V5, operational endpoints и реализация PR-006-B. Алгоритм claim, критерии R10-AT и гарантии ниже этим статусным обновлением не изменены.

## 1. Context and problem

Публичный Loyalty HTTP отсутствует. PR-005 принимает `membershipId` как lookup внутри процесса, который уже решил, что карта предъявлена. PR-002 доказывает только staff session. Между этими контурами нет проверки credential и нет short-lived MemberContext.

Требование D-01: UUID Membership не доказывает предъявление карты. TZ v0.10, раздел 3.2: Wallet QR должен проверяться сервером и не раскрывать телефон или предсказуемый идентификатор. Протокол и срок ротации там названы открытым инженерным решением. WL-04 требует немедленный серверный отзыв скомпрометированного credential. OPS-01 не даёт сбою Wallet-провайдера блокировать уже выпущенную действительную карту, но отозванная карта должна отвергаться. REL-01 и раздел 18.2 откладывают реальный Wallet PoC. Провайдера Wallet и POS в коде нет.

Нужно предложить проверяемый контракт: что доказывает credential, как живёт context, что происходит при отзыве во время уже начатого запроса и где хранится состояние. Числа срока ниже — кандидаты, не утверждённые TTL.

## 2. Approved constraints

| ID | Ограничение | Источник | Статус знания |
| --- | --- | --- | --- |
| CON-01 | Opaque bearer, в БД только SHA-256, абсолютный срок session 8 часов, без refresh | `StaffIdentityService` login SQL `interval '8 hours'`; PR-002 ID-02-02 | Подтверждено |
| CON-02 | `StaffPrincipal(staffUserId, sessionId)` создаёт фильтр, не JSON | `BearerAuthenticationFilter`, `StaffPrincipal` | Подтверждено |
| CON-03 | `requireBearer` читает живую session: `revoked_at is null`, `expires_at > now`, staff `ACTIVE` | `StaffIdentityService.requireToken` | Подтверждено |
| CON-04 | Logout блокирует строку session `FOR UPDATE` и пишет `revoked_at`; admin grant той же session тоже гасится | `StaffIdentityService.logout` | Подтверждено |
| CON-05 | Финансовая транзакция PR-005 сама открывает `callerWriteTransaction`: `REQUIRED`, `READ COMMITTED`, не read-only. Ambient transaction executor отвергает | `LoyaltyTransactions`; executors | Подтверждено |
| CON-06 | Eligibility внутри этой транзакции блокирует `FOR SHARE`: organization, location, membership, customer, staff, роль BARISTA, assignment. `identity.staff_session` не читается | `JdbcLoyaltyEligibilityReader.assertEligible` | Подтверждено |
| CON-07 | Повтор только SQLSTATE `40P01` и `40001`, не больше 3 попыток | `TransientConflictRetry.commandRetries` | Подтверждено |
| CON-08 | Внешний `@Transactional` вокруг `LoyaltyCommandService` запрещён принятой границей | PR-006-A, D-01/финансовая граница | Принято в PR-006-A |
| CON-09 | Dev credential не является production secret и не принимается в production. Нет verifier — fail-closed. Нет fallback на raw UUID | PR-006-A D-01 | Принято в PR-006-A |
| CON-10 | D-02 остаётся открытым. Этот ADR не разрешает purchase write | PR-006-A | Подтверждено |
| CON-11 | V1–V4 неизменны. Новая миграция этим ADR не разрешена | ADR-0002; D-07 | Подтверждено |
| CON-12 | Wallet-модуль изолирован и не реализуется сейчас | TZ 18.2 | Подтверждено |

Матрица не объявляет ненаписанный verifier существующим.

## 3. Threat model

Пять разных утверждений нельзя смешивать.

| Утверждение | Что его доказывает | Чего оно не доказывает |
| --- | --- | --- |
| Подлинность credential | Сервер проверил материал по правилам выбранного протокола и ключам, которыми владеет сервер или будущий issuer | Что клиент физически у стойки |
| Предъявление или владение копией | Вызывающий смог показать материал, который протокол считает текущим | Что копия не снята с экрана |
| Физическое присутствие Customer | Этот ADR его не обещает. Камера бариста видит изображение, не человека | — |
| Staff authentication | Opaque bearer прошёл `requireBearer`. Actor — `StaffPrincipal` | Право на Membership или покупку |
| Authorization операции | BARISTA, assignment, organization, location и, для финансового write, отдельное решение D-02 | Их не заменяет ни bearer, ни context |

Подписанный статический QR воспроизводим, пока секрет и подпись не отозваны. Копия экрана проходит ту же проверку подписи. Владение такой копией не доказывает присутствие.

Дополнительные угрозы: подмена `staffUserId` в JSON; UUID чужого Membership; context другой session, другого staff, другой location или другой organization; кража bearer; кража context вместе с bearer; dev-подпись в production; секрет в логе; отзыв после checkpoint, но до commit.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Filter as BearerAuthenticationFilter
  participant Boundary as FutureLoyaltyBoundary
  participant Core as LoyaltyCommandService
  Client->>Filter: Authorization Bearer
  Filter->>Filter: StaffIdentityService.requireBearer
  Filter->>Boundary: StaffPrincipal
  Boundary->>Boundary: checkpoint context
  Boundary->>Core: one LoyaltyCommandService method
  Core-->>Client: commit or denial
```

| Шаг | Участник | Метод | Результат |
| --- | --- | --- | --- |
| 1 | Client → Filter | `Authorization Bearer` | Токен не из JSON |
| 2 | Filter | `StaffIdentityService.requireBearer` | Session жива на этот запрос |
| 3 | Filter → Boundary | `StaffPrincipal` | Actor серверный |
| 4 | Boundary | checkpoint context | Отдельная проверка предъявления |
| 5 | Boundary → Core | один метод `LoyaltyCommandService` | Не внешняя транзакция вокруг facade |
| 6 | Core → Client | commit or denial | Финал принадлежит транзакции PR-005 |

Диаграмма показывает предлагаемый порядок. Она не утверждает, что отзыв между шагами 4 и 6 не может закоммититься.

## 4. Credential alternatives

Общий интерфейс, не реализация: сервер принимает opaque material и возвращает organization-bound membership только после успеха. Ошибка не содержит balance и чужие UUID. Отсутствие реализации даёт отказ.

### A. Signed static credential

Допущение: у Membership есть долгоживущий секрет или подпись, заранее положенная в QR.

Проверка: сервер проверяет подпись своим доверенным ключом и связку с Membership.

Replay: копия действительна до истечения или отзыва. Подпись replay не останавливает.

Срок: нужен абсолютный срок, иначе копия бессрочна. Клиентские часы создают skew.

Отзыв: серверный список или версия credential. Без записи отзыва WL-04 не выполняется.

Wallet: статический payload можно позже вложить в pass, но это слабая модель для WL-04.

Зависимости: issuer keys, хранение версии, ротация. POS не нужен.

Ключи: приватный ключ подписи не у бариста и не в репозитории. Версия ключа на сервере.

Хранение: публичный ключ и версия credential. Сам QR в лог не пишется.

Offline: бариста и так online-only по TZ ADM-06. Offline-проверка на устройстве не предлагается.

Тест: подпись легко подделать в фикстуре. Copied QR таким тестом не ловится.

Остаточный риск: фотография экрана равна предъявлению.

### B. Rotating or time-bound credential

Допущение: QR меняется по времени или счётчику. Копия устаревает.

Проверка: подпись плюс окно времени или счётчик.

Replay: внутри окна копия принимается. Это меньше риска A, но не одноразовое предъявление.

Срок: окно должно покрыть один визит и не быть полезным сроком жизни копии. Skew обязателен, если время считает устройство.

Отзыв: версия на сервере всё ещё нужна. Короткое окно не заменяет WL-04.

Wallet: pass может показывать rotating barcode, если будущий провайдер это умеет. Сегодня провайдера нет.

Зависимости: часы устройства или серверная выдача следующего кода. OPS-01 не позволяет требовать живой Wallet API на каждую покупку уже выпущенной карты.

Ключи: те же, плюс допустимый skew.

Хранение: последняя принятая версия, если счётчик должен расти. Иначе окно не защищает от повтора внутри себя.

Offline: устройство Customer может обновить код без сети только при локальном секрете. Локальный секрет, извлечённый из pass, снова становится статическим. Это не обещается.

Тест: нужны управляемые часы. Иначе тест флапает.

Остаточный риск: повтор внутри окна и зависимость от часов.

### C. Challenge-response or another replay-resistant presentation

C — условная цель, не подтверждённая возможность Wallet. Production остаётся на политике D, пока отдельный feasibility/REL-01 gate не подтвердит держателя ключа. Этот ADR Wallet PoC не начинает.

Для C обязательны все семь условий:

1. Доверенный authenticator держателя умеет построить криптографический ответ на серверный challenge.
2. Приватный ключ или секрет нельзя извлечь из скопированного статического QR.
3. Enrollment доверенно привязывает ключ проверки к уполномоченному Membership.
4. Доставка challenge и проверка ответа аутентифицированы.
5. Сервер проверяет proof сам и не доверяет membership id, который прислал клиент.
6. Возможности будущего канала предъявления проверены, а не предполагаются.
7. Отдельный gate feasibility/REL-01 пройден до включения production verifier.

Свежий challenge сам по себе не даёт устойчивости к скопированному QR. Отказ повторно принять уже потреблённый ответ не мешает скопированному секрету ответить на новый challenge. Подлинность подписи не доказывает физическое присутствие клиента. Поддержка этого протокола в Apple, Google и Huawei Wallet имеет статус NOT VERIFIED. Протокол держателя может потребовать отдельный authenticator на стороне клиента сверх обычного Wallet pass. Автоматический запасной путь на статический QR или UUID Membership запрещён. Если способность держателя не подтверждена, включение production verifier останавливается.

Допущение, если gate пройден: сервер выдаёт одноразовый nonce. Ответ доказывает, что authenticator владеет привязанным секретом. Повтор того же ответа не проходит.

Проверка: сервер хранит hash nonce, срок, цель и факт потребления. Proof сверяется с ключом, который Identity уже связала с credential. Секрет бариста не видит. Клиентский membership id не выбирает строку credential.

Replay: потреблённый challenge отклоняется. Картинка старого QR без держателя ключа доказательством не является.

Срок: у challenge собственный абсолютный срок. Он не обязан совпадать со сроком MemberContext. Часы Customer не авторитетны, если nonce выдаёт сервер.

Отзыв: Identity хранит версию или epoch. Старый секрет не создаёт context новой версии. Уже выданный context старой версии checkpoint отвергает.

Wallet: будущий адаптер может доставлять pass и помогать enrollment. Он не является вторым реестром статуса credential. Пока канал не проверен, production-ответа нет.

Зависимости: authenticator держателя, enrollment и подтверждённый канал. Не POS и не SDK.

Ключи: приватный материал у держателя. Ссылка на ключ проверки и epoch у Identity. Ротация увеличивает epoch. Приватный материал в логи не попадает.

Хранение: одноразовый challenge обязателен. Это не кэш.

Offline: без связи с этим сервером challenge не проверить. Совпадает с online-only бариста.

Тест: фикстура вне production может ответить на тестовый challenge. Тот же ответ второй раз падает. Два параллельных потребления дают одного победителя. Скопированный QR без ключа держателя не считается успехом C.

Остаточный риск: извлечённый секрет отвечает на новый challenge. Это компрометация ключа. Её закрывает отзыв epoch, а не новый nonce.

### D. Defer production verification

Допущение: до канала и протокола production verifier отсутствует.

Проверка: fail-closed. Dev/test fixture не регистрируется в профиле production. `ProductionProfileGuard` уже запрещает `app.security.dev-credentials-enabled` при профиле `prod`; Loyalty verifier ещё предстоит включить в тот же принцип.

Replay и копия: в production нечего предъявлять, поэтому и копия не принимается.

Срок и отзыв: не определены, потому что проверки нет.

Wallet: совпадает с решением не делать PoC сейчас.

Зависимости: нет.

Хранение: нет production-секрета.

Тест: отсутствие bean даёт отказ. Это контрактный тест, не проверка протокола.

Остаточный риск: границу нельзя открыть для реального бариста.

### Предлагаемый выбор credential

**ACCEPTED WITH CONDITIONS — ARCHITECTURE ONLY.** Канал держателя и production verifier не приняты.

C остаётся условной целью. A не принимается как защита от copied QR. B оставляет повтор внутри окна и skew. D — действующее правило production: verifier выключен, пока не подтверждены держатель ключа, enrollment и канал. Неподтверждённая способность держателя — STOP для включения production verifier. Dev/test fixture существует только вне production и не является ключом C.

Рекомендация не выбирает вендора Wallet, не считает обычный pass достаточным authenticator и не разрешает адаптер или PoC.

## 5. MemberContext alternatives

Context связывается с organization, location, membership, `staffUserId`, `sessionId` из `StaffPrincipal`, а также с `credentialId` и версией или revocation epoch, которые были проверены при выдаче. Срок абсолютный и независим от срока challenge. Отзыв пишет сервер. Raw UUID не принимается вместо context. Context не заменяет bearer и не заменяет eligibility PR-005.

Детерминированное правило отзыва credential: checkpoint сравнивает epoch в context с текущим epoch в реестре Identity. Context версии v1 отвергается после отзыва или ротации v1, даже если v2 уже активна. Существование v2 не подтверждает старый context. Context v2 выдаётся только после нового действительного proof. Массовое удаление context внутри транзакции ротации — альтернатива, но не это правило: оно потребовало бы блокировать много session после строки credential и перевернуло бы порядок с logout.

Обновление context для того же Membership в той же session выпускает новый opaque token и в той же транзакции гасит предыдущий, в том числе привязанный к другой location. Это намеренно: одновременно действителен не больше одного context на пару `(sessionId, membershipId)`, даже если у session несколько location. Разные Membership в одной session имеют разные context. Разные session не делят token. Новый выпуск не продлевает абсолютный срок старого token.

### A. Opaque server-side identifier

Генерация: 256 бит из CSPRNG, тот же класс, что `OpaqueTokens`. В БД только SHA-256. Угадывание не является способом получить Membership.

Привязки хранятся строкой: organization, location, membership, staff, session, `credentialId`, epoch проверенной версии, `issued_at`, `expires_at`, `revoked_at`.

Выдача после успешного credential proof и проверки, что session всё ещё жива.

Проверка: hash, срок, `revoked_at`, совпадение session и path, затем сравнение сохранённого epoch с текущим epoch Identity. Чужая session, staff, location, organization или устаревший epoch — отказ без balance.

Отзыв: запись `revoked_at`. Следующий checkpoint её видит. Это не атомарно с уже прошедшим checkpoint.

Кража: token в ответе один раз. Логи и audit его не содержат. Кража token без той же session недостаточна. Кража token и bearer живёт до logout, expiry или revoke context.

Стоимость: одна короткая транзакция выдачи вне PR-005. Проверка — точечное чтение по hash. Очистка по `expires_at`.

### B. Signed self-contained context

Генерация: подписанный набор привязок. Непредсказуемость зависит от подписи и nonce, не от секретности UUID.

Проверка подписи не требует строки context, но немедленный отзыв требует серверный список отзыва или версию. WL-04 и logout делают этот список обязательным. Выигрыш «без хранения» исчезает.

Кража подписанного token действительна до expiry, если отзыв ещё не записан. Нужны skew и ротация ключа подписи.

Стоимость: криптография плюс таблица отзыва. Две схемы вместо одной.

### C. Bounded alternative

Отдельная третья модель не предлагается. Stateless context без списка отзыва противоречит немедленному отзыву. Context внутри финансовой транзакции PR-005 смешивает владельцев и не нужен для read.

### Предлагаемый выбор context

**ACCEPTED WITH CONDITIONS — ARCHITECTURE ONLY.** Модель A. Модель B не убирает хранение, если отзыв должен быть немедленным. Таблица и код не созданы.

## 6. Revocation and linearization

### Обязательные пересечения

| # | Timeline | Существующая защита | Чего нет | Допустимый результат сегодня | Более сильный вариант | Тест |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | Logout до HTTP authentication | `requireBearer` не видит отозванную session | — | 401. Финансовый вызов не начинается | Тот же | HTTP chain |
| 2 | Logout после authentication и до проверки context | Фильтр уже положил principal. Повторного чтения session в фильтре нет | Checkpoint context ещё не утверждён как код | Предлагаемый checkpoint обязан перечитать session и отказать | Тот же, если checkpoint принят | HTTP chain |
| 3 | Logout после проверки context и до вызова PR-005 | Нет общей транзакции с logout | PR-005 не читает session | Commit возможен. Это не запрещено текущим кодом | Policy B, её нет | Гонка PostgreSQL. Нельзя ждать отказ, пока Policy B не принята |
| 4 | Logout во время транзакции PR-005 | Logout блокирует только `staff_session`. Ядро блокирует другие строки | Общей блокировки нет | Commit покупки возможен | Policy B внутри транзакции ядра | То же |
| 5 | Context отозван после выдачи и до read | Записи context нет | Код не проверяет context | После модели A checkpoint читает `revoked_at` и отвергает read | Немедленная видимость committed revoke | PostgreSQL |
| 6 | Context отозван между проверкой и write | Как строка 3 | Нет сериализации с command | Write может закоммититься | Policy B | Гонка, результат зависит от политики |
| 7 | Credential отозван или ротирован после выдачи context | Реестра epoch нет | Context не хранит версию | Предлагаемый checkpoint отвергает context v1, когда авторитетный epoch уже не v1. Активная v2 этот context не лечит. Гонка после checkpoint по Policy A может не остановить уже вызванный commit | Policy B для гонки после checkpoint. Её нет | PostgreSQL |
| 8 | Роль BARISTA снята во время purchase | `FOR SHARE` на `staff_role` внутри команды | До взятия блокировки гонка обычная | Если UPDATE роли закоммитился до блокировки, команда видит неактивную роль и откатывается. Если блокировка взята раньше, UPDATE ждёт, и команда может закоммититься | Уже близко к линейности роли. Это не гарантия session | PostgreSQL |
| 9 | Assignment снят во время purchase | `FOR SHARE` на assignment | Та же гонка до блокировки | Аналогично роли | Та же | PostgreSQL |
| 10 | Membership или Customer деактивирован во время purchase | `FOR SHARE` на обе строки | Та же гонка до блокировки | Аналогично роли. Ответ не раскрывает чужой UUID | Та же | PostgreSQL |

Более сильная гарантия в таблице не названа уже существующей.

### Policy A — Boundary checkpoint

Непосредственно перед вызовом PR-005 граница в собственной короткой транзакции перечитывает session, context, версию credential, role и assignment. Вызов ядра происходит только если всё ещё действительно. Отзыв, закоммиченный после этого чтения, может не остановить финансовый commit.

Остаточный риск, если архитектор выберет A: окно равно времени от checkpoint до commit, включая до трёх попыток `40P01`/`40001`. Окно не равно 8 часам session. Документирование A не означает, что production принял этот риск. Такое принятие — отдельный явный gate. Сравнения epoch на checkpoint не создают атомарность отзыва и финансового commit.

### Policy B — Strict revocation ordering

Отзыв, закоммиченный до точки линейности финансовой авторизации, не даёт финансовому commit пройти.

Чтобы сделать это безопасно, проверка session и context должна выполняться внутри транзакции, которая держит их блокировку до commit или rollback команды. Сегодня эта транзакция принадлежит executor PR-005. Внешняя транзакция границы не может её обернуть: executor отвергает ambient transaction, а `LoyaltyTransactions` использует `PROPAGATION_REQUIRED`.

Значит Policy B требует отдельного изменения принятого PR-005: внутри уже открытой команды, в согласованном порядке с текущими `FOR SHARE`, прочитать и заблокировать session и context. Предлагаемый порядок, если такое изменение когда-либо утвердят отдельно: сначала существующие блокировки eligibility, затем session, затем context. Обратный порядок в другом коде создаст deadlock с командой. Повтор 3 попытки уже покрывает `40P01`, но новый порядок блокировок всё равно нужен, чтобы цикл не был постоянным.

Видимость: при `READ COMMITTED` блокировка увидит committed отзыв, который встал в очередь раньше захвата. Отзыв, начатый после захвата, ждёт commit команды. Это и есть искомая линейность. Её нет, пока PR-005 не читает эти строки.

Одна и та же connection нужна на всё время блокировки. Отдельное соединение checkpoint её не сохраняет.

Этот ADR не разрешает менять PR-005.

### Предлагаемая политика

**ACCEPTED WITH CONDITIONS — ARCHITECTURE ONLY.** Для реализации, которая обязана сохранить замороженный PR-005, принята Policy A. Policy B остаётся более сильным вариантом и отдельным архитектурным утверждением. Остаточный риск A для production не принят. Молчаливое ослабление Policy B до A без этой пометки запрещено: A честно оставляет гонку после checkpoint.

## 7. Data ownership

| Состояние | Класс | Владелец | Зачем |
| --- | --- | --- | --- |
| Версия credential и статус | Долговечное, когда протокол C принят | Identity. Wallet только будущий адаптер доставки и enrollment | Авторитетный epoch и проверка challenge |
| Метаданные ключа проверки | Долговечное | Identity. Приватный материал держателя в эту таблицу не кладётся, если протокол хранит только ссылку | Ротация epoch |
| Challenge | Долговечное на свой короткий срок, не кэш | Identity, рядом с session | Одноразовость |
| Выдача context | Долговечное на свой срок | Identity | Модель A |
| Отзыв context | Та же строка, `revoked_at` | Identity | Немедленный отзыв на следующем checkpoint |
| Привязка session | Колонки context, не копия bearer | Identity | Уже есть `staff_session` |
| Срок | `expires_at` | Серверные часы БД | Клиентские часы не авторитетны |
| Audit факта выдачи и отказа | Долговечное, без секретов | Существующий `infrastructure.audit_event` после расширения allowlist | R-14, не этот ADR |

Loyalty schema эти строки не получает. Финансовые таблицы не становятся сессией.

### Предлагаемая сущность context

Не миграция. Владелец модуля Identity. Имя-кандидат `identity.member_context`.

| Элемент | Предложение |
| --- | --- |
| Ключ | `id` UUID. Уникальный `token_sha256` не заменяет уникальность одного действительного context. Сырого token нет |
| Связи | `organization_id`, `location_id`, `membership_id`, `staff_user_id`, `staff_session_id`, `credential_id`, `credential_epoch` |
| Граница tenant | Чтение и сравнение всегда с `organization_id` из path |
| Уникальность | Не больше одного действительного context на пару session и membership. Частичный уникальный индекс с `now()` не используется: срок не неизменяем |
| Очистка | Строки с прошедшим `expires_at` не принимаются. Очистка не снимает `revoked_at` и не уменьшает epoch |
| Приватность | Нет телефона, credential material, bearer и context token |
| Конкуренция | Сериализация выдачи описана ниже. Checkpoint читает committed `revoked_at` и текущий epoch |
| Rollback | Транзакция выдачи отдельна от PR-005. Откат выдачи возвращает прежний context, если его гашение было в той же транзакции |
| Права | Прикладная роль, которая уже пишет session. Публичный GRANT не предлагается |

### Авторитетное состояние credential

Не миграция. Владелец — Identity, не Wallet и не Loyalty. Кандидат `identity.membership_credential`: `credential_id`, `organization_id`, `membership_id`, ссылка или допустимый материал ключа проверки, `epoch`, `status`, `revoked_at`, метки жизненного цикла. Один авторитетный реестр. Wallet позже только доставляет pass и помогает enrollment.

Ротация блокирует эту строку, увеличивает epoch и при отзыве пишет `revoked_at`. Она не переписывает строки context. Старые context становятся недействительными правилом сравнения epoch.

### Предлагаемая сущность challenge

Только если принят протокол C. Кандидат `identity.credential_challenge`. Механизма в коде нет.

Поля: `challenge_id`; hash непредсказуемого nonce из CSPRNG; `organization_id`; `membership_id`; `credential_id`; epoch, для которого challenge выпущен; цель challenge; `expires_at`; `consumed_at`. Сырой nonce и proof в таблицу не кладутся. Уникален hash. Очистка по сроку не обнуляет `consumed_at` и не делает потреблённый challenge снова годным.

Потребление и выдача context — одна транзакция Identity, не транзакция PR-005. Занимается только тот challenge, чей proof уже проверен. Идентификатор и ожидаемые привязки берутся из доверенного разбора этого challenge и из авторитетного состояния credential. Отдельные поля клиента сами по себе challenge не выбирают.

1. Разрешить точный challenge: `challenge_id`, hash nonce, `purpose`, `organization_id`, `membership_id`, `credential_id` и `credential_epoch`.
2. Проверить криптографический proof держателя против nonce этого challenge, ожидаемого `purpose` и зачисленного ключа credential.
3. В порядке блокировок ниже заново прочитать авторитетный статус и epoch credential.
4. Атомарно занять этот же проверенный challenge. Кандидат, не SQL-файл: условный `UPDATE` строки с этим `challenge_id`, где совпадают hash nonce проверенного proof, `purpose`, `organization_id`, `membership_id`, `credential_id` и `credential_epoch`, при `consumed_at IS NULL` и `expires_at` больше авторитетного серверного времени, с `RETURNING`.
5. Успех — ровно одна возвращённая строка. Ноль строк, несовпадение привязки или иной сбой закрывают операцию отказом и откатывают транзакцию.
6. В той же транзакции погасить прежний действительный context пары session и membership и вставить новый с тем же epoch.
7. Любой сбой до commit откатывает и потребление, и замену context. Зафиксированного половинного успеха нет.
8. После commit потреблённый challenge больше не используется. Очистка истекших строк не воскрешает его.

Предикат не имеет права занять другой ещё ожидающий challenge того же organization, membership, credential и purpose. Два параллельных запроса к одному и тому же challenge по-прежнему дают одного победителя.

Порядок блокировок этой транзакции, его нельзя переворачивать:

1. `identity.staff_session` через `FOR UPDATE`, как logout PR-002, который блокирует только эту строку.
2. Строка credential Identity.
3. Условное обновление challenge.
4. Строки context этой пары session и membership.

Logout не берёт credential после session и не берёт credential раньше session. Ротация берёт только строку credential и не берёт session после неё. Так нет цикла с logout и нет цикла с выдачей: выдача, уже держащая session, ждёт credential, а ротация не ждёт session. Выдача после получения credential заново читает epoch. Если ротация успела закоммититься раньше, proof старой версии не создаёт context.

Исходы:

| Ситуация | Зафиксированный результат |
| --- | --- |
| Неверный proof | `consumed_at` не ставится. Повтор настоящего держателя до срока ещё возможен. Серия ложных proof до истечения — риск DoS. Rate limiter в приложении нет, 429 не обещается. Утверждённый контроль злоупотреблений — STOP для production |
| Уже потреблён N1, пока N2 того же scope ещё ожидает | Proof N1 отвергается. N1 остаётся потреблённым. N2 не меняется и остаётся ожидающим. Context не создаётся. Финансовая команда не вызывается |
| Истёк | Отказ. Очистка не возвращает его в работу |
| Два потребления сразу | Один победитель `RETURNING`. Второй без context и без финансового эффекта |
| Credential отозван до захвата его блокировки | Выдача видит новый статус и откатывается без потребления |
| Сбой после занятия challenge, но до commit | Откат. В базе challenge не потреблён |
| Commit прошёл, HTTP-ответ потерян | Строка context и факт потребления зафиксированы. Сырой token был только в ответе, сервер его не хранит и не повторяет. Это не финансовый replay. Новый challenge и новая выдача гасят недоставленный context. Клиенту не обещают восстановление того же token |

### Сериализация выдачи context

Даже первая выдача, когда строки context ещё нет, сериализуется блокировкой уже существующей `staff_session`. Уникальности hash token для этого недостаточно.

Две одновременные первые выдачи одной пары ждут одну session. Вторая после захвата видит context первой, гасит его и вставляет свой, либо откатывается, если session уже мертва. Две одновременные замены ведут себя так же: в commit остаётся один действительный context. Выдача против ротации сериализуется на строке credential, как выше. Выдача против отзыва context: отзыв этой пары тоже берёт session раньше строки context. Сбой после пометки старого context откатывает и пометку. Неуспешная выдача не оставляет пару без прежнего context и без нового, если оба изменения были в одной транзакции.

Выдача против logout различает порядок commit. Если logout фиксируется первым, следующая выдача перечитывает отозванную session и не фиксирует новый context. Если выдача фиксируется первой, строка context может существовать, а затем logout фиксирует отзыв session. Следующий авторитетный checkpoint делает этот context непригодным. Физическое отсутствие строки context после logout не обещается. Logout не отменяет финансовую команду, которая по Policy A уже прошла checkpoint.

Зафиксированная строка не равна доставленному ответу. Потеря ответа после commit — операционный повтор с новым proof, не гарантия, что клиент получил token. Финансовое ядро этими блокировками не меняется.

Инвариант будущей миграции, если её отдельно разрешат: нельзя вставить context без живой ссылки на session, credential и пару organization/membership; нельзя хранить сырой token или nonce; нельзя зафиксировать потребление challenge без context той же транзакции; нельзя принять второй действительный context той же пары. Миграция этим текстом не разрешена.

## 8. Preferred recommendation and justification

Архитектура после R10.R2 **принята с условиями**. Реализация, production verifier и миграция из этого раздела не следуют.

1. Протокол C — условная цель. Production остаётся D и fail-closed, пока держатель ключа, enrollment и канал не подтверждены отдельным gate.
2. Context — opaque модель A во владении Identity.
3. Авторизация in-flight — Policy A, потому что Policy B меняет замороженный PR-005.
4. Fallback на UUID запрещён при любом выборе.
5. JWT вместо opaque bearer не предлагается.

Обоснование: C имеет смысл только при секрете, которого нет в скопированном QR. Сам nonce этого свойства не создаёт. Context A хранит проверенный epoch и отвергает старую версию без второго реестра в Wallet. Policy A — единственная, которую можно реализовать, не оборачивая PR-005 внешней транзакцией. Её остаточный риск production принимает только отдельным gate.

### Кандидаты срока

Это не утверждённые числа. Challenge и MemberContext живут отдельно, поэтому их TTL выбираются отдельно. Совпадение 60, 120 или 300 секунд не требуется. Ни одно число этой задачей не утверждено.

| Срок | Зачем | Начало | Конец | Часы | Повтор и задержка | Следствие |
| --- | --- | --- | --- | --- | --- | --- |
| Challenge | Ограничить окно ответа и перебора proof | `issued_at` challenge на сервере | Абсолютный `expires_at` | Только часы БД. Часы клиента не двигают срок | Держатель должен ответить до конца. Потерянный ответ challenge требует новый nonce. Неверный proof до конца не потребляет nonce | Короткий срок режет медленный authenticator. Длинный дольше принимает перебор, пока нет rate limiter |
| MemberContext | Ограничить кражу уже выданного token | `issued_at` context, не момент challenge | Свой абсолютный `expires_at` | Только часы БД | Операции бариста после выдачи должны уложиться в срок. Продления от простоя нет. Потеря HTTP-ответа не продлевает строку и не возвращает token | Короткий срок обрывает медленную кассу. Длинный дольше оставляет украденную пару bearer и context |
| Idle timeout | Не предлагается как единственный контроль | — | — | — | Простой продлевал бы кражу | Не заменяет абсолютный конец |
| Key overlap | Не ломать ещё живой credential при ротации | Момент публикации нового ключа | Не короче самого долгого ещё не истёкшего credential | Сервер | Старый ключ проверяет только свой epoch | Число дней не задано |
| Clock skew | Для серверного nonce не нужен отдельный допуск | — | — | Клиентские часы не авторитетны | Для отклонённого варианта B допуск пришлось бы задать отдельно и сделать меньше окна | Кандидат skew для C равен нулю и тоже не утверждён |

Кандидаты длины и для challenge, и для context по отдельности: 60, 120 и 300 секунд. 60 тесно для очереди или медленного authenticator. 300 дольше оставляет скопированный материал или украденный context. 120 остаётся лишь средним кандидатом каждого срока, не общим обязательным значением. Архитектор может выбрать разные числа. Пока он не напишет Accepted, ни одно не действует.

## 9. Residual risks

При Policy A logout и отзыв context после checkpoint могут не остановить commit. Окно включает повтор deadlock до трёх раз.

Свежий challenge не доказывает, что секрет не скопирован. Извлечённый секрет отвечает на новый challenge. Защита — отзыв epoch, не новая картинка QR. Поддержка протокола обычным Wallet pass не проверена.

Нет rate limiter credential validation. Непотребляемый неверный proof до истечения challenge — осознанный компромисс в пользу повтора держателя и против блокировки одним испорченным запросом. 429 этот ADR не обещает.

D-02 открыт. Context не разрешает покупку.

Нет production Wallet и нет подтверждённого authenticator. Условная цель C нечем выполнять в бою до отдельного gate. Policy A не сериализует отзыв с финансовым commit.

Audit allowlist не знает действий context. Запись без расширения allowlist упадёт. Это R-14.

## 10. Dependencies and migration implications

Нет разрешённой миграции. V5 не создаётся этим документом.

Будущая миграция context и challenge, если её утвердят, принадлежит Identity и идёт отдельной версией после V4. Она не меняет семь таблиц Loyalty и не меняет V1–V4.

Авторитетное состояние credential принадлежит Identity и тоже ждёт отдельного разрешения на схему. Wallet остаётся будущим адаптером доставки, не вторым реестром. До подтверждения держателя ключа production verifier fail-closed. V5 этим не создаётся.

Зависимости, которых нет: Wallet issuer, POS, HTTP Loyalty route, маппинг `LoyaltyFailure` в handler, расширение audit.

## 11. Acceptance tests

Ни один тест ниже не существует. `CONTRACT` не доказывает атомарность базы. `POSTGRESQL` — PostgreSQL 17 и Testcontainers. `HTTP` — реальные Spring Web и Spring Security filter chain.

Исход copied credential зависит от финального выбора протокола. В строках он помечен.

| ID | Scenario | Preconditions | Actions | Expected behavior | DB invariant | Level |
| --- | --- | --- | --- | --- | --- | --- |
| R10-AT-01 | Forged credential | Verifier тестового профиля есть | Предъявить чужую подпись | Отказ, Membership не раскрыт | Нет context и нет финансового эффекта | CONTRACT |
| R10-AT-02 | Copied or replayed credential | N1 и N2 одного scope и purpose. N1 уже потреблён. N2 ожидает. Отдельно два параллельных запроса к одному живому challenge. Барьер PostgreSQL 17 | Предъявить верный старый proof N1. Отдельно потребить один challenge дважды одновременно | Proof N1 отвергается. N2 остаётся ожидающим и неизменным. Context не выдаётся. Финансовая команда не вызывается. Два запроса к одному challenge дают одного победителя. Скопированный статический QR со свежим challenge не доказывает ключ держателя | Нет нового context и нет финансового эффекта. Снимок семи наборов PR-006 без эффекта отказа | POSTGRESQL |
| R10-AT-03 | Revoked or rotated credential | Context выдан от credential v1 | v1 отозвана или ротирована, v2 активна | Context v1 отвергается. Proof v1 после отзыва отвергается. Активная v2 не делает context v1 действительным. Новый context требует новый proof. Тело отказа не раскрывает Membership | Нет финансового эффекта. Семь наборов без эффекта отказа | POSTGRESQL и HTTP |
| R10-AT-04 | Expired credential or challenge | Срок кандидата, после его утверждения, прошёл | Предъявить | Отказ. До выбора числа тест не исполняется | Нет выдачи | POSTGRESQL |
| R10-AT-05 | Revoked context | Context выдан, затем `revoked_at` committed | Read | Отказ на checkpoint | Снимок семи финансовых наборов без эффекта | HTTP |
| R10-AT-06 | Cross-session | Две живые session одного staff | Context session A в session B | Отказ | Нет эффекта | HTTP |
| R10-AT-07 | Cross-staff | Два BARISTA одной location | Context A предъявляет B | Отказ | Нет эффекта | HTTP |
| R10-AT-08 | Cross-location | Один staff назначен на A и B | Context A на path B | Отказ из-за context, не из-за assignment | Снимки обеих location | HTTP |
| R10-AT-09 | Cross-tenant | Две organization | Context A на path B | Отказ | Снимки обоих tenant | HTTP |
| R10-AT-10 | Logout before auth | Session уже revoked | Любой Loyalty route | 401 | Нет вызова ядра | HTTP |
| R10-AT-11 | Logout after checkpoint | Policy A | Logout между checkpoint и вызовом ядра | Commit допустим. Тест фиксирует фактический commit, а не требует отказа | Одна operation, если команда разрешена отдельным gate | POSTGRESQL |
| R10-AT-12 | Context revoke race | Policy A | Revoke между checkpoint и write | Commit допустим и наблюдается | Как R10-AT-11 | POSTGRESQL |
| R10-AT-13 | Role revoke before lock | Роль снята и commit виден до `FOR SHARE` | Purchase, когда write вообще разрешён | Отказ eligibility, rollback | Committed-снимок без эффекта попытки | POSTGRESQL |
| R10-AT-14 | Assignment revoke before lock | То же для assignment | То же | Отказ | То же | POSTGRESQL |
| R10-AT-15 | Concurrent issuance and replacement | Одна session и один Membership. Staff назначен на две location. Барьер PostgreSQL 17 | Две первые выдачи, две замены, выдача против отзыва и ротации. Отдельно logout до выдачи и выдача до logout | В commit не больше одного действительного context. Новая выдача гасит прежний, в том числе context другой location. Сбой откатывает несогласованную замену. Если logout зафиксирован первым, эта выдача не фиксирует новый context. Если выдача зафиксирована первой, строка может остаться, но checkpoint после logout делает context непригодным. Ротация не оставляет context старого epoch действительным. Policy A не обещает отмену уже прошедшей checkpoint финансовой команды | Нет двух действительных строк пары. Финансовые снимки этой выдачи не меняются | POSTGRESQL и HTTP |
| R10-AT-16 | Invalid credential disclosure | Любой отказ credential | Снять тело | Нет balance, телефона, чужого UUID, token | Нет финансового эффекта | CONTRACT |
| R10-AT-17 | Denial has no financial mutation | Checkpoint отверг запрос | Write | Ядро не вызвано | Семь наборов равны | HTTP и POSTGRESQL |
| R10-AT-18 | Dev verifier in production | Профиль prod | Fixture credential | Fail-closed | Секрет фикстуры не записан | CONTRACT |
| R10-AT-19 | Missing verifier | Bean отсутствует | Любое предъявление | Fail-closed | Нет context | CONTRACT |

R10-AT-11 и R10-AT-12 меняют ожидаемый отказ на запрет commit только если архитектор отдельно примет Policy B и изменение PR-005.

Подслучаи без новых номеров. Будущие тесты используют барьеры PostgreSQL 17 и Testcontainers. Сценарии с HTTP идут через реальную цепочку Spring Security. Отказ, который мог бы задеть финансы, сравнивает семь структурных снимков PR-006. Этих тестов нет.

- R10-AT-02: N1 уже потреблён, N2 того же scope ожидает, верный proof N1 не занимает N2 и не создаёт context; два одновременных запроса к одному challenge дают одного победителя; свежий challenge плюс скопированный QR не считаются ключом держателя; отказ без финансовой команды.
- R10-AT-03: context v1; отзыв или ротация v1; активная v2; отказ v1; отказ proof v1; нет утечки Membership.
- R10-AT-15: две первые выдачи; две замены; новая выдача гасит прежнюю, в том числе context другой location; сбой откатывает частичную замену; выдача против отзыва и ротации. Logout первым не даёт этой выдаче зафиксировать новый context. Выдача первой может оставить строку, которую следующий checkpoint отвергает из-за отозванной session. Строка после logout не обязана исчезнуть.

## 12. Decisions still requiring approval

| Решение | Кто | Что не сделано этим файлом |
| --- | --- | --- |
| Условный протокол C и модель context A | Архитектор | Архитектура принята после R10.R2. Канал держателя NOT VERIFIED. Код не начат |
| Policy A как граница при замороженном PR-005 | Архитектор | Архитектура принята. Остаточный риск для production не принят. Policy B не разрешена |
| Независимо утвердить TTL challenge и TTL context | Архитектор | OPEN. Кандидаты 60, 120 и 300 секунд не действуют |
| D-02 A, B или C | Product owner | OPEN. Purchase write закрыт |
| Канал Wallet и момент PoC | Product owner вместе с REL-01 | OPEN. PoC не начинается |
| Расширение audit allowlist | Архитектор, R-14 | OPEN. Действия не добавлены |
| Отдельная миграция Identity | Архитектор | OPEN. Архитектурная приёмка не разрешает V5 |

## 13. Implementation STOP gates

Остановиться и не включать production credential, если нет хотя бы одного условия:

- подтверждены протокол держателя и поддерживаемый клиент или канал;
- enrollment доверенно привязывает ключ к Membership;
- схема авторитетного состояния Identity утверждена отдельно;
- одно победившее потребление challenge зафиксировано правилом транзакции;
- замена MemberContext атомарна;
- ротация и отзыв отвергают context старого epoch;
- утверждены отдельные TTL и контроль злоупотреблений;
- принята политика аудита R-14;
- пройдены будущие тесты PostgreSQL и HTTP security chain;
- миграция, если она нужна, разрешена отдельно. Этот ADR не разрешает V5.

Дополнительно остановиться, если:

- этот текст используют как разрешение писать код или миграцию. Статус `ACCEPTED WITH CONDITIONS — ARCHITECTURE ONLY` таким разрешением не является;
- PR-006-B или PR-006-C считают себя разрешёнными этим текстом;
- предлагается fallback на статический QR или membership UUID;
- production принимает dev credential;
- отсутствует verifier, а код выбирает fail-open;
- context объявлен заменой bearer или eligibility;
- Policy B реализуется внешней транзакцией вокруг `LoyaltyCommandService`;
- остаточный риск Policy A считают принятым для production без отдельного gate;
- меняются executors, `LoyaltyTransactions` или eligibility без отдельного утверждения;
- появляется V5 или правка V1–V4 из этого ADR;
- открывается финансовый HTTP, пока D-02 остаётся PRODUCT DECISION OPEN.

Конец архитектурной приёмки. Реализация не следует из этого текста.
