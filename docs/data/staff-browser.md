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

Строка не содержит токен, пароль и телефон. Удаление вместе с сотрудником идёт через FK. Отдельного срока хранения нет: это служебная строка сессии, не финансовый журнал. Сырой QR сюда не пишется.

Транзакция логина пароля и транзакция вставки browser-строки разные. Если роли нет, вставка откатывается, а выданная сессия отзывается следом. Смена пароля, отзыв сессий и аудит `STAFF_PASSWORD_RESET` — одна транзакция. В метаданных аудита пароля нет.
