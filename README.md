# Android AI Samples

Official sample applications and developer tools for building Generative AI experiences on Android with on-device **ML Kit GenAI** (Gemini Nano), **Firebase AI Logic**, **Jetpack A2UI**, and **AppFunctions**.

| Sample | Focus | Key APIs & Stack | Code |
| :--- | :--- | :--- | :--- |
| **JetPacker** | End-to-end AI travel companion app | ML Kit GenAI (Prompt, Speech, Translation, Embedding, agentic workflows), Firebase AI Logic, Jetpack A2UI, Google ADK, AppFunctions, AppSearch | [jetpacker/](jetpacker/) |
| **Android AI Sample Catalog** | Focused, single-purpose AI samples | Gemini via Firebase AI Logic (Chat, Multimodal, Video, Live API, Image Gen), ML Kit GenAI (Summarization, Rewriting, Image Description), Hybrid Inference | [ai-sample-catalog/](ai-sample-catalog/) |

---

## Samples

### JetPacker

<p align="center">
  <img src="jetpacker/screenshots/jetpacker_showcase_1440.png" alt="JetPacker screenshots showing Upcoming Trips, Trip Itinerary with Gemini Nano summary, Hotel Support Chat with real-time translation, and Flight Details" width="100%" />
</p>

A full multi-module travel planner built with Jetpack Compose, Hilt, and Room that pairs on-device inference with cloud and agentic workflows:

- **On-device AI with ML Kit GenAI & Gemini Nano:** Generates trip summaries and daily themes, transcribes voice notes, parses expense receipts, translates hotel support chat in real time, and runs an on-device Travel Assistant with Room DAO tool binding and persisted session history.
- **Cloud & hybrid inference with Firebase AI Logic:** Grounds the museum assistant with Google Search, Maps, and URL context, and drafts trip reviews using on-device inference with cloud fallback.
- **Agent-driven UI with Jetpack A2UI & Google ADK:** Streams interactive booking cards over SSE from a Python FastAPI + Google ADK multi-agent backend ([jetpacker/server/](jetpacker/server/)).
- **Android system integration:** Exposes travel actions and queries to the system via `androidx.appfunctions` and indexes tickets, boarding passes, and receipts in a multimodal AppSearch document vault.

Explore the [JetPacker guide](jetpacker/README.md) and [architecture overview](ARCHITECTURE.md).

---

### Android AI Sample Catalog

<p align="center">
  <img src="https://developer.android.com/static/ai/assets/images/ai_catalog_screenshot_1440.png" alt="Android AI Sample Catalog screenshots showing sample list, Imagen image generation, on-device summarization, and Gemini Nano image description" width="100%" />
</p>

A standalone showcase app housing self-contained samples designed to demonstrate individual AI capabilities in isolation:

- **Cloud Gemini & Multimodal (Firebase AI Logic):** Gemini Chatbot, Multimodal prompting, Video Summarization, Video Metadata Creation, Gemini Image Chat (Nano Banana), Magic Selfie, and a voice-driven Gemini Live API To-Do app.
- **On-device Gemini Nano (ML Kit GenAI):** Summarization, Image Description, and Writing Assistance.
- **Hybrid Inference:** Automatic cloud fallback when on-device Gemini Nano is unavailable.

Explore the [Android AI Sample Catalog guide](ai-sample-catalog/README.md) or browse individual samples in [ai-sample-catalog/samples/](ai-sample-catalog/samples/).

---

## Getting started

### Prerequisites

- **Android Studio** with an Android SDK configured (`minSdk` 26+; Android 16 / API 36+ device recommended for AppFunctions and on-device Gemini Nano features).
- A **Firebase project** with the **Firebase AI Logic API** enabled for cloud and hybrid samples.

### Running JetPacker

1. Open [jetpacker/android/](jetpacker/android/) in Android Studio.
2. Copy `local.properties.example` to `local.properties` and add your `google-services.json` under `jetpacker/android/app/` (see [jetpacker/README.md](jetpacker/README.md) for App Check and optional ADK backend setup).
3. Build and run the `:app` configuration, or run `./gradlew :app:assembleDebug` from `jetpacker/android/`.

### Running the Android AI Sample Catalog

1. Open [ai-sample-catalog/](ai-sample-catalog/) in Android Studio.
2. Connect the app to your Firebase project by placing `google-services.json` in `ai-sample-catalog/app/` (see [ai-sample-catalog/README.md](ai-sample-catalog/README.md)).
3. Sync and run the `app` configuration.

---

## Issues, contributions, and license

- Report bugs or sample requests via [GitHub Issues](https://github.com/android/ai-samples/issues), noting which sample (`jetpacker` or `ai-sample-catalog`) you are referring to.
- Check individual sample directories for contribution notes and license headers (Apache License 2.0).
