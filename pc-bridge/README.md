# GPT Gateway PC Bridge 0.3.0

A user-controlled Windows-side execution bridge for GPT Gateway. It uses the official Codex App Server JSONL/stdio protocol; it does not scrape browser cookies, relay GPT Gateway SIWC tokens, or expose an arbitrary shell endpoint.

## Current scope

- Binds only to `127.0.0.1:28911`.
- One-time pairing code printed to the local console.
- Paired device bearer tokens are stored as SHA-256 hashes under the current Windows user's AppData directory.
- Authenticated REST API for status, model listing, thread creation, turn submission, event streaming, interruption, and approval responses.
- Starts `codex app-server` as a local child process only when needed.
- Persists thread IDs and metadata; does not persist prompt bodies or credentials in bridge logs.
- The bridge process itself does not configure Tailscale Serve or open a LAN/public listener.

## Requirements

- Windows 10/11.
- Node.js 20 or later.
- Codex CLI installed and signed in for the Windows user that runs the bridge.
- Existing private Tailscale connection between the phone and PC.

## Start

Double-click `start-bridge.cmd`, or open PowerShell in this directory:

```powershell
npm run check
.\\start-bridge.ps1
```

The console prints a one-time six-digit pairing code. Keep this window open while the bridge is running. Do not send the pairing code or bearer token to anyone else.

Optional environment variables:

- `GPT_GATEWAY_BRIDGE_PORT` — default `28911`.
- `GPT_GATEWAY_BRIDGE_HOME` — state directory; default `%APPDATA%\GPTGatewayBridge`.
- `CODEX_BIN` — Codex executable; default `codex.exe` on Windows.
- `CODEX_WORKDIR` — fixed workspace passed to Codex; default is the directory from which the bridge was started.

## Pairing and API

The mobile app will submit the one-time code to `POST /pair` with a device name. The returned bearer token is shown only once and must be stored in Android Keystore.

Authenticated endpoints:

- `GET /v1/status`
- `GET /v1/models`
- `GET /v1/threads`
- `POST /v1/threads` — optional JSON `{"model":"<available-model>"}`
- `POST /v1/threads/{threadId}/resume` — resume a persisted Codex thread
- `POST /v1/threads/{threadId}/turn` — JSON `{"text":"..."}`
- `POST /v1/threads/{threadId}/interrupt`
- `GET /v1/events` — Server-Sent Events; supports `Last-Event-ID`
- `POST /v1/approvals/{requestId}` — JSON `{"decision":"accept|acceptForSession|decline|cancel"}`

## Private Tailnet access

This server intentionally listens on loopback only. To make it reachable from the phone, a separate, user-reviewed HTTPS proxy such as Tailscale Serve must forward a private Tailnet hostname to `http://127.0.0.1:28911`. Do not expose this port through a router, public reverse proxy, or LAN binding. The current branch does not run any Tailscale command automatically.

Before enabling a proxy, verify:
1. The phone and PC are members of the same private Tailnet.
2. The proxy presents a valid HTTPS certificate for the Tailnet hostname.
3. The bridge is still bound to `127.0.0.1`.
4. Pairing is performed only over that HTTPS hostname.
5. The bridge's bearer token is stored in Android Keystore and never written to logs.

## Safety boundary

Codex can access files and execute tools according to the local Codex configuration and approval policy. Every Codex approval request is surfaced as an event; the phone must present the exact command/file action and obtain a user decision before responding. Never auto-accept approvals or broaden permissions from the mobile bridge.

The app-server protocol is versioned with the installed Codex CLI and can evolve. Generate the local schemas with:

```powershell
codex app-server generate-json-schema --out .\schemas
```

Validate this bridge against the user's installed Codex CLI before relying on it for real work. The Android pairing client and full device-recovery flow are not yet wired in this milestone.
