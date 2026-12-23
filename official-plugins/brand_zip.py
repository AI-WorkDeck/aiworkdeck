#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Last step of every build.sh: fills the brand (AWD_BRAND_DIR, else the default brand) into a plugin zip.

    python3 official-plugins/brand_zip.py <plugin.zip>

Apps that carry a plugin fill in [[brand]] and the other tokens when they load it. Apps up to 0.97 do not, so a zip for
the marketplace must not contain tokens. Web panels get web/awd-brand.js, loaded before every other script; the SDK
helper awd.brandText() reads it when the app does not tell the panel its brand.
"""
import json
import re
import subprocess
import sys
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
TOKEN = re.compile(r"\[\[((?:brand|company|support|web|source|data|desktop)(?:\.[a-z]+)?(?::[a-z]{2,8})?)\]\]")
SCRIPT = "web/awd-brand.js"


def brand():
    code = ("import { loadBrand, resolveBrand } from './brand/tools/lib/brand.mjs';"
            "const b = resolveBrand(loadBrand()); const names = b.tokens[b.sites.default];"
            "console.log(JSON.stringify({ names, isDefault: b.isDefault }))")
    out = subprocess.run(["node", "--input-type=module", "-e", code], cwd=REPO, check=True, stdout=subprocess.PIPE).stdout
    return json.loads(out)


def main(target):
    info = brand()
    names = info["names"]

    def table(locale):
        return names.get(locale) or names.get("en-US") or next(iter(names.values()))

    def fill(text, locale, name):
        def value(match):
            found = table(locale).get(match.group(1))
            if found is None:
                raise SystemExit(f"{name}: {match.group(0)} has no value for {locale}; see brand/README.md")
            return found
        return TOKEN.sub(value, text)

    def fill_json(value, locale, name):
        if isinstance(value, str):
            return fill(value, locale, name)
        if isinstance(value, list):
            return [fill_json(v, locale, name) for v in value]
        if isinstance(value, dict):
            return {k: fill_json(v, locale, name) for k, v in value.items()}
        return value

    with zipfile.ZipFile(target) as z:
        entries = [(i, z.read(i)) for i in z.infolist()]
    if SCRIPT in (e.filename for e, _ in entries):
        raise SystemExit(f"{target} already has a brand; build the plugin again")
    out = []
    for entry, data in entries:
        name = entry.filename
        if name == "README.md" and not info["isDefault"]:
            continue  # the plugin's developer page in our repository
        locale = "en-US" if name.endswith(".en.md") else "zh-CN"
        if name == "manifest.json" or name.startswith("l10n/"):
            if name != "manifest.json":
                locale = Path(name).stem
            text = data.decode("utf-8")
            if TOKEN.search(text):
                data = (json.dumps(fill_json(json.loads(text), locale, name), ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        elif (name.startswith("skill/") and name.endswith((".md", ".yml", ".json"))) or name == "runtime/adapter.mjs":
            data = fill(data.decode("utf-8"), locale, name).encode("utf-8")
        elif re.fullmatch(r"web/[^/]+\.html", name):
            text = data.decode("utf-8")
            data = re.sub(r"(<script\b)", r'<script src="awd-brand.js"></script>\n  \1', text, count=1).encode("utf-8")
        out.append((entry, data))
    if any(e.filename.startswith("web/") for e, _ in out):
        entry = zipfile.ZipInfo(SCRIPT, out[0][0].date_time)
        entry.compress_type, entry.external_attr = out[0][0].compress_type, out[0][0].external_attr
        text = json.dumps(names, ensure_ascii=False).replace("</", "<\\/")
        out.append((entry, f"window.AWD_PACKAGED_BRAND = {text};\n".encode("utf-8")))
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as z:
        for entry, data in out:
            z.writestr(entry, data)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("usage: brand_zip.py <plugin.zip>")
    main(sys.argv[1])
