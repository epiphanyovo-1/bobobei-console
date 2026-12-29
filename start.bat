@echo off
chcp 65001 >nul
cd /d "%~dp0"
title BoboBei Pro Studio

if not exist ".venv\Scripts\python.exe" (
    echo [setup] 首次运行：创建虚拟环境并安装依赖（需要联网）...
    python -m venv .venv
    if errorlevel 1 goto :fail
    ".venv\Scripts\python.exe" -m pip install --upgrade pip --quiet
    ".venv\Scripts\python.exe" -m pip install -r requirements.txt
    if errorlevel 1 goto :fail
)

if "%~1"=="" (
    ".venv\Scripts\python.exe" run.py --mode ble --open-browser
) else (
    ".venv\Scripts\python.exe" run.py %* --open-browser
)
if errorlevel 1 goto :fail
goto :eof

:fail
echo.
echo [错误] 启动失败。可尝试：先运行  .venv\Scripts\python.exe run.py --mode simulate  验证页面。
pause
