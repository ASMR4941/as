# GPT Gateway 0.3.0 — Product, UX & Architecture Design

Status: design baseline for the 0.3.x line
Date: 2026-12-25
Target: Android-first lightweight AI Gateway with optional Windows PC execution

> This document distinguishes confirmed constraints, current implementation, and proposed design. Proposed items are not claims of completed functionality.

## 1. Product definition

GPT Gateway is a phone-first control surface for several distinct AI execution routes. It is not a ChatGPT clone and not a dense developer console.

Primary user outcomes:
1. Start and use an AI conversation quickly.
2. Choose a genuinely available model and understand which account/provider pays for it.
3. Run and monitor the local gateway without disturbing other local services.
4. Connect a personal Windows PC as an optional execution node, with explicit approval for sensitive actions.
5. Understand setup, connection state and failures without exposing advanced configuration by default.

### Confirmed constraints

- Native Android app using Kotlin, Jetpack Compose and Material 3.
- Phone is the primary interface; desktop PC is an optional execution node.
- Keep the experience lightweight and avoid unnecessary settings.
- Original management areas remain Home, Models, Connections and Settings. Chat is an additional first-class workflow in 0.3.x.
- Default local gateway listener remains 127.0.0.1:8020.
- Never take over or rewrite Operit's 8017 port.
- PC Bridge binds to loopback on the PC; remote access, if enabled, must use private Tailnet HTTPS.
- ChatGPT account/session entitlement and API Provider billing are separate routes.
- Only show model IDs, entitlements, pricing and promotional availability confirmed by the active source. Never fabricate GPT-6.2/GPT-6.3 availability or limited-time access.

## 2. Information architecture

### Primary navigation

Keep navigation to five destinations maximum, using a Material 3 NavigationBar on compact phones:

1. Chat — everyday interaction surface.
2. Home — gateway status, local endpoint, quick actions and recent activity.
3. Models — ChatGPT account models and independent API Provider profiles.
4. Connections — ChatGPT sign-in, PC Bridge pairing and connection diagnostics.
5. Settings — appearance, security, local gateway options and diagnostics.

The five-destination limit is intentional. Do not add separate top-level destinations for logs, prompts, tools, billing or advanced networking. Put infrequent controls in the relevant destination's secondary section.

On wider windows, use an adaptive navigation rail rather than stretching the phone bottom bar. Do not redesign for tablets until the phone flow is stable.

### Global interaction rules

- Every connection has a clear state: Not configured, Connecting, Connected, Degraded, Disconnected or Needs attention.
- Pair each state with a short explanation and a recovery action where possible.
- Avoid duplicate actions. When the gateway is stopped, show Start. When running, show Stop and Copy address; never show Start and Stop together.
- Use progressive disclosure: basic settings first; advanced fields appear only when requested.
- Destructive actions require confirmation and explain what is deleted. Disconnecting a provider must not silently delete chat history.
- Never show success before the underlying operation reports success.
- Keep draft text and attachments when a network request fails. Speech recognition never auto-sends.
- Show the selected route before sending. Never silently fall back to a different billing path.

## 3. Screen specifications

### 3.1 Chat

Purpose: fast, comfortable conversations across three visibly distinct routes.

Top area:
- Conversation title or New chat.
- Current route chip: ChatGPT account / API Provider / PC Codex.
- Current model or PC node status.
- Route switcher visible before send. Last used route may be remembered, but it must remain obvious.

Message area:
- Distinguish user and assistant messages with subtle surface contrast, not bright outlines.
- Streaming assistant message shows a restrained progress indicator.
- Copy, retry and read-aloud actions should be contextual, not permanently displayed on every message.
- Empty state explains the three routes in plain language and offers one clear first action.

Composer:
- Multi-line editable text.
- Attach files, voice-to-text and send.
- Voice recognition inserts editable draft text; it never sends automatically.
- Attachments remain visible as removable chips with file name and size.
- Disable send only when no text or supported attachment is present.
- Sending state exposes Stop. Stop must interrupt the active route where supported, not just hide a spinner.
- Keep draft after route errors, process recreation and navigation.

