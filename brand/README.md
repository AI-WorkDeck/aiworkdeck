<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Brand folder

A brand is one folder: names, company, addresses, keys, IDs, colours, fonts, pictures, legal texts and switches. All
three repos (this one, aiworkdeck-website, aiworkdeck-mobile) build from it. `aiworkdeck/` is the default brand and
`fixtures/acme/` is a made-up brand for tests. `fixtures/onesite/` is a second one that looks like a first licensee:
mainland site only, Chinese and English only, no optional blocks.

**State:** step 0. The folder and its tools exist; the product does not read them yet. Until a reader has moved here,
the old source file still decides, and both must hold the same value. The desktop build described
below (`brand-desktop.yml`, `build-app.sh`) comes with PR #2518.

## Make your own brand

1. Copy `brand/fixtures/acme/` to a folder in your own repo, outside this one. Change every value. A value you do not
   know yet may be `"TODO ..."`.
2. Check it: `node brand/tools/validate.mjs --draft /path/to/your-brand`. It lists the open items.
3. Build with `AWD_BRAND_DIR=/path/to/your-brand` (absolute path) in every build step. For a development build with
   open items, also set `AWD_BRAND_DRAFT=1`; they show as `TODO`.
4. Before a release: `node brand/tools/validate.mjs --release /path/to/your-brand` must pass, and
   `node brand/tools/check-output.mjs --brand /path/to/your-brand <build output>` must find nothing.

Number your builds `X.Y.Z-<brand id>.<n>`, for example `0.98.0-acme.2`, where X.Y.Z is our release; a higher `<n>` reaches
installed apps as a patch (backend and web UI only), so a change to the desktop shell, the installer or the bundled
services needs a release with a higher X.Y.

Do not edit any other tracked file. After a full build, `git status --porcelain` must print nothing; then an update is a
plain fast-forward.

**Never put a secret in the folder:** no private keys, certificates, keystores, provisioning profiles, API keys or
passwords. They stay in your CI secrets and on your servers. The validator refuses the usual file types.

For the default brand, `validate.mjs` also compares `trust.registryKeys` with the keys in the backend's
`application.yml`, for as long as that file holds them. A key added or removed in one place only fails the check.

### Build the desktop app on GitHub

Fork this repository, enable Actions in the fork, and add one file, `.github/workflows/my-desktop.yml`:

```yaml
name: My desktop app
on:
  workflow_dispatch:
    inputs:
      version: { description: '0.98.0-mybrand.1', required: true }
jobs:
  desktop:
    uses: ./.github/workflows/brand-desktop.yml
    with:
      brand_repo: my-org/my-brand      # holds the brand folder; brand_path: when it is not the top folder
      version: ${{ inputs.version }}   # X.Y.Z of our release, your brand id, your build number
    secrets: inherit
```

Run it from the Actions page. The installers for macOS and Windows are the artefacts of the run; nothing is published.
Secrets, all optional; the summary of the run says what is not signed:

| Secret | For |
|---|---|
| `BRAND_REPO_TOKEN` | reading a private brand repository |
| `CSC_LINK`, `CSC_KEY_PASSWORD` | macOS: Developer ID Application certificate (.p12, base64) and its password |
| `APPLE_API_KEY_B64`, `APPLE_API_KEY_ID`, `APPLE_API_ISSUER` | macOS notarization: App Store Connect API key (.p8, base64) |
| `WIN_CSC_LINK`, `WIN_CSC_KEY_PASSWORD` | Windows: certificate (.pfx, base64) and its password |
| `AZURE_SIGNING_TENANT_ID`, `_CLIENT_ID`, `_CLIENT_SECRET`, `_ENDPOINT`, `_ACCOUNT`, `_PROFILE` | Windows with Azure Artifact Signing instead of a .pfx |

On your own computer: `AWD_BRAND_DIR=/path/to/my-brand desktop/scripts/build-app.sh 0.98.0-mybrand.1`.

## Files

| Path | Content |
|---|---|
| `brand.json` | names, company, sites and hosts, update feed, keys, IDs, messages, switches; every key is described in `schema/brand-schema.json` |
| `palette.json` | colours for light and dark, and the phone colour groups. `web` holds other values for the website; leave it out and the website uses the main colours |
| `theme.json` | fonts, corner radius, shadows, gradients |
| `copy.json` | tagline, lead and other short lines |
| `logo/`, `art/`, `fonts/` | pictures and font files named in the JSON files |
| `keys/*.pub.pem` | public keys, one Ed25519 key per file |
| `legal/<site>/<lang>/` | `terms.md`, `privacy.md`, `mobile-privacy.md`, `marketplace-terms.md`. A brand must bring the first two for each of its sites (`cn`: `zh-CN`, `intl`: `en-US`) |
| `templates/` | emails and blank documents, see `templates.md` |
| `store/<channel>/<locale>/` | store texts, one plain file per field |

