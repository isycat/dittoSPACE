// Gives two people another role in Settings of the production website in Chrome, the second before the first is saved,
// and checks that both keep it.
//   node web/test/roles.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const ROBOTS = ["cad-coord", "ide-coord"], ROLE = "dittospace assistant", SAVING_MS = 1500;
const access = structuredClone(answer("access"));
Object.assign(access.config.roles, { robot: ["PROJECTS_READ"], [ROLE]: ["PROJECTS_READ"], default: [] });

async function api(method, path, text) {
  if (path !== "access") return method === "GET" ? answer(path) : { ok: true };
  if (method === "PUT") {
    const { actors, set_actors: changed } = JSON.parse(text);
    await sleep(SAVING_MS);
    access.config.actors = { ...(actors ?? access.config.actors), ...changed };
  }
  return access;
}

const chrome = await startChrome();
const { origin, stop } = await startSite({ local: true, firebase: {} }, api);
let problems;
try {
  problems = await inTab(chrome, { width: 1440, height: 900, mobile: false }, async ({ run, shows, open, problems }) => {
    await open(`${origin}/settings`);
    await shows(ROBOTS[0]);
    const picker = (id) => `document.querySelector('[aria-label="Role for ${id}"]')`;
    for (const id of ROBOTS) {
      await run(`${picker(id)}.click()`);
      await sleep(200);
      await run(`[...document.querySelectorAll(".popmenu .mi")].find((e) => e.innerText.toLowerCase().includes("${ROLE}")).click()`);
      await sleep(200);
    }
    await sleep(3 * SAVING_MS);
    for (const id of ROBOTS) {
      if (access.config.actors[id]?.[0] !== ROLE) problems.push(`${id} is saved as ${access.config.actors[id]}`);
      const shown = await run(`${picker(id)}.innerText`);
      if (!shown?.toLowerCase().includes(ROLE)) problems.push(`${id} shows ${shown}`);
    }
  });
} finally {
  stop();
  await chrome.stop();
}
console.log(problems.join("\n") || "both keep their new role");
process.exit(problems.length ? 1 : 0);
