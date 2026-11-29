"""Local, on-demand recognition of one hand from a bridge preview frame."""
import io
import os
import json
import math
import select
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

GESTURE_DATA = Path(__file__).resolve().parents[1] / "runtime" / "gestures"
MODEL = Path(os.environ.get("ROKID_GESTURE_MODEL",
                            str(GESTURE_DATA / "hand_landmarker.task"))).expanduser()
LABELS = {
    "Closed_Fist": "握拳",
    "Open_Palm": "张开手掌",
    "Pointing_Up": "食指朝上",
    "Thumb_Down": "拇指朝下",
    "Thumb_Up": "竖大拇指",
    "Victory": "比 V",
    "ILoveYou": "我爱你手势",
    "Salt_Sprinkle": "撒盐",
}
MAX_JPEG = 256 * 1024
_lock = threading.Lock()
_landmarker = None
_last_timestamp = -1
_worker = None
DEFAULT_PYTHON = MODEL.parent / "gesture-venv/bin/python"


def classify_pose(world, image, width, height):
    """Assign a label to 21 landmarks using palm-normalized distances."""
    points = [(point.x, point.y, point.z) for point in world]
    palm = math.dist(points[0], points[9])
    if palm <= 0:
        return "unknown"

    def is_straight(base, threshold):
        finger = points[base:base + 4]
        length = sum(math.dist(a, b) for a, b in zip(finger, finger[1:]))
        return length > 0 and math.dist(finger[0], finger[-1]) > threshold * length

    extended = tuple(
        is_straight(base, .83)
        and math.dist(points[0], points[base + 3]) - math.dist(points[0], points[base + 1]) > .10 * palm
        for base in (5, 9, 13, 17)
    )
    thumb = is_straight(1, .87) and math.dist(points[4], points[5]) > .52 * palm

    def vertical(tip, base):
        dx = (image[tip].x - image[base].x) * width
        dy = (image[tip].y - image[base].y) * height
        palm_pixels = math.hypot((image[9].x - image[0].x) * width,
                                 (image[9].y - image[0].y) * height)
        return dy if abs(dy) > max(abs(dx), .25 * palm_pixels) else 0.

    if all(extended):
        return "Open_Palm"
    if not any(extended):
        thumb_direction = vertical(4, 2) if thumb else 0.
        if thumb_direction < 0:
            return "Thumb_Up"
        if thumb_direction > 0:
            return "Thumb_Down"
        return "Closed_Fist"
    if extended == (True, False, False, False) and vertical(8, 5) < 0:
        return "Pointing_Up"
    if extended == (True, True, False, False) and math.dist(points[8], points[12]) > .22 * palm:
        return "Victory"
    if extended == (True, False, False, True) and thumb:
        return "ILoveYou"
    return "unknown"


class SaltSprinkle:
    """Detect hand movement while the thumb, index and middle fingertips touch."""

    def __init__(self):
        self.anchor = None
        self.previous = None
        self.cooldown = 0

    def update(self, world, image, width, height, timestamp):
        if world is None or self.previous is None or timestamp - self.previous > 380:
            self.anchor = None
        self.previous = timestamp
        if world is None:
            return False

        def distance(a, b):
            return math.dist((world[a].x, world[a].y, world[a].z),
                             (world[b].x, world[b].y, world[b].z))

        palm = distance(0, 9)
        size = math.hypot((image[9].x - image[0].x) * width,
                          (image[9].y - image[0].y) * height)
        pinch_limit = .35 if self.anchor is None else .43
        if palm <= 0 or size < 12 or max(distance(4, 8), distance(4, 12)) > pinch_limit * palm:
            self.anchor = None
            return False

        x, y = image[9].x * width, image[9].y * height
        if self.anchor is None or timestamp - self.anchor[0] > 650:
            self.anchor = timestamp, x, y, size
            return False

        then, start_x, start_y, start_size = self.anchor
        shift = max(abs(x - start_x), abs(y - start_y))
        if timestamp < self.cooldown or timestamp - then < 55 or shift < max(5, .22 * min(size, start_size)):
            return False
        self.anchor = timestamp, x, y, size
        self.cooldown = timestamp + 550
        return True


