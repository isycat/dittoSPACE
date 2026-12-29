// Works the dialogs, lists and settings fields of the production website with keys in Chrome: Enter runs the main button
// with what is entered now, Escape asks before anything written is lost, and the focus goes in and comes back.
//   node web/test/dialogs.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2];
const LIST = `/p/${project}/items`, SHOWN = "One picker for every reference";
const KEYS = { Enter: [13, "\r"], Escape: [27], Tab: [9], ArrowDown: [40], ArrowUp: [38], " ": [32, " "] };
const asks = `!!document.querySelector(".discard-dlg")`;
const lit = `[...document.querySelectorAll("[data-row]")].findIndex((r) => r.classList.contains("kf") || r.querySelector(".kf") || r.closest(".kf"))`;

let sent;
const api = async (method, path, text) => {
  if (method === "GET") return answer(path);
  sent.push({ method, path, body: text ? JSON.parse(text) : null });
  return { ok: true, id: "CAD-146" };
};

const TESTS = {
  "a new item is created with Enter on the dialog, with the title typed last": [LIST, SHOWN, async ({ run, until, key, type }) => {
    await key("c");
    await until(`document.activeElement?.getAttribute("aria-label") === "Title"`);
    await type("Example title");
    await run(`document.querySelector(".newitem").focus()`);
    await key("Enter");
    await until(() => sent.some((s) => s.method === "POST" && s.path === "items" && s.body.title === "Example title"));
  }],
  "Enter counts what was typed right before it": [LIST, SHOWN, async ({ run, until, key }) => {
    await key("c");
    await until(`document.activeElement?.getAttribute("aria-label") === "Title"`);
    // In one go, so that nothing is drawn in between.
    await run(`(() => {
      document.execCommand("insertText", false, "Example title");
      const dialog = document.querySelector(".newitem");
      dialog.focus();
      dialog.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    })()`);
    await until(() => sent.some((s) => s.method === "POST" && s.path === "items" && s.body.title === "Example title"));
  }],
  "Escape asks before a new item's description is lost": [LIST, SHOWN, async ({ run, until, key, type }) => {
    await key("c");
    await until(`!!document.querySelector(".newitem [contenteditable], .newitem textarea")`);
    await run(`document.querySelector(".newitem [contenteditable], .newitem textarea").focus()`);
    await type("Something written");
    await key("Escape");
    await until(asks);
    await key("Escape");
    await until(`!(${asks}) && !!document.querySelector(".newitem")`);
  }],
  "an empty new item closes at once, and the focus goes back": [LIST, SHOWN, async ({ run, until, key }) => {
    await run(`(() => { const b = [...document.querySelectorAll("button")].find((b) => /^New( item)?$/.test(b.innerText.trim())) ?? document.querySelector("button.fab, .top button"); b.id = "opener"; b.focus(); })()`);
    await key("c");
    await until(`document.activeElement?.getAttribute("aria-label") === "Title"`);
    await key("Escape");
    await until(`!document.querySelector(".newitem") && document.activeElement?.id === "opener"`);
  }],
  "the profile is saved with Enter as it reads now, and Escape asks": ["/", "Example CAD", async ({ run, until, key, type, click }) => {
    const open = async () => {
      await click(`document.querySelector('[aria-label*="ccount"], .me, .top .av')`);
      await click(`[...document.querySelectorAll('[role="menuitem"]')].find((e) => /profile/i.test(e.innerText))`);
      await until(`!!document.querySelector(".profile")`);
      await run(`document.querySelector('.profile input[placeholder^="What are"]').focus()`);
      await type("Reading");
    };
    await open();
    await key("Escape");
    await until(asks);
    await key("Enter");
    await until(`!document.querySelector(".profile")`);
    await open();
    await run(`document.querySelector(".profile").focus()`);
    await key("Enter");
    await until(() => sent.some((s) => s.path === "me" && s.body.status === "Reading"));
  }],
  "an item opens to be read, and Escape asks before a comment is lost": [`${LIST}?item=CAD-142`, "What stays visible", async ({ run, until, key, type }) => {
    await until(`document.activeElement?.classList.contains("itemmodal")`);
    await run(`[...document.querySelectorAll(".itemmodal textarea, .itemmodal [contenteditable=true]")].at(-1).focus()`);
    await type("A comment");
    await sleep(100);
    await key("Escape");
    await until(asks);
  }],
  "arrows move in the list, and not behind a dialog": [LIST, SHOWN, async ({ run, until, key }) => {
    await key("ArrowDown"); await key("ArrowDown");
    await until(`${lit} === 1`);
    await key("?");
    await until(`!!document.querySelector(".itemmodal.keys")`);
    await key("ArrowDown"); await key("Enter");
    await sleep(200);
    if (await run(`${lit} !== 1 || location.search.includes("item=")`)) throw new Error("the list moved behind the dialog");
    await key("Escape");
    await until(`!document.querySelector(".itemmodal.keys")`);
    await key("Escape");
    await until(`${lit} === -1`);
  }],
  "Enter and Space fold the heading that Tab reached, also after a row was marked": [LIST, SHOWN, async ({ run, until, key }) => {
    const head = `document.querySelector(".ghead")`, open = (is) => `${head}.getAttribute("aria-expanded") === "${is}" && document.activeElement === ${head}`;
    await key("ArrowDown");
    await until(`${lit} === 0`);
    await run(`(() => { const all = [...document.querySelectorAll("button")]; all[all.indexOf(${head}) - 1].focus(); })()`);
    await key("Tab");
    await until(open(true));
    await key("Enter");
    await until(open(false));
    await key(" ");
    await until(open(true));
    if (await run(`location.search.includes("item=")`)) throw new Error("Enter opened the marked row");
  }],
  "a page is deleted with Enter in the question": [`/p/${project}/wiki/design/panels`, "What stays visible", async ({ run, until, key, click }) => {
    const row = `document.querySelector('.wtree [data-wpath="design/panels"]')`;
    await until(`!!${row}`);
    await run(`${row}.dispatchEvent(new MouseEvent("contextmenu", { bubbles: true, cancelable: true, clientX: 90, clientY: 200 }))`);
    await click(`[...document.querySelectorAll('.popmenu [role^="menuitem"]')].find((e) => e.innerText.includes("Delete"))`);
    await until(`document.activeElement?.getAttribute("role") === "alertdialog"`);
    await key("Enter");
    await until(() => sent.some((s) => s.method === "DELETE" && s.path.includes("pages/design/panels")));
  }],
  "a refused project name stays, in red, in line with the others": ["/settings", "Example IDE", async ({ run, until, key, picture }) => {
    const input = `document.querySelector('[aria-label="Name for Example CAD"]')`;
    await run(`[...document.querySelectorAll("button, a, [role=tab]")].find((e) => e.innerText.trim() === "Projects")?.click()`);
    await sleep(300);
    if (!(await run(`!!${input}`))) await run(`[...document.querySelectorAll(".set-proj-head")].find((e) => e.innerText.includes("Example CAD")).click()`);
    await until(`!!${input}`);
    await run(`(() => { const e = ${input}; e.scrollIntoView({ block: "center" }); e.focus(); e.select(); })()`);
    await key("Backspace", 8);
    await key("Enter");
    await until(`${input}.classList.contains("bad") && !!document.querySelector(".field-err") && document.activeElement === ${input}`);
    await picture("project-name");
    const lefts = await run(`[...${input}.closest(".set-proj-body").querySelectorAll(".set-inp.prop")].map((e) => Math.round(e.getBoundingClientRect().left))`);
    if (new Set(lefts).size !== 1) throw new Error(`the fields start at ${lefts}`);
    await key("Escape");
    await until(`${input}.value === "Example CAD" && document.activeElement === ${input}`);
    await key("Escape");
    await until(`document.activeElement !== ${input}`);
    if (sent.length) throw new Error(`sent ${JSON.stringify(sent)}`);
  }],
};

