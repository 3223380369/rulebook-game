@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0\.."
echo ============================================
echo   《守则》Windows EXE 一键打包脚本
echo   生成的文件位于 dist\Rulebook.exe
echo   双击 Rulebook.exe 即可运行游戏服务端
echo ============================================

where python >nul 2>nul
if errorlevel 1 (
    echo [错误] 未找到 python，请先安装 Python 3.10+ 并勾选 Add to PATH
    pause
    exit /b 1
)

if not exist ".venv" (
    python -m venv .venv
)
call ".venv\Scripts\activate.bat"
python -m pip install --upgrade pip
pip install -r requirements.txt pyinstaller
python -m PyInstaller rulebook.spec --clean --noconfirm

if exist "dist\Rulebook.exe" (
    echo.
    echo [成功] EXE 已生成： %cd%\dist\Rulebook.exe
    echo 把 dist\Rulebook.exe 拷到任何 Windows 电脑双击即可（无需安装 Python）。
) else (
    echo [失败] 未生成 EXE，请查看上方报错。
)
pause
