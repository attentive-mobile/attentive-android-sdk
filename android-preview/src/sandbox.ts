import { Sandbox } from "@vercel/sandbox";

export const GITHUB_REPO = "attentive-mobile/attentive-android-sdk";
export const ANDROID_IMAGE = "vercel-labs/sandbox/android:latest";
export const ANDROID_PORT = 8080;
export const EMBED_PROXY_PORT = 8081;
export const APP_PACKAGE = "com.attentive.bonni";
export const APP_ACTIVITY = "com.attentive.bonni/.MainActivity";
export const SANDBOX_PREFIX = "bonni-";

const APK_PATH = "/tmp/bonni/bonni-debug.apk";
const META_PATH = "/tmp/bonni/meta.json";
const EMBED_PROXY_DIR = "/tmp/bonni";
const EMBED_PROXY_SCRIPT = `${EMBED_PROXY_DIR}/embed-proxy.mjs`;
const EMBED_PROXY_CFG = `${EMBED_PROXY_DIR}/embed-proxy.json`;
const EMBED_PROXY_PID = `${EMBED_PROXY_DIR}/embed-proxy.pid`;
const EMBED_PROXY_LOG = `${EMBED_PROXY_DIR}/embed-proxy.log`;
const DEFAULT_FRAME_ANCESTORS = ["'self'", "https://bonni-preview.vercel.app"];
const SANDBOX_TIMEOUT_MS = 15 * 60 * 1000;
const SNAPSHOT_TTL_MS = 7 * 24 * 60 * 60 * 1000;

export interface BuildMeta {
  sandboxName: string;
  sha: string;
  branch?: string;
  pr?: string;
  actor?: string;
  runId?: string;
  commitTitle?: string;
  artifactId?: string;
  builtAt: string;
}

export interface ProvisionInput {
  sha: string;
  branch?: string;
  pr?: string;
  actor?: string;
  runId?: string;
  commitTitle?: string;
  artifactId: string;
  artifactToken: string;
}

export interface ProvisionResult {
  sandboxName: string;
  sha: string;
  status: string;
  bootSeconds: number | null;
  appPid: string | null;
  expiresAt: string | null;
  meta: BuildMeta;
}

export interface SessionStartResult {
  sandboxName: string;
  status: string;
  liveUrl: string;
  embedUrl: string;
  bootSeconds: number | null;
  appPid: string | null;
  expiresAt: string | null;
  meta: BuildMeta;
}

export interface BuildSummary {
  sandboxName: string;
  status: string;
  createdAt: string;
  updatedAt: string;
  expiresAt: string | null;
  tags: Record<string, string>;
}

export function sandboxNameForSha(sha: string): string {
  return `${SANDBOX_PREFIX}${sha.toLowerCase().slice(0, 12)}`;
}

export function isValidSandboxName(name: string): boolean {
  return /^bonni-[a-z0-9][a-z0-9-]{2,40}$/.test(name);
}

export function isValidSha(sha: string): boolean {
  return /^[0-9a-fA-F]{7,40}$/.test(sha);
}

function sanitizeTag(value: string | undefined): string | undefined {
  if (!value) return undefined;
  const cleaned = value.trim().slice(0, 100);
  return cleaned.length > 0 ? cleaned : undefined;
}

function buildTags(input: {
  sha: string;
  branch?: string;
  pr?: string;
  actor?: string;
  runId?: string;
}): Record<string, string> {
  const entries: Array<[string, string | undefined]> = [
    ["sha", sanitizeTag(input.sha)],
    ["branch", sanitizeTag(input.branch)],
    ["pr", sanitizeTag(input.pr)],
    ["actor", sanitizeTag(input.actor)],
    ["runId", sanitizeTag(input.runId)],
  ];
  const tags: Record<string, string> = {};
  for (const [k, v] of entries) {
    if (v) tags[k] = v;
  }
  return tags;
}

