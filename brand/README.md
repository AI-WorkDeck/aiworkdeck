<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Brand folder

A brand is one folder: names, company, addresses, keys, IDs, colours, fonts, pictures, legal texts and switches. All
three repos (this one, aiworkdeck-website, aiworkdeck-mobile) build from it. `aiworkdeck/` is the default brand and
`fixtures/acme/` is a made-up brand for tests. `fixtures/onesite/` is a second one that looks like a first licensee:
mainland site only, Chinese and English only, no optional blocks.

## Make your own brand

Step by step, in Chinese: [docs/rebranding.zh-CN.md](../docs/rebranding.zh-CN.md).

1. `node brand/tools/new-brand.mjs /path/to/your-brand --id ... --domain ...` makes the folder and two key pairs. What it
   cannot know is a `"TODO ..."` value. The private keys go to `/path/to/your-brand-private`.
2. Check it: `node brand/tools/validate.mjs --draft /path/to/your-brand`. It lists the open items.
3. Build with `AWD_BRAND_DIR=/path/to/your-brand` (absolute path) in every build step. For a development build with
   open items, also set `AWD_BRAND_DRAFT=1`; they show as `TODO`.
4. Before a release: `node brand/tools/validate.mjs --release /path/to/your-brand` must pass, and
   `node brand/tools/check-output.mjs --brand /path/to/your-brand <build output>` must find nothing.

Number your builds `X.Y.Z-<brand id>.<n>`, for example `0.100.0-acme.2`, where X.Y.Z is our release; a higher `<n>` reaches
installed apps as a patch (backend and web UI only), so a change to the desktop shell, the installer or the bundled
services needs a release with a higher X.Y.

Do not edit any tracked file. After a full build, `git status --porcelain` must print nothing. See "Keep up with our
releases".

**Never put a secret in the folder:** no private keys, certificates, keystores, provisioning profiles, API keys or
passwords. They stay in your CI secrets and on your servers. The validator refuses the usual file types.

For the default brand, `validate.mjs` also compares `trust.registryKeys` with the keys in the backend's
`application.yml`, for as long as that file holds them. A key added or removed in one place only fails the check.

### Keep up with our releases

Your fork has two branches. `master` is always the same as ours, so it can only fast-forward. `my-brand` is one of our
releases plus the workflow file of your own (next section) and nothing else; we never have a file of that name, so merging cannot
conflict.

Once:

```bash
git clone https://github.com/my-org/aiworkdeck.git && cd aiworkdeck
git remote add upstream https://github.com/AI-WorkDeck/aiworkdeck.git
git fetch upstream --tags
git switch -c my-brand v0.100.0     # the release you want to build, not the newest commit
# add .github/workflows/my-desktop.yml, then:
git add .github/workflows/my-desktop.yml && git commit -m "Build workflow of my brand"
git push -u origin my-brand
```

In the settings of the fork make `my-brand` the default branch. GitHub shows the button "Run workflow" only for files on
the default branch.

For each of our releases:

```bash
git fetch upstream --tags
git switch master && git merge --ff-only upstream/master && git push origin master
git switch my-brand && git merge v0.100.1 && git push origin my-brand      # the next release you want to build
```

If `--ff-only` refuses, someone committed to `master` of the fork: move that commit to `my-brand`.

### Build the desktop app on GitHub

Enable Actions in the fork. On the branch `my-brand` this is `.github/workflows/my-desktop.yml`:

