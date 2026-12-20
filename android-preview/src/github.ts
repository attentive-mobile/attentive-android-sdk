import { GITHUB_REPO } from "./sandbox.js";

const GITHUB_API = "https://api.github.com";

function githubHeaders(token: string): Record<string, string> {
  return {
    Authorization: `Bearer ${token}`,
    Accept: "application/vnd.github+json",
    "Content-Type": "application/json",
    "User-Agent": "bonni-preview",
    "X-GitHub-Api-Version": "2022-11-28",
  };
}

export function workflowRunUrl(runId: string | undefined): string | undefined {
  if (!runId || !/^\d+$/.test(runId)) return undefined;
  return `https://github.com/${GITHUB_REPO}/actions/runs/${runId}`;
}

export async function createGitHubDeployment(input: {
  token: string;
  sha: string;
  branch?: string;
  pr?: string;
  runId?: string;
}): Promise<number> {
  const isPr = Boolean(input.pr);
  const environment = isPr
    ? `android-preview (PR #${input.pr})`
    : `android-preview (${input.branch || "build"})`;

  const res = await fetch(`${GITHUB_API}/repos/${GITHUB_REPO}/deployments`, {
    method: "POST",
    headers: githubHeaders(input.token),
    body: JSON.stringify({
      ref: input.sha,
      environment,
      auto_merge: false,
      required_contexts: [],
      transient_environment: isPr,
      description: `Bonni Android 16 preview for ${input.sha.slice(0, 7)}`,
    }),
  });

  if (!res.ok) {
    const body = await res.text().catch(() => "");
    throw new Error(
      `GitHub createDeployment failed (${res.status}): ${body.slice(0, 300)}`,
    );
  }

  const data = (await res.json()) as { id: number };
  await setGitHubDeploymentStatus({
    token: input.token,
    deploymentId: data.id,
    state: "in_progress",
    logUrl: workflowRunUrl(input.runId),
    description: "Provisioning Android 16 sandbox…",
  });
  return data.id;
}

export async function setGitHubDeploymentStatus(input: {
  token: string;
  deploymentId: number;
  state: "in_progress" | "success" | "failure";
  environmentUrl?: string;
  logUrl?: string;
  description: string;
}): Promise<void> {
  const res = await fetch(
    `${GITHUB_API}/repos/${GITHUB_REPO}/deployments/${input.deploymentId}/statuses`,
    {
      method: "POST",
      headers: githubHeaders(input.token),
      body: JSON.stringify({
        state: input.state,
        environment_url: input.environmentUrl,
        log_url: input.logUrl,
        description: input.description.slice(0, 140),
      }),
    },
  );

  if (!res.ok) {
    const body = await res.text().catch(() => "");
    throw new Error(
      `GitHub createDeploymentStatus(${input.state}) failed (${res.status}): ${body.slice(0, 300)}`,
    );
  }
}
