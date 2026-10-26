# Бесплатный контур GitHub

Репозиторий остаётся `PRIVATE`. Платные планы, минуты, GitHub Apps и security products не используются. Этот документ фиксирует ограничение GitHub Free и обязательную процедуру. Это не серверная блокировка push или merge.

## Остаточный риск

GitHub Free не применяет branch protection и rulesets к приватному репозиторию пользователя. `GET /repos/penzevv999/loyalty/rules/branches/main` отвечает HTTP 403: `Upgrade to GitHub Pro or make this repository public to enable this feature.`

Ruleset `Protect main` (`25720810`) по-прежнему помечен `ACTIVE`. Перевод в `Disabled` тем же API недоступен: REST и GraphQL `updateRepositoryRuleset` возвращают тот же отказ плана. Ruleset не удалён. Его статус `ACTIVE` не означает, что GitHub запрещает прямой push, force-push, удаление `main` или merge при красном, пропущенном либо отсутствующем CI.

Публичный репозиторий для обхода этого ограничения не создаётся.

## Обязательная процедура

1. Разработка только в feature branch.
2. Каждое изменение проходит через Pull Request в `main`.
3. Job `test` workflow `ci` должен завершиться `SUCCESS` на актуальном head PR.
4. Codex проводит READ-ONLY review.
5. Архитектор принимает результат.
6. Merge выполняет владелец.
7. Прямой push в `main` запрещён этим правилом.
8. Force-push в `main` запрещён этим правилом.
9. Merge при отсутствующем, skipped или failed CI запрещён этим правилом.

## CI

Workflow `.github/workflows/ci.yml`:

- `push` только в `main`;
- `pull_request` только с base `main`;
- push в feature branch и публикация tags workflow не запускают;
- устаревший run того же PR отменяется через `concurrency`;
- выполняющийся run на `main` не отменяется;
- runner только `ubuntu-latest`;
- job id `test`, timeout 20 минут;
- Java 21 Temurin, Gradle Wrapper, `./gradlew clean test bootJar --no-daemon`;
- ноль JUnit-тестов, failure или error завершают job ошибкой;
- JUnit XML хранится 3 дня и не загружается, если в отчёте найден признак секрета;
- production secrets, packages и deployments отсутствуют;
- GitHub Environments нет, поэтому workflow некуда публиковать production.

Токен workflow задан только на уровне workflow и равен `contents: read`. Отдельного блока permissions у job нет. `actions: write` и любые другие write-права не запрашиваются. Checkout, Gradle и `actions/upload-artifact` используют этот `GITHUB_TOKEN`. Artifact называется `junit-xml` и содержит только `build/test-results/test/*.xml`. Пустой набор XML завершает upload ошибкой. Ноль тестов, failure или error завершают шаг сводки, поэтому job не становится SUCCESS. Репозиторный default token остаётся `read`, `can_approve_pull_request_reviews` выключен.

Разрешены только официальные actions GitHub (`github_owned_allowed`), с обязательным полным SHA. Сторонние и verified Marketplace actions не разрешены.

## Billing

Фактический spending limit и бюджеты Actions **не проверены и не изменялись**. Текущий `gh` token не имеет scope `user`; billing API ответил HTTP 404. Платёжные средства не добавлялись. Уведомление о расходе само по себе не является hard stop.

Нулевая квота included minutes тоже не гарантируется этим репозиторием: лимит включённых минут задаётся планом аккаунта и из этого API не прочитан.

Владелец может без покупки минут поставить hard stop на платную перерасходную часть:

1. Открыть https://github.com/settings/billing.
2. Открыть **Budgets and alerts**.
3. Включить **Receive alerts when my included usage reaches 90% and 100%**.
4. Нажать **New budget**.
5. Выбрать product-level budget для **Actions**. Scope — личный аккаунт, при возможности дополнительно репозиторий `penzevv999/loyalty`.
6. Сумма бюджета: `0`.
7. Включить **Stop usage when budget limit is reached**. Без этого пункта GitHub только пришлёт письмо и продолжит платное использование.
8. Включить **Receive budget threshold alerts** (75%, 90%, 100%).
9. Не привязывать новый способ оплаты.

Перед сохранением проверить, что бюджет ограничивает платный overage Actions, а не включённые минуты плана. Если интерфейс описывает бюджет как блокировку всего GitHub-hosted runner до исчерпания included quota, бюджет не сохранять и оставить CI на included minutes.
