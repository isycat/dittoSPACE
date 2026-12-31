// Publishes the built bundle to Firebase Hosting (Hosting REST API).
//   ./gradlew jsBrowserDistribution
//   gcloud auth print-access-token | node deploy/hosting.mjs [path to deploy.yaml] [bundle directory]
// Project, region, site and database come from deploy.yaml (deploy/deploy.example.yaml; default
// ~/.dittospace/deploy.yaml). The Firebase web config is read from the project's web app.
// DS_HOSTING_SITE publishes to that site instead, as a preview: same server and data, never shown to search engines.
// The access token is read from stdin and never stored.
import { createHash } from "node:crypto";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { gzipSync } from "node:zlib";
import { loadSettings, mainAddress } from "../../deploy/common.mjs";

const loaded = loadSettings(process.argv[2]);
const { path: settingsFile, values: settings, need } = loaded;
// Search engines and other crawlers are kept away unless deploy.yaml says search_engines: true (server: DS_SEARCH_ENGINES).
const searchEngines = (settings.search_engines || "false").toLowerCase();
if (!["true", "false"].includes(searchEngines)) throw new Error(`search_engines must be true or false in ${settingsFile}`);
const preview = process.env.DS_HOSTING_SITE;
const hidden = searchEngines === "false" || !!preview;
const PROJECT = need("gcp_project"), SITE = preview || need("hosting_site");
const RUN = { serviceId: "dittospace", region: need("region") };
const token = readFileSync(0, "utf8").trim();
const dir = process.argv[3] ? join(process.argv[3], "/") : fileURLToPath(new URL("../build/dist/js/productionExecutable/", import.meta.url));

async function call(method, url, body, type = "application/json") {
  const r = await fetch(url.startsWith("https:") ? url : "https://firebasehosting.googleapis.com/v1beta1/" + url, {
    method, headers: { Authorization: `Bearer ${token}`, "x-goog-user-project": PROJECT, "Content-Type": type },
    body: body && (type === "application/json" ? JSON.stringify(body) : body),
  });
  const text = await r.text();
  if (!r.ok) throw new Error(`${method} ${url}: HTTP ${r.status} ${text}`);
  return text ? JSON.parse(text) : {};
}

// The web app linked to the Hosting site holds the public Firebase config. Only one site can be linked to it, so a
// preview reads it from the live one.
const site = await call("GET", `projects/${PROJECT}/sites/${need("hosting_site")}`);
if (!site.appId) throw new Error(`Hosting site ${need("hosting_site")} has no linked web app`);
const app = await call("GET", `https://firebase.googleapis.com/v1beta1/projects/${PROJECT}/webApps/${site.appId}/config`);

// Addresses that sign people in themselves instead of through <project>.firebaseapp.com.
const signInDomains = (settings.sign_in_domains || "").split(/[\s,;]+/).filter(Boolean);
for (const d of signInDomains) if (!/^[a-z0-9-]+(\.[a-z0-9-]+)+$/.test(d)) throw new Error(`sign_in_domains in ${settingsFile}: "${d}" is not a plain domain such as space.example.com`);

// Pages at an old address lead to the main one (MainAddress.kt). The preview stays where it is.
const main = preview ? null : mainAddress(loaded);

// Same shape as the config.js the server serves (server-core).
const config = {
  firebase: { apiKey: app.apiKey, authDomain: app.authDomain, projectId: app.projectId },
  database: need("firestore_db"), providers: (settings.auth_providers || "google").split(/[\s,;]+/).filter(Boolean),
  project: need("default_project"), projectName: need("default_project_name"), privacy: !!settings.privacy_contact,
  ...(signInDomains.length ? { authDomains: signInDomains } : {}),
  ...(main ? { mainUrl: main.url, oldHosts: main.hosts, backendOrigin: main.programs } : {}),
};
const files = new Map(); // path -> gzipped content
for (const e of readdirSync(dir, { recursive: true, withFileTypes: true })) {
  if (!e.isFile() || e.name.endsWith(".map")) continue;
  const full = `${e.parentPath}/${e.name}`.replaceAll("\\", "/");
  files.set("/" + full.slice(dir.replaceAll("\\", "/").length).replace(/^\/+/, ""), gzipSync(readFileSync(full), { level: 9 }));
}
if (!files.has("/index.html") || !files.has("/app.js")) throw new Error("bundle not built: " + dir);
if (!hidden) files.set("/robots.txt", gzipSync("User-agent: *\nDisallow:\n"));
else if (!files.has("/robots.txt")) throw new Error("robots.txt is missing from the bundle: " + dir);
files.set("/config.js", gzipSync(`window.DITTOSPACE_CONFIG = ${JSON.stringify(config)};\n`));

const indexHtml = readFileSync(join(dir, "index.html"), "utf8");
const inlineScriptHashes = [...indexHtml.matchAll(/<script>([\s\S]*?)<\/script>/g)]
  .map((m) => `'sha256-${createHash("sha256").update(m[1], "utf8").digest("base64")}'`);
