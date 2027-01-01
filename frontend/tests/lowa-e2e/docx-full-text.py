# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Compare every word of a DOCX before and after a save (dev-board#3118).

    python3 docx-full-text.py before.docx after.docx [--edited TEXT] [--typed TEXT]

Reads body (with tables and text boxes), headers, footers, footnotes, endnotes
and comments, as Word shows them: text in a field's code region is not visible,
and text that a save has put there is reported. Page numbers and page counts follow
the layout and become {PAGE} etc. Every other field (cross-reference, date, sum,
document property, table of contents) must keep the words the file had: nobody
asked for an update. A PAGEREF is written {like this}: a heading that a save has moved
inside it would disappear at the next update in Word. Drop-down form fields and macro
buttons count with the words Word shows, which come from their definition. An equation or symbol
stored without a result counts as {its code}: Word works those out itself. {locked} stands where a
field has the lock that keeps Word from updating it. First-page and even-page headers count even when the document
has them switched off; Writer drops those, Word does not show them.
--edited TEXT: a paragraph containing TEXT was changed on purpose; it is the only
kind of paragraph allowed to differ. --typed TEXT: TEXT was typed somewhere; without
it the file must equal the original. Exit 0 = identical, 1 = different, 2 = bad file.
Standard library only, so it runs on the Mac and Windows test machines.
"""
import argparse, difflib, re, sys, zipfile
import xml.etree.ElementTree as ET

W = '{http://schemas.openxmlformats.org/wordprocessingml/2006/main}'
R = '{http://schemas.openxmlformats.org/officeDocument/2006/relationships}'
MC = '{http://schemas.openxmlformats.org/markup-compatibility/2006}'
CODE_ONLY = {'EQ', 'SYMBOL'}
LAYOUT = {'PAGE', 'NUMPAGES', 'SECTIONPAGES', 'SECTION'}
DEFINED = {'FORMDROPDOWN', 'MACROBUTTON', 'GOTOBUTTON'}  # Word shows the definition, not the stored result
CHARS = {'tab': '\t', 'ptab': '\t', 'br': '\n', 'cr': '\n', 'noBreakHyphen': '\u2011', 'softHyphen': '\u00ad'}


class Reader:
    def __init__(self):
        self.paragraphs, self.stack, self.fields, self.hidden = [], [], [], []

    def emit(self, text):
        # Text before "separate" is code, not document text. The result of a field that is
        # itself part of a code is normal there (IF { REF x } = ...), so only the innermost counts.
        if any(f['code'] for f in self.fields):
            if self.fields[-1]['code'] and text.strip():
                self.hidden.append(text)
            return
        if any(f['kind'] in LAYOUT or f['kind'] in DEFINED for f in self.fields):
            return
        if text == '\t' and self.stack and self.stack[-1][-1:] == ['{']:
            self.stack[-1].insert(-1, text)  # Writer moves the leader tab of a contents entry inside the PAGEREF
            return
        if self.stack:
            self.stack[-1].append(text)

    def lock(self, node):
        if node.get(W + 'fldLock') in ('1', 'true', 'on') and self.stack and not any(f['code'] for f in self.fields):
            self.stack[-1].append('{locked}')

    def open_result(self, field):
        words = ''.join(field['instr']).split()
        field['kind'] = words[0].upper() if words else ''
        field['code'] = False
        if field['kind'] in LAYOUT and self.stack and not any(f is not field and (f['code'] or f['kind'] in LAYOUT) for f in self.fields):
            self.stack[-1].append('{' + field['kind'] + '}')
        if not any(f is not field and (f['code'] or f['kind'] in LAYOUT) for f in self.fields) and self.stack:
            if field['kind'] == 'PAGEREF':
                self.stack[-1].append('{')
            elif field['kind'] == 'FORMDROPDOWN':
                self.stack[-1].append(field['choice'])
            elif field['kind'] in DEFINED:
                self.stack[-1].append(''.join(field['instr']).split(None, 2)[2:] and ''.join(field['instr']).split(None, 2)[2].strip() or '')

    def close(self):
        field = self.fields.pop()
        if field['code']:
            self.fields.append(field); self.open_result(field); self.fields.pop()
            if field['kind'].lstrip('\\') in CODE_ONLY and self.stack and not any(f['code'] for f in self.fields):
                self.stack[-1].append('{' + ' '.join(''.join(field['instr']).split()) + '}')
        if field['kind'] == 'PAGEREF' and self.stack and '{' in self.stack[-1]:
            self.stack[-1].append('}')

    def walk(self, node, deleted=False):
        tag = node.tag
        if tag == MC + 'AlternateContent':
            chosen = node.find(MC + 'Choice')
            for child in (chosen if chosen is not None else node):
                self.walk(child, deleted)
            return
        name = tag[len(W):] if isinstance(tag, str) and tag.startswith(W) else ''
        if name in ('pPr', 'rPr', 'sectPr', 'tblPr', 'trPr', 'tcPr', 'sdtPr', 'tabs'):
            return
        if name == 'p':
            self.stack.append([])
            for child in node:
                self.walk(child, deleted)
            self.paragraphs.append(''.join(self.stack.pop()))
            return
        if name == 'txbxContent':
            outer, self.fields = self.fields, []
            for child in node:
                self.walk(child, deleted)
            self.fields = outer
            return
        if name in ('t', 'delText'):
            text = re.sub(r'[\r\n]', ' ', node.text or '')  # a line break in the XML is a space in Word
            if text:
                self.emit('[-' + text + '-]' if name == 'delText' else text)
        elif name in ('instrText', 'delInstrText'):
            if self.fields and self.fields[-1]['code']:
                self.fields[-1]['instr'].append(node.text or '')
        elif name in CHARS:
            if name != 'br' or node.get(W + 'type') in (None, 'textWrapping'):
                self.emit(CHARS[name])
        elif name == 'sym':
            self.emit('{sym ' + (node.get(W + 'char') or '').upper() + '}')
        elif name in ('footnoteReference', 'endnoteReference', 'commentReference'):
            self.emit('{' + name[:-9] + '}')
        elif name == 'fldChar':
            kind = node.get(W + 'fldCharType')
            if kind == 'begin':
                self.lock(node)
                entries = [e.get(W + 'val') or '' for e in node.iter(W + 'listEntry')]
                chosen = [e.get(W + 'val') or '0' for k in ('result', 'default') for e in node.iter(W + k)]
                index = int(chosen[0]) if chosen and chosen[0].isdigit() else 0
                self.fields.append({'code': True, 'kind': '', 'instr': [], 'choice': entries[index] if index < len(entries) else ''})
            elif kind == 'separate' and self.fields:
                self.open_result(self.fields[-1])
            elif kind == 'end' and self.fields:
                self.close()
        elif name == 'fldSimple':
            self.lock(node)
            field = {'code': True, 'kind': '', 'instr': [node.get(W + 'instr') or ''], 'choice': ''}
            self.fields.append(field)
            self.open_result(field)
            for child in node:
                self.walk(child, deleted)
            self.close()
        else:
            for child in node:
                self.walk(child, deleted)


def read_docx(path):
    """-> ({section: [paragraph text]}, [text hidden inside field code])"""
    archive = zipfile.ZipFile(path)
    names = archive.namelist()
    found, hidden = {}, []

    def text_of(node):
        reader = Reader()
        reader.walk(node)
        hidden.extend(reader.hidden)
        # LibreOffice joins runs of deleted text differently; the words are what count.
        return [re.sub(r'-\]\[-', '', p) for p in reader.paragraphs]

    document = ET.fromstring(archive.read('word/document.xml'))
    found['body'] = text_of(document)
    rels = {}
    if 'word/_rels/document.xml.rels' in names:
        for rel in ET.fromstring(archive.read('word/_rels/document.xml.rels')):
            rels[rel.get('Id')] = rel.get('Target', '').lstrip('/').removeprefix('word/')
    # Which header parts are in use, in document order. Writer renames and repeats them, so equal texts count once.
    for section in ('header', 'footer'):
        texts = []
        for ref in document.iter(W + section + 'Reference'):
            part = 'word/' + rels.get(ref.get(R + 'id'), '')
            if part in names:
                text = '\n'.join(p for p in text_of(ET.fromstring(archive.read(part))) if p)
                if text and text not in texts:
                    texts.append(text)
        found[section] = sorted(texts)
    for section, item in (('footnotes', 'footnote'), ('endnotes', 'endnote'), ('comments', 'comment')):
        part = 'word/' + section + '.xml'
        nodes = {n.get(W + 'id'): n for n in ET.fromstring(archive.read(part)).iter(W + item)} if part in names else {}
        # Only what the document refers to, in reading order: ids are renumbered and unreferenced entries never show.
        used = [ref.get(W + 'id') for ref in document.iter(W + item + 'Reference')]
        found[section] = ['\n'.join(text_of(nodes[i])) for i in used if i in nodes]
    return found, [t for t in hidden if t]


def compare(before, after, edited=(), typed=''):
    """-> list of differences, each a readable line. Empty = every word is still there."""
    a, already = read_docx(before)
    b, lost = read_docx(after)
    for text in already:
        if text in lost:
            lost.remove(text)
    out = ['text inside field code (invisible): ' + repr(t) for t in lost]
    for section in a:
        x, y = [[p for p in part[section] if p.strip()] for part in (a, b)]
        if typed:
            y = [q for q in (p.replace(typed, '') for p in y) if q.strip()]
        for op, i, j, k, m in difflib.SequenceMatcher(None, x, y, autojunk=False).get_opcodes():
            if op == 'equal':
                continue
            old = [p for p in x[i:j] if not any(e in p for e in edited)]
            new = [p for p in y[k:m] if not any(e in p for e in edited)]
            if old == new:
                continue
            out += [section + ' - ' + repr(p) for p in old] + [section + ' + ' + repr(p) for p in new]
    return out


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('before'); parser.add_argument('after')
    parser.add_argument('--edited', action='append', default=[])
    parser.add_argument('--typed', default='')
    args = parser.parse_args()
    sys.stdout.reconfigure(encoding='utf-8')
    try:
        differences = compare(args.before, args.after, args.edited, args.typed)
        words = sum(len(p) for section in read_docx(args.before)[0].values() for p in section)
    except (zipfile.BadZipFile, KeyError, ET.ParseError, OSError) as error:
        print('CANNOT READ: ' + repr(error)); sys.exit(2)
    print('\n'.join(differences) or 'SAME: all %d characters' % words)
    sys.exit(1 if differences else 0)
