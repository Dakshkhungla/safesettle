#!/usr/bin/env python3
"""Generates the six LLD diagrams as PNGs. Re-run with: python3 docs/lld/make_diagrams.py"""
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.patches import FancyBboxPatch, FancyArrowPatch

INK = "#1f2933"; ACCENT = "#0b6bcb"; MUTED = "#5c6b7a"; WARN = "#b3261e"

def canvas(title):
    fig, ax = plt.subplots(figsize=(14, 9), dpi=110)
    ax.set_xlim(0, 100); ax.set_ylim(0, 100); ax.axis("off")
    ax.text(50, 96, title, ha="center", va="top", fontsize=17, color=INK, weight="bold")
    return fig, ax

def box(ax, x, y, w, h, title, lines, colour=ACCENT):
    ax.add_patch(FancyBboxPatch((x, y), w, h, boxstyle="round,pad=0.6,rounding_size=1.2",
                                linewidth=1.6, edgecolor=colour, facecolor="white"))
    ax.text(x + w / 2, y + h - 3, title, ha="center", va="top", fontsize=11,
            color=colour, weight="bold")
    for i, line in enumerate(lines):
        ax.text(x + 2.2, y + h - 7.2 - i * 3.05, line, ha="left", va="top", fontsize=8.1, color=INK)

def arrow(ax, p1, p2, label="", colour=MUTED, style="-|>", rad=0.0):
    ax.add_patch(FancyArrowPatch(p1, p2, arrowstyle=style, mutation_scale=14,
                                 linewidth=1.4, color=colour,
                                 connectionstyle=f"arc3,rad={rad}"))
    if label:
        ax.text((p1[0] + p2[0]) / 2, (p1[1] + p2[1]) / 2 + 1.6, label,
                ha="center", fontsize=8.2, color=colour)

def save(fig, name):
    fig.savefig(f"docs/lld/{name}", bbox_inches="tight", facecolor="white")
    plt.close(fig)
    print("wrote", name)

# 1. Entity model
fig, ax = canvas("Entity model: six tables, one of them is the truth")
box(ax, 3, 52, 28, 38, "accounts", ["id bigint PK", "code text unique", "currency char(3)",
    "balance_minor bigint", "overdraft_minor bigint", "CHECK balance >= -overdraft",
    "", "the balance is a cache of", "the ledger, rebuildable"], "#0b6bcb")
box(ax, 36, 52, 28, 38, "transfers", ["id uuid PK", "from_account_id FK", "to_account_id FK",
    "amount_minor, currency", "status: six states", "reversal_of uuid unique",
    "settled_at", "", "one row per intent"], "#0b6bcb")
box(ax, 69, 52, 28, 38, "ledger_entries", ["id bigserial PK", "transfer_id FK", "account_id FK",
    "direction DEBIT/CREDIT", "amount_minor, currency", "balance_after bigint",
    "UNIQUE(transfer, account, direction)", "", "the truth about money"], "#1a7f37")
box(ax, 3, 12, 28, 33, "idempotency_keys", ["key text PK", "request_hash", "transfer_id uuid unique",
    "response_status", "response_body jsonb", "", "commits with the transfer:", "no in-progress state"], "#8250df")
box(ax, 36, 6, 28, 38, "outbox", ["id bigserial PK", "transfer_id FK", "event_type",
    "payload jsonb", "published_at", "", "partial index on unpublished", "rows only"], "#8250df")
box(ax, 69, 6, 28, 38, "statement_entries", ["PRIMARY KEY", "  (transfer_id, account_id)",
    "direction", "amount_minor", "booked_at", "", "the consumer's projection,", "deduped by its key"], "#8250df")
save(fig, "01-entity-model.png")

