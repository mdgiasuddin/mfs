# MFS — Mobile Financial Services Ledger

A double-entry ledger for a mobile wallet. It supports cash agents (float-in, cash-in, charged
cash-out), P2P transfers, merchant payments (P2M), refunds, daily merchant and agent settlement,
bank payouts and reconciliation.

- **Stack:** Spring Boot 4.2, Java 25, PostgreSQL 18+ (`uuid_extract_timestamp()` on UUIDv7), Flyway
- **Data access:** plain SQL via `JdbcClient`. Lock order, `RETURNING` and row locks stay
  explicit, which matters more here than ORM convenience.

---

## Contents

1. [Core principles](#1-core-principles)
2. [Account model](#2-account-model)
3. [Data model](#3-data-model)
4. [Workflows](#4-workflows)
    - 4.1 [Onboarding](#41-onboarding)
    - 4.2 [Common payment pipeline](#42-common-payment-pipeline)
    - 4.3 [Idempotency](#43-idempotency)
    - 4.4 [Agents: float-in, cash-in, cash-out](#44-agents-float-in-cash-in-cash-out)
    - 4.5 [P2P transfer](#45-p2p-transfer)
    - 4.6 [P2M merchant payment](#46-p2m-merchant-payment)
    - 4.7 [Refund](#47-refund)
    - 4.8 [Daily settlement](#48-daily-settlement)
    - 4.9 [Payout](#49-payout)
    - 4.10 [Reconciliation](#410-reconciliation)
    - 4.11 [Maintenance jobs](#411-maintenance-jobs)
5. [API reference](#5-api-reference)
6. [Error codes](#6-error-codes)
7. [Configuration](#7-configuration)
8. [Running and testing](#8-running-and-testing)
9. [Database integrity guards](#9-database-integrity-guards)
10. [Known limitations](#10-known-limitations)

---

## 1. Core principles

| Principle                      | How it is enforced                                                                                                                              |
|--------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------|
| Money is never a float         | `NUMERIC(20,2)` in the database and `BigDecimal` in Java. API amounts must be > 0 with at most 2 decimals.                                      |
| Amounts are always positive    | Direction (`D`/`C`) is a separate column, never a sign.                                                                                         |
| Double entry                   | Every posting group `(source_type, source_id)` must have SUM(D) = SUM(C). This is checked in Java and again by a deferred DB trigger at COMMIT. |
| Single write path for balances | Only `LedgerService.post()` changes `accounts.balance`.                                                                                         |
| No overdrafts                  | Java checks the balance after locking the rows. As a final safeguard, the DB has `CHECK (allow_negative OR balance >= 0)`.                      |
| Deadlock-free                  | Account rows are always locked and updated in ascending `id` order.                                                                             |
| Exactly-once requests          | Each request has an idempotency key, stored in the same DB transaction as the money movement.                                                   |
| Immutable history              | `ledger_entries` is append-only. `transactions` allows only status and settlement-column changes (enforced by triggers).                        |
| Reliable events                | Transactional outbox (`outbox_events`), committed together with the state change.                                                               |

---

## 2. Account model

All balances are **positive-normal**: a credit increases the balance and a debit decreases it.

| Account type                                 | Owner    | May go negative | Purpose                                                                     |
|----------------------------------------------|----------|-----------------|-----------------------------------------------------------------------------|
| `WALLET`                                     | Customer | no              | Customer e-money balance                                                    |
| `MERCHANT_PENDING` (header)                  | Merchant | no              | Groups the buckets. Never posted to.                                        |
| `MERCHANT_PENDING` (bucket 0..N-1)           | Merchant | **yes**         | Sales not yet settled. Refunds after settlement can push a bucket negative. |
| `MERCHANT_AVAILABLE`                         | Merchant | no              | Settled funds waiting for payout                                            |
| `MERCHANT_RESERVE`                           | Merchant | no              | Rolling reserve held back at settlement                                     |
| `AGENT_WALLET`                               | Agent    | no              | Agent e-money float: funds cash-ins, receives cash-outs and commission      |
| `AGENT_FEE_PENDING`                          | Agent    | no              | Cash-out charges collected but not yet split (cleared by agent settlement)  |
| `FEE_REVENUE` (header + 16 buckets)          | System   | yes             | MDR income                                                                  |
| `TAX_PAYABLE` (header + 16 buckets)          | System   | yes             | Tax on fees                                                                 |
| `BANK_PAYOUT_CLEARING` (header + 16 buckets) | System   | yes             | Money committed to bank payouts                                             |
| `FLOAT`                                      | System   | yes             | E-money issuance (source of agent float-in)                                 |

**Hot-account mitigation:** a busy merchant would otherwise serialize every payment on one
pending row. Instead, each merchant gets N pending buckets (`merchants.pending_buckets`,
default 4). Each transaction picks a bucket from the random bits of its UUIDv7 id (`AccountRepository.pickBucket`), so
concurrent payments lock different rows.

The same applies to the system accounts that every settlement credits. `FEE_REVENUE`,
`TAX_PAYABLE` and `BANK_PAYOUT_CLEARING` are each a header plus 16 buckets, and settlement and
payouts post to bucket `merchant_id mod 16` (agent settlement: `agent_id mod 16`,
`AccountRepository.systemBucket`). That lets merchants and agents be settled in parallel. The header is never posted to;
the account's balance is the
sum of its buckets.

**How e-money flows:** it is issued only to agents (`FLOAT` → `AGENT_WALLET`, float-in). Customers
get it from an agent (cash-in), spend it (P2P, P2M), and turn it back into cash at an agent (cash-out). Customers are
never funded from `FLOAT` directly.

```
FLOAT ──float-in──> AGENT_WALLET ──cash-in (free)──> WALLET ──P2P / P2M──> ...
                         ^                              │
                         ├──────── base amount ─────────┤ cash-out: customer pays base + charge
                         │                              │
                         │                              v
                         └─ commission ── agent settlement ── AGENT_FEE_PENDING (charge)
                                                 └── system share ──> FEE_REVENUE
```

**Global invariant:** every account starts at 0 and every posting balances, so
`SUM(accounts.balance) = 0` at all times. Each account's balance also equals the replay of
its ledger entries. The tests check both after every scenario.

---

## 3. Data model

```
customers ─┐                       merchants ─┬─ merchant_fee_rules (versioned, non-overlapping)
           └─ accounts (WALLET)               └─ accounts (PENDING header + buckets, AVAILABLE, RESERVE)

agents ───── accounts (AGENT_WALLET, AGENT_FEE_PENDING)
cash_out_fee_rules (versioned, non-overlapping)

transactions (daily partitions on id)      business record: P2P / P2M / REFUND / FLOAT_IN / CASH_IN / CASH_OUT
ledger_entries (daily partitions)          double-entry lines, grouped by (source_type, source_id)
idempotency_keys                           dedupe + stored response

settlement_runs ─┬─ merchant_settlements ── payouts
                 ├─ agent_settlements      (cash-out charge distribution)
                 └─ reconciliation_reports ledger_checkpoints (incremental balance check)

outbox_events                              events for Kafka (Debezium or a poller)
```

`ledger_entries.source_type` identifies who produced a posting group:

| source_type   | source_id                                          | Produced by                                   |
|---------------|----------------------------------------------------|-----------------------------------------------|
| `TRANSACTION` | `transactions.id`                                  | P2P, P2M, refund, float-in, cash-in, cash-out |
| `SETTLEMENT`  | `merchant_settlements.id` / `agent_settlements.id` | Daily merchant / agent settlement             |
| `PAYOUT`      | `payouts.id`                                       | Payout creation and cancellation              |

**Ids.** Business documents (`transactions`, `merchant_settlements`, `agent_settlements`, `payouts`) have UUIDv7 ids
generated by the application (`UuidV7Generator`). Master data, accounts and ledger entries keep
BIGINT ids.

**Partitioning.** The volume is about 25M transactions a day, so the two large tables have one
partition per **UTC day**:

| Table            | Partition key                         | Why                                                                                                                                                                   |
|------------------|---------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `transactions`   | `id` (UUIDv7, time-ordered)           | The primary key is globally unique, and a lookup by id touches one partition. `created_at` is generated from the id, so "created before T" is `id < uuidv7_floor(T)`. |
| `ledger_entries` | `created_at` (= DB transaction start) | All legs of a posting share `created_at`, so the commit-time balance check reads one partition.                                                                       |

A query on these tables without an `id` / `created_at` bound visits every partition. Every
query in the code carries one:

| Query                    | Bound                                                                                                |
|--------------------------|------------------------------------------------------------------------------------------------------|
| Refund: lock original    | `id = :id` (the partition key)                                                                       |
| Refund: already refunded | `related_txn_id = :id AND id > :id` (a CHECK guarantees a refund's id is larger than its original's) |
| Settlement of a merchant | `ledger_seq > last to_seq AND id >= uuidv7_floor(last cutoff − 1 day)`                               |
| Settlement of an agent   | same, over the agent's `CASH_OUT` rows (`idx_txn_agent_settleable`)                                  |
| Agent balance            | same bound as agent settlement, for `pendingCommission`                                              |
| Reconciliation           | the run's id range; `ledger_entries.created_at >= run.started_at`; per-account checkpoint            |
| Ledger balance trigger   | `created_at = NEW.created_at`                                                                        |

Schema: `src/main/resources/db/migration/V1__ledger_schema.sql`.

---

## 4. Workflows

### 4.1 Onboarding

`OnboardingService` / `OnboardingController`

**Customer**: `POST /api/v1/customers`

1. Insert into `customers` (the MSISDN must be unique).
2. Create one `WALLET` account (`allow_negative = false`).

**Merchant**: `POST /api/v1/merchants`

1. Insert into `merchants` with the settlement cycle (`T+0`/`T+1`/`T+2`), payout bank details,
   `min_payout_amount`, `reserve_bps` and `pending_buckets`.
2. Create the accounts:
    - the `MERCHANT_PENDING` header
    - N `MERCHANT_PENDING` buckets (`parent_account_id` set to the header, `allow_negative = true`)
    - `MERCHANT_AVAILABLE`
    - `MERCHANT_RESERVE`

**Fee rule**: `POST /api/v1/merchants/{id}/fee-rules`

- `mdr_bps` (150 = 1.50%), `fixed_fee` per sale, `tax_bps` (tax charged on the fee).
- `effective_from` is inclusive and `effective_to` is exclusive (null = open-ended).
- An `EXCLUDE` constraint rejects overlapping ranges for the same merchant.
- Settlement uses the rule in force on the **settlement date**. A merchant without a rule
  fails settlement (see 4.8).

**Agent**: `POST /api/v1/agents`

1. Insert into `agents` (`agent_code` and MSISDN must be unique).
2. Create `AGENT_WALLET` and `AGENT_FEE_PENDING` (both `allow_negative = false`).

**Cash-out fee rule**: `POST /api/v1/admin/cash-out-fee-rules`

- `fee_bps` (185 = 1.85%) and `fixed_fee`: charge = amount × fee_bps / 10000 + fixed_fee,
  rounded half-up to 2 decimals.
- `agent_share_bps`: the agent's part of the charge (4000 = 40%); the rest is system revenue.
- One global rule set (not per agent). Ranges may not overlap (`EXCLUDE`).
- The rule in force on the **transaction's business date** (`mfs.zone`) is used, and the charge
  and commission are stored on the transaction. A later rule change never alters an existing
  cash-out. Without a rule, cash-out fails with `NO_CASH_OUT_FEE_RULE`.

System accounts are seeded by the migration: `FLOAT` as a single account, and `FEE_REVENUE`,
`TAX_PAYABLE` and `BANK_PAYOUT_CLEARING` as a header plus 16 buckets each.

---

### 4.2 Common payment pipeline

`PaymentService.execute()`. Every money-moving request (float-in, cash-in, cash-out, P2P, P2M,
refund) runs these steps in **one DB transaction**:

```
 ┌──────────────────────────────────────────────────────────────────────────┐
 │ 1. idempotency.begin(key, sha256(payload))                               │
 │      new key       -> continue                                           │
 │      seen, same    -> return stored response / stored error  (replay)    │
 │      seen, differs -> 422 IDEMPOTENCY_KEY_REUSED                         │
 │ 2. txnId = UuidV7Generator.nextId()                                      │
 │ 3. Plan: resolve payer/payee accounts, validate      (flow-specific)     │
 │      validation error -> throw, whole transaction rolls back             │
 │ 4. SELECT ... FROM accounts WHERE id IN (payer, payee [, fee account])   │
 │      ORDER BY id FOR UPDATE                          (lock in id order)  │
 │ 5. Business checks on locked rows:                                       │
 │      account not ACTIVE        -> ACCOUNT_NOT_ACTIVE                     │
 │      balance < amount + fee    -> INSUFFICIENT_FUNDS                     │
 │      declined: INSERT transactions(status=FAILED), idempotency=FAILED,   │
 │                COMMIT, return 422  (retries get the same answer)         │
 │ 6. INSERT transactions(status=SUCCESS); DB trigger assigns ledger_seq    │
 │ 7. LedgerService.post(TRANSACTION, txnId):                               │
 │      D payer amount + fee, C payee amount [, C fee account fee]          │
 │      UPDATE accounts ... RETURNING balance   (ascending id order)        │
 │      INSERT ledger_entries (balance_after)                               │
 │ 8. INSERT outbox_events (<TYPE>_COMPLETED)                               │
 │ 9. idempotency.finish(COMPLETED, response JSON)                          │
 │ COMMIT  (deferred trigger re-checks the posting balances)                │
 └──────────────────────────────────────────────────────────────────────────┘
```

Only cash-out has a fee (and a fee account, the agent's `AGENT_FEE_PENDING`); for every other
flow fee = 0. `PaymentResponse` carries `amount` (what the payee receives), `fee` and
`totalAmount` (what the payer is debited).

**Validation errors vs. business declines**

| Kind             | Examples                                                            | Recorded?                                        | Retrying the same key     |
|------------------|---------------------------------------------------------------------|--------------------------------------------------|---------------------------|
| Validation error | unknown customer, same payer and payee, refund over cap, bad amount | No, rolled back                                  | Re-evaluated from scratch |
| Business decline | insufficient funds, frozen account                                  | Yes: FAILED transaction + FAILED idempotency row | Returns the same 422      |

---

### 4.3 Idempotency

`IdempotencyService`

- **Header:** `Idempotency-Key` (1–64 characters). Required on every money-moving endpoint.
- **Key scope:** `(client_type, client_id, idempotency_key)`. `client_type` is `CUSTOMER`,
  `MERCHANT`, `AGENT` or `SYSTEM`, so customer 5, merchant 5 and agent 5 never collide.
- **Payload check:** `request_hash` is the SHA-256 of a canonical payload string. Reusing a key
  with a different payload returns 422.
- **Concurrent duplicates:** the key row is inserted inside the payment transaction with
  `ON CONFLICT DO NOTHING`. A second request with the same key **blocks on the primary key**
  until the first finishes:
    - if the first commits, the second replays the stored response;
    - if the first rolls back, the second proceeds as if it were first.

  A crash can never leave an orphaned `IN_PROGRESS` row.
- **Expiry:** `expires_at` is 48 h. A daily job deletes expired keys. A retry after expiry is
  treated as a new request.

---

### 4.4 Agents: float-in, cash-in, cash-out

A cash agent swaps cash for e-money. Cash-in (customer gives cash, gets e-money) is free.
Cash-out (customer gets cash, gives e-money) is charged; the charge is shared between the agent
and the system by the daily agent settlement (4.8).

#### Float-in (admin)

`POST /api/v1/admin/agent-float` `{agentId, amount}`: issues e-money from `FLOAT` into an
agent's wallet (the agent bought float, e.g. by bank deposit). This is the only way e-money
enters the system.

|                    |                                      |
|--------------------|--------------------------------------|
| Idempotency client | `SYSTEM` / 0                         |
| Transaction        | `FLOAT_IN`, `agent_id` set           |
| Ledger             | **D** `FLOAT` · **C** `AGENT_WALLET` |
| Event              | `FLOAT_IN_COMPLETED`                 |

#### Cash-in (agent → customer, free)

`POST /api/v1/agents/{agentId}/cash-in` `{customerMsisdn, amount}`

1. The agent must be ACTIVE; the customer is found by MSISDN and must be ACTIVE.
2. Run the pipeline (4.2). The agent needs enough float, otherwise `INSUFFICIENT_FUNDS`.

|                    |                                                |
|--------------------|------------------------------------------------|
| Idempotency client | `AGENT` / agentId                              |
| Transaction        | `CASH_IN`, `agent_id` set, no fee              |
| Ledger             | **D** `AGENT_WALLET` · **C** customer `WALLET` |
| Event              | `CASH_IN_COMPLETED`                            |

#### Cash-out (customer → agent, charged)

`POST /api/v1/payments/cash-out` `{payerCustomerId, agentCode, amount}`

1. The customer and the agent (found by `agentCode`) must be ACTIVE.
2. Charge and commission from the cash-out fee rule (4.1):
   `fee = amount × fee_bps / 10000 + fixed_fee`, `agent_commission = fee × agent_share_bps / 10000`.
   Both are stored on the transaction row.
3. Run the pipeline (4.2). The customer needs `amount + fee`, otherwise `INSUFFICIENT_FUNDS`.

|                    |                                                                                                          |
|--------------------|----------------------------------------------------------------------------------------------------------|
| Idempotency client | `CUSTOMER` / payerCustomerId                                                                             |
| Transaction        | `CASH_OUT`, `agent_id`, `fee_amount`, `agent_commission` set (settleable for the agent)                  |
| Ledger             | **D** customer `WALLET` (amount + fee) · **C** `AGENT_WALLET` (amount) · **C** `AGENT_FEE_PENDING` (fee) |
| Event              | `CASH_OUT_COMPLETED`                                                                                     |

The **base amount** reaches the agent's wallet at once (the agent has paid out the cash). The **charge** waits in
`AGENT_FEE_PENDING` until settlement. Example with 1.85% and a 40% agent
share: a 1000.00 cash-out debits the customer 1018.50, credits the agent 1000.00 now, and holds
18.50, which settlement splits into 7.40 commission (to `AGENT_WALLET`) and 11.10 revenue (to
`FEE_REVENUE`).

---

### 4.5 P2P transfer

`POST /api/v1/payments/p2p`

1. The payer must be an ACTIVE customer. The payee is found by MSISDN and must be ACTIVE.
2. Payer and payee must be different wallets.
3. Run the pipeline (4.2).

|                    |                                             |
|--------------------|---------------------------------------------|
| Idempotency client | `CUSTOMER` / payerCustomerId                |
| Transaction        | `P2P` (not settleable)                      |
| Ledger             | **D** payer `WALLET` · **C** payee `WALLET` |
| Event              | `P2P_COMPLETED`                             |

---

### 4.6 P2M merchant payment

`POST /api/v1/payments/p2m`

1. The payer must be an ACTIVE customer. The merchant is found by `merchantCode` and must be
   ACTIVE.
2. The payee is a **pending bucket** chosen with `pickBucket(buckets, txnId)`.

`txn_ref` is the type, the business date of the id (in `mfs.zone`), and 12 Crockford base32
characters from the id's random bits, for example `P2M20261202K7Q3M9X1A2BC`.

3. Run the pipeline (4.2).

|             |                                                        |
|-------------|--------------------------------------------------------|
| Transaction | `P2M`, `merchant_id` set (settleable)                  |
| Ledger      | **D** payer `WALLET` · **C** `MERCHANT_PENDING` bucket |
| Event       | `P2M_COMPLETED`                                        |

The merchant sees the money as *pending* until the settlement run moves it to
`MERCHANT_AVAILABLE`.

---

### 4.7 Refund

`POST /api/v1/merchants/{merchantId}/refunds`

1. `SELECT ... FOR UPDATE` on the original transaction, by id, so one partition is read. This
   serializes concurrent refunds of the same sale.
2. The original must be a `SUCCESS` `P2M` belonging to **this** merchant. Otherwise:
   `NOT_REFUNDABLE`.
3. `amount <= original.amount − SUM(successful refunds of it)`. Otherwise:
   `REFUND_EXCEEDS_ORIGINAL`. Partial refunds are allowed.
4. The payer is a pending bucket. The payee is the original payer's wallet.
5. Run the pipeline (4.2). The bucket allows negative balances, so the refund works even if the
   sale was already settled.

|                    |                                                           |
|--------------------|-----------------------------------------------------------|
| Idempotency client | `MERCHANT` / merchantId                                   |
| Transaction        | `REFUND`, `related_txn_id` = original (settleable)        |
| Ledger             | **D** `MERCHANT_PENDING` bucket · **C** customer `WALLET` |
| Event              | `REFUND_COMPLETED`                                        |

The refund is netted against the merchant's sales in the next settlement run (see HELD in 4.8).

---

### 4.8 Daily settlement

`SettlementService` (orchestrator), `MerchantSettler` (one merchant) and `AgentSettler` (one
agent's cash-out charges, see [Agent settlement](#agent-settlement) below).

- **Trigger:** cron `mfs.settlement.cron` (default 02:30 Asia/Dhaka), or
  `POST /api/v1/settlement/runs/{date}`.

#### How settled transactions are tracked

Settlement **never writes to `transactions`**. A *settleable* transaction is a `P2M` or
`REFUND` with status `SUCCESS` (or `REVERSED`). Each non-HELD `merchant_settlements` row covers
the merchant's settleable transactions with `from_seq < ledger_seq <= to_seq`, and the next one
starts at its `to_seq`. So "is transaction T settled, and by which settlement?" is answered by
the merchant's ranges.

The naive form of this design can lose money. `ledger_seq` is drawn at insert, not at commit,
so a payment could take seq 100, commit late, and land behind a range that already ended at 105.
These rules make that impossible:

| # | Rule                                                                                                                                                                                                                                                      | Enforced by                                                              |
|---|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------|
| 1 | A settleable row's `ledger_seq` is drawn only while its DB transaction holds a lock on one of the merchant's pending buckets, kept until commit. The trigger also rejects a P2M/REFUND that doesn't use a pending bucket of its merchant.                 | `trg_txn_assign_seq` (DB)                                                |
| 2 | The settler first locks **all** the merchant's pending buckets. That waits for every in-flight payment/refund of the merchant and blocks new ones, so every row it reads is final, and any later row gets a larger `ledger_seq` than anything it settles. | `MerchantSettler` + rule 1 + `ledger_seq` being `CACHE 1`                |
| 3 | Ranges of a merchant never overlap and never leave a gap; they are immutable.                                                                                                                                                                             | `EXCLUDE` constraint, `trg_ms_contiguous`, `trg_ms_range_immutable` (DB) |
| 4 | Under the same locks, the pending buckets must hold exactly the net of the merchant's rows after its last range. Otherwise that merchant fails (and nothing moves) instead of settling a wrong amount.                                                    | `MerchantSettler` self-check                                             |

The price of rule 2: payments to a merchant wait while that merchant's settlement transaction
runs (one index-only aggregate plus the ledger posting).

#### Step 0: create or resume the run

```
INSERT INTO settlement_runs (settlement_date, cutoff_at = now() − safety_lag)
ON CONFLICT (settlement_date) DO NOTHING
```

- There is one run per date. A rerun **reuses the original cutoff**, so it can never widen
  the window.
- A `COMPLETED` run is a no-op. `PARTIAL`, `FAILED` and `RUNNING` runs are resumed.

#### Step 1: candidate merchants

Merchants whose pending buckets hold a non-zero balance (unsettled sales, refunds, carried HELD
debt), plus merchants with settleable rows in the last two days (this catches sets that net to
zero). This is only a hint: the settler finds the exact rows under its locks, and a merchant
that is skipped keeps its rows for a later run.

Agent candidates are found the same way: agents whose `AGENT_FEE_PENDING` is non-zero, plus
agents with cash-outs in the last two days.

#### Step 2: per merchant, in its own DB transaction, in parallel

A failure affects only that merchant. `mfs.settlement.parallelism` merchants are settled at a
time. Shared system accounts are bucketed by merchant (see section 2), so workers rarely wait
on each other's rows.

**Merchant cutoff by settlement cycle** (zone `mfs.zone`):

| Cycle | Settles transactions created before |
|-------|-------------------------------------|
| `T+0` | `cutoff_at`                         |
| `T+1` | start of `settlement_date`          |
| `T+2` | start of `settlement_date − 1 day`  |

The merchant cutoff is never later than `cutoff_at`.

**a. Barrier:** `SELECT … FROM accounts WHERE <merchant's pending buckets> ORDER BY id FOR UPDATE`.
The sum of these balances is `pending`. If a `merchant_settlements` row already exists for (merchant, date) →
`ALREADY_SETTLED`.

**b. Last range:** `from_seq` = `to_seq` of the merchant's latest non-HELD settlement (0 if
none). Rows after it are newer than that settlement's cutoff or were inserted after it ran, so
`scan_from` = that cutoff − 1 day (merchant creation − 1 day for the first settlement) bounds
their ids and prunes older partitions.

**c. Range end:** `to_seq` = the largest `ledger_seq` of a settleable row after `from_seq`
created before the merchant cutoff. If there is none → `NOTHING_TO_SETTLE`.

**d. Totals:** one index-only aggregate over all rows after `from_seq`, grouped by pending
bucket and by `ledger_seq <= to_seq` (due) or not.

**e. Self-check:** Σ (P2M − REFUND) over all of them must equal `pending` (rule 4).

**f. Compute** on the due rows (`FeeCalculator`, rounded once per merchant-day, half-up to 2 dp)

```
gross   = Σ P2M amounts                   sales = count of P2M
refund  = Σ REFUND amounts
fee     = gross × mdr_bps / 10000 + fixed_fee × sales
tax     = fee × tax_bps / 10000
reserve = max(0, gross − refund − fee − tax) × reserve_bps / 10000
net     = gross − refund − fee − tax − reserve
```

The MDR fee is charged on gross sales and is not given back on refunds.

**g. Negative net → HELD**

If `net < 0` (refunds and fees exceed the sales): insert `merchant_settlements(status = HELD)`
with the range it looked at, post **nothing**, emit `SETTLEMENT_HELD`. A HELD row doesn't
consume its range, so the next run nets the debt against new sales.

**h. Record** `merchant_settlements(status = POSTED, from_seq, to_seq, cutoff_at, scan_from)`.

**i. Post the ledger** (`source_type = SETTLEMENT`)

| Leg                                             | Amount                                                                            |
|-------------------------------------------------|-----------------------------------------------------------------------------------|
| **D** each pending bucket                       | that bucket's (sales − refunds). If negative, the bucket is **credited** instead. |
| **C** `MERCHANT_AVAILABLE`                      | net                                                                               |
| **C** `FEE_REVENUE` bucket `merchant_id mod 16` | fee                                                                               |
| **C** `TAX_PAYABLE` bucket `merchant_id mod 16` | tax                                                                               |
| **C** `MERCHANT_RESERVE`                        | reserve                                                                           |

**j. Payout sweep** (`PayoutService.sweepIfEligible`). See 4.9.

**k. Event:** `SETTLEMENT_POSTED`.

#### Step 3: finalise the run

- Counters and totals are recomputed from `merchant_settlements` and `agent_settlements`
  (`agents_done`, `agents_failed`, `agent_charge_total`), so they stay correct across reruns.
- Status is `COMPLETED`, or `PARTIAL` if any merchant or agent failed. Fix the cause (for example, add
  the missing fee rule) and rerun the same date; only the remaining merchants are processed.

#### Step 4: reconcile

See 4.10. If any check fails, the run status becomes `FAILED`.

#### Worked example

Merchant with 1.50% MDR, 2.00 fixed fee per sale, 15% tax on the fee and a 10% reserve.
Sales of 1000 + 500 + 250, and a refund of 100.

```
gross 1750.00   refund 100.00
fee     = 26.25 + 3×2.00          = 32.25
tax     = 32.25 × 15%             =  4.84
reserve = (1750−100−32.25−4.84) × 10% = 161.29
net     = 1612.91 − 161.29        = 1451.62
```

#### merchant_settlements status

```
POSTED ──sweep──> PAYOUT_PENDING ──bank confirms──> PAID
   ^                    │
   └──payout cancelled──┘
HELD   (nothing posted; its range isn't consumed and rolls into the next run)
```

#### Agent settlement

`AgentSettler`, run inside the same daily run and worker pool as the merchants. It distributes
the cash-out charges held in each agent's `AGENT_FEE_PENDING`. Agents settle **T+0**: every
cash-out created before the run cutoff.

It uses the same range mechanism as merchants. An `agent_settlements` row covers the agent's
successful `CASH_OUT` rows with `from_seq < ledger_seq <= to_seq`.

| # | Rule                                                                                                                                                                 | Enforced by                                             |
|---|----------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------|
| 1 | A `CASH_OUT` draws its `ledger_seq` while holding the agent's `AGENT_FEE_PENDING` lock. The trigger also rejects a cash-out that doesn't pay the agent's own wallet. | `trg_txn_assign_seq` (DB)                               |
| 2 | The settler locks the agent's `AGENT_WALLET` and `AGENT_FEE_PENDING` first (in id order, the same order a cash-out uses, so the two can't deadlock).                 | `AgentSettler`                                          |
| 3 | Ranges are contiguous, non-overlapping and append-only.                                                                                                              | `EXCLUDE`, `trg_as_contiguous`, `trg_as_no_update` (DB) |
| 4 | Under the lock, `AGENT_FEE_PENDING` must equal Σ `fee_amount` of the agent's cash-outs after its last range; otherwise that agent fails and nothing moves.           | `AgentSettler` self-check                               |

Steps per agent (one DB transaction):

1. Lock the agent's two accounts; return `ALREADY_SETTLED` if `(agent, date)` exists.
2. `from_seq` = the last range's `to_seq`; `to_seq` = the last cash-out before the cutoff.
3. Sum `amount`, `fee_amount` and `agent_commission` of the due rows; run the self-check.
4. Insert `agent_settlements(txn_count, cash_out_amount, charge_amount, agent_commission,
   system_amount, from_seq, to_seq, ...)`, with `charge = agent_commission + system_amount`
   enforced by a CHECK.
5. Post (`source_type = SETTLEMENT`):

| Leg                                          | Amount                    |
|----------------------------------------------|---------------------------|
| **D** `AGENT_FEE_PENDING`                    | Σ charges                 |
| **C** `AGENT_WALLET`                         | Σ agent commissions       |
| **C** `FEE_REVENUE` bucket `agent_id mod 16` | Σ charges − Σ commissions |

6. Event: `AGENT_SETTLEMENT_POSTED`.

The commission is the sum of the commissions fixed on each cash-out, not a percentage of the
day's total, so it always matches what each transaction promised. Charges are never negative,
so there is no HELD state.

---

### 4.9 Payout

`PayoutService`, `BankGateway` (stubbed by `StubBankGateway`)

#### Creation: inside the settlement transaction

Conditions (all must hold):

- The merchant is `ACTIVE` and has bank details.
- The `MERCHANT_AVAILABLE` balance is > 0 and ≥ `min_payout_amount`.

Then:

1. Insert into `payouts` with `amount = the whole available balance`. This includes amounts
   carried over from days below the minimum and amounts returned by cancelled payouts.
2. Post (`source_type = PAYOUT`): **D** `MERCHANT_AVAILABLE` · **C** `BANK_PAYOUT_CLEARING`
   bucket `merchant_id mod 16`. The money is reserved immediately, so it can't be swept twice.
3. Every `POSTED` settlement of the merchant becomes `PAYOUT_PENDING` with `payout_id` set.
4. Emit `PAYOUT_CREATED`.

If the conditions are not met, the money stays in `MERCHANT_AVAILABLE` and is swept by a later
settlement.

#### Worker: `processDue()`

Triggered every `mfs.payout.poll-delay`, or by `POST /api/v1/payouts/process`.

```
claim (tx 1): SELECT due payouts FOR UPDATE SKIP LOCKED
              CREATED / FAILED (due) -> SENT, attempt_count+1   (will be submitted)
              SENT past its deadline -> SENT                      (will be polled)
call bank   : outside any DB transaction; idempotent on payouts.id
apply (tx 2): only if the payout is still SENT
   CONFIRMED -> CONFIRMED, bank_reference; settlements -> PAID; PAYOUT_CONFIRMED
   PENDING   -> stay SENT, poll again after poll-delay
   REJECTED  -> attempts < max: FAILED, retry after retry-backoff
                attempts = max: CANCELLED
                  ledger: D BANK_PAYOUT_CLEARING (same bucket) · C MERCHANT_AVAILABLE
                  settlements -> POSTED, payout_id = NULL; PAYOUT_CANCELLED
   bank call throws -> stay SENT; status is queried after sent-timeout
```

```
CREATED ─> SENT ─┬─> CONFIRMED
                 ├─> SENT (pending, polled)
                 └─> FAILED ─> SENT ... ─> CANCELLED (funds back to AVAILABLE)
```

A crash between the bank call and recording its result leaves the payout `SENT`. The next pass
asks the bank for its status (`BankGateway.status(payoutId)`), so a payout is never sent twice
blindly.

---

### 4.10 Reconciliation

`ReconciliationService`

After every run, these checks are computed in a single **REPEATABLE READ** snapshot, so
concurrent payments can't cause false mismatches. Results are written to
`reconciliation_reports`. HELD settlements are excluded. Every read is bounded to the run (see the partitioning table in
section 3), so the cost doesn't grow with history.

| Check                               | Expected                                                  | Actual                                                                                                                         |
|-------------------------------------|-----------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `PENDING_DECREASE_EQ_SETTLED`       | Σ(P2M − REFUND) of settled transactions                   | Σ(D − C) of SETTLEMENT entries on pending buckets                                                                              |
| `GROSS_EQ_NET_PLUS_DEDUCTIONS`      | Σ(gross − refund)                                         | Σ(net + fee + tax + reserve)                                                                                                   |
| `NET_EQ_AVAILABLE_CREDIT`           | Σ net                                                     | Σ SETTLEMENT credits to `MERCHANT_AVAILABLE`                                                                                   |
| `SETTLEMENT_LEDGER_BALANCED`        | Σ D of SETTLEMENT entries (merchant + agent)              | Σ C of SETTLEMENT entries                                                                                                      |
| `TXN_COUNT_MATCH`                   | Σ txn_count                                               | count of transactions in the run's settled ranges                                                                              |
| `AGENT_PENDING_DECREASE_EQ_SETTLED` | Σ `fee_amount` of the cash-outs in the run's agent ranges | Σ(D − C) of SETTLEMENT entries on `AGENT_FEE_PENDING`                                                                          |
| `AGENT_COMMISSION_EQ_WALLET_CREDIT` | Σ `agent_commission` of those cash-outs                   | Σ SETTLEMENT credits to `AGENT_WALLET`                                                                                         |
| `AGENT_TXN_COUNT_MATCH`             | Σ agent txn_count                                         | count of cash-outs in the run's agent ranges                                                                                   |
| `ACCOUNT_BALANCE_EQ_LEDGER`         | 0                                                         | number of the run's merchant and agent accounts whose balance ≠ checkpoint + entries since it (mismatches listed in `details`) |

**Incremental balance check.** Replaying every account's full ledger each night would read
billions of rows within months. Instead, `ledger_checkpoints` stores, per account, the last
verified `(ledger_seq, balance)`. The check computes `checkpoint.balance + Σ entries with
ledger_seq > checkpoint.ledger_seq` and compares it with the stored balance:

- An account's entries are written under its row lock, so in the snapshot the visible entries
  are a prefix of its `ledger_seq` order. The new checkpoint is therefore exact.
- Entries after a checkpoint can't predate it by more than a transaction's lifetime. A one-day
  `created_at` margin lets the read prune older partitions.
- Accounts without a checkpoint are replayed in full once.
- Matching accounts get a new checkpoint. A mismatching account keeps its old one, so it stays
  reported until it is fixed.
- `ledger_checkpoints` has no foreign key to `accounts` on purpose. The upsert runs in the
  REPEATABLE READ snapshot, and an FK check there fails with a serialization error whenever the
  account was updated after the snapshot (for example an agent wallet during a cash-in).

**Bank statement check:** `POST /api/v1/settlement/runs/{date}/bank-statement` with
`{ "total": ..., "fileRef": ... }`. It compares the statement total with Σ of the run's
`CONFIRMED` payouts and records `BANK_FILE_MATCH`.

---

### 4.11 Maintenance jobs

`MaintenanceJobs`

| Job                 | When                                          | What                                                                                                                                                                                                                                        |
|---------------------|-----------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Partition creation  | at startup and daily (`mfs.maintenance.cron`) | `ensure_daily_partitions()` creates one partition per UTC day for `transactions` (UUIDv7 bounds) and `ledger_entries` (timestamp bounds), from yesterday to `partition-days-ahead` days ahead. Safe to run concurrently from several nodes. |
| Idempotency cleanup | daily                                         | `DELETE FROM idempotency_keys WHERE expires_at < now()`                                                                                                                                                                                     |

---

## 5. API reference

Base path: `/api/v1`. Errors are returned as RFC 7807 `ProblemDetail` with a `code` property.

### Payments: `PaymentController`

| Method | Path                              | Header            | Body                                      | Result                                |
|--------|-----------------------------------|-------------------|-------------------------------------------|---------------------------------------|
| POST   | `/payments/p2p`                   | `Idempotency-Key` | `{payerCustomerId, payeeMsisdn, amount}`  | 201 `PaymentResponse`                 |
| POST   | `/payments/p2m`                   | `Idempotency-Key` | `{payerCustomerId, merchantCode, amount}` | 201 `PaymentResponse`                 |
| POST   | `/merchants/{merchantId}/refunds` | `Idempotency-Key` | `{originalTransactionId, amount}`         | 201 `PaymentResponse`                 |
| POST   | `/payments/cash-out`              | `Idempotency-Key` | `{payerCustomerId, agentCode, amount}`    | 201 `PaymentResponse`                 |
| POST   | `/agents/{agentId}/cash-in`       | `Idempotency-Key` | `{customerMsisdn, amount}`                | 201 `PaymentResponse`                 |
| POST   | `/admin/agent-float`              | `Idempotency-Key` | `{agentId, amount}`                       | 201 `PaymentResponse`                 |
| GET    | `/accounts/{accountId}`           | –                 | –                                         | account with its balance              |
| GET    | `/accounts/{accountId}/entries`   | –                 | –                                         | latest 100 ledger entries (statement) |

`PaymentResponse`:

```json
{
  "transactionId": "01a235c3-479a-7ad9-b4d2-6a0215d392ad", "txnRef": "CASH_OUT20261203K7Q3M9X1A2BC", "txnType": "CASH_OUT",
  "status": "SUCCESS", "amount": 1000.00, "fee": 18.50, "totalAmount": 1018.50, "currency": "BDT",
  "payerAccountId": 5, "payeeAccountId": 79, "merchantId": null, "agentId": 1,
  "relatedTransactionId": null, "createdAt": "2026-12-03T15:35:12.3387Z"
}
```

### Balances: `BalanceController`

Read-only lookups by owner, so callers don't need internal account ids. Each one is a single SQL
statement and takes no locks. A merchant's three figures come from one snapshot, so they add up
even while a settlement is moving money between them.

| Method | Path                              | Result            | 404                  |
|--------|-----------------------------------|-------------------|----------------------|
| GET    | `/customers/{customerId}/balance` | `CustomerBalance` | `CUSTOMER_NOT_FOUND` |
| GET    | `/merchants/{merchantId}/balance` | `MerchantBalance` | `MERCHANT_NOT_FOUND` |
| GET    | `/agents/{agentId}/balance`       | `AgentBalance`    | `AGENT_NOT_FOUND`    |

```json
{
  "customerId": 1,
  "msisdn": "01711000001",
  "walletAccountId": 5,
  "currency": "BDT",
  "balance": 3749.25,
  "accountStatus": "ACTIVE"
}
```

```json
{
  "merchantId": 1,
  "merchantCode": "SHOP1",
  "currency": "BDT",
  "pending": 1000.00,
  "available": 0.00,
  "reserve": 0.00,
  "total": 1000.00
}
```

| Field       | Meaning                                                                                                         |
|-------------|-----------------------------------------------------------------------------------------------------------------|
| `pending`   | Σ of the `MERCHANT_PENDING` buckets: unsettled sales minus refunds. Can be negative (refunds after settlement). |
| `available` | `MERCHANT_AVAILABLE`: settled, waiting for payout (e.g. below `min_payout_amount`).                             |
| `reserve`   | `MERCHANT_RESERVE`: rolling hold.                                                                               |
| `total`     | `pending + available + reserve`                                                                                 |

```json
{
  "agentId": 1,
  "agentCode": "AG1",
  "walletAccountId": 79,
  "currency": "BDT",
  "balance": 6000.00,
  "accountStatus": "ACTIVE",
  "unsettledCharges": 18.50,
  "pendingCommission": 7.40
}
```

| Field               | Meaning                                                                                                                       |
|---------------------|-------------------------------------------------------------------------------------------------------------------------------|
| `balance`           | `AGENT_WALLET`: the agent's e-money float, available for cash-ins                                                             |
| `unsettledCharges`  | `AGENT_FEE_PENDING`: cash-out charges collected since the last agent settlement                                               |
| `pendingCommission` | The agent's share of those charges (Σ `agent_commission` after the last settled range); credited to `balance` by the next run |

### Onboarding: `OnboardingController`

| Method | Path                        | Body                                                                                                                             |
|--------|-----------------------------|----------------------------------------------------------------------------------------------------------------------------------|
| POST   | `/customers`                | `{msisdn, fullName, kycLevel?}`                                                                                                  |
| POST   | `/merchants`                | `{merchantCode, legalName, settlementCycle?, payoutBankCode?, payoutAccountNo?, minPayoutAmount?, reserveBps?, pendingBuckets?}` |
| POST   | `/merchants/{id}/fee-rules` | `{effectiveFrom, effectiveTo?, mdrBps, fixedFee?, taxBps?}`                                                                      |
| POST   | `/agents`                   | `{agentCode, msisdn, name}` → `{agentId, agentCode, walletAccountId, feePendingAccountId}`                                       |
| POST   | `/admin/cash-out-fee-rules` | `{effectiveFrom, effectiveTo?, feeBps, fixedFee?, agentShareBps}`                                                                |

### Settlement and payouts: `SettlementController`

| Method | Path                                           | Purpose                                          |
|--------|------------------------------------------------|--------------------------------------------------|
| POST   | `/settlement/runs/{yyyy-MM-dd}`                | Run or resume settlement for a date (idempotent) |
| GET    | `/settlement/runs/{yyyy-MM-dd}`                | Run status and reconciliation reports            |
| POST   | `/settlement/runs/{yyyy-MM-dd}/bank-statement` | `{total, fileRef}` → `BANK_FILE_MATCH` check     |
| POST   | `/payouts/process`                             | Run one payout-worker pass                       |

### End-to-end example

```bash
U=localhost:8080/api/v1; J='Content-Type: application/json'

curl -X POST $U/customers -H "$J" -d '{"msisdn":"01711000001","fullName":"Rahim"}'
curl -X POST $U/customers -H "$J" -d '{"msisdn":"01711000002","fullName":"Karim"}'
curl -X POST $U/merchants -H "$J" -d '{"merchantCode":"SHOP1","legalName":"Shop One",
  "settlementCycle":"T+0","payoutBankCode":"BRAC","payoutAccountNo":"123","reserveBps":500}'
curl -X POST $U/merchants/1/fee-rules -H "$J" -d '{"effectiveFrom":"2026-01-01","mdrBps":150,"taxBps":1500}'
curl -X POST $U/agents -H "$J" -d '{"agentCode":"AG1","msisdn":"01811000001","name":"Agent One"}'
curl -X POST $U/admin/cash-out-fee-rules -H "$J" -d '{"effectiveFrom":"2026-01-01","feeBps":185,"agentShareBps":4000}'

curl -X POST $U/admin/agent-float   -H "$J" -H 'Idempotency-Key: f-1'  -d '{"agentId":1,"amount":10000}'
curl -X POST $U/agents/1/cash-in    -H "$J" -H 'Idempotency-Key: ci-1' -d '{"customerMsisdn":"01711000001","amount":5000}'
curl -X POST $U/payments/p2p    -H "$J" -H 'Idempotency-Key: p-1'  -d '{"payerCustomerId":1,"payeeMsisdn":"01711000002","amount":250.75}'
curl -X POST $U/payments/p2m    -H "$J" -H 'Idempotency-Key: m-1'  -d '{"payerCustomerId":1,"merchantCode":"SHOP1","amount":1200}'
curl -X POST $U/merchants/1/refunds -H "$J" -H 'Idempotency-Key: r-1' -d '{"originalTransactionId":"01a235c3-479a-7ad9-b4d2-6a0215d392ad","amount":200}'

curl -X POST $U/payments/cash-out   -H "$J" -H 'Idempotency-Key: co-1' -d '{"payerCustomerId":1,"agentCode":"AG1","amount":1000}'

curl $U/customers/1/balance       # 2730.75 (5000 − 250.75 − 1200 + 200 − 1018.50)
curl $U/merchants/1/balance       # pending 1000.00 (1200 sale − 200 refund)
curl $U/agents/1/balance          # balance 6000.00 (10000 − 5000 + 1000), unsettledCharges 18.50, pendingCommission 7.40

curl -X POST $U/settlement/runs/$(TZ=Asia/Dhaka date +%F)   # merchant net 930.33; agent +7.40, FEE_REVENUE +11.10; all checks pass
curl -X POST $U/payouts/process                              # payout CONFIRMED, settlement PAID
```

---

## 6. Error codes

| HTTP | code                                                                                                                                                                                                                                              | Meaning                                                |
|------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------|
| 400  | `VALIDATION_FAILED`                                                                                                                                                                                                                               | Bean validation failed or a required header is missing |
| 404  | `CUSTOMER_NOT_FOUND`, `PAYEE_NOT_FOUND`, `MERCHANT_NOT_FOUND`, `AGENT_NOT_FOUND`, `TRANSACTION_NOT_FOUND`, `ACCOUNT_NOT_FOUND`, `RUN_NOT_FOUND`                                                                                                   | Unknown entity                                         |
| 409  | `CUSTOMER_EXISTS`, `MERCHANT_EXISTS`, `AGENT_EXISTS`, `FEE_RULE_OVERLAP`, `REQUEST_IN_PROGRESS`, `CONSTRAINT_VIOLATION`                                                                                                                           | Conflict                                               |
| 422  | `INSUFFICIENT_FUNDS`, `ACCOUNT_NOT_ACTIVE`                                                                                                                                                                                                        | Business decline (recorded; replayed on retry)         |
| 422  | `INVALID_AMOUNT`, `INVALID_IDEMPOTENCY_KEY`, `IDEMPOTENCY_KEY_REUSED`, `SAME_ACCOUNT`, `CUSTOMER_NOT_ACTIVE`, `MERCHANT_NOT_ACTIVE`, `NOT_REFUNDABLE`, `REFUND_EXCEEDS_ORIGINAL`, `CURRENCY_MISMATCH`, `AGENT_NOT_ACTIVE`, `NO_CASH_OUT_FEE_RULE` | Validation error (not recorded)                        |

---

## 7. Configuration

`src/main/resources/application.yaml`

| Property                               | Default        | Meaning                                                                                                                      |
|----------------------------------------|----------------|------------------------------------------------------------------------------------------------------------------------------|
| `mfs.zone`                             | `Asia/Dhaka`   | Business-day boundaries for T+n and for job cron schedules                                                                   |
| `mfs.currency`                         | `BDT`          | Currency of the accounts                                                                                                     |
| `mfs.scheduling.enabled`               | `true`         | Enables the settlement, payout and maintenance schedules                                                                     |
| `mfs.settlement.safety-lag`            | `60s`          | `cutoff_at = now() − lag`                                                                                                    |
| `mfs.settlement.cron`                  | `0 30 2 * * *` | Daily settlement time                                                                                                        |
| `mfs.settlement.parallelism`           | `4`            | Merchants and agents settled concurrently. Each holds one DB connection, so keep it below the pool size (Hikari default 10). |
| `mfs.payout.poll-delay`                | `30s`          | Worker interval, and the poll interval for pending bank results                                                              |
| `mfs.payout.batch-size`                | `50`           | Payouts claimed per pass                                                                                                     |
| `mfs.payout.max-attempts`              | `5`            | Submissions allowed before CANCELLED                                                                                         |
| `mfs.payout.retry-backoff`             | `5m`           | Delay after a rejection                                                                                                      |
| `mfs.payout.sent-timeout`              | `10m`          | After this long in SENT, ask the bank for status                                                                             |
| `mfs.payout.stub-mode`                 | `CONFIRMED`    | Stub bank behaviour: `CONFIRMED` / `PENDING` / `REJECTED`                                                                    |
| `mfs.maintenance.partition-days-ahead` | `7`            | Daily (UTC) partitions created ahead of time                                                                                 |

---

## 8. Running and testing

**Requirements:** JDK 25 and PostgreSQL 18+. The default datasource is
`localhost:5435/mfs_db` with user `postgres`.

```bash
export JAVA_HOME=~/.jdks/temurin-25.0.5.1
./mvnw spring-boot:run        # Flyway migrates mfs_db on startup
./mvnw test                   # integration tests use the mfs_test database
```

**Test setup:**

- Integration tests (`IntegrationTest` subclasses) use profile `test` and database `mfs_test`.
- Before each test the schema is rebuilt with Flyway clean + migrate.
- In tests, scheduling is off and the safety lag is 0.

| Test class            | Covers                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
|-----------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `PaymentFlowTest`     | P2P and replay; key reuse; insufficient-funds replay; decimal validation; 25 concurrent payments against a balance for 10 (no overdraw, bucket spread); concurrent duplicate keys execute once; refund cap; cross-merchant refund rejected; immutability triggers                                                                                                                                                                                                                                                                                                                                                  |
| `SettlementFlowTest`  | Fee/tax/reserve/net maths, payout, bank check and idempotent rerun; T+1 cutoff; late transactions roll to the next run; refund after settlement → HELD → netted; below-minimum carry-over swept later; reject → retry → cancel with funds returned; PENDING polled to CONFIRMED; missing fee rule → PARTIAL → fixed and rerun; 20 merchants settled in parallel across fee buckets; checkpoint-based balance check catches drift                                                                                                                                                                                   |
| `SettlementRangeTest` | A payment in flight during settlement is waited for and settled; a row inserted while the settler holds the buckets blocks and gets a larger `ledger_seq`; settlement never writes a `transactions` row (`xmax = 0`) and ranges chain; DB rejects range gaps, overlaps and edits; P2M must use the merchant's pending bucket; a pending-balance mismatch fails the merchant and moves nothing                                                                                                                                                                                                                      |
| `PartitioningTest`    | SQL `uuidv7_floor` = `UuidV7Generator.lowerBound`; a transaction lands in its UTC-day partition and an id lookup scans one partition; refund id must exceed its original's; unbalanced posting rejected at commit; partition creation is idempotent                                                                                                                                                                                                                                                                                                                                                                |
| `BalanceQueryTest`    | Customer and merchant balance endpoints over HTTP (MockMvc): wallet after a payment; merchant pending after sale + refund, then available/reserve after settlement with an unchanged total; 404 codes for unknown owners                                                                                                                                                                                                                                                                                                                                                                                           |
| `AgentFlowTest`       | Float-in and free cash-in (replay, agent float limit); cash-out debits base + charge, credits the agent's base at once, settlement splits the charge (commission to agent, rest to `FEE_REVENUE`), rerun no-op, next range chains; customer needs amount + charge; fixed charge / zero agent share; no fee rule; unknown / suspended agent; 10 concurrent cash-outs at one agent; cash-outs racing a settlement run are settled exactly once without deadlock; `AGENT_FEE_PENDING` drift fails the agent; DB rejects a cash-out not paying the agent wallet and fees on other types; all agent endpoints over HTTP |
| `FeeCalculatorTest`   | Arithmetic and half-up rounding                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `UuidV7GeneratorTest` | Version/variant; strictly increasing in PostgreSQL order over 100k ids; timestamp and lower bound                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |

Test customers are funded the production way: `IntegrationTest.customer(balance)` floats a
per-test funding agent and cashes in from it.

Every integration scenario ends with `assertLedgerConsistent()`, which checks
Σ balances = 0 and balance = ledger replay for every account.

---

## 9. Database integrity guards

These are enforced by PostgreSQL itself, independently of the application.

| Guard                                                                         | Rule                                                                                                                                                                                                                                                                    |
|-------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `trg_ledger_no_update`, `trg_ledger_no_truncate`                              | `ledger_entries` rejects UPDATE, DELETE and TRUNCATE                                                                                                                                                                                                                    |
| `trg_txn_guard`, `trg_txn_no_truncate`                                        | `transactions` rejects DELETE and TRUNCATE. Every column is immutable except status SUCCESS → REVERSED.                                                                                                                                                                 |
| `trg_txn_assign_seq`                                                          | Assigns `ledger_seq` after locking the merchant's pending bucket (P2M/REFUND, which must use a pending bucket of its merchant) or the agent's `AGENT_FEE_PENDING` (CASH_OUT, which must pay the agent's wallet); settlement barrier, see 4.8                            |
| `agent_settlements` EXCLUDE, `trg_as_contiguous`, `trg_as_no_update`          | An agent's settled `ledger_seq` ranges never overlap, never leave a gap, and never change                                                                                                                                                                               |
| `merchant_settlements` EXCLUDE, `trg_ms_contiguous`, `trg_ms_range_immutable` | A merchant's settled `ledger_seq` ranges never overlap, never leave a gap, and never change                                                                                                                                                                             |
| `trg_ledger_balanced`                                                         | Deferred constraint trigger: the legs a DB transaction writes for each `(source_type, source_id)` group must balance at COMMIT                                                                                                                                          |
| `accounts` CHECKs                                                             | Non-negative unless `allow_negative`. Owner type must match account type. Buckets must have a parent.                                                                                                                                                                   |
| `transactions` CHECKs                                                         | P2M and REFUND need `merchant_id`; a refund needs `related_txn_id`. FLOAT_IN / CASH_IN / CASH_OUT need `agent_id`. Only CASH_OUT may carry `fee_amount`, and `0 ≤ agent_commission ≤ fee_amount`. The id is a UUIDv7, and a refund's id is greater than its original's. |
| `agent_settlements` CHECKs                                                    | `charge = agent_commission + system_amount`, all ≥ 0. Unique per (agent, date).                                                                                                                                                                                         |
| `cash_out_fee_rules` EXCLUDE                                                  | No overlapping date ranges                                                                                                                                                                                                                                              |
| `merchant_settlements` CHECKs                                                 | `net = gross − refund − fee − tax − reserve`. Net ≥ 0 unless HELD. `payout_id` is set ⇔ PAYOUT_PENDING/PAID. Unique per (merchant, date).                                                                                                                               |
| `merchant_fee_rules` EXCLUDE                                                  | No overlapping date ranges per merchant                                                                                                                                                                                                                                 |

---

## 10. Known limitations

- **Authentication:** none. `payerCustomerId` comes from the request body; in production it
  must come from the authenticated principal.
- **Not implemented:** reversal flow (`REVERSAL` type), reserve release, KYC/velocity limits.
- **Cash-out confirmation:** cash-out is a single customer request. A real flow adds an agent
  confirmation / customer PIN step, and agents usually settle float with the bank (float-out).
- **Cash-out charges:** one global fee rule set (no per-agent or tiered rates, no tax on the
  charge). As with merchant fee rules, an open-ended rule can't be closed through the API yet.
- **Agents settle T+0 only.** While an agent is settled its wallet is locked, so its cash-ins
  and cash-outs wait for that short transaction.
- **Agent wallets are not bucketed:** every cash-in / cash-out of an agent locks its wallet.
  That is fine at agent volumes; a very busy agent would need buckets like merchants.
- **Outbox:** events are written but nothing publishes them yet (Debezium or a poller is
  expected).
- **Bank:** `StubBankGateway` stands in for a real bank integration and statement-file parser.
- **Partition retention:** partitions are created ahead but never detached. Archive old days
  with `ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY`, but only once every merchant's
  settled range has passed the rows in them (HELD merchants keep old rows unsettled).
- **Unbounded reads that remain:** `GET /accounts/{id}/entries` (latest 100 entries) and
  lookups by `txn_ref` don't add a time bound yet. Bound them by date before exposing them at
  scale.
- **Settlement blocks the merchant's payments briefly:** while a merchant is settled, its
  pending buckets are locked, so its payments and refunds wait for that transaction (an
  index-only aggregate plus the posting). For a merchant with ~1M rows a day, expect a pause of
  a few hundred ms once a day.
- **Pending buckets are fixed at onboarding:** the settler locks the buckets that exist. Adding
  buckets to a live merchant must not race with its payments (do it with the merchant paused).
- **Not "settled at" per row:** whether a transaction is settled is derived from the merchant's
  ranges (`ledger_seq` between `from_seq` and `to_seq` of a non-HELD settlement).
- **Refund vs. clock skew:** a refund created on a node whose clock is behind the node that
  created the sale, within the skew window, fails the `related_txn_id < id` CHECK and must be
  retried.
- **Multiple nodes:** scheduled jobs have no distributed lock. Correctness holds because all
  steps are idempotent; only `merchants_failed` may be undercounted. Add ShedLock if needed.
- **Stuck cancellations:** after a payout is cancelled, the money is re-swept only by the
  merchant's next POSTED settlement. A merchant with no new sales needs a manual payout.

## Project Setup

- Run `docker compose up -d` to set up the database.
- Run the application.
