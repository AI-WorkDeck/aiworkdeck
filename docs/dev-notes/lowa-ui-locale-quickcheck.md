# LibreOffice WASM Editor UI Locale Quick Check

This note describes how to verify that the embedded LibreOffice WASM (LOWA) editor follows the selected **app** language in AI WorkDeck.

## Background

- Since the `24.2.8-zhcn-r8` engine (v0.86), AI WorkDeck builds its own LibreOffice WASM engine with the `zh-CN` UI language pack included, and `zh-TW` was added in `r11` (v0.92). See `desktop/lowa-build/README.md`.
- The editor hides LibreOffice's native menubar and toolbars (`chromeHidden`) and uses AI WorkDeck's own localized toolbar. The editor UI language is driven by the app language via `lowaUiLang` in `frontend/src/locales/registry.js`.
- Keep UI locale configuration separate from bundle contents, and keep UI language separate from rendering Chinese text inside the document body.

## Prerequisites

- A non-sensitive sample `.docx` file.
- Record the tested setup before running the check: OS, exact desktop version, release source (packaged release vs. local build), and which UI surfaces you examine (app toolbar, right-click context menu, native dialogs).

## Verification Steps

Repeat the following steps for each supported app language in order:

1. **简体中文 (`zh-CN`)**
   - Open **Settings → Language** and select **简体中文**.
   - Open the sample `.docx` file in the editor.
   - Check whether the editor's toolbar, right-click context menu, and dialogs (for example **Insert → Table**) follow `简体中文`.
2. **繁體中文 (`zh-TW`)**
   - Open **Settings → Language** and select **繁體中文**.
   - Open the sample `.docx` file in the editor.
   - Check whether the editor's toolbar, right-click context menu, and dialogs (for example **Insert → Table**) follow `繁體中文`.
3. **English (`en`)**
   - Open **Settings → Language** and select **English**.
   - Open the sample `.docx` file in the editor.
   - Check whether the editor's toolbar, right-click context menu, and dialogs (for example **Insert → Table**) follow `English`.

## Findings Template

When reporting results on [#66](https://github.com/AI-WorkDeck/aiworkdeck/issues/66), include:

```markdown
- **OS / Desktop Version / Release Source:** <e.g., Windows 11 / 0.94.4 / GitHub Release>
- **App Language Tested:** 简体中文 / 繁體中文 / English
- **UI Examined:** App toolbar, right-click menu, dialogs (e.g. Insert → Table)
- **Exact Steps Performed:** <steps followed>
- **Result:** <whether each UI surface followed the selected app language>
- **Limitations:** <any dialog or surface that could not be reached or tested>
```