# 2. ER
fig, ax = canvas("ER: cardinality, and the two unique constraints that carry the design")
box(ax, 4, 58, 24, 22, "accounts", ["id, code, currency", "balance_minor, overdraft_minor"], "#0b6bcb")
box(ax, 38, 58, 24, 22, "transfers", ["id uuid, status", "amount, currency"], "#0b6bcb")
box(ax, 72, 58, 24, 22, "ledger_entries", ["transfer_id, account_id", "direction, amount"], "#1a7f37")
box(ax, 4, 16, 24, 22, "idempotency_keys", ["key, request_hash", "transfer_id UNIQUE"], "#8250df")
box(ax, 38, 16, 24, 22, "outbox", ["transfer_id", "published_at"], "#8250df")
box(ax, 72, 16, 24, 22, "statement_entries", ["PK (transfer_id, account_id)", "no foreign key"], "#8250df")
arrow(ax, (28, 69), (38, 69), "1 : N")
arrow(ax, (62, 69), (72, 69), "1 : 2")
arrow(ax, (46, 58), (20, 38), "1 : 1  unique transfer_id", rad=0.15)
arrow(ax, (50, 58), (50, 38), "1 : 1  per settled transfer")
ax.text(84, 8, "the consumer's projection, not a foreign key", ha="center", fontsize=8.6, color=MUTED)
ax.text(50, 3, "one_leg_per_account UNIQUE (transfer_id, account_id, direction)   |   "
               "idempotency_keys.transfer_id UNIQUE", ha="center", fontsize=9, color=WARN)
save(fig, "02-er-diagram.png")

# 3. Schema
fig, ax = canvas("Schema: columns, keys, constraints")
box(ax, 4, 50, 44, 38, "transfers", ["id uuid PRIMARY KEY",
    "from_account_id, to_account_id  FK accounts(id)",
    "amount_minor bigint CHECK > 0",
    "currency char(3)",
    "status text CHECK IN (INITIATED, DEBITED, CREDITED,",
    "                        SETTLED, FAILED, REVERSED)",
    "reversal_of uuid UNIQUE FK transfers(id)",
    "CHECK two_different_accounts",
    "CHECK failure_has_code, CHECK settled_has_time",
    "PARTIAL INDEX ix_transfers_open (created_at) WHERE not terminal"], "#0b6bcb")
box(ax, 52, 50, 44, 38, "ledger_entries", ["id bigserial PRIMARY KEY",
    "transfer_id uuid FK, account_id bigint FK",
    "direction text CHECK IN (DEBIT, CREDIT)",
    "amount_minor bigint CHECK > 0, currency char(3)",
    "balance_after bigint NOT NULL",
    "UNIQUE (transfer_id, account_id, direction)",
    "INDEX (account_id, id)   -- statement paging",
    "INDEX (transfer_id)      -- per-transfer check",
    "", "No UPDATE or DELETE path exists in the code."], "#1a7f37")
box(ax, 4, 8, 44, 34, "accounts", ["id bigint IDENTITY PRIMARY KEY", "code text UNIQUE",
    "balance_minor bigint", "overdraft_minor bigint DEFAULT 0",
    "CHECK balance_minor >= -overdraft_minor", "", "Money enters only through a transfer",
    "from the WORLD account, so the balance", "always equals its ledger sum."], "#0b6bcb")
box(ax, 52, 8, 44, 34, "idempotency_keys / outbox", [
    "idempotency_keys: key PK, request_hash,",
    "  transfer_id UNIQUE, response_status, response_body jsonb",
    "outbox: id, transfer_id, event_type, payload jsonb,",
    "  published_at, PARTIAL INDEX (id) WHERE published_at IS NULL",
    "", "The key row and the outbox row commit inside the",
    "same transaction as the money movement."], "#8250df")
save(fig, "03-schema.png")

# 4. API
fig, ax = canvas("API contract: three endpoints, and the codes worth naming")
box(ax, 4, 62, 60, 26, "POST /api/v1/transfers   Idempotency-Key: <uuid>",
    ['{"fromAccountId":1,"toAccountId":2,',
     ' "amountMinor":25000,"currency":"INR"}',
     "201 new transfer, settled in the same request",
     "200 the same key again: stored body, replayed true",
     "400 bad body, same account both sides, missing key"], "#0b6bcb")
box(ax, 4, 34, 60, 24, "POST /api/v1/transfers/{id}/reverse   Idempotency-Key",
    ["201 the compensating transfer, original now REVERSED",
     "200 a retry of the same key",
     "409 ALREADY_REVERSED"], "#8250df")
