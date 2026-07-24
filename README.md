# VoxGo Overlay Translate

A floating-overlay Android app for live, continuous Japanese speech translation during
video/voice calls (built for HelloTalk, but works with any call/app). Shows the other
person's speech - original, romaji, and English translation - in a draggable overlay,
and can translate your own typed/spoken English replies into natural Japanese.

Two accuracy tiers, chosen automatically per utterance:

- **PC-connected** (preferred): audio is sent to a small server running on your own PC,
  which transcribes with faster-whisper (GPU) and translates with a local LLM via
  [Ollama](https://ollama.com). Reachable from anywhere via [Tailscale](https://tailscale.com),
  not just your home network.
- **On-device fallback**: a bundled offline [Vosk](https://alphacephei.com/vosk/) model
  (gated by a [Silero VAD](https://github.com/gkonovalov/android-vad) to reject
  noise/silence hallucinations) plus ML Kit translation. Used automatically whenever the
  PC isn't reachable - no crash, no blocking, just lower accuracy.

## Architecture

- `OverlayTranslationService` - foreground service owning the floating overlay window,
  translators, and history.
- `VoskEngineService` - the Vosk recognizer + full Japanese model run in an **isolated
  process** (`android:process=":recognition"`), so a memory-pressure kill of the (large,
  ~1.6GB) model only restarts recognition instead of crashing the whole app. Talks to the
  main process over a `Messenger` IPC; audio blobs cross that boundary via a shared cache
  file (Binder has a ~1MB per-message limit, too small for raw utterance audio).
- `ContinuousJapaneseListener` - the actual Vosk capture loop (mic or `MediaProjection`
  direct-capture for headphone use), VAD gating, and fragment-coalescing.
- `PcTranscriber` - talks to the PC server (`server/voxgo_pc_server.py`) when configured.
- `PersonalityTranslator` - talks to your PC's Ollama for your *own* replies, using a
  personality-preserving prompt (kept deliberately different from the friend-facing
  literal-translation prompt used by the PC server).

## Setup

### 1. Vosk models (on-device fallback)

Download and unzip into `app/src/main/assets/`:

- Small: https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip → `model-ja-small/`
- Full: https://alphacephei.com/vosk/models/vosk-model-ja-0.22.zip → `model-ja-full/`

Each folder needs a `uuid` file (any random UUID string) alongside the model files -
this is required by Vosk's `StorageService.unpack`.

### 2. Tailscale

Install on both your phone and PC, sign into the same account. In the app's PC server
field, use your PC's Tailscale IP (`100.x.x.x`), e.g. `100.101.241.60:11434`.

### 3. Ollama (PC)

Install [Ollama](https://ollama.com), pull a small instruct model (e.g.
`qwen3:4b-instruct`), and make sure it listens on all interfaces so the phone can reach
it:

```
setx OLLAMA_HOST 0.0.0.0:11434
```

### 4. PC transcription server

Requires a checkout of the VoxGo desktop app (for its ASR engine/hallucination
filters) with its own Python venv set up. From that venv:

```
cd server
<path-to-voxgo-desktop-venv>\Scripts\python.exe voxgo_pc_server.py
```

Optional: set `VOXGO_CUDA_RUNTIME_DIR` to a packaged "full-cuda" build's `_internal`
folder to reuse its bundled CUDA/cuDNN DLLs for GPU inference; otherwise it falls back to
CPU automatically.

Open inbound TCP port 8765 in Windows Firewall for this to be reachable from the phone.

### 5. Build the Android app

Standard Gradle/Android Studio build. Needs the Android SDK and a JDK 17+.

## Known limitations

- Headphone (direct-capture) mode only works if the source app doesn't tag its call
  audio as voice-communication, which Android hard-blocks from capture.
- The PC-connected tier requires the PC to be on and the server running; there's no
  auto-start service wrapper yet.
