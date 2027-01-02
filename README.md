# NEF Studio v2.0 — 尼康 RAW 转 JPEG · 超级美颜与骨相重塑工作室（Web / Windows EXE / Android APK）

尼康 RAW（`.NEF` / `.NRW`）高精度转 JPEG 工具，支持完整保留 EXIF 拍摄信息（及可选移除 GPS 隐私定位）、自定义 JPEG 画质与分辨率缩放，并内置 **超级美颜 2.0（478 点虹膜级网格商业人像精修 + 薄板样条骨相重塑引擎）**。

## ✨ v2.0.0 超级美颜 2.0 核心特性

1. **双端统一 MediaPipe 478 点（含 10 点虹膜）高精度人脸网格**
   - Windows/Web 端与 Android 原生端统一采用 478 点特征网格，先在 100% 对齐的原图坐标上完成美颜精修，再执行连续几何骨相形变，彻底杜绝假发、刘海、蕾丝手套与眼妆边缘误伤。
2. **三频段归一化卷积磨皮 & 自动祛痘祛瑕（保留真实毛孔质感）**
   - 归一化高斯金字塔卷积（`_norm_blur`）严格只对有效皮肤像素求均值，黑帽/深色眼线/红唇绝不向邻近皮肤晕染黑边或红边；中频柔化肤色斑驳，高频完整保留真实微毛孔与肌肤纹理，拒绝塑料假脸。
3. **泪沟 / 法令纹 / 木偶纹 / 唇周胡青专项隐形**
   - 精准定位泪沟、鼻唇沟（法令纹）、颏唇沟及上唇唇周环带，在提亮阴影凹陷的同时自动补偿上唇青灰冷偏色（`CIE LAB a*` 通道青色阴影），干净不泛灰。
4. **3D 影棚级光影修容（Dodge & Burn）+ 三种肤色美学**
   - T 区鼻梁、鼻尖高光点、面中眼下三角区与下巴立体提亮，鼻侧影与下颌线自然收紧；支持 **清透冷白 / 自然原肤 / 元气红润** 三种肤色质感自由切换。
5. **明眸亮眼 & 水润美唇 + 颈部肤色全身匀亮**
   - 基于 10 点虹膜定位提亮虹膜纹理、加深美瞳边缘环、放大眼神光、净白去红血丝眼白；自动识别张嘴/闭嘴状态柔化唇纹、提亮唇珠水光；自动协同提亮颈部与肩颈裸露肌肤，告别脸白脖子暗。
6. **C2 连续美学心形包络线 & 黄金三庭骨相重塑**
   - 提供 **关闭 / 自然骨相 / 上镜小V脸 / 次元精致** 一键预设及 **瘦脸、小V脸/三庭、灵动大眼（上眼睑提神偏置）、立体瘦鼻/微翘鼻尖** 四项 `0–100%` 独立无级滑块；5 阶环形平滑核滤波配合正则化薄板样条（TPS），下颌线丝滑零凹陷。

## 📦 直接下载（无需安装环境）

- **Android 手机安装包 (`NEF-Studio.apk`)**：`https://github.com/imanewpla/nef-studio/releases/download/v2.0.0/NEF-Studio.apk`
- **Windows 电脑单文件版 (`NEF-Studio.exe`)**：`https://github.com/imanewpla/nef-studio/releases/download/v2.0.0/NEF-Studio.exe`

## 目录结构

- `app/` & `static/`：Python FastAPI + LibRaw (`rawpy`) + OpenCV + MediaPipe 478 点精修引擎与暗房 Web 界面
- `launcher.py` / `NEF-Studio.spec` / `build_windows.bat`：Windows 单文件 `.exe` 启动器与打包配置（支持 `--self-test` 自检）
- `android-app/`：Android 原生 Kotlin 应用源码（MediaPipe Tasks Vision `0.10.14` + 478 点超级美颜 2.0 引擎）
- `.github/workflows/build-release.yml`：GitHub Actions 双端自动编译、自检与 Release 发布流水线

## 本地开发与编译

### Web / Python 端
```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python -m pytest -v
uvicorn app.main:app --host 127.0.0.1 --port 8000
```

### Android APK 编译
```bash
cd android-app
gradle assembleRelease --no-daemon
```