function parseAndroidUp(output: string): {
  liveUrl: string | null;
  bootSeconds: number | null;
} {
  const urlMatch = output.match(/^LIVE_URL=(\S+)/m);
  const bootMatch = output.match(/^BOOT_SECONDS=(\d+)/m);
  return {
    liveUrl: urlMatch?.[1] ?? null,
    bootSeconds: bootMatch ? Number(bootMatch[1]) : null,
  };
}

async function resolveGithubArtifactUrl(
  artifactId: string,
  token: string,
): Promise<string> {
  if (!/^\d+$/.test(artifactId)) {
    throw new Error("Invalid artifactId");
  }
  const apiUrl = `https://api.github.com/repos/${GITHUB_REPO}/actions/artifacts/${artifactId}/zip`;
  const res = await fetch(apiUrl, {
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "User-Agent": "bonni-preview",
    },
    redirect: "manual",
  });

  if (res.status !== 302 && res.status !== 301) {
    const body = await res.text().catch(() => "");
    throw new Error(
      `GitHub artifact lookup failed (${res.status}): ${body.slice(0, 300)}`,
    );
  }

  const location = res.headers.get("location");
  if (!location) {
    throw new Error("GitHub artifact redirect missing Location header");
  }

  const parsed = new URL(location);
  if (parsed.protocol !== "https:") {
    throw new Error("Refusing non-HTTPS artifact redirect URL");
  }
  return parsed.toString();
}

async function runChecked(
  sandbox: Sandbox,
  cmd: string,
  args: string[],
  env?: Record<string, string>,
): Promise<string> {
  const result = await sandbox.runCommand({ cmd, args, env });
  const stdout = await result.stdout();
  if (result.exitCode !== 0) {
    const stderr = await result.stderr();
    throw new Error(
      `${cmd} ${args.join(" ")} failed (exit ${result.exitCode}): ${(stderr || stdout).slice(-1000)}`,
    );
  }
  return stdout;
}

async function bootAndroid(
  sandbox: Sandbox,
  options?: { reset?: boolean },
): Promise<{ liveUrl: string; bootSeconds: number | null }> {
  const domain = sandbox.domain(ANDROID_PORT);
  const baseArgs = options?.reset
    ? ["--wait", "--reset", "--url", domain]
    : ["--wait", "--url", domain];

  let result = await sandbox.runCommand({ cmd: "android-up", args: baseArgs });
  if (result.exitCode !== 0 && !options?.reset) {
    result = await sandbox.runCommand({
      cmd: "android-up",
      args: ["--wait", "--restart", "--url", domain],
    });
  }

  const stdout = await result.stdout();
  if (result.exitCode !== 0) {
    const stderr = await result.stderr();
    throw new Error(
      `android-up failed (exit ${result.exitCode}): ${(stderr || stdout).slice(-1200)}`,
    );
  }

  const parsed = parseAndroidUp(stdout);
  if (!parsed.liveUrl) {
    throw new Error(`android-up did not return LIVE_URL:\n${stdout.slice(-600)}`);
  }
  return { liveUrl: parsed.liveUrl, bootSeconds: parsed.bootSeconds };
}

async function installApk(sandbox: Sandbox): Promise<void> {
  const withGrant = await sandbox.runCommand({
    cmd: "adb",
    args: ["install", "-r", "-g", APK_PATH],
  });
  if (withGrant.exitCode === 0) return;

  const grantErr = (await withGrant.stderr()) + (await withGrant.stdout());
  if (/INSTALL_FAILED_UPDATE_INCOMPATIBLE|SIGNATURES/i.test(grantErr)) {
    await sandbox.runCommand({ cmd: "adb", args: ["uninstall", APP_PACKAGE] });
    const cleanGrant = await sandbox.runCommand({
      cmd: "adb",
      args: ["install", "-g", APK_PATH],
    });
    if (cleanGrant.exitCode === 0) return;
    await runChecked(sandbox, "adb", ["install", APK_PATH]);
    return;
  }

  const plainReplace = await sandbox.runCommand({
    cmd: "adb",
    args: ["install", "-r", APK_PATH],
  });
  if (plainReplace.exitCode === 0) return;

  await sandbox.runCommand({ cmd: "adb", args: ["uninstall", APP_PACKAGE] });
  await runChecked(sandbox, "adb", ["install", APK_PATH]);
}

