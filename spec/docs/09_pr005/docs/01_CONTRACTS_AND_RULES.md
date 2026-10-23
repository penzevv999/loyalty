# 01 — Internal Java contracts and immutable rule format

No external REST API. Illustrative **semantic contract**; names/packages may align with existing codebase without semantics changes.

```java
interface LoyaltyCommandService {
  PointsPurchaseResult recordPointsPurchase(PointsPurchaseCommand command);
  StampPurchaseResult recordStampPurchase(StampPurchaseCommand command);
  RewardRedemptionResult redeemRewards(RewardRedemptionCommand command);
  AccountState getAccountState(AccountStateQuery query); // privileged internal query only
}
record PointsPurchaseCommand(UUID organizationId, UUID locationId, UUID membershipId,
  UUID staffUserId, String idempotencyKey, long grossKopeks, long pointsToRedeem) {}
record StampPurchaseCommand(UUID organizationId, UUID locationId, UUID membershipId,
  UUID staffUserId, String idempotencyKey, long grossKopeks, int paidCoffeeUnits) {}
record RewardRedemptionCommand(UUID organizationId, UUID locationId, UUID membershipId,
  UUID staffUserId, String idempotencyKey, List<UUID> rewardIds) {}
```

Results are immutable typed records containing operationId, organizationId, membershipId, selected programVersionId (if purchase), committedAt, accountId/version/balance, charged/redeemed/earned units, reward IDs, and stable JSON response snapshot. Points/spend values are signed-safe int64, amounts kopeks int64, UUID IDs. Internal exceptions are typed error codes; do **not** adopt tentative HTTP mappings in this PR.

The above `staffUserId` comes from the trusted caller context in a future adapter and is **never evidence of authorization**. The service must validate actual staff/user/tenant/Location/V2 owner statuses and grants each time. There is no public controller in PR005; tests call internal service.

## `program_version.rules` v1 schema
Supported exact versions, with same-mode revisions:

**POINTS**
```json
{"rulesSchemaVersion":1,"cashbackPercent":5,"maxRedemptionPercent":50,"pointsLifetimeDays":180}
```
- `cashbackPercent`: integer 1..30 inclusive.
- `maxRedemptionPercent`: integer 1..100 inclusive.
- `pointsLifetimeDays`: integer 1..36500 inclusive; explicit lifetime counted from authoritative PostgreSQL transaction timestamp, resulting `expires_at` strictly later. Range cap is an engineering overflow/safety bound, not a product default.

**STAMPS**
```json
{"rulesSchemaVersion":1,"threshold":5}
```
- `threshold`: integer 1..100000 inclusive (engineering upper bound, not business default).

Reject absent/unknown keys, wrong mode schema, unknown version, fractions, zero/negative, null or stringified numbers **before** writing financial data. **Important:** a persisted PostgreSQL `jsonb` value no longer records duplicate raw JSON keys; the reader cannot detect duplicates from historical `jsonb`. Duplicate-key rejection belongs to the raw-JSON *program publishing* input boundary in a later PR, not this reader. No implicit defaults for monetary parameters, no client-chosen cashback or threshold. Published rule row is immutable; code may not UPDATE/DELETE it. A program changes settings only when a *new approved version is later published* (publishing outside PR005).

## Rule resolution
Inside transaction, lock/validate tenant as described in 05. Select latest `(version_number DESC, id DESC)` of tenant's immutable `program_version`. If no rules -> `PROGRAM_NOT_CONFIGURED`. If any earlier published program has different mechanic than latest -> `PROGRAM_SWITCH_UNSUPPORTED`. This check fails closed until PR006 transition semantics.

For STAMPS, a still-open cycle retains its own `threshold` and `program_version_id`; following cycles use latest version. For POINTS, completed purchase stores selected `program_version_id`; expiry belongs to lot and is immutable.

## Response and input discipline
`grossKopeks > 0` for purchase; `pointsToRedeem >= 0`, `paidCoffeeUnits` in 1..100 per purchase (resource bound; no limit on cumulative rewards), rewardIds distinct nonempty, max 50 IDs per redemption for resource safety. `requestedPoints * 100` checked against int64 with BigInteger or exact arithmetic. Bound user-controlled idempotency key to 1..128 ASCII visible characters (no whitespace/secrets). Idempotency `scope` is internal constant for each command kind; normalize request with canonical ordered typed fields, including tenant, membership, location, staff, mode, full price, units and reward IDs **sorted for replay semantics**. Use SHA-256 of canonical bytes, not Java hashCode. No silently coercing negative or overflow values.

### JSON and response precision
Persist one canonical, typed result value in V4 `operation.response_snapshot jsonb` at COMPLETED. On idempotent replay return the **persisted snapshot**, not a new response built from current account state, current rule version or a new wall clock. JSONB equality is semantic (including normalized object keys); byte identity refers only to an optional explicitly canonicalized serializer result. It does not refer to pre-`jsonb` input source bytes. Required tests include a replay after another purchase changes the account: it must still return the first operation's committed balances/IDs and create no new rows.
