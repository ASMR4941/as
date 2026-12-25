# SIWC, Codex, and Operit — architecture decision

Updated: 2026-12-25

## Findings from current official documentation

OpenAI's open-source Sign in with ChatGPT (SIWC) flow is a supported way for a locally run application to request optional ChatGPT Plan usage for eligible Responses API requests. The flow is distinct from ordinary identity-only sign-in and from the OpenAI Platform API key.

Required SIWC characteristics:
- First registration uses `client_id=dynamic_agent_client`; retain the issued client ID from the callback and reuse it for the same account/workspace registration.
- Persist one stable `ext_agent_host_id` per host.
- Request `openid profile email offline_access resource.invoke chatgpt.tokens.use.direct`.
- Use PKCE S256, fresh state and nonce, exact HTTP loopback callback on `127.0.0.1`, and verify the ID-token signature, issuer, audience, expiry, and nonce.
- Inference uses only `POST https://api.openai.com/v1/responses`, with `store:false` and `stream:true`.
- For model discovery, use `GET https://api.openai.com/v1/models` and filter `visibility == "list"`; a model catalog is not proof of entitlement.
- A successful inference must end with `response.completed`.
- After a prior declined/missing Plan scope, only when the user explicitly chooses to enable Plan use, repeat authorization with the saved issued client ID and full scope set. The current documented pre-rollout recovery uses `prompt=consent`; do not force consent on ordinary sign-in.
- Refresh token rotation must be serialized. Revoke the refresh token at sign-out where possible.
- The current preview has explicit unsupported fields and capabilities; audio/video, Files API, image generation, Code Interpreter, hosted MCP/connectors, and several other capabilities are not available through this SIWC route.

## Important product and terms boundary

SIWC Plan usage is for the connected application and user-authorized activity. OpenAI's SIWC terms prohibit turning the Plan grant into general-purpose API access for other tools or unrelated requests.

Therefore:
- GPT Gateway may use its own SIWC grant inside GPT Gateway's own UI/features.
- GPT Gateway must not expose that Plan grant through a generic OpenAI-compatible API for Operit or arbitrary third-party clients.
- The local `127.0.0.1:8020/v1` endpoint may use the separately configured OpenAI-compatible Provider (or the clearly labelled Demo fallback). It must never use the GPT Gateway SIWC access/refresh tokens. Real Plan requests are initiated directly inside GPT Gateway.
- Operit can use a separately authorized OpenAI Platform API key, or it must implement its own native connected-app authorization and call the supported SIWC route itself. Do not pass GPT Gateway's SIWC bearer token to Operit.

## What the current Operit release and repository already contain

The latest GitHub release currently shown is Operit AI v1.12.2, published 2026-09-18. Its release notes explicitly include an OpenAI Codex OAuth provider, Codex quota queries, and PDF input. So the stable Operit release line already has a Codex login path; this is not something GPT Gateway needs to recreate merely to get a Codex sign-in button.

The current public `AAswordman/Operit` main branch also has:
- `ApiProviderType.OPENAI_CODEX`
- a Codex settings/login UI and `CodexAuthManager`
- token refresh and revoke logic
- a `CodexProvider` integrated into its provider factory
- a Codex model catalog and usage display.

However, the current Codex provider implementation is a separate older flow:
- fixed OAuth client ID in `CodexOAuthProtocol`
- identity/offline scopes `openid profile email offline_access`
- Codex responses endpoint `https://chatgpt.com/backend-api/codex/responses`
- model catalog from `https://models.opencode.ai/api.json`
- usage from ChatGPT's Codex backend endpoint.

That is not the same protocol as the public SIWC open-source direct Responses API flow described above. Its current behavior should be tested against the installed Operit release; do not assume that an APK downloaded earlier contains this provider or that its private backend endpoints have the same support guarantees as the public SIWC route.

## Operit source verification (2026-12-25)

The current public Operit main branch was checked at commit `5311d673a40ab013bec183b727b4ce69e79427b3`; its latest published release is still `v1.12.2` (2026-09-18).

The current source already contains a native `OPENAI_CODEX` provider:
- `CodexOAuthCoordinator` runs a loopback browser OAuth flow with PKCE and state.
- `CodexAuthManager` stores encrypted access/refresh tokens, refreshes them under a coroutine Mutex, extracts the ChatGPT account ID, and revokes on logout.
- `CodexProvider` sends Responses-format requests to `https://chatgpt.com/backend-api/codex/responses` and adds the `ChatGPT-Account-ID` header.
- Model choices come from the external OpenCode model catalog, not the account-specific public SIWC `GET /v1/models` endpoint.
- The current OAuth scopes are `openid profile email offline_access`; this is not the public SIWC flow requesting `resource.invoke chatgpt.tokens.use.direct`.

Consequences:
- If the user's installed Operit build includes this provider, it is the shortest immediate route to test ChatGPT/Codex account-backed inference inside Operit. Confirm the installed version and perform the login directly in Operit; GPT Gateway is not involved in that OAuth session.
- Do not assume this Codex backend endpoint is a stable public API or equivalent to SIWC. It is an existing Operit implementation using a ChatGPT backend route and should be tested only within Operit's own app/provider.
- A true SIWC integration for Operit must make Operit itself the connected application: its own registration, host ID, OAuth callback, token storage, model discovery and Responses requests. GPT Gateway must not relay its SIWC token to Operit.
- The current Operit repository license was also checked. Its current main-branch license is MITNC-1.0 with additional exclusions and carve-outs, and its logo/app icon are expressly excluded. Any fork or copied code must be reviewed against the exact license and file-level notices before redistribution.

## Recommended implementation path

1. If the user wants Codex inside Operit immediately, update to the official Operit v1.12.2 or later and select its built-in OpenAI Codex provider in model settings. Verify the exact installed version; an older APK may not show the provider.
2. Keep this GPT Gateway branch's SIWC account and in-app Responses smoke test. Do not expose the Plan token through the generic compatibility endpoint.
2. Use the current official Operit Codex provider as a separate, independently configured provider only if the user's installed Operit release actually includes it and the user accepts its current endpoint behavior.
3. If a fully documented SIWC implementation is required inside Operit, integrate the public SIWC flow directly into an Operit build/fork so Operit is the connected application. Do not use GPT Gateway as a token relay.
4. For Codex agent/runtime features on the user's PC, prefer the official Codex app-server protocol. The documented integration uses a local child process over stdio, JSON-RPC methods such as `initialize`, `thread/start`, `turn/start`, and streaming `item/agentMessage/delta` events. A future mobile remote UI should reach a user-controlled PC bridge over the user's private Tailnet, not expose OAuth tokens or an open public API.
5. Test phone-verification behavior only through the official browser flow. The app does not collect or bypass phone verification.

## Current branch behavior

- ChatGPT account login and token storage are implemented in GPT Gateway.
- A first-party in-app smoke test sends one text prompt directly to the public Responses API with `store:false` and `stream:true`.
- The model catalog is loaded from the account-specific `/v1/models` endpoint and displayed in the Connections screen for explicit selection.
- The local OpenAI-compatible endpoint forwards only to a separately configured OpenAI-compatible Provider; without one it serves the clearly labelled Demo model. It rejects unknown model IDs. It never forwards ChatGPT Plan/SIWC credentials.
- Real account authorization, inference, and Android installation still require the user to run the APK on their own device.
