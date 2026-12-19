# Embedded Editor UI Locale Quick-Check Runbook (#66)

This quick-check runbook helps contributors verify whether the embedded editor UI supports `zh-CN` out of the box (parent tracking issue: #66).

## Steps

1. **Install / open the latest desktop release** of AI WorkDeck.
2. **Open any `.docx` file** in the embedded editor.
3. **Open Language Settings → User Interface** in the embedded editor.
4. **Check the available UI languages** and capture a screenshot:
   - `[Screenshot placeholder: Language Settings -> User Interface dropdown]`
5. **Interpret the result (Option 1 vs Option 2 in #66)**:
   - **Lists `zh-CN` / Simplified Chinese**: Option 1 applies — the embedded editor already ships Chinese UI localization, so integration only needs to pass/persist the locale setting.
   - **English only**: Option 2 applies — Chinese UI localization is not bundled yet and requires supplying/building the `zh-CN` language pack.
6. **Report your findings**: Post your OS, app version, screenshot, and whether `zh-CN` appeared as a comment on issue #66.