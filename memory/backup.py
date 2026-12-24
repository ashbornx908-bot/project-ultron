"""Encrypted backup & verified restore for ultron.db and config/ (Part 7, SEC-07).

Uses AES-256-GCM with PBKDF2-HMAC-SHA256 key derivation via `cryptography` when
available, writing versioned tar.gz archives with SHA-256 integrity manifest.
"""

from __future__ import annotations

import base64
import hashlib
import io
import json
import os
import secrets
import tarfile
import time
from pathlib import Path
from typing import Any

try:
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

    _HAS_CRYPTO = True
except ImportError:
    _HAS_CRYPTO = False

MAGIC = b"ULTRONBK1"


def _derive_key(passphrase: str, salt: bytes) -> bytes:
    kdf = PBKDF2HMAC(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt,
        iterations=200_000,
    )
    return kdf.derive(passphrase.encode("utf-8"))


def create_encrypted_backup(
    db_path: Path,
    config_dir: Path,
    backup_dir: Path,
    passphrase: str | None = None,
) -> dict[str, Any]:
    """Bundle ultron.db and config/ into an encrypted AES-256-GCM archive."""
    pw = (passphrase or os.getenv("ULTRON_BACKUP_PASSPHRASE", "")).strip()
    if not pw:
        # Refuse silent weak key if caller didn't configure one; require explicit passphrase or dev flag
        raise ValueError("Set ULTRON_BACKUP_PASSPHRASE in .env or pass passphrase explicitly.")
    if not _HAS_CRYPTO:
        raise RuntimeError("Install 'cryptography' for AES-256-GCM encrypted backups.")

    backup_dir.mkdir(parents=True, exist_ok=True)
    buf = io.BytesIO()
    included: list[str] = []
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        if db_path.exists():
            tar.add(str(db_path), arcname=f"memory/{db_path.name}")
            included.append(f"memory/{db_path.name}")
        if config_dir.exists():
            for f in sorted(config_dir.rglob("*")):
                if f.is_file():
                    arc = f"config/{f.relative_to(config_dir)}"
                    tar.add(str(f), arcname=arc)
                    included.append(arc)

    plaintext = buf.getvalue()
    sha256_plain = hashlib.sha256(plaintext).hexdigest()

    salt = secrets.token_bytes(16)
    nonce = secrets.token_bytes(12)
    key = _derive_key(pw, salt)
    ciphertext = AESGCM(key).encrypt(nonce, plaintext, MAGIC)

    stamp = time.strftime("%Y%m%d_%H%M%S")
    out_file = backup_dir / f"ultron_backup_{stamp}.ubk"
    out_file.write_bytes(MAGIC + salt + nonce + ciphertext)

    manifest = {
        "backup_file": str(out_file),
        "created_at": time.time(),
        "included_files": included,
        "plaintext_sha256": sha256_plain,
        "encrypted_bytes": out_file.stat().st_size,
        "cipher": "AES-256-GCM + PBKDF2-SHA256",
    }
    manifest_file = out_file.with_suffix(".manifest.json")
    manifest_file.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    return manifest


def restore_encrypted_backup(
    backup_file: Path,
    restore_dir: Path,
    passphrase: str | None = None,
) -> dict[str, Any]:
    """Decrypt and safely extract a .ubk archive with path-traversal protection."""
    pw = (passphrase or os.getenv("ULTRON_BACKUP_PASSPHRASE", "")).strip()
    if not pw:
        raise ValueError("Passphrase required to restore encrypted backup.")
    if not _HAS_CRYPTO:
        raise RuntimeError("Install 'cryptography' to restore AES-256-GCM backups.")

    blob = backup_file.read_bytes()
    if not blob.startswith(MAGIC) or len(blob) < len(MAGIC) + 28:
        raise ValueError("Invalid backup archive header.")

    offset = len(MAGIC)
    salt = blob[offset : offset + 16]
    nonce = blob[offset + 16 : offset + 28]
    ciphertext = blob[offset + 28 :]

    key = _derive_key(pw, salt)
    plaintext = AESGCM(key).decrypt(nonce, ciphertext, MAGIC)
    actual_sha = hashlib.sha256(plaintext).hexdigest()

    restore_dir.mkdir(parents=True, exist_ok=True)
    target_root = restore_dir.resolve()
    extracted: list[str] = []
    with tarfile.open(fileobj=io.BytesIO(plaintext), mode="r:gz") as tar:
        for member in tar.getmembers():
            dest = (target_root / member.name).resolve()
            if dest != target_root and target_root not in dest.parents:
                raise PermissionError(f"Unsafe path in backup archive: {member.name}")
            if member.isfile():
                dest.parent.mkdir(parents=True, exist_ok=True)
                src = tar.extractfile(member)
                if src:
                    dest.write_bytes(src.read())
                    extracted.append(member.name)

    return {
        "restored_to": str(target_root),
        "extracted_files": extracted,
        "plaintext_sha256": actual_sha,
    }
