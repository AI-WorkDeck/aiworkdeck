Synthetic regression documents for the deleted-field DOCX exporter defect.

These 17 inputs and edit sequences reproduce malformed intermediate or final saves in the seeded hyperlink test corpus. They contain generated text, fields, notes and comments, never user documents. Run every save in sequences.json; checking only the last save misses three affected sequences. The runner also removes hyperlink wrappers to make paired controls. Word-shaped TOC fixtures are generated in docx-save-regressions.mjs.

`unusual-content.docx` was made in a new hidden Writer document with an isolated profile: one TextFrame, one Footnote and one TextEmbeddedObject (Calc). The embedded sheet contains only “Synthetic embedded cell”. Both engines must preserve all three objects on round trip.
