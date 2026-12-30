// Moves pages in the wiki's page list by dragging and with keys, with a mouse and with a finger, and restores an older version.
// Checks what the server is asked and that the list stays as it was left, also after a reload.
//   node web/test/wiki.mjs
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const LIMIT_MS = 60_000;
const LAPTOP = { width: 1440, height: 900, mobile: false };
const PHONE = { width: 390, height: 900, mobile: true };
const parentOf = (path) => path.slice(0, Math.max(0, path.lastIndexOf("/")));

/** A server that moves and orders pages. */
function wiki() {
  const w = { paths: ["design", "design/keys", "design/menus", "plan", "public", "public/faq"], requests: [], restored: false };
  const sort = (parent, names) => {
    const walk = (at) => {
      const here = w.paths.filter((p) => parentOf(p) === at);
      if (at === parent) here.sort((a, b) => names.indexOf(a.split("/").pop()) - names.indexOf(b.split("/").pop()));
      return here.flatMap((p) => [p, ...walk(p)]);
    };
    w.paths = walk("");
  };
  const title = (path) => (path ? `Page ${path.split("/").pop()}` : "Home");
  w.api = async (method, path, text, query) => {
    const [, , what, ...rest] = path.split("/");
    if (!path.startsWith(`wiki/${project}/`)) return answer(path);
    if (method !== "GET") {
      const body = JSON.parse(text);
      w.requests.push({ what, ...body });
      await sleep(100);
      if (what === "order") sort(body.parent, body.names);
      if (what === "move") {
        w.paths = w.paths.map((p) => (p === body.path || p.startsWith(`${body.path}/`) ? body.new_path + p.slice(body.path.length) : p));
        sort(parentOf(body.new_path), body.order);
        return { path: body.new_path };
      }
      if (what === "restore") w.restored = true;
      return {};
    }
    const page = rest.join("/");
    if (what === "tree") return { pages: w.paths.map((p) => ({ path: p, title: title(p), folder: p === "public", children: w.paths.filter((c) => parentOf(c) === p).length })) };
    if (what === "pages") return { space: project, path: page, title: title(page), sha: w.restored ? "new" : "now", body_md: w.restored ? "The old text" : "The new text", tags: [], children: [], breadcrumbs: [], backlinks: [] };
    if (what === "history") return { commits: [["v2", "Edited"], ["v1", "Created"]].map(([sha, message]) => ({ sha, message, author: "alex", date: new Date().toISOString(), path: page, exists: true })) };
    if (what === "version") return query.get("commit") === "v2"
      ? { exists: true, diff: [{ op: "-", text: "The old text" }, { op: "+", text: "The new text" }], details: [{ field: "title", from: "Before", to: "After" }] }
      : { exists: true, diff: [{ op: "+", text: "The old text" }], details: [] };
    return answer(path);
  };
  return w;
}

// Without the carried copy, which settles for a moment after a drop.
const LIST = `[...document.querySelectorAll(".wtree .wnode:not(.lifted) [data-wpath]")].map((a) => a.dataset.wpath).join(" ")`;
const START = "design design/keys design/menus plan public public/faq";

/** Each move: the page, the row it is dropped at and where on it (0 is its upper edge), how far to the side, then the list and the request. */
const MOVES = [
  // The first row that moves up under the pointer is one that can't be dragged itself.
  { name: "to the top", from: "plan", to: "design", at: 0.1, list: "plan design design/keys design/menus public public/faq", asks: { what: "order", parent: "", names: ["plan", "design", "public"] } },
  { name: "inside its parent", from: "design/menus", to: "design/keys", at: 0.1, list: "plan design design/menus design/keys public public/faq", asks: { what: "order", parent: "design", names: ["menus", "keys"] } },
  { name: "under another page", from: "design/keys", to: "plan", at: 0.5, list: "plan plan/keys design design/menus public public/faq", asks: { what: "move", path: "design/keys", new_path: "plan/keys", order: ["keys"] } },
  { name: "out to the top level", from: "design/menus", to: "public", at: 0.1, aside: -20, list: "plan plan/keys design menus public public/faq", asks: { what: "move", path: "design/menus", new_path: "menus", order: ["plan", "design", "menus", "public"] } },
];

