// Builds and tests the checked-out commit on Linux, and packs it for deploy.mjs. Needs JDK 21, Node.js 22, Docker and Chrome.
//   node deploy/build.mjs [--companion auto|yes|no]
// The package lands in build/deploy/package: a manifest and parts of at most 4 MB. The last line printed is the
// manifest's SHA-256, which deploy.mjs asks for.
//
// The companion is built when something in it changed since the published one (auto). That needs two values:
//   DS_LIVE_URL             address of the live site
//   DS_RELEASE_PUBLIC_KEY   public half of the key that signs companion releases, in hex
import { cpSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import { gunzipSync, gzipSync } from "node:zlib";
import { sha256, Steps } from "./common.mjs";

const PART_BYTES = 4_000_000;
const root = fileURLToPath(new URL("..", import.meta.url));
const out = join(root, "build", "deploy");
const website = join(root, "web/build/dist/js/productionExecutable");
const exe = join(root, "companion/build/bin/mingwX64/releaseExecutable/dittospace-companion.exe");
const { values: flags } = parseArgs({ options: { companion: { type: "string", default: "auto" } } });
const liveUrl = process.env.DS_LIVE_URL?.replace(/\/+$/, "");
const publicKey = process.env.DS_RELEASE_PUBLIC_KEY?.trim().toLowerCase();

rmSync(out, { recursive: true, force: true });
const steps = new Steps(join(out, "build.log"));
const gradle = (run, ...tasks) =>
  run(join(root, "gradlew"), ["--no-daemon", "--console=plain", "--init-script", "deploy/maven-mirror.init.gradle.kts", ...tasks], { cwd: root });

/** All files under `dir`, as paths with forward slashes. */
const filesIn = (dir) => readdirSync(dir, { recursive: true, withFileTypes: true }).filter((e) => e.isFile())
  .map((e) => `${e.parentPath}/${e.name}`.slice(dir.length).replace(/^\/+/, "")).sort();

/** Whether anything that is compiled into the companion changed since the published build. */
async function companionChanged(git, signal, commitTime) {
  if (!["auto", "yes", "no"].includes(flags.companion)) throw new Error("--companion is auto, yes or no");
  if (flags.companion === "no") return [false, "left out (--companion no)"];
  if (flags.companion === "auto" && !(liveUrl && publicKey)) return [false, "left out (DS_LIVE_URL or DS_RELEASE_PUBLIC_KEY is not set)"];
  if (!/^[0-9a-f]{128}$/.test(publicKey ?? "")) throw new Error("DS_RELEASE_PUBLIC_KEY is not a P-256 key in hex");
  if (flags.companion === "yes") return [true, "included (--companion yes)"];
  const r = await fetch(`${liveUrl}/companion/update/latest.json`, { signal });
  if (r.status === 404) return [true, "included, none is published yet"];
  if (!r.ok) throw new Error(`${r.url}: HTTP ${r.status}`);
  const { build } = await r.json();
  if (build >= commitTime) return [false, `left out, build ${build} is published already`];
  // The build number is the commit time, which stays the same when history is rewritten.
  const published = (await git("log", "--format=%ct %H")).split("\n").find((l) => l.startsWith(`${build} `))?.split(" ")[1];
  if (!published) return [true, `included, the commit of published build ${build} is unknown`];
  const changed = await git("diff", "--name-only", published, "HEAD", "--", "companion/src", "companion/build.gradle.kts", "gradle",
    "shared-core", "shared-ai", "server-core", "server-ai", "web-core", "web-ai", "web/src", "web/build.gradle.kts", ":!*Test/*");
  return changed ? [true, `included, changed since build ${build}`] : [false, `left out, unchanged since build ${build}`];
}

try {
  let commit, commitTime, history, withCompanion;
  await steps.step("Check the commit", 60, async ({ run, signal }) => {
    const git = async (...args) => (await run("git", args, { cwd: root })).trim();
    if (await git("status", "--porcelain")) throw new Error("commit or remove local changes first");
    if ((await git("rev-parse", "--is-shallow-repository")) === "true") throw new Error("this clone is shallow; fetch the whole history");
    if (!(await git("branch", "-r", "--contains", "HEAD"))) throw new Error("push this commit first");
    history = (await git("rev-list", "HEAD")).split("\n");
    commit = history[0];
    commitTime = Number(await git("log", "-1", "--format=%ct"));
    const [included, why] = await companionChanged(git, signal, commitTime);
    withCompanion = included;
    return `${commit.slice(0, 7)}; companion ${why}`;
  });

  await steps.step("Test, and build the server and the website", 30 * 60, ({ run }) => gradle(run,
    ":shared-core:linuxX64Test", ":shared-ai:linuxX64Test", ":server-core:linuxX64Test", ":server-ai:linuxX64Test",
    ":server-app:linkReleaseExecutableLinuxX64", ":web:jsBrowserDistribution").then(() => {}));

  await steps.step("Open every page and drag things in a browser", 6 * 60, ({ run }) => Promise.all([
    run(process.execPath, [join(root, "web/test/pages.mjs")], { cwd: root }),
    run(process.execPath, [join(root, "web/test/drag.mjs")], { cwd: root }),
    run(process.execPath, [join(root, "web/test/dialogs.mjs")], { cwd: root }),
  ]).then(() => {}));

  if (withCompanion) {
    await steps.step("Build the companion", 30 * 60, ({ run }) =>
      gradle(run, ":companion:linkReleaseExecutableMingwX64", `-PreleasePublicKey=${publicKey}`).then(() => {}));
  }

  const image = join(out, "image");
  await steps.step("Build the server image", 10 * 60, async ({ run }) => {
    // Same layout as the /out directories of the two builder stages in Dockerfile.kotlin, which these replace.
    const native = join(out, "native"), web = join(out, "web");
    mkdirSync(join(native, "out"), { recursive: true });
    cpSync(join(root, "server-app/build/bin/linuxX64/releaseExecutable/dittospace-server.kexe"), join(native, "out/dittospace-server"));
    cpSync(website, join(web, "out/web"), { recursive: true, filter: (f) => !f.endsWith(".map") && f !== join(website, "config.js") });
    for (const f of filesIn(join(web, "out/web")).filter((f) => f.endsWith(".js"))) {
      const full = join(web, "out/web", f);
      writeFileSync(`${full}.gz`, gzipSync(readFileSync(full), { level: 9 }));
    }
    await run("docker", ["buildx", "build", "--progress", "plain", "--platform", "linux/amd64", "--provenance=false",
      "--network", "host", "--allow", "network.host", "-f", "Dockerfile.kotlin", "--target", "runtime", "--build-context", `native-builder=${native}`, "--build-context", `web-builder=${web}`,
      "--output", `type=oci,tar=false,dest=${image}`, "."], { cwd: root });
  });

  const manifestSha = await steps.step("Pack", 5 * 60, async () => {
    const digest = JSON.parse(readFileSync(join(image, "index.json"), "utf8")).manifests[0].digest;
    const sources = [
      ...filesIn(join(image, "blobs/sha256")).map((f) => [`image/${f}`, join(image, "blobs/sha256", f)]),
      ...filesIn(website).filter((f) => !f.endsWith(".map")).map((f) => [`website/${f}`, join(website, f)]),
      ...(withCompanion ? [["companion/dittospace-companion.exe", exe]] : []),
    ];
    const contents = sources.map(([, source]) => readFileSync(source));
    const packed = gzipSync(Buffer.concat(contents));
    if (!gunzipSync(packed).equals(Buffer.concat(contents))) throw new Error("the package does not unpack to what went in");
    const parts = [];
    mkdirSync(join(out, "package"));
    for (let at = 0; at < packed.length; at += PART_BYTES) {
      const part = packed.subarray(at, at + PART_BYTES);
      writeFileSync(join(out, "package", `part${String(parts.length).padStart(2, "0")}.bin`), part);
      parts.push(sha256(part));
    }
    const manifest = JSON.stringify({
      commit, history, image: digest, parts, ...(withCompanion ? { companion: { build: commitTime, publicKey } } : {}),
      files: sources.map(([path], i) => ({ path, size: contents[i].length, sha256: sha256(contents[i]) })),
    });
    writeFileSync(join(out, "package", "manifest.json"), manifest);
    return sha256(manifest);
  });
  steps.say(`Package of ${commit.slice(0, 7)}: ${join(out, "package")}\n${manifestSha}`);
} catch (e) {
  steps.fail(e, "Nothing was deployed.");
}
