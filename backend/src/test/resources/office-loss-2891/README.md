# Synthetic Office preservation controls

These 17 input/export pairs contain generated text and generated embedded files, never client or matter documents. They were produced during dev-board#2891 and #2889 investigations using the existing LOWA runtime, without rebuilding the engine.

The 12 general controls cover a plain contract, charts, controls, equations, signature previews, Word/Excel/PowerPoint/PDF embeddings and a PowerPoint document. Three additional pairs exercise the repaired deleted-field exports from #2889. They must produce no loss warning. The ActiveX and SmartArt pairs retain previews but lose their editable content and must warn.

`manifest.json` records expected findings and the SHA-256 of every input and output. Changes of preview encoding, part names and OLE/package MIME envelopes are lossless in these controls; bytes inside embedded payloads must remain intact. These controls do not establish coverage of every possible XML content change.

The case-ledger.xlsx and case-report.pptx pairs are generated synthetic cases from scripts/eval/fixtures/make_office_fixtures.py, exported with the current office_thread.js and the existing LOWA runtime on 2026-12-27; a synthetic cell/text box was added before export. No engine was rebuilt.

Review correction fixture `comments-thread.docx`: synthetic two-comment thread with complete body anchors, a resolved parent and a reply. Derived from the independent review synthetic Word 365 structure; source and real LOWA export preserve both comment texts, resolved state and reply relation. No client content. Test selectively removes only metadata to verify distinct finding names.