async function launchBonni(
  sandbox: Sandbox,
  forceRestart = false,
): Promise<string | null> {
  if (forceRestart) {
    await sandbox.runCommand({
      cmd: "adb",
      args: ["shell", "am", "force-stop", APP_PACKAGE],
    });
  }
  await runChecked(sandbox, "adb", [
    "shell",
    "am",
    "start",
    "-W",
    "-n",
    APP_ACTIVITY,
  ]);
  const pidRes = await sandbox.runCommand({
    cmd: "adb",
    args: ["shell", "pidof", APP_PACKAGE],
  });
  const pid = (await pidRes.stdout()).trim();
  return pid.length > 0 ? pid : null;
}

async function readMeta(sandbox: Sandbox): Promise<BuildMeta> {
  const tags = sandbox.tags ?? {};
  const fallback: BuildMeta = {
    sandboxName: sandbox.name,
    sha: tags.sha ?? sandbox.name.replace(SANDBOX_PREFIX, ""),
    branch: tags.branch,
    pr: tags.pr,
    actor: tags.actor,
    runId: tags.runId,
    builtAt: sandbox.createdAt.toISOString(),
  };

  try {
    const raw = await sandbox.fs.readFile(META_PATH, "utf8");
    const parsed = JSON.parse(raw) as Partial<BuildMeta>;
    return { ...fallback, ...parsed, sandboxName: sandbox.name };
  } catch {
    return fallback;
  }
}

const EMBED_PROXY_SOURCE = `import fs from "node:fs";
import http from "node:http";
import net from "node:net";

const cfg = JSON.parse(fs.readFileSync(${JSON.stringify(EMBED_PROXY_CFG)}, "utf8"));
const UPSTREAM_PORT = Number(cfg.upstreamPort || 8080);
const LISTEN_PORT = Number(cfg.listenPort || 8081);
const PUBLIC_ORIGIN = cfg.publicOrigin;
const PUBLIC_HOST = new URL(PUBLIC_ORIGIN).host;
const FRAME_ANCESTORS = cfg.frameAncestors;

const server = http.createServer((req, res) => {
  const headers = { ...req.headers, host: PUBLIC_HOST };
  if (headers.origin) headers.origin = PUBLIC_ORIGIN;
  if (headers.referer) {
    try {
      const ref = new URL(headers.referer);
      headers.referer = PUBLIC_ORIGIN + ref.pathname + ref.search;
    } catch {
      delete headers.referer;
    }
  }

  const upReq = http.request(
    {
      host: "127.0.0.1",
      port: UPSTREAM_PORT,
      method: req.method,
      path: req.url,
      headers,
    },
    (upRes) => {
      const outHeaders = { ...upRes.headers };
      delete outHeaders["x-frame-options"];
      outHeaders["content-security-policy"] = "frame-ancestors " + FRAME_ANCESTORS;
      res.writeHead(upRes.statusCode || 502, outHeaders);
      upRes.pipe(res);
    },
  );

  req.on("aborted", () => upReq.destroy());
  upReq.on("error", () => {
    if (!res.headersSent) {
      res.writeHead(502, { "content-type": "text/plain" });
    }
    res.end("Upstream viewer unavailable");
  });

  req.pipe(upReq);
});

server.on("upgrade", (req, socket, head) => {
  const upstream = net.connect(UPSTREAM_PORT, "127.0.0.1", () => {
    const lines = [req.method + " " + req.url + " HTTP/1.1"];
    let hasOrigin = false;
    let hasHost = false;
    for (let i = 0; i < req.rawHeaders.length; i += 2) {
      const k = req.rawHeaders[i];
      const v = req.rawHeaders[i + 1];
      const lower = k.toLowerCase();
      if (lower === "host") {
        lines.push("Host: " + PUBLIC_HOST);
        hasHost = true;
      } else if (lower === "origin") {
        lines.push("Origin: " + PUBLIC_ORIGIN);
        hasOrigin = true;
      } else {
        lines.push(k + ": " + v);
      }
    }
    if (!hasHost) lines.push("Host: " + PUBLIC_HOST);
    if (!hasOrigin) lines.push("Origin: " + PUBLIC_ORIGIN);
    upstream.write(lines.join("\\r\\n") + "\\r\\n\\r\\n");
    if (head && head.length > 0) upstream.write(head);
    upstream.pipe(socket);
    socket.pipe(upstream);
  });

  const cleanup = () => {
    if (!upstream.destroyed) upstream.destroy();
    if (!socket.destroyed) socket.destroy();
  };
  upstream.on("error", cleanup);
  socket.on("error", cleanup);
  upstream.on("close", cleanup);
  socket.on("close", cleanup);
});

server.listen(LISTEN_PORT, "0.0.0.0");
`;

