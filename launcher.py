"""Desktop launcher for NEF Studio (used by PyInstaller to build NEF-Studio.exe)."""

from __future__ import annotations

import socket
import threading
import time
import webbrowser

import uvicorn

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


def main() -> None:
    port = find_free_port(8765)
    url = f"http://127.0.0.1:{port}"
    print("=" * 56)
    print("  NEF Studio — 尼康 RAW (.NEF / .NRW) 转 JPEG 工具")
    print(f"  已启动本地服务：{url}")
    print("  浏览器将自动打开界面；使用完毕后直接关闭此窗口即可退出。")
    print("=" * 56)

    threading.Thread(target=open_browser_later, args=(url,), daemon=True).start()
    uvicorn.run(app, host="127.0.0.1", port=port, log_level="warning")


if __name__ == "__main__":
    main()
