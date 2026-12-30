"use strict";

// Material Symbols Rounded, viewBox 0 -960 960 960, as in MaterialIcons.kt.
const ICONS = {
  tune: 'M451.5-131.5Q440-143 440-160v-160q0-17 11.5-28.5T480-360q17 0 28.5 11.5T520-320v40h280q17 0 28.5 11.5T840-240q0 17-11.5 28.5T800-200H520v40q0 17-11.5 28.5T480-120q-17 0-28.5-11.5ZM160-200q-17 0-28.5-11.5T120-240q0-17 11.5-28.5T160-280h160q17 0 28.5 11.5T360-240q0 17-11.5 28.5T320-200H160Zm131.5-171.5Q280-383 280-400v-40H160q-17 0-28.5-11.5T120-480q0-17 11.5-28.5T160-520h120v-40q0-17 11.5-28.5T320-600q17 0 28.5 11.5T360-560v160q0 17-11.5 28.5T320-360q-17 0-28.5-11.5ZM480-440q-17 0-28.5-11.5T440-480q0-17 11.5-28.5T480-520h320q17 0 28.5 11.5T840-480q0 17-11.5 28.5T800-440H480Zm131.5-171.5Q600-623 600-640v-160q0-17 11.5-28.5T640-840q17 0 28.5 11.5T680-800v40h120q17 0 28.5 11.5T840-720q0 17-11.5 28.5T800-680H680v40q0 17-11.5 28.5T640-600q-17 0-28.5-11.5ZM160-680q-17 0-28.5-11.5T120-720q0-17 11.5-28.5T160-760h320q17 0 28.5 11.5T520-720q0 17-11.5 28.5T480-680H160Z',
  dns: 'M286.88-717q-20.88 0-35.38 14.62-14.5 14.62-14.5 35.5 0 20.88 14.62 35.38 14.62 14.5 35.5 14.5 20.88 0 35.38-14.62 14.5-14.62 14.5-35.5 0-20.88-14.62-35.38-14.62-14.5-35.5-14.5Zm0 414q-20.88 0-35.38 14.62-14.5 14.62-14.5 35.5 0 20.88 14.62 35.38 14.62 14.5 35.5 14.5 20.88 0 35.38-14.62 14.5-14.62 14.5-35.5 0-20.88-14.62-35.38-14.62-14.5-35.5-14.5ZM154-839h651q16 0 25.5 9.5t9.5 25.81V-535q0 17.42-9.5 29.21T805-494H154q-15 0-24.5-11.79T120-535v-268.69q0-16.31 9.5-25.81T154-839Zm26 60v225h600v-225H180Zm-26 353h647q15 0 27 12.5t12 28.53V-121q0 20-12 30.5T801-80H159q-16 0-27.5-10.5T120-121v-263.97q0-16.03 9.5-28.53T154-426Zm26 60v226h600v-226H180Zm0-413v225-225Zm0 413v226-226Z',
  open: 'M200-120q-33 0-56.5-23.5T120-200v-560q0-33 23.5-56.5T200-840h240q17 0 28.5 11.5T480-800q0 17-11.5 28.5T440-760H200v560h560v-240q0-17 11.5-28.5T800-480q17 0 28.5 11.5T840-440v240q0 33-23.5 56.5T760-120H200Zm560-584L416-360q-11 11-28 11t-28-11q-11-11-11-28t11-28l344-344H600q-17 0-28.5-11.5T560-800q0-17 11.5-28.5T600-840h200q17 0 28.5 11.5T840-800v200q0 17-11.5 28.5T800-560q-17 0-28.5-11.5T760-600v-104Z',
  drive: 'M140-260h680v-280H140v280Zm575.5-104.62q14.5-14.62 14.5-35.5 0-20.88-14.62-35.38-14.62-14.5-35.5-14.5-20.88 0-35.38 14.62-14.5 14.62-14.5 35.5 0 20.88 14.62 35.38 14.62 14.5 35.5 14.5 20.88 0 35.38-14.62ZM880-600h-85L695-700H265L165-600H80l142-142q8-8 19.28-13 11.28-5 23.72-5h430q12.44 0 23.72 5T738-742l142 142ZM140-200q-24.75 0-42.37-17.63Q80-235.25 80-260v-340h800v340q0 24.75-17.62 42.37Q844.75-200 820-200H140Z',
  cloud: 'M260-160q-91 0-155.5-63T40-377q0-78 47-139t123-78q25-92 100-149t170-57q117 0 198.5 81.5T760-520q69 8 114.5 59.5T920-340q0 75-52.5 127.5T740-160H260Zm0-80h480q42 0 71-29t29-71q0-42-29-71t-71-29h-60v-80q0-83-58.5-141.5T480-720q-83 0-141.5 58.5T280-520h-20q-58 0-99 41t-41 99q0 58 41 99t99 41Zm220-240Z',
  add: 'M440-440H240q-17 0-28.5-11.5T200-480q0-17 11.5-28.5T240-520h200v-200q0-17 11.5-28.5T480-760q17 0 28.5 11.5T520-720v200h200q17 0 28.5 11.5T760-480q0 17-11.5 28.5T720-440H520v200q0 17-11.5 28.5T480-200q-17 0-28.5-11.5T440-240v-200Z',
  delete: 'M261-120q-24.75 0-42.37-17.63Q201-155.25 201-180v-570h-11q-12.75 0-21.37-8.68-8.63-8.67-8.63-21.5 0-12.82 8.63-21.32 8.62-8.5 21.37-8.5h158q0-13 8.63-21.5 8.62-8.5 21.37-8.5h204q12.75 0 21.38 8.62Q612-822.75 612-810h158q12.75 0 21.38 8.68 8.62 8.67 8.62 21.5 0 12.82-8.62 21.32-8.63 8.5-21.38 8.5h-11v570q0 24.75-17.62 42.37Q723.75-120 699-120H261Zm438-630H261v570h438v-570ZM418.5-274.63q8.5-8.62 8.5-21.37v-339q0-12.75-8.68-21.38-8.67-8.62-21.5-8.62-12.82 0-21.32 8.62-8.5 8.63-8.5 21.38v339q0 12.75 8.68 21.37 8.67 8.63 21.5 8.63 12.82 0 21.32-8.63Zm166 0q8.5-8.62 8.5-21.37v-339q0-12.75-8.68-21.38-8.67-8.62-21.5-8.62-12.82 0-21.32 8.62-8.5 8.63-8.5 21.38v339q0 12.75 8.68 21.37 8.67 8.63 21.5 8.63 12.82 0 21.32-8.63ZM261-750v570-570Z',
  folder: 'M160-160q-33 0-56.5-23.5T80-240v-480q0-33 23.5-56.5T160-800h207q16 0 30.5 6t25.5 17l57 57h320q33 0 56.5 23.5T880-640v400q0 33-23.5 56.5T800-160H160Zm0-80h640v-400H447l-80-80H160v480Zm0 0v-480 480Z',
  folderOpen: 'M140-160q-23 0-41.5-18.5T80-220v-520q0-23 18.5-41.5T140-800h256q12.44 0 23.72 5t19.37 13.09L481-740h369q12.75 0 21.38 8.68 8.62 8.67 8.62 21.5 0 12.82-8.62 21.32-8.63 8.5-21.38 8.5H455l-60-60H140v520l90-355q5-20 21.83-32.5Q268.65-620 289-620h574q29 0 47.5 23t10.5 52l-88 339q-6 24-22 35t-41 11H140Zm63-60h572l84-340H287l-84 340Zm-63-353v-167 167Zm63 353 84-340-84 340Z',
  back: 'm313-440 196 196q12 12 11.5 28T508-188q-12 11-28 11.5T452-188L188-452q-6-6-8.5-13t-2.5-15q0-8 2.5-15t8.5-13l264-264q11-11 27.5-11t28.5 11q12 12 12 28.5T508-715L313-520h447q17 0 28.5 11.5T800-480q0 17-11.5 28.5T760-440H313Z',
  forward: 'M686-450H190q-13 0-21.5-8.5T160-480q0-13 8.5-21.5T190-510h496L459-737q-9-9-9-21t9-21q9-9 21-9t21 9l278 278q5 5 7 10t2 11q0 6-2 11t-7 10L501-181q-9 9-21 9t-21-9q-9-9-9-21t9-21l227-227Z',
  up: 'M440-200v-447L244-451q-12 12-28 11.5T188-452q-11-12-11.5-28t11.5-28l264-264q6-6 13-8.5t15-2.5q8 0 15 2.5t13 8.5l264 264q11 11 11 27.5T772-452q-12 12-28.5 12T715-452L520-647v447q0 17-11.5 28.5T480-160q-17 0-28.5-11.5T440-200Z',
  home: 'M240-200h120v-200q0-17 11.5-28.5T400-440h160q17 0 28.5 11.5T600-400v200h120v-360L480-740 240-560v360Zm-80 0v-360q0-19 8.5-36t23.5-28l240-180q21-16 48-16t48 16l240 180q15 11 23.5 28t8.5 36v360q0 33-23.5 56.5T720-120H560q-17 0-28.5-11.5T520-160v-200h-80v200q0 17-11.5 28.5T400-120H240q-33 0-56.5-23.5T160-200Zm320-270Z',
  desktop: 'M80-120q-17 0-28.5-11.5T40-160q0-17 11.5-28.5T80-200h800q17 0 28.5 11.5T920-160q0 17-11.5 28.5T880-120H80Zm80-120q-33 0-56.5-23.5T80-320v-440q0-33 23.5-56.5T160-840h640q33 0 56.5 23.5T880-760v440q0 33-23.5 56.5T800-240H160Zm0-80h640v-440H160v440Zm0 0v-440 440Z',
  documents: 'M360-240h240q17 0 28.5-11.5T640-280q0-17-11.5-28.5T600-320H360q-17 0-28.5 11.5T320-280q0 17 11.5 28.5T360-240Zm0-160h240q17 0 28.5-11.5T640-440q0-17-11.5-28.5T600-480H360q-17 0-28.5 11.5T320-440q0 17 11.5 28.5T360-400ZM240-80q-33 0-56.5-23.5T160-160v-640q0-33 23.5-56.5T240-880h287q16 0 30.5 6t25.5 17l194 194q11 11 17 25.5t6 30.5v447q0 33-23.5 56.5T720-80H240Zm280-560v-160H240v640h480v-440H560q-17 0-28.5-11.5T520-640ZM240-800v200-200 640-640Z',
  downloads: 'M465-339.5q-7-2.5-13-8.5L308-492q-12-12-11.5-28t11.5-28q12-12 28.5-12.5T365-549l75 75v-286q0-17 11.5-28.5T480-800q17 0 28.5 11.5T520-760v286l75-75q12-12 28.5-11.5T652-548q11 12 11.5 28T652-492L508-348q-6 6-13 8.5t-15 2.5q-8 0-15-2.5ZM240-160q-33 0-56.5-23.5T160-240v-80q0-17 11.5-28.5T200-360q17 0 28.5 11.5T240-320v80h480v-80q0-17 11.5-28.5T760-360q17 0 28.5 11.5T800-320v80q0 33-23.5 56.5T720-160H240Z',
  newFolder: 'M560-320h80v-80h80v-80h-80v-80h-80v80h-80v80h80v80ZM160-160q-33 0-56.5-23.5T80-240v-480q0-33 23.5-56.5T160-800h240l80 80h320q33 0 56.5 23.5T880-640v400q0 33-23.5 56.5T800-160H160Zm0-80h640v-400H447l-80-80H160v480Zm0 0v-480 480Z',
  refresh: 'M480-160q-134 0-227-93t-93-227q0-134 93-227t227-93q69 0 132 28.5T720-690v-70q0-17 11.5-28.5T760-800q17 0 28.5 11.5T800-760v200q0 17-11.5 28.5T760-520H560q-17 0-28.5-11.5T520-560q0-17 11.5-28.5T560-600h128q-32-56-87.5-88T480-720q-100 0-170 70t-70 170q0 100 70 170t170 70q68 0 124.5-34.5T692-367q8-14 22.5-19.5t29.5-.5q16 5 23 21t-1 30q-41 80-117 128t-169 48Z',
  search: 'M380-320q-109 0-184.5-75.5T120-580q0-109 75.5-184.5T380-840q109 0 184.5 75.5T640-580q0 44-14 83t-38 69l224 224q11 11 11 28t-11 28q-11 11-28 11t-28-11L532-372q-30 24-69 38t-83 14Zm0-80q75 0 127.5-52.5T560-580q0-75-52.5-127.5T380-760q-75 0-127.5 52.5T200-580q0 75 52.5 127.5T380-400Z',
  visibility: 'M607.5-372.5Q660-425 660-500t-52.5-127.5Q555-680 480-680t-127.5 52.5Q300-575 300-500t52.5 127.5Q405-320 480-320t127.5-52.5Zm-204-51Q372-455 372-500t31.5-76.5Q435-608 480-608t76.5 31.5Q588-545 588-500t-31.5 76.5Q525-392 480-392t-76.5-31.5ZM235.5-272Q125-344 61-462q-5-9-7.5-18.5T51-500q0-10 2.5-19.5T61-538q64-118 174.5-190T480-800q134 0 244.5 72T899-538q5 9 7.5 18.5T909-500q0 10-2.5 19.5T899-462q-64 118-174.5 190T480-200q-134 0-244.5-72ZM480-500Zm207.5 160.5Q782-399 832-500q-50-101-144.5-160.5T480-720q-113 0-207.5 59.5T128-500q50 101 144.5 160.5T480-280q113 0 207.5-59.5Z',
  check: 'M382-354 721-693q12-12 28-12t28 12q12 12 12 28.5T777-636L410-268q-12 12-28 12t-28-12L182-440q-12-12-11.5-28.5T183-497q12-12 28.5-12t28.5 12l142 143Z',
  down: 'M480-361q-8 0-15-2.5t-13-8.5L268-556q-11-11-11-28t11-28q11-11 28-11t28 11l156 156 156-156q11-11 28-11t28 11q11 11 11 28t-11 28L508-372q-6 6-13 8.5t-15 2.5Z',
};

