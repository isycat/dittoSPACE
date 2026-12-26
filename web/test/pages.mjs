// Opens every page of the production website in Chrome, on a desktop and a phone screen, with example data that also
// has odd values in it, and fails when a page throws an error, stays empty or asks for data the example lacks.
//   node web/test/pages.mjs [--signed-in] [page ...]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
//
// It also checks that a mouse never changes the layout of the page it moves on, on a laptop whose main pointer is touch.
//
// It opens them as the local vault, and the ones that differ on a shared server also as the preview. With --signed-in it
// signs in to Firebase and reads Firestore as on a live site; run `firebase emulators:start --project demo-dittospace` in
// web/emulator first.
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import { answer, board, channels, messages, people, project, reportToken } from "./data.mjs";

const { values: flags, positionals: only } = parseArgs({ allowPositionals: true, options: { "signed-in": { type: "boolean" } } });
const root = fileURLToPath(new URL("../build/dist/js/productionExecutable", import.meta.url));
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
  settings: { path: "/settings", shows: "Example IDE", preview: true },
  report: { path: `/report/${reportToken}`, shows: "Example CAD" },
  newItem: { path: `${p}/items`, shows: "One picker for every reference", key: "c", then: "Cancel" },
  shortcuts: { path: `${p}/items`, shows: "One picker for every reference", key: "?", then: "shortcuts" },
};
const SCREENS = { desktop: { width: 1440, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };
const CONFIGS = flags["signed-in"]
  ? { "signed in": { firebase: { projectId: FIREBASE_PROJECT, apiKey: "demo", authDomain: "127.0.0.1" }, emulators: { auth: AUTH, firestoreHost: "127.0.0.1", firestorePort: 8080 } } }
  : { local: { local: true, firebase: {} }, preview: { demo: true, demoApi: true, firebase: {} } };

const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript", ".css": "text/css", ".json": "application/json", ".svg": "image/svg+xml", ".woff2": "font/woff2" };
const missing = new Set();

/** Serves the website and the example answers. */
async function serve(config, req, res) {
  const url = new URL(req.url, "http://localhost");
  const send = (status, type, body) => { res.writeHead(status, { "Content-Type": type, "Cache-Control": "no-store" }); res.end(body); };
  if (url.pathname === "/config.js") return send(200, TYPES[".js"], `window.DITTOSPACE_CONFIG = ${JSON.stringify({ project, projectName: "Example CAD", ...config })};`);
  if (url.pathname.startsWith("/api/")) {
    const path = url.pathname.slice("/api/".length);
    if (path === "session" && req.method === "POST") await makeMember(JSON.parse(await new Response(req).text()).idToken);
    const data = req.method === "GET" ? answer(path) : { ok: true, id: "alex", role: "owner" };
    if (!data) missing.add(`${req.method} ${url.pathname}`);
    return send(data ? 200 : 404, TYPES[".json"], JSON.stringify(data ?? { error: "not_found" }));
  }
  const file = normalize(join(root, decodeURIComponent(url.pathname)));
  try {
    if (!file.startsWith(root) || !extname(file)) throw new Error();
    send(200, TYPES[extname(file)] ?? "application/octet-stream", await readFile(file));
  } catch {
    if (extname(file)) send(404, "text/plain", "not found"); else send(200, TYPES[".html"], await readFile(join(root, "index.html")));
  }
}

const emulator = async (url, method, body) => {
  const r = await fetch(url, { method, headers: { Authorization: "Bearer owner", "Content-Type": "application/json" }, body: JSON.stringify(body) });
  if (!r.ok) throw new Error(`${method} ${url}: HTTP ${r.status} ${await r.text()}`);
};
/** What the server does at a sign-in: marks the account as a member. */
const makeMember = (idToken) => emulator(`${AUTH}/identitytoolkit.googleapis.com/v1/projects/${FIREBASE_PROJECT}/accounts:update`, "POST", {
  localId: JSON.parse(Buffer.from(idToken.split(".")[1], "base64url")).user_id, customAttributes: JSON.stringify({ member: true, role: "owner", mid: "alex" }),
});
const stored = (v) => v === null || v === undefined ? { nullValue: null } : typeof v === "string" ? { stringValue: v } : typeof v === "boolean" ? { booleanValue: v }
  : typeof v === "number" ? { doubleValue: v } : Array.isArray(v) ? { arrayValue: { values: v.map(stored) } } : { mapValue: { fields: fieldsOf(v) } };
const fieldsOf = (o) => Object.fromEntries(Object.entries(o).map(([k, v]) => [k, stored(v)]));
async function fillFirestore() {
  const put = (path, data) => emulator(`${FIRESTORE}/v1/projects/${FIREBASE_PROJECT}/databases/(default)/documents/${path}`, "PATCH", { fields: fieldsOf(data) });
  await put(`boards/${project}`, board);
  await put("sys/people", { people });
  await put("chat_state/alex", { channels: { design: { last_read_seq: 1, mentions: 1 } } });
  for (const c of channels) {
    await put(`channels/${c.id}`, { ...c, chunks: [{ n: 0 }] });
    await put(`channels/${c.id}/chunks/000000`, { msgs: messages });
  }
}

/** Starts Chrome and returns a function that sends it a command (Chrome DevTools Protocol), and one that ends it. */
async function startChrome(onEvent) {
  const profile = mkdtempSync(join(tmpdir(), "pages-"));
  const chrome = spawn(process.env.CHROME_BIN ?? "google-chrome", ["--headless=new", "--no-sandbox", "--no-first-run", "--no-proxy-server", "--disable-gpu",
    "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1", "--remote-debugging-port=0", `--user-data-dir=${profile}`, "about:blank"], { stdio: ["ignore", "ignore", "pipe"] });
  const address = await new Promise((resolve, reject) => {
    let text = "";
    chrome.on("error", (e) => reject(new Error(`Chrome did not start (${e.message}); set CHROME_BIN`)));
    chrome.on("exit", (code) => reject(new Error(`Chrome ended with ${code}: ${text.slice(-500)}`)));
    chrome.stderr.on("data", (d) => { text += d; const found = text.match(/listening on (ws:\S+)/); if (found) resolve(found[1]); });
  });
  const socket = new WebSocket(address);
  await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
  const waiting = new Map();
  let last = 0;
  socket.onmessage = ({ data }) => {
    const m = JSON.parse(data);
    if (!m.id) return onEvent(m);
    const { resolve, reject } = waiting.get(m.id);
    waiting.delete(m.id);
    if (m.error) reject(new Error(m.error.message)); else resolve(m.result);
  };
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    waiting.set(++last, { resolve, reject });
    socket.send(JSON.stringify({ id: last, method, params, sessionId }));
  });
  const stop = async () => {
    const ended = new Promise((resolve) => chrome.on("exit", resolve));
    chrome.kill();
    await ended;
    rmSync(profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  };
  return { send, stop };
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const problemsOf = new Map(); // by session

/** Opens a page in a tab of its own, hands `look` the tab, and returns the problems found. */
async function inTab(send, screen, look) {
  const { browserContextId } = await send("Target.createBrowserContext");
  const { targetId } = await send("Target.createTarget", { url: "about:blank", browserContextId });
  const { sessionId } = await send("Target.attachToTarget", { targetId, flatten: true });
  const problems = [];
  problemsOf.set(sessionId, problems);
  const tab = (method, params) => send(method, params, sessionId);
  const run = async (expression) => (await tab("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true })).result?.value;
  const shows = async (text) => {
    for (const end = Date.now() + PAGE_LIMIT_MS; Date.now() < end && !problems.length; await sleep(100)) {
      if (await run(`!!document.body && document.body.innerText.toLowerCase().includes(${JSON.stringify(text.toLowerCase())})`)) return;
    }
    if (!problems.length) problems.push(`does not show "${text}", but: ${(await run("document.body.innerText"))?.replace(/\s+/g, " ").slice(0, 300)}`);
  };
  const open = async (url) => {
    await tab("Runtime.enable");
    await tab("Emulation.setDeviceMetricsOverride", { ...SCREENS[screen], deviceScaleFactor: 1 });
    if (screen === "phone") await tab("Emulation.setTouchEmulationEnabled", { enabled: true });
    await tab("Page.navigate", { url });
  };
  try {
    await look({ tab, run, shows, open, problems });
  } catch (e) {
    problems.push(e.message);
  }
  await send("Target.disposeBrowserContext", { browserContextId });
  return problems;
}

const check = (send, origin, configName, page, screen) => inTab(send, screen, async ({ tab, run, shows, open, problems }) => {
  await open(origin + page.path);
  if (configName === "signed in") {
    for (const end = Date.now() + PAGE_LIMIT_MS; Date.now() < end && !(await run("typeof dsEmulatorSignIn === 'function'")); ) await sleep(100);
    await run("dsEmulatorSignIn('alex@example.com').then(() => null)");
  }
  await shows(page.shows);
  if (page.key && !problems.length) {
    await tab("Input.dispatchKeyEvent", { type: "keyDown", key: page.key, text: page.key });
    await tab("Input.dispatchKeyEvent", { type: "keyUp", key: page.key });
    await shows(page.then);
  }
  await sleep(SETTLE_MS);
});

/** A laptop with a mouse that names touch as its main pointer; `last` is the pointer used there before. */
const checkPointer = (send, origin, last) => inTab(send, "desktop", async ({ tab, run, shows, open, problems }) => {
  const expect = (ok, text) => { if (!ok) problems.push(text); };
  const layout = () => run(`JSON.stringify([...document.querySelectorAll("#root *")].map((e) => e.getBoundingClientRect()).map((r) => [r.x, r.y, r.width, r.height]))`);
  const fingerSizes = () => run("document.documentElement.hasAttribute('data-touch')");
  const move = async (x) => { await tab("Input.dispatchMouseEvent", { type: "mouseMoved", x, y: 6 }); await sleep(SETTLE_MS); };
  await tab("Page.enable");
  await tab("Page.addScriptToEvaluateOnNewDocument", { source: `
    const real = window.matchMedia.bind(window), laptop = { "(pointer: coarse)": true, "(any-pointer: coarse)": true, "(any-pointer: fine)": true };
    window.matchMedia = (q) => q in laptop ? { matches: laptop[q], addEventListener() {}, addListener() {} } : real(q);
    ${last ? `localStorage.setItem("ds-pointer", "${last}");` : ""}` });
  await open(`${origin}${p}/items`);
  await shows("One picker for every reference");
  await sleep(SETTLE_MS);
  expect(await fingerSizes() === (last === "touch"), `starts with the ${last === "touch" ? "mouse's" : "finger's"} sizes`);
  const before = await layout();
  for (const x of [500, 510, 520]) await move(x);
  expect(await layout() === before, "a mouse move changes the layout");
  await run(`document.querySelector('a[href$="/board"]').click()`);
  await sleep(SETTLE_MS);
  expect(!(await fingerSizes()), "the next page does not get the mouse's sizes");
  await tab("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: 700, y: 6 }] });
  await tab("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  await sleep(2 * SETTLE_MS);
  expect(await fingerSizes(), "a tap does not give the finger's sizes");
});

if (flags["signed-in"]) await fillFirestore();
const chrome = await startChrome(({ method, params, sessionId }) => {
  const problems = problemsOf.get(sessionId);
  if (method === "Runtime.exceptionThrown") problems?.push(params.exceptionDetails.exception?.description?.split("\n")[0] ?? params.exceptionDetails.text);
  if (method === "Runtime.consoleAPICalled" && params.type === "error") problems?.push(params.args.map((a) => a.value ?? a.description?.split("\n")[0]).join(" "));
});
let failed = 0, total = 0;
setTimeout(async () => { console.error("stopped: not finished after 5 minutes"); await chrome.stop(); process.exit(1); }, LIMIT_MS).unref();
try {
  for (const [name, config] of Object.entries(CONFIGS)) {
    const server = createServer((req, res) => serve(config, req, res).catch((e) => { res.writeHead(500); res.end(e.message); }));
    await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
    const origin = `http://127.0.0.1:${server.address().port}`;
    const jobs = Object.keys(SCREENS).flatMap((screen) => Object.entries(PAGES).filter(([id, page]) => (!only.length || only.includes(id)) && (name !== "preview" || page.preview)).map(([id, page]) => ({ id, screen, run: () => check(chrome.send, origin, name, page, screen) })));
    if (name === "local" && (!only.length || only.includes("pointer"))) {
      for (const last of ["", "mouse", "touch"]) jobs.push({ id: `pointer (last: ${last || "none"})`, screen: "laptop", run: () => checkPointer(chrome.send, origin, last) });
    }
    total += jobs.length;
    await Promise.all(Array.from({ length: AT_ONCE }, async () => {
      for (let job; (job = jobs.shift()); ) {
        const problems = await job.run();
        if (!problems.length) continue;
        failed++;
        console.error(`${name}, ${job.screen}, ${job.id}: ${[...new Set(problems)].slice(0, 3).join("; ")}`);
      }
    }));
    server.closeAllConnections();
    server.close();
  }
} finally {
  await chrome.stop();
}
for (const m of missing) console.error(`web/test/data.mjs has no answer for ${m}`);
console.log(`${total - failed} of ${total} pages are fine`);
process.exit(failed || missing.size || !total ? 1 : 0);