Route-specific behavior:
- ChatGPT account: use only the in-app account/session path and the account's available model catalogue.
- API Provider: use the selected independent API profile and clearly state that billing follows that provider.
- PC Codex: show PC online/offline state; task execution may request command/file approval. Never silently approve.

### 3.2 Home

Purpose: one-screen operational overview, not a wall of telemetry.

Recommended order:
1. Gateway state card with one primary action.
2. Local endpoint card showing 127.0.0.1:8020, copy action and port status.
3. Active route summary (does not imply all routes are connected).
4. PC Bridge status if configured.
5. Recent activity / latest useful error, limited to a few items.

Do not show raw logs, token values, long model catalogues or multiple competing charts on Home.

Gateway state behavior:
- Stopped: primary button Start; explain that the local endpoint is unavailable.
- Starting: progress and prevent duplicate starts.
- Running: status, Stop and Copy address.
- Failed: concise error, Retry and View details.
- Port conflict: identify the conflicting port and explain that Operit's 8017 is separate. Never auto-change ports.

### 3.3 Models

Purpose: make model selection and provider billing unambiguous.

Two sections:
- ChatGPT account — session-authorized models and account entitlement.
- API Provider — independently configured endpoints, API keys and model lists.

Each model row should show:
- Display name and exact model ID in secondary text.
- Source (ChatGPT account or Provider name).
- Capability indicators only when verified: text, image, audio input, audio output, tools and streaming.
- Availability: Available, Unverified, Unavailable or Requires setup.
- Cost/billing note only when grounded in source data.

Do not combine ChatGPT Plan models and API models into one undifferentiated list. Do not invent a lowest-configuration model alias. If the source returns a low-reasoning or low-cost variant, display its actual ID and source description. Limited-time access must include a source and observation time; if not verifiable, do not show it as an active offer.

Provider profile editor:
- Basic: provider name, base URL, API key and model ID.
- Test connection.
- Advanced (collapsed): custom headers, timeout, compatible API mode and optional parameters only if supported.
- Mask API keys by default. Never include them in logs, clipboard output or diagnostic exports.
- Add/edit/delete profiles with explicit confirmation when deleting the active profile.

### 3.4 Connections

Purpose: connect and diagnose, not configure every low-level network detail.

Sections:
1. ChatGPT account: sign in, refresh status, disconnect.
2. PC Bridge: Tailnet HTTPS URL, one-time pairing, paired status, reconnect and unpair.
3. Local gateway: listener status and local endpoint.
4. Diagnostics: last connection result, timestamp and a safe copyable report without credentials.

PC Bridge safety:
- Display Private Tailnet HTTPS as a requirement for remote PC connections.
- Reject remote plain HTTP URLs. Permit HTTP only for local loopback testing.
- Pairing token is stored in Android Keystore.
- Show pending approval count and active PC task.
- Approval UI shows exact command or file-change summary, affected path and reason when available. Actions are Allow once and Deny. Do not auto-accept or offer blanket always-allow in the initial release.
- Unpairing removes the mobile bearer token; server-side revoke must be added before claiming full revocation.

### 3.5 Settings

Basic:
- Theme: System / Light / Dark.
- Dynamic color: On/Off where supported.
- App version and build.

Security:
- Require local gateway API key: On/Off.
- Clear local chat history (separate from provider credentials).
- Clear saved drafts.
- Privacy-safe diagnostics.

Advanced (collapsed):
- Local bind address and port, with safe validation.
- Request timeouts and diagnostic verbosity.
- Export non-secret configuration.
- Reset only after clear warning and confirmation.

Never place API keys, session tokens or PC Bridge bearer tokens in ordinary preferences or exported configuration.

## 4. Visual design system

Use Material 3 as the foundation, with a restrained product identity rather than a bespoke component library.

