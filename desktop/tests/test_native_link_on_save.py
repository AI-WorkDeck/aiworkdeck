# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""dev-board#2881 in a real Writer: a link whose text was edited, then read once by the AI, is still one link in the
saved docx, in every part of the document; two links that were always two stay two.

Same cases as frontend/tests/lowa-e2e/link-kept-on-save.mjs, through the host's own dispatch(), run as a macro inside a
headless LibreOffice with its own profile (no window):
  AWD_WRITER_SOFFICE=/Applications/LibreOffice.app/Contents/MacOS/soffice python3 -m unittest test_native_link_on_save
"""
from pathlib import Path
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
import zipfile

SOURCE = Path(os.environ.get('AWD_NATIVE_SOURCE') or Path(__file__).resolve().parents[1] / 'main' / 'native')
NS = ('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" '
      'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"')
REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
PKG = 'http://schemas.openxmlformats.org/package/2006/'
WHO = 'w:author="Reviewer" w:date="2026-12-20T10:00:00Z"'
A = 'https://example.invalid/a'


def run(text, props=''):
    return '<w:r><w:rPr>' + props + '</w:rPr><w:t xml:space="preserve">' + text + '</w:t></w:r>'


def link(inner, id='rIdA', attrs=''):
    return '<w:hyperlink r:id="' + id + '"' + attrs + '>' + inner + '</w:hyperlink>'


def p(inner):
    return '<w:p>' + inner + '</w:p>'


def sentence(word):
    return run('The ') + link(run(word + ' now')) + run(' pays.')


def two(first, second):
    return dict(body=p(run('The ') + first + second + run(' pays.')))


def cell(inner):
    return ('<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="5000"/></w:tblGrid>'
            '<w:tr><w:tc><w:tcPr><w:tcW w:w="5000" w:type="dxa"/></w:tcPr>' + inner + '</w:tc></w:tr></w:tbl>')


def box(inner):
    return ('<w:p><w:r><w:pict xmlns:v="urn:schemas-microsoft-com:vml"><v:shape id="b1" type="#_x0000_t202" '
            'style="width:300pt;height:60pt"><v:textbox><w:txbxContent>' + inner
            + '</w:txbxContent></v:textbox></v:shape></w:pict></w:r></w:p>')


DEL = '<w:del w:id="31" ' + WHO + '>' + run('r').replace('w:t ', 'w:delText ').replace('/w:t>', '/w:delText>') + '</w:del>'
INS = '<w:ins w:id="32" ' + WHO + '>' + run('s') + '</w:ins>'
COMMENT = ('<w:commentRangeStart w:id="0"/>' + run('tract') + '<w:commentRangeEnd w:id="0"/>'
           '<w:r><w:commentReference w:id="0"/></w:r>')
BOOKMARK = '<w:bookmarkStart w:id="7" w:name="Duty"/>' + run('tract') + '<w:bookmarkEnd w:id="7"/>'
NOTE = '<w:r><w:footnoteReference w:id="1"/></w:r>'
FIELD = '<w:fldSimple w:instr=" PAGE "><w:r><w:t>1</w:t></w:r></w:fldSimple>'
ONE = dict(body=p(sentence('Buyer')))
SIDE = two(link(run('Buyer')), link(run('Seller')))
PLACES = ['Bodya', 'Table', 'Inner', 'Boxed', 'Upper', 'Lower', 'Under', 'Ender']
lines_of = lambda words: ['The <a:' + word + ' now> pays.' for word in words]
DUTIES = [['duties', 2, 1, 'Z']], ['The <a:Contractual duZies> pays.'], ['The <a:Contractual duties> pays.']
# name: document, edits [find, offset, characters struck, typed], lines after accept all, lines after reject all
CASES = {
    'a letter inside the link': [ONE, [['Buyer', 1, 1, 'o']], lines_of(['Boyer']), lines_of(['Buyer'])],
    'a letter struck out only': [ONE, [['Buyer', 1, 1, '']], lines_of(['Byer']), lines_of(['Buyer'])],
    'two places in one link': [ONE, [['Buyer', 1, 1, 'o'], ['now', 1, 1, 'i']], ['The <a:Boyer niw> pays.'],
                               lines_of(['Buyer'])],
    'every part of the document': [
        dict(body=p(sentence('Bodya')) + cell(p(sentence('Table')) + cell(p(sentence('Inner'))) + p(run('after')))
             + box(p(sentence('Boxed'))), header=sentence('Upper'), footer=sentence('Lower'),
             footnote=sentence('Under'), endnote=sentence('Ender')),
        [[word, 1, 1, 'z'] for word in PLACES], lines_of([word[0] + 'z' + word[2:] for word in PLACES]), lines_of(PLACES)],
    'name, target and styles': [
        dict(body=p(run('The ') + link(run('Buyer', '<w:rStyle w:val="Strong"/>') + run(' now', '<w:b/>'), 'rIdA',
                                       ' w:tooltip="Term sheet" w:tgtFrame="_blank"') + run(' pays.'))),
        [['Buyer', 1, 1, 'o']], lines_of(['Boyer']), lines_of(['Buyer'])],
    'a comment inside the link': [two(link(run('Con') + COMMENT + run('ual duties')), ''), *DUTIES],
    'a bookmark inside the link': [two(link(run('Con') + BOOKMARK + run('ual duties')), ''), *DUTIES],
    'a footnote inside the link': [two(link(run('Contract') + NOTE + run('ual duties')), ''), *DUTIES],
    'a field inside the link': [
        two(link(run('Contract ') + FIELD + run(' duties')), ''), [['duties', 2, 1, 'Z']],
        ['The <a:Contract 1 duZies> pays.'], ['The <a:Contract 1 duties> pays.']],
    # Written as one link, a deleted note or field at its end gives a file that does not open: left as Writer does it.
    'a footnote struck out at the end': [
        two(link(run('Contractual duties') + NOTE), ''), [['duties', 4, 3, '']],
        ['The <a:Contractual duti><a: pays.>'], ['The <a:Contractual duti><a:es> pays.']],
    'a field struck out right behind': [
        two(link(run('Contractual duties')), FIELD), [['duties', 4, 3, '']],
        ['The <a:Contractual duti> pays.'], ['The <a:Contractual duti><a:es>1 pays.']],
    # Joined, the first would take both notes in and touch the second, which would lose "der rights" on the next save.
    'only notes between two links': [
        two(link(run('Contractual') + NOTE), NOTE + link(run('Ten') + NOTE + run('der rights'), 'rIdB')),
        [['Contractual', 3, 2, '']], ['The <a:Con><a:actual><b:Tender rights> pays.'],
        ['The <a:Con><a:tr><a:actual><b:Tender rights> pays.']],
    # The bookmark cuts the first link in Writer's eyes; joined up to there only, the word behind it would be lost.
    'a bookmark inside the first of two': [
        two(link(run('Con') + BOOKMARK + run('ual')), link(run('Seller'))), [['Contractual', 1, 1, 'Z']],
        ['The <a:C><a:Z>ntractual<a:Seller> pays.'], ['The <a:C><a:o><a:n>tractual<a:Seller> pays.']],
    # An edit at the very border of two links: nothing is joined, they are saved the way Writer does it (dev-board#2882).
    'edited in the first of two': [SIDE, [['Buyer', 1, 1, 'o']], ['The <a:Boyer><a:Seller> pays.'],
                                   ['The <a:Buyer><a:Seller> pays.']],
    'edited in the second of two': [SIDE, [['Seller', 2, 1, 'z']], ['The <a:Buyer><a:Se><a:z><a:ler> pays.'],
                                    ['The <a:Buyer><a:Se><a:l><a:ler> pays.']],
    'second of two from its first letter': [SIDE, [['Seller', 0, 1, 'T']], ['The <a:Buyer><a:T>eller pays.'],
                                            ['The <a:Buyer><a:S><a:eller pays.>']],
    'first of two to its last letter': [SIDE, [['Buyer', 4, 1, 's']], ['The <a:Buye><a:s><a:Seller> pays.'],
                                        ['The <a:Buye><a:r><a:Seller> pays.']],
    'struck across the seam': [SIDE, [['BuyerSeller', 4, 2, '']], ['The <a:Buye><a:eller> pays.'],
                               ['The <a:Buye><a:r><a:S><a:eller> pays.']],
    'already struck at the seam in the file': [
        two(link(run('Buye') + DEL + INS), link(run('Seller'))), [['Seller', 2, 1, 'z']],
        ['The <a:Buye><a:s><a:Se><a:z>ler pays.'], ['The <a:Buye><a:r><a:Se><a:l><a:ler pays.>']],
    'two addresses': [two(link(run('Buyer')), link(run('Seller'), 'rIdB')), [['Buyer', 4, 1, ''], ['Seller', 0, 1, '']],
                      ['The <a:Buye><b:eller> pays.'], ['The <a:Buyer><b:S><b:eller> pays.']],
}


def write_docx(target, body, header=None, footer=None, footnote=None, endnote=None):
    types = dict(document='document.main', header1='header', footer1='footer', footnotes='footnotes', endnotes='endnotes',
                 comments='comments')
    head = '<Relationships xmlns="' + PKG + 'relationships">'
    relation = lambda id, kind, to, more='': ('<Relationship Id="' + id + '" Type="' + REL + '/' + kind + '" Target="'
                                              + to + '"' + more + '/>')
    links = ''.join(relation('rId' + x.upper(), 'hyperlink', 'https://example.invalid/' + x, ' TargetMode="External"')
                    for x in 'ab')
    refs = ''.join('<w:r><w:' + kind + 'Reference w:id="1"/></w:r>'
                   for kind, inner in (('footnote', footnote), ('endnote', endnote)) if inner)
    parts = {
        '[Content_Types].xml': '<Types xmlns="' + PKG + 'content-types"><Default Extension="rels" ContentType='
        '"application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>'
        + ''.join('<Override PartName="/word/' + name + '.xml" ContentType="application/vnd.openxmlformats-officedocument'
                  '.wordprocessingml.' + kind + '+xml"/>' for name, kind in types.items()) + '</Types>',
        '_rels/.rels': head + relation('rId1', 'officeDocument', 'word/document.xml') + '</Relationships>',
        'word/_rels/document.xml.rels': head + links + relation('rIdh', 'header', 'header1.xml')
        + relation('rIdf', 'footer', 'footer1.xml') + relation('rId3', 'footnotes', 'footnotes.xml')
        + relation('rId4', 'endnotes', 'endnotes.xml') + relation('rId5', 'comments', 'comments.xml') + '</Relationships>',
        'word/comments.xml': '<w:comments ' + NS + '><w:comment w:id="0" ' + WHO + '>' + p(run('Check'))
        + '</w:comment></w:comments>',
        'word/document.xml': '<w:document ' + NS + '><w:body>' + body + (p(run('Notes') + refs) if refs else '')
        + '<w:sectPr><w:headerReference w:type="default" r:id="rIdh"/><w:footerReference w:type="default" r:id="rIdf"/>'
        '<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" '
        'w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>',
        'word/header1.xml': '<w:hdr ' + NS + '>' + p(header or run('Head')) + '</w:hdr>',
        'word/footer1.xml': '<w:ftr ' + NS + '>' + p(footer or run('Foot')) + '</w:ftr>'}
    for kind, inner in (('footnote', footnote), ('endnote', endnote)):
        note = lambda id, what, inside: '<w:' + kind + ' w:id="' + id + '"' + what + '>' + p(inside) + '</w:' + kind + '>'
        parts['word/' + kind + 's.xml'] = ('<w:' + kind + 's ' + NS + '>' + note('-1', ' w:type="separator"', run(''))
                                           + note('0', ' w:type="continuationSeparator"', run(''))
                                           + note('1', '', inner or run('Note')) + '</w:' + kind + 's>')
    for name in ('header1', 'footer1', 'footnotes', 'endnotes'):
        parts['word/_rels/' + name + '.xml.rels'] = head + links + '</Relationships>'
    with zipfile.ZipFile(target, 'w') as package:
        for name, xml in parts.items():
            package.writestr(name, xml)


def read_links(path):
    """One line per paragraph with a link in it: <a:text> per link, [-struck-], {+inserted+}; and the links' details."""
    lines, details = [], []
    with zipfile.ZipFile(path) as package:
        for name in sorted(package.namelist()):
            if not re.fullmatch(r'word/(document|header\d*|footer\d*|footnotes|endnotes)\.xml', name):
                continue
            rels = name.replace('word/', 'word/_rels/') + '.rels'
            targets = {}
            if rels in package.namelist():
                for tag in re.findall(r'<Relationship\s[^>]*>', package.read(rels).decode()):
                    targets[re.search(r'\sId="([^"]*)"', tag)[1]] = re.search(r'\sTarget="([^"]*)"', tag)[1]
            # A text box is written twice (drawing and VML fallback): one of them is enough.
            xml = re.sub(r'<mc:Fallback>.*?</mc:Fallback>', '', package.read(name).decode(), flags=re.S)
            for para in xml.split('</w:p>'):
                line = style = ''
                for m in re.finditer(r'<w:hyperlink\s[^>]*>|</w:hyperlink>|<w:(ins|del)\s[^>]*[^/]>|</w:(?:ins|del)>'
                                     r'|<w:rStyle w:val="([^"]*)"|<w:(?:t|delText)(?:\s[^>]*)?>([^<]*)<', para):
                    tag = m[0]
                    if tag.startswith('<w:hyperlink'):
                        id = re.search('r:id="([^"]*)"', tag)
                        line += '<' + (targets[id[1]].split('/')[-1] if id else '#') + ':'
                        details.append(re.findall('w:(?:tooltip|tgtFrame)="[^"]*"', tag))
                    elif tag == '</w:hyperlink>':
                        line += '>'
                    elif m[1]:
                        line += '{+' if m[1] == 'ins' else '[-'
                    elif tag.startswith('</w:'):
                        line += '+}' if tag == '</w:ins>' else '-]'
                    elif m[2]:
                        style = m[2]
                    else:
                        line += m[3]
                        if style and '<' in line:
                            details.append(style + '=' + m[3])
                        style = ''
                if ('<' in line or 'pays' in line) and line not in lines:  # headers are written twice
                    lines.append(line)
    return lines, details


