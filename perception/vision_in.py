"""Perception: Consent-based camera capture, 1024px resize, OCR & VLM wrapper (Part 8, Phase 7)."""

from __future__ import annotations

import shutil
import subprocess
from pathlib import Path
from typing import Any

from core.safety import wrap_untrusted_data

try:
    from PIL import Image  # type: ignore

    _HAS_PIL = True
except ImportError:
    _HAS_PIL = False


def resize_image_max_width(image_path: Path, max_width: int = 1024, quality: int = 85) -> dict[str, Any]:
    """Resize image to <= max_width px JPEG to save bandwidth & memory (Part 8 & 13)."""
    if not image_path.exists():
        raise FileNotFoundError(f"Image not found: {image_path}")
    if not _HAS_PIL:
        return {"ok": False, "error": "Pillow not installed; cannot resize image.", "path": str(image_path)}

    with Image.open(image_path) as img:
        orig_size = img.size
        img = img.convert("RGB")
        if img.width > max_width:
            ratio = max_width / float(img.width)
            new_h = max(1, int(img.height * ratio))
            img = img.resize((max_width, new_h), Image.Resampling.LANCZOS)
        out_path = image_path.with_suffix(".resized.jpg")
        img.save(out_path, format="JPEG", quality=quality)
        return {
            "ok": True,
            "path": str(out_path),
            "original_size": list(orig_size),
            "resized_size": list(img.size),
            "bytes": out_path.stat().st_size,
        }


def extract_ocr_text(image_path: Path) -> dict[str, Any]:
    """Extract text via pytesseract/tesseract CLI and wrap in <external_data> delimiters (SEC-01)."""
    if not image_path.exists():
        return {"ok": False, "error": f"Image not found: {image_path}"}

    raw_text = ""
    backend = "none"
    try:
        import pytesseract  # type: ignore
        from PIL import Image  # type: ignore

        raw_text = pytesseract.image_to_string(Image.open(image_path)).strip()
        backend = "pytesseract"
    except Exception:
        if shutil.which("tesseract"):
            try:
                raw_text = subprocess.check_output(
                    ["tesseract", str(image_path), "stdout"],
                    text=True,
                    timeout=15.0,
                ).strip()
                backend = "tesseract-cli"
            except Exception as exc:
                return {"ok": False, "backend": "tesseract-cli", "error": str(exc)}
        else:
            return {
                "ok": False,
                "backend": "unavailable",
                "error": "No OCR engine installed (install tesseract-ocr / pytesseract or paddleocr).",
            }

    return {
        "ok": True,
        "backend": backend,
        "text": wrap_untrusted_data(raw_text, source="ocr"),
        "chars": len(raw_text),
    }


def capture_camera_photo(output_path: Path = Path("/tmp/eye.jpg"), consent_granted: bool = False) -> dict[str, Any]:
    """Consent-based on-demand snapshot via Termux:API (Part 8, Phase 7)."""
    if not consent_granted:
        return {
            "ok": False,
            "error": "Explicit user consent is required before accessing the camera.",
        }
    if not shutil.which("termux-camera-photo"):
        return {
            "ok": False,
            "error": "termux-camera-photo not available on this host.",
        }
    try:
        subprocess.run(
            ["termux-camera-photo", "-c", "0", str(output_path)],
            check=True,
            timeout=15.0,
        )
        return resize_image_max_width(output_path)
    except Exception as exc:
        return {"ok": False, "error": str(exc)}