const check = (origin, server, screen, hand) => inTab(chrome, screen, async ({ tab, run, shows, open, problems }) => {
  const finger = hand === "finger";
  const expect = (what, is, should) => { if (JSON.stringify(is) !== JSON.stringify(should)) problems.push(`${what}: ${JSON.stringify(is)} instead of ${JSON.stringify(should)}`); };
  const box = (selector) => run(`(() => { const r = document.querySelector(${JSON.stringify(selector)}).getBoundingClientRect(); return { x: r.x, y: r.y, h: r.height }; })()`);
  const pointer = (type, x, y) => finger
    ? tab("Input.dispatchTouchEvent", { type: { down: "touchStart", move: "touchMove", up: "touchEnd" }[type], touchPoints: type === "up" ? [] : [{ x, y }] })
    : tab("Input.dispatchMouseEvent", { type: { down: "mousePressed", move: "mouseMoved", up: "mouseReleased" }[type], x, y, button: "left", buttons: type === "up" ? 0 : 1, clickCount: 1 });
  const press = (key, modifiers = 0) => tab("Input.dispatchKeyEvent", { type: "keyDown", key, modifiers });
  const click = (selector) => run(`document.querySelector(${JSON.stringify(selector)}).click()`);
  const clickText = (text) => run(`[...document.querySelectorAll("button")].find((b) => b.innerText.includes(${JSON.stringify(text)})).click()`);
  const ready = async () => {
    await shows("The new text");
    if (screen.mobile) { await click('button[title="Pages"]'); await sleep(700); }
    for (let i = 0; i < 5 && await run(`!!document.querySelector('.wtree button[title="Expand"]')`); i++) { await click('.wtree button[title="Expand"]'); await sleep(60); }
  };
  /** Picks the row up first, because the rows below it move up then. */
  const carry = async ({ from, to, at, aside = 0 }) => {
    const a = await box(`[data-drag="${from}"]`), x = a.x + 70, y = a.y + a.h / 2;
    if (!finger) await tab("Input.dispatchMouseEvent", { type: "mouseMoved", x, y });
    await pointer("down", x, y);
    if (finger) await sleep(400);
    await pointer("move", x, y - 9);
    await sleep(60);
    const b = await box(`.wtree .wnode:has([data-wpath="${to}"])`), end = b.y + b.h * at;
    for (let i = 1; i <= 6; i++) { await pointer("move", x + (aside * i) / 6, y - 9 + ((end - y + 9) * i) / 6); await sleep(16); }
    await sleep(60);
    return [x + aside, end];
  };

  await open(`${origin}/p/${project}/wiki`);
  await ready();
  expect("at the start", await run(LIST), START);
  if (!finger) {
    const end = await carry(MOVES[0]);
    expect("carried", await run("document.querySelectorAll('.lifted').length + ' ' + document.querySelectorAll('.dropline').length"), "1 1");
    await press("Escape");
    await pointer("up", ...end);
    await sleep(100);
    expect("after Escape", [await run(LIST), server.requests.length, await run("document.querySelectorAll('.lifted, .dropline, .carried').length")], [START, 0, 0]);
  }
  for (const move of MOVES) {
    server.requests.length = 0;
    await pointer("up", ...await carry(move));
    await sleep(60);
    expect(`${move.name}, at once`, await run(LIST), move.list);
    await sleep(500);
    expect(`${move.name}, saved`, await run(LIST), move.list);
    expect(`${move.name}, requests`, server.requests, [move.asks]);
  }
  expect("opened by dragging", await run("location.pathname"), `/p/${project}/wiki`);

  // A page becomes readable for visitors only after a yes.
  server.requests.length = 0;
  await pointer("up", ...await carry({ from: "design", to: "public", at: 0.5 }));
  await shows("Make Page design public?");
  expect("before the yes", server.requests, []);
  await clickText("Cancel");
  await sleep(300);
  expect("after Cancel", [await run(LIST), server.requests.length], [MOVES.at(-1).list, 0]);

  if (!finger) {
    await run(`document.querySelector('[data-wpath="menus"]').focus()`);
    await press("ArrowUp", 1);
    await sleep(500);
    expect("Alt and the up key", [await run(LIST), await run("document.activeElement.dataset.wpath")], ["plan plan/keys menus design public public/faq", "menus"]);
  }
  const before = await run(LIST);
  await tab("Page.reload");
  await sleep(300);
  await ready();
  expect("after a reload", await run(LIST), before);

  await open(`${origin}/p/${project}/wiki/plan`);
  await shows("The new text");
  await click('button[title="History"]');
  await shows("Created");
  await click(".whc");
  await shows("Before → After");
  expect("restoring the newest version", await run(`document.body.innerText.includes("Restore this version")`), false);
  await run(`document.querySelectorAll(".whc")[1].click()`);
  await shows("Restore this version");
  server.requests.length = 0;
  await clickText("Restore this version");
  await sleep(500);
  expect("restore", server.requests, [{ what: "restore", path: "plan", commit: "v1", base_sha: "now" }]);
  await run(`document.querySelector('.whist button[title="Close"]').click()`);
  await shows("The old text");
});

const chrome = await startChrome();
setTimeout(async () => { console.error("stopped: not finished after a minute"); await chrome.stop(); process.exit(1); }, LIMIT_MS).unref();
let failed = 0;
const jobs = [[LAPTOP, "mouse"], [LAPTOP, "finger"], [PHONE, "finger"]];
try {
  await Promise.all(jobs.map(async ([screen, hand]) => {
    const server = wiki();
    const { origin, stop } = await startSite({ local: true, firebase: {} }, server.api);
    const problems = await check(origin, server, screen, hand);
    stop();
    if (problems.length) { failed++; console.error(`${hand}, ${screen.width} wide: ${problems.slice(0, 4).join("; ")}`); }
  }));
} finally {
  await chrome.stop();
}
console.log(`${jobs.length - failed} of ${jobs.length} wiki checks are fine`);
process.exit(failed ? 1 : 0);
