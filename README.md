# NEF Studio — 尼康 RAW 转 JPEG 工具（Web / Windows EXE / Android APK）

尼康 RAW（`.NEF` / `.NRW`）转 JPEG 工具，支持完整保留 EXIF 拍摄信息、自定义 JPEG 画质与分辨率缩放、批量处理。

## 目录结构

- `app/` & `static/`：Python FastAPI + LibRaw (`rawpy`) + ExifTool 本地网页版源码
- `launcher.py` / `NEF-Studio.spec` / `build_windows.bat`：Windows 单文件 `.exe` 打包配置
- `android-app/`：Android 原生 Kotlin 应用源码（支持多选 `.NEF`/`.NRW`、EXIF 保留、画质/缩放、保存到相册及分享）
- `dist/NEF-Studio.apk`：已编译好的 Android 安装包（可直接发给朋友安装）
- `.github/workflows/build-release.yml`：GitHub Actions 自动构建脚本（自动生成 Windows `.exe` 与 Android `.apk`）

## 1. Android 安装包（APK）

已直接编译生成在：
- `dist/NEF-Studio.apk`

直接发给安卓手机用户安装即可，转换后的 JPEG 会自动保存到系统相册 `Pictures/NEF Studio/` 并支持一键分享。

如需自行重新编译：
```bash
cd android-app
gradle assembleRelease --no-daemon
```

## 2. Windows 可执行文件（EXE）

由于 `rawpy` 包含 Windows 原生 C++ 动态库，`.exe` 需在 Windows 环境下打包，提供两种最简单的方式：

### 方式 A：在 Windows 电脑上双击一键生成
1. 将本项目文件夹拷贝到 Windows 电脑（需已安装 Python 3.10+）
2. 双击运行 **`build_windows.bat`**
3. 打包完成后直接把 **`dist\NEF-Studio.exe`** 发给朋友，朋友无需安装 Python，双击即可在浏览器中使用。

### 方式 B：用 GitHub Actions 云端免费自动构建（无需本地 Windows/Python）
1. 将本项目推送到任意 GitHub 仓库
2. 打开仓库的 **Actions** 页面，运行 **Build Windows EXE & Android APK**
3. 构建完成后在页面底部的 **Artifacts** 中直接下载 `NEF-Studio.exe` 与 `NEF-Studio.apk`。

## 3. 本地直接运行网页版

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --host 127.0.0.1 --port 8000
```
