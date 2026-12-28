// Edits markdown in the production website in Chrome and checks what is saved: ticking boxes in an item's description,
// and the Live editor on an item, the laws and a wiki page.
//   node web/test/edit.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const TEXT = "- [ ] first\n\n- [x] second\n\n> 1. [ ] quoted";
const ITEM = `/p/${project}/items/CAD-146`;
const CARD = "document.querySelector('#c0')";
const button = (text, within = "document") => `[...${within}.querySelectorAll("button")].find((b) => b.innerText.trim() === "${text}")`;

let saved, body, sha, mayWrite;
async function api(method, path, text) {
  if (method !== "GET") {
    const sent = JSON.parse(text || "{}");
    saved = sent.body_md ?? sent.text;
    if (path.startsWith("items/")) { body = saved; sha++; }
    return { ok: true };
  }
  const data = structuredClone(answer(path));
  if (path === `items/${project}/CAD-146`) { data.body_md = body; data.sha = `s${sha}`; }
  if (path === `wiki/${project}/pages/design/panels`) data.body_md = "One line\nflows on.\n\n- a";
  if (path === "access" && !mayWrite) return JSON.parse(JSON.stringify(data).replace('"ADMIN",', "").replaceAll('"ITEMS_WRITE"', '"NONE"'));
  return data;
}

const TESTS = {
  "ticked boxes are saved with the button": { path: ITEM, run: async ({ run, until, click }) => {
    await until(`${CARD}?.querySelectorAll("input:enabled").length === 3`);
    if (await run(`!!(${button("Save changes", CARD)})`)) throw new Error("the button shows before anything is ticked");
    await click(`${CARD}.querySelectorAll("input")[0]`);
    await click(`${CARD}.querySelectorAll("input")[2]`);
    await until(`!!(${button("Save changes", CARD)})`);
    if (saved !== undefined) throw new Error("saved before the button was pressed");
    await click(button("Save changes", CARD));
    await until(`!(${button("Save changes", CARD)})`);
    return "- [x] first\n\n- [x] second\n\n> 1. [x] quoted";
  } },
  "a tick undone leaves nothing to save": { path: ITEM, run: async ({ until, click }) => {
    await until(`${CARD}?.querySelectorAll("input:enabled").length === 3`);
    await click(`${CARD}.querySelectorAll("input")[1]`);
    await until(`!!(${button("Save changes", CARD)})`);
    await click(`${CARD}.querySelectorAll("input")[1]`);
    await until(`!(${button("Save changes", CARD)})`);
  } },
  "who may not edit can't tick": { path: ITEM, reader: true, run: async ({ until }) => {
    await until(`${CARD}?.querySelectorAll("input").length === 3 && !${CARD}.querySelector("input:enabled")`);
  } },
  "an item is edited in its own card": { path: ITEM, run: async ({ until, click, type }) => {
    await until(`${CARD}?.querySelectorAll("input:enabled").length === 3`);
    await click(`${CARD}.querySelectorAll("input")[0]`);
    await click(`${CARD}.querySelector('[aria-label="Edit description"]')`);
    await until(`document.activeElement === ${CARD}.querySelector(".rme-rich")`);
    await click(`${CARD}.querySelectorAll(".rme-rich input")[1]`);
    await type(`${CARD}.querySelector(".rme-rich li p")`, " more");
    await click(button("Save changes", CARD));
    await until(`!${CARD}.querySelector(".rme")`);
    return "- [x] first more\n\n- [ ] second\n\n> 1. [ ] quoted";
  } },
  "the laws use the Live editor": { path: "/lawbook", run: async ({ until, click, type }) => {
    await until(`!!(${button("Edit laws")})`);
    await click(button("Edit laws"));
    await until('!!document.querySelector(".lawbook .rme-rich li")');
    await type('document.querySelector(".lawbook .rme-rich li:last-child")', " Always.");
    await click(button("Save"));
    await until('!document.querySelector(".lawbook .rme")');
    return "1. Green check before main.\n2. One task, one branch. Always.";
  } },
  "a wiki page keeps its line ends": { path: `/p/${project}/wiki/design/panels`, run: async ({ until, click, type }) => {
    await until(`!!(${button("Edit")})`);
    await click(button("Edit"));
    await until('!!document.querySelector(".wedit .rme-rich li")');
    await type('document.querySelector(".wedit .rme-rich li")', "b");
    await click(button("Save"));
    await until('!document.querySelector(".wedit")');
    return "One line\nflows on.\n\n- ab";
  } },
};

mayWrite = true;
const chrome = await startChrome();
let failed = 0;
// One after another, because they share what is saved.
for (const [name, test] of Object.entries(TESTS)) {
  saved = undefined; body = TEXT; sha = 1; mayWrite = !test.reader;
  const site = await startSite({ local: true, firebase: {} }, api);
  const problems = await inTab(chrome, { width: 1300, height: 900, mobile: false }, async ({ tab, run, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 10_000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}`);
    };
    const click = async (element) => {
      const at = await run(`(() => { const e = ${element}; if (!e) return null; e.scrollIntoView({ block: "center", behavior: "instant" }); const r = e.getBoundingClientRect(); return { x: r.x + r.width / 2, y: r.y + r.height / 2 }; })()`);
      if (!at) throw new Error(`not there: ${element}`);
      for (const type of ["mousePressed", "mouseReleased"]) await tab("Input.dispatchMouseEvent", { type, ...at, button: "left", clickCount: 1 });
      await sleep(100);
    };
    /** Types at the end of the element. */
    const type = async (element, text) => {
      await run(`(() => { const e = ${element}; e.closest("[contenteditable]").focus(); getSelection().selectAllChildren(e); getSelection().collapseToEnd(); })()`);
      await tab("Input.insertText", { text });
      await sleep(100);
    };
    await open(site.origin + test.path);
    const wanted = await test.run({ run, until, click, type });
    if (saved !== wanted) throw new Error(`saved ${JSON.stringify(saved)} instead of ${JSON.stringify(wanted)}`);
  });
  site.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
}
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
