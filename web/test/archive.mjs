// Archives and restores a channel in the production website in Chrome, on a desktop and a phone screen.
//   node web/test/archive.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const chrome = await startChrome();
let failed = 0;

/** `archived`: the ids that are archived from the start. `may`: whether I may archive and delete channels. */
async function check(name, { archived = [], may = true, mobile = false, refuse = false }, path, look) {
  const channel = (id, more) => ({ id, name: id, kind: "channel", topic: "", members: [], coordinators: [], project: "", public: true, seq: 3, last_read_seq: 1, unread_count: 2, archived: archived.includes(id), ...more });
  const channels = [channel("general"), channel("launch"), channel("party"), channel("examplecad", { project: "examplecad" })];
  const calls = [];
  const site = await startSite({ local: true, firebase: {} }, async (method, path) => {
    const [, id, action] = path.match(/^chat\/channels\/([^/]+)\/(archive|restore)$/) ?? [];
    if (method === "POST" && id) {
      calls.push(`${action} ${id}`);
      if (refuse) return null;
      channels.find((c) => c.id === id).archived = action === "archive";
      return { id, archived: action === "archive" };
    }
    if (method !== "GET") return { ok: true };
    if (path === "chat/channels") return { channels };
    const data = structuredClone(answer(path));
    if (path === "access" && !may) Object.assign(data, { role: "contributor", permissions: data.permissions.filter((p) => !["ADMIN", "CHANNELS_DELETE"].includes(p)) });
    return data;
  });
  const size = mobile ? { width: 390, height: 800, mobile: true } : { width: 1300, height: 900, mobile: false };
  const problems = await inTab(chrome, size, async ({ tab, run, open, shows }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 8000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}; calls: ${JSON.stringify(calls)}`);
    };
    const equal = (what, got, want) => { if (JSON.stringify(got) !== JSON.stringify(want)) throw new Error(`${what}: ${JSON.stringify(got)} instead of ${JSON.stringify(want)}`); };
    /** The rows under "Channels", with what stands in them. */
    const list = () => run(`(() => { const out = []; let e = [...document.querySelectorAll(".rooms .h")].find((h) => h.innerText.startsWith("Channels")).nextElementSibling;
      for (; e && !e.matches(".h"); e = e.nextElementSibling) out.push(e.innerText.replace(/\\s+/g, " ").trim()); return out; })()`);
    const menu = async (id) => {
      await run(`document.querySelector('.rooms a[href$="/chat/${id}"]').dispatchEvent(new MouseEvent("contextmenu", { bubbles: true, cancelable: true, clientX: 150, clientY: 300 }))`);
      await until('document.querySelector(".popmenu .mi")');
      return run('[...document.querySelectorAll(".popmenu .mi")].map((e) => e.innerText.trim())');
    };
    const pick = async (label) => { await run(`[...document.querySelectorAll(".popmenu .mi")].find((e) => e.innerText.trim() === "${label}").click()`); await sleep(200); };
    await tab("Emulation.setFocusEmulationEnabled", { enabled: true });
    await open(site.origin + path);
    await until('document.querySelector(".rooms .h") && document.querySelector(".msg")');
    await sleep(300);
    if (mobile) { await run('document.querySelector(".chtitle").click()'); await sleep(300); }
    await look({ calls, run, until, equal, list, menu, pick, shows });
    if (process.env.SHOT) { const { data } = await tab("Page.captureScreenshot", { format: "png" }); (await import("node:fs")).writeFileSync(`${process.env.SHOT}/${name.replace(/\W+/g, "-")}.png`, Buffer.from(data, "base64")); }
  });
  site.stop();
  // The browser itself reports the refused request.
  const left = problems.filter((p) => !(refuse && /404/.test(p)));
  if (left.length) failed++;
  console.log(`${left.length ? "FAIL" : "ok  "} ${name}${left.map((p) => `\n     ${p}`).join("")}`);
}

const line = 'document.querySelector(".thread .archline")';
const box = 'document.querySelector(".send.main")';
const undo = 'document.querySelector(".undo-snack .undo-btn")';
await Promise.all([
  check("archive another channel and undo", {}, "/chat/general", async ({ calls, run, until, equal, list, menu, pick }) => {
    equal("the list", await list(), ["general", "launch 2", "party 2"]);
    equal("the menu", await menu("launch"), ["Channel settings", "Archive channel", "Delete channel…"]);
    await pick("Archive channel");
    await until(undo);
    equal("the toast", await run('document.querySelector(".undo-msg").innerText'), "Archived #launch");
    equal("the list", await list(), ["general", "party 2", "Archived 1"]);
    await run(`${undo}.click()`);
    await until(`!document.querySelector(".archrow")`);
    equal("the list", await list(), ["general", "launch 2", "party 2"]);
    equal("calls", calls, ["archive launch", "restore launch"]);
  }),
  check("archive the open channel, read it, restore it", {}, "/chat/launch", async ({ calls, run, until, equal, list, menu, pick }) => {
    await until(box);
    await menu("launch"); await pick("Archive channel");
    await until(line);
    equal("still open", await run("location.pathname"), "/chat/launch");
    equal("the line", await run(`${line}.innerText.replace(/\\s+/g, " ")`), "This channel is archived. Restore");
    equal("a message box", await run(`!!${box}`), false);
    equal("messages", await run('document.querySelectorAll(".thread .msg").length'), 3);
    equal("tools that write", await run(`[...document.querySelectorAll('.msgtools [title="Add reaction"], .msgtools [title="Reply in thread"], .msgtools [title="Quote"]')].length`), 0);
    equal("the list", await list(), ["general", "party 2", "Archived 1", "launch"]);
    equal("its menu", await menu("launch"), ["Channel settings", "Restore", "Delete channel…"]);
    await run("document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))");
    await run(`document.querySelector(".replies").click()`);
    await until('document.querySelector(".tstream .msg")');
    equal("a box in the thread", await run('!!document.querySelector(".tsend")'), false);
    await run(`${line}.querySelector("button").click()`);
    await until(box);
    equal("calls", calls, ["archive launch", "restore launch"]);
  }),
  check("the row folds and unfolds", { archived: ["launch", "party"] }, "/chat/general", async ({ run, equal, list }) => {
    equal("folded", await list(), ["general", "Archived 2"]);
    await run('document.querySelector(".archrow").click()'); await sleep(100);
    equal("unfolded", await list(), ["general", "Archived 2", "launch", "party"]);
    equal("said to screen readers", await run('document.querySelector(".archrow").getAttribute("aria-expanded")'), "true");
    await run('document.querySelector(".archrow").click()'); await sleep(100);
    equal("folded", await list(), ["general", "Archived 2"]);
  }),
  check("an archived channel opened by its address", { archived: ["launch"] }, "/chat/launch", async ({ until, equal, list }) => {
    await until(line);
    equal("unfolded", await list(), ["general", "party 2", "Archived 1", "launch"]);
  }),
  check("general and a project's own channel stay", {}, "/chat/general", async ({ equal, menu, pick }) => {
    equal("general", await menu("general"), ["Channel settings"]);
    await pick("Channel settings");
    equal("the project's own", await menu("examplecad"), ["Channel settings", "Delete channel…"]);
  }),
  check("without the right", { archived: ["launch"], may: false }, "/chat/launch", async ({ until, equal, menu, run }) => {
    await until(line);
    equal("the line", await run(`${line}.innerText.trim()`), "This channel is archived.");
    equal("the menu", await menu("party"), ["Channel settings"]);
  }),
  check("a refusal changes nothing and says so", { refuse: true }, "/chat/general", async ({ equal, list, menu, pick, shows }) => {
    await menu("launch"); await pick("Archive channel");
    await shows("Archiving #launch failed");
    equal("the list", await list(), ["general", "launch 2", "party 2"]);
  }),
  check("the list on a phone", { archived: ["launch"], mobile: true }, "/chat/launch", async ({ run, equal, list }) => {
    equal("unfolded", await list(), ["general", "party 2", "Archived 1", "launch"]);
    equal("the row is high enough for a finger", await run('document.querySelector(".archrow").offsetHeight >= 48'), true);
  }),
  check("the line on a phone", { archived: ["launch"], mobile: true }, "/chat/launch", async ({ run, until, equal }) => {
    await run(`document.querySelector('.rooms a[href$="/chat/launch"]').click()`); await sleep(400);
    await until(line);
    equal("in view", await run(`(() => { const r = ${line}.getBoundingClientRect(); return r.height > 0 && r.bottom <= innerHeight; })()`), true);
  }),
]);
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
