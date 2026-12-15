# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""dev-board#2420 build gate: every DLL a native module in a Windows pack imports must be found on a clean Windows PC.

Usage: python check-win-dll-deps.py <pack lib dir>

Reads the PE import tables (normal and delay-load) of every .pyd/.dll under the lib with the standard library only, so
it also runs on mac/linux against an extracted archive. An import is satisfied by: a Windows system DLL (incl. the
Universal CRT api-ms-win-*), the bundled CPython (python3*.dll, vcruntime140*.dll ship next to python.exe), a DLL in
the importer's own directory, the bundled VC++ runtime in lib/_awd_msvcrt (on the DLL path via lib/sitecustomize.py),
or a directory the package itself puts on the DLL path (delvewheel "<pkg>.libs", "torch/lib"). Anything else fails.
Exit code 1 lists each missing DLL with the modules that need it.
"""
import os
import struct
import sys
from collections import defaultdict

SYSTEM = set("""
kernel32.dll kernelbase.dll user32.dll advapi32.dll gdi32.dll gdi32full.dll shell32.dll ole32.dll oleaut32.dll combase.dll
ws2_32.dll crypt32.dll bcrypt.dll bcryptprimitives.dll ncrypt.dll secur32.dll sspicli.dll rpcrt4.dll shlwapi.dll
version.dll winmm.dll comdlg32.dll comctl32.dll imm32.dll setupapi.dll cfgmgr32.dll iphlpapi.dll dbghelp.dll psapi.dll
pdh.dll userenv.dll ntdll.dll msvcrt.dll ucrtbase.dll d3d9.dll d3d11.dll d3d12.dll dxgi.dll dxcore.dll directml.dll
dwmapi.dll uxtheme.dll gdiplus.dll opengl32.dll glu32.dll winspool.drv mpr.dll netapi32.dll wininet.dll winhttp.dll
dnsapi.dll normaliz.dll powrprof.dll wtsapi32.dll msimg32.dll usp10.dll dwrite.dll d2d1.dll windowscodecs.dll mf.dll
mfplat.dll mfreadwrite.dll evr.dll avrt.dll ksuser.dll mfuuid.dll propsys.dll hid.dll wldap32.dll ntdsapi.dll
cabinet.dll wintrust.dll imagehlp.dll avicap32.dll msacm32.dll strmiids.dll mfcore.dll mmdevapi.dll oleacc.dll
shcore.dll winusb.dll credui.dll ncrypt.dll sechost.dll
""".split())
PYTHON = {"python3.dll", "python311.dll", "vcruntime140.dll", "vcruntime140_1.dll"}
MSVCRT_DIR = "_awd_msvcrt"


def imports(path):
    with open(path, "rb") as f:
        b = f.read()
    if b[:2] != b"MZ":
        return []
    pe = struct.unpack_from("<I", b, 0x3C)[0]
    if b[pe:pe + 4] != b"PE\0\0":
        return []
    nsec = struct.unpack_from("<H", b, pe + 6)[0]
    optsz = struct.unpack_from("<H", b, pe + 20)[0]
    opt = pe + 24
    magic = struct.unpack_from("<H", b, opt)[0]
    dd = opt + (112 if magic == 0x20B else 96)
    imp = struct.unpack_from("<I", b, dd + 8)[0]
    dimp = struct.unpack_from("<I", b, dd + 13 * 8)[0]
    secs = []
    so = opt + optsz
    for i in range(nsec):
        vsz, va, rsz, raw = struct.unpack_from("<IIII", b, so + i * 40 + 8)
        secs.append((va, max(vsz, rsz), raw))

    def off(rva):
        for va, size, raw in secs:
            if va <= rva < va + size:
                return rva - va + raw
        return None

    def cstr(o):
        return b[o:b.index(b"\0", o)].decode("latin1")

    out = []
    for rva, step, name_at in ((imp, 20, 12), (dimp, 32, 4)):
        o = off(rva) if rva else None
        while o is not None:
            name = struct.unpack_from("<I", b, o + name_at)[0]
            if name == 0:
                break
            out.append(cstr(off(name)))
            o += step
    return out


def on_dll_path_by_package(lib, d):
    rel = os.path.relpath(d, lib).replace("\\", "/")
    return rel.endswith(".libs") or rel == "torch/lib" or rel == MSVCRT_DIR


def check(lib):
    """Return (missing imports, number of native files scanned)."""
    present = defaultdict(set)  # dll name -> dirs
    for d, _, files in os.walk(lib):
        for f in files:
            present[f.lower()].add(d)
    path_dirs = {d for dirs in present.values() for d in dirs if on_dll_path_by_package(lib, d)}
    missing = defaultdict(set)
    scanned = 0
    for d, _, files in os.walk(lib):
        for f in files:
            if not f.lower().endswith((".pyd", ".dll")):
                continue
            scanned += 1
            for name in imports(os.path.join(d, f)):
                n = name.lower()
                if n in SYSTEM or n in PYTHON or n.startswith(("api-ms-win-", "ext-ms-")):
                    continue
                where = present.get(n, set())
                if d in where or where & path_dirs:
                    continue
                missing[n].add(os.path.relpath(os.path.join(d, f), lib))
    return missing, scanned


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    lib = sys.argv[1]
    if not os.path.isdir(lib):
        print(f"check-win-dll-deps: {lib} is not a directory")
        return 1
    missing, scanned = check(lib)
    if scanned == 0:
        # A wrong path or an empty lib must not pass the gate (review S1).
        print(f"check-win-dll-deps: no .pyd/.dll files under {lib}; refusing to pass an empty scan")
        return 1
    if not missing:
        print(f"check-win-dll-deps: every native import is satisfied ({scanned} files)")
        return 0
    print("check-win-dll-deps: DLLs a clean Windows PC would not find:")
    for name, users in sorted(missing.items()):
        print(f"  {name}  <-  {', '.join(sorted(users)[:6])}{' (+%d more)' % (len(users) - 6) if len(users) > 6 else ''}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
