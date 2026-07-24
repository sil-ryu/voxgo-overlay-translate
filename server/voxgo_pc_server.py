"""
Standalone HTTP server exposing PC-side Japanese transcription (faster-whisper, GPU)
and literal English translation (Ollama) to the VoxGo Android app over Tailscale.
This is the high-accuracy tier used whenever the phone can reach this PC; the app
falls back to on-device Vosk + ML Kit whenever it can't.

Requires a checkout of the VoxGo desktop app (https://github.com/ItzKitb/VoxGo or your
own fork) on PYTHONPATH - this script reuses its ASR engine and hallucination filters
rather than duplicating them. See README.md for full setup.

Run with the desktop app's venv:
    .venv\\Scripts\\python.exe voxgo_pc_server.py
"""
import json
import os
import urllib.request
from pathlib import Path

import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse

# Running from source (not the frozen/packaged exe) means voxgo.runtime.dll_paths looks
# for CUDA DLLs relative to the source tree and finds nothing. If you have a packaged
# "full-cuda" build of the desktop app, point VOXGO_CUDA_RUNTIME_DIR at its `_internal`
# folder to reuse its CUDA/cuDNN DLLs instead of duplicating an ~800MB CUDA runtime here.
# Optional: CPU inference still works fine without this, just slower.
_packaged_internal = os.environ.get("VOXGO_CUDA_RUNTIME_DIR", "")
if _packaged_internal:
    _packaged_internal_path = Path(_packaged_internal)
    for _dll_dir in (_packaged_internal_path / "runtime" / "cuda", _packaged_internal_path / "ctranslate2"):
        if _dll_dir.is_dir():
            if hasattr(os, "add_dll_directory"):
                os.add_dll_directory(str(_dll_dir))
            os.environ["PATH"] = str(_dll_dir) + os.pathsep + os.environ.get("PATH", "")

from voxgo.asr.whisper_engine import (
    SpeechRecognizer,
    WhisperConfig,
    is_likely_asr_hallucination,
    _is_repeated_noise_transcript,
)

OLLAMA_URL = "http://127.0.0.1:11434/v1/chat/completions"
OLLAMA_MODEL = "qwen3:4b-instruct"
SERVER_PORT = 8765

# The shared hallucination pattern list (voxgo.asr.whisper_engine.ASR_HALLUCINATION_PATTERNS)
# only covers the desktop app's Chinese/English use case - Whisper's stock filler phrases
# come out in whatever language it's transcribing, so this server (Japanese-only) needs its
# own patterns for the Japanese equivalents of the same classic hallucinations.
JAPANESE_HALLUCINATION_PATTERNS = (
    "ご視聴ありがとうございました",
    "ご視聴ありがとうございます",
    "チャンネル登録",
    "最後までご視聴",
)


def is_hallucinated_transcript(text: str) -> bool:
    normalized = text.strip()
    if not normalized:
        return True
    if is_likely_asr_hallucination(normalized):
        return True
    if _is_repeated_noise_transcript(normalized):
        return True
    return any(pattern in normalized for pattern in JAPANESE_HALLUCINATION_PATTERNS)

# Deliberately NOT the personality-preserving prompt used for Ryu's own replies - the
# friend's speech needs faithful, literal translation for understanding, not creative
# adaptation. Same reasoning as why ML Kit (not the LLM) originally handled this side.
TRANSLATE_SYSTEM_PROMPT = (
    "You are a precise Japanese-to-English translator. Translate the given Japanese "
    "text into natural, accurate English. Preserve the original meaning exactly - do "
    "not add, omit, or embellish anything. Respond with ONLY the English translation, "
    "nothing else - no notes, no quotes, no explanation."
)

app = FastAPI()
recognizer: SpeechRecognizer | None = None


@app.on_event("startup")
def load_model():
    global recognizer
    print("Loading Whisper model (medium, CUDA)...")
    config = WhisperConfig(
        model_size="medium",
        device="cuda",
        compute_type="float16",
        language="ja",
        beam_size=5,
    )
    recognizer = SpeechRecognizer(config)
    recognizer.initialize()
    print(f"Whisper ready: device={recognizer.runtime_device}")


@app.get("/health")
def health():
    return {"status": "ok"}


def translate_to_english(japanese_text: str) -> str:
    payload = {
        "model": OLLAMA_MODEL,
        "messages": [
            {"role": "system", "content": TRANSLATE_SYSTEM_PROMPT},
            {"role": "user", "content": japanese_text},
        ],
        "temperature": 0.2,
    }
    req = urllib.request.Request(
        OLLAMA_URL,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        result = json.loads(resp.read().decode("utf-8"))
    return result["choices"][0]["message"]["content"].strip()


@app.post("/transcribe-translate")
async def transcribe_translate(request: Request):
    """Body is raw 16kHz mono 16-bit PCM audio (same format the phone already
    records for its own on-device Vosk recognizer)."""
    audio_bytes = await request.body()
    if not audio_bytes:
        return JSONResponse({"error": "empty audio"}, status_code=400)

    result = recognizer.transcribe_audio_bytes_with_language(
        audio_bytes, sample_rate=16000, language_override="ja"
    )
    japanese = result.text.strip()
    if is_hallucinated_transcript(japanese):
        # Whisper's classic failure modes on silence/trailing noise: stock filler phrases
        # ("Thank you for watching" and its Japanese equivalents) and repeated-character/
        # repeated-word runs. Report as empty so the phone falls back to its on-device
        # result instead of showing a fabricated line.
        return {"japanese": "", "english": ""}

    try:
        english = translate_to_english(japanese)
    except Exception as e:
        english = f"(translation failed: {e})"

    return {"japanese": japanese, "english": english}


if __name__ == "__main__":
    uvicorn.run(app, host="0.0.0.0", port=SERVER_PORT)
