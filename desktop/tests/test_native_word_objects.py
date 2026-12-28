# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""dev-board#2866: a tracked edit of a word keeps what the word holds, in a real Writer.

Same rule and documents as frontend/tests/lowa-e2e/word-objects.mjs: a whole word is replaced only when it is one
plain piece of text. Runs apply_replacement inside a headless LibreOffice with its own profile (no window):
  AWD_WRITER_SOFFICE=/Applications/LibreOffice.app/Contents/MacOS/soffice python3 -m unittest test_native_word_objects
"""
from pathlib import Path
import json
import os
import re
import subprocess
import tempfile
import unittest
import zipfile

SOURCE = Path(__file__).resolve().parents[1] / 'main' / 'native'
W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
PKG = 'http://schemas.openxmlformats.org/package/2006/'


def run(text, props=''):
    return '<w:r><w:rPr>' + props + '</w:rPr><w:t xml:space="preserve">' + text + '</w:t></w:r>'


def mark(inner):
    return '<w:bookmarkStart w:id="7" w:name="ExistingBookmark"/>' + inner + '<w:bookmarkEnd w:id="7"/>'


def comment(inner):
    return ('<w:commentRangeStart w:id="4"/>' + inner
            + '<w:commentRangeEnd w:id="4"/><w:r><w:commentReference w:id="4"/></w:r>')


LINK, LINK_END = '<w:hyperlink r:id="rIdLink">', '</w:hyperlink>'
NOTE = '<w:r><w:footnoteReference w:id="1"/></w:r>'
OLD = ('<w:ins w:id="5" w:author="Original Reviewer" w:date="2026-12-20T10:00:00Z">' + run('e') + '</w:ins>')
B = '<w:b/>'
# name, body, from, to, struck text, as loaded, after accept all, after reject all (None: as loaded)
CASES = [
    ['half-word bold', run('Buy', B) + run('er pays.'), 'Buyer', 'Buyers', [], '*Buy*er pays.', '*Buy*ers pays.', None],
    ['link on half a word', LINK + run('Buy') + LINK_END + run('er pays.'), 'Buyer', 'Buyers', [],
     '<Buy>er pays.', '<Buy>ers pays.', None],
    ['bookmark on half a word', run('Buy') + mark(run('er')) + run(' pays.'), 'Buyer', 'Buyers', [],
     'Buy[ExistingBookmark:er] pays.', 'Buy[ExistingBookmark:er]s pays.', None],
    ['comment on half a word', run('Buy') + comment(run('er')) + run(' pays.'), 'Buyer', 'Buyers', [],
     'Buy{er} pays.', 'Buy{ers} pays.', None],
    ['footnote in the word', run('Buy') + NOTE + run('er pays.'), 'er pays', 'ers pays', [],
     'Buy^er pays.', 'Buy^ers pays.', None],
    ["someone else's revision in the word", run('Buy') + OLD + run('r pays.'), 'Buyer', 'Buyers', [],
     'Buy+Original Reviewer:e+r pays.', 'Buyers pays.', 'Buyr pays.'],
    ['bookmark on the whole word', mark(run('Buyer')) + run(' pays.'), 'Buyer', 'Boyer', ['u'],
     '[ExistingBookmark:Buyer] pays.', '[ExistingBookmark:Boyer] pays.', None],
    ['plain word', run('The Buyer pays.'), 'Buyer', 'Boyer', ['Buyer'], 'The Buyer pays.', 'The Boyer pays.', None],
    ['plain word inside bold text', run('The Buyer pays.', B), 'Buyer', 'Boyer', ['Buyer'],
     '*The Buyer pays.*', '*The Boyer pays.*', None],
    ['plain word behind a comment', comment(run('Paid')) + run(' by the Buyer now.'), 'Buyer', 'Boyer', ['Buyer'],
     '{Paid} by the Buyer now.', '{Paid} by the Boyer now.', None],
    ['word right behind a comment', comment(run('The ')) + run('Buyer pays.'), 'Buyer', 'Cuyer', ['B'],
     '{The }Buyer pays.', '{The }Cuyer pays.', None],
    ['plain word behind a field', '<w:fldSimple w:instr=" FILENAME ">' + run('x') + '</w:fldSimple>'
     + run(' for the Buyer now.'), 'Buyer', 'Boyer', ['Buyer'],
     'FILE for the Buyer now.', 'FILE for the Boyer now.', None],
    ['plain word behind a footnote', run('Paid') + NOTE + run(' by the Buyer now.'), 'Buyer', 'Boyer', ['Buyer'],
     'Paid^ by the Buyer now.', 'Paid^ by the Boyer now.', None],
]


def docx(path, body):
    override = ''.join('<Override PartName="/word/%s.xml" ContentType="application/vnd.openxmlformats-officedocument.'
                       'wordprocessingml.%s+xml"/>' % pair
                       for pair in [('document', 'document.main'), ('comments', 'comments'), ('footnotes', 'footnotes')])
    text = lambda value: '<w:p>' + run(value) + '</w:p>'
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as target:
        target.writestr('[Content_Types].xml', '<Types xmlns="' + PKG + 'content-types"><Default Extension="rels" '
                        'ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" '
                        'ContentType="application/xml"/>' + override + '</Types>')
        target.writestr('_rels/.rels', '<Relationships xmlns="' + PKG + 'relationships"><Relationship Id="rId1" Type="'
                        + R + '/officeDocument" Target="word/document.xml"/></Relationships>')
        target.writestr('word/_rels/document.xml.rels', '<Relationships xmlns="' + PKG + 'relationships">'
                        '<Relationship Id="rIdLink" Type="' + R + '/hyperlink" Target="https://example.invalid/contract" '
                        'TargetMode="External"/><Relationship Id="rIdC" Type="' + R + '/comments" Target="comments.xml"/>'
                        '<Relationship Id="rIdF" Type="' + R + '/footnotes" Target="footnotes.xml"/></Relationships>')
        target.writestr('word/document.xml', '<w:document xmlns:w="' + W + '" xmlns:r="' + R + '"><w:body><w:p>' + body
                        + '</w:p></w:body></w:document>')
        target.writestr('word/comments.xml', '<w:comments xmlns:w="' + W + '"><w:comment w:id="4" '
                        'w:author="Original Reviewer">' + text('Comment to retain') + '</w:comment></w:comments>')
        target.writestr('word/footnotes.xml', '<w:footnotes xmlns:w="' + W + '"><w:footnote w:id="1">'
                        + text('Footnote to retain') + '</w:footnote></w:footnotes>')


def read(path):
    """The body as one line, in the notation of word-objects.mjs, and whether link, comment and note are there."""
    with zipfile.ZipFile(path) as source:
        parts = {name: source.read(name).decode() for name in source.namelist() if name.startswith('word/') and name.endswith(('.xml', '.rels'))}
    xml, out, bold, in_run = parts['word/document.xml'], '', False, False
    for close, tag, attrs, empty, text in re.findall(r'<(/?)([\w:]+)([^>]*?)(/?)>([^<]*)', xml[xml.index('<w:body'):]):
        at = lambda name: (re.search('w:' + name + '="([^"]*)"', attrs) or [None, ''])[1]
        if tag == 'w:r':
            in_run, bold = not close, False
        elif tag == 'w:b' and in_run:
            bold = not re.search('w:val="(false|0)"', attrs)
        elif tag in ('w:t', 'w:delText') and not close and not empty:
            out += '*' + text + '*' if bold else text
        elif tag == 'w:hyperlink':
            out += '>' if close else '<'
        elif tag == 'w:bookmarkStart':
            out += '[' + at('name') + ':'
        elif tag == 'w:bookmarkEnd':
            out += ']'
        elif tag == 'w:commentRangeStart':
            out += '{'
        elif tag == 'w:commentRangeEnd':
            out += '}'
        elif tag == 'w:footnoteReference':
            out += '^'
        elif tag in ('w:ins', 'w:del'):
            sign = '+' if tag == 'w:ins' else '-'
            out += sign if close else sign + at('author') + ':'
    kept = ['https://example.invalid/contract' in parts.get('word/_rels/document.xml.rels', ''),
            'Comment to retain' in parts.get('word/comments.xml', ''),
            'Footnote to retain' in parts.get('word/footnotes.xml', '')]
    return re.sub(r'\d+-\w+(\.docx)?', 'FILE', out.replace('**', '')), kept


# Runs inside LibreOffice as a user macro.
MACRO = r'''
import json, os, sys, traceback
def run(*_):
    import uno
    from com.sun.star.beans import PropertyValue
    root, cases = json.loads(os.environ['AWD_WORD_OBJECTS'])
    desktop = XSCRIPTCONTEXT.getDesktop()
    results = []
    try:
        sys.path.insert(0, os.environ['AWD_WORD_OBJECTS_SOURCE'])
        import native_document_edit_uno as edit
        url = lambda index, step: uno.systemPathToFileUrl(root + '/' + str(index) + '-' + step + '.docx')
        props = lambda **kw: tuple(PropertyValue(Name=key, Value=value) for key, value in kw.items())
        def open_document(index, step):
            return desktop.loadComponentFromURL(url(index, step), '_blank', 0, props(Hidden=True))
        def save(model, index, step):
            model.storeToURL(url(index, step), props(FilterName='MS Word 2007 XML'))
        for index, (old, new) in enumerate(cases):
            model = open_document(index, 'source')
            save(model, index, 'loaded')
            model.setPropertyValue('RecordChanges', True)
            row = {}
            found = model.Text.createTextCursorByRange(model.Text.getStart())  # the paragraph, as modify_paragraph has it
            found.gotoEndOfParagraph(True)
            whole = found.getString()
            try:
                edit.apply_replacement(found, whole.replace(old, new), True)
            except Exception as error:
                row['error'] = str(error)
            struck, items = [], model.getRedlines().createEnumeration()
            while items.hasMoreElements():
                item = items.nextElement()
                if item.getPropertyValue('RedlineType') == 'Delete':
                    first, last = item.getPropertyValue('RedlineStart'), item.getPropertyValue('RedlineEnd')
                    cursor = first.getText().createTextCursorByRange(first)
                    cursor.gotoRange(last, True)
                    struck.append(cursor.getString())
            row['struck'] = struck
            save(model, index, 'edited')
            model.close(True)
            for action in ('Accept', 'Reject'):
                model = open_document(index, 'edited')
                dispatcher = XSCRIPTCONTEXT.getComponentContext().ServiceManager.createInstance('com.sun.star.frame.DispatchHelper')
                dispatcher.executeDispatch(model.CurrentController.Frame, '.uno:' + action + 'AllTrackedChanges', '', 0, ())
                save(model, index, action)
                model.close(True)
            results.append(row)
    except Exception:
        results.append({'fatal': traceback.format_exc()})
    with open(root + '/result.json', 'w') as target:
        json.dump(results, target)
    desktop.terminate()
g_exportedScripts = (run,)
'''


@unittest.skipUnless(os.environ.get('AWD_WRITER_SOFFICE'), 'a real LibreOffice is explicitly required')
class NativeWordObjects(unittest.TestCase):
    def test_objects_survive_a_tracked_word_edit(self):
        with tempfile.TemporaryDirectory(prefix='awd-word-objects-') as root:
            root = Path(root).resolve()
            scripts = root / 'profile/user/Scripts/python'
            scripts.mkdir(parents=True)
            (scripts / 'word_objects.py').write_text(MACRO)
            for index, case in enumerate(CASES):
                docx(root / ('%d-source.docx' % index), case[1])
            env = {**os.environ, 'PYTHONDONTWRITEBYTECODE': '1', 'AWD_WORD_OBJECTS_SOURCE': str(SOURCE),
                   'AWD_WORD_OBJECTS': json.dumps([str(root), [case[2:4] for case in CASES]])}
            subprocess.run([os.environ['AWD_WRITER_SOFFICE'], '-env:UserInstallation=' + (root / 'profile').as_uri(),
                            '--headless', '--norestore', '--nologo',
                            'vnd.sun.star.script:word_objects.py$run?language=Python&location=user'],
                           env=env, timeout=170, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            results = json.loads((root / 'result.json').read_text())
            self.assertFalse(results[-1].get('fatal'), results[-1].get('fatal'))
            self.assertEqual(len(results), len(CASES))
            for index, (name, _, _, _, struck, loaded, accepted, rejected) in enumerate(CASES):
                state = lambda step: read(root / ('%d-%s.docx' % (index, step)))
                before, kept = state('loaded')
                with self.subTest(name):
                    self.assertEqual(before, loaded)
                    self.assertNotIn('error', results[index])
                    self.assertEqual(results[index]['struck'], struck)
                for action, wanted in [('Accept', accepted), ('Reject', rejected or loaded)]:
                    with self.subTest(name + ', ' + action):
                        self.assertEqual(state(action), (wanted, kept))


if __name__ == '__main__':
    unittest.main()