Color and surfaces:
- Dark theme is the initial default; support Light and System.
- Dark background uses layered charcoal/blue-black surfaces. Avoid pure black everywhere and high-contrast white outlines around message cards.
- Use one primary accent (the existing green family is acceptable) for primary actions and selected states.
- Use semantic colors for status only: success, warning and error. Never rely on color alone; pair with icon and text.
- Prefer tonal surface elevation and subtle separators over nested borders.

Shape, spacing and typography:
- Use a consistent 8dp spacing rhythm.
- Cards use a moderate 16dp baseline radius; controls follow Material 3 sizing.
- Keep body text readable on 360dp-wide devices; do not shrink text to fit dense rows.
- Use one clear screen title, compact supporting text and no oversized decorative headings.
- Respect system font scaling and display cutouts/insets.

Motion and feedback:
- Use short purposeful transitions for navigation, state changes and streaming.
- Avoid decorative animation on the gateway status card.
- Provide immediate pressed, disabled and loading feedback.
- Use Snackbar for transient confirmations and inline messages for errors requiring recovery.

Accessibility:
- Every icon-only action has a content description.
- Touch targets meet Android accessibility guidance.
- Do not rely only on color for selected, error or connection states.
- Test large font scale, TalkBack focus order, keyboard navigation and contrast.

## 5. Target software architecture

The current 0.3.0 implementation is an early vertical slice. The following is the target structure; migrate incrementally rather than performing a risky rewrite.

### Layers

Presentation:
- Compose screens and reusable UI components.
- Screen ViewModels expose immutable StateFlow UI state.
- UI sends typed actions to ViewModels; UI does not call network clients or SecretStore directly.
- Collect state lifecycle-aware.

Domain:
- Small use cases only where logic is reused or complex: SelectRoute, SendMessage, RefreshModelCatalogue, StartGateway, PairPcBridge and ApprovePcAction.
- Keep the domain layer small. Do not create an interface for every trivial class.

Data:
- Repositories own persistence and remote access.
- Data sources: encrypted secrets, DataStore/preferences, Room for structured conversation history, HTTP clients, account session adapter and PC Bridge adapter.
- Map network and storage models to domain models before exposing them to UI.

Core/runtime:
- GatewayService and GatewayCore lifecycle.
- Request router with explicit route type.
- Provider adapters isolated by protocol.
- Session/account adapter isolated from generic API Provider credentials.
- PC Bridge adapter isolated from phone-local Gateway and ChatGPT account routes.

### Proposed package layout

    com.gptgateway.mobile
      app/
        GatewayApplication
        MainActivity
        navigation/
      core/
        security/
        network/
        model/
        result/
      data/
        account/
        provider/
        conversation/
        gateway/
        pcbridge/
        settings/
      domain/
        routing/
        conversation/
        models/
        connection/
      feature/
        chat/
        home/
        models/
        connections/
        settings/
      service/
        GatewayService

Keep a single Gradle app module initially. Split modules only when build time, ownership or dependency boundaries justify it.

### Non-negotiable boundaries

- UI must not read or write credentials directly.
- ChatGPT session tokens must never be copied into generic Provider profiles.
- Provider API keys must never be used as ChatGPT Plan credentials.
- PC Bridge must not receive the ChatGPT account token.
- Android must not silently change local ports or touch Operit's 8017 listener.
- All outbound requests need explicit timeout, cancellation and bounded response handling.
- Redact credentials and sensitive prompt content from logs.

## 6. Data and state model

Represent route explicitly:
- ChatRoute.ChatGptAccount
- ChatRoute.ApiProvider(providerProfileId)
- ChatRoute.PcCodex(pcNodeId)

Represent connection status with explicit states:
- NotConfigured
- Connecting
- Connected(details)
- Degraded(reason)
- Disconnected(reason)
- NeedsAttention(action)

