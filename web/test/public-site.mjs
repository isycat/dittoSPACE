// Puts a project and an item on the public site and takes them off again, on the production website in Chrome, against a
// server that remembers it. Checks what is asked before, and that somebody without the permissions is offered none of it.
//   node web/test/public-site.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2];
const ITEM = "CAD-146", SHOWN = "One picker for every reference";

function server({ may = true, on = false, secret = false }) {
  const { projects } = structuredClone(answer("projects"));
  Object.assign(projects[0], { public_site: on, private: secret });
  const sent = [];
  let shown = false;
  const api = async (method, path, text) => {
    const body = text ? JSON.parse(text) : {};
    if (method !== "GET") sent.push(`${method} ${path} ${text}`);
    if (method === "PATCH" && path === `projects/${project}`) {
      if (body.private) body.public_site = false;
      return Object.assign(projects[0], body);
    }
    if (path === `items/${project}/${ITEM}/public`) { shown = body.public; return { ok: true }; }
    if (method !== "GET") return { ok: true };
    if (path === "projects") return { projects };
    if (path === `projects/${project}/public-site`) return { on, pages: 3, roadmap: 12, items: 1, url: "https://example.org" };
    const data = structuredClone(answer(path));
    if (path === `items/${project}/${ITEM}`) data.front.public = shown;
    if (path === "access" && !may) data.permissions = data.permissions.filter((p) => !["ADMIN", "ITEMS_PUBLISH", "PROJECTS_VISIBILITY"].includes(p));
    return data;
  };
  return { api, sent };
}

const dialog = `document.querySelector(".dsdlg")`;
const ok = `${dialog}?.querySelector(".dlgfoot .btn:not(.out, .look)")`;
const says = (...texts) => `${JSON.stringify(texts)}.every((t) => ${dialog}?.innerText.includes(t))`;
const toast = (text) => `document.body.innerText.includes(${JSON.stringify(text)})`;
const site = `document.querySelector('[role="switch"][aria-label="Public site for Example CAD"]')`;
const is = (on) => `${site}?.getAttribute("aria-checked") === "${on}"`;
const head = `[...document.querySelectorAll(".set-proj-head")].find((b) => b.innerText.includes("Example CAD"))`;
const copy = `[...document.querySelectorAll("button")].find((b) => b.innerText.trim() === "Copy for a readme")`;
const link = `document.querySelector('.set-site a[href="/public/${project}"]')`;
const more = `document.querySelector('[aria-label="More actions"]')`;
const entry = (name) => `[...document.querySelectorAll('.popmenu [role^="menuitem"]')].find((e) => e.innerText.trim() === "${name}")`;
const chip = `[...document.querySelectorAll(".pill")].some((e) => e.innerText.trim() === "Public site")`;
const TAKEN_OFF = "Taken off the public site. It can still show for up to 5 minutes.";
const SETTINGS = "/settings", PAGE = `/p/${project}/items/${ITEM}`;

