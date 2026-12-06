@echo off
REM ============================================================
REM  DubVault - one-time setup (Windows 10/11, 64-bit)
REM  Safe to re-run: every step skips work already done, and
REM  downloads resume. Ends with SETUP SUCCESS or the exact
REM  SETUP FAILED line naming the step that broke.
REM ============================================================
setlocal
cd /d "%~dp0"
title DubVault Setup

echo.
echo ============================================================
echo  DubVault Setup - Designed and Developed by M Nouman
echo ============================================================
echo.

REM ---------- Step 1: Python 3.11 / 3.12 ----------
echo [Step 1 of 8] Checking Python 3.11 / 3.12 ...
set "PYLAUNCH="
py -3.12 --version >nul 2>&1
if not errorlevel 1 set "PYLAUNCH=py -3.12"
if defined PYLAUNCH goto :py_ok
py -3.11 --version >nul 2>&1
if not errorlevel 1 set "PYLAUNCH=py -3.11"
if defined PYLAUNCH goto :py_ok
python -c "import sys; sys.exit(0 if sys.version_info[:2] in [(3,11),(3,12)] else 1)" >nul 2>&1
if not errorlevel 1 set "PYLAUNCH=python"
if defined PYLAUNCH goto :py_ok
echo.
echo  SETUP FAILED at step: Python check
echo  DubVault needs Python 3.11 or 3.12 (64-bit). Python 3.13+ will
echo  NOT work (the web UI uses a module removed in 3.13).
echo  Download Python 3.12 from: https://www.python.org/downloads/
echo  IMPORTANT: tick "Add python.exe to PATH" during install,
echo  then run setup.bat again.
goto :fail_end
:py_ok
for /f "tokens=*" %%v in ('%PYLAUNCH% --version 2^>^&1') do echo  Found: %%v via %PYLAUNCH%

REM ---------- Step 2: ffmpeg ----------
echo [Step 2 of 8] Checking ffmpeg ...
where ffmpeg >nul 2>&1
if not errorlevel 1 goto :ffmpeg_ok
echo  ffmpeg not found - trying to install it with winget ...
winget install --id Gyan.FFmpeg -e --accept-source-agreements --accept-package-agreements
where ffmpeg >nul 2>&1
if not errorlevel 1 goto :ffmpeg_ok
echo.
echo  SETUP FAILED at step: ffmpeg check
echo  DubVault needs ffmpeg and ffprobe on PATH.
echo  Either re-run setup.bat after installing winget (App Installer
echo  from the Microsoft Store), or install manually:
echo    1. Download ffmpeg from https://www.gyan.dev/ffmpeg/builds/
echo       (ffmpeg-release-essentials.zip)
echo    2. Unzip it, e.g. to C:\ffmpeg
echo    3. Add C:\ffmpeg\bin to your PATH (Settings, Environment
echo       Variables), open a NEW Command Prompt, re-run setup.bat.
goto :fail_end
:ffmpeg_ok
echo  ffmpeg found.

REM ---------- Step 3: virtual environments ----------
echo [Step 3 of 8] Creating Python environments ...
if exist "venv\Scripts\python.exe" goto :venv1_ok
%PYLAUNCH% -m venv venv
if errorlevel 1 goto :fail_venv
:venv1_ok
if exist "venv-xtts\Scripts\python.exe" goto :venv2_ok
%PYLAUNCH% -m venv venv-xtts
if errorlevel 1 goto :fail_venv
:venv2_ok
echo  venv and venv-xtts ready.
goto :pip_steps
:fail_venv
echo.
echo  SETUP FAILED at step: venv creation
echo  The Python venv module failed. Reinstall Python 3.12 with
echo  the "py launcher" and "pip" options ticked, then re-run.
goto :fail_end
:pip_steps

