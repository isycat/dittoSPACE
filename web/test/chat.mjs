// Writes chat messages in the production website in Chrome, key by key, and checks what is shown while typing and what is sent.
//   node web/test/chat.mjs
// Needs web/build/dist/js/productionExecutable (:web:jsBrowserDistribution), and Chrome (CHROME_BIN when it is not google-chrome).
import { answer } from "./data.mjs";
import { inTab, sleep, startChrome, startSite } from "./site.mjs";

const BOX = 'document.querySelector(".send.main .rme-rich")';
const CTRL = 2, SHIFT = 8;
const PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

const apiFor = (sent, messages) => async (method, path, text) => {
  if (method === "GET") {
    if (messages && /^chat\/channels\/[^/]+\/messages$/.test(path)) return { messages };
    return structuredClone(answer(path));
  }
  if (path.endsWith("/images")) return { url: "/api/chat/images/0123456789abcdef0123456789abcdef" };
  const body = JSON.parse(text || "{}");
  if (body.text !== undefined) sent.push(body.text);
  return { message: { seq: 100 + sent.length, author: "alex", text: body.text, at: new Date().toISOString() }, ok: true };
};

/** What to do, what the box shows then (part of its HTML), and what is sent with Enter. */
const TESTS = {
  "bold, italic, struck and code turn into formatting": { keys: "a **b c** d *e* _f_ ~~g~~ `h*i*` j", html: ["<strong>b c</strong>", "<em>e</em>", "<em>f</em>", "<del>g</del>", "<code>h*i*</code>"], sent: "a **b c** d *e* *f* ~~g~~ `h*i*` j" },
  "signs that are no markdown stay": { keys: "2 * 3 * 4, snake_case_name, a*b*c, ** x **", html: ["2 * 3 * 4, snake_case_name, a*b*c, ** x **"], sent: "2 * 3 * 4, snake_case_name, a*b*c, ** x **" },
  "a link": { keys: "see [the site](https://example.org/a) now", html: [">the site</a>"], sent: "see [the site](https://example.org/a) now" },
  "undo gives the signs back": { keys: ["**b**", ["z", CTRL]], html: ["**b**"], not: "<strong>", sent: "**b**" },
  "Ctrl+Shift+S strikes the selection": { keys: ["word", ["a", CTRL], ["S", CTRL | SHIFT]], html: ["<strike>word"], sent: "~~word~~" },
  "Ctrl+B and Ctrl+I switch on and off": { keys: ["a ", ["b", CTRL], "b", ["b", CTRL], " ", ["i", CTRL], "c", ["i", CTRL], " d"], sent: "a **b** *c* d" },
  "Ctrl+E makes code": { keys: ["word", ["a", CTRL], ["e", CTRL], " x"], html: ["<code>word</code>"], sent: "`word` x" },
  "Shift+Enter makes lines": { keys: ["a", ["Enter", SHIFT], "b", ["Enter", SHIFT], ["Enter", SHIFT], "c"], sent: "a\nb\n\nc" },
  "a list": { keys: ["- a", ["Enter", SHIFT], "**b**", ["Enter", SHIFT], ["Enter", SHIFT], "c"], html: ["<ul><li>a"], sent: "- a\n- **b**\n\nc" },
  "a list after a line": { keys: ["x", ["Enter", SHIFT], "3. a", ["Enter", SHIFT], "b"], html: ['<ol start="3"'], sent: "x\n\n3. a\n4. b" },
  "a quote": { keys: ["> a", ["Enter", SHIFT], "b", ["Enter", SHIFT], ["Enter", SHIFT], "c"], html: ["<blockquote>"], sent: "> a\n> b\n\nc" },
  "a quote taken back": { keys: ["> ", ["Backspace"], "c"], not: "<blockquote>", sent: "c" },
  "a heading": { keys: ["# a", ["Enter", SHIFT], "b"], html: ["<h1>a"], sent: "# a\n\nb" },
  "a code block": { keys: ["```js", ["Enter", SHIFT], "if (a) {", ["Enter", SHIFT], "  *b*", ["Enter", SHIFT], ["Enter", SHIFT], "}", ["Enter", SHIFT], ["Enter", SHIFT], ["Enter", SHIFT], "after"], html: ['<pre><code class="language-js">'], sent: "```js\nif (a) {\n  *b*\n\n}\n```\n\nafter" },
  "a pasted code block keeps its lines": { keys: [{ paste: "```\na\n\n\n  b\n```\nc" }], sent: "```\na\n\n\n  b\n```\nc" },
  "an arrow key leaves code": { keys: ["`a`", ["Backspace"], ["ArrowRight"], "b"], sent: "`a`b" },
  "@ offers people": { keys: ["**x** @cor", ["Enter"], "hi"], sent: "**x** @corin hi" },
  "# offers channels": { keys: ["see #des", ["Tab"], "ok"], sent: "see #design ok" },
  "a command stays plain and is completed": { keys: ["/subscr", ["Enter"]], html: ["/subscribe"], sent: null },
  "a second message starts empty": { keys: ["**a**", ["Enter"], "b"], sent: ["**a**", "b"] },
  "a quoted message, and typing after it": { keys: [{ click: '.msgtools [title="Quote"]' }, "yes"], html: ["<blockquote>"], sent: "> Round for buttons, square for values?\n\nyes" },
  "quoting what Live can't show opens the text": { messages: [{ seq: 1, author: "corin", text: "a[^1]\n\n[^1]: note", at: new Date().toISOString() }], keys: [{ click: '.msgtools [title="Quote"]' }, "yes", ["Enter"], "**b**"], html: ["<strong>b</strong>"], sent: ["> a[^1]\n> \n> [^1]: note\nyes", "**b**"] },
  "an emoji goes where the caret was": { keys: ["ab", ["ArrowLeft"], { click: '.send [title="Emoji"]' }, { click: ".rxpick button.e, .rxpick button" }], match: /^a\P{ASCII}+b$/u },
  "a pasted picture is attached": { keys: ["look", { picture: true }], sent: "look\n![image](/api/chat/images/0123456789abcdef0123456789abcdef)" },
  "editing a message with lines and a list": { messages: [{ seq: 1, author: "alex", text: "a\nb\n\nc **d**\n- e\n- f\n\n> g\n> h", at: new Date().toISOString() }], keys: [{ edit: 1 }, "i"], where: ".editbox", html: ["<div>a</div><div>b</div><div><br></div>"], sent: "a\nb\n\nc **d**\n\n- e\n- f\n\n> g\n> h\n\ni" },
  "editing a message": { keys: [{ edit: 1 }, " **x**"], where: ".editbox", html: ["<strong>x</strong>"], sent: "Round for buttons, square for values? **x**" },
};

