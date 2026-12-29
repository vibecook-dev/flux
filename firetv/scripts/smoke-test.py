#!/usr/bin/env python3
"""Run the Kotlin client core against a disposable, loopback-only Flux server."""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import uuid
from xml.etree import ElementTree

PROJECT = Path(__file__).resolve().parents[1]
RESULT = "core/build/test-results/test/TEST-dev.vibecook.flux.core.LiveServerTest.xml"
FFMPEG = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin"]


def fixtures(root):
    films = root / "Films"
    episode = root / "Shows/Afterglow/Season 01/Afterglow S01E01.mkv"
    videos = root / "Videos/Day & Night"
    for folder in (films, episode.parent, videos):
        folder.mkdir(parents=True)

    clip = films / "Solstice (2020).mp4"
    subprocess.run(FFMPEG + [
        "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=24:duration=18",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=18",
        "-c:v", "libx264", "-preset", "ultrafast", "-g", "144",
        "-c:a", "aac", "-metadata:s:a:0", "language=eng", "-movflags", "+faststart", clip,
    ], check=True)
    captions = clip.with_suffix(".en.srt")
    captions.write_text("1\n00:00:01,000 --> 00:00:02,000\nSunrise\n\n", encoding="utf-8")

    # Two caption tracks of one name, and a second audio track.
    subprocess.run(FFMPEG + [
        "-i", clip, "-f", "lavfi", "-i", "sine=frequency=880:duration=18", "-i", captions, "-i", captions,
        "-map", "0:v", "-map", "0:a", "-map", "1:a", "-map", "2:s", "-map", "3:s",
        "-c", "copy", "-c:a:1", "aac", "-c:s", "srt",
        "-metadata:s:a:1", "language=fra", "-metadata:s:s:0", "language=eng", "-metadata:s:s:1", "language=eng",
        episode,
    ], check=True)
    # Matroska written to a pipe has no index.
    with open(films / "Equinox (2021).mkv", "wb") as unseekable:
        subprocess.run(FFMPEG + ["-i", clip, "-c", "copy", "-f", "matroska", "-"], check=True, stdout=unseekable)
    subprocess.run(FFMPEG + [
        "-i", clip, "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=error", "-c:a", "copy",
        films / "Perihelion (2022).mkv",
    ], check=True)
    subprocess.run(FFMPEG + ["-i", clip, "-map", "0:a", "-c", "copy", films / "Radio (2023).mp4"], check=True)
    for number in range(1, 62):
        shutil.copyfile(clip, videos / f"Sunrise {number:02}.mp4")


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


def run(binary, gradle, root):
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
                [gradle, "--console=plain", "-p", "core", "test", "--tests", "*LiveServerTest"],
                cwd=PROJECT,
                env={**os.environ, "FLUX_SMOKE_NAME": name, "FLUX_SMOKE_LINK": origin + link.group()},
                check=True,
            )
            # Without a server the test skips itself, which Gradle calls a success.
            result = ElementTree.parse(PROJECT / RESULT).getroot()
            if (result.get("tests"), result.get("skipped")) != ("1", "0"):
                raise RuntimeError("The live server test did not run")
            print(f"Played against Flux at {origin} in {result.get('time')} s")
        finally:
            server.terminate()
            try:
                server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                server.kill()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("server", type=Path, help="path to the flux-server binary")
    parser.add_argument("--gradle", default="./gradlew", help="Gradle command to use instead of the wrapper")
    args = parser.parse_args()
    # Python skips every `finally` on SIGTERM, which would leave the server running.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    with tempfile.TemporaryDirectory(prefix="flux-smoke-") as directory:
        run(args.server.resolve(strict=True), args.gradle, Path(directory))