```yaml
name: My desktop app
on:
  workflow_dispatch:
    inputs:
      version: { description: '0.100.0-mybrand.1', required: true }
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

On your own computer: `AWD_BRAND_DIR=/path/to/my-brand desktop/scripts/build-app.sh 0.100.0-mybrand.1`.

## Files

| Path | Content |
|---|---|
| `brand.json` | names, company, sites and hosts, update feed, keys, IDs, messages, switches; every key is described in `schema/brand-schema.json` |
| `palette.json` | colours for light and dark, and the phone colour groups. `web` holds other values for the website; leave it out and the website uses the main colours |
| `theme.json` | fonts, corner radius, shadows, gradients, frosted glass |
| `copy.json` | edition, tagline, lead and other short lines |
| `pricing.json` | what you sell, optional; see [Prices](#prices) |
| `logo/`, `art/`, `fonts/` | pictures and font files named in the JSON files |
| `keys/*.pub.pem` | public keys, one Ed25519 key per file |
| `legal/<site>/<lang>/` | `terms.md`, `privacy.md`, `mobile-privacy.md`, `marketplace-terms.md`. A brand must bring the first two for each of its sites (`cn`: `zh-CN`, `intl`: `en-US`) |
| `templates/` | emails and blank documents, see `templates.md` |
| `store/<channel>/<locale>/` | store texts, one plain file per field |
| `skills/<name>/SKILL.md` | optional: AI skills of your own that the desktop app brings along. The header needs `name` (same as the folder), `version` and `languages`, the instructions follow as text. Further texts may go into `references/`. No scripts or programs, no tokens, and no name of a skill that comes with the app (`backend/skills` and the built-in plugins). Example: `fixtures/acme/skills` |

When another company operates one of your sites, name it in `sites.<id>.company`. That site then shows only its values, in
the footer, on the company page and for `[[company]]`; whatever belongs to no site (copyright, installer, About window)
keeps the company in `company`. Our own `intl` site is an example. With one company, leave the key out.

A key under `sites.<id>.hosts` that is absent means the service is not offered on that site and no request is made;
nothing is derived from another address. Without `registry` there is no marketplace.
`firmPortals` lists the firm portals that may receive the phone's session, as host plus path
(`portal.example.com/all`, no `https://`, no wildcard); when it is absent the phone sends its session to no portal.
`fileDownloads` lists hosts of your own (host names only) from which the desktop app may fetch file bytes directly, through
an address that `cloudBackend` signs for 90 seconds; when it is absent every file comes through `cloudBackend`. Name such a
host in the privacy texts of the site before you add it. For the default brand `tools/tests/download-hosts.test.mjs` checks this.

### Pictures

| Key | Size | Used for |
|---|---|---|
| `logo.mark` | square SVG, or square PNG of at least 1024 px, transparent; `validate` refuses other shapes. (Our own mark, 778x688, is older than the rule and the one exception.) | favicon, in-app mark, tray |
| `logo.markMono` | the same in one colour | tray, Android themed icon |
| `logo.lockup` | mark and name side by side, transparent | sign-in, website header, emails |
| `logo.lockupOnDark` | the same for dark backgrounds, optional | the same places in dark mode |
| `logo.locales.<language>.lockup`, `.lockupOnDark` | optional: another picture for one language, for example `en-US`, when the name in it is different | the same places in that language |
| `appIcon.desktop`, `appIcon.mobile` | 1024x1024 PNG (mobile: no transparency) | installers, iOS, stores |
| `appIcon.androidForeground`, `.androidMonochrome` | 432x432 PNG, drawing inside the middle 66% | Android launcher |
| `appIcon.office` | square PNG, readable at 16 px | Office and WPS ribbon |
| `art.dmgBackground` | 660x420 PNG, and `@2x` next to it | macOS installer window |
| `art.installerSidebar`, `.installerHeader` | 164x314 and 150x57 BMP | Windows installer |
| `art.og` | 1200x630 PNG | share picture of the website |

### Switches worth a look

| Key in `brand.json` | Set it to `true` when |
|---|---|
| `features.darkMode` | you offer a dark theme; `palette.json` then needs `roles.dark`. `new-brand.mjs` has already written one, so the switch is enough |
| `sites.<id>.legal.crossBorderConsent` | an AI model you use runs outside the country of your users. The app then asks for their consent |
| `sites.<id>.legal.aigcProducer` | (a company name, not `true`) you offer the phone assistant in mainland China. Its answers then carry the AI-generated content label with this name, once the server also sets `AWD_ASSISTANT_AIGC_LABEL_ENABLED=true` (off by default). The desktop app also writes it as a hidden file property into the Word, PowerPoint, Excel, PDF and PNG files its AI creates from scratch with your platform models, with no server setting. Absent = no label in either place |
| `features.community`, `.chatRoom`, `.quiz`, `.membershipTiers` | you want our forum, chat room, fun quiz or member levels on your website. Absent = off |

### Prices

Without `pricing.json` your product sells nothing: no price, plan, top-up or paid marketplace item is shown anywhere. What
AI use costs your users is then only a setting of your own server. To sell something, write the file:

```json
{
  "cn": {
    "pro": { "name": { "zh": "专业会员", "en": "Pro" }, "monthly": 9900, "intro": 1900, "credits": { "monthly": 50000, "weekly": 15000 } },
    "topUp": { "amounts": [5000, 10000] },
    "marketplace": { "authorPercent": 70, "paidSubmissions": true }
  }
}
```

- One entry per site. `cn` counts in fen, `intl` in US cents: `9900` is ¥99.00 or $99.00, `1050` is ¥10.50 or $10.50.
- Every block is optional and counts by itself: `pro` (the plan, 30 days), `topUp`, `unlocks` (one-time purchases) and
  `marketplace`. What is absent is not sold on that site. An empty block is an error.
- `unlocks` are one-time purchases for the clipboard and the file stage, sold on the website. The app no longer limits either
  of them (since 0.100.0), so a new brand leaves this block out. Our own brand must keep both prices.
  Limits that protect your server (storage, file size, how long files are kept) are settings of the server and stay.
- `intro` is the price for each of the first three months. `credits` is the AI use included, in the same unit.
- `pro` and `topUp.amounts` apply to the website and the desktop app, for `cn` also to the Android app, which pays with
  WeChat. **The other phone apps sell only what `products` names:** iOS (`appstore`), the WeChat mini program (`wxvp`) and
  Android outside mainland China (`googleplay`), each with the product id you made in that shop.
- A product id has at most 40 small letters, digits, dots and underscores; for `wxvp` no dots, and at most ¥100.00 an item.
- The file decides about new orders only. An order keeps what was bought and its price, so it is fulfilled after you changed
  a price or removed a product.

**Before each release, compare the prices with the shops.** `validate.mjs` prints every price on a line of its own that
begins with `sells`. Put these lines next to the prices in App Store Connect, Google Play Console and the WeChat console.
Nothing else does that: your server credits the amount in this file, whatever the shop charged.

### Copyright and the original project

The copyright line of your brand is `© <year> <your company>`, without "contributors" and without a trademark claim. The
licence and notice pages also show `resolveBrand().upstreamNotice`, the line about the original project, word for word in
every language. `check-output.mjs` accepts that line and nothing else of ours. The default brand keeps its own texts.

### What a brand folder cannot change

- **Some colours of the document editor.** The row and column headings in Excel files keep the green and grey of the
  default brand; in dark mode the ruler and the scroll bars of the editor keep its greys too. The editor engine draws
  them and has these colours built in. To change them you must build an engine of your own, see `desktop/lowa-build`.

## Tokens in texts

Source texts name the brand with tokens, replaced once when a language is loaded, never on text a user typed.

| Token | Value |
|---|---|
| `[[brand]]`, `[[brand.short]]` | product name in the language |
| `[[brand.edition]]` | edition of `copy.json`, for example "Community Edition" in our own product. Never write an edition into a text |
| `[[brand.tagline]]` | tagline of `copy.json`: `zh` in zh-CN, `zh-Hant` in zh-TW (or `zh` when there is none), `en` otherwise |
| `[[brand:<form>]]` | name in a changed form, for languages that need one (`forms.json`): Turkish and Korean endings, and `comp` for German compounds (`[[brand:comp]]-Konto` gives `AI-WorkDeck-Konto`) |
| `[[company]]`, `[[company.short]]` | company name of the active site, Chinese in zh-CN and zh-TW, English otherwise |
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
- The website is always read at the time in `fixtures/golden/website/clock.json`, never at the time of today: some of its
  legal texts change by themselves on a date, and the comparison must not fail on that day without a change. So it does not
  see what such a text says later; the website's own `scripts/verify-cn-legal.mts` checks every phase. Move the time only
  together with `--record`, and say why.
- A new text is reported and does not fail. A changed or missing text fails, and so does any change to a value.
- A token that no program replaces fails, in a new text too: a user would see `[[brand]]`.
- Every check says how much it looked at, and fails when that is nothing.
- Texts are read through the program's own functions (`buildMessages()` of the frontend, `t()` of the add-in,
  `getDictionary()` of the website). A token that the program does not replace yet is therefore a difference.
- `--against` reads each revision with the brand folder of that revision.
- When a value moves (from a constant to `brand.json`), change the collector in `tools/snapshots/<scope>.mjs` so that it
  reads the new place, and its `mutations` list so that the self-test changes the new place. The golden file must stay
  as it is.
- `strings-code.json` lists names written into program code. An entry goes away when that code reads the brand; record
  again and say so.
- Two files have their own recorder: `backend/properties.json` (`BrandSnapshotTest` in the backend tests, which compares and never writes; the comparison stops when the file is missing) and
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
  brotli, PDF). Windows installers, 7z, dmg, xz and the like it unpacks with 7-Zip, also one inside the other. Install it first
  (macOS: `brew install sevenzip`, Ubuntu: `sudo apt install 7zip`, Windows: 7-zip.org). A container that stays closed fails.
- It finds a logo as a file, embedded in an icon file and as base64. Give folders with icons generated from the default
  art with `--extra-art`; the finished icons of our own releases are known already (`allow/default-art.json`, kept with
  `tools/default-art.mjs`).
- In finished pages (`.html`, `.plist`) a token that was not replaced fails too.
- **What it cannot find:** a logo that was redrawn or saved again; text drawn in a picture; a name, host or key that a
  script puts together from pieces when it runs (`"AI Work" + "Deck"`); a port as a bare number; a Chinese name of two
  characters in UTF-16 with other Chinese text right next to it. Look at screenshots of the finished product as well.

`allow/*.json` lists what both accept, each entry with its reason.

## Interface

The loader and `validate.mjs` run on Node.js 20 or newer. `snapshot.mjs` and the tests need 22.15 or newer and say so.

`tools/lib/brand.mjs` (ES modules) and `tools/lib/brand.cjs` (CommonJS) export the same functions. They need Node and
nothing else. **Names, arguments and fields are only ever added.**

```js
import { loadBrand, resolveBrand, resolveTokens } from '../brand/tools/lib/brand.mjs'

const loaded = loadBrand()              // AWD_BRAND_DIR or the default brand; throws on TODO unless AWD_BRAND_DRAFT=1
loaded.brand.ids.desktop.appId          // brand.json, palette.json, theme.json, copy.json and pricing.json as they are
const brand = resolveBrand(loaded)      // one JSON object to ship inside a build
resolveTokens('About [[brand]]', brand.tokens.cn['en-US'])
```

| Export | Result |
|---|---|
| `loadBrand({ dir, env, draft })` | `{ dir, id, isDefault, draft, brand, palette, theme, copy, pricing }`; `pricing` is null without `pricing.json` |
| `resolveBrand(loaded)` | `brand.json` plus `isDefault`, `draft`, `copy`, `theme`, `pricing` (or null), `upstreamNotice`, `keys` (`update` and `trial`: PEM or null; `registry` and `pack`: list of PEM) and `tokens[site][locale]` |
| `tokenValues(loaded, locale, site)` | the token table of one language; accepts the locale codes of all three repos |
| `resolveTokens(text, table)`, `resolveDeep(value, table)` | text or nested texts with tokens replaced; an unknown form throws |
| `assetPath(loaded, 'logo.mark')` | absolute path, or null when the brand has none |
| `lockupPath(loaded, 'en-US', { onDark })` | absolute path of the lockup for a language |
| `publicKeys(loaded, 'update' \| 'updateNext' \| 'registry' \| 'pack' \| 'trial')` | PEM text |
| `enabledSites(loaded)`, `canonicalLocale(code)`, `brandDir(env)` | small helpers |

Browser code imports `tools/lib/tokens.mjs`, which holds only the token functions and has no Node imports.
