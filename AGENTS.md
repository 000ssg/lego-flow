# Lego Flow Development Guide

This document describes the development practices, patterns, and conventions used in the Lego Flow project.

## Quick Reference — Sub-Documentation

| Topic | Document | When to Load |
|-------|----------|-------------|
| Test patterns & anti-patterns | [doc/AGENTS_test_patterns.md](doc/AGENTS_test_patterns.md) | Writing/fixing tests, CI failures |
| Protocol accuracy rules | [doc/AGENTS_protocol_accuracy.md](doc/AGENTS_protocol_accuracy.md) | Protocol tests, wire format, interop debugging |
| Interop groups & SSH scope | [interop-tests/doc/ci-groups.md](interop-tests/doc/ci-groups.md) | Interop tests, CI interop jobs |
| SSH cycling prevention | [interop-tests/doc/CYCLING_PREVENTION.md](interop-tests/doc/CYCLING_PREVENTION.md) | Before touching SSH protocol code |
| Service patterns | [service/AGENTS.md](service/AGENTS.md) | Service layer work |
| Protocol module template | [messaging/amqp/AGENTS.md](messaging/amqp/AGENTS.md) | New protocol module |
| Module-specific notes | `<module>/AGENTS.md` (symlinked as `<module>/CLAUDE.md`) | Before touching that module — every module has one; they carry only module-specific strategic/tactical details (key interfaces, package breakdown, protocol conventions, tactical invariants) and reference this file for everything else. Volatile per-commit info (test counts, CI-run narratives) never goes there — the test count lives in the module `README.md` badge, run history in `doc/REQUIREMENTS.md` (see Documentation Scoping) |
| Documentation principles | [doc/DOCUMENTATION_PRINCIPLES.md](doc/DOCUMENTATION_PRINCIPLES.md) | New module, docs review — the reusable tiering/ownership/formatting/verification rule set this guide's scoping sections instantiate |

---

## Project Overview

**Lego Flow** is a composable data processing framework for Java built on JDK 25. It provides layered abstractions for building data-driven services: composable blocks (DP/DF), service orchestration, HTTP protocol, web services, and messaging protocol support.

- **Categories**: 9 (web, iot, auth, messaging, rpc, database, email, network, media)
- **Leaf Modules**: 59 (blocks, service, acl, cluster-coordination + 55 protocol leaf modules)
- **JDK**: 25

---

### ⚠️ CRITICAL: YAML Multi-Line Commands in GitHub Actions

