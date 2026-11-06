# Customer QR data model

Миграция `V7__customer_qr_presentation.sql`. V1–V6 не изменяются.

Таблица `customers.customer_qr_presentation` хранит одно предъявление QR. Сырого payload в ней нет. `token_hash` — SHA-256 32 случайных байт, `UNIQUE`, длина 32 байта.

## Колонки

| Колонка | Смысл |
| --- | --- |
| `presentation_id` | Первичный ключ |
| `organization_id`, `customer_id`, `membership_id` | Владелец кода |
| `customer_session_id` | Сессия, которая его выпустила |
| `token_hash` | Единственный секрет в базе |
| `issued_at`, `expires_at` | Окно. `expires_at > issued_at`. `expires_at` не позже `customer_session.expires_at`: `min(issued_at + настроенный TTL, session.expires_at)` |
| `consumed_at` | Момент успешного scan |
| `consumed_by_staff_session_id` | Какая staff-сессия приняла код |
| `consumed_at_location_id` | Точка приёма |
| `revoked_at` | Logout, recovery, повторная выдача или неиспользуемая истёкшая сессия |

`consumed_at`, staff session и location либо все пустые, либо все заполнены (`ck_qr_consume_bundle`).

## Ключи и изоляция

- `fk_qr_session_owner` ссылается на `(customer_session_id, customer_id, organization_id, membership_id)`. Для этого V7 добавляет `uq_customer_session_owner`. Сессия не может быть привязана к чужому customer или membership.
- `fk_qr_membership_owner` ссылается на `(organization_id, membership_id, customer_id)` через `uq_membership_owner`.
- `fk_qr_location` ссылается на `(organization_id, consumed_at_location_id)`. Точка другой организации не записывается.
- `consumed_by_staff_session_id` ссылается на `identity.staff_session`. У staff-сессии нет organization в схеме, поэтому совпадение бариста и арендатора проверяет Java, не FK.
- Частичный уникальный индекс `uq_customer_qr_one_live_session` не даёт две непотреблённые и неотзванные строки на одну сессию. Истёкшая, но ещё не отозванная строка тоже занимает индекс, пока выдача её не отзовёт.
- `idx_customer_qr_expires` и `idx_customer_qr_issued` служат поиску протухших строк и очистке.

Атомарность consume — условный UPDATE в Java: вторая транзакция обновляет 0 строк. Уникальный индекс сам по себе двойной consume не запрещает, потому что после успеха строка выходит из частичного индекса.

## Что обеспечивает Java, а не SQL

- `expires_at` записывается как `min(issued_at + настроенный TTL, customer_session.expires_at)` по `clock_timestamp()` после замков выдачи. Consume сравнивает и presentation, и сессию с `clock_timestamp()` после своих замков.
- Флаги, demo subject, статус membership `ACTIVE` и роль `BARISTA`.
- Чужой сотрудник не отличает «кода нет» от «код не вашей кофейни».
- Logout и recovery ставят `revoked_at` в той же транзакции, что и отзыв сессии.
- Повторная выдача отзывает только код своей сессии.

Откат транзакции Flyway не предусмотрен: V7, как и предыдущие миграции, только вперёд. Откат одной проверки QR откатывает `consumed_at`.

## Хранение

Аудит скана — это идентификаторы presentation, organization, customer, membership, customer session, staff session, location и четыре метки времени. Сырой код для аудита не нужен: он одноразовый и короткоживущий.

Политика до появления автоматической очистки:

- Строки хранятся 30 суток с `issued_at`.
- Удалять можно строку старше 30 суток целиком: и потреблённую, и истёкшую, и отозванную.
- Не удалять строки младше окна лимита выдачи (`rate-window`, по умолчанию 15 минут). Иначе лимит можно обойти удалением. Порог в 30 суток этому правилу удовлетворяет.
- Очистка — ручной runbook `docs/operations/customer-qr-retention.runbook.sql`. Это не миграция и не фоновый job. Presentation, на которую ссылается `loyalty.purchase_authorization`, runbook не удаляет: разрешение хранит связь с QR.
- Пока runbook не запускают, таблица растёт. Это эксплуатационное ограничение пилота, а не молчаливое бесконечное хранение секретов: секрета в строке нет, но объём надо снимать.