const only = process.argv[2];
const chrome = await startChrome();
let failed = 0;
async function check(name, test) {
  const sent = [];
  const site = await startSite({ local: true, firebase: {} }, apiFor(sent, test.messages));
  const problems = await inTab(chrome, { width: 1300, height: 900, mobile: false }, async ({ tab, run, open }) => {
    const until = async (condition) => {
      for (const end = Date.now() + 8_000; Date.now() < end; await sleep(50)) if (await run(`!!(${condition})`)) return;
      throw new Error(`never came true: ${condition}; the box: ${await run(`${BOX}?.innerHTML`)}`);
    };
    const press = async (key, modifiers = 0) => {
      const code = { Enter: 13, Tab: 9, Backspace: 8, ArrowLeft: 37, ArrowRight: 39, ArrowDown: 40 }[key] ?? (/^[a-z0-9]$/i.test(key) ? key.toUpperCase().charCodeAt(0) : 0);
      const text = key === "Enter" ? "\r" : key.length === 1 && !(modifiers & CTRL) ? key : undefined;
      const commands = modifiers === CTRL ? { a: ["selectAll"], z: ["undo"] }[key] : undefined;
      const event = { key, modifiers, windowsVirtualKeyCode: code, code: key.length === 1 && /[a-z]/i.test(key) ? `Key${key.toUpperCase()}` : key };
      await tab("Input.dispatchKeyEvent", { type: text ? "keyDown" : "rawKeyDown", ...event, text, commands });
      await tab("Input.dispatchKeyEvent", { type: "keyUp", ...event });
    };
    await tab("Emulation.setFocusEmulationEnabled", { enabled: true }); // several tabs are open at once
    await open(site.origin + "/chat/design");
    await until(`${BOX} && document.querySelector(".msg")`);
    await run(`${BOX}.focus()`);
    for (const step of [test.keys].flat(typeof test.keys === "string" ? 0 : 1)) {
      if (typeof step === "string") for (const c of step) await press(c);
      else if (Array.isArray(step)) { await sleep(60); await press(...step); await sleep(60); }
      else if (step.click) { await until(`document.querySelector('${step.click}')`); await run(`document.querySelector('${step.click}').click()`); await sleep(300); }
      else if (step.edit) {
        await run(`document.querySelector('#m-${step.edit} .msgtools [title="More"]').click()`);
        const item = `[...document.querySelectorAll("button, [role=menuitem]")].find((e) => /Edit message$/.test(e.innerText.trim()))`;
        await until(item); await run(`${item}.click()`); await until(`document.activeElement.closest(".editbox")`); await sleep(100);
      } else {
        await run(`(() => { const d = new DataTransfer(); ${step.picture
          ? `d.items.add(new File([Uint8Array.from(atob("${PNG}"), (c) => c.charCodeAt(0))], "a.png", { type: "image/png" }))`
          : `d.setData("text/plain", ${JSON.stringify(step.paste)})`}; document.activeElement.dispatchEvent(new ClipboardEvent("paste", { clipboardData: d, bubbles: true, cancelable: true })); })()`);
        if (step.picture) await until('document.querySelector(".picstrip .pic:not(.up)")');
      }
    }
    await sleep(100);
    const html = await run(`document.querySelector("${test.where ?? ".send.main"} .rme-rich")?.innerHTML ?? document.querySelector(".send.main textarea").value`);
    for (const part of test.html ?? []) if (!html.includes(part)) throw new Error(`${JSON.stringify(part)} is not shown: ${html}`);
    if (test.not && html.includes(test.not)) throw new Error(`${test.not} is shown: ${html}`);
    if (process.env.SHOT) { const { data } = await tab("Page.captureScreenshot", { format: "png" }); (await import("node:fs")).writeFileSync(`${process.env.SHOT}/${name.replace(/\W+/g, "-")}.png`, Buffer.from(data, "base64")); }
    if (test.sent === null) return;
    await press("Enter");
    const wanted = [test.sent].flat();
    for (const end = Date.now() + 3000; sent.length < wanted.length && Date.now() < end;) await sleep(50);
    if (test.match ? !test.match.test(sent[0]) : JSON.stringify(sent) !== JSON.stringify(wanted)) throw new Error(`sent ${JSON.stringify(sent)} instead of ${test.match ?? JSON.stringify(wanted)}; the box: ${html}`);
    if (!test.where) await until(`${BOX}.innerHTML === "" && document.activeElement === ${BOX}`);
  });
  site.stop();
  if (problems.length) failed++;
  console.log(`${problems.length ? "FAIL" : "ok  "} ${name}${problems.map((p) => `\n     ${p}`).join("")}`);
}
const waiting = Object.entries(TESTS).filter(([name]) => !only || name.includes(only));
await Promise.all(Array.from({ length: 4 }, async () => { while (waiting.length) await check(...waiting.shift()); }));
await chrome.stop();
console.log(failed ? `${failed} failed` : "all passed");
process.exit(failed ? 1 : 0);
