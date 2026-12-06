@echo off
REM DubVault Forge Link - serves the engine on your Wi-Fi
REM (0.0.0.0:8765) so the DubVault Android app can send videos
REM to this PC for dubbing. Keep this window open while dubbing.
setlocal
cd /d "%~dp0"
title DubVault Forge Link

if not exist "venv\Scripts\python.exe" goto :nosetup

echo ============================================================
echo  DubVault Forge Link
echo ============================================================
echo  Your PC addresses on this network:
"venv\Scripts\python.exe" -c "import socket; ips=sorted({i[4][0] for i in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)}); lan=[x for x in ips if not x.startswith('127.')]; [print('    enter THIS in the app:  ' + x + ':8765') for x in lan] or print('    (no LAN address found - is Wi-Fi connected?)')"
echo.
echo  Phone steps:
echo    1. Phone and PC on the SAME Wi-Fi.
echo    2. In the DubVault Android app, type the address above.
echo    3. Tap Test Connection - it should say Connected.
echo  If Windows asks about the firewall, click Allow
echo  (Private network). No popup? See INSTALL.txt step 6.
echo ============================================================
echo.
"venv\Scripts\python.exe" ui\app.py --host 0.0.0.0 --port 8765
echo.
echo Forge Link stopped.
pause
exit /b 0

:nosetup
echo DubVault is not installed yet.
echo Run setup.bat first (one time), then start-forge-link.bat again.
pause
exit /b 1