REM ---------- Step 4: pip upgrade ----------
echo [Step 4 of 8] Updating pip ...
"venv\Scripts\python.exe" -m pip install --upgrade pip >nul 2>&1
"venv-xtts\Scripts\python.exe" -m pip install --upgrade pip >nul 2>&1
echo  pip updated (warnings ignored).

REM ---------- Step 5: main engine packages ----------
echo [Step 5 of 8] Installing main engine packages (big download) ...
"venv\Scripts\python.exe" -m pip install -r requirements-main.txt
if errorlevel 1 goto :fail_mainreq
echo  Main engine packages installed.
goto :step6
:fail_mainreq
echo.
echo  SETUP FAILED at step: pip install -r requirements-main.txt
echo  Scroll up: the red pip error names the exact package that
echo  failed. Check your internet connection, then re-run
echo  setup.bat - pip resumes from what is already installed.
goto :fail_end
:step6

REM ---------- Step 6: XTTS packages ----------
echo [Step 6 of 8] Installing same-voice (XTTS) packages (big download) ...
"venv-xtts\Scripts\python.exe" -m pip install -r requirements-xtts.txt
if errorlevel 1 goto :fail_xttsreq
echo  XTTS packages installed.
goto :step7
:fail_xttsreq
echo.
echo  SETUP FAILED at step: pip install -r requirements-xtts.txt
echo  Scroll up: the red pip error names the exact package that
echo  failed. Check your internet connection, then re-run
echo  setup.bat - pip resumes from what is already installed.
goto :fail_end
:step7

REM ---------- Step 7: engine path bridge ----------
REM The proven engine looks for the XTTS python at venv-xtts\bin\python
REM (Linux layout). A copy of the venv launcher in bin\ still activates
REM the same venv (pyvenv.cfg sits one level up), bridging the layout
REM without touching a single line of the proven engine code.
echo [Step 7 of 8] Bridging XTTS python path for the engine ...
if not exist "venv-xtts\bin" mkdir "venv-xtts\bin"
copy /Y "venv-xtts\Scripts\python.exe" "venv-xtts\bin\python.exe" >nul
if errorlevel 1 goto :fail_bridge
"venv-xtts\bin\python.exe" -c "import TTS; print('  XTTS python bridge OK')"
if errorlevel 1 goto :fail_bridge
goto :step8
:fail_bridge
echo.
echo  SETUP FAILED at step: XTTS python bridge
echo  venv-xtts\bin\python.exe could not import TTS. Re-run
echo  setup.bat; if it persists, delete the venv-xtts folder and
echo  re-run setup.bat for a clean XTTS install.
goto :fail_end
:step8

REM ---------- Step 8: models, voices, languages ----------
echo [Step 8 of 8] Downloading voices, translation packs and models ...
"venv\Scripts\python.exe" tools\fetch_assets.py
if errorlevel 1 goto :fail_assets
"venv-xtts\Scripts\python.exe" tools\setup_xtts.py
if errorlevel 1 goto :fail_xttsmodel
goto :success
:fail_assets
echo.
echo  SETUP FAILED at step: tools\fetch_assets.py
echo  The output above names the exact asset step that failed
echo  (Argos packages / Piper voices / Whisper / Demucs).
echo  Check your internet connection and re-run setup.bat -
echo  finished downloads are kept, the rest resume.
goto :fail_end
:fail_xttsmodel
echo.
echo  SETUP FAILED at step: tools\setup_xtts.py
echo  The XTTS model download or the smoke clone test failed.
echo  Re-run setup.bat - the 1.87 GB model download RESUMES
echo  from where it stopped.
goto :fail_end

:success
echo.
echo ============================================================
echo  SETUP SUCCESS
echo  DubVault is installed. From now on just use:
echo    DubVault.exe          (the desktop app), or
echo    start-dubvault.bat    (web UI on this PC only), or
echo    start-forge-link.bat  (lets the Android app connect)
echo ============================================================
pause
exit /b 0

:fail_end
echo.
pause
exit /b 1