def drive(remote, folder):
    import uno
    sys.path.insert(0, str(SOURCE))
    import native_review_uno as host
    make = remote.ServiceManager.createInstanceWithContext
    desktop, dispatcher = make('com.sun.star.frame.Desktop', remote), make('com.sun.star.frame.DispatchHelper', remote)

    def values(**named):
        result = []
        for name, value in named.items():
            item = uno.createUnoStruct('com.sun.star.beans.PropertyValue')
            item.Name, item.Value = name, value
            result.append(item)
        return tuple(result)

    class Document:
        def __init__(self, path):
            self.url = uno.systemPathToFileUrl(str(path))
            self.model = desktop.loadComponentFromURL(self.url, '_blank', 0, values(Hidden=True))
            self.call('tracking', enabled=True, initialize=True)
            self.call('links_opened')

        def call(self, method, **params):
            return host.dispatch(method, dict(params, documentUrl=self.url, nativeReadOnly=False, nativeDocumentEpoch=1,
                                              nativeRevision=1, nativePermissionSeq=1), self.model, uno, remote)

        def ui(self, command, **arguments):
            dispatcher.executeDispatch(self.model.getCurrentController().getFrame(), '.uno:' + command, '', 0,
                                       values(**arguments))

        def find(self, text):
            search = self.model.createSearchDescriptor()
            search.setSearchString(text)
            return self.model.findFirst(search)

        def type(self, edits):
            for find, offset, struck, typed in edits:
                hit = self.find(find)
                cursor = hit.getText().createTextCursorByRange(hit.getStart())
                cursor.goRight(offset, False)
                cursor.goRight(struck, True)
                self.model.getCurrentController().getViewCursor().gotoRange(cursor, False)
                if struck:
                    self.ui('Delete')
                if typed:
                    self.ui('InsertText', Text=typed)

        def ai_read(self):
            self.call('get_document_text', __agent=True)

        def state(self):
            undo = self.model.getUndoManager()
            return [self.model.isModified(), self.model.isSetModifiedEnabled(), undo.isLocked(),
                    self.model.getPropertyValue('RecordChanges'), len(undo.getAllUndoActionTitles()),
                    self.model.getRedlines().getCount() if hasattr(self.model.getRedlines(), 'getCount') else 0,
                    self.model.getText().getString()]

        def save(self, name):
            path = folder / (name + '.docx')
            before = self.state()
            joined = self.call('join_links')
            clean = self.state() == before
            self.model.storeToURL(uno.systemPathToFileUrl(str(path)), values(FilterName='Office Open XML Text'))
            lines, details = read_links(path)
            return dict(path=str(path), lines=lines, details=details, clean=clean, joined=joined['joined'])

    out = {}
    for name, (document, edits, _, _) in CASES.items():
        write_docx(folder / 'source.docx', **document)
        doc = Document(folder / 'source.docx')
        untouched = doc.save('untouched')
        doc.type(edits)
        doc.ai_read()
        saved = doc.save('saved')
        doc.model.close(True)
        out[name] = dict(untouched=untouched, saved=saved)
        for action in ('Accept', 'Reject'):
            again = Document(saved['path'])
            again.ui(action + 'AllTrackedChanges')
            out[name][action] = again.save(action)
            again.model.close(True)
    write_docx(folder / 'one.docx', **ONE)
    doc = Document(folder / 'one.docx')
    doc.type([['Buyer', 1, 1, 'o']])
    out['again'] = []
    for _ in range(3):
        doc.ai_read()
        out['again'] += [doc.save('again')['lines'], doc.save('again')['lines']]
    again = Document(folder / 'again.docx')
    again.type([['now', 1, 1, 'i']])
    again.ai_read()
    out['reopened'] = again.save('reopened')['lines']
    again.model.close(True)
    doc.call('view', mode='final')
    doc.call('view', mode='all')
    out['view'] = doc.save('view')['lines']
    for command in ('Undo', 'Redo'):
        for _ in range(2):
            getattr(doc.model.getUndoManager(), command.lower())()
        doc.ai_read()
        out[command] = doc.save(command)['lines']
    # Opening could not be looked through: nothing may be joined, and the text is saved as it is.
    host.links.unsure = True
    doc.ai_read()
    out['unsure'] = doc.save('unsure')
    doc.model.close(True)
    # An edit across the border of two links, saved, undone, redone: nobody knows the border any more, hands off.
    write_docx(folder / 'chain.docx', **two(link(run('Contractual')), link(run('Seller rights'))))
    doc = Document(folder / 'chain.docx')
    doc.type([['ContractualSeller', 9, 3, 'Q']])
    doc.ai_read()
    out['chain'] = [doc.save('chain-edited')['lines']]
    for command in ('undo', 'redo'):
        for _ in range(2):
            getattr(doc.model.getUndoManager(), command)()
        doc.ai_read()
        out['chain'].append(doc.save('chain-' + command)['lines'])
    doc.ui('AcceptAllTrackedChanges')
    out['chain'].append(doc.save('chain-accept')['lines'])
    doc.model.close(True)
    write_docx(folder / 'made.docx', p(run('The ') + link(run('Buyer')) + run('Seller pays.')))
    doc = Document(folder / 'made.docx')
    doc.model.getCurrentController().getViewCursor().gotoRange(doc.find('Seller'), False)
    doc.call('set_selection_hyperlink', url=A)
    doc.ai_read()
    doc.type([['Buyer', 1, 1, 'o'], ['Seller', 0, 1, 'T']])
    doc.ai_read()
    out['made'] = doc.save('made')['lines']
    doc.model.close(True)
    (folder / 'out.json').write_text(json.dumps(out))