function sanitizeFrameOrigin(origin: string | undefined): string | null {
  if (!origin) return null;
  try {
    const parsed = new URL(origin);
    if (
      parsed.protocol === "https:" ||
      (parsed.protocol === "http:" &&
        (parsed.hostname === "localhost" || parsed.hostname === "127.0.0.1"))
    ) {
      return parsed.origin;
    }
  } catch {
    return null;
  }
  return null;
}

async function ensureEmbedProxy(
  sandbox: Sandbox,
  liveUrl: string,
  frameOrigin?: string,
): Promise<string> {
  let embedOrigin: string;
  try {
    embedOrigin = sandbox.domain(EMBED_PROXY_PORT);
  } catch {
    await sandbox.update({ ports: [ANDROID_PORT, EMBED_PROXY_PORT] });
    embedOrigin = sandbox.domain(EMBED_PROXY_PORT);
  }

  const parsedLive = new URL(liveUrl);
  const publicOrigin = parsedLive.origin;

  const ancestorSet = new Set<string>(DEFAULT_FRAME_ANCESTORS);
  const safeOrigin = sanitizeFrameOrigin(frameOrigin);
  if (safeOrigin) ancestorSet.add(safeOrigin);

  try {
    const existingRaw = await sandbox.fs.readFile(EMBED_PROXY_CFG, "utf8");
    const existing = JSON.parse(existingRaw) as {
      publicOrigin?: string;
      frameAncestors?: string;
    };
    if (existing.publicOrigin === publicOrigin && existing.frameAncestors) {
      for (const token of existing.frameAncestors.split(/\s+/)) {
        if (token) ancestorSet.add(token);
      }
    }
  } catch {
    // No existing proxy config yet.
  }

  const desiredCfg = JSON.stringify({
    version: 1,
    upstreamPort: ANDROID_PORT,
    listenPort: EMBED_PROXY_PORT,
    publicOrigin,
    frameAncestors: Array.from(ancestorSet).join(" "),
  });

  await runChecked(sandbox, "mkdir", ["-p", EMBED_PROXY_DIR]);
  await sandbox.fs.writeFile(EMBED_PROXY_SCRIPT, EMBED_PROXY_SOURCE);

  await runChecked(
    sandbox,
    "bash",
    [
      "-lc",
      [
        "set -euo pipefail",
        `NEED_RESTART=1`,
        `if [ -f "${EMBED_PROXY_PID}" ] && [ -f "${EMBED_PROXY_CFG}" ]; then`,
        `  OLD_PID=$(cat "${EMBED_PROXY_PID}" 2>/dev/null || true)`,
        `  OLD_CFG=$(cat "${EMBED_PROXY_CFG}" 2>/dev/null || true)`,
        `  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null && [ "$OLD_CFG" = "$DESIRED_CFG" ] && curl -fsS -m 2 "http://127.0.0.1:${EMBED_PROXY_PORT}/" >/dev/null 2>&1; then`,
        `    NEED_RESTART=0`,
        `  fi`,
        `fi`,
        `if [ "$NEED_RESTART" = "1" ]; then`,
        `  if [ -f "${EMBED_PROXY_PID}" ]; then`,
        `    OLD_PID=$(cat "${EMBED_PROXY_PID}" 2>/dev/null || true)`,
        `    if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then`,
        `      kill "$OLD_PID" 2>/dev/null || true`,
        `      for _ in $(seq 1 20); do kill -0 "$OLD_PID" 2>/dev/null || break; sleep 0.05; done`,
        `      kill -9 "$OLD_PID" 2>/dev/null || true`,
        `    fi`,
        `  fi`,
        `  printf '%s' "$DESIRED_CFG" > "${EMBED_PROXY_CFG}"`,
        `  setsid node "${EMBED_PROXY_SCRIPT}" >"${EMBED_PROXY_LOG}" 2>&1 </dev/null &`,
        `  echo $! > "${EMBED_PROXY_PID}"`,
        `  for _ in $(seq 1 30); do`,
        `    if curl -fsS -m 1 "http://127.0.0.1:${EMBED_PROXY_PORT}/" >/dev/null 2>&1; then`,
        `      exit 0`,
        `    fi`,
        `    sleep 0.1`,
        `  done`,
        `  cat "${EMBED_PROXY_LOG}" >&2 || true`,
        `  exit 1`,
        `fi`,
      ].join("\n"),
    ],
    { DESIRED_CFG: desiredCfg },
  );

  const embedUrl = new URL(embedOrigin);
  embedUrl.pathname = parsedLive.pathname;
  embedUrl.search = parsedLive.search;
  embedUrl.hash = parsedLive.hash;
  return embedUrl.toString();
}

