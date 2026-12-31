// Opens links at the old address of a website that has two, and checks that each leads to the same page at the main one, and
// that old links and pictures in texts work there. An installation with one address stays where it is.
//   node web/test/main-address.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer, project } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const picture = `/img/2026-${"a".repeat(32)}.png`;
const same = (what, found, wanted) => { if (JSON.stringify(found) !== JSON.stringify(wanted)) throw new Error(`${what}: ${JSON.stringify(found)}, not ${JSON.stringify(wanted)}`); };

const PROGRAMS = "https://old.example.org"; // in texts, where the website shows only pictures from https addresses
const old = {}, main = {}; // filled in once both have an address
const api = async (method, path) => {
  const data = structuredClone(answer(path));
  if (/^items\/[^/]+\/CAD-142$/.test(path)) (data.item ?? data).body_md = `[old](${PROGRAMS}/chat/general/7?x=1) [other](https://example.com/chat) ![shot](${PROGRAMS}${picture})`;
  return data;
};
const SIGNED_IN = { local: true, firebase: {} }; // the simplest way to be signed in
const SIGNED_OUT = { firebase: { apiKey: "x", authDomain: "localhost", projectId: "demo" }, providers: ["google"] };
// `config` is kept as an object, so the addresses can be added after both servers have started.
const configs = [{ ...SIGNED_IN }, { ...SIGNED_IN }];
const sites = [await startSite(configs[0], api), await startSite(configs[1], api), await startSite(SIGNED_IN, api)];
old.origin = sites[0].origin; main.origin = sites[1].origin;
const addresses = { mainUrl: `${main.origin}/space`, oldHosts: [new URL(old.origin).host], backendOrigin: PROGRAMS };
for (const c of configs) Object.assign(c, addresses);

const LINKS = {
  [`/p/${project}/board?state=ready&x=a%20b`]: `/space/p/${project}/board?state=ready&x=a%20b`,
  "/chat/general/7": "/space/chat/general/7",
  "/wiki/shared/guide#part": "/space/wiki/shared/guide#part",
  "/space/settings": "/space/settings",
  "/#/settings": "/space/settings", // from before clean addresses; the companion opens it
  [`/?next=${encodeURIComponent("/oauth/authorize?client_id=a&state=b")}`]: `/space/?next=${encodeURIComponent("/oauth/authorize?client_id=a&state=b")}`,
};

const chrome = await startChrome();
let failed = 0;
async function check(name, look) {
  const problems = await inTab(chrome, { width: 1300, height: 900, mobile: false }, look);
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAILED" : "ok"} ${name}${problems.map((p) => `\n  ${p}`).join("")}`);
}
const waiter = (run) => async (what) => {
  for (let i = 0; i < 100; i++, await sleep(100)) if (await run(`!!(${what})`).catch(() => false)) return; // it fails while a page is being replaced
  throw new Error(`never: ${what}; at ${await run("location.href")}`);
};
try {
  for (const [from, to] of Object.entries(LINKS)) await check(`${from} at the old address`, async ({ run, open }) => {
    // Before the app starts there, so that it can't rewrite the address yet.
    await open(old.origin + from);
    await waiter(run)(`location.origin === ${JSON.stringify(main.origin)} && document.querySelector("#root > *")`);
    const wanted = new URL(to, main.origin), found = new URL(await run("performance.getEntriesByType('navigation')[0].name"));
    if (from.startsWith("/#")) same("address", await run("location.pathname"), to); else same("address", found.pathname + found.search, wanted.pathname + wanted.search);
    if (wanted.hash) same("part after #", await run("location.hash"), wanted.hash);
  });
  await check("an old link and picture in a text, at the main address", async ({ run, open }) => {
    await open(`${main.origin}/space/p/${project}/items/CAD-142`);
    await waiter(run)(`document.querySelector(".mdimg")`);
    same("picture", await run(`document.querySelector(".mdimg").getAttribute("src")`), `/space${picture}`);
    same("links", await run(`[...document.querySelectorAll("a")].filter((a) => ["old", "other"].includes(a.textContent)).map((a) => a.href)`), [`${main.origin}/space/chat/general/7?x=1`, "https://example.com/chat"]);
  });
  await check("one address", async ({ run, open }) => {
    await open(`${sites[2].origin}/settings`);
    await waiter(run)(`document.querySelector("#root > *")`);
    same("address", await run("location.href"), `${sites[2].origin}/settings`);
  });
  // The sign-in page, because that is what people see first at the main address.
  for (const key of Object.keys(configs[1])) delete configs[1][key];
  Object.assign(configs[1], SIGNED_OUT, addresses);
  await check("signed out", async ({ shows, run, open }) => {
    await open(`${old.origin}/chat`);
    await waiter(run)(`location.origin === ${JSON.stringify(main.origin)}`);
    await shows("Sign in");
  });
} finally { await chrome.stop(); sites.forEach((s) => s.stop()); }
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
