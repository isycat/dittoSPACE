// Who may read which channels, checked with deploy/firestore.rules as they go live. Needs Node 22 and a running Firestore emulator:
//
//   FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 node web/test/rules.mjs [another rules file]
//
// It loads the rules into the emulator, under a project of its own, and asks the way the website does: the two queries of the
// chat sidebar, the newest messages of a channel, and single channels. Everybody who isn't in a channel must get nothing.
import { readFileSync } from "node:fs";

const HOST = process.env.FIRESTORE_EMULATOR_HOST ?? "127.0.0.1:8080";
const RULES = process.argv[2] ?? new URL("../../deploy/firestore.rules", import.meta.url);
const PROJECT = "demo-dittospace-rules";
const DB = `projects/${PROJECT}/databases/(default)`;
const DOCS = `http://${HOST}/v1/${DB}/documents`;

const enc = (v) =>
  v === null ? { nullValue: null }
  : typeof v === "string" ? { stringValue: v }
  : typeof v === "boolean" ? { booleanValue: v }
  : typeof v === "number" ? { integerValue: String(v) }
  : Array.isArray(v) ? { arrayValue: { values: v.map(enc) } }
  : { mapValue: { fields: fields(v) } };
const fields = (o) => Object.fromEntries(Object.entries(o).map(([k, v]) => [k, enc(v)]));

async function call(method, url, token, body) {
  const headers = { "content-type": "application/json", ...(token ? { authorization: `Bearer ${token}` } : {}) };
  const res = await fetch(url, { method, headers, body: body && JSON.stringify(body) });
  return { status: res.status, data: await res.json().catch(() => null) };
}
async function admin(method, url, body) {
  const r = await call(method, url, "owner", body); // the emulator's own name for "no rules apply"
  if (r.status !== 200) throw new Error(`${method} ${url}: ${r.status} ${JSON.stringify(r.data)}`);
}
const put = (path, data) => admin("PATCH", `${DOCS}/${path}`, { fields: fields(data) });

/** A sign-in as the emulator takes it: not signed. */
function signIn(mid, role, member = true, more = {}) {
  const part = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
  const now = Math.floor(Date.now() / 1000);
  const claims = {
    iss: `https://securetoken.google.com/${PROJECT}`, aud: PROJECT, sub: `uid-${mid}`, user_id: `uid-${mid}`,
    iat: now, auth_time: now, exp: now + 3600, firebase: { identities: {}, sign_in_provider: "custom" }, mid, role, member, ...more,
  };
  return `${part({ alg: "none", typ: "JWT" })}.${part(claims)}.`;
}

const eq = (path, value) => ({ fieldFilter: { field: { fieldPath: path }, op: "EQUAL", value: enc(value) } });
const has = (path, value) => ({ fieldFilter: { field: { fieldPath: path }, op: "ARRAY_CONTAINS", value: enc(value) } });
const and = (...filters) => ({ compositeFilter: { op: "AND", filters } });

/** The ids a query over the channels gives, or "refused". */
async function query(token, where, from = { collectionId: "channels" }) {
  const r = await call("POST", `${DOCS}:runQuery`, token, { structuredQuery: { from: [from], ...(where && { where }) } });
  if (r.status === 403) return "refused";
  if (r.status !== 200) throw new Error(`query: ${r.status} ${JSON.stringify(r.data)}`);
  return r.data.filter((d) => d.document).map((d) => d.document.name.split("/").at(-1)).sort().join(" ");
}
/** "read", or "refused". */
async function get(token, path) {
  const r = await call("GET", `${DOCS}/${path}`, token);
  if (r.status === 200) return "read";
  if (r.status === 403) return "refused";
  throw new Error(`${path}: ${r.status} ${JSON.stringify(r.data)}`);
}

let failed = 0;
let checks = 0;
function check(what, got, want) {
  checks++;
  if (got === want) return;
  failed++;
  console.error(`FAIL ${what}: got "${got}", expected "${want}"`);
}

