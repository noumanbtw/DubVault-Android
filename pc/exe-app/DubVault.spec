# DubVault desktop app - PyInstaller spec (onedir, windowed).
# Build (CI, windows-latest):  pyinstaller pc/exe-app/DubVault.spec
# Onedir is deliberate: onefile builds of customtkinter apps are
# slower to start and trip antivirus false positives more often.
import os

from PyInstaller.utils.hooks import collect_data_files

spec_dir = SPECPATH  # folder containing this spec (pc/exe-app)
datas = collect_data_files("customtkinter")

a = Analysis(
    [os.path.join(spec_dir, "dubvault_gui.py")],
    pathex=[spec_dir],
    binaries=[],
    datas=datas,
    hiddenimports=["gui_logic"],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[],
    noarchive=False,
)
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="DubVault",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,  # windowed app; --smoke writes smoke_result.txt for CI
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name="DubVault",
)
