#!/usr/bin/env python3
"""Generate synthetic 12 MP pictures for the optional flux-photo codec test.

Requires NumPy, Pillow and pillow-heif. The output path must be a new directory.
"""

from __future__ import annotations

import argparse
from pathlib import Path

import numpy as np
import pillow_heif
from PIL import Image


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, type=Path)
    out = parser.parse_args().out
    out.mkdir(parents=True, exist_ok=False)
    pillow_heif.register_heif_opener()

    # Some structure plus high-frequency noise so entropy decoding,
    # resampling and JPEG encoding have meaningful work to do.
    x = np.arange(4032, dtype=np.float32)[None, :]
    y = np.arange(3024, dtype=np.float32)[:, None]
    rgb = np.empty((3024, 4032, 3), dtype=np.uint8)
    rng = np.random.default_rng(45)
    for c in range(3):
        values = (130.0 + 64 * np.sin(x / 400 + y / 1000 + c)
                  + 30 * np.sin(y / 40 + c * 0.23)
                  + rng.normal(0, 13, (3024, 4032)))
        rgb[:, :, c] = values.clip(0, 255).astype(np.uint8)

    image = Image.fromarray(rgb)
    exif = Image.Exif()
    exif[0x0112] = 6
    exif[0x8769] = {0x9003: "2018:10:20 16:15:14"}
    for name, options in [
        ("photo.jpg", {"quality": 91}),
        ("progressive.jpeg", {"quality": 91, "progressive": True}),
        ("photo.webp", {"quality": 88}),
        ("photo.tiff", {}),
        ("photo.png", {"compress_level": 1}),
        ("photo.heic", {"quality": 62, "thumbnails": [512]}),
    ]:
        path = out / name
        image.save(path, exif=exif.tobytes(), **options)
        print(name, path.stat().st_size, "bytes", flush=True)


if __name__ == "__main__":
    main()
