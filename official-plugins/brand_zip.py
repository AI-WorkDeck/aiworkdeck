#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Last step of every build.sh: fills the brand (AWD_BRAND_DIR, else the default brand) into a plugin zip.

    python3 official-plugins/brand_zip.py <plugin.zip>

An app fills [[brand]] and the other tokens into the plugins it brings itself, never into an installed package, so a zip
must not contain tokens. It holds the languages the brand offers. A plugin JAR finds the product name and the data folder
for apps before 0.98 in awd-host.properties. A zip that cannot be finished is deleted. Web panels get web/awd-brand.js, loaded before every other script; the SDK
helper awd.brandText() reads it when the app does not tell the panel its brand.
"""
import io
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
    code = ("import { enabledSites, loadBrand, resolveBrand } from './brand/tools/lib/brand.mjs';"
            "import * as vite from './brand/tools/vite-plugin-brand.mjs';"
            "const loaded = loadBrand(); const b = resolveBrand(loaded); const names = b.tokens[b.sites.default];"
            "console.log(JSON.stringify({ names, isDefault: b.isDefault, locales: b.features.locales, dataDir: b.ids.dataDirName,"
            "id: b.id, portals: enabledSites(loaded).sort((x, y) => (y === b.sites.default) - (x === b.sites.default))"
            ".flatMap((id) => b.sites[id].hosts.firmPortals || []),"
            # The logo mark for panels in apps that do not send one; the kit has it from the panel texts (#2533) on
            "mark: vite.markDataUrl?.(loaded) }))")
    out = subprocess.run(["node", "--input-type=module", "-e", code], cwd=REPO, check=True, stdout=subprocess.PIPE).stdout
    return json.loads(out)


def js_string(text):
    """Safe inside a quoted string or a template string of a script."""
    return re.sub(r"[\\'\"`$<\n\r]", lambda c: f"\\x{ord(c[0]):02x}", text)


def yaml_string(text):
    """Safe inside a double-quoted YAML text, which is how our skill.yml files write tokens."""
    return json.dumps(text, ensure_ascii=False)[1:-1]


def portal(manifest, info):
    """The one connection that signs in with the user's account goes to a firm portal of a site that is on, the default site
    first, or the plugin is left out. The app accepts the same hosts (BrandConfig.firmPortalHosts)."""
    hosts = [p.split("/")[0] for p in info["portals"]]
    for connection in manifest.get("contributes", {}).get("connections", []):
        if connection.get("auth", {}).get("type") != "awd-account" or info["isDefault"]:
            continue
        if not hosts:
            raise SystemExit(f"the plugin \"{manifest['id']}\" needs a firm portal and brand \"{info['id']}\" has none: "
                             "add sites.<id>.hosts.firmPortals to brand.json, or leave this plugin out")
        connection["baseUrl"] = "https://" + hosts[0]


def with_host(jar, info, date):
    """A JAR with the values that apps before 0.98 do not tell it."""
    name = info["names"][next(iter(info["names"]))]
    text = "".join(f"{k}={v}\n".replace("\\", "\\\\") for k, v in
                   {"name": (info["names"].get("zh-CN") or name)["brand"], "dataDir": info["dataDir"]}.items())
    out = io.BytesIO(jar)
    with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED) as z:
        z.writestr(zipfile.ZipInfo("awd-host.properties", date), text.encode("utf-8"))
    return out.getvalue()


def main(target):
    with zipfile.ZipFile(target) as z:
        if SCRIPT in z.namelist():
            raise SystemExit(f"{target} already has a brand; build the plugin again")
    try:
        fill_zip(Path(target))
    except BaseException:
        Path(target).unlink(missing_ok=True)
        raise


def fill_zip(target):
    info = brand()
    names = info["names"]

    def table(locale):
        return names.get(locale) or names.get("en-US") or next(iter(names.values()))

    def fill(text, locale, name, escape=lambda v: v):
        def value(match):
            found = table(locale).get(match.group(1))
            if found is None:
                raise SystemExit(f"{name}: {match.group(0)} has no value for {locale}; see brand/README.md")
            return escape(found)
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
    out = []
    for entry, data in entries:
        name = entry.filename
        if name == "README.md" and not info["isDefault"]:
            continue  # the plugin's developer page in our repository
        locale = "en-US" if name.endswith(".en.md") else "zh-CN"
        if name == "manifest.json" or name.startswith("l10n/"):
            text = data.decode("utf-8")
            if name != "manifest.json":
                locale = Path(name).stem
                if locale not in info["locales"]:
                    continue
            else:
                manifest = json.loads(text)
                portal(manifest, info)
                if manifest != json.loads(text):
                    text = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
                    data = text.encode("utf-8")
            if TOKEN.search(text):
                data = (json.dumps(fill_json(json.loads(text), locale, name), ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        elif name.startswith("skill/") and name.endswith((".md", ".yml", ".json")):
            escape = (lambda v: v) if name.endswith(".md") else yaml_string
            data = fill(data.decode("utf-8"), locale, name, escape).encode("utf-8")
        elif name == "runtime/adapter.mjs":
            data = fill(data.decode("utf-8"), locale, name, js_string).encode("utf-8")
        elif "/" not in name and name.endswith(".jar"):
            data = with_host(data, info, entry.date_time)
        elif re.fullmatch(r"web/[^/]+\.html", name):
            text = data.decode("utf-8")
            data = re.sub(r"(<script\b)", r'<script src="awd-brand.js"></script>\n  \1', text, count=1).encode("utf-8")
        out.append((entry, data))
    if any(e.filename.startswith("web/") for e, _ in out):
        entry = zipfile.ZipInfo(SCRIPT, out[0][0].date_time)
        entry.compress_type, entry.external_attr = out[0][0].compress_type, out[0][0].external_attr
        text = json.dumps({**names, **({"mark": info["mark"]} if info.get("mark") else {})}, ensure_ascii=False).replace("</", "<\\/")
        out.append((entry, f"window.AWD_PACKAGED_BRAND = {text};\n".encode("utf-8")))
    done = target.with_name(target.name + ".part")
    try:
        with zipfile.ZipFile(done, "w", zipfile.ZIP_DEFLATED) as z:
            for entry, data in out:
                z.writestr(entry, data)
        done.replace(target)
    finally:
        done.unlink(missing_ok=True)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("usage: brand_zip.py <plugin.zip>")
    main(sys.argv[1])
