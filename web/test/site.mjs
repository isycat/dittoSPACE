// The website of the production build in Chrome, for the tests in this directory.
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";
import { project } from "./data.mjs";

const root = fileURLToPath(new URL("../build/dist/js/productionExecutable", import.meta.url));
const PAGE_LIMIT_MS = 20_000;
const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript", ".css": "text/css", ".json": "application/json", ".svg": "image/svg+xml", ".woff2": "font/woff2" };

export const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** Serves the website. `api(method, path, body, query)` gives the answer to a request, or null for HTTP 404. With `refused` in it, that is the HTTP status. */
async function answerRequest(config, api, req, res) {
  const url = new URL(req.url.replace(/^\/space(?=[/?]|$)/, "") || "/", "http://localhost"); // the server takes both, too
  const send = (status, type, body) => { res.writeHead(status, { "Content-Type": type, "Cache-Control": "no-store" }); res.end(body); };
  if (url.pathname === "/config.js") return send(200, TYPES[".js"], `window.DITTOSPACE_CONFIG = ${JSON.stringify({ project, projectName: "Example CAD", ...config })};`);
  if (url.pathname.startsWith("/api/")) {
    const data = await api(req.method, url.pathname.slice("/api/".length), await new Response(req).text(), url.searchParams);
    return send(data ? data.refused ?? 200 : 404, TYPES[".json"], JSON.stringify(data ?? { error: "not_found" }));
  }
  const file = normalize(join(root, decodeURIComponent(url.pathname)));
  try {
    if (!file.startsWith(root) || !extname(file)) throw new Error();
    send(200, TYPES[extname(file)] ?? "application/octet-stream", await readFile(file));
  } catch {
    if (extname(file)) send(404, "text/plain", "not found"); else send(200, TYPES[".html"], await readFile(join(root, "index.html")));
  }
}

/** Starts a web server for the website with this config.js. */
export async function startSite(config, api) {
  const server = createServer((req, res) => answerRequest(config, api, req, res).catch((e) => { res.writeHead(500); res.end(e.message); }));
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  return { origin: `http://127.0.0.1:${server.address().port}`, stop: () => { server.closeAllConnections(); server.close(); } };
}

/** Starts Chrome. `send` gives it a command (Chrome DevTools Protocol), and `stop` ends it. */
export async function startChrome() {
  const problemsOf = new Map(); // by session
  const onEvent = ({ method, params, sessionId }) => {
    const problems = problemsOf.get(sessionId);
    if (method === "Runtime.exceptionThrown") problems?.push(params.exceptionDetails.exception?.description?.split("\n")[0] ?? params.exceptionDetails.text);
    if (method === "Runtime.consoleAPICalled" && params.type === "error") problems?.push(params.args.map((a) => a.value ?? a.description?.split("\n")[0]).join(" "));
  };
  const profile = mkdtempSync(join(tmpdir(), "pages-"));
  const chrome = spawn(process.env.CHROME_BIN ?? "google-chrome", ["--headless=new", "--no-sandbox", "--no-first-run", "--no-proxy-server", "--disable-gpu",
    "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1", "--remote-debugging-port=0", `--user-data-dir=${profile}`, "about:blank"], { stdio: ["ignore", "ignore", "pipe"] });
  const removeProfile = () => {
    // Chrome's helper processes can still write there for a moment.
    try { rmSync(profile, { recursive: true, force: true, maxRetries: 10, retryDelay: 200 }); } catch (e) { console.error(`${profile} is left over: ${e.message}`); }
  };
  // Also when a test ends without `stop`: an error, a time limit or Ctrl+C.
  const cleanUp = () => { chrome.kill(); removeProfile(); };
  process.once("exit", cleanUp);
  for (const signal of ["SIGINT", "SIGTERM"]) process.once(signal, () => process.exit(1));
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
    process.off("exit", cleanUp);
    removeProfile();
  };
  return { send, stop, problemsOf };
}

/** Opens a page in a tab of its own on a screen of this size, hands `look` the tab, and returns the problems found. */
export async function inTab({ send, problemsOf }, screen, look) {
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
    await tab("Emulation.setDeviceMetricsOverride", { ...screen, deviceScaleFactor: 1 });
    if (screen.mobile) await tab("Emulation.setTouchEmulationEnabled", { enabled: true });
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
