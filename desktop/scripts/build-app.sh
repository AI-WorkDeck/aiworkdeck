#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Builds the complete desktop app on this computer (macOS on Apple Silicon, or Windows x64 in Git Bash):
# web UI, document editor, backend with its Java runtime, Python runtime, and the installer.
# In GitHub Actions: .github/workflows/brand-desktop.yml. Our own releases: desktop-build.yml.
#
#   desktop/scripts/build-app.sh                                          the default brand
#   AWD_BRAND_DIR=/path/to/my-brand desktop/scripts/build-app.sh 0.100.0-mybrand.1
#                                        (with a version it is a release build, without one a development build)
#   ... --dir                                                             only the unpacked app, no installer
#
# Signing (without it the installer works, but the system warns the user; the last lines say what was signed):
#   macOS    CSC_NAME = name of the Developer ID Application certificate in the keychain;
#            to notarize also APPLE_API_KEY (path of the .p8 file), APPLE_API_KEY_ID, APPLE_API_ISSUER
#   Windows  WIN_CSC_LINK + WIN_CSC_KEY_PASSWORD (.pfx file), or Azure Artifact Signing: see scripts/sign-win.js
#
# The editor engine is downloaded from our server. To be independent of it keep a copy and set
#   LOWA_BASE_URL = its address, or an absolute path on this computer; see "The editor engine" in desktop/README.md
#
# The result is in desktop/release/<brand id>/, which every build empties first: copy away what you want to keep.
# Another brand's app is checked with check-output.mjs.
set -euo pipefail
cd "$(dirname "$0")/../.."

say() { printf '\n== %s\n' "$*"; }
need() { command -v "$1" >/dev/null || { echo "Missing: $2" >&2; exit 1; }; }
need node "Node.js 22.12 or newer (https://nodejs.org)"
node -e "const [a,b]=process.versions.node.split('.').map(Number); process.exit(a>22||(a===22&&b>=12)?0:1)" || { echo "Node.js $(node -v) is too old: 22.12 or newer is needed" >&2; exit 1; }
need mvn "Maven (https://maven.apache.org)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$JAVA" -version 2>&1 | grep -q 'version "21' || { echo "Java 21 (a full JDK) is needed: set JAVA_HOME to it. Found: $("$JAVA" -version 2>&1 | head -1)" >&2; exit 1; }

case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) platform=mac-arm64 natives=macosx-arm64 target=--mac unpacked=mac-arm64 ;;
  MINGW*-x86_64 | MSYS*-x86_64) platform=win-x64 natives=windows-x86_64 target=--win unpacked=win-unpacked ;;
  *) echo "The desktop app is built on macOS (Apple Silicon) or Windows x64, this is $(uname -s) $(uname -m)" >&2; exit 1 ;;
esac

version="" release=""
[[ "${1:-}" == [0-9]* ]] && { version=$1; release=-c.extraMetadata.awdReleaseBuild=true; shift; }

