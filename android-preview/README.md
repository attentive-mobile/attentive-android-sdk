# Bonni Android Preview (`bonni-preview`)

A lightweight Hono app on Vercel that provisions a persistent Android 16 `arm64` Vercel Sandbox (`vercel-labs/sandbox/android:latest` in `iad1`) for every build of the Bonni demo app, linked from GitHub Deployments.

## How it works

1. The `.github/workflows/android-preview.yml` workflow builds `:bonni:assembleDebug`, uploads `bonni-debug.apk` as a workflow artifact, and calls `POST /api/builds` with a short-lived GitHub Actions OIDC token (`x-vercel-trusted-oidc-idp-token`).
2. Vercel Deployment Protection gates all browser traffic behind Attentive SSO, while Vercel Trusted Sources allows only the `Android Preview` workflow from `attentive-mobile/attentive-android-sdk` to reach `/api/builds` without static secrets.
3. `/api/builds` creates an `android-preview` GitHub Deployment (`in_progress`), creates or resumes a persistent sandbox named `bonni-<sha12>`, installs `bonni-debug.apk`, launches `com.attentive.bonni/.MainActivity`, and updates the GitHub Deployment to `success` with the preview URL (`/builds/bonni-<sha12>?...`). No viewer token is ever returned to GitHub Actions or written to logs.
4. Clicking **View deployment** on the PR or commit signs you in via Attentive SSO, resumes the sandbox if stopped (~5s), and opens the live interactive phone beside a `logcat` viewer, deep-link runner, and screenshot capture.

## Deploying this service

Pushes to `main` touching `android-preview/**` automatically deploy to production via `.github/workflows/deploy-android-preview.yml` using Vercel CLI OIDC token exchange (`vercel/authenticate-cli-action`, policy `pol_8f303d92-4c60-4f64-9617-1909f4c2bc57`), with no stored Vercel tokens.

## Limits

- The Vercel Android Sandbox image runs AOSP without Google Play Services. UI, SDK initialization, user identification, events, creatives, deep links, and `logcat` work; FCM push delivery does not.
- Active sessions auto-stop after 15 minutes and snapshot automatically (retained for 7 days, keeping only the latest snapshot).
