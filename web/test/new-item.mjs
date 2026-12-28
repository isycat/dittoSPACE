// Creates items with the new item dialog, and checks the state the server is asked for: Inbox unless Backlog is picked.
//   node web/test/new-item.mjs [picture-directory]
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const LIMIT_MS = 60_000, CLICK_LIMIT_MS = 10_000;
const pictures = process.argv[2];
const SCREENS = { desktop: { width: 1440, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };

const created = [];
const site = await startSite({ local: true, firebase: {} }, async (method, path, text) => {
  if (method === "GET") return answer(path);
  if (method === "POST" && path === "items") created.push(JSON.parse(text));
  return { ok: true, id: "CAD-146" };
});
const chrome = await startChrome();
setTimeout(() => { console.error("took too long"); process.exit(1); }, LIMIT_MS).unref();

let failed = false;
for (const [screen, size] of Object.entries(SCREENS)) for (const pick of [null, "Backlog"]) {
  const name = `${screen}, ${pick ? `${pick} picked` : "nothing picked"}`;
  const problems = await inTab(chrome, size, async ({ tab, run, shows, open, problems }) => {
    /** Clicks once the control is there and enabled. */
    const click = async (selector, text = "") => {
      for (const end = Date.now() + CLICK_LIMIT_MS; Date.now() < end; await sleep(50)) {
        if (await run(`(() => { const b = [...document.querySelectorAll(${JSON.stringify(selector)})].find((e) => !e.disabled && e.innerText.trim().endsWith(${JSON.stringify(text)})); b?.click(); return !!b; })()`)) return;
      }
      throw new Error(`no "${text || selector}" to click`);
    };
    const picture = async (part) => {
      if (pictures) writeFileSync(join(pictures, `new-item-${screen}-${part}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64"));
    };
    await open(`${site.origin}/p/${project}/items`);
    await shows("One picker for every reference");
    await tab("Input.dispatchKeyEvent", { type: "keyDown", key: "c", text: "c" });
    await tab("Input.dispatchKeyEvent", { type: "keyUp", key: "c" });
    await shows("Cancel");
    await tab("Input.insertText", { text: "Example title" });
    if (pick) {
      await click('.newitem-foot [aria-label^="State"]');
      if (pictures) await sleep(400); // the menu's motion
      await picture("menu");
      await click('[role^="menuitem"]', pick);
    }
    await picture(pick ?? "default");
    created.length = 0;
    await click(".newitem-foot .btn", "Create");
    await shows("created");
    const want = pick ? "backlog" : "inbox";
    if (created.length !== 1 || created[0].state !== want) problems.push(`expected one item in ${want}, got ${JSON.stringify(created)}`);
  });
  failed ||= problems.length > 0;
  console.log(problems.length ? `FAILED ${name}: ${problems.join("; ")}` : `ok ${name}`);
}
await chrome.stop();
site.stop();
process.exit(failed ? 1 : 0);