export async function provisionBuild(
  input: ProvisionInput,
): Promise<ProvisionResult> {
  if (!isValidSha(input.sha)) {
    throw new Error("Invalid commit SHA");
  }

  // Validate and resolve the artifact download URL before allocating an 8-vCPU sandbox.
  const signedUrl = await resolveGithubArtifactUrl(
    input.artifactId,
    input.artifactToken,
  );

  const sandboxName = sandboxNameForSha(input.sha);
  const tags = buildTags(input);

  const sandbox = await Sandbox.getOrCreate({
    name: sandboxName,
    image: ANDROID_IMAGE,
    ports: [ANDROID_PORT, EMBED_PROXY_PORT],
    resources: { vcpus: 8 },
    region: "iad1",
    timeout: SANDBOX_TIMEOUT_MS,
    persistent: true,
    snapshotExpiration: SNAPSHOT_TTL_MS,
    keepLastSnapshots: {
      count: 1,
      expiration: SNAPSHOT_TTL_MS,
      deleteEvicted: true,
    },
    tags,
    resume: true,
  });

  const meta: BuildMeta = {
    sandboxName,
    sha: input.sha,
    branch: input.branch,
    pr: input.pr,
    actor: input.actor,
    runId: input.runId,
    commitTitle: input.commitTitle?.slice(0, 200),
    artifactId: input.artifactId,
    builtAt: new Date().toISOString(),
  };

  // Serialize APK download, extraction, metadata write, boot, and install per sandbox
  // so concurrent builds for the same SHA (e.g. push + PR) never collide on temp files.
  const domain = sandbox.domain(ANDROID_PORT);
  const out = await runChecked(
    sandbox,
    "bash",
    [
      "-lc",
      [
        "set -euo pipefail",
        "mkdir -p /tmp/bonni",
        "exec 9>/tmp/bonni/provision.lock",
        "flock 9",
        "STAGE=$(mktemp -d /tmp/bonni/stage.XXXXXX)",
        'trap "rm -rf \"$STAGE\"" EXIT',
        'curl -fsSL "$ARTIFACT_URL" -o "$STAGE/artifact.zip"',
        `python3 -c '
import glob, os, shutil, sys, zipfile
stage = sys.argv[1]
with zipfile.ZipFile(os.path.join(stage, "artifact.zip")) as zf:
    zf.extractall(stage)
apks = sorted(glob.glob(os.path.join(stage, "**", "*.apk"), recursive=True))
if not apks:
    raise SystemExit("No .apk found in artifact archive")
shutil.move(apks[0], "${APK_PATH}.tmp")
os.replace("${APK_PATH}.tmp", "${APK_PATH}")
' "$STAGE"`,
        `test -s "${APK_PATH}"`,
        `printf '%s' "$META_JSON" > "${META_PATH}.tmp" && mv -f "${META_PATH}.tmp" "${META_PATH}"`,
        'if ! OUT=$(android-up --wait --url "$SANDBOX_DOMAIN" 2>&1); then OUT=$(android-up --wait --restart --url "$SANDBOX_DOMAIN"); fi',
        `if ! adb install -r -g "${APK_PATH}" >/dev/null 2>&1; then`,
        `  adb uninstall "${APP_PACKAGE}" >/dev/null 2>&1 || true`,
        `  adb install -g "${APK_PATH}" >/dev/null 2>&1 || adb install "${APK_PATH}"`,
        "fi",
        `adb shell am force-stop "${APP_PACKAGE}" || true`,
        `adb shell am start -W -n "${APP_ACTIVITY}" >/dev/null`,
        `PID=$(adb shell pidof "${APP_PACKAGE}" | tr -d '\\r\\n' || true)`,
        'printf "%s\\nAPP_PID=%s\\n" "$OUT" "$PID"',
      ].join("\n"),
    ],
    {
      ARTIFACT_URL: signedUrl,
      META_JSON: JSON.stringify(meta, null, 2),
      SANDBOX_DOMAIN: domain,
    },
  );

  const parsed = parseAndroidUp(out);
  const pidMatch = out.match(/^APP_PID=(\S+)/m);
  const appPid = pidMatch?.[1] ?? null;

  return {
    sandboxName,
    sha: input.sha,
    status: sandbox.status,
    bootSeconds: parsed.bootSeconds,
    appPid,
    expiresAt: sandbox.expiresAt?.toISOString() ?? null,
    meta,
  };
}

