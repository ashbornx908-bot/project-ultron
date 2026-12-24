"""Play local music or video by partial name in Termux, with Spotify / YouTube / YT Music fallback."""

import os
import subprocess
import sys
from pathlib import Path
from urllib.parse import quote_plus

SEARCH_DIRS = [
    Path.home() / "storage" / "music",
    Path.home() / "storage" / "movies",
    Path.home() / "storage" / "downloads",
]
AUDIO_EXT = {".mp3", ".m4a", ".wav", ".ogg", ".flac"}
VIDEO_EXT = {".mp4", ".mkv", ".webm", ".avi", ".mov"}


def find_local_media(query: str, mode: str = "any"):
    q = query.lower().strip()
    exts = AUDIO_EXT if mode == "music" else VIDEO_EXT if mode == "video" else (AUDIO_EXT | VIDEO_EXT)
    for folder in SEARCH_DIRS:
        if not folder.exists():
            continue
        for root, _, files in os.walk(folder):
            for fname in files:
                p = Path(root) / fname
                if p.suffix.lower() in exts and q in fname.lower():
                    return p
    return None


def play_online(query: str, mode: str = "music") -> None:
    encoded = quote_plus(query)
    if mode == "video":
        url = f"https://www.youtube.com/results?search_query={encoded}"
    elif mode == "ytmusic":
        url = f"https://music.youtube.com/search?q={encoded}"
    else:
        url = f"https://open.spotify.com/search/{encoded}"
    print(f"[ONLINE] Opening {mode} search for: {query}")
    subprocess.run(["termux-open-url", url], check=False)


def main() -> None:
    if len(sys.argv) < 2:
        print("Usage: python play_by_name.py [music|video|ytmusic|spotify] <name>")
        return
    first = sys.argv[1].lower()
    if first in ("music", "video", "ytmusic", "spotify"):
        mode = first
        query = " ".join(sys.argv[2:])
    else:
        mode = "any"
        query = " ".join(sys.argv[1:])

    if not query.strip():
        print("Please provide a song or video name.")
        return

    if mode in ("ytmusic", "spotify"):
        play_online(query, mode)
        return

    match = find_local_media(query, mode)
    if match:
        print(f"[LOCAL] Playing: {match.name}")
        if match.suffix.lower() in AUDIO_EXT:
            subprocess.run(["termux-media-player", "play", str(match)], check=False)
        else:
            subprocess.run(["termux-open", "--content-type", "video", str(match)], check=False)
    else:
        play_online(query, "video" if mode == "video" else "music")


if __name__ == "__main__":
    main()
