# Blocks Module — Requirements Evolution

## Module Timeline Overview

- **Start Date**: June 16, 2026
- **Total Tests**: 93 (9 files)
- **Purpose**: Core data processing framework (DP, DF, Context, State, Statistics)

---

## Table of Contents

- [Module Timeline Overview](#module-timeline-overview)
- **Commits by date (newest → oldest)**
  - [Single-Item DP/DF Path (2026-12-15, opt_2 P1-6)](#commit-single-item-dpdfdf-path-2026-12-15-opt_2-p1-6)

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
