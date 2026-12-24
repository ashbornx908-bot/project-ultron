"""Metallic voice engine for Termux: edge-tts + optional ffmpeg aecho -> termux-tts-speak fallback."""

import shutil
import subprocess
from pathlib import Path

VOICE_MODEL = "en-US-GuyNeural"
AUDIO_OUT = Path.home() / "ultron" / "last_reply.mp3"


async def speak(text: str, metallic: bool = True) -> None:
    clean = text.replace("*", "").replace("`", "").strip()
    if not clean:
        return

    # 1. Primary: edge-tts neural voice + optional metallic filter
    try:
        import edge_tts

        AUDIO_OUT.parent.mkdir(parents=True, exist_ok=True)
        communicate = edge_tts.Communicate(
            clean, voice=VOICE_MODEL, rate="-8%", pitch="-12Hz"
        )
        await communicate.save(str(AUDIO_OUT))

        play_file = AUDIO_OUT
        if metallic and shutil.which("ffmpeg"):
            fx_file = AUDIO_OUT.with_name("last_reply_fx.mp3")
            subprocess.run(
                [
                    "ffmpeg",
                    "-y",
                    "-loglevel",
                    "error",
                    "-i",
                    str(AUDIO_OUT),
                    "-af",
                    "aecho=0.8:0.88:12:0.25,highpass=f=120,lowpass=f=6000",
                    str(fx_file),
                ],
                check=False,
            )
            if fx_file.exists():
                play_file = fx_file

        if shutil.which("termux-media-player"):
            subprocess.run(["termux-media-player", "play", str(play_file)], check=False)
            return
    except Exception:
        pass

    # 2. Fallback: native Termux TTS
    if shutil.which("termux-tts-speak"):
        subprocess.run(["termux-tts-speak", "-r", "0.9", "-p", "0.7", clean], check=False)
        return

    # 3. Last resort: console output
    print(f"[ULTRON-VOICE] {clean}")