const chrome = await startChrome();
let failed = 0;
for (const [name, [path, text, test]] of Object.entries(TESTS)) {
  sent = [];
  const site = await startSite({ local: true, firebase: {} }, api);
  const problems = await inTab(chrome, { width: 1300, height: 900, mobile: false }, async ({ tab, run, shows, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 10_000; Date.now() < end; await sleep(50)) if (typeof condition === "string" ? await run(`!!(${condition})`) : condition()) return;
      throw new Error(`never came true: ${condition}; focus on ${await run("document.activeElement?.outerHTML.slice(0, 160)")}; sent ${JSON.stringify(sent)}`);
    };
    const key = async (name, code) => {
      const [windowsVirtualKeyCode, text] = KEYS[name] ?? [code ?? name.toUpperCase().charCodeAt(0), code ? undefined : name];
      await tab("Input.dispatchKeyEvent", { type: text ? "keyDown" : "rawKeyDown", key: name, windowsVirtualKeyCode, text });
      await tab("Input.dispatchKeyEvent", { type: "keyUp", key: name, windowsVirtualKeyCode });
      await sleep(100);
    };
    const type = async (text) => { await tab("Input.insertText", { text }); await sleep(100); };
    const click = async (element) => { await until(`!!(${element})`); await run(`(${element}).click()`); await sleep(150); };
    const picture = async (part) => { if (pictures) writeFileSync(join(pictures, `dialogs-${part}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64")); };
    await open(site.origin + path);
    await shows(text);
    try { await test({ run, until, key, type, click, picture }); } catch (e) { await picture(`failed-${name.replace(/\W+/g, "-")}`); throw e; }
  });
  site.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
}
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
