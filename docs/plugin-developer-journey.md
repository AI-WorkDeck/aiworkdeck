<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# From an idea to a plugin you can submit

[简体中文](plugin-developer-journey.zh-CN.md) · [Plugin guide](plugin-guide.md) · [Plugin spec](PLUGIN_SPEC.md)

This guide is for external developers who build plugins with an AI agent. Get the plugin working on your own machine first, then apply to distribute it through the marketplace. You do not need developer status to build a web-only plugin locally. SDK 1.6, the host compatibility fixes described here and the new developer center reach production only after the matching client release and website deployment. Testing the source code does not upgrade a client you have already installed.

Some of the linked reference documents are in Chinese only. They are marked "(Chinese)".

## 1. The task to give your agent

Copy the request below and replace the checklist features with your own use case:

> First read sdk/plugin-sdk/README.md, SERVICES.md and manifest.schema.json from AI WorkDeck. Build a checklist helper: it takes text the user pastes in, removes duplicate lines and blank lines, supports a checkbox or a numbered format, remembers the chosen format in a user-scoped setting, follows the host theme and fits a narrow panel. By default it does not call AI, does not use the network and does not read project files, so its permissions are empty. Follow the directory layout of examples/checklist-helper, and do not modify the SDK copy. Validate and package it first, then install it in a dedicated test project and, from its real entry point, try the settings, closing and reopening, disabling and uninstalling. Record the errors you hit and how you fixed them. Once I have developer status, submit it with the dedicated submission token I provide in a secure environment and check that it is pending review; do not publish it automatically. Do not ask me for platform cookies, and do not approve permissions that you requested yourself.

The agent can be Codex or any other development tool that can work with local files. External agents and the in-product agent are two separate routes: an external tool writes files on disk, while the in-product agent uses the existing project file tools and the `plugin_dev_scaffold` and `plugin_dev_install` tools to develop directly inside a project. If an API is not available, do not substitute a "simulated success".

## 2. Create and validate

Install Node.js 20 or later, then get this repository or the full template from the development page on the website. The CLI needs `sdk/plugin-sdk/` from the same package, so do not download the script alone.

```sh
node scripts/plugin-dev.mjs init ./my-checklist --id my-checklist
node scripts/plugin-dev.mjs validate ./my-checklist
node scripts/plugin-dev.mjs package ./my-checklist --out ./my-checklist-0.1.0.zip
```

The skeleton that `init` creates includes a sample read-only calendar tool and declares the `tasks` permission. If your plugin needs neither, as with the checklist in section 1, remove the sample from `tools` and set `permissions` to `[]`.

`manifest.json` must be at the root of the ZIP, and `frontendEntry` or `contributes.views[].entry` must point to a file under `web/` in the package. Put default setting values in `default`; `$schema` only helps your editor validate the file. Give each new version a higher semantic version number. The website currently accepts only three-part `x.y.z` versions, without an `-rc` or `+build` suffix, although local validation allows those suffixes. Use the same version of the SDK, the types and the schema, and do not edit the distributed copies. An existing ZIP is never overwritten: to package again, choose another output name or move the old file away yourself.

Start from the working [checklist helper](../examples/checklist-helper/) where you can. It uses only the host's settings interface and needs no external account, model credit or network permission.

## 3. Install: choose the route that fits your environment

### Desktop client

1. Create a dedicated test project. Enable **Plugin Development** in the **Marketplace**; its entry then appears in the workbench.
2. Drag the source folder from Finder or File Explorer into the project's **Explorer**. The folder name must match `manifest.id`, and the full directory structure must be kept. Dragging in a folder depends on the desktop host's file bridge, so this step does not work in an ordinary browser.
3. Find the source in the Plugin Development panel and click **Install Locally**. The plugin's entry should appear straight away; click it to open the real plugin panel.
4. After you change the source in the project, wait for it to finish saving, then click **Reinstall**. Reinstalling does not watch files, and changes made on disk outside the project are not synced into a project you have already imported.

