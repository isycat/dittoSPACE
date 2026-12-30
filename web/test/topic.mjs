// Changes a channel's topic in its details, in the production website in Chrome, and checks what is saved and shown.
//   node web/test/topic.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const FIELD = 'document.querySelector(".details textarea[aria-label=Topic]")';
const OLD = "How it looks";
const chrome = await startChrome();
let failed = 0;

/** `refuse`: the server saves nothing. `may`: whether I may change topics. */
async function check(name, { refuse = false, may = true, mobile = false }, look) {
  const saved = [];
  const topics = {};
  const site = await startSite({ local: true, firebase: {} }, async (method, path, text) => {
    if (method === "PATCH" && path.startsWith("chat/channels/")) {
      const { topic } = JSON.parse(text);
      saved.push(topic);
      if (refuse) return null;
      topics[path.split("/")[2]] = topic;
      return { ok: true };
    }
    if (method !== "GET") return { ok: true };
    const data = structuredClone(answer(path));
    if (path === "chat/channels") for (const c of data.channels) c.topic = topics[c.id] ?? c.topic;
    if (path === "access" && !may) Object.assign(data, { role: "contributor", permissions: data.permissions.filter((p) => !["ADMIN", "CHANNELS_TOPIC_WRITE"].includes(p)) });
    return data;
  });
  const size = mobile ? { width: 390, height: 800, mobile: true } : { width: 1440, height: 900, mobile: false };
  const problems = await inTab(chrome, size, async ({ tab, run, open, shows }) => {
    const until = async (condition, what = condition) => {
      for (const end = Date.now() + 8000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${what}; the field: ${await run(`${FIELD}?.value`)}; saved: ${JSON.stringify(saved)}`);
    };
    const press = async (key) => {
      const code = { Enter: 13, Escape: 27 }[key];
      await tab("Input.dispatchKeyEvent", { type: "rawKeyDown", key, code: key, windowsVirtualKeyCode: code });
      await tab("Input.dispatchKeyEvent", { type: "keyUp", key, code: key, windowsVirtualKeyCode: code });
    };
    const write = async (text) => { await until(FIELD); await run(`${FIELD}.focus(), ${FIELD}.select()`); await tab("Input.insertText", { text }); };
    const equal = (what, got, want) => { if (JSON.stringify(got) !== JSON.stringify(want)) throw new Error(`${what}: ${JSON.stringify(got)} instead of ${JSON.stringify(want)}`); };
    await tab("Emulation.setFocusEmulationEnabled", { enabled: true });
    await open(`${site.origin}/chat/design`);
    await until('document.querySelector(".msg")');
    await run(`document.querySelector('.thread > header [title="Topic, pins and members"], .thread > header [aria-pressed]').click()`);
    await until('document.querySelector(".details")');
    await look({ saved, run, until, press, write, equal, shows });
    if (process.env.SHOT) { const { data } = await tab("Page.captureScreenshot", { format: "png" }); (await import("node:fs")).writeFileSync(`${process.env.SHOT}/${name.replace(/\W+/g, "-")}.png`, Buffer.from(data, "base64")); }
  });
  site.stop();
  // The browser itself reports the refused request.
  const left = problems.filter((p) => !(refuse && /404/.test(p)));
  if (left.length) failed++;
  console.log(`${left.length ? "FAIL" : "ok  "} ${name}${left.map((p) => `\n     ${p}`).join("")}`);
}

const header = 'document.querySelector(".thread .topic")?.innerText';
await Promise.all([
  check("Enter saves, and the top of the channel shows it", {}, async ({ saved, until, press, write, equal, run }) => {
    await until(`${FIELD}?.value === ${JSON.stringify(OLD)}`);
    await write("Colours and icons"); await press("Enter");
    await until(`${header} === "Colours and icons"`);
    equal("saved", saved, ["Colours and icons"]);
    equal("still in the field", await run(`document.activeElement === ${FIELD}`), false);
  }),
  check("leaving the field saves once", {}, async ({ saved, until, write, run, equal }) => {
    await write("Colours"); await run(`${FIELD}.blur()`);
    await until(`${header} === "Colours"`); await sleep(200);
    equal("saved", saved, ["Colours"]);
  }),
  check("closing the pane saves too", {}, async ({ saved, until, write, run, equal }) => {
    await write("Colours"); await run(`document.querySelector('.people.side [aria-label="Close"], .people.side [title="Close"]').click()`);
    await until(`${header} === "Colours"`);
    equal("saved", saved, ["Colours"]);
  }),
  check("Escape puts the old text back and leaves the pane open", {}, async ({ saved, until, press, write, equal }) => {
    await write("Colours"); await press("Escape");
    await until(`${FIELD}?.value === ${JSON.stringify(OLD)}`); await sleep(200);
    equal("saved", saved, []);
  }),
  check("an unchanged topic is not saved", {}, async ({ saved, write, press, equal }) => {
    await write(` ${OLD} `); await press("Enter"); await sleep(300);
    equal("saved", saved, []);
  }),
  check("empty means no topic", {}, async ({ saved, until, run, press, write, equal }) => {
    await write(" "); await press("Enter");
    await until(`${header} === undefined`);
    equal("saved", saved, [""]);
    equal("the empty field", await run(`[${FIELD}.value, ${FIELD}.placeholder]`), ["", "What it's for"]);
  }),
  check("a long topic makes the field grow", {}, async ({ run, write, equal }) => {
    await write("Short"); const low = await run(`${FIELD}.clientHeight`);
    await write("How everything looks, from the smallest icon to whole pages, and who decides about it when two people disagree");
    const [height, needs] = await run(`[${FIELD}.clientHeight, ${FIELD}.scrollHeight]`);
    equal("grows and shows all", [height > low, needs <= height], [true, true]);
  }),
  check("a refused topic goes back and says so", { refuse: true }, async ({ until, press, write, shows }) => {
    await write("Colours"); await press("Enter");
    await shows("Saving the topic failed");
    await until(`${FIELD}?.value === ${JSON.stringify(OLD)}`);
  }),
  check("without the right it is only text", { may: false }, async ({ run, equal, until }) => {
    await until(`document.querySelector(".details").innerText.includes(${JSON.stringify(OLD)})`);
    equal("a field", await run(`!!${FIELD}`), false);
  }),
  check("on a phone", { mobile: true }, async ({ saved, press, write, equal }) => {
    await write("Colours"); await press("Enter"); await sleep(300);
    equal("saved", saved, ["Colours"]);
  }),
]);
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
