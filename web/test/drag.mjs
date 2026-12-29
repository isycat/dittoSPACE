// Moves cards, rows and roadmap entries by dragging, with a mouse and with a finger, on a laptop that has both, and checks
// what the server is asked and that everything stays where it was dropped, also after a reload.
//   node web/test/drag.mjs [picture-directory]
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const LIMIT_MS = 2 * 60_000;
const pictures = process.argv[2];

/** A server that keeps the order: items as [id, state, priority], and roadmap entries as [slug, section].
 *  An [old] one does not know places: it ignores them, and sends items without a rank. */
function vault(old = false) {
  const row = ([id, state, priority]) => ({ id, project, title: `Task ${id}`, kind: "task", state, priority, assignees: [], updated: new Date().toISOString() });
  const entry = ([slug, section]) => ({ slug, title: `Entry ${slug}`, section, state: "planned", sha: "s", progress: { total: 0 }, items: [] });
  const v = {
    requests: [], refuse: false,
    items: [["A-1", "inbox", "P2"], ["A-2", "inbox", "P3"], ["B-1", "ready", "P1"], ["B-2", "ready", "P2"], ["B-3", "ready", "P2"], ["B-4", "ready", "P2"], ["C-1", "in_progress", "P2"]].map(row),
    entries: [["one", "Now"], ["two", "Now"], ["three", "Later"], ["four", "Later"]].map(entry),
  };
  const place = (list, key, id, body) => {
    const at = list.findIndex((x) => x[key] === id);
    const [moved] = list.splice(at, 1);
    const beside = body.rank_before ?? body.rank_after;
    list.splice(beside ? list.findIndex((x) => x[key] === beside) + (body.rank_before ? 0 : 1) : at, 0, moved);
    return moved;
  };
  v.api = async (method, path, text) => {
    const [kind, , id] = path.split("/");
    if (method === "PATCH") {
      const body = JSON.parse(text);
      v.requests.push({ id, ...body });
      await sleep(150);
      if (v.refuse) return null;
      const { rank_before, rank_after, base_sha, ...fields } = body;
      if (kind === "items") return Object.assign(old ? v.items.find((x) => x.id === id) : place(v.items, "id", id, body), fields, { updated: new Date().toISOString() });
      return Object.assign(place(v.entries, "slug", id, body), fields);
    }
    // The website sorts by rank, so the server's order is sent as ranks.
    if (path === "items") return { items: v.items.map((x, i) => (old ? x : { ...x, rank: String(i).padStart(3, "0") })) };
    if (kind === "items") return { front: v.items.find((x) => x.id === id) ?? v.items[0], log: [] };
    if (kind === "roadmap") return { project, sections: ["Now", "Later"], entries: v.entries };
    return answer(path);
  };
  return v;
}

const LANES = `[...document.querySelectorAll("#root .board > .lane")].map((l) => [...l.querySelectorAll(".tc")].map((c) => c.dataset.row).join(" ")).join(" | ")`;
const GROUPS = `[...document.querySelectorAll("#root .igroup")].map((l) => [...l.querySelectorAll(".it")].map((c) => c.dataset.row).join(" ")).join(" | ")`;
const ENTRIES = `[...document.querySelectorAll("#root .rmsec")].map((l) => [...l.querySelectorAll(".rmentry")].map((c) => c.dataset.slug).join(" ")).join(" | ")`;