**NEVER use backslash line continuations (`\`) in `run:` blocks.** Always write multi-line shell commands on a single line.

GitHub Actions uses YAML implicit folding. Folding converts newlines to spaces but **keeps backslashes literally**:

```yaml
# ❌ BROKEN — becomes: mvn -B verify " --no-daemon" ...
run: mvn -B verify \
  --no-daemon \
  -DskipInteropTests=false

# ✅ CORRECT — single line:
run: mvn -B verify --no-daemon -DskipInteropTests=false ...
```

---

## Development Practices

### 1. Requirements Documentation

All requirements, design decisions, and their evolution MUST be tracked in the requirements documents (append-only, commit-based).

**Ownership rule**:
- A change to a submodule MUST update THAT submodule's `doc/REQUIREMENTS.md`. A commit touching several submodules adds an entry to EACH affected submodule's `doc/REQUIREMENTS.md`, scoped to that module's own changes (category parents like `network/` or `email/` have no `doc/` — the affected leaf modules are the owners).
- The TOP `doc/REQUIREMENTS.md` entry for a commit keeps only the summary plus REFERENCES to the submodule entries (module path + one line each) — and carries detailed information only when the change is GLOBAL (build system, CI pipeline, cross-module behavior, new modules).
- Current-state docs (README / ARCHITECTURE / COMPLIANCE / USAGE) describe the CURRENT state only — no dates, no "as of", no branch references, no "moved from X", no run-by-run narrative. History lives in git history and in the REQUIREMENTS.md documents.

### 2. Architecture Documentation

`doc/ARCHITECTURE.md` documents the **current** set of architectural decisions. Updated in place on every commit with architectural changes.

### 3. Git Commit Practices

- Stage changes: `git add <files>`
- Commit with detailed message using heredoc
- Always include `Co-Authored-By: AI assistant`
- **Update doc/REQUIREMENTS.md** with commit documentation
- **Update doc/ARCHITECTURE.md** if architectural changes were made
- **Update README.md**: reflect API changes, new features, version badges
- **NEVER run `git push` automatically** — inform the user and wait
- **NEVER change git remote, user.name, or user.email** — EVER. The only exception is temporarily switching to HTTPS for read access, then immediately restoring the original.

### 4. Documentation Rules

- **README.md, ARCHITECTURE.md, COMPLIANCE.md** describe **current state only** — no historical/versioning references
- Use Mermaid diagrams, not ASCII art
- Every README must link to its own Architecture/Requirements/Compliance docs

---

## Coding Conventions

- **JDK 25 features**: virtual threads, scoped values, structured concurrency, sealed interfaces, record patterns, pattern matching for switch
- **Dual API**: sync + async (CompletableFuture), procedural + functional
- **Statistics**: track all operations
- **Thread safety**: ScopedValues for context propagation, concurrent collections, atomic counters
- **Resource management**: implement AutoCloseable, proper cleanup
- **ONLY service manager uses socket channels and ONLY in non-blocking mode**
- **Protocol implementations NEVER touch SocketChannel/Selector directly** — they use DataChannel
- **Never use Socket and blocking mode in DP/DF/service context**
- **Do not hide issues — throw errors**

---

## Testing

### General Rules
- Use ONLY lego-flow components in unit tests (in-memory transport, self-started servers)
- Tests that connect to external hosts belong in `interop-tests/`
- Use `CountDownLatch` for synchronization, not `Thread.sleep`
- Verify callbacks with latches, not timeouts
- Use `patch`/`write_file` for edits, never chat-blocks for code
- **Wire-format tests pin the spec, not the implementation** — every encode/decode layout needs at least one golden vector whose expected value comes from the spec text, captured reference bytes, or the reference implementation's parser; a same-codebase round trip is never the proof (the off-by-one ACK gap passed a 550-test suite — see "Wire Format Golden-Pin Discipline (http3 lesson)" below)
- Timing branches (thresholds, backoffs, staleness windows) are pinned with an EXPLICIT clock seam (package-private `LongSupplier`/timestamp injection), never with `Thread.sleep` stimuli: a sleep is only a LOWER bound on elapsed time — under CI load the macOS/Windows overshoot (50 ms+) inflates whatever the sleep "samples" (e.g. an RTT) and can push a threshold past a fixed aging budget, flipping the branch on one platform only (CI 136301938294: QUIC 9/8 time threshold on macOS). Same discipline for guard states held while an operation is in flight (pending claims, in-flight markers): bound them in time like the negative cache — a stalled operation's cleanup arrives late or never, and an unbounded marker parks the key behind a dead claim (upnp `pendingFetches`, the in-flight sibling of the failed-device backoff)
- **Wait budgets ride the load regime, not the suite label** — a test's wait budgets must outlast the regime its worker actually runs in, never a presumed "load-free micro-suite": a vthread-handoff micro-suite in a full-graph part-c worker runs under the documented 5–15 s dispatch regime (a 3-min whole-machine stall has been observed), and a budget shorter than the regime fails under load instead of detecting a hang (CI 136373492986: `SpscHandoffTest`'s 5 s budget read a mid-stall producer as a lost wake — exactly one 1024-byte chunk short, the handoff code never at fault — the SAME signature has a second, non-budget shape: a close landing in the reader's between-call gap after the writer's final onRead, where the ambiguous receive -1 read that close as clean EOF and silently discarded the buffered tail; CI 136648972422, one day after the budget fix — the transport now drains a closed ring before -1 and endpoints distinguish via `isOpen()`, doc/AGENTS_test_patterns.md §19). The D-38 30 s scale applies per regime; the D-39 90 s shape where one side must outlast the peer's own budget; and wake/interrupt latency pins assert against the BUDGET with regime headroom — a lost wake burns the full budget and reads indistinguishably from a slow one (doc/AGENTS_test_patterns.md §17)

> **Full test patterns**: See [doc/AGENTS_test_patterns.md](doc/AGENTS_test_patterns.md)

### CI Behavior
- Interop tests are **disabled by default** — enable with `run-interop` label on PR
- macOS/Windows test runs are **disabled by default** — enable with `run-macos` / `run-windows` label on PR (ubuntu is the always-on default platform)
- Coverage gate is **disabled by default on PRs** — runs automatically on push to `master`/`productize`, or on PR with `run-coverage` label
- CI uses Node.js 24 (GitHub Actions deprecation of Node.js 20)

---

## Build System Consistency

**CRITICAL**: Two independent build systems (Maven and Gradle) with different module resolution strategies.

### Key Differences
1. **Maven root POM declares all modules** and centralizes every inter-module dep's version in one `dependencyManagement` block (child POMs declare lego deps version-less). Adding a new inter-module dependency requires a matching `dependencyManagement` entry — a version-less dep with no entry makes the entire reactor fail to load.
2. **Gradle uses settings.gradle.kts** — fully declares all modules; inter-module deps are `project(...)` references (no version-management file to update)
3. **Dependency groupId is `ssg`** — never `ssg.legoflow`

### Pre-Approved Build Commands
```bash
mvn install -DskipTests -pl '!benchmarks'
./gradlew test
```

### interop-tests Build Policy

`interop-tests` is **NOT part of the normal build** — a plain `./gradlew test`
/ `mvn test` never compiles or runs it. It runs only with explicit opt-in
(`-PskipInteropTests=false` / `-DskipInteropTests=false`) and on CI only in
dedicated jobs (`interoperability-tests`, `ssh-interop`), enabled by the
`run-interop` PR label.

**Dependency mirror rule**: the Gradle interop dependency list in the root
`build.gradle.kts` (`setupInteropTestsModule`) must stay in sync with
`interop-tests/pom.xml` — same lego modules, same external reference
implementations. A stale Gradle list broke CI (run 127880780880: 100
"cannot find symbol" errors). Adding an interop test against a new protocol
requires updating **both** files.

### Verification Checklist
- [ ] `mvn compile -DskipTests -pl '!benchmarks'` succeeds
- [ ] `./gradlew test` succeeds
- [ ] No module references `ssg.legoflow` groupId
- [ ] No module references non-existent `legoflow-parent`
- [ ] All leaf modules with tests declare JUnit + SLF4J test dependencies

---

## Standard Module Structure

```
module/
  README.md                 — Overview, features, quick-start, dependency badges
  AGENTS.md                 — Module-specific conventions (references root AGENTS.md)
  CLAUDE.md                 — Symlink: CLAUDE.md -> AGENTS.md
  pom.xml                   — Maven POM
  build.gradle.kts          — Gradle build
  doc/
    ARCHITECTURE.md         — Module purpose, Mermaid diagrams, design decisions
    COMPLIANCE.md           — Spec compliance matrix
    REQUIREMENTS.md         — Historical requirements tracking (append-only)
    specs/                  — Pinned reference specifications + README (protocol modules)
  src/main/java/
  src/test/java/
```

Every module MUST have all files. New modules without these are **non-compliant** — the complete rule set (tiers, ownership, formatting, new-module checklist, verification discipline) is [doc/DOCUMENTATION_PRINCIPLES.md](doc/DOCUMENTATION_PRINCIPLES.md).

### Documentation Scoping (what each doc may hold)

- **AGENTS.md / CLAUDE.md** — strategic + important tactical only: module purpose, key interfaces, package breakdown, module-specific conventions/invariants, test *patterns*, load-tolerance budget *policy*, and 1–2 line tactical implications of recent fixes (with a pointer to ARCHITECTURE.md). **Never**: test counts (total or per-suite), CI run IDs / per-run narratives, dates, "as of", branch references, iteration stories.
- **README.md** — current overall info that MAY depend on commit: overview, features, quick-start, badges. The `Tests` shield is the home of the test count — update it when the count changes.
- **doc/ARCHITECTURE.md** — design decisions + distilled rationale (mechanism + invariant, e.g. "the negative cache is time-bounded so one transient failure cannot park an identity permanently"). No run-by-run narrative, no dates.
- **doc/COMPLIANCE.md** — spec-coverage status + per-requirement test refs (the matrix's Verification column). **Never**: test counts (the README badge is their home), a class inventory (AGENTS.md's Testing section), or a "Test Coverage Summary" section duplicating the matrix / Known Limitations — the 2026-12-30 S1 audit removed those: the http3 breakdown summed to 550 against its own 558 total with stale per-package values, and a count copy always drifts from the badge it mirrors.
- **doc/REQUIREMENTS.md** — append-only history: per-commit entries, CI run numbers, iteration sequences, the "why it took N iterations" record.

> The project-agnostic form of these rules — reusable as the documentation basis for other projects — is [doc/DOCUMENTATION_PRINCIPLES.md](doc/DOCUMENTATION_PRINCIPLES.md).

### Reference Specifications (doc/specs)

Protocol leaf modules pin the specification text their implementation is
verified against in `doc/specs/` — offline-stable, byte-identical reference
texts that are leg (a) of the Protocol Fix Discipline evidence gate
("spec text, reference implementation source, live captures"):

- **Local copy where obtainable** — RFC `.txt` from rfc-editor.org, OASIS
  `.pdf`/`.html` from docs.oasis-open.org, official `.md`/`.html` (grpc,
  redis, graphql, wamp). Verify every fetch: PDF magic + first-page text
  (pypdf), and transcribe the RFC title from the fetched file's header —
  never from memory (three guessed titles were wrong in the 2026-12-26/27
  audit: IMAP 5256, SMTP 1870, SNMP 3417).
- **`doc/specs/README.md` is mandatory** — canonical title
  `# <Module> — Reference Specifications (local copies)`, a `| File |
  Specification | Source |` table with the source URL of every file; where
  the module froze wire facts during an interop effort, a "Key verified wire
  facts" section (snmp, http3).
- **Pointer-only fallback** (no local copy possible): the README states the
  URL, the exact version/revision, and WHY caching is not possible (WAF- or
  registration-gated sources — modbus, DLNA/ITU; no formal spec — nats;
  version-tracked vendor manuals — mysql).
- **Navigation**: the module `README.md`'s Documentation section links the
  specs README; `doc/COMPLIANCE.md` references it next to the specification
  list it describes against — `Local copies with source URLs:
  [doc/specs](specs/README.md).` (pointer-only variant: `Spec references
  (source URLs + exact versions; no local copies): …`).
- Applies to protocol leaf modules implementing a wire protocol; modules
  without a spec set (web-services, email/common, media/common,
  network/terminals/* — terminal emulators whose reference is version-tracked
  vendor manuals) carry no `doc/specs/`.

### Documentation Format Rules
- **README.md**: Must include shields (Java, Maven, License, Tests, Version). Mermaid or text diagrams only — no ASCII art.
- **doc/ARCHITECTURE.md**: Mermaid diagrams (graph TD, LR, sequenceDiagram) — no ASCII art
- **doc/COMPLIANCE.md**: RFC sections → status → test ref
- **doc/REQUIREMENTS.md**: Commit-based entries (append-only, historical)
- **AGENTS.md**: References root AGENTS.md with a relative link; carries no volatile per-commit info (see Documentation Scoping)

---

## Protocol Implementation Guidelines

1. **Transport-agnostic core** — implement protocol logic through `DataChannel` SPI
2. **Client/server symmetry** — shared codec, separate lifecycle management
3. **Frame codec tests first** — encode/decode round-trip for all wire formats
4. **Use `AmqpEventListener` pattern** — lightweight lifecycle listener with NO_OP default
5. **Protocol flow listener** — every protocol module provides a `ProtocolEventListener` with NO_OP default and `latchOnFirst()` factory for testing (see [doc/AGENTS_protocol_accuracy.md](doc/AGENTS_protocol_accuracy.md) §11)
6. **Transport-agnostic testing** — core logic uses in-memory transport pairs; container exposes public `handleConnection()` for injection
7. **Connection → session → link hierarchy** with proper lifecycle management

> **Protocol accuracy rules**: See [doc/AGENTS_protocol_accuracy.md](doc/AGENTS_protocol_accuracy.md)
> **Test patterns**: See [doc/AGENTS_test_patterns.md](doc/AGENTS_test_patterns.md)

---

## Protocol Fix Discipline (SSH lesson)

The SSH interop effort cycled for weeks because fixes were applied from
**unverified claims** (a fabricated "RFC 8701" citation, wrong GCM nonce
formulae, conflicting tracking docs that told fixers not to re-evaluate).
Guardrails, now mandatory for protocol work:

1. **Evidence gate** — a protocol formula is applied only after verification
   against (a) actual spec text, (b) the reference implementation's source,
   and (c) live captures. "The docs say" is not evidence.
2. **Frozen registry** — proven formulae are frozen in
   `network/ssh/doc/plans/claude-fixes/WIP.md` (FREEZE-F1..F13) with the
   canonical list in `network/ssh/FINDINGS.md`. Changing a frozen formula
   requires new evidence **and** a registry update.
3. **Single source of truth** — one tracking document per effort;
   README/ARCHITECTURE/COMPLIANCE describe current state only; history
   lives in `doc/REQUIREMENTS.md` (append-only).
4. **External findings are hypotheses** — results from any other agent or
   tool (including earlier sessions) must be re-derived before applying;
   never cite a document number without opening it.
5. **Round-trip tests are not proof** — encode→decode in the same codebase
   passes even when the wire layout is wrong; pin golden vectors from
   captured reference bytes.

Full analysis: [interop-tests/doc/CYCLING_PREVENTION.md](interop-tests/doc/CYCLING_PREVENTION.md)

---

## Wire Format Golden-Pin Discipline (http3 lesson)

The http3 interop effort (2026-12-26) found three spec deviations in the
live QUIC/QPACK path — an off-by-one in the ACK range gap formula
(RFC 9000 §19.3.1), an unconditional QPACK Section Acknowledgment
(RFC 9204 §4.4.1), draft-era static-table entries 52–98 — and a fourth
version question that verification resolved as NO drift (both stacks on
the final RFC 9000, matching the pinned spec; an earlier unverified
"draft-vs-final" claim was refuted against the pinned text — the same
assume-don't-verify failure mode, on the analysis side) — and the
550-test unit suite caught **none** of the deviations until the live
aioquic interop. The implementation was ASSUMED, not verified (the SSH
lesson's root cause, now seen at AUTHORING time, not just fix time); the
suite missed it because the tests were written from the same mental model
as the code. Guardrails, now mandatory for protocol wire-format code:

1. **Every wire layout has a golden pin, not just a round trip** — for
   every encoded/decoded layout (varint, frame, header, key schedule,
   header block) at least one test asserts the EXACT values from the spec:
   (a) the spec text's own examples/appendix vectors, (b) bytes captured
   from the reference implementation, or (c) the spec's formula applied
   directly (the http3 ACK tests pin `buildAckRanges` output against
   `largest = previous_smallest − gap − 2`, RFC 9000 §19.3.1 — a
   same-codebase round trip would never have caught the off-by-one,
   because encoder and decoder shared it).
2. **The test's source of truth is independent of the implementation's** —
   a test that derives its expected values from the implementation under
   test, or from the same (possibly wrong) document the implementation was
   written from (the QPACK table test re-asserted the draft-era table the
   code had transcribed), is not a test of the spec. The test cites the
   spec section in its name/comment, and the expected value is transcribed
   from THAT section.
3. **Version match before interop** — before any interop run: (a) the
   pinned spec in `doc/specs/` names the exact revision (final RFC or
   draft number); (b) the module docs state which revision the LIVE path
   follows; (c) where they differ, the deltas are listed. "Both sides
   agree" is not "both sides are the pinned spec." The http3 check found
   no drift (both stacks negotiate the final RFC 9000 0x00000001, the
   same revision pinned in `doc/specs/`; the reference's extra RFC 9369
   v2 support is a different negotiated version, out of scope) — and it
   refuted an earlier unverified "draft" claim, which is exactly what
   this gate is for.
4. **An independent parser is in the evidence chain** — where the
   reference implementation ships a parser (aioquic), the proof for a
   layout is the reference parser accepting our bytes (or rejecting our
   deliberately-wrong ones with the spec's error) — the live rig's
   `FRAME_ENCODING_ERROR` close on the off-by-one ACK was the oracle the
   unit suite lacked. Round-trips and self-consistency checks may exist
   alongside; they are never the proof.

Full analysis: [interop-tests/doc/CYCLING_PREVENTION.md](interop-tests/doc/CYCLING_PREVENTION.md) (http3 case study)

---

## Stub & Prototype Discipline (http-proxy lesson)

The http-proxy module was declared "implemented" with **hidden fakes**
where real behavior was required: a canned `simulateUpstreamRequest`
that returned fabricated bodies instead of forwarding, a health checker
whose DEFAULT probe was `_ -> true` (an unresolvable "host:8080"
"verified" as healthy), a cluster probe that echoed the caller's own
state back at itself, and docs claiming "real TCP forwarding" for a leg
that never ran. The 80-95 % coverage measured over such code was
*covering bugs*. Recurring defect shape: **assumed, not verified** —
the implementation looks complete, reads as complete, and is tested —
at the stub, not at the behavior. Guardrails, now mandatory:

1. **Explicit marking, never implicit** — anything in prototype/stub
   phase MUST be marked where it is declared (a `STUB` javadoc block
   stating what is real, what is not, and where the real path lives),
   in the module docs, and in any test that pins its output. It is
   NEVER treated as READY/IMPLEMENTED in READMEs, COMPLIANCE.md rows,
   or coverage reports. No hidden "simulators": a method whose name or
   surroundings read as production behavior must not silently be fake.
2. **Tests must not launder a stub** — a test that asserts a stub's
   output as if it were the real behavior hides the gap (the
   http-proxy suite asserted canned response bodies for 20+ months of
   coverage). Either drive the REAL path (a self-started server /
   loopback rig — the project's standing test rules) or mark the test
   as pinning the STUB explicitly (name + comment), like
   `testWebSocketUpgradeStubAnswers101`.
3. **Seams are legal, silence is not** — an overridable seam
   (`performUpstreamRequest`, `setRequestForwarder`, `setHealthCheckFunction`)
   is fine for decision-logic unit tests WHEN the javadoc says
   "overriding this seam = decision logic only, not the real path" AND
   a real-path test exists for the same behavior. A seam with no
   real-path sibling is a hole, not a design.
4. **Errors are explicit, never guessed** — a capability the
   implementation does not have must FAIL LOUDLY with a specific
   message (an `https://` upstream gets 502 "TLS upstream not
   supported — use CONNECT for <host>"), not be approximated (the old
   code guessed TLS from port 443) or silently faked.
