import { Hono } from "hono";
import {
  createGitHubDeployment,
  setGitHubDeploymentStatus,
  workflowRunUrl,
} from "./github.js";
import {
  getBuildInfo,
  getLogs,
  getScreenshot,
  isValidSandboxName,
  isValidSha,
  listBuilds,
  provisionBuild,
  relaunchApp,
  startSession,
  stopSession,
} from "./sandbox.js";
import { renderBuildPage, renderIndexPage } from "./ui.js";

const app = new Hono();

app.use("/api/*", async (c, next) => {
  await next();
  c.header("Cache-Control", "no-store");
});

app.get("/api/health", (c) => c.json({ ok: true }));

app.get("/", async (c) => {
  const builds = await listBuilds();
  return c.html(renderIndexPage(builds));
});

app.get("/builds/:name", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.text("Invalid sandbox name", 400);
  }

  let initialStatus = "stopped";
  let tags: Record<string, string> = {};
  try {
    const info = await getBuildInfo(name);
    initialStatus = info.status;
    tags = info.tags;
  } catch {
    return c.text(`Sandbox "${name}" not found or expired.`, 404);
  }

  const querySha = c.req.query("sha");
  const queryPr = c.req.query("pr");
  const queryRunId = c.req.query("runId");

  return c.html(
    renderBuildPage({
      sandboxName: name,
      sha: tags.sha ?? (querySha && isValidSha(querySha) ? querySha : undefined),
      branch: tags.branch ?? c.req.query("branch"),
      pr: tags.pr ?? (queryPr && /^\d+$/.test(queryPr) ? queryPr : undefined),
      runId:
        tags.runId ??
        (queryRunId && /^\d+$/.test(queryRunId) ? queryRunId : undefined),
      actor: tags.actor,
      initialStatus,
    }),
  );
});

app.get("/api/builds", async (c) => {
  const builds = await listBuilds();
  return c.json({ builds });
});

app.post("/api/builds", async (c) => {
  const body = await c.req.json<{
    sha?: string;
    branch?: string;
    pr?: string | number;
    actor?: string;
    runId?: string | number;
    commitTitle?: string;
    artifactId?: string | number;
    githubToken?: string;
    artifactToken?: string;
  }>();

  if (!body.sha || !isValidSha(body.sha)) {
    return c.json({ error: "Valid commit sha is required" }, 400);
  }
  const artifactId =
    body.artifactId != null ? String(body.artifactId).trim() : "";
  if (!/^\d+$/.test(artifactId)) {
    return c.json({ error: "Numeric artifactId is required" }, 400);
  }
  const rawToken = body.githubToken ?? body.artifactToken;
  if (!rawToken || typeof rawToken !== "string") {
    return c.json({ error: "githubToken is required" }, 400);
  }
  const githubToken = rawToken.trim();

  const sha = body.sha.trim();
  const branch = body.branch?.trim() || undefined;
  const pr =
    body.pr != null && String(body.pr).trim() !== ""
      ? String(body.pr).trim()
      : undefined;
  const runId =
    body.runId != null && String(body.runId).trim() !== ""
      ? String(body.runId).trim()
      : undefined;

  let deploymentId: number | null = null;
  try {
    deploymentId = await createGitHubDeployment({
      token: githubToken,
      sha,
      branch,
      pr,
      runId,
    });
  } catch (err) {
    console.error(
      "createGitHubDeployment failed (continuing with sandbox provision):",
      err instanceof Error ? err.message : String(err),
    );
  }

  try {
    const result = await provisionBuild({
      sha,
      branch,
      pr,
      actor: body.actor?.trim(),
      runId,
      commitTitle: body.commitTitle?.trim(),
      artifactId,
      artifactToken: githubToken,
    });

    const origin = new URL(c.req.url).origin;
    const params = new URLSearchParams({ sha: result.sha });
    if (result.meta.branch) params.set("branch", result.meta.branch);
    if (result.meta.pr) params.set("pr", result.meta.pr);
    if (result.meta.runId) params.set("runId", result.meta.runId);
    const previewUrl = `${origin}/builds/${encodeURIComponent(result.sandboxName)}?${params.toString()}`;

    if (deploymentId != null) {
      await setGitHubDeploymentStatus({
        token: githubToken,
        deploymentId,
        state: "success",
        environmentUrl: previewUrl,
        logUrl: workflowRunUrl(runId),
        description: `Android 16 preview ready (${result.sandboxName})`,
      });
    }

    return c.json({
      ...result,
      deploymentId,
      previewUrl,
    });
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    console.error("provisionBuild failed:", message);
    if (deploymentId != null) {
      await setGitHubDeploymentStatus({
        token: githubToken,
        deploymentId,
        state: "failure",
        logUrl: workflowRunUrl(runId),
        description: "Failed to provision Android 16 preview",
      });
    }
    return c.json({ error: message, deploymentId }, 500);
  }
});

app.get("/api/builds/:name", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.json({ error: "Invalid sandbox name" }, 400);
  }
  try {
    const info = await getBuildInfo(name);
    return c.json(info);
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    return c.json({ error: message }, 404);
  }
});

app.post("/api/builds/:name/start", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.json({ error: "Invalid sandbox name" }, 400);
  }
  const body: { reset?: boolean } = await c.req
    .json<{ reset?: boolean }>()
    .catch(() => ({}));
  try {
    const result = await startSession(name, {
      reset: Boolean(body.reset),
      frameOrigin: new URL(c.req.url).origin,
    });
    return c.json(result);
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    console.error("startSession failed:", message);
    return c.json({ error: message }, 500);
  }
});

app.post("/api/builds/:name/stop", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.json({ error: "Invalid sandbox name" }, 400);
  }
  try {
    const result = await stopSession(name);
    return c.json(result);
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    return c.json({ error: message }, 500);
  }
});

app.post("/api/builds/:name/relaunch", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.json({ error: "Invalid sandbox name" }, 400);
  }
  const body: { deepLink?: string } = await c.req
    .json<{ deepLink?: string }>()
    .catch(() => ({}));
  try {
    const result = await relaunchApp(name, body.deepLink);
    return c.json(result);
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    return c.json({ error: message }, 400);
  }
});

app.get("/api/builds/:name/logs", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.json({ error: "Invalid sandbox name" }, 400);
  }
  const rawFilter = c.req.query("filter");
  const filter =
    rawFilter === "errors" || rawFilter === "all" ? rawFilter : "attentive";
  const lines = Number(c.req.query("lines") ?? "250");
  try {
    const result = await getLogs(
      name,
      filter,
      Number.isFinite(lines) ? lines : 250,
    );
    return c.json(result);
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    return c.json({ error: message }, 500);
  }
});

app.get("/api/builds/:name/screenshot", async (c) => {
  const name = c.req.param("name");
  if (!isValidSandboxName(name)) {
    return c.text("Invalid sandbox name", 400);
  }
  try {
    const png = await getScreenshot(name);
    return new Response(new Uint8Array(png), {
      headers: {
        "Content-Type": "image/png",
        "Cache-Control": "no-store",
      },
    });
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    return c.text(message, 500);
  }
});

export default app;
