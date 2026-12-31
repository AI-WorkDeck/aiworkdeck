<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Changes to the brand folder format

Each entry says what a brand folder must add. New optional keys have a neutral default (feature off, link hidden) and
never fall back to a value of the default brand. `schemaVersion` goes up only when a brand must change something.

## schemaVersion 1

First version.

- `sites.<id>.caseLibraryOpen` (optional): `false` while the server at `hosts.caseLibrary` is not running yet. The app then
  does not offer the case library of that site, but still treats the address as an official one. A missing key means open.
  This one is on by default because naming `hosts.caseLibrary` is already the choice to offer it; a brand without a case
  library leaves out the address.
Added later, all optional:

- `update.nextPublicKey`: a second key the desktop app accepts for the update manifest. Without it only `publicKey` is accepted.
- `pricing.json`: what the brand sells. Without it nothing is sold or shown. Product ids have at most 40 characters.
- `features.community`, `features.chatRoom`, `features.quiz`, `features.membershipTiers`: off when absent.
- `skills/`: AI skills of your own. Without the folder the app has only ours.
- `sites.<id>.company`: the company that operates this site, when it is not the brand's company. Without it the site names
  the company in `company`, as before. When it is there, all of its values replace those of `company` on this site.
- `company.postalAddress`: the registered address in parts, for search engines. Without it they get it as one line.
- `assets.logo.locales`: another lockup for single languages. When absent, every language uses `assets.logo.lockup`.
- `glass` in `theme.json`: the frosted-glass look of the desktop app. Without it the setting is not offered and every surface is solid.
