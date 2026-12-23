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
