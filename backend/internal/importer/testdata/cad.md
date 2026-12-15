# demo backlog

Intro text that is not a task.

## How to read a task

`D<n> · <model> · P<n> · <status> · cheap: yes|no · risk: <tags>`

### Top 10 (2026-12-01)

| # | Id | Task |
|---|---|---|
| 1 | KB-2 | Fillets never refused |

---

## KB: kernel blends

### KB-01 · Fillet across coplanar faces
D4 · Opus · P0 · in-progress · cheap: no · risk: kernel, pc
- **Roadmap:** Priority 1: performance
- **Thread:** "Remove fillet refusals"
- **Goal:** filleting an edge whose two faces are coplanar after a boolean works,
  with no refusal.
- **Now:** a thread is on it.
- **Landed:** 2186fc5 (first step).
- **Where:** kernel `boolean/Fillet.kt`, `Tracing.kt`; handover rim-1125.
- **Log:** a section named like the item log, kept apart from it.
- **Done when:** bracket-07 fillets
  in tests/fillet/regress.
- **Tests:** `FilletRegressTest`.

### KB-2 · Rolling ball check
D5 · Opus · P1 · check · cheap: no · risk: kernel, wobbly
- **Roadmap:** Priority 1: performance
- **Thread:** queued for "Fillet thread" (after KB-01)
- **Goal:** the rolling ball never leaves the faces.
- **Done when:** the gate passes.
Complexity: now O(n^2) in faces · target O(n log n)
· by a spatial index

---

## BR: bug reports filed in the app

### BR-03 · Inspector sections end clearly
D2 · Sonnet · P3 · owner · cheap: yes · risk: ui
- **Roadmap:** after the three priorities
- **Goal:** each inspector section ends with a rule.
- **Closed (2026-12-03):** fixed in a1b2c3d, to look at in the exe.
- **Done when:** they sees it in the exe.

### BR-04 · Odd field line
Opus, P2, open
- **Goal:** the field line here is not in the usual shape.

## Needs the owner

### OWN-01 · Gear tool
D3 · Sonnet · P1 · done · cheap: no · risk: owner
- **Goal:** closed: the owner chose a Gear element.
- **Done when:** a gear is edited in its inspector.

## Counts

| P | n |
|---|---|
| P0 | 1 |