### Browser development environment, or let the in-product agent build it

1. In the Plugin Development panel, click **New Plugin** and enter a stable ID and a display name. You can also have the in-product agent call `plugin_dev_scaffold`, which returns the `folderId` of the source.
2. Open the generated manifest and `web/index.html` in the file tree and save your code into them. Use the project file tools to add more files. Do not use "New Word document" to create a `.txt` or `.js` file, because that produces an Office document.
3. Wait for the files to finish saving, then install with `plugin_dev_install(folderId)` or the button in the panel. The full instructions for the in-product agent are in the [plugin development assistant](../backend/skills/plugin-dev/prompt.md) (Chinese).

### Optional: install and diagnose from the CLI

This route works only with a **test host that requires sign-in**. It does not work with the desktop client: each time the desktop client starts, it creates a new launch token and rejects any local request without it. The CLI does not send that token, so `status --endpoint` and `install` fail with "Host rejected request". Use the Plugin Development panel there. Do not try to extract the token, and do not turn off the host's protection.

Take the port from the actual address of the **test host** you are running; do not assume that an example port is right. Replace `PORT`, `PROJECT_ID` and `FOLDER_ID` below:

```sh
node scripts/plugin-dev.mjs status --endpoint http://127.0.0.1:PORT --project-id PROJECT_ID
node scripts/plugin-dev.mjs install --endpoint http://127.0.0.1:PORT --project-id PROJECT_ID --folder-id FOLDER_ID
```

The project ID is the `projectId` in the workbench address. `status` returns the plugin sources already in the project, with their `folderId`. A path on disk is not a `folderId`, and `install` does not accept a source directory. Set a valid session in the `AWD_SESSION_ID` environment variable; the CLI cannot bypass the administrator check. If you have no suitable session, use the Plugin Development panel while signed in; users should not be asked to provide credentials in a chat. Do not write `dev/install .`: `dev` and `install` are two separate command names.

## 4. Debug and check

First confirm that the page loads, the SDK handshake completes and one real main action works. Then check the theme, a narrow panel, long text, saved settings, closing and reopening, and that the entry updates when you disable, enable and uninstall the plugin. If installation fails, the development panel keeps the detailed error; fix it and try again. If a change has no effect, first compare the save status, the source version and the installed version.

| Symptom | What to check and do |
| --- | --- |
| `$schema` / `default` is rejected | Hosts from before this fix parse these fields inconsistently. Use a test build that includes the fix, and do not alter the SDK to hide the problem |
| Waiting for the host never ends | The synchronous SDK script must come before your own code. Opening the HTML file directly gives you no real host bridge |
| `unknown_method` | This host does not support the API you called. Check its version and capabilities, and show an upgrade message the user can act on |
| `permission_denied` | Check the manifest's minimum permissions, project access and trusted host authorization. Do not widen the request to every permission |
| A network or MCP service is unavailable | Explicitly authorize the development service in the host settings, then connect. Authorize it again after the manifest changes |
| Submission returns `version_not_newer` | Check your own submissions first, including pending and rejected versions. Fix the plugin, raise the version number and submit again |
| A timeout leaves it unclear whether the upload went through | Run `submissions` or look in the developer center first. Do not retry the upload automatically |

`dev/host-simulator.html` in the website template is only for debugging the bridge contract in a browser. It returns simulated data or `host_required`. It does not prove that file permissions, account sign-in, MCP, payment, a real installation or review will work. Do not add `allow-same-origin` to the iframe, put platform keys in the web page, or loosen the CSP to work around a failure.

If your plugin has its own accounts, subscriptions or MCP, go on to the [service validation](plugin-services-validation.md) (Chinese) and run it against a real host. Passing with the checklist helper and the simulator does not replace that validation. Test disconnection, expiry, unfinished payment, account switching and channel failure first, then the successful path.