Represent model capability as verified metadata:
- source/provider
- model ID
- display name
- supported input/output modalities
- streaming support
- tools support
- last verified timestamp
- verification status

Unknown capability remains Unknown, not true.

Conversation history and drafts are separate records. Clearing history must not clear provider profiles or PC pairing. Clearing credentials must not silently erase local conversations.

## 7. Error and recovery matrix

| Scenario | User-facing behavior | Recovery |
|---|---|---|
| Gateway port occupied | Identify port conflict; leave other service untouched | Manually stop conflicting service or configure a confirmed alternate port |
| ChatGPT session expired | Mark account route Needs attention | Sign in again; keep draft |
| Provider key rejected | Show provider name and safe HTTP error | Edit key and retest |
| Model unavailable | Do not silently substitute another model | Refresh catalogue or select verified model |
| Network drops mid-stream | Mark response interrupted; preserve draft and partial answer | Retry explicitly |
| PC offline | Disable PC route send with clear status | Reconnect Tailnet / start Bridge |
| Approval denied | Mark action denied; keep conversation context | User can submit a revised request |
| App process recreated | Restore draft and recent conversation state | Continue without duplicate submission |

## 8. Delivery sequence

0.3.0 — Stabilize the vertical slice:
- Build and verify APK.
- Validate real Provider requests and ChatGPT account path.
- Validate PC Bridge pairing, streaming, approval and cancellation on physical devices.
- Add compact empty/loading/error states to every screen.
- Begin extracting direct data-source access from Compose into repositories/ViewModels.

0.3.1 — UX reliability:
- Conversation list and new-chat flow.
- Rename/delete conversation with confirmation.
- Provider add/edit/delete polish and per-profile test status.
- Model capability verification and last-checked metadata.
- Pairing revoke/reconnect and clear device status.

0.4.x — Multimodal:
- Image attachment with per-route vision capability checks.
- Audio input/output only through supported, tested provider capabilities.
- Keep speech-to-text draft editing and manual send behavior.
- Video support only when an actual selected route documents and passes a real test.

Later:
- Conversation branching, persona presets, richer export and optional desktop/tablet adaptation.
- Do not add these until the basic mobile experience is stable.

## 9. Acceptance checklist

Product:
- [ ] First-time user can tell ChatGPT account and API Provider routes apart.
- [ ] App never claims an unavailable model or promotion is available.
- [ ] Primary chat flow is usable without advanced settings.
- [ ] Gateway management is understandable without raw logs.

Reliability:
- [ ] Start/stop is idempotent and reports actual service state.
- [ ] No duplicate turn is sent after rotation/process recreation.
- [ ] Cancellation reaches the underlying request where supported.
- [ ] Failed sends preserve drafts and attachments.
- [ ] No credential appears in logs, clipboard or exported diagnostics.

PC safety:
- [ ] Bridge is loopback-bound on PC.
- [ ] Remote connection requires private Tailnet HTTPS.
- [ ] Pairing token is stored in Android Keystore.
- [ ] Every command/file approval is visible and explicitly decided.
- [ ] No approval is auto-accepted.

Compatibility:
- [ ] Android 360dp compact width.
- [ ] Large font scale and TalkBack.
- [ ] Light, Dark and System theme.
- [ ] Keyboard, screen rotation, background/foreground and low-memory process recreation.
- [ ] Operit port 8017 remains untouched; local Gateway defaults to 8020.

## 10. Design references

- Android app architecture: https://developer.android.com/topic/architecture
- Android architecture recommendations: https://developer.android.com/topic/architecture/recommendations
- Compose UI architecture and unidirectional data flow: https://developer.android.com/develop/ui/compose/architecture
- Compose state hoisting: https://developer.android.com/develop/ui/compose/state-hoisting
- Material 3 navigation bar: https://m3.material.io/components/navigation-bar/overview
- Material 3 color system: https://m3.material.io/styles/color/overview

These references are implementation guidance, not a mandate to adopt every new library or pattern. Keep the app small and the user flow direct.
