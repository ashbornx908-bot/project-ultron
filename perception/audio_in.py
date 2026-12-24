"""Perception: Audio input, energy VAD (hangover 700ms, barge-in 220ms), STT & consent speaker ID."""

from __future__ import annotations

import hashlib
import math
import shutil
import struct
import subprocess
from dataclasses import dataclass
from typing import Any


@dataclass
class VADConfig:
    sample_rate: int = 16000
    energy_threshold: float = 0.015
    trailing_silence_ms: int = 700  # Blueprint Appendix B fix (650-800 ms)
    barge_in_debounce_ms: int = 220  # Blueprint Part 3


class EnergyVAD:
    """Simple streaming RMS Voice Activity Detector with barge-in debounce."""

    def __init__(self, config: VADConfig | None = None) -> None:
        self.cfg = config or VADConfig()
        self._voiced_ms: float = 0.0
        self._silence_ms: float = 0.0
        self.speaking: bool = False

    @staticmethod
    def rms_energy(pcm16_bytes: bytes) -> float:
        if len(pcm16_bytes) < 2:
            return 0.0
        count = len(pcm16_bytes) // 2
        samples = struct.unpack(f"<{count}h", pcm16_bytes[: count * 2])
        sq_sum = sum((s / 32768.0) ** 2 for s in samples)
        return math.sqrt(sq_sum / count)

    def process_frame(self, pcm16_bytes: bytes, frame_ms: float = 20.0) -> dict[str, Any]:
        energy = self.rms_energy(pcm16_bytes)
        is_voice = energy >= self.cfg.energy_threshold
        barge_in = False
        utterance_end = False

        if is_voice:
            self._voiced_ms += frame_ms
            self._silence_ms = 0.0
            if not self.speaking and self._voiced_ms >= self.cfg.barge_in_debounce_ms:
                self.speaking = True
                barge_in = True
        else:
            self._silence_ms += frame_ms
            if not self.speaking:
                self._voiced_ms = 0.0
            elif self._silence_ms >= self.cfg.trailing_silence_ms:
                self.speaking = False
                self._voiced_ms = 0.0
                utterance_end = True

        return {
            "energy": round(energy, 4),
            "is_voice": is_voice,
            "speaking": self.speaking,
            "barge_in": barge_in,
            "utterance_end": utterance_end,
        }


class ConsentSpeakerRegistry:
    """Stores voiceprints ONLY with explicit consent as salted SHA-256 hashes (Part 3)."""

    def __init__(self) -> None:
        self._enrolled: dict[str, str] = {}

    def enroll(self, name: str, embedding_vector: list[float], consent_granted: bool) -> str:
        if not consent_granted:
            raise PermissionError("Explicit user consent is required to enroll a speaker voiceprint.")
        payload = ",".join(f"{v:.4f}" for v in embedding_vector)
        digest = hashlib.sha256(f"ultron-vp:{name.lower()}:{payload}".encode("utf-8")).hexdigest()
        self._enrolled[name] = digest
        return digest

    def is_enrolled(self, name: str) -> bool:
        return name in self._enrolled


class AudioInputPipeline:
    """Unified STT interface supporting Termux STT, faster-whisper, or mock fallback."""

    def __init__(self, settings: dict[str, Any] | None = None) -> None:
        vcfg = (settings or {}).get("voice", {})
        self.vad = EnergyVAD(
            VADConfig(
                trailing_silence_ms=int(vcfg.get("vad_trailing_silence_ms", 700)),
                barge_in_debounce_ms=int(vcfg.get("barge_in_debounce_ms", 220)),
            )
        )
        self.speakers = ConsentSpeakerRegistry()

    def available_backend(self) -> str:
        if shutil.which("termux-speech-to-text"):
            return "termux-stt"
        try:
            import faster_whisper  # type: ignore  # noqa: F401

            return "faster-whisper"
        except ImportError:
            return "text-fallback"

    def listen_once(self) -> dict[str, Any]:
        backend = self.available_backend()
        if backend == "termux-stt":
            try:
                out = subprocess.check_output(["termux-speech-to-text"], text=True, timeout=20.0).strip()
                return {"ok": True, "backend": backend, "text": out}
            except Exception as exc:
                return {"ok": False, "backend": backend, "error": str(exc)}
        return {
            "ok": False,
            "backend": backend,
            "text": "",
            "note": "No hardware mic STT backend installed; use text input or install faster-whisper / Termux:API.",
        }