## 5. Apply as a developer and keep your details current

The official entry point is the developer center on the website: `/zh/plugins/developer` on the China site and `/en/plugins/developer` on the international site. The plugin development page and the account page both link to it. Sign in to your own website account, fill in whether you are an individual or an organization, a display name, contact details, what you will develop and the permissions you intend to request, then submit the basic profile for review. During the initial period, the developer application and the basic profile review are free. Existing plugin prices, service subscriptions and platform model charges follow their own rules; this is not a promise that every plugin or model is free.

Contact channels already verified on the account and those you enter yourself are checked separately. An approved developer profile means only that the platform has completed a basic maintainer check. **It is not identity verification, proof of an organization's legal standing or a security certification.** Do not upload identity documents, client documents or unrelated sensitive material. Private contact details are visible only to you and the platform's reviewers, and are not placed in the public plugin registry.

The statuses are draft, pending review, approved, rejected and suspended. If you are rejected, you can revise the profile as advised and apply again. Changing core details that were already approved requires another review. The back office keeps profile versions, review comments and review records, linked to the plugins under the author's account with their versions, statuses and the permissions they actually declare. A suspension blocks new submissions and new approvals. Whether a plugin that is already published is withdrawn is decided in a separate withdrawal process.

A plugin ID belongs to the account that submitted it, and changing `manifest.author` does not transfer ownership. A change of account or maintainer is checked manually by the platform. Developer status and the review of each plugin version (content, permissions, dependencies and security) are two independent processes; passing the first does not automatically pass the second.

## 6. Submit and check status

After your profile is approved, create a dedicated submission token in the developer center. It is shown only once. Store it in the environment variable `AWD_PLUGIN_TOKEN` in a secure local environment, and keep it out of source code, the ZIP, command arguments, chats and CI logs. The token can only submit your own plugins and query your own submissions. You can revoke it at any time, and the page where you create it shows how long it is valid.

```sh
node scripts/plugin-dev.mjs submit ./my-checklist --endpoint https://www.aiworkdeck.com/api/plugins --price-cents 0
node scripts/plugin-dev.mjs submissions --endpoint https://www.aiworkdeck.com/api/plugins
```

On the international site, change the endpoint to `https://www.workdeck.ai/api/plugins` and use an account and token from that site; accounts and profiles are not automatically shared between the two sites. The CLI does not follow redirects, sign in for you or retry uploads. `pending` means that the submission was received; maintainers then check, review, sign and list it. Rejection comments appear in your developer center; make the changes and submit again with a higher version. Isolated test submissions of the example are not published to the production marketplace.

## 7. What the main product offers plugins

| Need | Public entry point and actual limits |
| --- | --- |
| The plugin's own settings | `settings` in the manifest, scoped to installation, user or project. The trusted host stores secrets and does not return them to the iframe |
| Platform AI and credit | `awd.ai.request` uses the platform's capability and the user's credit; `awd.chat.send` starts a visible agent workflow |
| Your own accounts | `contributes.connections`, with a bearer token or OAuth PKCE for a public client. The connection is completed in the host's trusted UI |
| Plugin MCP | `contributes.mcpServers` declares a public HTTPS streamable-http service with fixed tools and schemas. Once authorized, the host's agent can call it. Arbitrary stdio processes are not supported |
| Your own paid service | Fixed subscription-status operations and a `checkoutUrl`. Payment is handled by your own provider; the host does not collect or split payments on that basis |
| Charging through the platform marketplace | Uses the existing pricing, entitlement and review processes, separate from developer status and external subscriptions |

For exact parameters, return values and cancellation behavior, see [SERVICES.md](../sdk/plugin-sdk/SERVICES.md) and the [SDK README](../sdk/plugin-sdk/README.md) (both Chinese). Production OAuth, payments and external MCP must each be tested against the real service; a passing local checklist example does not show that they work.