/** Every move: the row, the row it is dropped at and where on it (0 is its upper edge), then the order and the request. */
const VIEWS = {
  board: {
    path: `/p/${project}/board`, order: LANES, row: (id) => `.tc[data-row="${id}"]`, start: "A-1 A-2 | B-1 B-2 B-3 B-4 | C-1 |  |  | ",
    moves: [
      { name: "to another lane, between two cards", from: "A-1", to: "B-3", at: 0.2, order: "A-2 | B-1 B-2 A-1 B-3 B-4 | C-1 |  |  | ", asks: { id: "A-1", state: "ready", rank_before: "B-3" } },
      { name: "inside its lane", from: "B-4", to: "B-2", at: 0.2, order: "A-2 | B-1 B-4 B-2 A-1 B-3 | C-1 |  |  | ", asks: { id: "B-4", rank_before: "B-2" } },
      { name: "above a higher priority", from: "B-3", to: "B-1", at: 0.2, order: "A-2 | B-3 B-1 B-4 B-2 A-1 | C-1 |  |  | ", asks: { id: "B-3", priority: "P1", rank_before: "B-1" } },
      { name: "below the last card", from: "A-2", to: "C-1", at: 0.9, order: " | B-3 B-1 B-4 B-2 A-1 | C-1 A-2 |  |  | ", asks: { id: "A-2", state: "in_progress" } },
    ],
  },
  backlog: {
    path: `/p/${project}/items`, order: GROUPS, row: (id) => `.it[data-row="${id}"]`, start: "A-1 A-2 | B-1 B-2 B-3 B-4 | C-1",
    moves: [
      { name: "inside its group", from: "B-4", to: "B-2", at: 0.1, order: "A-1 A-2 | B-1 B-4 B-2 B-3 | C-1", asks: { id: "B-4", rank_before: "B-2" } },
      { name: "to another group", from: "A-1", to: "C-1", at: 0.95, order: "A-2 | B-1 B-4 B-2 B-3 | C-1 A-1", asks: { id: "A-1", state: "in_progress", rank_after: "C-1" } },
      { name: "by its title, a link", grab: " a.t", from: "B-3", to: "B-4", at: 0.1, order: "A-2 | B-1 B-3 B-4 B-2 | C-1 A-1", asks: { id: "B-3", rank_before: "B-4" } },
    ],
  },
  roadmap: {
    path: `/p/${project}/roadmap`, order: ENTRIES, row: (id) => `.rmentry[data-slug="${id}"]`, start: "one two | three four",
    moves: [
      { name: "inside its section", from: "two", to: "one", at: 0, order: "two one | three four", asks: { id: "two", rank_before: "one", base_sha: "s" } },
      { name: "to another section", from: "two", to: "four", at: 0, order: "one | three two four", asks: { id: "two", rank_before: "four", section: "Later", base_sha: "s" } },
    ],
  },
};

// The animation itself, because on a busy computer it can outlast the class tc-sliding.
const SLIDING = `document.querySelectorAll(".tc-sliding").length + document.getAnimations().filter((a) => a.transitionProperty === "transform" && a.effect.target?.matches(".tc")).length`;
/** Cards slide for a moment after a move or Escape. A place measured before they rest is not where they end up. */
const atRest = async (run) => {
  for (let i = 0; await run(SLIDING); i++) {
    if (i === 100) throw new Error("the cards never came to rest");
    await sleep(20);
  }
};

const LAPTOP = { width: 1440, height: 900, mobile: false };
/** High enough to show every row. */
const PHONE = { width: 390, height: 1300, mobile: true };

/** With an old server, the state and the priority are saved, and the row goes to the place that the server gives it. */
const checkOldServer = (origin) => inTab(chrome, LAPTOP, async ({ tab, run, shows, open, problems }) => {
  const { path, order, row } = VIEWS.board;
  await open(origin + path);
  await shows("Task A-1");
  await sleep(300);
  for (const [from, to, shown, says] of [
    ["A-1", "B-3", "A-2 | B-1 A-1 B-2 B-3 B-4 | C-1 |  |  | ", "A-1 moved to Ready, but its place there was not saved"],
    ["B-4", "B-2", "A-2 | B-1 A-1 B-2 B-3 B-4 | C-1 |  |  | ", "The place of B-4 was not saved"],
  ]) {
    const [a, b] = await run(`[${JSON.stringify(row(from))}, ${JSON.stringify(row(to))}].map((s) => { const r = document.querySelector(s).getBoundingClientRect(); return { x: r.x + 60, y: r.y, h: r.height }; })`);
    const mouse = (type, x, y) => tab("Input.dispatchMouseEvent", { type, x, y, button: "left", buttons: type === "mouseReleased" ? 0 : 1, clickCount: 1 });
    await mouse("mousePressed", a.x, a.y + a.h / 2);
    for (let i = 1; i <= 8; i++) await mouse("mouseMoved", a.x + ((b.x - a.x) * i) / 8, a.y + a.h / 2 + ((b.y + b.h * 0.2 - a.y - a.h / 2) * i) / 8);
    await sleep(60);
    await mouse("mouseReleased", b.x, b.y + b.h * 0.2);
    await shows(says);
    await sleep(300);
    const is = await run(order);
    if (is !== shown) problems.push(`${from} is shown as ${is} instead of ${shown}`);
  }
});

