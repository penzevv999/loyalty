# Changelog v2 — сверка ответов агента

- Переход Spring Boot 3.5.16 → 4.1.1, несмотря на наличие 3.5.16 в Maven Central: ветка 3.5 OSS EOL.
- Gradle 9.4.1 поддерживает JDK26 runner, toolchain Java21.
- Gradle DSL Groovy, все production исходники Java.
- В основных проектных Markdown исправлены явные Kotlin references; старый агентский ответ приложен отдельно как источник, не инструкция.
- Однозначный `dev.loyalty.platform` и infrastructure owner outbox.
- Уточнены PR1 boundaries и непустая Flyway V1.
- Основные документы требований и испытанный SQL baseline не изменены по смыслу.
- Принятый owner product и непроверенные legal/Wallet/SLA вопросы не выданы за решенные.
