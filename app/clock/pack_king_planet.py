"""Pack rendered RGBA planet frames into the Android standby asset."""
from pathlib import Path
import struct
import sys
from io import BytesIO

from PIL import Image

MAGIC = 0x4B504C31
FRAME_COUNT = 360


def pack(source, output):
    frames = []
    for index in range(1, FRAME_COUNT + 1):
        with Image.open(source / f"{index:04}.png") as native:
            resized = native.resize((432, 324), Image.Resampling.LANCZOS)
            indexed = resized.quantize(colors=256, method=Image.Quantize.FASTOCTREE)
            target = BytesIO()
            indexed.save(target, format="PNG", compress_level=6)
            frames.append(target.getvalue())
    with output.open("wb") as result:
        result.write(struct.pack(f">II{FRAME_COUNT}I", MAGIC, FRAME_COUNT, *(len(f) for f in frames)))
        for frame in frames:
            result.write(frame)


if __name__ == "__main__":
    pack(Path(sys.argv[1]), Path(sys.argv[2]))