say "Brand"
if [ -n "${AWD_BRAND_DIR:-}" ]; then node brand/tools/validate.mjs --release "$AWD_BRAND_DIR"; fi
read -r brand clean version < <(VERSION=$version node -e "
  const { brand } = require('./desktop/main/brand')
  const version = process.env.VERSION || require('./desktop/package.json').version
  if (!require('./desktop/main/services/overlay').parseVersion(version)) throw new Error('The version must look like 0.100.0-' + brand.id + '.1, got ' + version)
  console.log(brand.id, process.env.AWD_BUILD_PROFILE === 'clean' || brand.features.buildProfile === 'clean', version)")
[ -n "$brand" ] || exit 1
echo "$brand $version for $platform"
# The build record names this commit; make-update-feed.mjs refuses results whose source is not known
source=$(node desktop/scripts/build-record.mjs --source) || { source=""; [ -z "$release" ] || echo "NOTE: because of this, make-update-feed.mjs will not accept the results of this build." >&2; }

say "Web UI and editor"
# The plugin panels are committed and the same for every brand. Building them again only when their source changed:
# on Windows they come out different (dev-board#2619), and the build must not change committed files.
(cd frontend && { [ -d node_modules ] || npm ci; } && { node scripts/check-business-plugin-bundles.mjs || npm run build:plugins; } && npx uni build && npm run build:zetaoffice)
# The editor engine of our releases; without this address the script would take a generic one without the Chinese UI
if [ -z "${LOWA_BASE_URL:-}" ]; then
  LOWA_BASE_URL=$(sed -n 's/^ *LOWA_BASE_URL: *//p' .github/workflows/desktop-build.yml | head -1 | tr -d '\r')
  [ -n "$LOWA_BASE_URL" ] || { echo "No editor engine: .github/workflows/desktop-build.yml names no LOWA_BASE_URL" >&2; exit 1; }
fi
# A path on this computer
[[ "$LOWA_BASE_URL" == *://* ]] || LOWA_BASE_URL=$(node -p "require('url').pathToFileURL(process.argv[1]).href" "$LOWA_BASE_URL")
export LOWA_BASE_URL
node desktop/scripts/fetch-lowa-assets.js

say "Backend"
mvn -B -q -f backend/plugin-api/pom.xml install -DskipTests
# clean: files of the brand built before must not stay in the jar
mvn -B -q -DskipTests $([ "$clean" = true ] && echo -Dawd.clean=true) "-Djavacpp.platform=$natives" -f backend/pom.xml clean package
node desktop/scripts/prepare-backend.js --jar backend/target/backend-0.0.1-SNAPSHOT.jar --out "desktop/bundled/$platform" --native-platform "$natives"
node desktop/scripts/prepare-python-service.js --runtime-only 1 --out "desktop/bundled/$platform"

if [ "$platform" = mac-arm64 ] && [ -n "${CSC_NAME:-}" ]; then
  bash desktop/scripts/sign-mac-natives.sh "$CSC_NAME" desktop/bundled/mac-arm64 desktop/build/entitlements.mac.plist
fi

say "App"
cd desktop
[ -d node_modules ] || npm ci
out="release/$brand"
rm -rf "$out" # nothing of an earlier build may be taken for a result of this one
package() { node -r ./scripts/makensis-limit.cjs node_modules/electron-builder/cli.js "$target" --publish never "-c.extraMetadata.version=$version" ${release:+"$release"} "$@"; }
if [ "$platform" = mac-arm64 ]; then
  ulimit -n 524288 2>/dev/null || ulimit -n "$(ulimit -Hn)" 2>/dev/null || true # many small files
  [ -n "${CSC_NAME:-}" ] || export CSC_IDENTITY_AUTO_DISCOVERY=false
  [ -n "${CSC_NAME:-}" ] && [ -n "${APPLE_API_KEY:-}" ] || set -- "$@" -c.mac.notarize=false
  package "-c.directories.output=$out" "$@"
  for dmg in "$out"/*.dmg; do [ ! -f "$dmg" ] || bash scripts/compress-mac-dmg.sh "$dmg"; done
else
  node scripts/render-oneclick-art.mjs --product desktop --out build/win/generated --version "$version"
  # The installer also carries the program for Windows on ARM (dev-board#341)
  rm -rf build/win/arm64-shell release/arm64
  package --dir --arm64 -c.directories.output=release/arm64
  rm -rf release/arm64/win-arm64-unpacked/resources
  mv release/arm64/win-arm64-unpacked build/win/arm64-shell
  package "-c.directories.output=$out" "$@"
fi
cd ..

if [ "$(node -p "require('./desktop/main/brand').brand.isDefault")" = false ]; then
  say "Nothing of the default brand may be left"
  node brand/tools/check-output.mjs --brand "$AWD_BRAND_DIR" "desktop/release/$brand/$unpacked"
fi
# What an update inside the installed app consists of, for make-update-feed.mjs
if [ "$platform" = mac-arm64 ]; then resources=$(echo "desktop/release/$brand/mac-arm64/"*.app)/Contents/Resources; else resources="desktop/release/$brand/win-unpacked/resources"; fi
parts=$(mktemp -d)
cp "$resources/backend/app.jar" "$parts/app.jar"
cp -R "$resources/frontend/dist/build/h5" "$parts/h5"
mkdir "$parts/zetaoffice"
(cd "$resources/frontend/dist/zetaoffice" && find . -mindepth 1 -maxdepth 1 ! -name lowa ! -name 'cjk[.-]*' -exec cp -R {} "$parts/zetaoffice/" \;)
COPYFILE_DISABLE=1 tar -czf "desktop/release/$brand/update-parts.tar.gz" -C "$parts" app.jar h5 zetaoffice
rm -r "$parts"
(cd desktop && node scripts/build-record.mjs "release/$brand" "$platform" "$source")

say "Done: desktop/release/$brand"
report() { # what the built files say, not what was configured
  echo "$1"
  [ -z "${GITHUB_STEP_SUMMARY:-}" ] || echo "- $1" >> "$GITHUB_STEP_SUMMARY"
  [ -z "${GITHUB_ACTIONS:-}" ] || [ "${2:-}" != warn ] || echo "::warning::$1"
}
if [ "$platform" = mac-arm64 ]; then
  app=$(ls -d "desktop/release/$brand/mac-arm64/"*.app)
  if ! codesign -dv --verbose=2 "$app" 2>&1 | grep -q '^Authority=Developer ID Application'; then
    report "macOS: NOT SIGNED. Users must allow the app in System Settings, and it cannot update itself. Set CSC_LINK and CSC_KEY_PASSWORD (GitHub secrets) or CSC_NAME (own computer)." warn
  elif ! xcrun stapler validate "$app" >/dev/null 2>&1; then
    codesign --verify --deep --strict "$app"
    report "macOS: signed, NOT NOTARIZED. macOS still warns users. Set APPLE_API_KEY_B64 (GitHub secret) or APPLE_API_KEY (own computer), APPLE_API_KEY_ID and APPLE_API_ISSUER." warn
  else
    codesign --verify --deep --strict "$app"
    report "macOS: signed and notarized."
  fi
else
  exe=$(ls "desktop/release/$brand/$unpacked/"*.exe | head -1)
  status=$(FILE=$(cygpath -w "$exe") powershell.exe -NoProfile -Command '(Get-AuthenticodeSignature -LiteralPath $env:FILE).Status' | tr -d '\r')
  if [ "$status" = Valid ]; then report "Windows: signed."
  elif [ "$status" = NotSigned ]; then report "Windows: NOT SIGNED. Windows warns users before the installer runs. Set WIN_CSC_LINK and WIN_CSC_KEY_PASSWORD, or the AZURE_SIGNING_* values." warn
  else echo "Windows: the signature is not valid ($status)" >&2; exit 1; fi
fi