const checkView = (origin, server, name, finger, screen, quick) => inTab(chrome, screen, async ({ tab, run, shows, open, problems }) => {
  const view = VIEWS[name];
  const expect = (what, is, should) => { if (JSON.stringify(is) !== JSON.stringify(should)) problems.push(`${what}: ${JSON.stringify(is)} instead of ${JSON.stringify(should)}`); };
  const box = (selector) => run(`(() => { const r = document.querySelector(${JSON.stringify(selector)}).getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height }; })()`);
  const pointer = (type, x, y) => finger
    ? tab("Input.dispatchTouchEvent", { type: { down: "touchStart", move: "touchMove", up: "touchEnd" }[type], touchPoints: type === "up" ? [] : [{ x, y }] })
    : tab("Input.dispatchMouseEvent", { type: { down: "mousePressed", move: "mouseMoved", up: "mouseReleased" }[type], x, y, button: "left", buttons: type === "up" ? 0 : 1, clickCount: 1 });
  const carry = async (from, to) => {
    if (!finger) await tab("Input.dispatchMouseEvent", { type: "mouseMoved", ...from });
    await pointer("down", from.x, from.y);
    if (finger) await sleep(450);
    const steps = quick ? 2 : 8;
    for (let i = 1; i <= steps; i++) {
      await pointer("move", from.x + ((to.x - from.x) * i) / steps, from.y + ((to.y - from.y) * i) / steps);
      if (!quick) await sleep(20);
    }
  };
  const spots = async (move) => {
    await atRest(run);
    const a = await box(view.row(move.from) + (move.grab ?? "")), b = await box(view.row(move.to));
    const from = { x: a.x + Math.min(60, a.w / 2), y: a.y + a.h / 2 };
    // On a phone the next lane is off the screen: holding the card at the edge brings it in.
    if (name === "board" && (b.x < 0 || b.x + 60 > screen.width)) return { from, edge: b.x < 0 ? 8 : screen.width - 8 };
    return { from, to: { x: name === "board" ? b.x + 60 : from.x, y: b.y + b.h * move.at } };
  };
  /** Carries the row of [move] to its place. Returns the point where the pointer is. */
  const carryTo = async (move) => {
    if (name === "board" && screen.mobile) {
      await run(`document.querySelector(${JSON.stringify(view.row(move.from))}).scrollIntoView({ block: "nearest", inline: "center" })`);
      await sleep(400);
    }
    const { from, to, edge } = await spots(move);
    if (!edge) { await carry(from, to); return to; }
    const y = from.y, held = { x: edge, y };
    await carry(from, held);
    for (let i = 0; i < 100; i++) {
      const { x } = await box(view.row(move.to));
      if (x >= 0 && x + 60 < screen.width * 0.6) break;
      await sleep(30);
    }
    await pointer("move", screen.width / 2, y);
    await sleep(100);
    const b = await box(view.row(move.to)), end = { x: b.x + 60, y: b.y + b.h * move.at };
    await pointer("move", end.x, end.y);
    return end;
  };
  const picture = async (file) => writeFileSync(join(pictures, file), Buffer.from((await tab("Page.captureScreenshot", { format: "png" })).data, "base64"));

  await open(origin + view.path);
  if (finger) await tab("Emulation.setTouchEmulationEnabled", { enabled: true });
  await shows(name === "roadmap" ? "Entry one" : "Task A-1");
  await sleep(300);
  expect("at the start", await run(view.order), view.start);

  // Escape puts it back, and the click that follows opens nothing.
  if (!finger) {
    const { from, to } = await spots(view.moves[0]);
    await carry(from, to);
    await sleep(100);
    expect("carried", await run("document.querySelectorAll('.lifted').length"), 1);
    if (pictures && !quick) await picture(`${name}.png`);
    await tab("Input.dispatchKeyEvent", { type: "keyDown", key: "Escape" });
    await pointer("up", to.x, to.y);
    await sleep(100);
    expect("after Escape", [await run(view.order), await run("document.querySelectorAll('.lifted, .tc-drop, .dropline').length"), await run("location.search"), server.requests.length], [view.start, 0, "", 0]);
  }
  for (const move of view.moves) {
    server.requests.length = 0;
    const to = await carryTo(move);
    if (!quick) await sleep(60);
    if (pictures && finger && !quick && move === view.moves[0]) await picture(`${name}-touch-${screen.width}.png`);
    await pointer("up", to.x, to.y);
    await sleep(150);
    expect(`${move.name}, at once`, await run(view.order), move.order);
    await sleep(500);
    expect(`${move.name}, saved`, await run(view.order), move.order);
    const sorted = (o) => Object.fromEntries(Object.entries(o ?? {}).sort());
    expect(`${move.name}, requests`, server.requests.map(sorted), [sorted(move.asks)]);
    expect(`${move.name}, opened`, await run("location.pathname + location.search"), view.path);
  }
  // The only row of its group finds its way back.
  if (name === "backlog") {
    server.requests.length = 0;
    const { from, to } = await spots({ from: "A-2", to: "A-2", at: 0.8 });
    await carry(from, to);
    await pointer("up", to.x, to.y);
    await sleep(300);
    expect("a row put back", [await run(view.order), server.requests.length], [view.moves.at(-1).order, 0]);
  }
  await open("about:blank");
  await open(origin + view.path);
  await shows(name === "roadmap" ? "Entry one" : "Task A-1");
  await sleep(300);
  expect("after a reload", await run(view.order), view.moves.at(-1).order);

  // A move that the server refuses goes back.
  if (name === "board") {
    server.refuse = true;
    const to = await carryTo({ from: "C-1", to: "B-1", at: 0.2 });
    server.requests.length = 0;
    await pointer("up", to.x, to.y);
    await sleep(700);
    expect("refused requests", server.requests.length, 1);
    expect("after a refusal", await run(view.order), view.moves.at(-1).order);
  }
});

