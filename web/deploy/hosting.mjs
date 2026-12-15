// Publishes the built bundle to Firebase Hosting, https://dittospace.web.app (Hosting REST API).
//   ./gradlew jsBrowserDistribution
//   gcloud auth print-access-token | node deploy/hosting.mjs <web API key>
// The access token is read from stdin and never stored. The web API key is public.
import { createHash } from "node:crypto";
import { readdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { gzipSync } from "node:zlib";

const PROJECT = "isycat", SITE = "dittospace";
const RUN = { serviceId: "dittospace", region: "europe-north1" };
const apiKey = process.argv[2];
if (!apiKey) throw new Error("usage: gcloud auth print-access-token | node deploy/hosting.mjs <web API key>");
const token = readFileSync(0, "utf8").trim();
const dir = fileURLToPath(new URL("../build/dist/js/productionExecutable/", import.meta.url));

async function call(method, url, body, type = "application/json") {
  const r = await fetch(url.startsWith("https:") ? url : "https://firebasehosting.googleapis.com/v1beta1/" + url, {
    method, headers: { Authorization: `Bearer ${token}`, "x-goog-user-project": PROJECT, "Content-Type": type },
    body: body && (type === "application/json" ? JSON.stringify(body) : body),
  });
  const text = await r.text();
  if (!r.ok) throw new Error(`${method} ${url}: HTTP ${r.status} ${text}`);
  return text ? JSON.parse(text) : {};
}

// Same shape as the config.js the backend serves (backend/internal/webapp/static.go).
const config = {
  firebase: { apiKey, authDomain: `${SITE}.web.app`, projectId: PROJECT },
  database: "dittospace", providers: ["google"], project: "sample", projectName: "Sample project",
};
const files = new Map(); // path -> gzipped content
for (const e of readdirSync(dir, { recursive: true, withFileTypes: true })) {
  if (!e.isFile() || e.name.endsWith(".map")) continue;
  const full = `${e.parentPath}/${e.name}`.replaceAll("\\", "/");
  files.set("/" + full.slice(dir.replaceAll("\\", "/").length).replace(/^\/+/, ""), gzipSync(readFileSync(full), { level: 9 }));
}
if (!files.has("/index.html") || !files.has("/app.js")) throw new Error("bundle not built: " + dir);
files.set("/config.js", gzipSync(`window.DITTOSPACE_CONFIG = ${JSON.stringify(config)};\n`));

const sha = (b) => createHash("sha256").update(b).digest("hex");
const version = await call("POST", `sites/${SITE}/versions`, {
  config: {
    headers: [{ glob: "**", headers: { "Cache-Control": "no-cache" } }],
    rewrites: ["/api/**", "/companion/**", "/img/**", "/items/**"].map((glob) => ({ glob, run: RUN })),
  },
});
const hashes = Object.fromEntries([...files].map(([p, b]) => [p, sha(b)]));
const up = await call("POST", `${version.name}:populateFiles`, { files: hashes });
for (const h of up.uploadRequiredHashes ?? []) {
  await call("POST", `${up.uploadUrl}/${h}`, [...files.values()].find((b) => sha(b) === h), "application/octet-stream");
}
await call("PATCH", `${version.name}?updateMask=status`, { status: "FINALIZED" });
await call("POST", `sites/${SITE}/releases?versionName=${version.name}`);
console.log(`released ${files.size} files to https://${SITE}.web.app`);
