#!/usr/bin/env python3
"""Run the Swift client against a disposable, loopback-only Flux server."""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import uuid


def fixtures(root):
    movie = root / "Films/Solstice (2020).mp4"
    episode = root / "Shows/Afterglow/Season 01/Afterglow S01E01.mkv"
    videos = root / "Videos/Day & Night"
    photos = root / "Pictures/Day & Night"
    roll = root / "Camera/Weekend"
    for folder in (movie.parent, episode.parent, videos, photos, roll):
        folder.mkdir(parents=True)

    photo = Path(__file__).resolve().parents[2] / "crates/flux-photo/tests/rotated.jpg"
    for number in range(1, 102):
        shutil.copyfile(photo, photos / f"View {number}.jpg")

    ffmpeg = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin"]
    subprocess.run(ffmpeg + [
        "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24:duration=18",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=18",
        "-c:v", "libx264", "-preset", "ultrafast", "-g", "144",
        "-c:a", "aac", "-metadata:s:a:0", "language=eng", "-movflags", "+faststart", movie,
    ], check=True)
    movie.with_suffix(".en.srt").write_text(
        "1\n00:00:01,000 --> 00:00:02,000\nSunrise\n\n", encoding="utf-8"
    )
    subprocess.run(ffmpeg + [
        "-i", movie, "-f", "lavfi", "-i", "sine=frequency=880:duration=18",
        "-map", "0:v", "-map", "0:a", "-map", "1:a", "-c", "copy",
        "-c:a:1", "aac", "-metadata:s:a:1", "language=fra", episode,
    ], check=True)
    shutil.copyfile(movie, videos / "Dawn.mp4")
    shutil.copyfile(photo, roll / "Still.jpg")
    # Cross a full 96-tile window in both the mixed gallery and a subfolder.
    yearbook = roll.parent / "Yearbook"
    yearbook.mkdir()
    for number in range(1, 100):
        shutil.copyfile(photo, yearbook / f"Yearbook {number}.jpg")
    subprocess.run(ffmpeg + ["-i", movie, "-c", "copy", "-metadata", "creation_time=2024-02-01T00:00:00Z",
                             roll / "Clip.mp4"], check=True)
    for number in range(1, 61):
        shutil.copyfile(movie, videos / f"Sunrise {number:02}.mp4")


def wait_for_server(server, data):
    info = data / "server.json"
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        if server.poll() is not None:
            raise RuntimeError(f"Flux exited during startup ({server.returncode})")
        if info.exists():
            state = json.loads(info.read_text(encoding="utf-8"))
            if state["pid"] != server.pid or not re.fullmatch(r"http://127\.0\.0\.1:\d+", state["url"]):
                raise RuntimeError("Unexpected smoke-test server")
            return state["url"]
        time.sleep(0.1)
    raise TimeoutError("Flux did not start within 45 seconds")


def run(binary, root):
    fixtures(root)
    data = root / "data"
    name = f"smoke-{uuid.uuid4()}"
    # Ignore local FLUX_* settings, config files, and any existing server.
    env = {"PATH": os.environ["PATH"], "HOME": str(root)}
    command = [
        binary, "--bind", "127.0.0.1", "--port", "0", "--name", name,
        "--localhost-role", "none", "--data-dir", data, "--no-watch", "--no-jobs",
        "--tailnet", "off", "--update-check=false", "--video-encoder", "libx264", "--log", "warn",
        "--library", f"Films:movies:{root / 'Films'}",
        "--library", f"Shows:shows:{root / 'Shows'}",
        "--library", f"Videos:videos:{root / 'Videos'}",
        "--library", f"Pictures:photos:{root / 'Pictures'}",
        "--library", f"Camera:photos_videos:{root / 'Camera'}",
    ]
    with subprocess.Popen(command, cwd=root, env=env) as server:
        try:
            origin = wait_for_server(server, data)
            output = subprocess.check_output(
                [binary, "owner-link", "--data-dir", data, "--port", "0"],
                cwd=root, env=env, text=True, timeout=20,
            )
            link = re.search(r"/own#[a-zA-Z0-9_-]+", output)
            if not link:
                raise RuntimeError("Flux did not return an owner link")
            subprocess.run(
                ["swift", "test", "--filter", "LiveServerTests"],
                cwd=Path(__file__).resolve().parents[1],
                env={**os.environ, "FLUX_SMOKE_NAME": name, "FLUX_SMOKE_LINK": origin + link.group()},
                check=True,
            )
        finally:
            server.terminate()
            try:
                server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                server.kill()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("server", type=Path, help="path to the flux-server binary")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="flux-smoke-") as directory:
        run(args.server.resolve(strict=True), Path(directory))
