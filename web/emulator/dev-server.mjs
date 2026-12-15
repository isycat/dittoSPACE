// Dev server for proof 7: serves the production web bundle and a stub of the backend's POST /api/session
// (spec §3.1) against the Firebase Auth emulator. The real endpoint lives in the Go backend.
//   FIREBASE_AUTH_EMULATOR_HOST is set here, so this never talks to a real Firebase project.
import { createServer } from "node:http";
import { readFile, stat } from "node:fs/promises";
import { extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";
import YAML from "yaml";

process.env.FIREBASE_AUTH_EMULATOR_HOST ??= "127.0.0.1:9099";
const { initializeApp } = await import("firebase-admin/app");
const { getAuth } = await import("firebase-admin/auth");

const here = fileURLToPath(new URL(".", import.meta.url));
const root = normalize(join(here, "..", "build", "dist", "js", process.env.BUNDLE ?? "productionExecutable"));
const port = Number(process.env.PORT ?? 8787);
initializeApp({ projectId: "demo-dittospace" });
const auth = getAuth();

const members = () => readFile(join(here, "members.yaml"), "utf8").then((t) => YAML.parse(t).members ?? []);

/** Allow-list check: Google by email, GitHub by numeric id (spec §3.1). */
async function findMember(tok) {
  const list = await members();
  const provider = tok.firebase?.sign_in_provider;
  if (provider === "google.com") return list.find((m) => m.google && m.google.toLowerCase() === (tok.email ?? "").toLowerCase());
  if (provider === "github.com") {
    const ghId = tok.firebase?.identities?.["github.com"]?.[0];
    return list.find((m) => m.github_id && String(m.github_id) === String(ghId));
  }
  return undefined;
}

async function session(req, res) {
  let body = "";
  for await (const chunk of req) { body += chunk; if (body.length > 16384) return send(res, 413, { error: "too_large" }); }
  let idToken;
  try { idToken = JSON.parse(body).idToken; } catch { return send(res, 400, { error: "bad_json" }); }
  let tok;
  try { tok = await auth.verifyIdToken(idToken); } catch { return send(res, 401, { error: "bad_token" }); }
  const m = await findMember(tok);
  if (!m) return send(res, 403, { error: "not_a_member" });
  if (tok.member !== true || tok.role !== m.role) await auth.setCustomUserClaims(tok.uid, { member: true, role: m.role, mid: m.id });
  const headers = {};
  try {
    const cookie = await auth.createSessionCookie(idToken, { expiresIn: 14 * 24 * 3600 * 1000 });
    headers["Set-Cookie"] = `__Host-ds_session=${cookie}; Path=/; HttpOnly; Secure; SameSite=Lax; Max-Age=${14 * 24 * 3600}`;
  } catch { /* the emulator may not mint session cookies; not needed by the spike */ }
  send(res, 200, { member: true, id: m.id, role: m.role }, headers);
}

function send(res, code, obj, headers = {}) {
  res.writeHead(code, { "Content-Type": "application/json", "Cache-Control": "no-store", ...headers });
  res.end(JSON.stringify(obj));
}

const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript", ".css": "text/css", ".map": "application/json", ".txt": "text/plain" };

createServer(async (req, res) => {
  const url = new URL(req.url, "http://x");
  if (url.pathname === "/api/session" && req.method === "POST") return session(req, res).catch((e) => send(res, 500, { error: String(e) }));
  const file = normalize(join(root, url.pathname === "/" ? "index.html" : decodeURIComponent(url.pathname)));
  if (!file.startsWith(root)) { res.writeHead(403); return res.end(); }
  try {
    if (!(await stat(file)).isFile()) throw new Error();
    res.writeHead(200, { "Content-Type": TYPES[extname(file)] ?? "application/octet-stream" });
    res.end(await readFile(file));
  } catch { res.writeHead(404); res.end("not found"); }
}).listen(port, "127.0.0.1", () => console.log(`dittoSPACE web on http://127.0.0.1:${port}  (bundle: ${root})`));