box(ax, 4, 8, 60, 22, "GET /api/v1/accounts/{id}/balance",
    ["200 {accountId, balanceMinor, currency, asOf, source, cacheAgeMillis}",
     "source is DB or CACHE, and the age is the real age",
     "404 unknown account"], "#1a7f37")
box(ax, 68, 34, 28, 54, "Codes", ["201 Created", "200 OK (replay)", "400 Bad Request",
    "404 Not Found", "409 Conflict", "422 Insufficient funds", "503 Database unavailable",
    "", "Errors are", "{code, message, traceId}", "", "422 writes nothing and", "does not store the key"], WARN)
save(fig, "04-api-contract.png")

# 5. State machine
fig, ax = canvas("State machine: six states, one thick line around the four that commit together")
xs = [14, 38, 62, 86]
for i, (name, desc) in enumerate([("INITIATED", "row written"), ("DEBITED", "debit leg written"),
                                 ("CREDITED", "credit leg written"), ("SETTLED", "terminal")]):
    box(ax, xs[i] - 10, 62, 20, 16, name, [desc], "#0b6bcb")
    if i:
        arrow(ax, (xs[i - 1] + 10, 70), (xs[i] - 10, 70))
ax.add_patch(FancyBboxPatch((2, 56), 96, 26, boxstyle="round,pad=0.4,rounding_size=1.5",
                            fill=False, linewidth=3.0, edgecolor=WARN, linestyle="--"))
ax.text(50, 87, "one Postgres transaction: nothing outside can see these four in progress",
        ha="center", fontsize=9.5, color=WARN)
box(ax, 14, 22, 24, 16, "FAILED", ["terminal, failure_code set", "money did not move"], MUTED)
box(ax, 62, 22, 24, 16, "REVERSED", ["terminal, reached by a", "second compensating transfer"], MUTED)
arrow(ax, (14, 62), (26, 38), "any pre-SETTLED", rad=-0.2)
arrow(ax, (86, 62), (74, 38), "SETTLED -> REVERSED", rad=0.2)
ax.text(50, 8, "Every transition is UPDATE ... WHERE id = ? AND status = <expected>; the row count is checked.",
        ha="center", fontsize=9, color=INK)
save(fig, "05-state-machine.png")

# 6. Sequence
fig, ax = canvas("Sequence: the happy path, and a crash between the two legs")
lanes = ["client", "API", "Postgres", "outbox", "Kafka"]
for i, name in enumerate(lanes):
    x = 10 + i * 20
    ax.text(x, 88, name, ha="center", fontsize=10, color=ACCENT, weight="bold")
    ax.plot([x, x], [12, 84], color="#c8d1da", linewidth=1.0, linestyle="--")
def step(y, a, b, label, colour=MUTED):
    arrow(ax, (10 + a * 20, y), (10 + b * 20, y), label, colour)
ax.text(6, 82, "happy", ha="left", fontsize=10, color="#1a7f37", weight="bold")
step(78, 0, 1, "POST + key")
step(72, 1, 2, "one transaction: transfer, 2 legs, 2 balances, key, outbox")
step(66, 2, 1, "commit")
step(60, 1, 0, "201 SETTLED")
step(54, 3, 4, "relay publishes (at least once)")
step(48, 4, 3, "consumer writes 2 statement rows, ON CONFLICT DO NOTHING")
ax.plot([4, 96], [42, 42], color=WARN, linewidth=1.0, linestyle=":")
ax.text(6, 39, "crash", ha="left", fontsize=10, color=WARN, weight="bold")
step(34, 0, 1, "POST + key", WARN)
step(28, 1, 2, "debit written, credit not yet", WARN)
step(22, 2, 1, "pg_terminate_backend: the transaction is gone", WARN)
step(16, 1, 0, "5xx, nothing committed; retry with the same key is safe", WARN)
ax.text(50, 4, "No transfer row, no ledger row, no key, unchanged balances. The retry creates exactly one transfer.",
        ha="center", fontsize=9, color=INK)
save(fig, "06-sequence.png")