5. **Coverage over stub-launched code is flagged** — when reviewing
   coverage or "all tests pass" as evidence of quality, ask which lines
   the stubs launched: percent-over-stub is not percent-over-behavior.
   The coverage gate (D-40/D-55) measures lines; this discipline is the
   semantic complement to it.

Lesson record: `web/http-proxy/doc/REQUIREMENTS.md` + the strict-rule
section history in the top `doc/REQUIREMENTS.md` (2026-12-24).

---

## Flake-Fix Discipline (upnp lesson)

The upnp E2E flake took five consecutive fixes in two days because each fix
patched a SYMPTOM of an environmental coupling instead of the coupling
itself (real multicast + shared CI LAN + whole-JVM stalls + SO_REUSEPORT
receive hashing + a 5 s fetch timeout + an unbounded negative cache — a
combinatorial failure space where each symptom pointed at a different
member). Guardrails, now mandatory for flaky E2E / service-branch tests:

1. **Classify before fixing** — environmental coupling (the test depends on
   a property of the machine/LAN) vs protocol defect vs undersized budget.
   Only the third gets a budget change; the first two get structural fixes.
2. **Fix the coupling, not the symptom** — make the logic under test
   unit-drivable (a package-private injection seam — e.g.
   `ControlPoint.handleSsdpEvent` driven by `ControlPointFailedRetryTest`
   with no real multicast), and keep the L3 E2E THIN: generous budgets,
   driven recovery, unique-per-run identities, rig-specific diagnostics on
   starve.