_sprinkle = SaltSprinkle()


def _recognize_frame(jpeg):
    """Return a stable category ID and a display label. Frames stay in memory."""
    if not MODEL.is_file():
        return {"error": "Mac 尚未安装手势模型"}
    try:
        import mediapipe as mp
        import numpy as np
        from PIL import Image, UnidentifiedImageError
    except ImportError:
        return {"error": "Mac 主机缺少手势识别依赖"}

    if not jpeg or len(jpeg) > MAX_JPEG:
        raise ValueError("手势图片大小无效")
    try:
        with Image.open(io.BytesIO(jpeg), formats=("JPEG",)) as image:
            if image.width > 640 or image.height > 640:
                raise ValueError("手势图片尺寸过大")
            pixels = np.array(image.convert("RGB"))
    except (UnidentifiedImageError, OSError) as error:
        raise ValueError("手势图片无法解码") from error

    global _landmarker, _last_timestamp
    with _lock:
        if _landmarker is None:
            options = mp.tasks.vision.HandLandmarkerOptions(
                base_options=mp.tasks.BaseOptions(
                    model_asset_path=str(MODEL), delegate=mp.tasks.BaseOptions.Delegate.CPU
                ),
                running_mode=mp.tasks.vision.RunningMode.VIDEO,
                num_hands=1,
            )
            _landmarker = mp.tasks.vision.HandLandmarker.create_from_options(options)
        timestamp = max(time.monotonic_ns() // 1_000_000, _last_timestamp + 1)
        _last_timestamp = timestamp
        result = _landmarker.detect_for_video(
            mp.Image(image_format=mp.ImageFormat.SRGB, data=pixels), timestamp
        )

    if not result.hand_landmarks:
        _sprinkle.update(None, None, 0, 0, timestamp)
        return {"gesture": "no_hand", "label": "请把手放在镜头前"}
    image = result.hand_landmarks[0]
    palm_x = min(1., max(0., float(image[9].x)))
    height, width = pixels.shape[:2]
    world = result.hand_world_landmarks[0]
    if _sprinkle.update(world, image, width, height, timestamp):
        category = "Salt_Sprinkle"
    else:
        category = classify_pose(world, image, width, height)
    return {"gesture": category, "label": LABELS.get(category, "看到手了，未识别手势"),
            "palm_x": palm_x, "palm_y": min(1., max(0., float(image[9].y)))}


def recognize(jpeg):
    """Keep native inference failures isolated from the voice bridge."""
    global _worker
    with _lock:
        try:
            if _worker is None or _worker.poll() is not None:
                interpreter = os.environ.get("ROKID_GESTURE_PYTHON")
                if not interpreter:
                    interpreter = str(DEFAULT_PYTHON) if DEFAULT_PYTHON.is_file() else sys.executable
                env = dict(os.environ)
                env.setdefault("MPLCONFIGDIR", str(MODEL.parent / "mpl"))
                _worker = subprocess.Popen(
                    [interpreter, str(Path(__file__).resolve())],
                    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=env,
                )
            _worker.stdin.write(struct.pack(">I", len(jpeg)) + jpeg)
            _worker.stdin.flush()
            if not select.select([_worker.stdout], [], [], 6)[0]:
                raise TimeoutError()
            return json.loads(_worker.stdout.readline())
        except (OSError, ValueError):
            if _worker is not None:
                _worker.kill()
                _worker.wait()
                _worker.stdin.close()
                _worker.stdout.close()
                _worker = None
            return {"error": "Mac 手势识别进程未能返回结果"}


if __name__ == "__main__":
    while (header := sys.stdin.buffer.read(4)):
        size, = struct.unpack(">I", header)
        try:
            response = _recognize_frame(sys.stdin.buffer.read(size))
        except (ValueError, RuntimeError):
            response = {"error": "手势图片或模型无效"}
        print(json.dumps(response), flush=True)
