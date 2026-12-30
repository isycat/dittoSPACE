// Opens every page of the production website in Chrome, on a desktop and a phone screen, with example data that also
// has odd values in it, and fails when a page throws an error, stays empty or asks for data the example lacks.
//   node web/test/pages.mjs [--signed-in] [page ...]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
//
// It also checks that sizes never change on a laptop with a touch screen, whatever is moved, clicked or tapped.
//
// It opens them as the local vault, and the ones that differ on a shared server also as the preview. With --signed-in it
// signs in to Firebase and reads Firestore as on a live site; run `firebase emulators:start --project demo-dittospace` in
// web/emulator first.
import { parseArgs } from "node:util";
import { answer, board, channels, messages, people, project, reportToken, waiting } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const { values: flags, positionals: only } = parseArgs({ allowPositionals: true, options: { "signed-in": { type: "boolean" } } });
const AUTH = "http://127.0.0.1:9099", FIRESTORE = "http://127.0.0.1:8080", FIREBASE_PROJECT = "demo-dittospace";
const LIMIT_MS = 5 * 60_000, PAGE_LIMIT_MS = 20_000, SETTLE_MS = 400, AT_ONCE = 6;

/** Each page and a text it must show. `key` is pressed once it shows, and `then` must show after that. */
const p = `/p/${project}`;
const PAGES = {
  overview: { path: "/", shows: "STEP export drops part names", preview: true },
  backlog: { path: `${p}/items`, shows: "One picker for every reference" },
  board: { path: `${p}/board`, shows: "Panels fold to their header" },
  item: { path: `${p}/items/CAD-146`, shows: "What stays visible" },
  itemOverBoard: { path: `${p}/board?item=CAD-142`, shows: "What stays visible" },
  itemOdd: { path: `${p}/items/CAD-151-list`, shows: "What stays visible" },
  roadmap: { path: `${p}/roadmap`, shows: "Panels fold and dock" },
  wiki: { path: `${p}/wiki`, shows: "What stays visible" },
  wikiPage: { path: `${p}/wiki/design/panels`, shows: "What stays visible" },
  activity: { path: "/activity", shows: "Panels fold to their header" },
  chat: { path: "/chat/design", shows: "Round for buttons, square for values?" },
  announcements: { path: "/chat/announcements", shows: "The number field has a new name." },
  threads: { path: "/chat/threads", shows: "Round for buttons?" },
  mentions: { path: "/chat/mentions", shows: "the panel is ready" },
  coordinators: { path: "/coordinators", shows: "ide-coord", preview: true },
  lawbook: { path: "/lawbook", shows: "Green check before main." },
  deliveries: { path: "/deliveries", shows: "w_8f33" },
  settings: { path: "/settings", shows: "Example IDE", phoneTap: "Projects", preview: true },
  report: { path: `/report/${reportToken}`, shows: "Example CAD" },
  newItem: { path: `${p}/items`, shows: "One picker for every reference", key: "c", then: "Cancel" },
  shortcuts: { path: `${p}/items`, shows: "One picker for every reference", key: "?", then: "shortcuts" },
};
const SCREENS = { desktop: { width: 1440, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };
const CONFIGS = flags["signed-in"]
  ? { "signed in": { firebase: { projectId: FIREBASE_PROJECT, apiKey: "demo", authDomain: "127.0.0.1" }, emulators: { auth: AUTH, firestoreHost: "127.0.0.1", firestorePort: 8080 } } }
  : { local: { local: true, firebase: {} }, preview: { demo: true, demoApi: true, firebase: {} } };

const missing = new Set();
let waitingItems = [];
async function exampleApi(method, path, body, query) {
  if (query.get("approval") === "waiting") return { rows: waitingItems };
  if (path === "session" && method === "POST") await makeMember(JSON.parse(body).idToken);
  const data = method === "GET" ? answer(path) : { ok: true, id: "alex", role: "owner" };
  if (!data) missing.add(`${method} /api/${path}`);
  return data;
}

const emulator = async (url, method, body) => {
  const r = await fetch(url, { method, headers: { Authorization: "Bearer owner", "Content-Type": "application/json" }, body: JSON.stringify(body) });
  if (!r.ok) throw new Error(`${method} ${url}: HTTP ${r.status} ${await r.text()}`);
};
/** What the server does at a sign-in: marks the account as a member. */
const makeMember = (idToken, claims = { member: true, role: "owner", mid: "alex" }) => emulator(`${AUTH}/identitytoolkit.googleapis.com/v1/projects/${FIREBASE_PROJECT}/accounts:update`, "POST", {
  localId: JSON.parse(Buffer.from(idToken.split(".")[1], "base64url")).user_id, customAttributes: JSON.stringify(claims),
});
const stored = (v) => v === null || v === undefined ? { nullValue: null } : typeof v === "string" ? { stringValue: v } : typeof v === "boolean" ? { booleanValue: v }
  : typeof v === "number" ? { doubleValue: v } : Array.isArray(v) ? { arrayValue: { values: v.map(stored) } } : { mapValue: { fields: fieldsOf(v) } };
const fieldsOf = (o) => Object.fromEntries(Object.entries(o).map(([k, v]) => [k, stored(v)]));
const put = (path, data) => emulator(`${FIRESTORE}/v1/projects/${FIREBASE_PROJECT}/databases/(default)/documents/${path}`, "PATCH", { fields: fieldsOf(data) });
async function fillFirestore() {
  await put(`boards/${project}`, board);
  await put("sys/people", { people });
  await put("chat_state/alex", { channels: { design: { last_read_seq: 1, mentions: 1 } } });
  for (const c of channels) {
    await put(`channels/${c.id}`, { ...c, chunks: [{ n: 0 }] });
    await put(`channels/${c.id}/chunks/000000`, { msgs: messages });
  }
}

async function signIn(run, who = "alex") {
  for (const end = Date.now() + PAGE_LIMIT_MS; Date.now() < end && !(await run("typeof dsEmulatorSignIn === 'function'")); ) await sleep(100);
  await run(`dsEmulatorSignIn('${who}@example.com').then(() => null)`);
}

/**
 * An unapproved item that the server gives this person is marked in its own column. The filter finds all of them, also in a
 * column that is hidden. The page asks again when `waiting_rev` changes.
 */
const checkWaiting = (origin) => inTab(chrome, SCREENS.desktop, async ({ run, shows, open, problems }) => {
  const times = (title) => run(`document.body.innerText.split(${JSON.stringify(title)}).length - 1`);
  const expectTimes = async (wanted, when) => {
    for (const { title } of waiting) {
      let n;
      for (const end = Date.now() + PAGE_LIMIT_MS / 2; (n = await times(title)) !== wanted && Date.now() < end; ) await sleep(100);
      if (n !== wanted) problems.push(`"${title}" shows ${n} times ${when}, not ${wanted}`);
    }
  };
  waitingItems = waiting;
  await open(`${origin}${p}/board`);
  await signIn(run);
  await shows("Unapproved");
  const press = () => run(`[...document.querySelectorAll(".chips-x .chip")].find((e) => e.innerText.includes("Unapproved"))?.click()`);
  const marked = await run(`document.querySelector('[data-lane="inbox"] [data-row="CAD-153"]')?.innerText.includes("Unapproved") === true`);
  if (!marked) problems.push("CAD-153 is not marked in its own column");
  await press();
  await expectTimes(1, "to a reviewer who filters by unapproved");
  waitingItems = [];
  await put(`boards/${project}`, { ...board, waiting_rev: "next" });
  await expectTimes(0, "once the server gives none");
  await press();
  await shows("Panels fold to their header");
});

/** Somebody from outside gets their pages from the server: the browser asks the database for nothing. */
async function checkGuest(config) {
  let reads = [], broken = false;
  const { origin, stop } = await startSite(config, async (method, path, body) => {
    if (method === "GET" && /^items(\/|$)/.test(path)) {
      reads.push(path);
      if (broken) return { refused: 503 };
    }
    if (path === "session" && method === "POST") {
      await makeMember(JSON.parse(body).idToken, { member: true, role: "visitor", mid: "corin", guest: true });
      return { member: true, id: "corin", role: "visitor", guest: true };
    }
    const data = structuredClone(answer(path));
    if (path === "access") Object.assign(data, { actor: "corin", role: "visitor", permissions: ["PROJECTS_READ", "BACKLOG_READ", "OVERVIEW_READ", "ITEMS_CREATE", "WIKI_READ_PUBLIC"] });
    return data;
  });
  const problems = [];
  for (const id of ["overview", "board", "backlog", "item"]) {
    problems.push(...(await inTab(chrome, SCREENS.desktop, async ({ run, shows, open, problems }) => {
      await open(origin + PAGES[id].path);
      await signIn(run, "corin");
      await shows(PAGES[id].shows);
      await sleep(2 * SETTLE_MS);
      const asked = await run(`performance.getEntriesByType("resource").filter((e) => e.name.startsWith("${FIRESTORE}")).length`);
      if (asked) problems.push(`${id} asks the database ${asked} times`);
    })));
  }
  // The open item and the board behind it are read again, with the page's clock moved ahead instead of waiting.
  problems.push(...(await inTab(chrome, SCREENS.desktop, async ({ tab, run, shows, open, problems }) => {
    await tab("Page.enable");
    await tab("Page.addScriptToEvaluateOnNewDocument", { source: `
      const now = Date.now.bind(Date), every = window.setInterval.bind(window);
      window.ahead = 0; window.fiveMinutes = [];
      Date.now = () => now() + window.ahead;
      window.setInterval = (f, ms, ...rest) => { if (ms === 300000) window.fiveMinutes.push(f); return every(f, ms, ...rest); };` });
    await open(origin + PAGES.item.path);
    await signIn(run, "corin");
    await shows(PAGES.item.shows);
    await sleep(2 * SETTLE_MS);
    const comeBack = `document.dispatchEvent(new Event("visibilitychange"))`;
    const step = async (what, seconds, event, wanted) => {
      reads = [];
      await run(`window.ahead += ${seconds * 1000}; ${event}; undefined`);
      await sleep(2 * SETTLE_MS);
      const board = reads.includes("items"), item = reads.some((r) => r.endsWith("/CAD-146"));
      if (board !== wanted || item !== wanted) problems.push(`${what}: the board is ${board ? "" : "not "}read, the item is ${item ? "" : "not "}read`);
    };
    await step("back after 10 seconds", 10, comeBack, false);
    await step("back after a minute", 61, comeBack, true);
    await step("in front for 5 minutes", 300, "window.fiveMinutes.forEach((f) => f())", true);
    broken = true;
    await step("back while the server fails", 61, comeBack, true);
    broken = false;
    await step("back right after a failed read", 1, comeBack, true);
    await step("back right after a good read", 1, comeBack, false);
    if (!(await run(`document.body.innerText.toLowerCase().includes(${JSON.stringify(PAGES.item.shows.toLowerCase())})`))) problems.push("a failed read took the item away");
    problems.splice(0, problems.length, ...problems.filter((p) => !/503/.test(p)));
  })));
  stop();
  return problems;
}

const check = (origin, configName, page, screen) => inTab(chrome, SCREENS[screen], async ({ tab, run, shows, open, problems }) => {
  await open(origin + page.path);
  if (configName === "signed in") await signIn(run);
  if (screen === "phone" && page.phoneTap) {
    await shows(page.phoneTap);
    await run(`(() => { const b = [...document.querySelectorAll(".snav-row")].find((e) => e.innerText.includes(${JSON.stringify(page.phoneTap)})); if (b) b.click(); })()`);
  }
  await shows(page.shows);
  if (page.key && !problems.length) {
    await tab("Input.dispatchKeyEvent", { type: "keyDown", key: page.key, text: page.key });
    await tab("Input.dispatchKeyEvent", { type: "keyUp", key: page.key });
    await shows(page.then);
  }
  await sleep(SETTLE_MS);
});

/**
 * A laptop with a touch screen that names touch as its main pointer. Its sizes stay the same from the first paint on,
 * whatever is used: a mouse, a finger or another page. `last` is what older versions stored as the pointer used there.
 */
const checkSizes = (origin, last) => inTab(chrome, SCREENS.desktop, async ({ tab, run, shows, open, problems }) => {
  const all = "#root *", shared = ".top :is(a, button, .searchbar), .rail :is(a, a *)";
  /** [name and place among those of the same name, size] of each element that shows. */
  const sizes = (selector) => run(`(() => { const seen = {}; return JSON.stringify([...document.querySelectorAll(${JSON.stringify(selector)})].filter((e) => e.offsetWidth).map((e) => {
    const name = (e.title || e.innerText || String(e.className)).trim().split("\\n")[0];
    return [name + "#" + (seen[name] = (seen[name] ?? 0) + 1), e.getBoundingClientRect().height + " px, text " + getComputedStyle(e).fontSize];
  })); })()`);
  const mouse = (type, x, y) => tab("Input.dispatchMouseEvent", { type, x, y, button: type === "mouseMoved" ? "none" : "left", clickCount: 1 });
  const click = async (x, y) => { for (const type of ["mouseMoved", "mousePressed", "mouseReleased"]) await mouse(type, x, y); };
  const tap = async (x, y) => {
    await tab("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x, y }] });
    await tab("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  };
  const links = () => run(`[...document.querySelectorAll(".rail a[href]")].filter((e) => e.offsetWidth).map((e) => { const r = e.getBoundingClientRect(); return { name: e.innerText.trim(), x: r.x + r.width / 2, y: r.y + r.height / 2 }; })`);
  await tab("Page.enable");
  await tab("Page.addScriptToEvaluateOnNewDocument", { source: `
    const real = window.matchMedia.bind(window), laptop = { "(pointer: coarse)": true, "(any-pointer: coarse)": true, "(any-pointer: fine)": true };
    window.matchMedia = (q) => q in laptop ? { matches: laptop[q], addEventListener() {}, addListener() {} } : real(q);
    ${last ? `localStorage.setItem("ds-pointer", "${last}");` : ""}` });
  await open(`${origin}${p}/items`);
  await shows("One picker for every reference");
  await sleep(SETTLE_MS);
  const page = await sizes(all), controls = await sizes(shared);
  if (JSON.parse(controls ?? "[]").length < 10) problems.push("the shared controls were not found");
  const same = async (after, selector = shared, expected = controls) => {
    await sleep(2 * SETTLE_MS);
    // Some controls belong to a page, so the ones that are on both are compared.
    const now = Object.fromEntries(JSON.parse(await sizes(selector))), before = JSON.parse(expected).filter(([name]) => name in now);
    if (before.length < 10) problems.push(`the shared controls are not there after ${after}`);
    const changed = before.find(([name, size]) => now[name] !== size);
    if (changed) problems.push(`sizes change after ${after}: ${changed.join(" ")} -> ${now[changed[0]]}`);
  };
  await mouse("mouseMoved", 700, 6);
  await same("a mouse move", all, page);
  await tap(1100, 6);
  await same("a tap", all, page);
  await mouse("mouseMoved", 720, 6);
  await same("a mouse move after a tap", all, page);
  for (const use of [click, tap, click]) {
    for (const { name, x, y } of await links()) {
      await use(x, y);
      await same(`a ${use.name} on ${name}`);
    }
  }
});

/** A finger hits the Create button up to 24 px from its middle, though it is drawn 40 px high. Chrome itself moves a tap a few px beyond an edge onto the button, so a miss is 11 px from it. */
const checkPressArea = (origin) => inTab(chrome, SCREENS.desktop, async ({ tab, run, shows, open, problems }) => {
  const opened = () => run("!!document.querySelector('.newitem')");
  const tap = async (x, y) => {
    await tab("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x, y }] });
    await tab("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
    await sleep(SETTLE_MS);
  };
  await tab("Emulation.setTouchEmulationEnabled", { enabled: true });
  await open(`${origin}${p}/items`);
  await shows("One picker for every reference");
  const { x, y, height } = await run(`(() => { const b = [...document.querySelectorAll(".top button")].find((e) => e.offsetWidth && e.innerText.includes("Create")).getBoundingClientRect();
    return { x: b.x + b.width / 2, y: b.y + b.height / 2, height: b.height }; })()`);
  if (height !== 40) problems.push(`the Create button is ${height} px high`);
  await tap(x, y + 22);
  if (!(await opened())) problems.push("a tap 22 px from the middle of Create does nothing");
  await open(`${origin}${p}/items`);
  await shows("One picker for every reference");
  await tap(x, y + 31);
  if (await opened()) problems.push("a tap 31 px from the middle of Create opens it");
});

/** A window under 600 px wide has the finger's sizes, also with a mouse, and keeps them when it grows. */
const checkNarrow = (origin) => inTab(chrome, { width: 599, height: 900, mobile: false }, async ({ tab, run, shows, open, problems }) => {
  const larger = () => run("document.documentElement.hasAttribute('data-touch')");
  await open(`${origin}${p}/items`);
  await shows("One picker for every reference");
  if (!(await larger())) problems.push("a window of 599 px has the mouse's sizes");
  await tab("Emulation.setDeviceMetricsOverride", { ...SCREENS.desktop, deviceScaleFactor: 1 });
  await sleep(SETTLE_MS);
  if (!(await larger())) problems.push("sizes change when the window grows");
});

/** The top bar at each width where it changes: the parts that show, their height and how wide some of them are. */
const checkTopBar = (origin) => inTab(chrome, SCREENS.desktop, async ({ tab, run, shows, open, problems }) => {
  await open(`${origin}${p}/items`);
  await shows("One picker for every reference");
  for (const width of [1200, 800, 799, 660, 659, 600, 599, 390]) {
    await tab("Emulation.setDeviceMetricsOverride", { width, height: 900, mobile: false, deviceScaleFactor: 1 });
    await sleep(2 * SETTLE_MS);
    const is = JSON.parse(await run(`(() => {
      const box = (s) => { const r = document.querySelector(".top " + s)?.getBoundingClientRect(); return r?.width ? { left: r.left, right: r.right, width: r.width, height: r.height } : null; };
      return JSON.stringify({ bar: document.querySelector(".top").offsetHeight, logo: box("> .logo"), word: box("> .brand"), menu: box(".projpill"), search: box(".searchbar"), keys: box(".kbds"), create: box(".top-create"), me: box(".av") });
    })()`));
    const phone = width < 600, expect = (what, value, wanted) => { if (value !== wanted) problems.push(`top bar at ${width} px: ${what} is ${value}, not ${wanted}`); };
    expect("its height", is.bar, phone ? 56 : 64);
    expect("the logo", !!is.logo, !phone);
    expect("the wordmark", !!is.word, width >= 800);
    expect("the left edge", (is.word ?? is.menu).left, phone ? 8 : 104);
    expect("the project menu's height", is.menu.height, phone ? 48 : 40);
    expect("the search's height", is.search.height, phone ? 48 : 40);
    expect("the search's width is right", phone ? is.search.width === 48 : is.search.width >= 218 && is.search.width <= 480, true);
    expect("the key hint", !!is.keys, !phone && is.search.width >= 300);
    expect("Create's height", is.create.height, 40);
    expect("Create has its word", is.create.width > 48, width >= 660);
    expect("the avatar's width", is.me.width, 32);
    expect("the right padding", width - is.me.right, phone ? 16 : 24);
  }
});

if (flags["signed-in"]) await fillFirestore();
const chrome = await startChrome();
let failed = 0, total = 0;
setTimeout(async () => { console.error("stopped: not finished after 5 minutes"); await chrome.stop(); process.exit(1); }, LIMIT_MS).unref();
try {
  for (const [name, config] of Object.entries(CONFIGS)) {
    const { origin, stop } = await startSite(config, exampleApi);
    const jobs = Object.keys(SCREENS).flatMap((screen) => Object.entries(PAGES).filter(([id, page]) => (!only.length || only.includes(id)) && (name !== "preview" || page.preview)).map(([id, page]) => ({ id, screen, run: () => check(origin, name, page, screen) })));
    if (name === "local" && (!only.length || only.includes("sizes"))) {
      for (const last of ["", "mouse", "touch"]) jobs.unshift({ id: `sizes (last: ${last || "none"})`, screen: "laptop", run: () => checkSizes(origin, last) });
      jobs.unshift({ id: "press area", screen: "laptop", run: () => checkPressArea(origin) }, { id: "sizes", screen: "narrow", run: () => checkNarrow(origin) },
        { id: "top bar", screen: "every width", run: () => checkTopBar(origin) });
    }
    if (name === "signed in" && (!only.length || only.includes("waiting"))) jobs.push({ id: "waiting", screen: "desktop", run: () => checkWaiting(origin) });
    if (name === "signed in" && (!only.length || only.includes("guest"))) jobs.push({ id: "guest", screen: "desktop", run: () => checkGuest(config) });
    total += jobs.length;
    await Promise.all(Array.from({ length: AT_ONCE }, async () => {
      for (let job; (job = jobs.shift()); ) {
        const problems = await job.run();
        if (!problems.length) continue;
        failed++;
        console.error(`${name}, ${job.screen}, ${job.id}: ${[...new Set(problems)].slice(0, 3).join("; ")}`);
      }
    }));
    stop();
  }
} finally {
  await chrome.stop();
}
for (const m of missing) console.error(`web/test/data.mjs has no answer for ${m}`);
console.log(`${total - failed} of ${total} pages are fine`);
process.exit(failed || missing.size || !total ? 1 : 0);
