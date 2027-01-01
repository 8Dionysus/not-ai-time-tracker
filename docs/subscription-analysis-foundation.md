# Optional ChatGPT-plan analysis: local foundation

Current public build remains fully local, with no INTERNET permission, sign-in
screen, automatic report send, provider credentials or transport. This candidate
does not claim that native Android subscription usage works yet.

## Backend contract

- `ReportAnalysisContext` is a pure projection of an already selected, read-only
  report. It provides exact recorded milliseconds, reported/positive day counts,
  unresolved count, incomplete/filtered flags. Scope is explicit; no notes, IDs,
  dates, timestamps, zone, filters, raw rows, or measurement values are sent.
  Historical activity labels can be explicitly included in a named breakdown;
  disjoint historical classifications are not merged just because labels match.
- `SubscriptionAnalysis.prepare` produces an immutable selected-model / exact
  text preview. Without an explicitly selected report it includes only the
  user-entered question. It does not fetch history or change data.
- `send(preview, approve)` requires a positive answer after inspecting the whole
  exact payload, an available unexpired plan grant with both
  `resource.invoke` and `chatgpt.tokens.use.direct`, and an available catalog
  model. The preview is single-use; the grant/model is rechecked after approval.
  No automatic retry, model tools, persistence or telemetry.
- A platform provider must atomically recheck the same verified grant when it
  transmits. The binding is a non-secret account/session revision, never a token.
  Identity-only and unconfigured providers fail closed. The app has no live
  provider implementation/wiring and only tests use a synthetic provider.

## External prerequisite

Documented mobile SiWC uses a reviewed public OAuth client with an exact
registered HTTPS App Link and system-browser flow; identity login alone does
not grant the user's plan. The supported OSS plan sharing preview describes a
local loopback flow, not a documented native Android plan profile.

Do not use a desktop token, dynamic desktop client, API key or undocumented
endpoint as a workaround. Once official native plan support and reviewed client
are available, bind the shared verified SIWC provider, add an optional report
preview/confirm UI and explicit disable/sign-out, and exercise the full consent
and model response flow on Android. No timer/history/backup schema change is
needed for this seam.

References:
- https://developers.openai.com/siwc/native-mobile
- https://developers.openai.com/siwc/request-client-id
- https://developers.openai.com/siwc/token-sharing-open-source/sign-in
- https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations
