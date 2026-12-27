<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Embedded Office regression fixtures

Synthetic documents with generated Office payloads and a cached preview. No customer documents or executable macros are included. The small macro container tests format handling only, not VBA execution or retention.

The DOCX story fixtures cover the body, header, footer, table cell, text box and a tracked insertion. The ten-object cases share one source payload and import as ten separate live objects. The text-box export may contain equivalent compatibility representations; the live model must still have one object. The header-and-footnote case uses distinct payloads so one cannot mask loss of the other.

Footnotes, endnotes and objects in XLSX are read-only: the tested import/export path does not retain them across repeated saves. The no-preview fixture deliberately removes its cached image; native Writer does not recognize it as a usable object, so it is not evidence of valid Office interoperability. It is retained solely to test conservative read-only handling and responsiveness.

The native-generated PPTX contains both a Word and an Excel object. Charts, equations, content controls and the unsigned signature line have separate fixtures. No digital signatures are tested.

Run `npm run build:zetaoffice` and `LOWA_ENGINE_DIR=/path/to/runtime npm run test:lowa-embedded-office` from `frontend`. Set `EMBEDDED_OFFICE_OUT` for retained screenshots/results and `EMBEDDED_OFFICE_CASES` to a comma-separated fixture list. Writer cases use actual IME input and normal host autosave; the presentation case adds text boxes through the editor command bridge and uses the same autosave path. The server persists uploads in isolated memory and never connects to an account or real backend.

`renamed.docx.bak` deliberately has an unrecognized suffix while the harness supplies `fileType=docx`. Macro/template/slideshow format fixtures contain no executable VBA. Their content types identify the corresponding Office container; they test read-only behavior, not macro execution.

FIX-2 adds the reviewer's `docx-custom-notes-space.docx` and `xlsx-custom-notes-space.docx`: alternate note part names with legal attribute whitespace reproduce first-save retention and second-save payload loss without the guard. `xlsx-grouped-textbox.docx` is a synthetic VML group around the existing textbox fixture, with a decorative rectangle and embedded workbook; both LOWA and native LibreOffice recognize the group but drop the inner object, so it is conservatively read-only. It has not been produced or validated by Microsoft Word; it is not proof of Word grouped-OLE interoperability. A native grouping attempt left the OLE outside the group and is excluded from grouped-object evidence.