export async function startSession(
  name: string,
  options?: { reset?: boolean; frameOrigin?: string },
): Promise<SessionStartResult> {
  if (!isValidSandboxName(name)) {
    throw new Error("Invalid sandbox name");
  }

  const sandbox = await Sandbox.get({ name, resume: true });
  const { liveUrl, bootSeconds } = await bootAndroid(sandbox, options);
  const embedUrl = await ensureEmbedProxy(
    sandbox,
    liveUrl,
    options?.frameOrigin,
  );

  if (options?.reset) {
    await installApk(sandbox);
  }

  const pidCheck = await sandbox.runCommand({
    cmd: "adb",
    args: ["shell", "pidof", APP_PACKAGE],
  });
  let appPid = (await pidCheck.stdout()).trim() || null;
  if (!appPid || options?.reset) {
    appPid = await launchBonni(sandbox, Boolean(options?.reset));
  }

  const meta = await readMeta(sandbox);

  return {
    sandboxName: sandbox.name,
    status: sandbox.status,
    liveUrl,
    embedUrl,
    bootSeconds,
    appPid,
    expiresAt: sandbox.expiresAt?.toISOString() ?? null,
    meta,
  };
}

export async function getBuildInfo(name: string): Promise<BuildSummary> {
  if (!isValidSandboxName(name)) {
    throw new Error("Invalid sandbox name");
  }
  const sandbox = await Sandbox.get({ name, resume: false });
  return {
    sandboxName: sandbox.name,
    status: sandbox.status,
    createdAt: sandbox.createdAt.toISOString(),
    updatedAt: sandbox.updatedAt.toISOString(),
    expiresAt: sandbox.expiresAt?.toISOString() ?? null,
    tags: sandbox.tags ?? {},
  };
}

export async function stopSession(name: string): Promise<{ status: string }> {
  if (!isValidSandboxName(name)) {
    throw new Error("Invalid sandbox name");
  }
  const sandbox = await Sandbox.get({ name, resume: false });
  if (sandbox.status === "running" || sandbox.status === "pending") {
    await sandbox.stop();
  }
  return { status: sandbox.status };
}