const authFrameHost = app.authDomain ? `https://${app.authDomain}` : "https://*.firebaseapp.com";
const csp = [
  "default-src 'self'",
  `script-src 'self' ${inlineScriptHashes.join(" ")} https://apis.google.com`.replace(/\s+/g, " "),
  "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com",
  "font-src 'self' data: https://fonts.gstatic.com",
  "img-src 'self' https: data: blob:",
  "connect-src 'self' https://securetoken.googleapis.com https://identitytoolkit.googleapis.com https://firestore.googleapis.com https://www.googleapis.com",
  `frame-src ${signInDomains.length ? "'self' " : ""}${authFrameHost} https://accounts.google.com`,
  "object-src 'none'",
  "base-uri 'none'",
  "frame-ancestors 'none'",
  "form-action 'self'",
].join("; ");

const commonSecHeaders = {
  ...(hidden ? { "X-Robots-Tag": "noindex, nofollow, noarchive" } : {}),
  "Strict-Transport-Security": "max-age=31536000; includeSubDomains",
  "X-Content-Type-Options": "nosniff",
  "X-Frame-Options": "DENY",
  "Referrer-Policy": "strict-origin-when-cross-origin",
  "Permissions-Policy": "camera=(), microphone=(), geolocation=(), payment=(), usb=()",
};

// The public site is the same for everybody, so the host's cache answers for the server. The server sends the same headers
// (PublicRoutes.kt); they are repeated here because the "**" rule would take their place.
const publicCsp = "default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; script-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";
const publicPages = (glob, cache) => ({ glob, headers: { "Cache-Control": cache, "Content-Security-Policy": publicCsp, ...commonSecHeaders } });

const sha = (b) => createHash("sha256").update(b).digest("hex");
const version = await call("POST", `sites/${SITE}/versions`, {
  config: {
    headers: [
      {
        glob: "**",
        headers: {
          "Cache-Control": "no-cache",
          "Content-Security-Policy": csp,
          ...commonSecHeaders,
        },
      },
      {
        glob: "/api/**",
        headers: {
          "Cache-Control": "no-store",
          "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'",
          ...commonSecHeaders,
        },
      },
      {
        glob: "/oauth/**",
        headers: {
          "Cache-Control": "no-store",
          "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'self' https: http://127.0.0.1:* http://localhost:*",
          ...commonSecHeaders,
        },
      },
      {
        glob: "/github/app-manifest/**",
        headers: {
          "Cache-Control": "no-store",
          "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self' https://github.com",
          ...commonSecHeaders,
        },
      },
      {
        glob: "/img/**",
        headers: {
          "Content-Security-Policy": "sandbox; default-src 'none'",
          ...commonSecHeaders,
        },
      },
      publicPages("/public", "public, max-age=60, s-maxage=300"),
      publicPages("/public/**", "public, max-age=60, s-maxage=300"),
      ...["logo", "icon"].map((mark) => ({ glob: `/public/*/${mark}`, headers: { ...publicPages("", "public, max-age=60, s-maxage=300").headers, "Content-Security-Policy": "sandbox; default-src 'none'; style-src 'unsafe-inline'" } })),
      { glob: "/public-preview/**", headers: { ...publicPages("", "private, no-store").headers, "X-Robots-Tag": "noindex, nofollow, noarchive" } },
    ],
    // The last rewrite serves the app on its clean URLs (/chat, /p/<project>/board), so a reload works.
    rewrites: [
      // /oauth, /.well-known and /mcp: MCP connect and sign-in on this domain, so the approve page sees __session.
      ...["/api/**", "/companion/**", "/events/**", "/github/**", "/img/**", "/items/**", "/pair", "/pair/**", "/oauth/**", "/.well-known/**", "/mcp", "/mcp/**", "/public", "/public/**", "/public-preview/**"].map((glob) => ({ glob, run: RUN })),
      // The website's files are at the top only. With a second address, the server sends pages under /space to the main one.
      ...(main ? ["/space", "/space/**"].map((glob) => ({ glob, run: RUN })) : []),
      { glob: "**", path: "/index.html" },
    ],
  },
});
const hashes = Object.fromEntries([...files].map(([p, b]) => [p, sha(b)]));
const up = await call("POST", `${version.name}:populateFiles`, { files: hashes });
for (const h of up.uploadRequiredHashes ?? []) {
  await call("POST", `${up.uploadUrl}/${h}`, [...files.values()].find((b) => sha(b) === h), "application/octet-stream");
}
await call("PATCH", `${version.name}?updateMask=status`, { status: "FINALIZED" });
await call("POST", `sites/${SITE}/releases?versionName=${version.name}`);
console.log(`released ${files.size} files to ${preview ? "the preview site" : settings.web_url}`);
