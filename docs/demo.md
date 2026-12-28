<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Local demo

The anonymous Docker demo has been retired because loopback access alone does not establish which OS user owns the backend. Existing demo volumes and files are preserved. Do not delete them to upgrade.

Use the authenticated one-command [quickstart](getting-started.md) (mainland China users download the fixed-version source tarball from Beijing OSS and verify its SHA256 first; both prebuilt backend resolution and browser document editor installation are enabled by default without setting environment variables, with `AWD_NO_PREBUILT=1` and `AWD_NO_EDITOR=1` to disable for troubleshooting):

```bash
./scripts/quickstart.sh
```

Prerequisites: a running Docker daemon with Compose v2, JDK 21, Node.js 22+ and an installed Chrome/Edge browser (Chromium also works on Linux); Maven 3 is only required when building locally or falling back from prebuilt verification. The command creates its own account and browser profile, installs and checksum-verifies the browser document editor (degrading to read-only preview if download/verification/build fails without loading unverified engine files), seeds pre-built sample revisions/evidence-links/diverging-draft (labeled "Sample" on the page), and opens the demo automatically. No manual login or model key is required. Timing covers everything from running the first documented command (source tarball download or `git clone`) through completing all three walkthrough tasks (AI revision accept/reject, evidence jump to quoted sentence, and draft merge), including downloads, failures, retries, and any fallback to local build.

The replacement authenticated Docker entry is planned for 0.95.1 (tracked in the maintainer backlog as dev-board 2447). The old container command and `demo/run.sh` deliberately fail before modifying data. A warmed build is not evidence of fresh-clone setup time; actual stage timings are recorded by the quickstart acceptance job.
