# Staff browser session

Миграция `V8__staff_browser_session.sql`. V1–V7 не изменялись.

Пароль по-прежнему лежит в `identity.staff_user.password_hash`. Формат новых и сменяемых паролей — `{bcrypt-sha256-v1}` и BCrypt cost 12. Открытый пароль, обратимое шифрование и голый SHA-256 не хранятся. Ограничение длины hash — прежние 45–256 символов.

Секрет `StaffSession` по-прежнему не хранится. В `identity.staff_session.token_sha256` только SHA-256 32 байт токена.

## identity.staff_browser_session

| Колонка | Смысл |
| --- | --- |
| `staff_session_id` | PK и FK вместе с `staff_user_id` на `identity.staff_session (id, staff_user_id)` |
| `staff_user_id` | FK на `identity.staff_user` |
| `selected_location_id` | Выбранная точка или NULL. FK на `organizations.location`. Это не право |
| `last_activity_at` | Последний принятый browser-запрос |
| `created_at` | Создание строки. `last_activity_at >= created_at` |

Индекс `uq_staff_session_owner` на `identity.staff_session (id, staff_user_id)` нужен для составного FK и не пускает строку с чужим пользователем. Частичный индекс `idx_staff_browser_location` — по выбранной точке.

## Жизненный цикл

1. Успешный `POST /staff/login` вставляет строку в той же транзакции, где подтверждена роль `BARISTA`.
2. Каждый принятый browser-запрос двигает `last_activity_at`.
3. Простой дольше `loyalty.staff.browser.idle-timeout` (по умолчанию `PT30M`) отзывает `StaffSession`.
4. Абсолютный конец — `staff_session.expires_at`, 8 часов от выдачи.
5. Logout и смена пароля администратором ставят `staff_session.revoked_at`. Browser-строка остаётся, но сессия уже не открывается.
6. Выбор точки обновляет `selected_location_id` только после повторной проверки assignment.
7. Для browser scan эта выбранная точка — рабочий контекст. Перед consume сервер снова проверяет сессию, роль `BARISTA`, организацию, статус точки и assignment. Недоступный выбор не заменяется другой точкой.

Строка не содержит токен, пароль и телефон. Внешние ключи в V8 объявлены без `ON DELETE`, то есть PostgreSQL применяет `NO ACTION`:

- удаление `identity.staff_user` не проходит, пока на него ссылается browser-строка или `staff_session`;
- удаление `identity.staff_session` не проходит, пока browser-строка ссылается на эту сессию;
- удаление `organizations.location` не проходит, пока `selected_location_id` указывает на неё.

Каскадного удаления нет. FK сам устаревшую browser-строку не чистит. Logout и смена пароля только отзывают `StaffSession` и оставляют строку метаданных. Отдельного задания очистки в этой миграции нет. Отдельного срока хранения нет: это служебная строка сессии, не финансовый журнал. Сырой QR сюда не пишется.

Транзакция логина пароля и транзакция вставки browser-строки разные. Если роли нет, вставка откатывается, а выданная сессия отзывается следом. Смена пароля допустима только для учётной записи, чьи действующие роли и assignment находятся в одной организации и у которой нет активной platform role. Проверка этих строк и запись `password_hash` идут в одной транзакции: сначала блокируется организация, затем `identity.staff_user`, затем роли, assignment и platform role этого пользователя. Принятие приглашения блокирует того же сотрудника до изменения роли. Отказ не меняет hash, сессии и browser-строку. В метаданных аудита пароля нет.