/** Checks DS-ALIGN-55: empty tinted gap, 120ms neighbour slides (within lane, across lanes, Escape), no landing flicker while holding still, and live priority preview on the carried card. */
const checkBoardSlide = (origin) => inTab(chrome, LAPTOP, async ({ tab, run, shows, open, problems }) => {
  const { path, row } = VIEWS.board;
  await open(origin + path);
  await shows("Task A-1");
  await sleep(300);
  const box = (sel) => run(`(() => { const r = document.querySelector(${JSON.stringify(sel)}).getBoundingClientRect(); return { x: r.x, y: r.y, w: r.width, h: r.height }; })()`);
  const mouse = (type, x, y) => tab("Input.dispatchMouseEvent", { type, x, y, button: "left", buttons: type === "mouseReleased" ? 0 : 1, clickCount: 1 });
  // Noted when a slide starts, because on a busy computer it can be over before the next look at the page.
  await run(`window.slides = {}; document.addEventListener("transitionrun", (e) => {
    const el = e.target;
    if (e.propertyName !== "transform" || !el.matches(".tc[data-row]")) return;
    const s = getComputedStyle(el);
    slides[el.dataset.row] = { dur: s.transitionDuration, ease: s.transitionTimingFunction, prop: s.transitionProperty, sliding: el.classList.contains("tc-sliding") };
  }); 0`);
  const forgetSlides = async () => { await atRest(run); await run("window.slides = {}; 0"); };
  const slideState = async (id) => {
    for (let i = 0; i < 50; i++) {
      const s = await run(`slides[${JSON.stringify(id)}] ?? null`);
      if (s) return s;
      await sleep(20);
    }
    return null;
  };
  const gapIndex = (laneState) => run(`(() => {
    const lane = document.querySelector('[data-lane="' + ${JSON.stringify(laneState)} + '"]');
    if (!lane) return -1;
    const kids = [...lane.querySelectorAll('.tc:not(.carried), .tc-drop')];
    return kids.findIndex((e) => e.classList.contains('tc-drop'));
  })()`);

  // 1. Across lanes: A-1 (inbox) -> ready above B-2; check empty gap, both lanes slide, and holding still never flickers.
  const a1 = await box(row("A-1"));
  const b2 = await box(row("B-2"));
  const target = { x: b2.x + 60, y: b2.y + b2.h * 0.42 };
  await mouse("mousePressed", a1.x + 60, a1.y + a1.h / 2);
  await mouse("mouseMoved", a1.x + 75, a1.y + a1.h / 2);
  await sleep(40);
  await mouse("mouseMoved", target.x, target.y);
  await sleep(30);
  const gapInfo = await run(`(() => {
    const g = document.querySelector('.tc-drop');
    if (!g) return null;
    const s = getComputedStyle(g);
    return { text: g.innerText.trim(), kids: g.children.length, shadow: s.boxShadow, border: s.borderTopWidth, h: Math.round(g.getBoundingClientRect().height) };
  })()`);
  if (!gapInfo) problems.push("missing .tc-drop");
  else {
    if (gapInfo.text !== "" || gapInfo.kids !== 0) problems.push(`gap not empty: ${JSON.stringify(gapInfo)}`);
    if (gapInfo.shadow !== "none" || gapInfo.border !== "0px") problems.push(`gap has outline: ${JSON.stringify(gapInfo)}`);
  }
  const crossA2 = await slideState("A-2");
  const crossB2 = await slideState("B-2");
  if (!crossA2?.sliding || crossA2.dur !== "0.12s") problems.push(`source lane did not slide 120ms: ${JSON.stringify(crossA2)}`);
  if (!crossB2?.sliding || crossB2.dur !== "0.12s") problems.push(`target lane did not slide 120ms: ${JSON.stringify(crossB2)}`);

  const samples = [];
  for (let i = 0; i < 10; i++) {
    samples.push(await gapIndex("ready"));
    await sleep(16);
  }
  const unique = [...new Set(samples)];
  if (unique.length !== 1 || unique[0] < 0) problems.push(`landing index flickered while still: ${JSON.stringify(samples)}`);

  // 2. Escape: both lanes slide back in 120ms.
  await forgetSlides();
  await tab("Input.dispatchKeyEvent", { type: "keyDown", key: "Escape" });
  await mouse("mouseReleased", target.x, target.y);
  await sleep(25);
  const escA2 = await slideState("A-2");
  const escB2 = await slideState("B-2");
  if (!escA2?.sliding || escA2.dur !== "0.12s") problems.push(`source lane did not slide on Escape: ${JSON.stringify(escA2)}`);
  if (!escB2?.sliding || escB2.dur !== "0.12s") problems.push(`target lane did not slide on Escape: ${JSON.stringify(escB2)}`);

  // 3. Within a lane: B-3 (P2) above B-1 (P1) -> slides B-1 & updates carried card's priority icon + pulse.
  await forgetSlides();
  const b3 = await box(row("B-3"));
  const b1 = await box(row("B-1"));
  await mouse("mousePressed", b3.x + 60, b3.y + b3.h / 2);
  await mouse("mouseMoved", b3.x + 60, b3.y + b3.h / 2 - 14);
  await sleep(40);
  await mouse("mouseMoved", b1.x + 60, b1.y + b1.h * 0.2);
  await sleep(30);
  const inLaneB1 = await slideState("B-1");
  if (!inLaneB1?.sliding || inLaneB1.dur !== "0.12s") problems.push(`within-lane neighbour did not slide 120ms: ${JSON.stringify(inLaneB1)}`);
  const ghostP1 = await run(`(() => {
    const g = document.querySelector('.lifted');
    return g ? { attr: g.getAttribute('data-preview-prio'), hasP1: !!g.querySelector('.prio.p1:not(.prio-pulse)'), hasPulse: !!g.querySelector('.prio-pulse.p1') } : null;
  })()`);
  if (!ghostP1?.hasP1 || ghostP1.attr !== "P1" || !ghostP1.hasPulse) problems.push(`carried card priority preview/pulse missing: ${JSON.stringify(ghostP1)}`);
  await tab("Input.dispatchKeyEvent", { type: "keyDown", key: "Escape" });
  await mouse("mouseReleased", b1.x + 60, b1.y + b1.h * 0.2);
  await sleep(160);
});