const TESTS = {
  "a project is put on the site after a question, and taken off at once": [SETTINGS, {}, async ({ run, until, click, picture, sent }) => {
    await click(head);
    await until(is(false));
    if (await run(`!!(${copy} || ${link})`)) throw new Error("the picture or the page is offered while the site is off");
    await click(site);
    await until(says("Put Example CAD on the public site?", "Everyone on the web can then read its 3 public wiki pages, its roadmap with 12 entries and its 1 public item. What you add to them later shows there too."));
    await until(`${dialog}.querySelector('a.look[target="_blank"]')?.getAttribute("href") === "/public-preview/${project}"`);
    await picture("question");
    if (sent.length) throw new Error(`sent before the answer: ${sent}`);
    await click(ok);
    await until(`${is(true)} && ${link} && ${copy}`);
    await until(`localStorage.getItem("ds-submit") === "${project}"`);
    await picture("settings");
    await run(`navigator.clipboard.writeText = async (t) => { window.copied = t; }`);
    await click(copy);
    await until(`["/public/${project}/roadmap-dark.svg", "/public/${project}/roadmap-light.svg", "/public/${project}/roadmap\\"", "Example CAD roadmap"].every((t) => window.copied?.includes(t))`);
    await click(site);
    await until(`${is(false)} && ${toast(TAKEN_OFF)} && localStorage.getItem("ds-submit") === ""`);
  }],
  "making a project private says that it leaves the site": [SETTINGS, { on: true }, async ({ until, click }) => {
    await click(head);
    await click(`document.querySelector('[aria-label="Visibility for Example CAD"]')`);
    await click(`[...document.querySelectorAll('[role^="option"], [role^="menuitem"]')].find((e) => e.innerText.trim() === "Private")`);
    await until(says("It also leaves the public site, where it can still show for up to 5 minutes."));
    await click(ok);
    await until(`${is(false)} && ${site}.getAttribute("aria-disabled") === "true"`);
  }],
  "a private project can't be put there": [SETTINGS, { secret: true }, async ({ run, until, click, sent }) => {
    await click(head);
    await until(`${site}?.getAttribute("aria-disabled") === "true"`);
    await click(site);
    if (sent.length || await run(`!!${dialog}`)) throw new Error("the switch did something");
  }],
  "an item is shown after a question, and taken off at once": [PAGE, { on: true }, async ({ run, until, click, picture, sent }) => {
    await click(more);
    await until(entry("Show on the public site"));
    await picture("item-menu");
    if (await run(chip)) throw new Error("it says that it is on the site");
    await click(entry("Show on the public site"));
    await until(says("Everyone on the web can then read its title, state and description."));
    await click(ok);
    await until(chip);
    await picture("item");
    await click(more);
    await click(entry("Take off the public site"));
    await until(`!${chip} && ${toast(TAKEN_OFF)}`);
    if (sent.filter((s) => s.startsWith(`POST items/${project}/${ITEM}/public`)).length !== 2) throw new Error(`sent ${sent}`);
  }],
  "an item's menu says nothing while the project is not on the site": [PAGE, {}, async ({ run, until, click }) => {
    await click(more);
    await until(entry("Copy link"));
    if (await run(`!!${entry("Show on the public site")}`)) throw new Error("it is offered");
  }],
  "somebody without the permissions is offered none of it": [PAGE, { on: true, may: false }, async ({ run, until, click, go }) => {
    await click(more);
    await until(entry("Copy link"));
    if (await run(`!!${entry("Show on the public site")}`)) throw new Error("it is offered on the item");
    await go(SETTINGS);
    await click(head);
    await until(link);
    if (await run(`!!${site}`)) throw new Error("the switch is offered");
  }],
};

const chrome = await startChrome();
let failed = 0;
const screens = { wide: { width: 1300, height: 900, mobile: false }, phone: { width: 390, height: 844, mobile: true } };
await Promise.all(Object.entries(screens).flatMap(([size, screen]) => Object.entries(TESTS).map(async ([name, [path, how, test]]) => {
  const { api, sent } = server(how);
  const web = await startSite({ ...(path === PAGE ? { local: true } : { demo: true, demoApi: true }), firebase: {} }, api);
  const problems = await inTab(chrome, screen, async ({ tab, run, shows, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 10_000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}; sent ${sent}`);
    };
    const click = async (element) => { await until(element); await run(`(${element}).click()`); await sleep(150); };
    const picture = async (part) => {
      if (!pictures) return;
      await sleep(400);
      writeFileSync(join(pictures, `public-site-${size}-${part}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64"));
    };
    const go = async (to) => {
      await open(web.origin + to);
      if (to !== SETTINGS) return shows(SHOWN);
      if (size === "phone") await click(`[...document.querySelectorAll(".snav-row")].find((b) => b.innerText.includes("Projects"))`);
      await until(head);
      await run(`document.getElementById("s-projects")?.scrollIntoView()`);
    };
    await go(path);
    try {
      await test({ run, until, click, picture, sent, go });
      const wide = await run(`document.documentElement.scrollWidth - innerWidth`);
      if (wide > 0) throw new Error(`the page is ${wide} pixels too wide`);
    } catch (e) { await picture(`failed-${name.replace(/\W+/g, "-")}`); throw e; }
  });
  web.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${size}: ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
})));
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
