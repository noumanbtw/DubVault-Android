@echo off
REM DubVault web UI - this PC only (127.0.0.1:8765).
REM For the Android app, use start-forge-link.bat instead.
setlocal
cd /d "%~dp0"
title DubVault

if not exist "venv\Scripts\python.exe" goto :nosetup
echo Starting DubVault at http://127.0.0.1:8765 ...
start "" /min cmd /c "timeout /t 3 /nobreak >nul & start http://127.0.0.1:8765"
"venv\Scripts\python.exe" ui\app.py --host 127.0.0.1 --port 8765
echo.
echo DubVault stopped.
pause
exit /b 0

:nosetup
echo DubVault is not installed yet.
echo Run setup.bat first (one time), then start-dubvault.bat again.
pause
exit /b 1