const app = document.getElementById("app");
let state = null;
let page = "general";
/** In a narrow window: whether a page is open, or the list of pages. */
let inPage = false;
let session = sessionStorage.getItem("session");

// ---- Elements ----

function icon(name) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 -960 960 960");
  svg.setAttribute("aria-hidden", "true");
  const path = document.createElementNS(svg.namespaceURI, "path");
  path.setAttribute("d", ICONS[name]);
  svg.append(path);
  return svg;
}

/** An element. Names in [props] that start with "on" are events, and the others are attributes. False and null leave one out. */
function el(tag, props = {}, ...children) {
  const made = document.createElement(tag);
  for (const [name, value] of Object.entries(props)) {
    if (value === false || value == null) continue;
    if (name.startsWith("on")) made.addEventListener(name.slice(2), value);
    else if (name === "value") made.value = value;
    else made.setAttribute(name, value === true ? "" : value);
  }
  made.append(...children.flat(Infinity).filter((c) => c != null && c !== false));
  return made;
}

const button = (label, onclick, { kind = "", symbol, ...props } = {}) =>
  el("button", { type: "button", class: "btn " + kind, onclick, ...props }, symbol && icon(symbol), label);

const iconButton = (symbol, tip, onclick, props = {}) =>
  el("button", { type: "button", class: "icon", "aria-label": tip, "data-tip": tip, onclick, ...props }, icon(symbol));

