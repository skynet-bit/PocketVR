@echo off
title PocketVR PC Server
cd /d "%~dp0"

where python >nul 2>nul
if errorlevel 1 (
    echo ERROR: Python 3 is not installed or not in PATH.
    echo Download it from https://www.python.org/downloads/
    pause
    exit /b 1
)

echo Checking dependencies (av, pillow)...
python -c "import av, PIL" >nul 2>nul
if errorlevel 1 (
    echo Installing requirements...
    python -m pip install -r requirements.txt
)

echo Starting PocketVR PC Server...
echo Tip: For SteamVR driver forwarding, run:
echo   python pocketvr_server.py --forward-steamvr 127.0.0.1:9946
echo.
python pocketvr_server.py %*
pause