A key under `sites.<id>.hosts` that is absent means the service is not offered on that site and no request is made.
`firmPortals` lists the firm portals that may receive the phone's session, as host plus path
(`portal.example.com/all`, no `https://`, no wildcard); when it is absent the phone sends its session to no portal.

### Pictures

| Key | Size | Used for |
|---|---|---|
| `logo.mark` | square SVG, or PNG of 1024 px, transparent | favicon, in-app mark, tray |
| `logo.markMono` | the same in one colour | tray, Android themed icon |
| `logo.lockup` | mark and name side by side, transparent | sign-in, website header, emails |
| `appIcon.desktop`, `appIcon.mobile` | 1024x1024 PNG (mobile: no transparency) | installers, iOS, stores |
| `appIcon.androidForeground`, `.androidMonochrome` | 432x432 PNG, drawing inside the middle 66% | Android launcher |
| `appIcon.office` | square PNG, readable at 16 px | Office and WPS ribbon |
| `art.dmgBackground` | 660x420 PNG, and `@2x` next to it | macOS installer window |
| `art.installerSidebar`, `.installerHeader` | 164x314 and 150x57 BMP | Windows installer |
| `art.og` | 1200x630 PNG | share picture of the website |

## Tokens in texts

Source texts name the brand with tokens, replaced once when a language is loaded, never on text a user typed.

| Token | Value |
|---|---|
| `[[brand]]`, `[[brand.short]]` | product name in the language |
| `[[brand.tagline]]` | tagline of `copy.json`, Chinese in zh-CN and zh-TW, English otherwise |
| `[[brand:<form>]]` | name in a changed form, for languages that need one (`forms.json`): Turkish and Korean endings, and `comp` for German compounds (`[[brand:comp]]-Konto` gives `AI-WorkDeck-Konto`) |
| `[[company]]`, `[[company.short]]` | company name, Chinese in zh-CN and zh-TW, English otherwise |
| `[[support.email]]`, `[[web.host]]`, `[[web.origin]]` | from the active site |
| `[[support.main]]` | the brand's main address, `contact.supportEmail` |
| `[[web.cn]]`, `[[web.intl]]`, `[[web.us]]` | host of each site without `www.`; `web.us` is the first extra domain of the `intl` site. Empty when the brand has no such site |
| `[[web.backends]]` | hosts of the cloud backends, `cn` first, joined with ` / ` |
| `[[data.dir]]` | name of the data folder in the user's home, for example `.aiworkdeck` |
| `[[desktop.port]]` | first local port of the desktop app, for example `5269` |
| `[[source.url]]` | the source address; empty when the brand has no `source` |

**A token can be empty.** A brand may have one site only, or no source address. Whoever shows a text with
`[[web.cn]]`, `[[web.intl]]`, `[[web.us]]` or `[[source.url]]` must check the value first and leave the whole sentence,
link or list entry out. A sentence with a hole in it is a bug. Test with `fixtures/onesite`.

A form in `brand.json` is the whole inflected text (`"loc": "AI WorkDeck'te"`).

## Snapshots

`fixtures/golden/` holds what the default brand gives today: texts that name the brand (tokens already replaced),
colours, fonts, IDs, addresses, the installer configuration and the add-in manifests. They were recorded from the code
before any reader moved to this folder, so an equal snapshot means an unchanged product.

```bash
node brand/tools/snapshot.mjs --compare              # against the golden files; CI runs this on every PR
node brand/tools/snapshot.mjs --against origin/master # every text and value, also those that do not name the brand
node brand/tools/snapshot.mjs --record               # write the golden files again; say why in the PR
```

- `--self-test` proves that the comparison is not blind: it changes one real setting at a time in a copy of the repo
  (bundle id, update feed, data folder, port, host, colour, text) and fails when a change goes unseen.
- The golden files hold the expected values, the collectors read what the code or the build really gives. A collector
  must never build a value from `brand.json` itself: both sides would then come from the brand and always agree.
