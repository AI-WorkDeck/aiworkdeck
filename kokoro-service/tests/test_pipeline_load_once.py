# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Concurrent cold-start requests for the same language must load KPipeline only once."""

import importlib.util
import sys
import threading
import time
import types
import unittest
from pathlib import Path

APP_PATH = Path(__file__).resolve().parent.parent / "app.py"


def _load_app_with_stubs():
    """Import kokoro-service/app.py with lightweight stubs so tests run without torch/fastapi."""
    saved = {}
    stubs = {}

    for name in ("numpy", "soundfile", "fastapi", "fastapi.responses", "pydantic", "kokoro"):
        saved[name] = sys.modules.get(name)

    np_mod = types.ModuleType("numpy")
    np_mod.concatenate = lambda chunks: chunks
    stubs["numpy"] = np_mod

    sf_mod = types.ModuleType("soundfile")
    sf_mod.write = lambda *a, **kw: None
    stubs["soundfile"] = sf_mod

    fastapi_mod = types.ModuleType("fastapi")

    class _DummyFastAPI:
        def __init__(self, *a, **kw):
            pass

        def get(self, *a, **kw):
            return lambda fn: fn

        def post(self, *a, **kw):
            return lambda fn: fn

    class _DummyHTTPException(Exception):
        def __init__(self, status_code=500, detail=""):
            super().__init__(detail)
            self.status_code = status_code
            self.detail = detail

    fastapi_mod.FastAPI = _DummyFastAPI
    fastapi_mod.HTTPException = _DummyHTTPException
    stubs["fastapi"] = fastapi_mod

    resp_mod = types.ModuleType("fastapi.responses")
    resp_mod.Response = lambda content=b"", media_type="": (content, media_type)
    stubs["fastapi.responses"] = resp_mod

    pydantic_mod = types.ModuleType("pydantic")

    class _BaseModel:
        pass

    pydantic_mod.BaseModel = _BaseModel
    stubs["pydantic"] = pydantic_mod

    init_count = {"n": 0}
    init_lock = threading.Lock()

    class _SlowKPipeline:
        def __init__(self, lang_code, repo_id):
            time.sleep(0.08)
            with init_lock:
                init_count["n"] += 1
            self.lang_code = lang_code
            self.repo_id = repo_id

    kokoro_mod = types.ModuleType("kokoro")
    kokoro_mod.KPipeline = _SlowKPipeline
    stubs["kokoro"] = kokoro_mod

    sys.modules.update(stubs)
    try:
        spec = importlib.util.spec_from_file_location("kokoro_app_under_test", APP_PATH)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module, init_count, saved
    except Exception:
        for k, v in saved.items():
            if v is None:
                sys.modules.pop(k, None)
            else:
                sys.modules[k] = v
        raise


class PipelineLoadOnceTest(unittest.TestCase):
    def test_concurrent_cold_start_initializes_pipeline_once(self):
        app_mod, init_count, saved = _load_app_with_stubs()
        try:
            app_mod._pipelines.clear()
            barrier = threading.Barrier(4)
            results = []
            errors = []

            def worker():
                try:
                    barrier.wait(timeout=5)
                    results.append(app_mod._pipeline("z"))
                except Exception as exc:  # noqa: BLE001
                    errors.append(exc)

            threads = [threading.Thread(target=worker) for _ in range(4)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=10)

            self.assertEqual(errors, [])
            self.assertEqual(len(results), 4)
            self.assertEqual(init_count["n"], 1,
                             f"KPipeline was initialized {init_count['n']} times under concurrent cold start")
            self.assertEqual(len({id(p) for p in results}), 1)
        finally:
            for k, v in saved.items():
                if v is None:
                    sys.modules.pop(k, None)
                else:
                    sys.modules[k] = v


if __name__ == "__main__":
    unittest.main()
