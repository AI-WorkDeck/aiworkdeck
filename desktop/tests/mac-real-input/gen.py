# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Synthetic documents only (dev-board#3089).
import os, sys
from docx import Document
from openpyxl import Workbook
from pptx import Presentation
from pptx.util import Inches
out = sys.argv[1]; os.makedirs(out, exist_ok=True)
for n in 'ABCD':
    d = Document(); d.add_paragraph(f'INIT_{n}')
    for i in range(12): d.add_paragraph(f'Line {i + 1} of made-up test file {n}.')
    d.save(f'{out}/doc-{n.lower()}.docx')
for n in 'AB':
    w = Workbook(); s = w.active; s.title = 'Sheet1'; s['A1'] = f'INIT_{n}'
    for i in range(2, 12): s.append([f'item{i}', i, f'=B{i}*2'])
    w.save(f'{out}/sheet-{n.lower()}.xlsx')
    p = Presentation()
    for i in range(3):
        s = p.slides.add_slide(p.slide_layouts[1]); s.shapes.title.text = f'INIT_{n} page {i + 1}'; s.placeholders[1].text = 'made-up body'
    p.save(f'{out}/deck-{n.lower()}.pptx')
open(f'{out}/note.txt', 'w').write('INIT_T made-up text file\n')
open(f'{out}/broken.docx', 'wb').write(b'PK\x03\x04 not a real document')
from reportlab.pdfgen import canvas
c = canvas.Canvas(f'{out}/paper.pdf'); c.drawString(72, 720, 'INIT_P made-up PDF'); c.save()
print(sorted(os.listdir(out)))
