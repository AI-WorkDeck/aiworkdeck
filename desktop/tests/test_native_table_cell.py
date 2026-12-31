# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""dev-board#3097: clearing one table cell says which cell and row it was, in a real Writer; the row stays.

Runs the product's own commands inside a headless LibreOffice with its own profile (no window):
  AWD_WRITER_SOFFICE=/Applications/LibreOffice.app/Contents/MacOS/soffice python3 -m unittest test_native_table_cell
"""
from pathlib import Path
import json
import os
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[1] / 'main' / 'native'

# Runs inside LibreOffice as a user macro.
MACRO = r'''
import json, os, sys, traceback
def run(*_):
    import uno
    from com.sun.star.beans import PropertyValue
    desktop, context = XSCRIPTCONTEXT.getDesktop(), XSCRIPTCONTEXT.getComponentContext()
    out = {}
    try:
        sys.path.insert(0, os.environ['AWD_TABLE_CELL_SOURCE'])
        import native_review_uno as review
        import native_document_edit_uno as edit
        commands = edit.NativeDocumentEdits(review.document_commands)
        model = desktop.loadComponentFromURL('private:factory/swriter', '_blank', 0, (PropertyValue(Name='Hidden', Value=True),))
        text = model.getText()
        text.setString('正文')
        tables = []
        for rows in (['说明', '备注'], ['品名', '办公桌', '饮水机']):
            table = model.createInstance('com.sun.star.text.TextTable')
            table.initialize(len(rows), 2)
            text.insertTextContent(text.getEnd(), table, False)
            for row, name in enumerate(rows, 1):
                table.getCellByName('A%d' % row).setString(str(row))
                table.getCellByName('B%d' % row).setString(name)
            tables.append(table)
        model.storeAsURL(uno.systemPathToFileUrl(os.environ['AWD_TABLE_CELL'] + '.odt'), ())  # the commands need a document with a URL
        model.setPropertyValue('RecordChanges', True)
        def edit_text(find, new):
            search = model.createSearchDescriptor()
            search.SearchString = find
            model.getCurrentController().select(model.findFirst(search))
            return commands.execute('replace_selection', dict(text=new, __agent=True), model, uno, context,
                                    document_epoch=1, revision=1, read_only=False)
        out['cleared'] = edit_text('饮水机', '')
        out['changed'] = edit_text('办公桌', '会议桌')
        out['body'] = edit_text('正文', '')
        out['rows'] = tables[1].getRows().getCount()
        model.close(True)
    except Exception:
        out['fatal'] = traceback.format_exc()
    with open(os.environ['AWD_TABLE_CELL'], 'w') as target:
        json.dump(out, target)
    desktop.terminate()
g_exportedScripts = (run,)
'''


@unittest.skipUnless(os.environ.get('AWD_WRITER_SOFFICE'), 'a real LibreOffice is explicitly required')
class NativeTableCell(unittest.TestCase):
    def test_a_cleared_cell_names_its_row(self):
        with tempfile.TemporaryDirectory(prefix='awd-table-cell-') as root:
            root = Path(root).resolve()
            scripts = root / 'profile/user/Scripts/python'
            scripts.mkdir(parents=True)
            (scripts / 'table_cell.py').write_text(MACRO)
            env = {**os.environ, 'PYTHONDONTWRITEBYTECODE': '1', 'AWD_AI_AUTHOR': 'AI WorkDeck',
                   'AWD_TABLE_CELL_SOURCE': str(SOURCE), 'AWD_TABLE_CELL': str(root / 'result.json')}
            subprocess.run([os.environ['AWD_WRITER_SOFFICE'], '-env:UserInstallation=' + (root / 'profile').as_uri(),
                            '--headless', '--norestore', '--nologo',
                            'vnd.sun.star.script:table_cell.py$run?language=Python&location=user'],
                           env=env, timeout=170, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            result = json.loads((root / 'result.json').read_text())
        self.assertFalse(result.get('fatal'), result.get('fatal'))
        self.assertEqual(result['cleared'].get('tableCell'), dict(tableIndex=1, cell='B3', row=3))
        self.assertEqual(result['rows'], 3)
        self.assertNotIn('tableCell', result['changed'])
        self.assertNotIn('tableCell', result['body'])


if __name__ == '__main__':
    unittest.main()
