// Opens the production website in Chrome as a visitor, who sees what is public and may only send in items, and checks that
// nothing else is offered: no chat, no robots, no editing. The same pages as the owner must offer all of it, so a renamed control fails here too.
//   node web/test/visitor.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
// With SHOTS set to a directory, it saves a picture of each page there.
import { writeFileSync } from "node:fs";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

/** The visitor role in AccessControl.kt. */
const VISITOR = ["PROJECTS_READ", "BACKLOG_READ", "OVERVIEW_READ", "ITEMS_CREATE", "WIKI_READ_PUBLIC"];
const button = (text) => `[...document.querySelectorAll("button")].find((b) => b.innerText.trim() === ${JSON.stringify(text)})`;
const css = (selector) => `document.querySelector(${JSON.stringify(selector)})`;
const p = `/p/${project}`;

/** Each page, a text it shows to both, and the controls that only somebody who may change things gets. */
const PAGES = {
  overview: { path: "/", shows: "STEP export drops part names", controls: { Chat: css('.rail a[href^="/chat"]'), Robots: css('.rail a[href$="/coordinators"]'), "robots in the table": `[...document.querySelectorAll("main *")].find((e) => e.innerText?.trim() === "Robots")`, wakes: `[...document.querySelectorAll("h3")].find((e) => e.innerText === "Last 24 hours")`, Deliveries: css('.rail a[href$="/deliveries"]') } },
  backlog: { path: `${p}/items`, shows: "One picker for every reference", controls: { "moving a row": css("[data-row][data-drag]") } },
  board: { path: `${p}/board`, shows: "Panels fold to their header", controls: { "moving a card": css(".tc[data-drag]") } },
  item: { path: `${p}/items/CAD-146`, shows: "What stays visible", controls: { reacting: css(".cmt .addrx"), "a reaction to press": css(".cmt .rx button:not(.fixed)"), commenting: button("Comment"), editing: css('[aria-label="Edit description"]') } },
  wiki: { path: `${p}/wiki/design/panels`, shows: "What stays visible", controls: { editing: button("Edit") } },
  "new item": { path: "/", shows: "STEP export drops part names", click: css(".top-create"), controls: { "an epic": css('.newitem [aria-label="Epic"]'), "a state": css('.newitem [aria-label^="State"]'), "a priority": css('.newitem [aria-label="Priority"]') } },
  chat: { path: "/chat/design", shows: "Round for buttons, square for values?", visitorShows: "", controls: { "the message box": css(".send [contenteditable]"), reacting: css('.msgtools [title="Add reaction"]'), replying: css('.msgtools [title="Reply in thread"]'), "a reaction to press": css(".msg .rx button:not(.fixed)"), "a new channel or message": css('.rooms [title="New message"]') } },
  settings: { path: "/settings", shows: "Corin", controls: { "changing a role": css('[aria-label="Role for Corin"]'), "the workspace's buttons": css("#s-buttons") } },
};

const chrome = await startChrome();
let failed = 0;
try {
  for (const who of ["owner", "visitor"]) {
    const api = async (method, path) => {
      if (method !== "GET") return { ok: true };
      // The server refuses these.
      if (who === "visitor" && /^(coordinators|runtimes|deliveries|lawbook|devices|chat|announcements|github|overview\/buttons)\b/.test(path)) return null;
      const data = structuredClone(answer(path));
      if (who === "visitor" && path === "access") Object.assign(data, { actor: "corin", role: "visitor", permissions: VISITOR });
      if (who === "visitor" && path === "me") Object.assign(data, { id: "corin", name: "Corin", role: "visitor" });
      return data;
    };
    const { origin, stop } = await startSite({ local: true, firebase: {} }, api);
    await Promise.all(Object.entries(PAGES).map(async ([name, page]) => {
      const problems = await inTab(chrome, { width: 1440, height: 900, mobile: false }, async ({ tab, run, shows, open, problems }) => {
        await open(origin + page.path);
        const text = who === "visitor" ? page.visitorShows ?? page.shows : page.shows;
        if (text) await shows(text);
        await sleep(800);
        if (page.click) {
          await run(`${page.click}.click()`);
          await sleep(400);
          if (!(await run(`!!(${css(".newitem")})`))) problems.push("the dialog did not open");
        }
        if (who === "visitor" && page.visitorShows === "" && (await run(`document.body.innerText.includes(${JSON.stringify(page.shows)})`))) problems.push("its text is shown");
        for (const [what, control] of Object.entries(page.controls)) {
          if ((await run(`!!(${control})`)) !== (who === "owner")) problems.push(`${what} is ${who === "owner" ? "missing" : "offered"}`);
        }
        if (process.env.SHOTS) writeFileSync(`${process.env.SHOTS}/${who}-${name}.png`, Buffer.from((await tab("Page.captureScreenshot")).data, "base64"));
      });
      if (!problems.length) return;
      failed++;
      console.error(`${who}, ${name}: ${problems.join("; ")}`);
    }));
    stop();
  }
} finally {
  await chrome.stop();
}
console.log(failed ? `${failed} pages are wrong` : "a visitor is offered nothing they can't use");
process.exit(failed ? 1 : 0);