const cut = (text, props = {}) => el("span", { ...props, class: "cut " + (props.class ?? "") }, text);

// ---- Tooltips: an explanation, or all of a text that is cut off ----

const tip = el("div", { id: "tip", popover: "manual", role: "tooltip" });
document.body.append(tip);
let tipTimer = 0;
function hideTip() {
  clearTimeout(tipTimer);
  if (tip.matches(":popover-open")) tip.hidePopover();
}
function showTipFor(target, delay) {
  hideTip();
  const cutText = target.matches(".cut") && target.scrollWidth > target.clientWidth ? target.textContent : null;
  const text = target.dataset.tip ?? cutText;
  if (!text) return;
  tipTimer = setTimeout(() => {
    if (!target.isConnected) return;
    tip.textContent = text;
    tip.showPopover();
    const at = target.getBoundingClientRect();
    const size = tip.getBoundingClientRect();
    const below = at.bottom + 4 + size.height < innerHeight;
    tip.style.left = Math.max(8, Math.min(at.left, innerWidth - size.width - 8)) + "px";
    tip.style.top = (below ? at.bottom + 4 : at.top - size.height - 4) + "px";
  }, delay);
}
const tipTarget = (e) => (e.target instanceof Element ? e.target.closest("[data-tip], .cut") : null);
document.addEventListener("pointerover", (e) => {
  const target = tipTarget(e);
  if (target) showTipFor(target, 400);
  else hideTip();
});
document.addEventListener("focusin", (e) => {
  if (e.target.matches(":focus-visible") && e.target.dataset.tip) showTipFor(e.target, 400);
});
for (const name of ["pointerdown", "keydown", "focusout", "scroll"]) document.addEventListener(name, hideTip, true);