await admin("DELETE", `http://${HOST}/emulator/v1/${DB}/documents`);
await admin("PUT", `http://${HOST}/emulator/v1/projects/${PROJECT}:securityRules`, {
  rules: { files: [{ name: "firestore.rules", content: readFileSync(RULES, "utf8") }] },
});

const can = (o) => ({ admin: false, trusted: false, projects_read: false, backlog_read: false, channels_read_public: false, ...o });
await put("sys/access", {
  roles: {
    default: can({}),
    owner: can({ admin: true, trusted: true, projects_read: true, backlog_read: true, channels_read_public: true }),
    contributor: can({ trusted: true, projects_read: true, backlog_read: true, channels_read_public: true }),
    visitor: can({ projects_read: true, backlog_read: true }),
    guest: can({ trusted: true }), // may chat where they are added, but not read the open channels
  },
  // Somebody who was removed keeps the old sign-in until it runs out.
  actors: { gone: can({}) },
});
const channel = (o) => ({ kind: "channel", project: "", topic: "", owners: [], members: [], public: true, public_visible: true, ...o });
const channels = {
  general: channel({}),
  design: channel({ owners: ["corin"], members: ["sam"] }),
  hiring: channel({ owners: ["corin", "vera"], members: ["corin", "vera", "gone"], public: false, public_visible: false }),
  secret: channel({ project: "secret", members: ["corin"], public_visible: false, private_project: true }),
  "dm~corin~sam": channel({ kind: "dm", owners: ["corin", "sam"], members: ["corin", "sam"], public: false, public_visible: false }),
  "gdm~alex~corin~sam": channel({ kind: "group_dm", owners: ["alex", "corin", "sam"], members: ["alex", "corin", "sam"], public: false, public_visible: false }),
  owned: channel({ owners: ["corin"], public: false, public_visible: false }),
  "dm~corin~vera": channel({ kind: "dm", owners: ["corin", "vera"], members: ["corin", "vera"] }), // a DM is never open, whatever public_visible says
  // Fields that don't look as they should open nothing.
  "odd-text": channel({ members: "sam corin", public: false, public_visible: false }),
  "odd-null": channel({ members: null, owners: null, public: false, public_visible: false }),
  "odd-none": { kind: "channel" },
};
for (const [id, data] of Object.entries(channels)) {
  await put(`channels/${id}`, data);
  await put(`channels/${id}/chunks/000000`, { msgs: [{ seq: 1, author: "corin", text: "hello" }] });
}

const people = {
  alex: signIn("alex", "owner"),
  corin: signIn("corin", "contributor"),
  sam: signIn("sam", "contributor"),
  nora: signIn("nora", "contributor"), // in no channel at all
  vera: signIn("vera", "visitor"), // listed in a private channel, but her role may not read chat
  gone: signIn("gone", "contributor"),
  gus: signIn("gus", "guest"),
  // Signed in as somebody from outside: nothing is read directly, not even what the roles would allow since.
  outsider: signIn("sam", "contributor", true, { guest: true }),
  nameless: signIn(undefined, "contributor"), // a sign-in without a member id
  stranger: signIn("corin", "contributor", false), // signed in, not on the member list, says it is corin
  nobody: null,
};
const mids = { outsider: "sam", nameless: "nameless", stranger: "corin", nobody: "corin" };

// The sidebar's query for the private channels and direct messages somebody is in.
const mine = {
  alex: "gdm~alex~corin~sam", corin: "dm~corin~sam dm~corin~vera gdm~alex~corin~sam hiring secret", sam: "design dm~corin~sam gdm~alex~corin~sam",
  nora: "", gus: "", outsider: "refused", nameless: "refused", vera: "refused", gone: "refused", stranger: "refused", nobody: "refused",
};
// Its query for the open channels.
const open = { alex: "design general", corin: "design general", sam: "design general", nora: "design general", gus: "refused", outsider: "refused", nameless: "refused", vera: "refused", gone: "refused", stranger: "refused", nobody: "refused" };
// Single channels and their messages.
const reads = {
  alex: ["general", "design", "hiring", "secret", "owned", "gdm~alex~corin~sam", "odd-text", "odd-null", "odd-none"], // not other people's DMs
  corin: ["general", "design", "hiring", "secret", "owned", "dm~corin~sam", "dm~corin~vera", "gdm~alex~corin~sam"],
  sam: ["general", "design", "dm~corin~sam", "gdm~alex~corin~sam"],
  nora: ["general", "design"],
  nameless: [], outsider: [],
  gus: [], vera: [], gone: [], stranger: [], nobody: [],
};

