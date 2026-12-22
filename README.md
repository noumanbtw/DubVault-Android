> **Route B note (2026-12-22):** this repo formerly built DubVault Android (parked at the owner's order; code preserved in git history up to commit 099d98b and locally). It now builds **MuseDesk Android**. The pc/ folder is DubVault's PC package, kept untouched.

# MuseDesk for Android

A multi-account studio for Muse AI and other web AIs — the Android
equivalent of [MuseDesk](https://github.com/Uki1206/muse-desk) by Uki1206
(MIT). Android build by M Nouman.

Every account runs in its own **isolated WebView profile** (AndroidX WebKit
`ProfileStore`): separate cookies, storage, and cache — the same isolation
the desktop app gets from Electron session partitions. Stay signed into
several Muse / ChatGPT / Gemini / Claude accounts at once and switch between
them instantly; recently used accounts stay alive in memory and never reload.

## Features (v0.1.0)

- **Account home** — folio cards with avatar initial, accent colour, service,
  and last-opened time. Long-press (or ⋮) for edit / clear data / delete.
- **23 built-in presets** ported 1:1 from muse-desk: Muse AI, MuseAI CN,
  Manus, Genspark, Coze (CN/Global), Perplexity, Poe, ChatGPT, Gemini,
  Google AI Studio, Claude, Grok, NotebookLM, DeepSeek, Doubao, Tongyi
  Qianwen, Qwen Chat, Kimi, Tencent Yuanbao, ChatGLM, ERNIE Bot,
  MiniMax Agent — plus any custom URL.
- **Isolated sessions** — each account's login lives in its own WebView
  profile. Deleting an account deletes its profile data; "Clear site data"
  signs one account out without touching the others.
- **Instant switching** — bottom switcher bar; up to 4 account WebViews kept
  alive (LRU), switching never reloads the page.
- **Smart sign-in UA** — presents as mobile Chrome, switching to a Firefox
  user-agent on Google sign-in pages (muse-desk's trick for Google's
  embedded-browser block). Per-account Auto / Mobile / Desktop identity,
  with a one-tap Desktop-site toggle.
- **Real browser plumbing** — OAuth popup windows in the same profile, file
  uploads (attach files/photos in Muse), downloads via DownloadManager with
  the account's cookies, camera/mic permission forwarding for voice notes
  (runtime permission requested only when a page asks), external
  tel:/mailto:/intent: links, renderer-crash recovery, load-error banner
  with Retry.
- **Warm Folio design** — warm paper canvas, ivory cards, forest-green ink,
  serif headlines with one italic accent word; light + dark (espresso)
  themes following the system.
- **Honest fallback** — if the phone's WebView provider lacks multi-profile
  support, the home screen says so plainly instead of pretending accounts
  are isolated.

## Privacy

You sign into each account yourself, inside that account's own session.
MuseDesk never asks for, stores, or transmits credentials. Account metadata
(name, URL, colour) is a JSON file in app-private storage; sessions live only
in the WebView profiles on the device. No analytics, no network calls of its
own — the app only loads the sites you add. Permissions: INTERNET +
ACCESS_NETWORK_STATE, plus CAMERA / RECORD_AUDIO declared but only requested
at runtime when a web page asks for them.

## Not in v0.1.0 (desktop features, honestly)

Split screen / Dual-Muse Theater, prompt broadcast & context handoff,
Skills/MCP hub, profile avatar/name sync, background reply notifications,
scheduled-tasks digest, WebDAV sync, PIN lock, mini companion. The account
isolation core — the heart of MuseDesk — is fully here.

## Build

Kotlin, single module, `com.nouman.musedesk`, minSdk 26, targetSdk 35.
Only dependency: `androidx.webkit:webkit:1.12.1` (multi-profile WebView).

CI (GitHub Actions, same proven pattern as DubVault): `build-apk.yml` in this
folder is ready to paste into `.github/workflows/build-apk.yml` of the target
repo. It runs unit tests, builds an **unsigned** release APK with Gradle 8.9
(no wrapper jar needed), and publishes it as a `build-<run>` release. The APK
is then signed with the owner's stable keystore before delivery — no signing
material ever lives in the repo.

Local quality gates (run before first push, 2026-12-22): full kotlinc compile
of all sources against android.jar + AndroidX WebKit 1.12.1 (exit 0), aapt2
compile+link of manifest/resources (exit 0), 16/16 JVM unit tests
(account-store serialisation, preset list, UA policy).

## Credits

Based on MuseDesk by Uki1206 (github.com/Uki1206/muse-desk), MIT License.
Preset list, Warm Folio design language, and smart sign-in UA switching come
from the original; the Android implementation and launcher artwork are new.