// ---- The companion ----

function setStopped(on) {
  document.getElementById("stopped").hidden = !on;
  app.classList.toggle("off", on);
  app.inert = on;
  if (on) for (const open of document.querySelectorAll("dialog[open]")) open.close();
}

/** Asks the companion for something. Rejects when it no longer runs, and says so on the page. */
async function api(name, ask = {}) {
  let answer;
  try {
    answer = await fetch("/api/" + name, { method: "POST", headers: { Authorization: "Bearer " + session }, body: JSON.stringify(ask) });
  } catch (e) {
    setStopped(true);
    throw e;
  }
  if (!answer.ok) {
    setStopped(true);
    throw new Error(name + ": HTTP " + answer.status);
  }
  setStopped(false);
  return answer.json();
}

async function reload() {
  state = await api("state");
  render();
  if (state.update_problem && !document.querySelector("dialog[open]")) askAboutUpdate();
}

/** Makes a change and shows how things are after it. */
async function change(name, ask) {
  const { problem } = await api(name, ask);
  await reload();
  if (problem) await askUser({ title: "That did not work", text: problem, cancel: "Close" });
}

// ---- Dialogs ----

/** Shows [content] in a dialog and resolves with what [close] got, or null when it was cancelled. */
function openDialog(className, title, build) {
  return new Promise((resolve) => {
    let result = null;
    const dialog = el("dialog", {
      class: className, "aria-label": title,
      onclose: () => { dialog.remove(); hideTip(); resolve(result); },
    });
    dialog.append(...[build((value) => { result = value ?? null; dialog.close(); }, dialog)].flat());
    document.body.append(dialog);
    dialog.showModal();
    dialog.querySelector("[autofocus]")?.focus();
  });
}

const askUser = ({ title, text, action, kind = "danger", cancel = "Cancel" }) =>
  openDialog("ask", title, (close) => [
    el("h2", {}, title),
    el("p", {}, text),
    el("div", { class: "buttons" }, button(cancel, () => close(), { autofocus: !action }), action && button(action, () => close(true), { kind, autofocus: true })),
  ]);

async function askAboutUpdate() {
  const again = await askUser({
    title: "Update could not be installed",
    text: "dittoSPACE could not check for or install an update:\n" + state.update_problem + "\n\nRestart with the current build anyway?",
    action: "Restart anyway",
    kind: "main",
  });
  await api("restart-anyway", { on: again === true });
  if (again) setTimeout(() => setStopped(true), 500);
  else await reload();
}

const DEFAULT_NAME = { LOCAL: "Local Vault", REMOTE: "Remote Server" };

const newServer = (kind) => ({
  id: "", name: DEFAULT_NAME[kind], kind, url: kind === "REMOTE" ? "https://" : "", vault_dir: kind === "LOCAL" ? state.vault_directory : "",
  port: 18470, mcp_enabled: true, ai_enabled: false, activitywatch_enabled: false,
});

