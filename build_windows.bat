@echo off
chcp 65001 >nul
echo ====================================================
echo   NEF Studio - Windows EXE 一键打包脚本
echo ====================================================

python --version >nul 2>&1
if errorlevel 1 (
    echo [错误] 未检测到 Python，请先安装 Python 3.10+ (https://www.python.org)
    pause
    exit /b 1
)

if not exist .venv-win (
    echo [1/3] 创建虚拟环境...
    python -m venv .venv-win
)

echo [2/3] 安装依赖与 PyInstaller...
.venv-win\Scripts\pip.exe install --upgrade pip
.venv-win\Scripts\pip.exe install -r requirements.txt pyinstaller

echo [3/3] 打包单文件 NEF-Studio.exe...
.venv-win\Scripts\pyinstaller.exe --clean --noconfirm NEF-Studio.spec

if exist dist\NEF-Studio.exe (
    echo.
    echo [完成] 已生成: dist\NEF-Studio.exe
    echo 可直接将 dist\NEF-Studio.exe 发给朋友，双击即可运行！
) else (
    echo [失败] 打包未成功，请检查上方错误信息。
)
pause
