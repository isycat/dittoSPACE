// What build.mjs, deploy.mjs and web/deploy/hosting.mjs share: settings, and steps that report progress and cannot hang.
import { spawn, spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

const windows = process.platform === "win32";
const HEARTBEAT_MS = 20_000;

export const sha256 = (bytes) => createHash("sha256").update(bytes).digest("hex");

/** Reads deploy.yaml, which is outside the repository (deploy.example.yaml shows the keys). */
export function loadSettings(file) {
  const path = file ?? process.env.DS_DEPLOY_FILE ?? join(homedir(), ".dittospace", "deploy.yaml");
  const values = Object.fromEntries(readFileSync(path, "utf8").split(/\r?\n/)
    .map((l) => l.match(/^(\w+):\s*"?([^"#]*?)"?\s*(?:#.*)?$/)).filter(Boolean).map((m) => [m[1], m[2]]));
  const need = (key) => {
    if (!values[key]) throw new Error(`${key} is not set in ${path}`);
    return values[key];
  };
  return { path, values, need };
}

/**
 * The address people use (`main_url`), when programs keep another (`public_url`). Null when there is just one.
 * `hosts` are the old ones: `public_url`, and those of the Hosting site itself.
 */
export function mainAddress({ values, need, path }) {
  const url = (values.main_url ?? "").replace(/\/+$/, "");
  if (!url) return null;
  if (!/^https:\/\/[a-z0-9-]+(\.[a-z0-9-]+)+(\/space)?$/.test(url)) throw new Error(`main_url in ${path} must look like https://example.com or https://example.com/space`);
  const programs = need("public_url").replace(/\/+$/, "");
  if (url === programs) return null;
  const site = values.hosting_site;
  const hosts = [programs, values.web_url, ...(site ? [`https://${site}.web.app`, `https://${site}.firebaseapp.com`] : [])]
    .filter((u) => u && URL.canParse(u)).map((u) => new URL(u).host);
  return { url, programs, hosts: [...new Set(hosts)].filter((h) => h !== new URL(url).host) };
}

/** In GitHub Actions, replaces these values with *** in the job's log, which anyone can read in a public repository. */
export function hideInLog(...values) {
  if (process.env.GITHUB_ACTIONS !== "true") return;
  for (const v of new Set(values)) if (v?.length > 3) console.log(`::add-mask::${v}`);
}

/**
 * Runs named steps. Each prints a line when it starts and ends, and a sign of life in between. A step that runs over
 * its limit is stopped with everything it started. Output of other programs goes to the log only.
 */
export class Steps {
  #count = 0;
  #kills = new Set();
  #lastLine = "";

  constructor(logFile) {
    this.logFile = logFile;
    mkdirSync(dirname(logFile), { recursive: true });
    writeFileSync(logFile, "");
    // Programs run in groups of their own, so stopping the script has to stop them too.
    for (const s of ["SIGINT", "SIGTERM"]) process.on(s, () => { this.#kills.forEach((kill) => kill()); process.exit(130); });
  }

  say(text) {
    console.log(text);
    this.log(text + "\n");
  }

  log(text) {
    appendFileSync(this.logFile, text);
    this.#lastLine = String(text).split(/\r?\n/).map((l) => l.trim()).filter(Boolean).at(-1) ?? this.#lastLine;
  }

  /** `work` gets { signal, progress(text), run(program, args, options) } and may return a short result to print. */
  async step(name, limitSeconds, work) {
    const start = Date.now();
    const seconds = () => Math.round((Date.now() - start) / 1000);
    this.say(`[${++this.#count}] ${name}`);
    this.#lastLine = "";
    let progress = null;
    const heartbeat = setInterval(() => console.log(`    ${seconds()} s  ${(progress ?? this.#lastLine).slice(0, 100)}`), HEARTBEAT_MS);
    const stop = new AbortController();
    let timer;
    const late = new Promise((_, reject) => {
      timer = setTimeout(() => {
        reject(new Error(`stopped: not finished after ${limitSeconds} s`));
        stop.abort();
      }, limitSeconds * 1000);
    });
    try {
      const working = work({
        signal: stop.signal,
        progress: (text) => { progress = text; },
        run: (program, args, options) => this.#run(program, args, stop.signal, options),
      });
      working.catch(() => {}); // after a timeout nobody waits for it any more
      const result = await Promise.race([working, late]);
      this.say(`    ok, ${seconds()} s${typeof result === "string" ? `: ${result}` : ""}`);
      return result;
    } catch (e) {
      throw Object.assign(e, { message: `${name}: ${e.message}` });
    } finally {
      clearInterval(heartbeat);
      clearTimeout(timer);
    }
  }

  /**
   * Runs a program with no window and no input to wait for, and returns its stdout. `secret` keeps stdout out of the
   * log; `input` is written to stdin.
   */
  #run(program, args, signal, { cwd, env, input, secret = false } = {}) {
    return new Promise((resolve, reject) => {
      const options = {
        cwd, windowsHide: true, detached: !windows, stdio: [input === undefined ? "ignore" : "pipe", "pipe", "pipe"],
        env: { ...process.env, CLOUDSDK_CORE_DISABLE_PROMPTS: "1", GIT_TERMINAL_PROMPT: "0", ...env },
      };
      // On Windows gcloud is a .cmd file, which only a shell can start.
      const child = windows && program === "gcloud"
        ? spawn([program, ...args.map((a) => `"${a}"`)].join(" "), { ...options, shell: true })
        : spawn(program, args, options);
      const kill = () => {
        if (!child.pid) return;
        if (windows) spawnSync("taskkill", ["/pid", String(child.pid), "/T", "/F"], { windowsHide: true });
        else try { process.kill(-child.pid, "SIGKILL"); } catch { /* already gone */ }
      };
      if (signal.aborted) kill();
      signal.addEventListener("abort", kill, { once: true });
      this.#kills.add(kill);
      const out = [];
      child.stdout.on("data", (d) => { out.push(d); if (!secret) this.log(d); });
      child.stderr.on("data", (d) => this.log(d));
      if (input !== undefined) child.stdin.on("error", () => {}).end(input);
      child.on("error", (e) => reject(new Error(`cannot start ${program}: ${e.message}`)));
      child.on("close", (code) => {
        signal.removeEventListener("abort", kill);
        this.#kills.delete(kill);
        if (code === 0) resolve(Buffer.concat(out).toString("utf8"));
        else reject(new Error(`${program} ${args[0] ?? ""} ended with exit code ${code}`));
      });
    });
  }

  /** Prints why the run stopped, with the end of the log, and sets the exit code. */
  fail(error, state) {
    const tail = readFileSync(this.logFile, "utf8").trimEnd().split(/\r?\n/).slice(-15);
    this.log(`${error.stack}\n`);
    console.error([`FAILED: ${error.message}`, ...(state ? [state] : []), "Last lines of the log:", ...tail.map((l) => `  ${l.slice(0, 300)}`),
      `Whole log: ${this.logFile}`].join("\n"));
    process.exitCode = 1;
  }
}
