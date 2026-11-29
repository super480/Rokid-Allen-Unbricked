"""Build the interactive snow scene asset from the user's supplied Blender project.

blender --background SOURCE.blend --disable-autoexec --python-exit-code 1 \
    --python app/clock/render_blender_snow.py -- /path/to/python-with-pillow OUTPUT.frames
"""
from pathlib import Path
import struct
import subprocess
import sys
import tempfile

FRAME_COUNT = 600
SOURCE_FRAME_COUNT = 480
OUTPUT_WIDTH = 432
OUTPUT_HEIGHT = 324
MAGIC = 0x534E5733


def pack_frames(frames, output):
    images = [frames / f"{index:04}.png" for index in range(1, FRAME_COUNT + 1)]
    sizes = [image.stat().st_size for image in images]
    if not all(0 < size <= 256 * 1024 for size in sizes):
        raise ValueError("Unexpected rendered PNG size")
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("wb") as archive:
        archive.write(struct.pack(f">II{FRAME_COUNT}I", MAGIC, FRAME_COUNT, *sizes))
        archive.write((frames / "projection.bin").read_bytes())
        for image in images:
            archive.write(image.read_bytes())


def render_frames(frames):
    import bpy
    import math

    scene = bpy.context.scene
    if (scene.frame_start, scene.frame_end) != (1, SOURCE_FRAME_COUNT):
        raise ValueError(f"Expected Blender timeline from frame 1 to {SOURCE_FRAME_COUNT}")
    # Keep settled snow, materials, and light. Android draws falling snow live.
    falling_snow = bpy.data.objects["Falling_Snow_Volume"]
    falling_snow.hide_render = True
    root = falling_snow.parent
    lamp = bpy.data.objects["Lantern_Point_Light"]
    bpy.data.objects["Studio_Floor"].hide_render = True
    bpy.data.objects["Lantern_Volume_Halo"].hide_render = True
    scene.cycles.device = "CPU"
    scene.camera.data.sensor_fit = "VERTICAL"
    scene.camera.data.lens *= .97
    scene.camera.data.shift_y -= .04
    scene.render.resolution_x, scene.render.resolution_y = 544, 408
    scene.render.resolution_percentage = 100
    scene.render.threads_mode = "FIXED"
    scene.render.threads = 8
    scene.render.use_persistent_data = True
    scene.cycles.samples = 6
    scene.cycles.use_denoising = True
    scene.render.image_settings.file_format = "PNG"
    scene.render.film_transparent = True
    scene.render.image_settings.color_mode = "RGBA"
    scene.render.image_settings.compression = 20
    with (frames / "projection.bin").open("wb") as projection:
        for index in range(FRAME_COUNT):
            frame = 1 + index * SOURCE_FRAME_COUNT / FRAME_COUNT
            whole = math.floor(frame)
            scene.frame_set(whole, subframe=frame - whole)
            depsgraph = bpy.context.evaluated_depsgraph_get()
            camera = scene.camera
            matrix = camera.calc_matrix_camera(depsgraph, x=544, y=408)
            matrix = matrix @ camera.matrix_world.inverted() @ root.matrix_world
            light = root.matrix_world.inverted() @ lamp.matrix_world.translation
            projection.write(struct.pack(">15f", *(v for row in (0, 1, 3) for v in matrix[row]), *light))
            scene.render.filepath = str(frames / f"{index + 1:04}.png")
            if not Path(scene.render.filepath).is_file():
                bpy.ops.render.render(write_still=True)
            if index == 0 or (index + 1) % 30 == 0:
                print(f"RENDER_PROGRESS {index + 1}/{FRAME_COUNT}", flush=True)


def pack_palette(source, output):
    from PIL import Image

    with tempfile.TemporaryDirectory(prefix="blender-snow-palette-") as directory:
        folder = Path(directory)
        for index in range(1, FRAME_COUNT + 1):
            name = f"{index:04}.png"
            with Image.open(source / name) as frame:
                resized = frame.resize((OUTPUT_WIDTH, OUTPUT_HEIGHT), Image.Resampling.LANCZOS)
                indexed = resized.quantize(colors=256, method=Image.Quantize.FASTOCTREE)
                indexed.save(folder / name, compress_level=6)
        (folder / "projection.bin").write_bytes((source / "projection.bin").read_bytes())
        pack_frames(folder, output)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--pack-palette":
        pack_palette(Path(sys.argv[2]), Path(sys.argv[3]))
    elif "--" in sys.argv and len(sys.argv) - sys.argv.index("--") == 3:
        python, output = sys.argv[-2:]
        with tempfile.TemporaryDirectory(prefix="blender-snow-") as directory:
            render_frames(Path(directory))
            subprocess.run([python, __file__, "--pack-palette", directory, output], check=True)
    else:
        raise SystemExit("Pass the Python interpreter with Pillow and the output .frames path after --")
