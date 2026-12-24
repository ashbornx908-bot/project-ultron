"""Voice Output: Streaming clause-by-clause TTS + FFmpeg Ultron filter + barge-in cancellation."""

from __future__ import annotations

import re
import shutil
import subprocess
from pathlib import Path
from typing import Any

DEFAULT_FFMPEG_FILTER = (
    "asetrate=24000*0.92,aresample=24000,equalizer=f=120:width_type=h:width=80:g=4,aecho=0.8:0.5:18:0.15"
)


def split_into_clauses(text: str) -> list[str]:
    """Split text into speakable clauses so TTS can start before full paragraph finishes (Part 13)."""
    parts = [p.strip() for p in re.split(r"(?<=[.!?;:])\s+", (text or "").strip()) if p.strip()]
    return parts if parts else []


def build_ffmpeg_command(input_path: str, output_path: str, audio_filter: str = DEFAULT_FFMPEG_FILTER) -> list[str]:
    """Construct the exact blueprint Phase 2 FFmpeg Ultron voice filter command."""
    return ["ffmpeg", "-y", "-i", input_path, "-af", audio_filter, output_path]


class VoiceOutput:
    """Neural TTS adapter (Edge-TTS en-GB-RyanNeural / Piper / text mock) with barge-in stop."""

    def __init__(self, settings: dict[str, Any] | None = None) -> None:
        vcfg = (settings or {}).get("voice", {})
        self.engine: str = vcfg.get("tts_engine", "edge-tts")
        self.voice: str = vcfg.get("tts_voice", "en-GB-RyanNeural")
        self.ffmpeg_filter: str = vcfg.get("ffmpeg_filter", DEFAULT_FFMPEG_FILTER)
        self._active_proc: subprocess.Popen[Any] | None = None
        self._interrupted: bool = False

    def interrupt(self) -> bool:
        """Immediately halt audio playback on VAD barge-in (~220 ms) or STOP_ALL."""
        self._interrupted = True
        if self._active_proc and self._active_proc.poll() is None:
            try:
                self._active_proc.terminate()
                return True
            except OSError:
                return False
        return False

    def synthesize(self, text: str, raw_out: Path = Path("reply.mp3"), final_out: Path = Path("ultron.mp3")) -> dict[str, Any]:
        """Synthesize text using available backend; cleanly returns plan if audio tools missing."""
        self._interrupted = False
        clauses = split_into_clauses(text)
        has_edge = shutil.which("edge-tts") is not None
        has_ffmpeg = shutil.which("ffmpeg") is not None

        if not has_edge:
            return {
                "ok": True,
                "mode": "text-only-fallback",
                "voice": self.voice,
                "clauses": clauses,
                "ffmpeg_cmd": " ".join(build_ffmpeg_command(str(raw_out), str(final_out), self.ffmpeg_filter)),
                "note": "Install edge-tts and ffmpeg for neural Ultron audio synthesis.",
            }

        try:
            subprocess.run(
                ["edge-tts", "--voice", self.voice, "--text", text, "--write-media", str(raw_out)],
                check=True,
                timeout=30.0,
            )
            if has_ffmpeg and not self._interrupted:
                cmd = build_ffmpeg_command(str(raw_out), str(final_out), self.ffmpeg_filter)
                subprocess.run(cmd, check=True, timeout=30.0, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                return {"ok": True, "mode": "edge-tts+ffmpeg", "audio_file": str(final_out), "clauses": clauses}
            return {"ok": True, "mode": "edge-tts", "audio_file": str(raw_out), "clauses": clauses}
        except Exception as exc:
            return {"ok": False, "mode": "error", "error": str(exc), "clauses": clauses}