/** Adds or changes a server. With [welcome] it is the first one, and the dialog waits until its server answers. */
function editServer(initial, { welcome = false } = {}) {
  const title = welcome ? "Welcome to dittoSPACE" : initial.id ? "Edit server" : "Add server";
  return openDialog("editor", title, (close, dialog) => {
    const server = { ...initial };
    const drafts = { LOCAL: initial.vault_dir || state.vault_directory, REMOTE: initial.url || "https://" };
    let starting = false;

    const problem = el("span", { class: "problem", role: "alert" });
    const problemWith = (text, field) => {
      problem.textContent = text ?? "";
      for (const each of dialog.querySelectorAll(".field")) each.classList.toggle("wrong", each.contains(field ?? null));
      field?.focus();
    };
    /** A text field. Escape puts its first text back, and closes the dialog when there is nothing to put back. */
    const input = (id, value, props = {}) => {
      let first = value;
      const made = el("input", {
        id, value, spellcheck: "false", autocomplete: "off", ...props,
        oninput: () => problemWith(null),
        onkeydown: (e) => {
          if (e.key === "Enter") submit();
          else if (e.key === "Escape" && made.value !== first) { made.value = first; problemWith(null); }
          else return;
          e.preventDefault();
        },
      });
      made.reset = (text) => { made.value = first = text; };
      return made;
    };
    const name = input("ed-name", server.name, { autofocus: true });
    const place = input("ed-place", drafts[server.kind]);
    const port = input("ed-port", String(server.port), { inputmode: "numeric" });

    const kinds = el("div", { class: "segments", role: "radiogroup", "aria-label": "Server type" });
    const placeLabel = el("label", { for: "ed-place" });
    const browse = iconButton("folderOpen", "Choose directory", async () => {
      const picked = await chooseDirectory(place.value);
      if (picked) { place.value = picked; problemWith(null); }
    });
    const module = (key, label, text) => {
      const box = el("button", {
        type: "button", class: "module", role: "checkbox", "aria-checked": String(server[key]),
        onclick: () => { server[key] = !server[key]; box.setAttribute("aria-checked", String(server[key])); },
        onkeydown: (e) => { if (e.key === "Enter") { e.preventDefault(); submit(); } },
      }, el("span", { class: "box" }, icon("check")), el("span", {}, label, el("small", {}, text)));
      return box;
    };
    const localOnly = el("div", {},
      el("div", { class: "field-row" }, el("label", { for: "ed-port" }, "Localhost port (127.0.0.1 only)"), el("div", { class: "field port" }, port)),
      el("p", { class: "note" }, "No auth · never exposed outside localhost"),
      module("mcp_enabled", "MCP", "Lets MCP clients read and update this vault at /mcp."),
      module("ai_enabled", "AI management modules", "Robots, lawbook, wakes, and deliveries."),
      module("activitywatch_enabled", "ActivityWatch", "Shows ActivityWatch time sent to " + state.activity_url));

    const showKind = () => {
      const local = server.kind === "LOCAL";
      kinds.replaceChildren(...[["LOCAL", "Local vault"], ["REMOTE", "Remote server"]].map(([kind, label]) =>
        el("button", { type: "button", role: "radio", "aria-checked": String(kind === server.kind), onclick: () => switchTo(kind) }, label)));
      placeLabel.textContent = local ? "Local vault directory" : "Server URL";
      browse.hidden = !local;
      localOnly.hidden = !local;
    };
    const switchTo = (kind) => {
      if (kind === server.kind) return;
      if (name.value.trim() === DEFAULT_NAME[server.kind]) name.reset(DEFAULT_NAME[kind]);
      drafts[server.kind] = place.value;
      server.kind = kind;
      place.reset(drafts[kind]);
      problemWith(null);
      showKind();
      kinds.querySelector("[aria-checked=true]").focus();
    };
    const submit = async () => {
      const local = server.kind === "LOCAL";
      const typed = place.value.trim();
      const next = { ...server, name: name.value.trim() || DEFAULT_NAME[server.kind], url: "", vault_dir: "" };
      if (local) {
        if (!typed.startsWith("/")) return problemWith("Choose a local vault directory.", place);
        next.vault_dir = typed;
        next.port = /^\d+$/.test(port.value.trim()) ? Number(port.value) : 0;
        if (next.port < 1024 || next.port > 65535) return problemWith("Enter a port between 1024 and 65535.", port);
      } else {
        // An address pasted behind the "https://" that is already in the field.
        next.url = typed.replace(/^https?:\/\/(?=https?:\/\/)/i, "").replace(/\/+$/, "");
        if (!/^https?:\/\/[^/]/i.test(next.url)) return problemWith("Enter a valid https:// or http:// server URL.", place);
      }
      if (welcome) {
        starting = true;
        form.hidden = true;
        wait.hidden = false;
        wait.focus();
      }
      const answer = await api(welcome ? "first" : "save", { server: next });
      if (!dialog.isConnected) return;
      if (answer.problem) {
        starting = false;
        form.hidden = false;
        wait.hidden = true;
        return problemWith(answer.problem);
      }
      starting = false;
      close(answer);
    };
    const wait = el("div", { class: "wait", hidden: true, tabindex: "-1", role: "status" }, el("div", { class: "spin" }), "Starting dittoSPACE…");
    const form = el("div", {},
      el("h2", {}, title),
      welcome && el("p", { class: "lead" }, "Keep everything on this computer with a local vault, or connect to your team's server."),
      el("div", { class: "field-row" }, el("span", {}, "Server type"), kinds),
      el("div", { class: "field-row" }, el("label", { for: "ed-name" }, "Display name"), el("div", { class: "field" }, name)),
      el("div", { class: "field-row" }, placeLabel, el("div", { class: "field" }, place, browse)),
      localOnly,
      el("div", { class: "buttons" }, problem, button("Cancel", () => close()), button("Save", submit, { kind: "main" })));
    dialog.addEventListener("close", () => { if (starting) api("first-cancel"); });
    showKind();
    return [form, wait];
  });
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
function dateText(millis) {
  if (!millis) return "";
  const date = new Date(millis);
  return date.getDate() + " " + MONTHS[date.getMonth()] + " " + date.getFullYear();
}
function sizeText(bytes) {
  const tenth = (n) => Math.round(n * 10) / 10;
  if (bytes < 1024) return bytes + " B";
  if (bytes < 1024 ** 2) return Math.round(bytes / 1024) + " kB";
  if (bytes < 1024 ** 3) return tenth(bytes / 1024 ** 2) + " MB";
  return tenth(bytes / 1024 ** 3) + " GB";
}

/** The directory chooser of the companion on Windows. Resolves with a path, or null. */
function chooseDirectory(start) {
  return openDialog("chooser", "Choose directory", (close, dialog) => {
    let here = { path: "", parent: null, entries: [] };
    let shown = [];
    let picked = null;
    let error = null;
    let showHidden = false;
    let sort = { by: "name", up: true };
    const back = [];
    const forward = [];

    const tools = {
      back: iconButton("back", "Back", () => goBack()),
      forward: iconButton("forward", "Forward", () => goForward()),
      up: iconButton("up", "Up (Backspace)", () => goUp()),
      create: iconButton("newFolder", "New directory", () => setCreating(creating.hidden)),
      hidden: iconButton("visibility", "Show hidden files", () => { showHidden = !showHidden; show(); list.focus(); }),
      refresh: iconButton("refresh", "Refresh", () => { go(here.path, false); list.focus(); }),
    };
    const path = el("input", {
      "aria-label": "Path", spellcheck: "false", autocomplete: "off",
      oninput: () => setError(null),
      onkeydown: (e) => {
        if (e.key === "Enter") go(path.value).then((ok) => ok && list.focus());
        else if (e.key === "Escape" && (path.value !== here.path || error)) { path.value = here.path; setError(null); }
        else if (e.key === "Escape") list.focus();
        else return;
        e.preventDefault();
      },
    });
    const search = el("input", {
      "aria-label": "Search this directory", placeholder: "Search this directory", spellcheck: "false", autocomplete: "off",
      oninput: () => show(),
      onkeydown: (e) => {
        if (e.key === "Enter") { picked = shown.find((entry) => entry.dir)?.path ?? null; show(); list.focus(); }
        else if (e.key === "Escape" && search.value) { search.value = ""; show(); }
        else if (e.key === "Escape") list.focus();
        else return;
        e.preventDefault();
      },
    });
    const newName = el("input", {
      "aria-label": "Name of the new directory", spellcheck: "false", autocomplete: "off",
      oninput: () => setError(null),
      onkeydown: (e) => {
        if (e.key === "Enter") create();
        else if (e.key === "Escape" && newName.value) { newName.value = ""; setError(null); }
        else if (e.key === "Escape") setCreating(false);
        else return;
        e.preventDefault();
      },
    });
    const creating = el("div", { class: "new", hidden: true },
      el("div", { class: "field" }, newName), button("Create", () => create(), { kind: "main" }), button("Cancel", () => setCreating(false)));
    const places = el("div", { class: "places" });
    const cols = el("div", { class: "cols" });
    const list = el("div", {
      class: "list", tabindex: "0", role: "listbox", "aria-label": "Directories",
      onclick: (e) => { if (e.target === list) { picked = null; setError(null); show(); } },
      onkeydown: (e) => {
        const dirs = shown.filter((entry) => entry.dir);
        const at = dirs.findIndex((entry) => entry.path === picked);
        const moves = {
          Home: 0, End: dirs.length - 1,
          ArrowDown: at < 0 ? 0 : Math.min(dirs.length - 1, at + 1),
          ArrowUp: at < 0 ? dirs.length - 1 : Math.max(0, at - 1),
        };
        if (e.altKey) return;
        if (e.key in moves) { if (dirs.length) { picked = dirs[moves[e.key]].path; setError(null); show(); } }
        else if (e.key === "Enter") { if (picked) go(picked); else choose(); }
        else if (e.key === "Backspace") goUp();
        else return;
        e.preventDefault();
      },
    });
    const status = cut("", { class: "status" });
    const pathField = el("div", { class: "field path" }, icon("folder"), path);

    const setError = (text) => {
      error = text;
      pathField.classList.toggle("wrong", !!text && creating.hidden);
      status.textContent = text ?? shown.find((entry) => entry.path === picked)?.target ?? picked ?? here.path;
      status.classList.toggle("error", !!text);
    };
    const setCreating = (on) => {
      creating.hidden = !on;
      tools.create.setAttribute("aria-pressed", String(on));
      newName.value = "";
      setError(null);
      (on ? newName : list).focus();
    };

    /** Rows of a directory, and everything that depends on where we are. */
    const show = () => {
      const asked = search.value.trim().toLowerCase();
      const sign = sort.up ? 1 : -1;
      const byName = (a, b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase());
      shown = here.entries
        .filter((entry) => (showHidden || !entry.name.startsWith(".")) && entry.name.toLowerCase().includes(asked))
        .sort((a, b) => b.dir - a.dir || sign * (sort.by === "name" ? byName(a, b) : a[sort.by] - b[sort.by]) || byName(a, b));
      if (!shown.some((entry) => entry.dir && entry.path === picked)) picked = null;
      cols.replaceChildren(...[["name", "Name"], ["modified", "Modified"], ["size", "Size"]].map(([by, label]) =>
        el("button", {
          type: "button", "aria-sort": sort.by === by && (sort.up ? "ascending" : "descending"),
          onclick: () => { sort = { by, up: sort.by === by ? !sort.up : true }; show(); },
        }, label + (sort.by === by ? (sort.up ? " ↑" : " ↓") : ""))));
      list.replaceChildren(...shown.map((entry) => el("div", {
        class: "file" + (entry.dir ? " dir" : ""), role: "option", "aria-selected": entry.dir && String(entry.path === picked), "aria-disabled": !entry.dir && "true",
        onclick: entry.dir && (() => { picked = entry.path; setError(null); mark(); list.focus(); }),
        ondblclick: entry.dir && (() => go(entry.path)),
      }, el("span", {}, icon(entry.dir ? "folder" : "documents"), cut(entry.name)), cut(dateText(entry.modified)), el("span", {}, entry.dir ? "" : sizeText(entry.size)))));
      if (!shown.length) list.append(el("p", {}, asked ? "No matching directories or files." : "Empty directory."));
      list.querySelector("[aria-selected=true]")?.scrollIntoView({ block: "nearest" });
      for (const place of places.querySelectorAll("button")) {
        if (place.dataset.path === here.path) place.setAttribute("aria-current", "true"); else place.removeAttribute("aria-current");
      }
      const allow = (tool, on, tipOn, tipOff) => { tool.disabled = !on; tool.dataset.tip = on ? tipOn : tipOff; };
      allow(tools.back, back.length > 0, "Back", "No previous directory");
      allow(tools.forward, forward.length > 0, "Forward", "No next directory");
      allow(tools.up, !!here.parent, "Up (Backspace)", "Already at the top");
      tools.hidden.setAttribute("aria-pressed", String(showHidden));
      tools.hidden.dataset.tip = showHidden ? "Hide hidden files" : "Show hidden files";
      setError(error);
    };
    /** Only the mark moves, so that a double click still ends on the row that it began on. */
    const mark = () => shown.forEach((entry, i) => { if (entry.dir) list.children[i].setAttribute("aria-selected", String(entry.path === picked)); });

    /** Goes to what [name] answers. When it can't be shown, stays here and says why. */
    const enter = async (name, ask, remember = true) => {
      const next = await api(name, ask);
      if (next.problem) { setError(next.problem); return false; }
      if (remember && here.path && here.path !== next.path) { back.push(here.path); forward.length = 0; }
      if (here.path !== next.path) { search.value = ""; picked = null; list.scrollTop = 0; }
      here = next;
      error = null;
      path.value = next.path;
      show();
      return true;
    };
    const go = (to, remember = true) => {
      const link = here.entries.find((entry) => entry.path === to && entry.missing);
      if (link) { setError("Shortcut target not found: " + link.target); return Promise.resolve(false); }
      return enter("list", { path: here.entries.find((entry) => entry.path === to)?.target ?? to }, remember);
    };
    const goBack = async () => {
      if (!back.length) return;
      const from = here.path;
      const to = back.pop();
      if (await go(to, false)) { forward.push(from); show(); } else back.push(to);
      list.focus();
    };
    const goForward = async () => {
      if (!forward.length) return;
      const from = here.path;
      const to = forward.pop();
      if (await go(to, false)) { back.push(from); show(); } else forward.push(to);
      list.focus();
    };
    const goUp = () => { if (here.parent) go(here.parent).then(() => list.focus()); };
    const create = async () => { if (await enter("make", { path: here.path, name: newName.value })) setCreating(false); };
    /** What is typed in the path counts first, then the row that is picked, then the directory that is open. */
    const choose = async () => {
      const wanted = path.value.trim() !== here.path ? path.value : picked;
      if (!wanted) return close(here.path);
      if (await go(wanted)) close(here.path);
    };

    dialog.addEventListener("keydown", (e) => {
      if (!e.altKey || (e.key !== "ArrowLeft" && e.key !== "ArrowRight")) return;
      e.preventDefault();
      if (e.key === "ArrowLeft") goBack(); else goForward();
    });
    dialog.addEventListener("cancel", (e) => { if (!creating.hidden) { e.preventDefault(); setCreating(false); } });

    api("places").then((found) => {
      let section = "";
      for (const place of found) {
        if (place.section !== section) places.append(el("p", { class: "micro" }, section = place.section));
        places.append(el("button", { type: "button", "data-path": place.path, onclick: () => go(place.path) }, icon(place.icon), cut(place.label)));
      }
      return enter("nearest", { path: start });
    }).then(() => list.focus());

    return [
      el("div", { class: "tools" }, tools.back, tools.forward, tools.up, pathField, el("div", { class: "field search" }, icon("search"), search), tools.create, tools.hidden, tools.refresh),
      el("div", { class: "body" }, places, el("div", { class: "files" }, creating, cols, list)),
      el("div", { class: "foot" }, status, button("Cancel", () => close()), button("Choose directory", choose, { kind: "main" })),
    ];
  });
}

// ---- Pages ----

const isLocal = (server) => server.kind === "LOCAL";
const serverUrl = (server) => (isLocal(server) ? "http://127.0.0.1:" + server.port : server.url);
const serverLabel = (server) => (server.name || server.id) + (isLocal(server) ? " (Local)" : " (Remote)");
const activeServer = () => state.servers.find((server) => server.id === state.active);

const row = (name, tipText, ...rest) => el("div", { class: "row" }, el("span", { class: "name" }, cut(name, { "data-tip": tipText })), el("div", { class: "rest" }, rest));

function switchRow(id, name, tipText, on, ask) {
  const made = row(name, tipText, el("button", {
    type: "button", id, class: "switch", role: "switch", "aria-checked": String(on), "aria-label": name, onclick: () => change(ask, { on: !on }),
  }, el("i")));
  made.lastChild.classList.add("inset");
  return made;
}

function serverPicker() {
  const choices = [["", "None (no active server)"], ...state.servers.map((server) => [server.id, serverLabel(server)])];
  const current = choices.find(([id]) => id === state.active);
  const picker = el("div", { class: "picker" });
  const opener = el("button", {
    type: "button", id: "active-server", "aria-haspopup": "listbox", "aria-expanded": "false", "aria-label": "Active server: " + current[1],
    onclick: () => (picker.lastChild === opener ? open() : shut()),
    onkeydown: (e) => { if (e.key === "ArrowDown" || e.key === "ArrowUp") { e.preventDefault(); if (picker.lastChild === opener) open(); } },
  }, cut(current[1]), icon("down"));
  const outside = (e) => { if (!picker.contains(e.target)) shut(); };
  const shut = () => {
    if (picker.lastChild !== opener) picker.lastChild.remove();
    opener.setAttribute("aria-expanded", "false");
    document.removeEventListener("pointerdown", outside);
  };
  const open = () => {
    const rows = choices.map(([id, label]) => el("button", {
      type: "button", role: "option", "aria-selected": String(id === state.active), onclick: () => { shut(); opener.focus(); if (id !== state.active) change("active", { id }); },
    }, cut(label), id === state.active && icon("check")));
    const moveTo = (i) => rows[(i + rows.length) % rows.length].focus();
    picker.append(el("div", {
      class: "options", role: "listbox", "aria-label": "Active server",
      onkeydown: (e) => {
        const at = rows.indexOf(document.activeElement);
        if (e.key === "ArrowDown") moveTo(at + 1);
        else if (e.key === "ArrowUp") moveTo(at - 1);
        else if (e.key === "Home") moveTo(0);
        else if (e.key === "End") moveTo(-1);
        else if (e.key === "Escape" || e.key === "ArrowLeft") { shut(); opener.focus(); }
        else if (e.key === "Tab") return shut();
        else if (e.key.length === 1 && e.key !== " ") {
          for (let i = 1; i <= rows.length; i++) {
            const next = (at + i) % rows.length;
            if (choices[next][1].toLowerCase().startsWith(e.key.toLowerCase())) { moveTo(next); break; }
          }
        } else return;
        e.preventDefault();
      },
    }, rows));
    opener.setAttribute("aria-expanded", "true");
    document.addEventListener("pointerdown", outside);
    moveTo(choices.indexOf(current));
  };
  picker.append(opener);
  return picker;
}

const head = (title, tipText, ...actions) =>
  el("div", { class: "head" }, iconButton("back", "Back", () => { inPage = false; render(); }, { class: "icon back" }), el("h1", {}, el("span", { "data-tip": tipText }, title)), actions);

function generalPage() {
  const active = activeServer();
  const local = active && isLocal(active);
  const error = local ? state.local_error : null;
  const where = !active ? "No active server selected" : active.name + (local ? " · Local vault" : " · Remote server");
  const detail = error ? "Error: " + error : !active ? "Pick a server above or add one in Servers." : local ? "Vault: " + active.vault_dir : null;
  const manage = button("Manage servers", () => openPage("servers"), { id: "manage" });
  const activeRow = row("Active server", "The server that dittoSPACE opens. Pick None to stay offline.", serverPicker());
  const whereRow = row(where, local ? "127.0.0.1 only, no auth" : null, active && [
    el("span", { class: "dot" + (error ? " error" : local && !state.local_running ? " warning" : "") }),
    cut(serverUrl(active), { class: "muted" }),
    el("a", { class: "btn", href: serverUrl(active), target: "_blank", rel: "noreferrer" }, icon("open"), "Open in browser"),
  ], manage);
  const logsRow = row("Settings & logs directory", null, cut(state.directory), button("Open logs dir", () => api("logs"), { symbol: "folderOpen", id: "logs" }));
  for (const wide of [activeRow, whereRow, logsRow]) wide.classList.add("wide");
  for (const inset of [whereRow, logsRow]) inset.lastChild.classList.add("inset");
  return [
    head("General"),
    activeRow,
    switchRow("startup", "Launch on startup", "Start dittoSPACE on sign-in, including the active server if local (default off).", state.launch_on_startup, "startup"),
    state.has_menu && switchRow("menu-servers", state.system === "macos" ? "Servers in menu" : "Servers in tray menu",
      "Show the server switcher directly in the " + (state.system === "macos" ? "menu" : "tray popup menu") + " (default off).", state.show_servers_in_tray, "menu-servers"),
    whereRow,
    detail && cut(detail, { class: "detail micro" + (error ? " error" : "") }),
    logsRow,
  ];
}

async function saveServer(server) {
  if (await editServer(server)) await reload();
}

function serversPage() {
  const list = state.servers.map((server) => {
    const local = isLocal(server);
    const on = server.id === state.active;
    const about = local
      ? ["127.0.0.1:" + server.port, server.mcp_enabled && "MCP", server.ai_enabled && "AI", server.activitywatch_enabled && "ActivityWatch", server.vault_dir].filter(Boolean).join(" · ")
      : server.url;
    const use = () => change("active", { id: on ? "" : server.id });
    return el("div", { class: "server" },
      icon(local ? "drive" : "cloud"),
      el("div", { class: "what" }, el("div", { class: "title" }, cut(server.name || server.id), el("span", { class: "chip" }, local ? "Local" : "Remote")), cut(about, { class: "micro detail-line" })),
      on
        ? el("button", { type: "button", id: "use-" + server.id, class: "chip on", "data-tip": "Click to have no active server", onclick: use }, "Active")
        : button("Use", use, { id: "use-" + server.id }),
      button("Edit", () => saveServer(server), { id: "edit-" + server.id }),
      iconButton("delete", "Remove server", async () => {
        const yes = await askUser({
          title: "Remove server",
          text: "Remove server '" + server.name + "' from companion settings? Local vault files on disk are never deleted.",
          action: "Remove",
        });
        if (yes) await change("remove", { id: server.id });
      }));
  });
  return [
    head("Servers", "Switch between remote servers, local vault directories (localhost-only, no auth), or no active server.",
      button("Local vault", () => saveServer(newServer("LOCAL")), { symbol: "add", id: "add-local" }),
      button("Remote", () => saveServer(newServer("REMOTE")), { symbol: "add", id: "add-remote" })),
    list.length ? list : el("p", { class: "empty" }, "No servers configured yet. Click '+ Local vault' or '+ Remote' above to add one."),
  ];
}

const PAGES = { general: ["General", "tune", generalPage], servers: ["Servers", "dns", serversPage] };

function openPage(id) {
  page = id;
  inPage = true;
  sessionStorage.setItem("page", id);
  render();
}

function render() {
  const focused = app.contains(document.activeElement) ? document.activeElement.id : "";
  app.classList.toggle("in-page", inPage);
  app.replaceChildren(
    el("nav", { "aria-label": "Preferences" },
      Object.entries(PAGES).map(([id, [title, symbol]]) =>
        el("button", { type: "button", id: "page-" + id, "aria-current": id === page && "page", onclick: () => openPage(id) }, icon(symbol), title)),
      el("p", { class: "micro" }, "Saved for you on this computer, not in any project."),
      el("p", { class: "micro" }, state.version)),
    el("main", {}, el("div", { class: "column" }, PAGES[page][2]())));
  if (focused) document.getElementById(focused)?.focus({ preventScroll: true });
}

async function welcome() {
  const added = await editServer(newServer("LOCAL"), { welcome: true });
  if (added?.url) location.replace(added.url);
  else await reload();
}

async function start() {
  const key = location.hash.slice(1);
  let at = sessionStorage.getItem("page") ?? "general";
  if (key) {
    history.replaceState(null, "", "/");
    const answer = await fetch("/api/open", { method: "POST", body: JSON.stringify({ id: key }) }).catch(() => null);
    if (answer?.ok) {
      ({ session, at } = await answer.json());
      sessionStorage.setItem("session", session);
    }
  }
  if (!session) return setStopped(true);
  if (at in PAGES) {
    page = at;
    inPage = at !== "general";
  }
  await reload();
  if (at === "welcome" && !state.servers.length) welcome();
}

// Another tab, the menu or the server itself may have changed something meanwhile.
addEventListener("focus", () => { if (state) reload().catch(() => {}); });
addEventListener("unhandledrejection", (e) => console.warn(e.reason));
start();
