# GPT Gateway — Practical MVP Scope

Updated: 2026-12-25

## Product direction

Build a lightweight, dependable Android gateway app that is easier to operate than the reference AI reverse-proxy gateway. It is not a general AI chat client, developer console, PC remote-control suite, or automation platform.

The first release must be useful for the user's actual flow: configure a provider, run a local OpenAI-compatible gateway, and connect Operit to it without changing Operit's existing port 8017.

## Four primary screens

### 1. Home
- Clear service state: stopped / starting / running / error.
- One primary Start / Stop control.
- Show bind address and port (default 127.0.0.1:8020).
- Copy the Base URL and API key.
- Show active provider/model and a small request counter / latest request status.
- No unnecessary charts or developer metrics.

### 2. Models
- Provider profiles with friendly names.
- Add, edit, enable/disable, test, and remove a provider profile.
- Support OpenAI-compatible upstream settings: provider type, Base URL, API key, and model ID.
- Local Gateway authentication is configurable: Bearer Key enabled by default, with an optional no-key mode for loopback-only use. Upstream Provider credentials remain required and encrypted.
- Refresh model catalog from the configured provider where supported.
- Allow manual model ID entry when discovery is unavailable.
- Display only real model IDs returned by the provider or explicitly entered by the user. Never invent GPT-6.2, GPT-6.3, limited-time offers, quotas, or entitlements.
- Keep model selection simple: choose the active provider and model.

### 3. Connect
- A short Operit setup guide with the exact local Base URL, generated gateway key, and active model ID.
- Copy each value independently and provide a one-tap copy-all option.
- Preserve Operit's existing 8017 port; GPT Gateway uses 8020.
- Expose only the OpenAI-compatible routes needed for the first integration: /v1/models and /v1/chat/completions.
- Include a simple connection-test checklist and clear errors.

### 4. Settings
- Light / dark / follow-system theme.
- Local API key reveal, copy, and regenerate.
- Basic request log with time, provider/model, latency, HTTP status, and sanitized error. Do not store prompts or secrets by default.
- Diagnostics: service status, port availability, provider test, and app version.
- Clear configuration only with confirmation.

## First-release technical acceptance

1. App installs and launches on the user's Android phone.
2. All four screens work and survive app navigation/restart.
3. User can add an OpenAI-compatible provider using Base URL + API key + model ID.
4. Provider connection test succeeds or returns an actionable error.
5. Gateway starts on 127.0.0.1:8020, and /health responds.
6. /v1/models returns the configured real model(s).
7. /v1/chat/completions forwards a real request to the selected upstream provider.
8. Both non-streaming and streaming (SSE) replies work; cancellation, timeout, and upstream errors are handled.
9. Operit on the same Android device can connect to http://127.0.0.1:8020/v1 using the generated gateway key and complete one real chat.
10. Existing Operit service/port 8017 remains untouched.

## Account and Codex boundary

- Keep account status and supported sign-in entry points understandable, but do not make account login a prerequisite for the basic gateway.
- ChatGPT Plan / SIWC authorization is not a generic API key and must not be relayed to Operit or arbitrary third-party clients.
- Where Operit already offers its own OpenAI Codex OAuth provider, the user can configure it directly in Operit. A separate native SIWC integration belongs in the connected application itself and must follow the published terms.
- Do not build a Windows Codex Bridge, Tailnet remote-control stack, cloud browser, agent runtime, voice-chat client, or workflow engine in this MVP.

## UI quality bar

- Native Material 3, clear hierarchy, comfortable spacing, consistent cards and controls.
- Light and dark themes both designed intentionally.
- Every visible control must work; no decorative buttons or fake model data.
- Chinese-first wording, concise explanations, useful empty states, and actionable error messages.
- Avoid technical jargon unless it helps the user configure Operit.

## Current branch truth

The feature branch now contains a first real-provider gateway slice: one active OpenAI-compatible Provider, encrypted credentials/model cache, model discovery, model selection, `/v1/models`, `/v1/chat/completions` forwarding, SSE passthrough, and an in-app real chat-completion smoke test. Provider URLs require HTTPS except loopback HTTP, and credential-bearing provider requests do not follow redirects. Local listener remains bound to `127.0.0.1:8020`; local Bearer authentication is enabled by default and can be disabled for loopback-only use.

The latest verified APK is version 0.2.1 from commit `1fd08227d9b2c9db635085833c72f3f55bfd9dc1`. Version 0.2.2 contains additional provider smoke-test and transport-security improvements and requires a fresh CI build. Neither build verification nor a successful build artifact proves physical-device installation or Operit end-to-end acceptance.

Remaining work should focus on the simple connection handoff to Operit, bounded request handling/cancellation, a sanitized request log, and actual device + Operit verification. Do not expand OAuth/Codex/PC-bridge scope in this MVP.
