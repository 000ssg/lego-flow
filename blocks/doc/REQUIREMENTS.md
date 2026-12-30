# Blocks Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: June 16, 2026
- **Purpose**: Core data processing framework (DP, DF, Context, State, Statistics)

---

## Commit: Statistics Fast Path (2026-12-15, opt_2 P1-7)

### Context
Every `consume`/`submit` records statistics — `recordIn`/`recordOut` on the
hottest path — and each record paid two string-keyed
`ConcurrentHashMap.get` (hash + bin) plus `type.getName()` per counter map.
Doc §3 P1-7 (`doc/PERFORMANCE_IMPROVEMENTS_2.md`): cache the `AtomicLong`
pair per type resolved once at first use, keep the full API for multi-type
processors, and add a `statisticsEnabled` flag for benchmarking contexts.

### Changes
- **`ProcessorStatistics`** — per-direction fast pair: the `AtomicLong`
  count/amount pair for the direction's single type, resolved once at first
  use, holding the VERY SAME instances the `ConcurrentHashMap` maps hold
  for that type (the doc's "same `AtomicLong`s, same keys") — the fast path
  and the full path write into the same counters, so when a second type
  appears and the holder is invalidated, no merge is needed. The
  per-direction multi-type latch is set when a second type appears (the
  amqp-performatives shape) and cleared only by `reset()`.
  `recordIn`/`recordOut` now read one volatile holder + a reference
  compare instead of two CHM lookups. `statisticsEnabled` (default on)
  gates the production entry points; the public `recordInFull`/
  `recordOutFull` are the unconditional full path — the fallback and the
  legacy-shape measurement entry. `reset()` invalidates the resolved pairs.
- **`ProcessorStatisticsFastPathTest`** (10, new): fast-path records,
  fast+full same-counter combine, multi-type fallback (both directions,
  independently), the disabled flag (no-op + re-enable), reset invalidation
  (incl. clean restart after reset), 8-thread ×100k single-type +
  alternating-type exactness.

### Measurement
JMH `DpDfOverheadBenchmark`, same-run pair (3 × 2 s warmup, 5 × 3 s,
fork 1, `--prof gc`):
- `recordStats` (fast path): **4.743 ±0.037 ns/op** vs `recordStatsFull`
  (the pre-P1-7 full path, same run): **11.723 ±0.026 ns/op** —
  **−59.5 % (2.47×)**; ≈ 0 B/op either way (a time-only win, as B-1
  predicted)
- machine sanity: the full-path shape reads 10.99 (baseline day) /
  11.841 (Phase-6 day) / 11.723 (today) — same code at baseline speed, so
  the pair is valid
- bound (the doc's "re-run one suite with stats off"):
  `consumeNoFiltersStatsOff` 1.761 vs `consumeNoFilters` 4.067 ns/op — the
  statistics section is ≈ 57 % of the no-filter consume at micro scale; a
  suite-level off-switch would require a production hook, so the JMH shape
  is the honest bound
- A/B unchanged: the redis D-6-shape re-run's same-phase Δ is 0.73×/0.73×
  (Phase 3 0.78×/0.78×, Phase 4 0.70×/0.66×) — stats is not a silent
  variable in the ledger

### Verification
- blocks suite: 103/0 (10 files) — including the new
  `ProcessorStatisticsFastPathTest` (10)
- service module battery (the base-class consumer gate): 475/0 (55 files)
- redis `TransportEvaluationTest` A/B re-run: 4 cells, 0 failures (medians
  in doc/plans/opt_2/WIP.md B-2 Phase-7 rows)
- Full-suite canary deferred to opt_2 Phase F

See doc/plans/opt_2/WIP.md (Phase 7, O2-15, B-1 Phase-7 rows, B-2 Phase-7
rows, B-3 row 7).

---

## Commit: Single-Item DP/DF Path (2026-12-15, opt_2 P1-6)

### Context
The protocol cores read ONE item per call and drive it through `consume`'s
varargs form — a varargs array built at every call site, and a filter-stage
iteration even when no filter is registered. Doc §3 P1-6
(`doc/PERFORMANCE_IMPROVEMENTS_2.md`): add the one-item forms, document the
filter pass-through shape, and make the no-filter stage a no-op.

### Changes
- **`DataProcessor`** — `consumeSingle(ctx, I)` / `submitSingle(ctx, O)`
  added; the interface defaults delegate to the varargs forms, so a custom
  DP that does not override them keeps today's behavior.
- **`AbstractDataProcessor`** — `consumeSingle`/`submitSingle` overrides:
  build the single-element array exactly once in one place (via
  `Array.newInstance(type, 1)` — `new I[]{item}` is illegal generic array
  creation, the reflective factory is the only general way) and run the
  same filter/convert/accept (resp. filter/convert/produce) pipeline with
  the same statistics. A subclass that overrides `consume` with different
  semantics should override these too (no in-tree DP does either).
  `applyFilters` early-returns the caller's array when the filter list is
  empty — provably equivalent (the old code's empty iteration returned the
  same reference), skipping the stage's iteration entirely.
- **`DataFilter`** — class javadoc: the in-contract pass-through shape — a
  filter MAY return the input array unchanged (the pipeline reuses the
  reference without copying); a transforming filter returns a fresh array;
  a null/empty result stops the stage.
- **`SingleItemPathTest`** (8, new): flow + statistics for both forms, the
  pass-through ARRAY-REFERENCE-IDENTITY assertion (the array that reaches
  `accept` IS the array the filter saw), the transforming filter, the
  rejecting filter (no `accept`/`produce` call, no `recordOut`), the submit
  form + a rejecting output filter, and varargs-vs-single parity.

### Measurement
JMH `DpDfOverheadBenchmark` 6-cell same-run matrix (3 × 2 s warmup,
5 × 3 s, fork 1, `--prof gc`; the varargs methods are unchanged, so
same-run is a valid A/B pair). The escaping shape (`accept` retains the
array — the production protocol-read shape; the non-escaping shapes are
scalar-replaced away by C2, which is why the Phase-B rows read ≈ 0 B/op):
- escaping: varargs 13.181 ±2.609 ns/op / 24.0 B/op vs single
  14.779 ±3.295 ns/op / 24.0 B/op — time-neutral, alloc-IDENTICAL: the
  array contract (`convertToOutput`/`accept` take `O[]`) forces exactly
  one single-element array in either form
- non-escaping: the single form reads +24 B/op vs the varargs side
  (11.106/≈ 0 → 14.079/24.0; pass-through 13.688/≈ 0 → 14.304/24.0) —
  `Array.newInstance` is a reflective array factory C2 does not
  scalar-replace; the caller-side varargs array in the bench's tight loop
  does (the microbench call site is the best case for scalar replacement)
- transforming filter: alloc-identical (48.0 = 48.0 B/op)

The doc's "−1..−2 allocs/op" expectation does not materialize (opt_2 WIP
O2-14): the varargs baseline was already scalar-replaced to 0 in the
non-escaping microbench shapes, and the escaping shape needs one array
either way. The retained value: the call site no longer builds a varargs
array (for call sites whose JIT context does not scalar-replace, the
allocation moves from the caller into one place in the DP), the no-filter
stage skips the iteration, and the pass-through contract is pinned by a
reference-identity test.

### Verification
- blocks suite: 93/0 (9 files) — including the new `SingleItemPathTest` (8)
- service module battery (the `AbstractDataProcessor` base-class consumer
  gate): 475/0 (55 files)
- Full-suite canary deferred to opt_2 Phase F (additive API +
  provably-equivalent early return; zero in-tree call sites for the new
  methods at this point)

See doc/plans/opt_2/WIP.md (Phase 6, O2-14, B-1 Phase-6 rows, B-3 row 6).

## 2026-12-17: Documentation re-scope (root AGENTS.md "Documentation Scoping")

- `AGENTS.md` — volatile per-commit info removed (test count); the count lives in the `README.md` Tests badge, run history in this document.

## 2026-12-18: docs — badge sync

- `README.md` — Tests badge synced to 103.

## 2026-12-25: Docs audit — README doc-link completeness

- `README.md` — the Documentation section linked only Architecture + Requirements; added the missing `doc/COMPLIANCE.md` link (rule: every README links its own doc trio).

## 2026-12-30: Documentation audit (task #27, S2) — dropped the drifted Table of Contents from doc/REQUIREMENTS.md

The TOC blocks had drifted from the actual heading order (the root README's
carried the same defect and was fixed in the same arc); append-only history
and all commit entries are unchanged. S2 also removed the stale
`Total Tests` header lines from the same files' headers (the count lives in
the module README's Tests badge — the Documentation Scoping rule).

Also in this arc: doc/USAGE.md's pipeline-rationale link pointed at the
nonexistent doc/COMPARISON.md (dropped long ago) — repointed to
doc/ARCHITECTURE.md (the current-state design rationale).