SOFFICE = os.environ.get('AWD_WRITER_SOFFICE')
MACRO = '''import sys, traceback
from pathlib import Path
sys.dont_write_bytecode = True
sys.path.insert(0, {tests!r})
def go(*_):
    try:
        import test_native_link_on_save
        test_native_link_on_save.drive(XSCRIPTCONTEXT.getComponentContext(), Path({root!r}))
    except Exception:
        Path({root!r}, 'error.txt').write_text(traceback.format_exc())
    XSCRIPTCONTEXT.getDesktop().terminate()
g_exportedScripts = (go,)
'''


@unittest.skipUnless(SOFFICE, 'AWD_WRITER_SOFFICE is not set')
class LinkOnSave(unittest.TestCase):
    maxDiff = None

    @classmethod
    def setUpClass(cls):
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        root = Path(folder.name).resolve()
        scripts = root / 'profile' / 'user' / 'Scripts' / 'python'
        scripts.mkdir(parents=True)
        (scripts / 'links.py').write_text(MACRO.format(tests=str(Path(__file__).resolve().parent), root=str(root)))
        subprocess.run([SOFFICE, '-env:UserInstallation=' + (root / 'profile').as_uri(), '--headless', '--norestore',
                        '--nologo', 'vnd.sun.star.script:links.py$go?language=Python&location=user'],
                       timeout=240, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if (root / 'error.txt').exists():
            raise AssertionError((root / 'error.txt').read_text())
        cls.out = json.loads((root / 'out.json').read_text())

    def test_every_case_after_accept_and_reject(self):
        for name, (_, _, accepted, rejected) in CASES.items():
            got = self.out[name]
            with self.subTest(name + ': accept all'):
                self.assertCountEqual(got['Accept']['lines'], accepted, got['saved']['lines'])
            with self.subTest(name + ': reject all'):
                self.assertCountEqual(got['Reject']['lines'], rejected, got['saved']['lines'])
            with self.subTest(name + ': no trace in the open document'):
                self.assertTrue(got['saved']['clean'])
        got = self.out['name, target and styles']
        self.assertEqual(got['Reject']['details'], got['untouched']['details'])

    def test_one_link_again_and_again(self):
        edited = 'The <a:B[-u-]{+o+}yer now> pays.'
        self.assertEqual(self.out['again'], [[edited]] * 6)
        self.assertEqual(self.out['view'], [edited])
        self.assertEqual(self.out['reopened'], ['The <a:B[-u-]{+o+}yer n[-o-]{+i+}w> pays.'])
        self.assertEqual(self.out['Undo'], ['The <a:Buyer now> pays.'])
        self.assertEqual(self.out['Redo'], [edited])

    def test_a_link_made_next_to_one_stays_its_own(self):
        # edited at the border, both are saved as Writer does it
        self.assertEqual(self.out['made'], ['The <a:B><a:[-u-]><a:{+o+}>yer<a:[-S-]><a:{+T+}>eller pays.'])

    def test_the_border_edited_saved_undone_and_redone(self):
        self.assertEqual(self.out['chain'], [
            ['The <a:Contractu><a:[-al-]><a:[-S-]><a:{+Q+}>eller rights pays.'],
            ['The <a:Contractu><a:al><a:S><a:eller rights> pays.'],
            ['The <a:Contractu><a:[-al-]><a:[-S-]>{+Q+}<a:eller rights> pays.'],
            ['The <a:Contractu><a:Q><a:eller rights> pays.']])

    def test_nothing_is_joined_when_the_file_could_not_be_looked_through(self):
        got = self.out['unsure']
        self.assertEqual(got['joined'], 0)
        self.assertEqual(re.sub('<a:|>', '', got['lines'][0]), 'The B[-u-]{+o+}yer now pays.')


if __name__ == '__main__':
    unittest.main()