const chrome = await startChrome();
setTimeout(async () => { console.error("stopped: not finished after 2 minutes"); await chrome.stop(); process.exit(1); }, LIMIT_MS).unref();
let failed = 0, total = 0;
try {
  const jobs = Object.keys(VIEWS).flatMap((name) => [
    [name, "mouse", LAPTOP], [name, "quick mouse", LAPTOP], [name, "finger", LAPTOP], [name, "finger", PHONE],
  ]);
  const oldServer = async () => {
    const { origin, stop } = await startSite({ local: true, firebase: {} }, vault(true).api);
    const problems = await checkOldServer(origin);
    stop();
    total++;
    if (problems.length) { failed++; console.error(`board, old server: ${problems.slice(0, 3).join("; ")}`); }
  };
  const boardSlide = async () => {
    const { origin, stop } = await startSite({ local: true, firebase: {} }, vault().api);
    const problems = await checkBoardSlide(origin);
    stop();
    total++;
    if (problems.length) { failed++; console.error(`board, slide & preview: ${problems.slice(0, 3).join("; ")}`); }
  };
  const tasks = [oldServer, boardSlide, ...jobs.map(([name, hand, screen]) => async () => {
    const server = vault();
    const { origin, stop } = await startSite({ local: true, firebase: {} }, server.api);
    const problems = await checkView(origin, server, name, hand === "finger", screen, hand.startsWith("quick"));
    stop();
    total++;
    if (problems.length) { failed++; console.error(`${name}, ${hand}, ${screen.width} wide: ${problems.slice(0, 3).join("; ")}`); }
  })];
  // Cap parallel tabs so 2-core CI runners don't starve pointer/recomposition timers.
  const AT_ONCE = 4;
  for (let i = 0; i < tasks.length; i += AT_ONCE) {
    await Promise.all(tasks.slice(i, i + AT_ONCE).map((runTask) => runTask()));
  }
} finally {
  await chrome.stop();
}
console.log(`${total - failed} of ${total} drag checks are fine`);
process.exit(failed || !total ? 1 : 0);