3. **Evidence gate** — same as the Protocol Fix Discipline: a fix is applied
   only after the failure mechanism is demonstrated in the log/diagnostic,
   never inferred from the symptom alone.
4. **Trigger rule** — the same module flaking more than twice in a short
   window means the test's environmental assumptions are wrong: stop
   patching and redesign the test's isolation before the next fix.

Case history: `iot/upnp/doc/REQUIREMENTS.md` (the five-fix sequence and
root cause). General cycling analysis:
[interop-tests/doc/CYCLING_PREVENTION.md](interop-tests/doc/CYCLING_PREVENTION.md)

---

## CI Workflow

- `cleanup-1`, `master`, `productize` branches trigger CI on push/PR
- Coverage gate runs on push to `master`/`productize`, or on PR with the `run-coverage` label (disabled by default otherwise)
- `run-interop` label enables interop tests (disabled by default)
- `run-macos` label enables the macOS test run (disabled by default)
- `run-windows` label enables the Windows test run (disabled by default)
- Node.js 24 forced via `FORCE_JAVASCRIPT_ACTIONS_TO_NODE24: true`
- **Build-once / test-per-platform** (D-33/D-34): a `build-once` job downloads all dependencies and compiles every module exactly once per run (`classes testClasses`, then `resolveTestRuntime` — the resolve step also downloads every module's test-RUNTIME classpath incl. the interop reference implementations, so no test job ever downloads anything), then primes a shared OS-agnostic warm cache (`modules-2` + `build-cache-1` + wrapper). The platform test jobs run the TEST SUITES only — compilation restores FROM-CACHE, zero dependency downloads (the Maven Central HTTP 429 surface). Add a new download-heavy step here at your peril: parallel dependency downloads across jobs are what trips the 429 rate limit.
- **429 retries use exponential backoff; resolve runs serialized** (D-35): one 429 makes Gradle disable the WHOLE Maven repository for that build (65 cascading failures in run 130567791580), and the rate-limit window outlasts a fixed 3×90 s budget — so every retry wrapper (build-once, build, build-macos, ssh-tests) retries 5 attempts at ~0/1.5/4.5/10.5/22.5 min (backoff 90/180/360/720 s, inside the 40-min deadline), and build-once's `resolveTestRuntime` runs as a separate `--max-workers=1` invocation — the 60 project resolutions are a ~300-connection burst in parallel and that burst is what trips the limit. Non-429 failures fail immediately (a real compile error is never retried) — EXCEPT the version-range resolution transient, which is a DISGUISED 429: a throttled `maven-metadata.xml` fetch makes Gradle report "Could not find any matches for `<group>:<artifact>:<range>` as no versions of `<group>:<artifact>` are available" with NO 429 anywhere in the log (run 134701147783: the messaging-only job failed compiling acl on `bcutil-jdk18on:[1.80,1.81)` while the same commit resolved on every other job in the same run) — that signature retries too, and a genuinely missing artifact fails identically on every job through the bounded retries (the cost of one false-positive cycle).
- **CI test runs stream per-test progress with full failure stacks** (D-36, build.gradle.kts gated on the `CI` env var): under `--parallel` passing tests are otherwise invisible until their task flushes (run 130688521811: a 4.5-min silent tail read as a hang), and the default one-line failure summary carries no exception message. Local runs keep the quiet default.
- **`transport-eval` tests are excluded on CI** (D-36, `-PrunTransportEval` to include): the A/B `TransportEvaluationTest` classes are the WIP.md evidence base, produced locally per phase (decisions cite the machine) — ~17 % of CI test time without evidentiary value in a regression run. A borderline decision needing CI-runner numbers (R-3) passes `-PrunTransportEval`.
- **The warm-cache key includes the root build files** (D-36): `hashFiles('**/*.gradle.kts', '*.gradle.kts', …)` — `**/` alone does not match root-level `build.gradle.kts`/`settings.gradle.kts`, so a root-only build change never rotated the key (run 130688521811: a stale entry was restored instead of the key changing).
- **E2E load-tolerance budgets are one 30 s policy scale** (D-38, the D-31/D-33 policy): the flake history across the ten saved CI runs is entirely service-branch E2E classes + transport-eval classes (evals excluded from CI by D-36) — each run a different class (telnet, syslog, ssh, ssdp, ftp). Positive-path receive latches / connect-read detectors / teardown state polls in service-branch E2E tests run the 30 s scale (a hang detector that must outlast the documented whole-JVM stall regime); a client-side detector must also OUTLAST the server's legitimate per-exchange worst case (ftp active mode: 60 s server data-connect → 90 s client control-read detector, D-38); rig READ budgets ride the same scale (16× 3 s `readTimeout(3000)` survived D-38's batch and failed the Coverage Gate — the JaCoCo-instrumented SECOND full-suite run — in CI run 131010741632, D-39); and a connect-LATCH budget must outlast the sum of the bounded reads that run INSIDE `doConnect` (the five db/mail E2E classes: 90 s latch over the 30 s greeting/startup reads, D-39; the three upnp SSDP L3 E2E classes: 90 s discovery/delivery latches, 120 s backstop, plus THREE structural fixes — (1) a 5 s periodic re-announce driven from the tests on the RELIABLE group-delivery NOTIFY leg, because a window in which every group NOTIFY is dropped starves for the FULL budget regardless of latch scale (CI 134593700627 starved the 90 s latch; the 30 s scale starved under the local 18-fork `mvn -T 1C` regime), (2) the DETERMINISTIC M-SEARCH response path in the SsdpService core (CI 134701147783: on the part-c machine the SO_REUSEPORT receive-side hash picked the device-side :1900 socket, killing the search leg for the whole run — `search()` now sends with an EPHEMERAL source port and collects the 200 OK answers on the transient socket bound to that port, where the same-host unicast lands on the SINGLE bound socket; the L3 branch suite asserts the full round trip), and (3) the TIME-BOUNDED failed-fetch backoff in ControlPoint (CI 135085157416: one transient description-fetch failure — a whole-machine stall outlasting the 5 s wall-clock fetch timeout — parked the rig UDN in the failed-device negative cache FOREVER: every later NOTIFY/M-SEARCH response for it early-returned and the periodic re-scan (a pure searchAll — a full refresh() would race in-flight fetches) never clears that cache, so BOTH transport legs demonstrably alive (4 NOTIFY alives, 46 M-SEARCH arms) yet the device unregistrable for the whole run; `FailedDevice.timestamp` + a 30 s `FAILED_RETRY_AFTER` backoff make the next SSDP event retry the fetch, and `refresh()` lifts the backoff immediately). A starved upnp E2E latch fails with the RIG-SPECIFIC CP message-log state as the diagnostic (per rig UDN: NOTIFY alive / M-SEARCH response counts + description-fetch attempts + the rig's `FailedDevice` record with errorMessage @ location — CI 135085157416's whole-log counts were all real-LAN devices' and proved nothing about the rig). The one-shot dns-over-TCP exchange rides the same heavier scale (run 134701147783: the 3000-exchange client loop failed with a bare EOF inside a ~3-min whole-machine stall window where the client's query write was starved past the 30 s server read deadline): the service-branch server's per-connection read/flush budget is 90 s (it must outlast the client's legitimate write-delivery worst case — the client-outlasts-server rule) and the client retries the one-shot exchange up to 3 attempts (a DNS query is a pure read; an exchange that fails before a full response produced nothing to re-deliver). And a TEARDOWN event latch can out-stall ANY fixed budget on the weakest full-suite machine (run 134701147783, macos: the pg session-disconnect listener starved exactly 30.02 s; run 136515663532, macos: it starved PAST the 90 s scale — 90.09 s, with the sibling imap E2Es pacing ~30 s per dispatch in the same window) — its dispatch chain (client close → manager close/FIN → manager EOF dispatch → handler onDisconnect → the listener) is 3–4 sequential manager-thread hops riding machine load, and no latch budget outlasts the documented 3-min whole-machine stall, so the fix is STRUCTURAL (Flake-Fix Discipline: a budget ladder 30 → 90 → 180 is symptom-patching): the six service-branch E2E teardown tests (pg, mysql, redis, imap, smtp, telnet — the 136515663532 family) now drive the removal DETERMINISTICALLY through the handler's public `onDisconnect` on the rig's own accepted channel — the listener fires on the test thread, the handler's first-caller-wins idempotency (`clients.remove` null guard / `active` CAS) makes the real background FIN a no-op, and the latch degrades to a RACE FALLBACK (the manager already took the state: microseconds of work + one stall window — pg 90 s, siblings 30 s, with the class backstop outlasting the setup-poll + latch + unlist-poll sum). Fast-fail negative budgets (500 ms closed-port connects, `elapsedMs < 5000` assertions) assert the fail-fast contract and stay at their fast values. A new service-branch E2E test must follow the scale (and its class backstop must outlast a single stall regime).
- **The Coverage Gate consumes the Test job's exec files; the agent is gated** (D-40): pre-D-40 the gate re-ran the whole instrumented suite (`jacocoAggregateReport` dependsOn ALL test tasks — 7 m 08 s of redundant work in run 131053643461, ≈ 16 min serial critical path, the heaviest load regime the suites see). Now: `build-once` primes the agent jar (`primeJacocoAgent`); the Test job + ssh-tests run with `-PenableCoverage=true` (push / `run-coverage` label) and upload the per-module `test.exec` under ONE artifact PER UPLOADER (`coverage-exec-{a,b,c,ssh}` — D-51: upload-artifact v6 does NOT merge same-named multi-job uploads; CI 133079686417 downloaded one of four same-named artifacts and the gate silently checked 5 of 59 modules); the Gate downloads the `coverage-exec-*` pattern (`merge-multiple: true`), restores `classes` FROM-CACHE, and runs report-only tasks (`jacocoTestReport` per module + `jacocoAggregateReportOnly` + `jacocoCoverageGate`) — the gate task fails the job if ANY in-scope module's exec data is missing. The standard JaCoCo plugin (0.8.14, same GAV as the old manual agent) attaches ONLY with `-PenableCoverage=true` — normal PR builds pay zero instrumentation cost. The gate is a REAL gate: per-module LINE floor, 80 % default, ratchet floors at floor5(2026-12-10 baseline) for the 17 modules below 80 % (aggregate baseline 81.1 %), aggregate floor 80 %; the 90-95 % desired target is documented, not yet enforced; `demos` is out of scope; `-PcoverageFloorOverride` overrides all floors. Raise a module's floor in `build.gradle.kts` `coverageFloors` once its coverage climbs.
- **Coverage exec uploads use a `**`-rooted glob, never a single explicit file** (D-52): upload-artifact v6 special-cases a single-file upload without a wildcard (`src/shared/search.ts`: `searchResults.length == 1 && searchPaths[0] == searchResults[0]` → `rootDirectory = dirname(file)`) and zips the entry as bare `test.exec` — the gate's extract-to-workspace-root then lands it at the repo root instead of `<module>/build/jacoco/`, the built-in report task's `onlyIf(file.exists())` SKIPS it, and the gate hard-fails `exec data missing` (run 133224686798: `:lego-flow-ssh` missing while all 58 glob-uploaded part a/b/c modules reported). The `**` glob anchors the zip root at the workspace root (full relative path preserved); in the ssh job the pattern still matches exactly one file (only `:lego-flow-ssh:test` runs there). Floors calibrate to the CI measurement with a variance margin (run 133224686798: upnp 81.9 % CI vs 82.28 % local on the new timing-dependent SSDP refresh/rescan lines — floor 0.81, the telnet-gateway/cluster-discovery precedent).
- **Ubuntu is the default platform; macOS/Windows are on-demand** (D-34): the `build` job always runs ubuntu-24.04 (canonical runner, the only platform with Docker for the interop jobs, where build-once runs); `build-macos` / `build-windows` run only with the `run-macos` / `run-windows` PR labels — each extra platform is another runner on the limited self-hosted pool and another environment-flake surface (run 130410383915: 2 of 3 agents red for environment reasons).
- **CI caps Gradle workers by physical RAM** (D-34): gradle.properties pins `org.gradle.workers.max=10` for local dev; every full-suite/protocol job overrides it with `--max-workers=clamp(cores, 1..6, RAM_GB−5)` — 10 concurrent 512 m test-worker JVMs plus the 2 g daemon OOM'd the ubuntu agent (run 130410383915). The chosen count + machine spec are echoed to the build log.
- **Checkout line endings are pinned LF** (`.gitattributes`, D-34): a CRLF checkout changes the warm-cache key (`hashFiles`) AND every build-cache input hash — the Windows agent re-ran 247/247 tasks in run 130410383915. `*.bat` stays CRLF (gradlew.bat).
- **The SSH suite runs outside the platform jobs**: `:lego-flow-ssh:test` is excluded (`-x`) and runs in a dedicated `ssh-tests` job (single ubuntu runner — the suite is a duration outlier and stalls past its deadlines under full-graph `--parallel` load). It runs in the normal per-PR run, in PARALLEL with the platform jobs, so it adds no wall time to the pipeline (total = max of jobs)
- **The ubuntu suite runs as THREE parallel parts** (D-45 two parts → D-48 three, `build-split` matrix a/b/c): one 4-worker job wall'd at ~8.5 min because the three E2E-heavy anchors (`:lego-flow-smtp`, `:lego-flow-imap`, `:lego-flow-ftp` — the D-38 30 s-budget E2E regimes) serialized behind each other's worker slots; the two-part equal-sum split still walls at ~6.4 min because a part's wall is `max(anchor, rest/workers)` — the anchor dominates. D-48 re-measured (local CI-mode, per-task timing init script; the CI log's D-36 STARTED timestamps are burst-flushed and cannot measure durations) and sized ANCHOR-FIRST: part a = the smtp anchor with demos+mqtt on the free workers, part b = the imap anchor + stomp/nats/redis/mysql, part c = ftp + the 50 remaining modules (walls well below a/b). A 4th part would not help — the smtp suite alone is the wall floor. Each part keeps its own RAM-clamped worker count, 429 retry, and hang watchdog, and uploads its exec files under its OWN `coverage-exec-<part>` artifact name (D-51: artifact names must be unique per job — upload-artifact v6 does NOT merge same-named multi-job uploads, so the same-name scheme in D-48 never merged: CI 133079686417's gate saw only part b's 5 files; the Coverage Gate `needs` all parts + ssh-tests, downloads the `coverage-exec-*` pattern with `merge-multiple: true`, and fails if any in-scope module's exec is missing). macos/windows stay SINGLE jobs by design (on-demand labels — the ~1.5 min saving is not worth a second always-on runner on a platform that runs only when labelled). Adding/moving a module's tests between parts: keep the three lists disjoint and complete (every `settings.gradle.kts` leaf project except `:lego-flow-ssh`) and re-balance when a module's measured weight changes.
- Build jobs run with a 45-minute hang watchdog: it sends SIGQUIT to the Gradle java processes (thread dumps land in the build log and the failure artifact), then hard-kills them — a parked build fails with diagnostics instead of silently hitting the job timeout
- **The A/B drift detector is a master-only CI job** (opt_2 P2-10, WIP O2-17): `ab-drift-redis` runs on push to `master`/`productize` only — the one CI run of the transport-eval code (D-36 keeps the full A/B suite CI-excluded). It re-runs the small redis hot subset (`:lego-flow-redis:test --tests "*TransportEvaluationTest*"` with `-PrunTransportEval`, the same 5-run median shape) and `scripts/ab-drift-ratchet.sh` asserts the service-branch p50 medians stay within the PER-PLATFORM band around the recorded baseline (`.github/ci/ab-drift-baseline.json`, `bandPct: 8`); a pass at ≥ 2 % better ratchets the baseline DOWN and commits the JSON back — the marker commit message (`chore(ci): ab-drift ratchet …`) is what the job-level `if` matches, breaking the self-trigger loop; a null baseline bootstraps, missing EVAL data hard-fails (never a green pass). The negative test (a deliberate 10 % regression must be caught) is `scripts/test-ab-drift-ratchet.sh`
- **CI test workers are heap-capped at 1 g and dump on OOM** (D-53, run 134111499609): each test-worker JVM defaults to a max heap of 1/4 of the agent's RAM — on the 6-worker ubuntu part-c agent the E2E load peak let the workers grow toward that ceiling and the aggregate demand (6 × RAM/4 + the 2 g daemon) outran the agent's RAM: the OS refused NATIVE allocations (`JPLISAgent !errorOutstanding`, `OutOfMemoryError` thrown from the UncaughtExceptionHandler — a native exhaustion, not a heap-space OOM, and the worker died with no per-test output). `build.gradle.kts` (gated on the `CI` env var, like D-36) now caps each CI test worker at 1 g (`-PciTestHeap` overrides; 6 workers + the daemon fit a typical agent) and adds `-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=build/`; the ubuntu part job uploads `**/build/*.hprof` as a failure artifact so the next real leak leaves evidence. Local dev keeps the default ceiling (a too-small ceiling would turn a heavy suite into a heap OOM).
- **The windows job widens the dynamic port range (best-effort)** (D-54, run 134111499609; syntax corrected after the 136474140415 audit): Windows' default dynamic range (49152-65535, ~16 k ports) is the exhaustion floor for the port-0 bind churn the test suites produce under `--parallel` — the dns suite's UDP→TCP bind pair saw a `BindException` even with the retry loop. The job runs `netsh int ipv4 set dynamicportrange protocol=tcp startport=10000 numberofports=55000 store=active` + the udp variant before the tests; a per-protocol refusal logs a warning and never fails the job — the in-test retry-with-backoff (D-31 extended: 5 attempts, growing 100/250/500/1000 ms backoff, `DnsServer.bindBackoff` shared with the service branch) is the backstop. The ORIGINAL D-54 command (`set dynamicport start= num=`) was a syntax error the windows-latest image rejects — the mitigation was INERT since D-54 (every run logged the WARNING and executed on the default range; the 136474140415 windows job log is the evidence: netsh's usage output), and the bind-backoff was the actual protection until the correction; the step's `show dynamicportrange` output must show the widened range to prove the step is live.
- **Coverage measurement swings with E2E timing; the gate is defended by pin tests, never by lowering floors** (D-55, runs 135283030509 → 135790202944): on byte-identical code the Coverage Gate failed (`:lego-flow-service 80.8 % < floor 81 %`) after the previous run had passed at `81.2 %` — the mechanism is STRUCTURAL: real-socket E2E tests with wall-clock deadlines (`soTimeout`/`latch.await`/read-timeout arms) cross the TIMEOUT branch instead of the SUCCESS branch under CI load, so the covered-line set shifts between runs (service −0.4, stomp −1.3, upnp −0.2 between those two runs; stomp measured 82.0 % in CI vs 85.11 % local on the same code). Floors are ratchets calibrated to the CI measurement (D-52); a zero-headroom floor plus that swing is a gate flip. The fix (owner-agreed): DETERMINISTIC PIN TESTS that exercise BOTH arms of a timing-flipping branch unconditionally (expired-deadline injection, closed/stalled peers, guaranteed-elapse budgets), added to the EXISTING test class — a new class is justified only where the branch has zero coverage — so the covered-line set is stable regardless of which arm the E2E run happens to take, and the module sits above its floor with margin (all 14 modules ≤ 82.2 % lifted above 82 % on 2026-12-19 — ledger `doc/plans/coverage/WIP_COVERAGE.md`, per-module `doc/REQUIREMENTS.md` entries). DIAGNOSIS when the gate flips on byte-identical code: diff the per-module % against the previous run's gate log — a module moving a few % with unchanged code is variance, not a regression: add pin tests for the flipping branches; do NOT lower the floor (ratchet) and do NOT widen budgets (Flake-Fix Discipline: classify before fixing — variance is a measurement-coupling, fixed structurally).
- **The interop Docker gate is isolated, self-healing, and self-diagnosing** (D-56, runs 139393713886 → 139532935985 → 139875670989): three consecutive FTP interop failures in three different shapes (host-side published-leg refusals ×2, in-container health-gate failure ×1) — the third tripped the Flake-Fix trigger rule (redesign the isolation, do not patch). The anomaly that drove the redesign: with the compose healthcheck's `retries: 15`/`start_period: 10s`, moby's semantics (verified against the daemon source) make it impossible for a FRESH container to read `unhealthy` within 10 s of start, yet the gate read it at t≈10 s — the gate polled a contaminated/stale container state, and the old diagnostics (`docker logs | tail -30` only) recorded nothing to tell which. The coupling: every interop job runs `docker compose` from the same directory → on a shared GH-hosted VM all groups share ONE compose project — one group's `down --remove-orphans` (its Stop step) wipes the OTHER groups' running containers, and a stale container left on a recycled VM (verified locally to abort `compose up` with a name collision) contaminates the next job's `up`/`inspect`. The redesigned gate (`.github/workflows/ci.yml` `interoperability-tests`): job-level `COMPOSE_PROJECT_NAME: lego-<group>` (per-group projects, no cross-group reach); a stale-container pre-clean BY NAME before `up` (names are unique per group, so this never touches another group's services, and it removes what `down` cannot — label-less stale containers); on the 180 s wait timeout a diagnostic dump + ONE bounded environment reset (`down --remove-orphans` + `up` + a full fresh re-wait), dump + fail on the second timeout (a reset, not a longer wait — classify before fixing: the failure is death/contamination, not slow start); and on EVERY failure path `diagnose()` dumps VM memory, project-scoped `docker ps -a`, per-container `State` via `index`-templating (`RestartCount`/`ExitCode`/`OOMKilled` are omitempty — a bare `{{.State.X}}` reference errors on the missing map key and kills the whole format) + the full health JSON (per-check probe output — the evidence the 139875670989 run lacked) + logs, uploaded as the `interop-diag-<group>` artifact.
- **The interop gate verifies the published leg FROM THE HOST, and diagnostics cover the mid-run window** (D-57, runs 140001071652 → 140286872360): the 4th/5th FTP failures defeated the D-56 gate — it read `All services healthy!` at t≈5-6 s, then 32-52 s later the test's connect to `localhost:2121` was refused 5× while telnet passed in the same window. Root cause (evidence chain): the ftp container DIED in-container after the gate passed (vsftpd 3.0.5 instability — the same image has segfaulted locally, exit 139); the Stop step tore it down in 0.7-1 ms (an already-exited container) vs telnet's 10.1 s (a running one — local baseline 10.4 s: vsftpd ignores SIGTERM, SIGKILL at the 10 s grace); moby verified locally (an exited container reads `unhealthy`, never frozen `healthy`; a probe success during `start_period` sets `healthy` immediately — the t+5 s read); the in-container loopback-bind hypothesis ruled out by the run's build log (the exact config → wildcard bind). The gate hole: `wait_healthy` polls until the FIRST all-healthy, never re-verifies, and the in-container loopback healthcheck cannot see the published leg the test actually connects to (host 127.0.0.1:2121 → docker-proxy → container eth0:21). The fix: (1) the ftp Dockerfile pins `listen_address=0.0.0.0` — the healthcheck probes `127.0.0.1:21` and would pass for a loopback-only listener while the published leg is refused, so the all-interfaces bind is pinned where it matters (`pasv_address=127.0.0.1` stays — the identity-mapped 30000-30009 data leg for the host-local client); (2) `restart: unless-stopped` on the filetransfer services — a demonstrated in-container death self-heals in seconds, and a user `stop`/`kill` sets `UserStopped` so the Stop step is never fought; (3) the gate gains an `expectHostPorts` matrix field (filetransfer: `2121` + `30000-30009` — the passive range's host-side liveness is the docker-proxy's, vsftpd binds in-container on demand per PASV) and `wait_host_legs()` — a bounded 60 s probe of each expected port from the host at the same `127.0.0.1` endpoint the tests use (IPv4-explicit, the healthchecks' rule) — with `wait_all_ready()` = healthy AND host legs, ONE unified failure flow (diag + ONE bounded reset + full re-verify of BOTH views → diag + fail); groups without the field keep D-56 behavior unchanged. The diagnostic dump becomes a shared `.interop-diagnose.sh` (each step is a fresh shell — the gate sources it, and a NEW "Dump interop diagnostics (on test failure)" step sources it too, the upload moving AFTER the tests) extended with the host-side listener state (`ss`/`netstat`, the port followed by a non-digit — ss lines end in the remote address, so a bare `$` anchor matches nothing) + per-container `docker port` — a mid-run leg death (the 4th/5th class) is now diagnosed and uploaded, and `ExitCode`/`RestartCount`/`OOMKilled` record WHY. WHY vsftpd dies on the GH VM within ~30-50 s stays open — the next occurrence arrives with evidence, not inference. Investigation probe artifacts recorded too: zsh has no `/dev/tcp` and macOS has no coreutils `timeout` — both silently failed early probes (false "port CLOSED" verdicts, one triggering an unnecessary colima restart); the gate's probe degrades to the bare `bash /dev/tcp` probe when `timeout` is absent instead of reading a missing binary as "leg dead" — verify the probe before trusting the verdict.
