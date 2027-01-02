"""Desktop launcher for NEF Studio (used by PyInstaller to build NEF-Studio.exe)."""

from __future__ import annotations

import socket
import sys
import threading
import time
import webbrowser

import numpy as np
import uvicorn
from PIL import Image

from app.converter import apply_portrait_studio
from app.main import app


def find_free_port(preferred: int = 8765) -> int:
    for port in (preferred, *range(8766, 8820)):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def open_browser_later(url: str) -> None:
    time.sleep(1.0)
    webbrowser.open(url)


def run_self_test() -> int:
    """Smoke-test bundled native libraries (rawpy, cv2, mediapipe) inside frozen PyInstaller EXE."""
    import cv2  # noqa: F401
    import mediapipe as mp
    import rawpy  # noqa: F401

    dummy = np.full((240, 240, 3), 160, dtype=np.uint8)
    with mp.solutions.face_mesh.FaceMesh(
        static_image_mode=True, max_num_faces=1, refine_landmarks=True
    ) as fm:
        fm.process(dummy)
    out, _ = apply_portrait_studio(Image.fromarray(dummy, mode="RGB"), beauty_level=50, eye_bright=50)
    assert out.size == (240, 240)
    print("NEF Studio v2.0 self-test PASSED (LibRaw + OpenCV + MediaPipe 478 FaceMesh ready).")
    return 0


def main() -> None:
    if "--self-test" in sys.argv:
        raise SystemExit(run_self_test())

    port = find_free_port(8765)
    url = f"http://127.0.0.1:{port}"
    print("=" * 60)
    print("  NEF Studio v2.0 — 尼康 RAW 转 JPEG · 超级美颜工作室")
    print(f"  已启动本地服务：{url}")
    print("  浏览器将自动打开界面；使用完毕后直接关闭此窗口即可退出。")
    print("=" * 60)

    threading.Thread(target=open_browser_later, args=(url,), daemon=True).start()
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="warning")


if __name__ == "__main__":
    main()
