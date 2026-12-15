// Seeds the Firestore emulator with one board, its items and the people directory, in the shapes of
// docs/spec.md §2.5. Names and items are illustrative (taken from the mockups). Emulator only.
process.env.FIRESTORE_EMULATOR_HOST ??= "127.0.0.1:8080";
const { initializeApp } = await import("firebase-admin/app");
const { getFirestore } = await import("firebase-admin/firestore");
initializeApp({ projectId: "demo-dittospace" });
const db = getFirestore();

const now = Date.now();
const ago = (min) => new Date(now - min * 60000).toISOString();

const people = [
  { id: "erin", name: "erin", kind: "member", role: "owner" },
  { id: "corin", name: "Corin", kind: "member", role: "member" },
  { id: "cad-coord", name: "cad-coord", kind: "agent", role: "exampleCAD" },
  { id: "code-coord", name: "code-coord", kind: "agent", role: "exampleCODE" },
];

// id, kind, title, state, priority, area, assignees, updated (min ago), claim
const items = [
  ["CAD-152", "bug", "Sketch snaps to hidden geometry", "inbox", "P2", "sketch", [], 4],
  ["CAD-151", "task", "STEP import drops colours on assemblies", "inbox", "P3", "io/step", [], 11],
  ["CAD-145", "bug", "Shell command leaves sliver faces on thin walls", "ready", "P1", "kernel/shell", ["cad-coord"], 60],
  ["CAD-109", "task", "Document the fillet edge-chain rules", "ready", "P4", "docs", [], 5760],
  ["CAD-142", "bug", "Fillet fails on edges shared by coplanar faces", "in_progress", "P1", "kernel/fillet", ["erin", "cad-coord"], 2, "38 min"],
  ["CAD-131", "task", "Port boolean regression suite to golden files", "in_progress", "P2", "tests", ["erin"], 180],
  ["CAD-139", "feature", "Variable-radius fillets", "review", "P2", "kernel/fillet", ["erin", "cad-coord"], 58],
  ["CAD-120", "bug", "Undo after fillet restores the wrong edge selection", "blocked", "P0", "editor/undo", ["erin", "cad-coord"], 1440],
  ["CAD-148", "spec", "Constraint solver v2: degrees-of-freedom report", "backlog", "P2", "sketch/solver", [], 300],
  ["CAD-117", "feature", "Measure tool: distance between two faces", "backlog", "P3", "editor/measure", [], 2880],
];

const rows = items.map(([id, kind, title, state, priority, area, assignees, upd, claim]) => ({
  id, kind, title, state, priority, area, assignees, updated: ago(upd), claim: claim ?? null, invalid: null,
}));
rows.push({ id: "CAD-97", kind: "task", title: "", state: "backlog", priority: "P2", area: "", assignees: [], updated: ago(400), claim: null,
  invalid: "items/examplecad/CAD-97.md: YAML line 6: mapping values are not allowed here" });

const batch = db.batch();
batch.set(db.doc("sys/people"), { people });
batch.set(db.doc("boards/examplecad"), { rows, counts: { open: rows.length, done: 412 } });

const body142 = `<p>Filleting an edge whose two faces are coplanar after a boolean throws <code>ErrDegenerateRollingBall</code>. Repro: <code>tests/fillet/regress/bracket-07.step</code>.</p>
<p>The edge is not a real crease, so it should be dropped from the chain instead of failing the whole fillet.</p>`;

for (const r of rows.filter((r) => !r.invalid)) {
  const is142 = r.id === "CAD-142";
  batch.set(db.doc(`items/${r.id}`), {
    id: r.id, kind: r.kind, project: "examplecad", title: r.title, state: r.state, priority: r.priority, area: r.area,
    goal: is142 ? "G3 Robust modelling" : null, roadmap: is142 ? "0.9" : null,
    done_when: is142 ? "Fillet succeeds on all 12 parts in tests/fillet/regress" : null,
    assignees: r.assignees, reporter: "erin",
    links: is142 ? [
      { type: "issue", url: "https://github.com/example/exampleCAD/issues/311" },
      { type: "pr", url: "https://github.com/example/exampleCAD/pull/318", label: "Drop coplanar edges from fillet chains" },
    ] : [],
    created: ago(is142 ? 15 * 1440 : 3 * 1440), updated: r.updated,
    body_md: "", body_html: is142 ? body142 : `<p>${r.title}.</p>`,
    reactions: is142 ? { body: { "+1": ["erin", "corin"], rocket: ["cad-coord"] }, c3: { "+1": ["erin"], eyes: ["corin"] } } : {},
    log: is142 ? [
      { id: "c5", at: ago(2), actor: "cad-coord", via: "claude-1 · w_8f2c", what: "state Ready → In progress" },
      { id: "c4", at: ago(5), actor: "erin", what: "approved (👍) comment c3" },
      { id: "c3", at: ago(19), actor: "cad-coord", via: "claude-1 · w_7d10", what: "comment",
        body_html: "<p>Proposed fix: in <code>Solve</code>, when the two faces are coplanar within <code>tol.Angular</code>, drop the edge from the chain and carry on. I will add bracket-07 as a regression case.</p><p>OK to go ahead?</p>" },
      { id: "c2", at: ago(21), actor: "cad-coord", via: "claude-1 · w_7d10", what: "linked PR exampleCAD#318" },
      { id: "c1", at: ago(79), actor: "erin", what: "assigned 🤖 cad-coord" },
      { id: "c0", at: ago(15 * 1440), actor: "erin", what: "created" },
    ] : [{ id: "c0", at: ago(3 * 1440), actor: "erin", what: "created" }],
  });
}
await batch.commit();
console.log(`seeded boards/examplecad (${rows.length} rows), ${rows.length - 1} items, sys/people`);