export async function relaunchApp(
  name: string,
  deepLink?: string,
): Promise<{ appPid: string | null }> {
  if (!isValidSandboxName(name)) {
    throw new Error("Invalid sandbox name");
  }
  const sandbox = await Sandbox.get({ name, resume: false });
  if (sandbox.status !== "running") {
    throw new Error("Sandbox is not running");
  }

  if (deepLink) {
    const trimmed = deepLink.trim();
    let parsed: URL;
    try {
      parsed = new URL(trimmed);
    } catch {
      throw new Error("Invalid deep link URL");
    }
    if (
      parsed.protocol !== "bonni:" &&
      parsed.protocol !== "http:" &&
      parsed.protocol !== "https:"
    ) {
      throw new Error("Deep link must start with bonni://, http://, or https://");
    }
    if (/[\r\n\0]/.test(trimmed)) {
      throw new Error("Deep link contains invalid control characters");
    }
    const quotedUri = `'${trimmed.replaceAll("'", "'\\''")}'`;
    await runChecked(sandbox, "adb", [
      "shell",
      `am start -W -a android.intent.action.VIEW -d ${quotedUri}`,
    ]);
    const pidRes = await sandbox.runCommand({
      cmd: "adb",
      args: ["shell", "pidof", APP_PACKAGE],
    });
    return { appPid: (await pidRes.stdout()).trim() || null };
  }

  const appPid = await launchBonni(sandbox, true);
  return { appPid };
}

export async function getLogs(
  name: string,
  filter: "attentive" | "errors" | "all",
  lines = 250,
): Promise<{ status: string; lines: string[] }> {
  if (!isValidSandboxName(name)) {
    throw new Error("Invalid sandbox name");
  }
  const sandbox = await Sandbox.get({ name, resume: false });
  if (sandbox.status !== "running") {
    return { status: sandbox.status, lines: [] };
  }

  const clampedLines = Math.max(20, Math.min(1000, lines));
  const raw = await runChecked(sandbox, "adb", [
    "logcat",
    "-d",
    "-v",
    "time",
    "-t",
    String(clampedLines),
  ]);

  let out = raw.split(/\r?\n/).filter((line) => line.length > 0);
  if (filter === "attentive") {
    out = out.filter((line) =>
      /attentive|bonni|com\.attentive|okhttp|AndroidRuntime|FATAL/i.test(line),
    );
  } else if (filter === "errors") {
    out = out.filter((line) =>
      /\s[EF]\/|AndroidRuntime|FATAL|Exception/i.test(line),
    );
  }

  return { status: sandbox.status, lines: out };
}

export async function getScreenshot(name: string): Promise<Buffer> {
  if (!isValidSandboxName(name)) {
    throw new Error("Invalid sandbox name");
  }
  const sandbox = await Sandbox.get({ name, resume: false });
  if (sandbox.status !== "running") {
    throw new Error("Sandbox is not running");
  }
  await runChecked(sandbox, "bash", [
    "-lc",
    "adb shell screencap -p /data/local/tmp/preview.png && adb pull /data/local/tmp/preview.png /tmp/preview.png >/dev/null",
  ]);
  return sandbox.fs.readFile("/tmp/preview.png");
}

export async function listBuilds(): Promise<BuildSummary[]> {
  const result = await Sandbox.list({
    sortBy: "createdAt",
    sortOrder: "desc",
    limit: 30,
  });

  return result.sandboxes
    .filter((sbx) => sbx.name.startsWith(SANDBOX_PREFIX))
    .map((sbx) => ({
      sandboxName: sbx.name,
      status: sbx.status,
      createdAt: new Date(sbx.createdAt).toISOString(),
      updatedAt: new Date(sbx.updatedAt).toISOString(),
      expiresAt: sbx.expiresAt ? new Date(sbx.expiresAt).toISOString() : null,
      tags: sbx.tags ?? {},
    }))
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt));
}
