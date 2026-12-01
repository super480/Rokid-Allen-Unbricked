"""Launch the local video player from the authenticated console."""
from pathlib import Path
import subprocess
import threading
import time

from app_store import is_installed
from clock import PACKAGE, _adb_path

CLIP = Path(__file__).resolve().parents[1] / "runtime" / "video" / "pigeonpop.mp4"
DEVICE_DIRECTORY = "/sdcard/RokidClock/videos"
DEVICE_CLIP = DEVICE_DIRECTORY + "/pigeonpop.mp4"
ACTIVITY = PACKAGE + "/cn.rokid.clock.RoundVideoActivity"
_lock = threading.Lock()


def control(engine, action):
    if action not in ("play", "stop"):
        raise ValueError("未知视频操作")
    if action == "play" and not is_installed(engine, "video_play"):
        raise ValueError("请先在应用商店添加视频播放")
    if action == "play" and not is_installed(engine, "clock"):
        raise ValueError("请先启用待机时钟，视频播放共用它的设备端应用")
    config = engine.config
    serial = (config.get("device") or "").strip()
    if not serial:
        raise RuntimeError("若琪尚未连接")
    adb = [str(_adb_path(config)), "-s", serial]

    def run(*args):
        try:
            result = subprocess.run([*adb, *args], capture_output=True, text=True, timeout=25)
        except (OSError, subprocess.TimeoutExpired) as error:
            raise RuntimeError("无法连接若琪，请检查设备后重试") from error
        if result.returncode:
            raise RuntimeError("若琪命令执行失败，请检查设备连接")
        return result.stdout.strip()

    with _lock:
        if action == "play":
            size = run("shell", f"if [ -f {DEVICE_CLIP} ]; then wc -c < {DEVICE_CLIP}; fi")
            if CLIP.is_file() and size != str(CLIP.stat().st_size):
                run("shell", "mkdir", "-p", DEVICE_DIRECTORY)
                temporary = DEVICE_CLIP + ".upload"
                run("push", str(CLIP), temporary)
                run("shell", "mv", temporary, DEVICE_CLIP)
            elif not size.isdigit() and not CLIP.is_file():
                raise RuntimeError("没有找到本地视频，请确认附件已导入")
            run("shell", "input", "keyevent", "224")
            time.sleep(.4)
        args = ["shell", "am", "start", "-W", "-f", "0x20000000", "-n", ACTIVITY]
        if action == "stop":
            args += ["--ez", "stop", "true"]
        reply = run(*args)
        if "Error" in reply or "Exception" in reply or "Status: ok" not in reply:
            raise RuntimeError("若琪播放器未能启动，请检查待机应用版本")
        return {"action": action}
