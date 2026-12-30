// Opens the privacy page of the production website in Chrome without signing in, from the sign-in page and by its address, and
// reads the log of who opened people's sign-in details as an owner. Checks that others don't get that log, and that nothing of it
// is read before it is unfolded.
//   node web/test/privacy.mjs [picture-directory]
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { answer } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const pictures = process.argv[2];
const long = "What you write and upload: items, comments, reactions, messages, wiki pages and files, under your handle.";
const NOTICE = { sections: ["Who runs this", "What is stored", "Who sees it", "Cookies and your browser", "How long it is kept", "What you can do"].map((title, i) => ({ title, text: i ? [long, long, long] : ["Example Ltd (privacy@example.com)"] })) };
const at = new Date(Date.now() - 3 * 3600_000).toISOString();
const LOG = {
  "": { month: "2026-12", entries: [
    { at, by: "alex", action: "opened", person: "corin" }, { at, by: "alex", action: "changed", person: "corin", fields: ["name", "google"] },
    { at, by: "corin", action: "downloaded", person: "corin" }, { at, by: "corin", action: "erased", person: "corin" }, { at, by: "gone", action: "added", person: "corin" },
  ] },
  "2026-12": { month: "2026-10", entries: [{ at: "2026-10-02T10:00:00Z", by: "", action: "expired", person: "corin" }] },
  "2026-10": { month: "", entries: [] },
};
const firebase = { apiKey: "x", authDomain: "localhost", projectId: "demo" };
const same = (what, found, wanted) => { if (JSON.stringify(found) !== JSON.stringify(wanted)) throw new Error(`${what}: ${JSON.stringify(found)}, not ${JSON.stringify(wanted)}`); };
const LINK = `document.querySelector(".privacylink")`;
const HEAD = `[...document.querySelectorAll(".set-log .set-proj-head")][0]`;
const OLDER = `[...document.querySelectorAll(".set-log button")].find((b) => b.innerText.trim() === "Show older")`;
const ROWS = `[...document.querySelectorAll(".set-log div.set-row .grow")].map((e) => e.innerText.trim())`;

function site(owner) {
  const reads = [];
  return { reads, api: async (method, path, text, query) => {
    if (path === "privacy") return NOTICE;
    if (path === "personal-data-log") { const before = query.get("before") ?? ""; reads.push(before); return LOG[before]; }
    const data = structuredClone(answer(path));
    if (path === "access" && !owner) data.permissions = data.permissions.filter((p) => p !== "ADMIN");
    return data;
  } };
}

const TESTS = {
  "from the sign-in page": [{ firebase, providers: ["google", "github"], privacy: true }, "/", async ({ run, until, picture, small }) => {
    await until(LINK);
    await picture("sign-in");
    same("height to press", await run(`${LINK}.offsetHeight`), small ? 48 : 40);
    same("on the line of the text", await run(`${LINK}.getBoundingClientRect().left - document.querySelector("h1").getBoundingClientRect().left`), 0);
    await run(`${LINK}.click()`);
    await until(`document.querySelectorAll(".privacy h2").length === 6`);
    same("address", await run("location.pathname"), "/privacy");
    await picture("page");
    if (await run(`document.querySelector(".privacy .mark").getBoundingClientRect().top < 0`)) throw new Error("the top is cut off");
    if (await run(`document.documentElement.scrollWidth > innerWidth`)) throw new Error("wider than the screen");
    await run(`document.querySelector('[aria-label="Back"]').click()`);
    await until(LINK);
  }],
  "when anyone can sign in": [{ firebase, providers: ["google"], openSignIn: true }, "/", async ({ run, until, picture }) => {
    await until(`document.querySelector("h1")?.innerText === "Sign in"`);
    await picture("sign-in-open");
    same("what happens to new people", await run(`document.body.innerText.includes("If you're new, signing in creates an account.")`), true);
  }],
  "by its address": [{ firebase, providers: ["google"] }, "/privacy", async ({ run, until }) => {
    await until(`document.querySelectorAll(".privacy h2").length === 6`);
    await run(`document.querySelector('[aria-label="Back"]').click()`);
    await until(`document.querySelector("h1")?.innerText === "Sign in"`);
    same("only for people who were added", await run(`document.body.innerText.includes("Use an account that has been added as a member.")`), true);
    same("no link while nobody is named", await run(`!!${LINK}`), false);
  }],
  "the log": [{ local: false, demo: true, demoApi: true }, "/settings", async ({ run, until, picture, reads, small }) => {
    if (small) { await until(`document.querySelector(".snav-row")`); await run(`document.querySelector(".snav-row").click()`); }
    await until(HEAD);
    same("read while closed", reads, []);
    await run(`${HEAD}.click()`);
    await until(OLDER);
    same("rows", await run(ROWS), ["Alex opened Corin's sign-in details", "Alex changed Corin's name and Google email", "Corin downloaded their own data", "Corin deleted their own account", "@gone added Corin"]);
    await run(`${HEAD}.scrollIntoView()`);
    await picture("log");
    await run(`${OLDER}.click()`);
    await until(`${ROWS}.length === 6`);
    same("deleted by the server", (await run(ROWS)).at(-1), "Corin was deleted for good, 30 days after being removed");
    await until(OLDER);
    await run(`${OLDER}.click()`);
    await until(`document.querySelector(".set-log").innerText.includes("Nothing older.")`);
    same("reads", reads, ["", "2026-12", "2026-10"]);
    same("nothing more to press", await run(`!!${OLDER}`), false);
  }],
  "no log for others": [{ local: false, demo: true, demoApi: true, notOwner: true }, "/settings", async ({ run, until, small }) => {
    if (small) { await until(`document.querySelector(".snav-row")`); await run(`document.querySelector(".snav-row").click()`); }
    await until(`document.querySelector("#s-people .set-row")`);
    await sleep(800);
    same("log", await run(`!!document.querySelector(".set-log")`), false);
  }],
};

const chrome = await startChrome();
let failed = 0;
try {
  await Promise.all(Object.entries(TESTS).flatMap(([name, [{ notOwner, ...config }, path, test]]) => [[1440, 900], [390, 844]].map(async ([width, height]) => {
    const { api, reads } = site(!notOwner);
    const { origin, stop } = await startSite(config, api);
    const small = width < 600;
    const problems = await inTab(chrome, { width, height, mobile: small }, async ({ tab, run, open, problems }) => {
      const until = async (what) => { for (let i = 0; i < 100; i++, await sleep(100)) if (await run(`!!(${what})`)) return; throw new Error(`never: ${what}: ${(await run("document.body.innerText"))?.slice(0, 300)}`); };
      const picture = async (n) => { if (!pictures) return; await sleep(500); writeFileSync(join(pictures, `${n}-${width}.png`), Buffer.from((await tab("Page.captureScreenshot")).data, "base64")); };
      await open(origin + path);
      try { await test({ run, until, picture, reads, small }); } catch (e) { problems.push(e.message); }
    });
    stop();
    if (problems.length) failed++;
    console.log(`${problems.length ? "FAILED" : "ok"} ${name}, ${width} wide${problems.map((p) => `\n  ${p}`).join("")}`);
  })));
} finally { await chrome.stop(); }
process.exit(failed ? 1 : 0);
