# J.A.R.V.I.S. AI Provider & API Setup Guide

J.A.R.V.I.S. uses an **online-only AI brain** (no local/offline models). Every provider credential you enter inside the app is encrypted on-device inside **`EncryptedKeyVault`** using **Android Keystore AES-256-GCM** and never hardcoded in the APK, committed to source code, or written to logs or assistant memory.

---

## First-Launch Onboarding

On first launch, J.A.R.V.I.S. opens the **API Setup** flow automatically (`SettingsSheet` / onboarding wizard):
1. Choose one or more AI providers.
2. Paste your API key (or multiple keys per provider for automatic load balancing and rate-limit fallback).
3. Tap **Save Provider** and **Test Connection** to verify live reachability and latency before returning to the obsidian Home Screen.

> **Budget Tip (`₹0` Start)**: **Google Gemini** (via Google AI Studio), **Groq**, and **OpenRouter** free-tier models provide generous `₹0` free developer tiers. Adding 2+ providers lets `ProviderRouter` fall back automatically if one hits rate limits (`429`) or quota exhaustion (`402`).

---

## Supported Providers & Configuration Reference

| Provider | Default Endpoint | Auth Header | Suggested Free/Default Models |
| :--- | :--- | :--- | :--- |
| **Google Gemini** | `https://generativelanguage.googleapis.com/v1beta` | `x-goog-api-key` | `gemini-2.5-flash`, `gemini-2.5-pro` |
| **Groq** | `https://api.groq.com/openai/v1` | `Authorization: Bearer` | `llama-3.3-70b-versatile`, `llama-3.1-8b-instant` |
| **OpenRouter** | `https://openrouter.ai/api/v1` | `Authorization: Bearer` | `meta-llama/llama-3.3-70b-instruct:free`, `openai/gpt-4o-mini` |
| **OpenAI** | `https://api.openai.com/v1` | `Authorization: Bearer` | `gpt-4o-mini`, `gpt-4o`, `o3-mini` |
| **Anthropic** | `https://api.anthropic.com/v1` | `x-api-key` | `claude-3-5-sonnet-latest`, `claude-3-5-haiku-latest` |
| **xAI / Grok** | `https://api.x.ai/v1` | `Authorization: Bearer` | `grok-2-latest`, `grok-2-vision-1212` |
| **OmniRoute Gateway** | User-configured HTTPS gateway URL | `Authorization: Bearer` | `auto` / configured router profile |
| **Custom OpenAI-Compatible** | User-configured HTTPS base URL | `Authorization: Bearer` | Any OpenAI `/chat/completions`-compatible model ID |

---

## Setting Up OmniRoute (Gateway / Router)

1. Open **Settings -> AI & Routing -> Add Provider -> OmniRoute Gateway**.
2. Enter your **OmniRoute Endpoint URL** (must use `https://` for remote servers; `http://127.0.0.1` / `localhost` is permitted only for local loopback testing per `network_security_config.xml`).
3. Enter your **OmniRoute API Key** (stored encrypted in Android Keystore).
4. Configure **Default Model** (e.g., `auto` or a specific route ID), plus optional **Voice**, **Vision**, and **Reasoning** model overrides.
5. Keep **Enable OmniRoute server-side fallback routing** toggled **ON** (sends `X-OmniRoute-Fallback: true` and `omniroute.fallback = true` alongside client-side `ProviderRouter` fallback).

---

## Multi-Key Pools, Priority & Automatic Fallback

- **Multiple Keys per Provider**: Add backup keys under any provider card (`+ Add Backup Key`). `ProviderRouter` rotates keys round-robin and places throttled/quota-exhausted keys on cooldown automatically:
  - `RATE_LIMIT` (`429`): `30s` key cooldown -> immediate retry on backup key or next priority provider.
  - `QUOTA_EXHAUSTED` (`402` / billing): `5m` key cooldown -> fails over immediately.
  - `SERVICE_ERROR` (`5xx` / `408`): `15s` cooldown -> fails over.
  - `AUTH_ERROR` (`401` / `403`): `10m` cooldown -> fails over to next valid key/provider.
  - `NETWORK_ERROR`: `10s` cooldown -> fails over cleanly with safe redacted message.
- **Model Capabilities**: Check only the capabilities supported by your chosen model (`Chat`, `Voice`, `Vision`, `Reasoning`, `Tools`, `Image Generation`). For image/video questions or Live Camera + Voice, `ProviderRouter` requires an enabled `Vision`-capable route. For **OpenRouter**, if a free/community model rejects native `tools` (`CAPABILITY_MISMATCH`), `ConversationEngine` automatically retries without `tools` and pre-grounds with verified web search results when applicable.
- **Image Generation Model**: Optionally set an **Image Generation Model ID** inside any OpenAI, OpenRouter (`openai/gpt-image-1` or `black-forest-labs/flux.2-pro`), or Google Gemini (`gemini-2.5-flash-image`) provider card and check **Image Generation** (`IMAGE_GENERATION`) to unlock in-chat image creation.
- **Web Search Providers (Tavily & Brave Search)**: Inside **Settings -> AI & Routing -> Web Search Providers**, you can optionally store encrypted **Tavily Search API** and **Brave Search API** keys in `EncryptedKeyVault` (AES-256-GCM) for faster, richer search results and publication dates. Without keys, `WebResearchEngine` continues working at `₹0` cost via DuckDuckGo HTML + Jsoup public extraction.
- **Edit / Disable / Remove Anytime**: Toggle any provider or key ON/OFF, adjust priority (`Up` / `Down`), replace a rotated key, or delete a key/provider permanently (removes ciphertext from `EncryptedKeyVault` and clears in-memory redaction registry).
