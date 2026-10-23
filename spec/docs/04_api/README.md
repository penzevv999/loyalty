# Loyalty Engine API-01 v0.1

## Состав

- `API_01_Contract_v0_1.md` — семантика операций, ошибки, авторизация, инварианты, открытые решения, тестовая матрица.
- `api-01-loyalty-openapi.yaml` — OpenAPI 3.1: 7 HTTP-операций и 13 схем сообщений.
- `examples/` — примеры JSON для разрешения карты, покупок, наград, отмен и повтора.
- `validate_contract.py` — офлайн-проверки YAML и JSON Schema (`PyYAML`, `jsonschema`).

## Локальная проверка

```bash
python3 -m pip install pyyaml jsonschema
python3 validate_contract.py
```

Для полного OpenAPI lint следует отдельно применить OpenAPI-валидатор. Этот комплект не содержит работающего сервера, не использует настоящие Wallet credential и не меняет проверенную DDL ERD-02 v1.0 baseline.

## Статус

**Техническое предложение**, не production-ready. Перед реализацией API учесть принятые implementation defaults в `../05_handoff/RESOLVED_ITEMS_AND_GATES.md` (в частности, запрет погашения награды при отрицательном stamp-долге) и проверить их тестами. API-01 остается проектом, а не HTTP-реализацией. Wallet модуль и PoC по решению пользователя реализуются последними.
