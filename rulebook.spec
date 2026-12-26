# -*- mode: python ; coding: utf-8 -*-
# 在项目根目录执行: pyinstaller rulebook.spec --clean --noconfirm
from pathlib import Path

ROOT = Path.cwd()

a = Analysis(
    ['packaging/launcher.py'],
    pathex=[str(ROOT)],
    binaries=[],
    datas=[
        (str(ROOT / 'app' / 'static'), 'app/static'),
        (str(ROOT / 'app' / 'models_config.json'), 'app'),
    ],
    hiddenimports=[
        'app.main', 'app.config', 'app.engine.game', 'app.engine.rules', 'app.engine.scenarios',
        'app.ai.provider', 'app.ai.director', 'app.ai.prompts', 'app.ai.mock_brain',
        'app.models.manager',
        'uvicorn.logging', 'uvicorn.loops', 'uvicorn.loops.auto', 'uvicorn.loops.asyncio',
        'uvicorn.protocols', 'uvicorn.protocols.http', 'uvicorn.protocols.http.auto',
        'uvicorn.protocols.http.h11_impl', 'uvicorn.protocols.http.httptools_impl',
        'uvicorn.protocols.websockets', 'uvicorn.protocols.websockets.auto',
        'uvicorn.lifespan', 'uvicorn.lifespan.on', 'uvicorn.lifespan.off',
        'httptools', 'websockets', 'httpx', 'anyio._backends._asyncio',
    ],
    hookspath=[],
    runtime_hooks=[],
    excludes=['torch', 'transformers', 'tensorflow', 'numpy', 'scipy'],
    noarchive=False,
)
pyz = PYZ(a.pure)
exe = EXE(
    pyz, a.scripts, a.binaries, a.datas, [],
    name='Rulebook',
    icon=str(ROOT / 'packaging' / 'icon.ico'),
    version=str(ROOT / 'packaging' / 'version_info.txt'),
    debug=False, bootloader_ignore_signals=False, strip=False, upx=False,
    console=True, disable_windowed_traceback=False,
)
