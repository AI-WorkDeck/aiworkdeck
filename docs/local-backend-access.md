<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Local desktop backend access

Every desktop launch generates a fresh 256-bit credential in the main process. The owned Java child receives it through its environment, and the main process attaches it only to approved application requests. It is never placed in renderer storage, URLs, command arguments or logs. Restarting that child preserves the launch credential; starting another shell generates a different one.

An occupied backend port is always skipped, even if the listener reports an initialized wizard or an identical build. The shell neither adopts nor stops that listener. An explicitly configured occupied port fails instead of taking ownership. This also applies to stale and legacy listeners.

Local-mode admission checks loopback peer, Host, proxy headers, Origin and credentials for reads and mutations. Browser preflight cannot execute a controller. A missing configuration fails closed. Server deployments retain their existing session authentication.

## Supported clients

| Client | Authentication and boundary | Regression coverage |
| --- | --- | --- |
| Main desktop window | Per-launch header added by the main process to the selected backend, only for trusted app frames | Native Chromium read/write; real Java launch, CRUD and supervisor restart; window replacement unit coverage |
| Trusted plugin iframe | Only its own static assets receive the header; business operations use the permission-checked parent SDK | Native asset success/direct API denial, plugin/SDK contracts |
| Built-in PDF viewer | Main-window-owned guest, GET/HEAD of numeric file download routes only | Native viewer initialization and download requests |
| Monaco text comparison | Separate loopback iframe with no preload or backend authority; validated per-pane text/options/result messages | Native changed/reopened documents, two panes, stale messages, reload/dispose, navigation, side/inline layout, locale and worker performance |
| LOWA editor | Separate editor partition; existing host bridge supplies document data | Native partition worker/shared-memory check; full installed-editor workflows remain platform acceptance work |
| Browser panes and untrusted frames | No ambient desktop credential | Native direct requests, iframe workers and browser-pane service worker denied |
| Main-window workers | Intersecting `worker-src 'none'` policy, preserving existing CSP | Native classic/module/blob/SharedWorker attempts and service-worker registration at startup/reload; installed application checks in CI |
| Office and WPS add-ins | Existing `awdt_` device credential, validated by the device-token resolver; connected-client API routes retain user/project authorization | Real Java valid/invalid/revoked token reads/writes and add-in unit contracts; native Office/WPS acceptance is separate |
| Git clients | Existing Basic password containing a resolver-validated device credential, only on Git transport/object routes | Valid/invalid/revoked/cross-user credential regression; existing repository authorization retained |
| MCP clients | Existing enabled, hash-validated `awdm_` bearer on POST `/mcp`, with no Origin | Real Java valid/invalid/revoked credential checks; desktop launch credential required for enabling/disabling MCP |
| OAuth callbacks | Only the two existing GET callbacks; controllers validate their independent one-use state | Narrow path/method admission tests and existing OAuth tests |
| Mobile/cloud bridges | Existing authenticated device/session contracts; desktop-local receive controls require the launch credential | Backend suites and connected-client route checks; no anonymous local bridge |
| Local core gateway | Same admission boundary as the full backend; device/MCP requests cannot enter local-owner core handlers | Real gateway GET/mutation and independent-token tests |
| Quickstart and development browser | Isolated ordinary server account/session; private browser profile and debugging pipe perform automatic sign-in | Launcher tests, dev-profile non-admin/user-isolation tests, clean-checkout quickstart CI through rendered seeded documents |
| Build, CDS and test launchers | Synthetic per-launch credentials through the environment; authenticated health probes | Desktop tests and adapted CI/harness entry points |

The main application has no worker exception. File workers cannot reliably receive a restrictive response CSP through Electron's response-header hook, so Monaco runs in its separate HTTP canvas instead. The canvas has no document HTTP endpoint: text stays in memory and travels only through its owned frame's message bridge. Its CSP blocks backend connections, and its real worker cannot create nested workers or import backend scripts.

## Validation and remaining platform gates

Run the backend suite, desktop suite, locale checks and add-in tests. With frontend dependencies and H5 assets built, the following native tests use synthetic data and hidden windows:

```sh
cd desktop
npx electron tests/backend-access-token.electron.cjs
npx electron tests/doc-diff-worker-policy.electron.cjs
npm run test:local-backend-native
```

The Java test requires the candidate backend jar and Java 21. Native Mac checks do not substitute for Windows cross-account execution, installed Office/WPS read/write/revocation, or packaged application acceptance. The clean-checkout quickstart job must reach the rendered four-document demo with real PostgreSQL; fixture/H2 tests are not that acceptance. Mac setup timing and the authenticated Docker replacement remain separate follow-up work. See [quickstart prerequisites](getting-started.md) and [Docker demo retirement](demo.md).
