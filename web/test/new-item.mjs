// Creates items with the new item dialog, and checks the state the server is asked for: Inbox unless Backlog is picked.
// Also checks that the new item opens in the dialog over the page that was open, whichever it is, and that closing it leads back there.
//   node web/test/new-item.mjs [picture-directory]
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const LIMIT_MS = 120_000, CLICK_LIMIT_MS = 10_000;
const pictures = process.argv[2];
const SCREENS = { desktop: { width: 1440, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };

const created = [], read = [];
const site = await startSite({ local: true, firebase: {} }, async (method, path, text) => {
  if (method === "GET") { read.push(path); return answer(path); }
  if (method === "POST" && path === "items") created.push(JSON.parse(text));
  return { ok: true, id: "CAD-146" };
});
const chrome = await startChrome();
setTimeout(() => { console.error("took too long"); process.exit(1); }, LIMIT_MS).unref();

let failed = false;
const ITEMS = [`/p/${project}/items`, "One picker for every reference"];
const CASES = [
  { page: ITEMS }, { page: ITEMS, pick: "Backlog" }, { page: ITEMS, other: "Example IDE" }, { page: [`/p/${project}/items?state=ready`, "One picker for every reference"] },
  { page: [`/p/${project}/items/CAD-142`, "Panels fold to their header"] }, { page: [`/p/${project}/roadmap`, "Panels fold and dock"] },
  { page: [`/p/${project}/wiki/design/panels`, "What stays visible"] }, { page: ["/chat/design", "Round for buttons"] }, { page: ["/", "Example CAD"] },
];
for (const [screen, size] of Object.entries(SCREENS)) for (const { page: [path, text], pick, other } of CASES) {
  const name = `${screen}, ${path}, ${pick ? `${pick} picked` : "nothing picked"}${other ? `, in ${other}` : ""}`;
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
    const until = async (what, js) => {
      for (const end = Date.now() + CLICK_LIMIT_MS; Date.now() < end; await sleep(50)) if (await run(js)) return;
      problems.push(`${what}, at ${await run("location.pathname + location.search")}`);
    };
    await open(`${site.origin}${path}`);
    await shows(text);
    const before = await run("location.pathname + location.search");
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
    if (other) {
      await click('.newitem [aria-label^="Project"]');
      await click('[role^="menuitem"]', other);
    }
    await picture(pick ?? "default");
    created.length = read.length = 0;
    await click(".newitem-foot .btn", "Create");
    await shows("created");
    const want = pick ? "backlog" : "inbox";
    if (created.length !== 1 || created[0].state !== want) problems.push(`expected one item in ${want}, got ${JSON.stringify(created)}`);
    const home = other ? "exampleide" : project;
    await until("the new item is not in the dialog", `!!document.querySelector('.itemmodal[aria-label="CAD-146"] .imbody h1, .itemmodal[aria-label="CAD-146"] .imbody h2')`);
    if (created[0]?.project !== home || !read.includes(`items/${home}/CAD-146`)) problems.push(`expected it in ${home}, got ${JSON.stringify({ created, read })}`);
    const under = await run("location.pathname");
    if (under !== before.split("?")[0]) problems.push(`left ${before} for ${under}`);
    const full = await run(`document.querySelector(".itemmodal .imbar a").getAttribute("href")`);
    if (full !== `/p/${home}/items/CAD-146`) problems.push(`the full page is ${full}`);
    if (pictures) await sleep(400); // the dialog's motion
    await picture(`created-${path.replace(/\W+/g, "-")}${other ? "-other" : ""}`);
    await click('.itemmodal [aria-label="Close"]');
    await until(`closing does not lead back to ${before}`, `!document.querySelector(".itemmodal") && location.pathname + location.search === ${JSON.stringify(before)}`);
  });
  failed ||= problems.length > 0;
  console.log(problems.length ? `FAILED ${name}: ${problems.join("; ")}` : `ok ${name}`);
}
{
  // "Submit item" on the public site leads here.
  const problems = await inTab(chrome, SCREENS.desktop, async ({ run, shows, open, problems }) => {
    await open(`${site.origin}/p/${project}/items?new=1`);
    await shows("Cancel");
    if (!(await run(`!!document.querySelector(".newitem-foot")`))) problems.push("the new item dialog is not open");
    const at = await run("location.pathname + location.search");
    if (at !== `/p/${project}/items`) problems.push(`the address stays ${at}, so a reload would open the dialog again`);
  });
  failed ||= problems.length > 0;
  console.log(problems.length ? `FAILED submit item: ${problems.join("; ")}` : "ok submit item");
}
await chrome.stop();
site.stop();
process.exit(failed ? 1 : 0);
