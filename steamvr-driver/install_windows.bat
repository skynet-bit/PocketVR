@echo off
title PocketVR SteamVR Driver Installer
set "DRIVER_DIR=%~dp0"
if "%DRIVER_DIR:~-1%"=="\" set "DRIVER_DIR=%DRIVER_DIR:~0,-1%"

set "VRPATHREG="
for %%P in (
    "%ProgramFiles(x86)%\Steam\steamapps\common\SteamVR\bin\win64\vrpathreg.exe"
    "%ProgramFiles%\Steam\steamapps\common\SteamVR\bin\win64\vrpathreg.exe"
    "C:\Steam\steamapps\common\SteamVR\bin\win64\vrpathreg.exe"
) do (
    if exist %%P set "VRPATHREG=%%~P"
)

if "%VRPATHREG%"=="" (
    echo Could not find SteamVR vrpathreg.exe automatically.
    echo Run manually:
    echo   "C:\path\to\SteamVR\bin\win64\vrpathreg.exe" adddriver "%DRIVER_DIR%"
    pause
    exit /b 1
)

echo Registering PocketVR driver with SteamVR:
echo   "%VRPATHREG%" adddriver "%DRIVER_DIR%"
"%VRPATHREG%" adddriver "%DRIVER_DIR%"
echo Done! Restart SteamVR to load PocketVR.
pause
