# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""dev-board#3097: an AI edit of a clause whose bold title and plain body share one paragraph, in a real Writer.

Same rule and notation as frontend/tests/lowa-e2e/soft-break-redline.mjs: only the words that differ are tracked, a
sentence that stays is in no revision, new text has the format of its place, reject all gives the original back.
Runs the product's own commands inside a headless LibreOffice with its own profile (no window):
  AWD_WRITER_SOFFICE=/Applications/LibreOffice.app/Contents/MacOS/soffice python3 -m unittest test_native_soft_break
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
# *bold 14 pt*, b(bold), s(14 pt), _underlined_, ⏎ soft break, 〔the words a comment stands on〕, ¶ next paragraph,
# {-another reviewer's deletion-}, {+another reviewer's insertion+}, L(a link),
# S(bold 14 pt from the character style Strong): read back as what it looks like. Struck text put back behind such a title
# can keep the name of the style, with its own plain format written over it.
FORMAT = {'*': '<w:b/><w:sz w:val="28"/>', 'b': '<w:b/>', 's': '<w:sz w:val="28"/>', '_': '<w:u w:val="single"/>', 'S': '<w:rStyle w:val="Strong"/>',
          'L': '<w:rStyle w:val="Hyperlink"/>'}
# name, the paragraph as loaded, the same with the tracked changes the AI edit must leave ([-struck-], [+new+]).
# The text the AI asks for is the second one with everything accepted. The last field: how it is edited.
CASES = [
    ['card, clause 2: the total amount stays', '*第二条 服务费用与付款方式⏎*本协议项下服务费总额为人民币 300,000 元（含税）。甲方应于本协议签署后 3 个工作日内支付全部服务费。',
     '*第二条 服务费用与付款方式⏎*本协议项下服务费总额为人民币 300,000 元（含税）。甲方应于本协议签署后 [-3-][+15+] 个工作日内支付全部服务费。'],
    ['new words first in the body are plain', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[+双方确认，+]服务费为三万元。'],
    ['the first word of the body', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[-服务费-][+报酬+]为三万元。'],
    ['title and body both change at the break', '*第二条 费用⏎*服务费为三万元。', '*第二条 [-费用-][+价款+]⏎*[-服务费-][+报酬+]为三万元。'],
    ['one change across the edge of the title', '*第二条 费用：*报酬为三万元。', '*第二条 *[-*费用：*报酬-][+*价款：*总价+]为三万元。'],
    ['a line added behind the title', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[+双方确认如下：⏎+]服务费为三万元。'],
    ['a line added at the end', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*服务费为三万元。[+⏎乙方应先开具发票。+]'],
    ['numbered lines: one changed, one dropped', '*第五条 交付⏎*（一）乙方应交付诊断报告。⏎（二）乙方应交付流程方案。⏎（三）甲方应在三日内验收。',
     '*第五条 交付⏎*（一）乙方应交付诊断报告[+及底稿+]。⏎[-（二）乙方应交付流程方案。⏎-]（三）甲方应在三日内验收。'],
    ['really rewritten: one replacement, the title stays', '*第六条 争议解决⏎*因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。',
     '*第六条 争议解决⏎*[-因本协议引起的争议，双方应协商解决；协商不成的，提交乙方所在地人民法院诉讼解决。-][+凡与本合同有关的一切纠纷，均应提交北京仲裁委员会，按照申请仲裁时该会现行有效的规则进行仲裁，裁决是终局的。+]'],
    ['a sentence between two changes stays whole', '*第二条 费用⏎*付款前乙方应开具发票。甲方应在三日内付款。验收后甲方应付清尾款。',
     '*第二条 费用⏎*[-付款前乙方应开具发票-][+服务费为三万元+]。甲方应在三日内付款。[-验收后甲方应付清尾款。-]'],
    ['no soft break: a sentence stays whole', '税费由乙方承担。甲方应在三日内验收。乙方应交付底稿。',
     '[-税费由乙方承担-][+甲方应在三日内付款+]。甲方应在三日内验收。[-乙方应交付底稿。-]'],
    ['underlined words', '*第二条 费用⏎*甲方应在_三十日_内支付_全部_价款。', '*第二条 费用⏎*甲方应在[-_三十_-][+_六十_+]_日_内支付_全部_价款[+及利息+]。'],
    ['a word in each of three formats', '*第二条 费用⏎*b(付款期限：)三日。s(验收期限：)五日。',
     '*第二条 [-费用-][+价款+]⏎*[-b(付款)-][+b(支付)+]b(期限：)三日。[-s(验收)-][+s(确认)+]s(期限：)五日。'],
    ["another reviewer's comment", '*第二条 费用⏎*服务费为〔三万元〕。甲方应在三日内付款。', '*第二条 费用⏎*[-服务费-][+报酬+]为〔三万元〕。甲方应在[-三-][+十五+]日内付款。'],
    ["another reviewer's revisions", '*第二条 费用⏎*服务费为{-二-}{+三+}万元。甲方应在三日内付款。', '*第二条 费用⏎*服务费为{-二-}{+三+}万元。甲方应在[-三-][+十五+]日内付款。'],
    ['English', '*2. Fees⏎*The total fee is RMB 300,000. The Buyer shall pay within 3 days.', '*2. Fees⏎*The total fee is RMB 300,000. The [-Buyer-][+Seller+] shall pay within [-3-][+15+] days.'],
    ['numbered paragraph', '*服务费用⏎*服务费总额为三万元。甲方应在三日内付款。', '*服务费用⏎*服务费总额为三万元。甲方应在[-三-][+十五+]日内付款。', 'numbered'],
    ['table cell', '*服务费用⏎*服务费总额为三万元。甲方应在三日内付款。', '*服务费用⏎*[+双方确认，+]服务费总额为三万元。甲方应在[-三-][+十五+]日内付款。', 'cell'],
    ['only the body is selected', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*[-服务费-][+报酬+]为三万元。', '服务费为三万元。'],
    # Without a soft break in it, a line the AI adds is a new paragraph, as before
    ['a new paragraph behind one that stays', '税费由乙方承担。', '税费由乙方承担。¶[+乙方应先开具发票。+]'],
    ['a change of two formats at the very start', '*费用：*报酬为三万元。', '[-*费用：*报酬-][+*价款：*总价+]为三万元。'],
    ['a title in a character style', 'S(第二条 费用⏎)服务费为三万元。', 'S(第二条 费用⏎)[-服务费-][+报酬+]为三万元。'],
    ['a link in front', '详见L(附件一)服务费为三万元。', '详见L(附件一)[-服务费-][+报酬+]为三万元。'],
    # The text cannot be written: the file is as it was, also the format of the text that was about to be struck
    ['the write fails', '*第二条 费用⏎*服务费为三万元。', '*第二条 费用⏎*服务费为三万元。', 'fails'],
]


def run_xml(text, kind='', tag='w:t'):
    parts = ['<%s xml:space="preserve">%s</%s>' % (tag, part, tag) if part else '' for part in text.split('⏎')]
    return '<w:r><w:rPr>' + FORMAT.get(kind, '') + '</w:rPr>' + '<w:br/>'.join(parts) + '</w:r>'


def runs(line):
    out = ''
    for part in re.split(r'(\*[^*]*\*|_[^_]*_|[bsSL]\([^)]*\)|〔|〕|\{[-+].*?[-+]\})', line):
        if part == '〔':
            out += '<w:commentRangeStart w:id="4"/>'
        elif part == '〕':
            out += '<w:commentRangeEnd w:id="4"/><w:r><w:commentReference w:id="4"/></w:r>'
        elif part[:1] == '{':
            tag = 'w:ins' if part[1] == '+' else 'w:del'
            out += ('<%s w:id="%d" w:author="Original Reviewer" w:date="2026-12-20T10:00:00Z">' % (tag, 5 + (tag == 'w:ins'))
                    + run_xml(part[2:-2], tag='w:t' if tag == 'w:ins' else 'w:delText') + '</%s>' % tag)
        elif part[:2] == 'L(':
            out += '<w:hyperlink r:id="rIdlink">' + run_xml(part[2:-1], 'L') + '</w:hyperlink>'
        elif re.fullmatch(r'[bsS]\(.*\)', part):
            out += run_xml(part[2:-1], part[0])
        elif part[:1] in ('*', '_'):
            out += run_xml(part[1:-1], part[0])
        elif part:
            out += run_xml(part)
    return out


def docx(path, line, how):
    body = '<w:p>' + ('<w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr></w:pPr>' if how == 'numbered' else '') + runs(line) + '</w:p>'
    if how == 'cell':
        body = ('<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="9000"/></w:tblGrid><w:tr><w:tc><w:tcPr>'
                '<w:tcW w:w="9000" w:type="dxa"/></w:tcPr>' + body + '</w:tc></w:tr></w:tbl><w:p/>')
    kinds = [('document', 'document.main'), ('comments', 'comments'), ('numbering', 'numbering'), ('styles', 'styles')]
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as target:
        target.writestr('[Content_Types].xml', '<Types xmlns="' + PKG + 'content-types"><Default Extension="rels" ContentType='
                        '"application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>'
                        + ''.join('<Override PartName="/word/%s.xml" ContentType="application/vnd.openxmlformats-officedocument.'
                                  'wordprocessingml.%s+xml"/>' % pair for pair in kinds) + '</Types>')
        target.writestr('_rels/.rels', '<Relationships xmlns="' + PKG + 'relationships"><Relationship Id="rId1" Type="' + R
                        + '/officeDocument" Target="word/document.xml"/></Relationships>')
        target.writestr('word/_rels/document.xml.rels', '<Relationships xmlns="' + PKG + 'relationships">' + ''.join(
            '<Relationship Id="rId%s" Type="%s/%s" Target="%s.xml"/>' % (name, R, name, name) for name in ('comments', 'numbering', 'styles'))
                        + '<Relationship Id="rIdlink" Type="' + R + '/hyperlink" Target="https://example.com/" TargetMode="External"/></Relationships>')
        target.writestr('word/styles.xml', '<w:styles xmlns:w="' + W + '"><w:style w:type="character" w:styleId="Strong"><w:name w:val="Strong"/>'
                        '<w:rPr><w:b/><w:sz w:val="28"/></w:rPr></w:style><w:style w:type="character" w:styleId="Hyperlink"><w:name w:val="Hyperlink"/>'
                        '<w:rPr><w:color w:val="0563C1"/><w:u w:val="single"/></w:rPr></w:style></w:styles>')
        target.writestr('word/comments.xml', '<w:comments xmlns:w="' + W + '"><w:comment w:id="4" w:author="Original Reviewer"><w:p><w:r>'
                        '<w:t>Comment to retain</w:t></w:r></w:p></w:comment></w:comments>')
        target.writestr('word/numbering.xml', '<w:numbering xmlns:w="' + W + '"><w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/>'
                        '<w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl></w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num></w:numbering>')
        target.writestr('word/document.xml', '<w:document xmlns:w="' + W + '" xmlns:r="' + R + '"><w:body>' + body + '</w:body></w:document>')


def tidy(line):
    """One way to write the same document: bold over a mark (*a[+b+]c*) or split at it, neighbours of one kind joined."""
    line = re.sub(r'S\(([^)]*)\)', r'*\1*', line).replace('+][+', '').replace('-][-', '').replace('+}{+', '').replace('-}{-', '')
    out, bold = '', False
    for part in re.split(r'(\*|[\[{][-+]|[-+][\]}])', line):
        if part == '*':
            bold = not bold
        out += '*' + part + '*' if bold and re.fullmatch(r'[\[{][-+]|[-+][\]}]', part) else part
    for twice in ('[++]', '**', '__', ')b(', ')s('):
        out = out.replace(twice, '')  # [++]: the mark of a new paragraph
    return re.sub(r'(\[\+[^\]]*\+\])(\[-[^\]]*-\])', r'\2\1', out)  # the new word before or behind the struck one


def read(path):
    with zipfile.ZipFile(path) as source:
        xml = source.read('word/document.xml').decode()
        comments = source.read('word/comments.xml').decode() if 'word/comments.xml' in source.namelist() else ''
    out, form, in_run, link = '', set(), False, False
    for close, tag, attrs, empty, text in re.findall(r'<(/?)([\w:]+)([^>]*?)(/?)>([^<]*)', xml[xml.index('<w:body'):]):
        at = lambda name: (re.search('w:' + name + '="([^"]*)"', attrs) or [None, ''])[1]
        on = {'w:b': at('val') not in ('false', '0'), 'w:sz': at('val') == '28', 'w:u': at('val') != 'none'}
        if tag == 'w:hyperlink':
            out, link = out + (')' if close else 'L('), not close
        if tag == 'w:rStyle' and at('val') == 'Strong':
            form.update(('w:b', 'w:sz'))
        if tag == 'w:r':
            in_run, form = not close, set()
        elif tag in on and in_run:
            (form.add if on[tag] else form.discard)(tag)
        elif tag == 'w:br' or (tag in ('w:t', 'w:delText') and not close and not empty):
            text = '⏎' if tag == 'w:br' else text
            out += ('%s' if link else '_%s_' if 'w:u' in form else '*%s*' if {'w:b', 'w:sz'} <= form else 'b(%s)' if 'w:b' in form
                    else 's(%s)' if 'w:sz' in form else '%s') % text
        elif tag == 'w:commentRangeStart':
            out += '〔'
        elif tag == 'w:commentRangeEnd':
            out += '〕' if 'Comment to retain' in comments else '〕comment lost'
        elif tag == 'w:p' and close:
            out += '¶'
        elif tag in ('w:ins', 'w:del') and not empty:
            sign, other = '+' if tag == 'w:ins' else '-', at('author') == 'Original Reviewer'
            if not close:
                ending = sign + ('}' if other else ']')
            out += ending if close else ('{' if other else '[') + sign
        elif tag == 'w:rPrChange' and not close:
            out += 'FORMAT'
    return tidy(out).rstrip('¶'), xml.count('<w:numPr>')


def chosen(marked, sign):
    """The document with all changes accepted (sign '+') or rejected ('-')."""
    other = '-' if sign == '+' else '+'
    line = re.sub(r'\[\%s.*?\%s\]|\{\%s.*?\%s\}' % ((other,) * 4), '', marked)
    return tidy(re.sub(r'\[\%s(.*?)\%s\]|\{\%s(.*?)\%s\}' % ((sign,) * 4), lambda found: found[1] or found[2] or '', line))


def plain(line):
    return re.sub(r'[bsSL]\(([^)]*)\)|[*_〔〕]', lambda found: found[1] or '', line).replace('⏎', '\n').replace('¶', '\n')


# Runs inside LibreOffice as a user macro.
MACRO = r'''
import json, os, sys, traceback
def run(*_):
    import uno
    from com.sun.star.beans import PropertyValue
    root, cases = json.loads(os.environ['AWD_SOFT_BREAK'])
    desktop, context = XSCRIPTCONTEXT.getDesktop(), XSCRIPTCONTEXT.getComponentContext()
    results = []
    try:
        sys.path.insert(0, os.environ['AWD_SOFT_BREAK_SOURCE'])
        import native_review_uno as review
        import native_document_edit_uno as edit
        commands = edit.NativeDocumentEdits(review.document_commands)
        write = edit.apply_replacement
        def refuse(*_):
            raise RuntimeError('refused')
        url = lambda index, step: uno.systemPathToFileUrl(root + '/' + str(index) + '-' + step + '.docx')
        props = lambda **kw: tuple(PropertyValue(Name=key, Value=value) for key, value in kw.items())
        def open_document(index, step):
            return desktop.loadComponentFromURL(url(index, step), '_blank', 0, props(Hidden=True))
        def save(model, index, step):
            model.storeToURL(url(index, step), props(FilterName='MS Word 2007 XML'))
        for index, (new, how) in enumerate(cases):
            model, row = open_document(index, 'source'), {}
            save(model, index, 'loaded')
            model.setPropertyValue('RecordChanges', True)
            def send(action, params):
                return commands.execute(action, dict(params, __agent=True), model, uno, context,
                                        document_epoch=1, revision=1, read_only=False)
            try:
                history, story = model.getUndoManager(), model.getText().getString()
                if how == 'fails':
                    edit.apply_replacement = refuse
                if how in (None, 'numbered', 'fails'):
                    row['result'] = send('modify_paragraph', dict(index=0, newText=new))['success']
                else:
                    if how == 'cell':
                        cell = model.getTextTables().getByIndex(0).getCellByName('A1')
                        found = cell.createTextCursor()
                        found.gotoEnd(True)
                    else:
                        search = model.createSearchDescriptor()
                        search.SearchString = how
                        found = model.findFirst(search)
                    model.getCurrentController().select(found)
                    row['result'] = send('replace_selection', dict(text=new))['success']
                row['steps'] = len(history.getAllUndoActionTitles())
                edited = model.getText().getString()
                history.undo()
                row['undone'] = model.getText().getString() == story and not history.isUndoPossible()
                history.redo()
                row['redone'] = model.getText().getString() == edited
                send('collapse_selection', {})  # the next command of the same turn hides and shows the changes again
            except Exception as error:
                row['error'] = str(error) + ('' if how == 'fails' else traceback.format_exc())
                row['tracking'] = model.getPropertyValue('RecordChanges')
            edit.apply_replacement = write
            save(model, index, 'edited')
            model.close(True)
            for action in ('Accept', 'Reject'):
                model = open_document(index, 'edited')
                dispatcher = context.ServiceManager.createInstance('com.sun.star.frame.DispatchHelper')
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
class NativeSoftBreak(unittest.TestCase):
    def test_only_the_words_that_differ_are_tracked(self):
        self.maxDiff = None
        with tempfile.TemporaryDirectory(prefix='awd-soft-break-') as root:
            root = Path(root).resolve()
            scripts = root / 'profile/user/Scripts/python'
            scripts.mkdir(parents=True)
            (scripts / 'soft_break.py').write_text(MACRO)
            sent = []
            for index, (_, line, marked, *how) in enumerate(CASES):
                how = how[0] if how else None
                docx(root / ('%d-source.docx' % index), line, how)
                new = plain(chosen(marked, '+')) if how != 'fails' else '第二条 费用\n报酬为三万元。'
                if how not in (None, 'numbered', 'cell', 'fails'):  # the text in front of the passage is not sent
                    new = new[plain(line).index(how):]
                sent.append([new, how])
            env = {**os.environ, 'PYTHONDONTWRITEBYTECODE': '1', 'AWD_AI_AUTHOR': 'AI WorkDeck',
                   'AWD_SOFT_BREAK_SOURCE': str(SOURCE), 'AWD_SOFT_BREAK': json.dumps([str(root), sent])}
            subprocess.run([os.environ['AWD_WRITER_SOFFICE'], '-env:UserInstallation=' + (root / 'profile').as_uri(),
                            '--headless', '--norestore', '--nologo',
                            'vnd.sun.star.script:soft_break.py$run?language=Python&location=user'],
                           env=env, timeout=170, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            results = json.loads((root / 'result.json').read_text())
            self.assertFalse(results[-1].get('fatal'), results[-1].get('fatal'))
            self.assertEqual(len(results), len(CASES))
            for index, (name, line, marked, *how) in enumerate(CASES):
                state = lambda step: read(root / ('%d-%s.docx' % (index, step)))
                numbers = int(how == ['numbered'])
                with self.subTest(name):
                    if how == ['fails']:
                        self.assertEqual((results[index]['tracking'], 'EDIT_OUTCOME_UNKNOWN' in results[index]['error']), (True, True), results[index])
                        xml = [zipfile.ZipFile(root / ('%d-%s.docx' % (index, step))).read('word/document.xml') for step in ('loaded', 'edited')]
                        self.assertEqual(*(re.findall(rb'<w:r>.*?</w:r>', part) for part in xml))
                    else:
                        self.assertEqual(results[index], dict(result=True, steps=1, undone=True, redone=True))
                    self.assertEqual(state('loaded'), (tidy(line), numbers))
                    self.assertEqual(state('edited'), (tidy(marked), numbers))
                for action, sign in [('Accept', '+'), ('Reject', '-')]:
                    with self.subTest(name + ', ' + action):
                        self.assertEqual(state(action), (chosen(marked, sign).rstrip('¶'), numbers))


if __name__ == '__main__':
    unittest.main()
