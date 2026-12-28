#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Strict OOXML placeholder inventory; built-in prompt text is never an exemption."""
from collections import Counter
from pathlib import PurePosixPath
from zipfile import ZipFile
from xml.etree import ElementTree as ET
import posixpath
import re

P = '{http://schemas.openxmlformats.org/presentationml/2006/main}'
A = '{http://schemas.openxmlformats.org/drawingml/2006/main}'
R = '{http://schemas.openxmlformats.org/officeDocument/2006/relationships}'


def read(path):
    out = {'masters': {}, 'layouts': {}, 'slides': [], 'badIds': {}}
    with ZipFile(path) as z:
        def rels(part):
            p = PurePosixPath(part)
            name = str(p.parent / '_rels' / (p.name + '.rels'))
            return {n.get('Id'): {'type': n.get('Type').rsplit('/', 1)[-1],
                    'target': posixpath.normpath(posixpath.join(str(p.parent), n.get('Target'))).lstrip('/')}
                    for n in ET.fromstring(z.read(name)) if n.get('TargetMode') != 'External'} if name in z.namelist() else {}

        for part in z.namelist():
            kind = 'masters' if re.fullmatch(r'ppt/slideMasters/slideMaster\d+\.xml', part) else 'layouts' if re.fullmatch(r'ppt/slideLayouts/slideLayout\d+\.xml', part) else None
            if not kind:
                continue
            root = ET.fromstring(z.read(part))
            csld = root.find(P+'cSld')
            placeholders = sorted((n.get('type', 'obj'), n.get('idx', '0')) for n in root.iter(P+'ph'))
            out[kind][part] = {'name': csld.get('name', '') if csld is not None else '', 'ph': placeholders}
            ids = [n.get('id') for n in root.iter(P+'cNvPr')]
            bad = [n for n, count in Counter(ids).items() if count > 1 or n == '0']
            if bad:
                out['badIds'][part] = bad
        pres = ET.fromstring(z.read('ppt/presentation.xml'))
        pr = rels('ppt/presentation.xml')
        for sid in pres.findall('./'+P+'sldIdLst/'+P+'sldId'):
            part = pr[sid.get(R+'id')]['target']
            relationships = rels(part)
            layout = next(r['target'] for r in relationships.values() if r['type'] == 'slideLayout')
            own = out['layouts'][layout]['ph']
            footers = []
            for shape in ET.fromstring(z.read(part)).iter(P+'sp'):
                ph = shape.find('.//'+P+'ph')
                if ph is not None and ph.get('type') in ('ftr', 'dt', 'sldNum'):
                    typ, idx = ph.get('type'), ph.get('idx', '0')
                    footers.append({'type': typ, 'idx': idx, 'text': '\n'.join(''.join(t.text or '' for t in para.iter(A+'t')) for para in shape.iter(A+'p')), 'paired': (typ, idx) in own})
            out['slides'].append({'part': part, 'layout': layout, 'footer': footers})
    return out