for (const [name, token] of Object.entries(people)) {
  const mid = mids[name] ?? name;
  check(`${name} asks for own channels`, await query(token, has("members", mid)), mine[name]);
  check(`${name} asks for open channels`, await query(token, and(eq("kind", "channel"), eq("public_visible", true))), open[name]);
  // Nobody gets a list of channels that somebody else is in, or of all closed channels.
  for (const other of ["corin", "sam"].filter((o) => o !== mid)) {
    check(`${name} asks for ${other}'s channels`, await query(token, has("members", other)), "refused");
    check(`${name} asks for ${other}'s or own channels`, await query(token, {
      fieldFilter: { field: { fieldPath: "members" }, op: "ARRAY_CONTAINS_ANY", value: enc([mid, other]) },
    }), "refused");
  }
  check(`${name} asks for all channels`, await query(token), "refused");
  check(`${name} asks for own channels or direct messages`, await query(token, { compositeFilter: { op: "OR", filters: [has("members", mid), eq("kind", "dm")] } }), "refused");
  check(`${name} asks for messages of all channels`, await query(token, null, { collectionId: "chunks", allDescendants: true }), "refused");
  check(`${name} asks for direct messages`, await query(token, eq("kind", "dm")), "refused");
  if (name !== "alex") check(`${name} asks for closed channels`, await query(token, and(eq("kind", "channel"), eq("public_visible", false))), "refused");
  for (const id of Object.keys(channels)) {
    const want = reads[name].includes(id) ? "read" : "refused";
    check(`${name} opens ${id}`, await get(token, `channels/${encodeURIComponent(id)}`), want);
    check(`${name} reads messages in ${id}`, await get(token, `channels/${encodeURIComponent(id)}/chunks/000000`), want);
  }
}
// Boards: the visitor's own sign-in from before "guest" existed still follows their role.
await put("boards/open", { private: false, rows: [] });
await put("boards/closed", { private: true, allowed_members: ["sam", "vera"], rows: [] });
for (const [name, seen] of Object.entries({ alex: "open closed", corin: "open", sam: "open closed", vera: "open closed", outsider: "", gone: "", stranger: "", nobody: "" })) {
  for (const id of ["open", "closed"]) check(`${name} opens the board ${id}`, await get(people[name], `boards/${id}`), seen.split(" ").includes(id) ? "read" : "refused");
}
await put("chat_state/sam", { channels: {} });
check("sam reads own chat state", await get(people.sam, "chat_state/sam"), "read");
check("outsider reads own chat state", await get(people.outsider, "chat_state/sam"), "refused");
for (const name of ["alex", "outsider"]) check(`${name} reads how much came from outside`, await get(people[name], "sys/outside_usage"), "refused");

// Reading is all a browser may do.
for (const name of ["alex", "corin"]) {
  const r = await call("PATCH", `${DOCS}/channels/hiring`, people[name], { fields: fields({ members: ["nora"] }) });
  check(`${name} writes to a channel`, r.status === 403 ? "refused" : `status ${r.status}`, "refused");
}

// Before the server has written who may do what, nobody reads anything.
await admin("DELETE", `${DOCS}/sys/access`);
for (const [name, token] of Object.entries(people)) {
  check(`${name} asks for own channels without sys/access`, await query(token, has("members", mids[name] ?? name)), "refused");
  for (const id of ["general", "hiring", "dm~corin~sam"]) check(`${name} opens ${id} without sys/access`, await get(token, `channels/${id}`), "refused");
}

console.log(failed ? `${failed} of ${checks} checks failed` : `rules: ${checks} checks passed`);
process.exit(failed ? 1 : 0);
