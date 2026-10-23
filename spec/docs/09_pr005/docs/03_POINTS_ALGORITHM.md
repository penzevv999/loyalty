# 03 — POINTS purchase, FEFO, expiry and numeric correctness

## Pseudocode under account lock

```
require active latest POINTS rules, no historical mechanic switch
-- only AFTER SELECT loyalty.account ... FOR UPDATE has returned:
freeze effectiveAt = SELECT clock_timestamp() from PostgreSQL
expireDuePositiveLots(org, member, account, effectiveAt) // event per due positive lot
assert account.balance >= 0; assert liveLotSum == account.balance
assert requestedPoints <= balance, and <= sum active-unexpired lot remaining
assert requestedPoints*100 <= grossKopeks
assert requestedPoints * 10000 <= grossKopeks * maxRedemptionPercent
cashKopeks = grossKopeks - 100*requestedPoints
earned = roundHalfUp(cashKopeks * cashbackPercent / 10000)
INSERT operation(PURCHASE, PENDING, gross, cash, latestVersion)
FOR EACH active remaining lot sorted by (expires_at,id):
    debit = min(remaining, requestedLeft)
    INSERT ledger POINTS_SPEND (account_delta=-debit, lot_delta=-debit,
                              points_lot_id=lotId, nominal_quantity=debit, sequence=++version)
IF earned>0:
    INSERT points_lot(original_quantity=earned, remaining_quantity=0,
                      origin_operation_id=purchaseId, expires_at=effectiveAt+days)
    INSERT ledger POINTS_EARN (account_delta=+earned, lot_delta=+earned,
                             points_lot_id=newLotId, nominal_quantity=earned, seq=++version)
FINALIZE operation; append Outbox; commit
```

**FK-safe sequence is mandatory:** reserve/insert PURCHASE PENDING before creating any points lot that references it; then insert the new lot, then insert its earning Ledger entry. Within the loop of expiry, insert each EXPIRE operation before its expiry Ledger entry. The pseudocode is executable only under these ordering rules. Validate allowed money before insert. If zero earned, do not create zero-original lot. `cashKopeks=0` is permitted for valid 100% Points purchase. `grossKopeks` must be >0; no POS payment processing happens in this service.

### HALF_UP integer calculation
With `cashKopeks` integer and `cashbackPercent` integer, earned whole points = `floor((cashKopeks*cashbackPercent + 5000)/10000)` for nonnegative amounts. Use `BigInteger` or `BigDecimal.setScale(0,HALF_UP)` and `longValueExact()`; reject int64 overflow. E.g. 50000 kopeks gross, 100 Points spend => cash 40000, cashback 5% => earned 20. Bound max redeem `points*10000 <= grossKopeks*maxRedemptionPercent` via BigInteger to avoid overflow. `requested=100` from existing lots cannot spend new 20 within same operation.

### FEFO and expiry
Select only `(state='ACTIVE', remaining_quantity>0, expires_at > effectiveAt)` under account lock; deterministic `(expires_at ASC, id ASC)`. `effectiveAt` is obtained with PostgreSQL `clock_timestamp()` **after** waiting for the Account row lock, not at transaction start. Treat this as the command's serialized eligibility cutoff. Do not make a stronger claim of time-continuous enforcement after this snapshot: if a long-running transaction crosses an expiry after the cutoff, the purchase remains eligible *as of the documented cutoff*. Keep transactions short and instrument/limit lock waits. All due lots with positive remaining **must** expire synchronously in same caller transaction **before** spend checks. For each due lot: create `operation.kind=EXPIRE` (idempotency scope `EXPIRE_LOT`, key = lot UUID as string, request hash over org/member/lot ID and expiry), insert ledger `POINTS_EXPIRE` with `account_delta=-remaining`, `lot_delta=-remaining`, mark state=EXPIRED when remaining=0, Outbox stable event ID. If a due lot has zero remaining, it need not create financial Ledger; its state may be set EXPIRED as a maintenance projection under lock.

Expiry pre-processing in a failed purchase rolls back too. This is acceptable: the failed purchase cannot spend expired lots, and the next command re-evaluates them. PR005 does not implement periodic expiry for dormant memberships; future scheduler required before public release.

### Reconciliation
After expiry and before spend, `SUM(nonexpired ACTIVE remaining) == max(account.balance,0)` required, and balance >=0 in PR005. After purchase, live sum equals account.balance and version increases exactly by number of Ledger rows. A legacy negative balance / revocation / positive lot despite debt indicates an unsupported historical state and must fail closed **without** silently dropping or crediting points. No causal reversal/restore is implemented.

### Out-of-scope negative scenarios
Cancel-earn with spent lot, restore after expiry, debt offset / release and cross-mode mixed operation need separate reference reducer and property-based tests; none may be implemented by naive `balance += spent`. Tests seed anomalous/debt states and assert deterministic rejection, not automatic repair.

### PostgreSQL clock and accepted V4 trigger compatibility
V4 `fn_apply_ledger_entry()` intentionally still uses `transaction_timestamp()` in its guard for **positive** `lot_delta`; PR005 must not modify V4. It cannot be used to decide whether an **existing** lot is currently spendable, because transaction start can precede a long account-lock wait. PR005 performs the spend/expiry check with fresh `clock_timestamp()` after lock. Newly created earning lots have expiry far in the future relative to both transaction start and this cutoff, so they pass V4's positive-lot guard. Existing lot spends and expiry apply nonpositive `lot_delta` through V4, and MUST first pass the service's post-lock eligibility/expiry logic.

`expires_at` for a new lot is `effectiveAt` plus exactly `pointsLifetimeDays * 86400` seconds in UTC (use checked `Instant`/`Duration`, not server-default timezone arithmetic). This engineering choice avoids session timezone/DST-dependent expiry interpretation. Never use JVM wall clock for DB eligibility.

**Mandatory regression:** T1 begins transaction before lot expiry and waits on Account row lock until the lot expires. After it finally acquires the lock, the lot is expired synchronously, and the same command cannot spend it. The test must show two real SQL sessions and the ordering of lock release and deadline, not merely Java thread latches.
