// Puts a package of build.mjs on a server that runs on Google Cloud Run, with the website on Firebase Hosting.
//   node deploy/deploy.mjs up <directory with the package> <SHA-256 of its manifest>
//   node deploy/deploy.mjs companion <directory>  publishes a signed release: dittospace-companion.exe and latest.json
//   node deploy/deploy.mjs back                  returns server and website to what the last deploy replaced
// Needs Node.js 22 and gcloud, signed in. Values of the installation come from deploy.yaml (deploy.example.yaml).
// Nothing is compiled here. Every step has a time limit, and none waits for input.
//
// `up` starts the new server without visitors and switches only when it answers. If it doesn't answer after the
// switch, the old one gets the visitors back. Running `up` again after a failure picks up where it stopped.
// It refuses to replace a server whose commit is not part of the new one, or not known. After a history rewrite, or for
// a server that no `up` put there, add --replace <revision> once you have checked that yourself.
//
// The companion is signed on Windows, with the key in Credential Manager (companion/scripts/release-key.ps1).
import { mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { request as httpRequest } from "node:http";
import { request as httpsRequest } from "node:https";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import { gunzipSync } from "node:zlib";
import { hideInLog, loadSettings, mainAddress, sha256, Steps } from "./common.mjs";

const SERVICE = "dittospace";
const TAG = "next"; // the new revision's own address, until it has the visitors
const LABEL = { commit: "dittospace-commit", previous: "dittospace-previous", website: "dittospace-previous-website" };
const root = fileURLToPath(new URL("..", import.meta.url));
const steps = new Steps(join(homedir(), ".dittospace", "deploy.log"));
let state = "Nothing changed.";

const { values: flags, positionals: [command, ...args] } =
  parseArgs({ allowPositionals: true, options: { replace: { type: "string" } } });
if (!((command === "up" && args.length === 2) || (command === "companion" && args.length === 1) || (command === "back" && args.length === 0))) {
  console.error("usage: deploy.mjs up <directory> <manifest SHA-256> [--replace <revision>]  |  deploy.mjs companion <directory>  |  deploy.mjs back");
  process.exit(2);
}

const settings = loadSettings();
const project = settings.need("gcp_project"), region = settings.need("region"), site = settings.need("hosting_site");
const main = mainAddress(settings);
const hostOf = (url) => (URL.canParse(url) ? new URL(url).hostname : undefined);
hideInLog(...[project, site, settings.values.state_bucket, settings.values.data_repo].filter((v) => v !== SERVICE),
  settings.values.privacy_contact, ...["sign_in_domains", "feedback_sites"].flatMap((k) => (settings.values[k] ?? "").split(/[\s,;]+/)), ...["web_url", "public_url", "main_url", "mcp_url"].map((k) => hostOf(settings.values[k])));
const where = [`--project=${project}`, `--region=${region}`];
/** A fresh token for each use, because a deploy can outlast one. It is never logged. */
const accessToken = async (run) => (await run("gcloud", ["auth", "print-access-token"], { secret: true })).trim();
const short = (commit) => commit.slice(0, 7);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

/** The service, and the revision that has all visitors. */
async function readService(run) {
  const service = JSON.parse(await run("gcloud", ["run", "services", "describe", SERVICE, ...where, "--format=json"], { secret: true }));
  hideInLog(service.metadata.namespace, hostOf(service.status.url)); // the project's number, and the run.app address
  const serving = service.status.traffic.filter((t) => t.percent > 0);
  if (serving.length !== 1) throw new Error(`visitors are split over ${serving.length} revisions; send them all to one first`);
  const name = serving[0].revisionName;
  const revision = JSON.parse(await run("gcloud", ["run", "revisions", "describe", name, ...where, "--format=json"], { secret: true }));
  return { service, live: { name, labels: revision.metadata.labels ?? {}, container: revision.spec.containers[0] } };
}

/** Where images go: image_repository in deploy.yaml, or else where the live image came from. */
const imageRepository = (live) => settings.values.image_repository || live.container.image.replace(/@.*$/, "").replace(/:[^/:]*$/, "");

const switchTo = (run, revision, ...more) =>
  run("gcloud", ["run", "services", "update-traffic", SERVICE, ...where, `--to-revisions=${revision}=100`, ...more]);

/** Waits until the server at `base` answers, website files included. */
async function checkAnswers(base, { signal, progress }, tries = 12) {
  for (let i = 1; ; i++) {
    try {
      const timeout = AbortSignal.any([signal, AbortSignal.timeout(15_000)]);
      const health = await fetch(`${base}/health`, { signal: timeout });
      const text = (await health.text()).trim();
      if (!health.ok || text !== "ok") throw new Error(`/health answered HTTP ${health.status}`);
      const page = await fetch(`${base}/`, { signal: timeout });
      if (!page.ok || !(await page.text()).includes("app.js")) throw new Error(`/ answered HTTP ${page.status} without the website`);
      return;
    } catch (e) {
      if (i >= tries || signal.aborted) throw e;
      progress(`try ${i} of ${tries}: ${e.message}`);
      await wait(5_000);
    }
  }
}

async function hosting(run, signal, method, path) {
  const r = await fetch(`https://firebasehosting.googleapis.com/v1beta1/sites/${site}/${path}`,
    { method, signal, headers: { Authorization: `Bearer ${await accessToken(run)}`, "x-goog-user-project": project } });
  if (!r.ok) throw new Error(`${method} ${path}: HTTP ${r.status} ${(await r.text()).slice(0, 300)}`);
  return r.json();
}

/** Finds the package's files by their checksums, whatever they are called now, and unpacks them. */
function unpack(directory, manifestSha, work) {
  const found = new Map(readdirSync(directory, { withFileTypes: true }).filter((e) => e.isFile())
    .map((e) => readFileSync(join(directory, e.name))).map((bytes) => [sha256(bytes), bytes]));
  if (!found.has(manifestSha)) throw new Error("no file has the manifest's SHA-256");
  const manifest = JSON.parse(found.get(manifestSha));
  const missing = manifest.parts.flatMap((p, i) => (found.has(p) ? [] : [i]));
  if (missing.length) throw new Error(`missing or damaged: part ${missing.join(", ")} of ${manifest.parts.length}`);
  const bytes = gunzipSync(Buffer.concat(manifest.parts.map((p) => found.get(p))));
  let at = 0;
  for (const file of manifest.files) {
    const content = bytes.subarray(at, at += file.size);
    const target = resolve(work, file.path);
    if (sha256(content) !== file.sha256 || !target.startsWith(work)) throw new Error(`damaged: ${file.path}`);
    mkdirSync(dirname(target), { recursive: true });
    writeFileSync(target, content);
  }
  return manifest;
}

/** Sends an OCI image to the registry, without Docker. Layers that are there already are skipped. */
async function pushImage({ run, signal, progress }, repository, digest, blobsDir) {
  const [host, ...path] = repository.split("/");
  const local = /^localhost(:|$)/.test(host);
  const base = `${local ? "http" : "https"}://${host}/v2/${path.join("/")}`;
  const headers = { Authorization: `Bearer ${await accessToken(run)}` };
  const blob = (d) => readFileSync(join(blobsDir, d.replace("sha256:", "")));
  const raw = blob(digest);
  const manifest = JSON.parse(raw);
  const blobs = [manifest.config, ...manifest.layers];
  let sent = 0;
  for (const [i, b] of blobs.entries()) {
    if ((await fetch(`${base}/blobs/${b.digest}`, { method: "HEAD", headers, signal })).ok) continue;
    const start = await fetch(`${base}/blobs/uploads/`, { method: "POST", headers, signal });
    if (start.status !== 202) throw new Error(`the registry refused an upload: HTTP ${start.status} ${(await start.text()).slice(0, 300)}`);
    const url = new URL(start.headers.get("location"), base);
    url.searchParams.set("digest", b.digest);
    const status = await put(url, blob(b.digest), headers, signal,
      (percent) => progress(`file ${i + 1} of ${blobs.length}, ${percent}% of ${(b.size / 1e6).toFixed(1)} MB`));
    if (status !== 201) throw new Error(`the registry refused ${b.digest}: HTTP ${status}`);
    sent += b.size;
  }
  const r = await fetch(`${base}/manifests/${digest}`, { method: "PUT", headers: { ...headers, "Content-Type": manifest.mediaType }, body: raw, signal });
  if (r.status !== 201) throw new Error(`the registry refused the image: HTTP ${r.status} ${(await r.text()).slice(0, 300)}`);
  return `sent ${(sent / 1e6).toFixed(1)} MB`;
}

/** PUT that reports how much is sent, which fetch cannot do. */
function put(url, bytes, headers, signal, onPercent) {
  return new Promise((done, reject) => {
    const req = (url.protocol === "http:" ? httpRequest : httpsRequest)(url, {
      method: "PUT", signal, headers: { ...headers, "Content-Type": "application/octet-stream", "Content-Length": bytes.length },
    }, (res) => { res.resume(); res.on("end", () => done(res.statusCode)); });
    req.on("error", reject);
    const CHUNK = 256 * 1024;
    (function send(at) {
      onPercent(Math.round(Math.min(at / bytes.length, 1) * 100));
      if (at >= bytes.length) req.end();
      else req.write(bytes.subarray(at, at + CHUNK), (e) => { if (!e) send(at + CHUNK); });
    })(0);
  });
}

async function up([directory, manifestSha]) {
  const work = join(resolve(directory), "unpacked");
  try {
    const pack = await steps.step("Check and unpack the package", 120, async () => unpack(directory, manifestSha.toLowerCase(), work));
    steps.say(`    commit ${short(pack.commit)}, companion ${pack.companion ? `build ${pack.companion.build}` : "not included"}`);

    const { service, live, website } = await steps.step("Check what is live", 120, async ({ run, signal }) => {
      const now = await readService(run);
      const commit = now.live.labels[LABEL.commit];
      if (!pack.history.includes(commit) && flags.replace !== now.live.name) {
        throw new Error(`${now.live.name} ${commit ? `runs commit ${short(commit)}, which is not part of ${short(pack.commit)}` : "doesn't say which commit it runs"}; `
          + `check that ${short(pack.commit)} has all of its changes, then add --replace ${now.live.name}`);
      }
      const { releases } = await hosting(run, signal, "GET", "releases?pageSize=1");
      return { ...now, website: releases?.[0]?.version?.name.split("/").at(-1) ?? "" };
    });
    steps.say(`    ${live.name} has the visitors`);

    // Before anything changes, so that a missing key stops the run early.
    if (pack.companion) await steps.step("Sign the companion", 120, ({ run }) => signCompanion(run, pack, work));

    if (live.labels[LABEL.commit] === pack.commit) {
      steps.say(`    the server runs ${short(pack.commit)} already`);
    } else {
      const repository = imageRepository(live);
      await steps.step("Upload the server image", 15 * 60, (s) => pushImage(s, repository, pack.image, join(work, "image")));

      const fresh = await steps.step("Start the new server without visitors", 8 * 60, async ({ run }) => {
        const env = ["ai_enabled", "search_engines", "privacy_contact"].filter((k) => settings.values[k]).map((k) => `DS_${k.toUpperCase()}=${settings.values[k]}`);
        env.push(`DS_MAIN_URL=${main?.url ?? ""}`);
        env.push(`DS_SIGN_IN_DOMAINS=${settings.values.sign_in_domains ?? ""}`); // also when empty, so that it can be turned off
        env.push(`DS_TRUSTED_PROXIES=${(settings.values.trusted_proxies ?? "").split(/[\s,;]+/).filter(Boolean).join(",")}`);
        env.push(`DS_FEEDBACK_SITES=${settings.values.feedback_sites ?? ""}`);
        await run("gcloud", ["run", "deploy", SERVICE, ...where, `--image=${repository}@${pack.image}`, "--no-traffic", `--tag=${TAG}`,
          `--update-labels=${LABEL.commit}=${pack.commit},${LABEL.previous}=${live.name},${LABEL.website}=${website}`,
          `--update-env-vars=^;^${env.join(";")}`]);
        const tagged = (await readService(run)).service.status.traffic.find((t) => t.tag === TAG);
        if (!tagged?.url || tagged.revisionName === live.name) throw new Error("the new revision has no address of its own");
        return tagged;
      });
      state = `${live.name} still has the visitors. ${fresh.revisionName} was uploaded and gets none.`;
      await steps.step(`Check that ${fresh.revisionName} answers`, 180, (s) => checkAnswers(fresh.url, s));

      try {
        await steps.step(`Send the visitors to ${fresh.revisionName}`, 240, async (s) => {
          const { run } = s;
          const now = (await readService(run)).live.name;
          if (now !== live.name) throw new Error(`${now} went live meanwhile`);
          state = `The switch from ${live.name} to ${fresh.revisionName} was cut off.`;
          await switchTo(run, fresh.revisionName, `--remove-tags=${TAG}`);
          await checkAnswers(service.status.url, s);
        });
      } catch (e) {
        if (state.startsWith("The switch")) {
          await steps.step(`Send the visitors back to ${live.name}`, 180, ({ run }) => switchTo(run, live.name).then(() => {}));
          state = `${live.name} has the visitors again.`;
        }
        throw e;
      }
      state = `The new server ${fresh.revisionName} is live, the website is still the old one. Run the same command again, or: deploy.mjs back`;
    }

    await steps.step("Publish the website", 10 * 60, async ({ run }) => {
      const output = await run(process.execPath, [join(root, "web/deploy/hosting.mjs"), settings.path, join(work, "website")],
        { input: await accessToken(run) });
      return output.trim().split("\n").at(-1);
    });
    state = "The new server and website are live, the companion is not published. Run the same command again.";

    if (pack.companion) await steps.step("Publish the companion", 10 * 60, (s) => publishCompanion(s, { service, live }, join(work, "companion")));
    const repo = imageRepository(live);
    const prevDigest = live.container.image.includes("@") ? live.container.image.split("@")[1] : "";
    await steps.step("Prune old server images (keep latest 2)", 180, (s) => pruneOldImages(s, repo, [pack.image, prevDigest]));
    steps.say(`Done: ${short(pack.commit)} is live. To undo: node deploy/deploy.mjs back`);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
}

async function pruneOldImages({ run }, repository, keepDigests) {
  try {
    const out = await run("gcloud", ["artifacts", "docker", "images", "list", repository,
      "--include-tags", "--sort-by=~UPDATE_TIME", "--format=json"]);
    const list = JSON.parse(out || "[]");
    const kept = new Set(keepDigests.filter(Boolean));
    const toDelete = [];
    for (const img of list) {
      const digest = img.version || "";
      if (!digest) continue;
      if (kept.has(digest) || kept.size < 2) { kept.add(digest); continue; }
      toDelete.push(`${repository}@${digest}`);
    }
    for (const [i, ref] of toDelete.entries()) {
      try {
        await run("gcloud", ["artifacts", "docker", "images", "delete", ref, "--delete-tags", "--quiet"]);
      } catch {
        // The account that deploys from GitHub may only add images. A rule in the registry removes them instead.
        return `${toDelete.length - i} old image(s) not removed, gcloud refused; see "Old server images" in deploy/OPTIONS.md`;
      }
    }
    return toDelete.length ? `removed ${toDelete.length} old image(s)` : "already <= 2 images";
  } catch (e) {
    return `skipped (${e.message})`;
  }
}

async function signCompanion(run, pack, work) {
  const { build, publicKey } = pack.companion;
  // The key goes from Credential Manager to the signing program over stdin (release-key-store.ps1).
  await run("powershell.exe", ["-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command",
    "$ErrorActionPreference = 'Stop'; . $env:DS_KEY_STORE; " +
    "Invoke-ReleaseSign (Read-ReleaseKey) sign $env:DS_VERSION $env:DS_BUILD $env:DS_PUBLIC $env:DS_MANIFEST windows-amd64 $env:DS_EXE"],
  { env: {
    DS_KEY_STORE: join(root, "companion/scripts/release-key-store.ps1"), DS_EXE: join(work, "companion/dittospace-companion.exe"),
    DS_VERSION: short(pack.commit), DS_BUILD: String(build), DS_PUBLIC: publicKey, DS_MANIFEST: join(work, "companion/latest.json"),
  } });
  return `build ${build}`;
}

/** Reads latest.json, and checks that it describes the exe beside it. Companions check the signature themselves. */
function readRelease(directory) {
  const release = JSON.parse(readFileSync(join(directory, "latest.json"), "utf8"));
  const file = release.files?.["windows-amd64"];
  const exe = readFileSync(join(directory, "dittospace-companion.exe"));
  if (!file?.signature || !Number.isSafeInteger(release.build) || file.name !== `${release.build}/dittospace-companion.exe`) {
    throw new Error("latest.json is not a signed companion release");
  }
  if (file.size !== exe.length || file.sha256 !== sha256(exe)) throw new Error("latest.json describes another exe");
  return release;
}

async function publishCompanion({ run, signal }, { service, live }, directory) {
  const address = service.status.url;
  const { build } = readRelease(directory);
  const location = live.container.env?.find((e) => e.name === "DS_UPDATE_GCS")?.value?.trim().replace(/^gs:\/\//, "").replace(/\/*$/, "/");
  if (!location) throw new Error("the server has no DS_UPDATE_GCS, so it offers no companion updates");
  const r = await fetch(`${address}/companion/update/latest.json`, { signal });
  if (!r.ok && r.status !== 404) throw new Error(`${r.url}: HTTP ${r.status}`); // 404: none published yet
  const published = r.ok ? (await r.json()).build : 0;
  if (published >= build) return `left alone, build ${published} is published already`;
  // The manifest goes last, so that it never names a file that is not there yet.
  await run("gcloud", ["storage", "cp", join(directory, "dittospace-companion.exe"), `gs://${location}${build}/dittospace-companion.exe`]);
  await run("gcloud", ["storage", "cp", join(directory, "latest.json"), `gs://${location}latest.json`]);
  return `build ${build}`;
}

async function companion([directory]) {
  const { version, build } = await steps.step("Check the release", 30, async () => readRelease(resolve(directory)));
  steps.say(`    commit ${version}, build ${build}`);
  const now = await steps.step("Check what is live", 120, ({ run }) => readService(run));
  state = "It is not certain that the companion was published. Run the same command again.";
  await steps.step("Publish the companion", 10 * 60, (s) => publishCompanion(s, now, resolve(directory)));
}

async function back() {
  const { service, live } = await steps.step("Check what is live", 120, ({ run }) => readService(run));
  const previous = live.labels[LABEL.previous], website = live.labels[LABEL.website];
  if (!previous) throw new Error(`${live.name} doesn't say what it replaced, so there is nothing to go back to`);
  state = `The switch from ${live.name} to ${previous} was cut off. Run the same command again.`;
  await steps.step(`Send the visitors to ${previous}`, 240, async (s) => {
    await switchTo(s.run, previous);
    await checkAnswers(service.status.url, s);
  });
  state = `The old server ${previous} is live, the website is still the new one.`;
  if (website) {
    await steps.step("Bring back the old website", 120, ({ run, signal }) =>
      hosting(run, signal, "POST", `releases?versionName=sites/${site}/versions/${website}`).then(() => {}));
  }
  steps.say(`Done: ${previous} is live again${website ? ", with its website" : ""}. A published companion stays published.`);
}

try {
  await { up, companion, back }[command](args);
} catch (e) {
  steps.fail(e, state);
}