- `--compare` looks only at texts that name the brand, so other wording changes on master do not disturb it. When you
  replace names in many files, also run `--against` your base: it finds an accident in any other text.
- A new text is reported and does not fail. A changed or missing text fails, and so does any change to a value.
- When a value moves (from a constant to `brand.json`), change the collector in `tools/snapshots/<scope>.mjs` so that it
  reads the new place, and its `mutations` list so that the self-test changes the new place. The golden file must stay
  as it is.
- `strings-code.json` lists names written into program code. An entry goes away when that code reads the brand; record
  again and say so.
- Two files have their own recorder: `backend/properties.json` (`BrandSnapshotTest` in the backend tests) and
  `desktop/packaged.json` (`--packaged <path to the built .app>`, macOS only).
- In the website and mobile repos: `node .brand-kit/brand/tools/snapshot.mjs --compare`, from the repo root. `--golden <folder>` uses another set
  of files.

## Checks

Both scripts take the forbidden values from `aiworkdeck/`: names in every language and form, company, contact, domains,
filing numbers, IDs, ports, SMS names, keys, tagline and lead, the source address, logos and pictures. Nobody keeps a
list by hand.

**`check-source.mjs`** keeps new values out of our source. `baseline/<scope>.json` holds how many each file still has.
A count may go down, never up, and a file that is not listed must have none.

```bash
node brand/tools/check-source.mjs --scope backend          # scopes: desktop frontend backend office-addin plugins repo-other
node brand/tools/check-source.mjs --scope backend --list   # every place
node brand/tools/check-source.mjs --scope backend --lower  # after you removed some: write the smaller counts
node brand/tools/check-source.mjs --write-forms            # after a text uses a new grammar form
```

A line that must keep a value gets a comment `brand-ok: <reason>`; the script lists these lines. In the website and
mobile repos the baseline is `brand-baseline.json` in the repo root; write the first one with `--record`. Delete a
baseline when it is empty; then every file must have none.

**`check-output.mjs`** proves that a build of another brand holds nothing of ours. A value that the built brand has too
(a source address, say) is allowed.

```bash
node brand/tools/check-output.mjs --brand /path/to/your-brand release/mac-arm64 frontend/dist
```

- It searches UTF-8 and UTF-16 text, file names, and archives inside archives (zip, jar, apk, ipa, docx, asar, tar, gzip,
  brotli, PDF). A container it cannot open (7z, dmg, NSIS installer, xz) fails: unpack it and check the unpacked folder.
- It finds a logo as a file, embedded in an icon file and as base64. Give folders with icons generated from the default
  art with `--extra-art`. It cannot find a logo that was redrawn or saved again, or text drawn in a picture; look at
  screenshots for those.

`allow/*.json` lists what both accept, each entry with its reason.

## Interface

`tools/lib/brand.mjs` (ES modules) and `tools/lib/brand.cjs` (CommonJS) export the same functions. They need Node and
nothing else. **Names, arguments and fields are only ever added.**

```js
import { loadBrand, resolveBrand, resolveTokens } from '../brand/tools/lib/brand.mjs'

const loaded = loadBrand()              // AWD_BRAND_DIR or the default brand; throws on TODO unless AWD_BRAND_DRAFT=1
loaded.brand.ids.desktop.appId          // brand.json, palette.json, theme.json and copy.json as they are
const brand = resolveBrand(loaded)      // one JSON object to ship inside a build
resolveTokens('About [[brand]]', brand.tokens.cn['en-US'])
```

| Export | Result |
|---|---|
| `loadBrand({ dir, env, draft })` | `{ dir, id, isDefault, draft, brand, palette, theme, copy }` |
| `resolveBrand(loaded)` | `brand.json` plus `isDefault`, `draft`, `copy`, `theme`, `keys` (`update` and `trial`: PEM or null; `registry` and `pack`: list of PEM) and `tokens[site][locale]` |
| `tokenValues(loaded, locale, site)` | the token table of one language; accepts the locale codes of all three repos |
| `resolveTokens(text, table)`, `resolveDeep(value, table)` | text or nested texts with tokens replaced; an unknown form throws |
| `assetPath(loaded, 'logo.mark')` | absolute path, or null when the brand has none |
| `publicKeys(loaded, 'update' \| 'registry' \| 'pack' \| 'trial')` | PEM text |
| `enabledSites(loaded)`, `canonicalLocale(code)`, `brandDir(env)` | small helpers |

Browser code imports `tools/lib/tokens.mjs`, which holds only the token functions and has no Node imports.
