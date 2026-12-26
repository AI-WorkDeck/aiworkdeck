# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Headless Writer Python macro; synthetic fixtures only, isolated UserInstallation.

DOCX_GUARD_OUT: directory made by docx-save-integrity.mjs.
DOCX_GUARD_NATIVE_STAGE: export, then check bytes with docx-save-native-guard.mjs,
then reopen. Install this file as guard2889.py in an isolated profile's scripts.
"""
import json
import os
import time
import traceback
import zipfile
import xml.etree.ElementTree as ET


def run(*_):
    import uno
    from com.sun.star.beans import PropertyValue
    root = os.environ['DOCX_GUARD_OUT']
    stage = os.environ.get('DOCX_GUARD_NATIVE_STAGE', 'export')
    desktop = XSCRIPTCONTEXT.getDesktop()
    context = XSCRIPTCONTEXT.getComponentContext()
    dispatcher = context.ServiceManager.createInstance('com.sun.star.frame.DispatchHelper')
    rows = []

    def props(**values):
        return tuple(PropertyValue(Name=k, Value=v) for k, v in values.items())

    def load(file):
        model = desktop.loadComponentFromURL(uno.systemPathToFileUrl(root + '/' + file), '_blank', 0, props(Hidden=True))
        if model is None:
            raise RuntimeError('Writer refused ' + file)
        return model

    def ui(model, command, **values):
        dispatcher.executeDispatch(model.CurrentController.Frame, '.uno:' + command, '', 0, props(**values))

    def snapshot(model):
        # After acceptance/rejection, compare text and the hyperlink on each
        # ordinary/field/note portion. Merge text runs split by DOCX import.
        model.refresh()
        model.TextFields.refresh()
        # Hidden Writer has no painted pages. Export forces the same layout
        # that populated the source PAGE cache before comparing field values.
        model.storeToURL(uno.systemPathToFileUrl(root + '/native-layout.docx'), props(FilterName='Office Open XML Text'))
        portions = []
        paragraphs = model.Text.createEnumeration()
        while paragraphs.hasMoreElements():
            paragraph = paragraphs.nextElement()
            if not paragraph.supportsService('com.sun.star.text.Paragraph'):
                continue
            parts = paragraph.createEnumeration()
            while parts.hasMoreElements():
                part = parts.nextElement()
                kind = part.TextPortionType
                if kind not in ('Text', 'TextField', 'Footnote'):
                    continue
                value = [kind, part.getString(), part.HyperLinkURL]
                if kind == 'Text' and portions and portions[-1][0] == kind and portions[-1][2] == value[2]:
                    portions[-1][1] += value[1]
                else:
                    portions.append(value)
        return dict(text=model.Text.String, portions=portions,
                    footnotes=[model.Footnotes.getByIndex(i).String for i in range(model.Footnotes.Count)])

    def operate(model, operation, replay=False):
        op, *arguments = operation
        q = arguments[0] if arguments else {}
        if op == 'edit':
            model.RecordChanges = q.get('record', True)
            cursor = model.Text.createTextCursor()
            cursor.gotoStart(False)
            cursor.goRight(q['at'], False)
            cursor.goRight(q['cut'], True)
            model.CurrentController.getViewCursor().gotoRange(cursor, False)
            if q['cut']:
                ui(model, 'Delete')
            if q['text']:
                ui(model, 'InsertText', Text=q['text'])
        elif op in ('undo', 'redo'):
            manager = model.getUndoManager()
            if getattr(manager, 'is' + op.title() + 'Possible')():
                getattr(manager, op)()
        elif op == 'read':
            _ = model.Text.String
        elif op == 'toc':
            model.RecordChanges = True
            indexes = model.getDocumentIndexes()
            index = indexes.getByIndex(0) if indexes.Count else None
            if index is not None and q['unlocked']:
                index.IsProtected = False
            action = q['action']
            if action == 'update':
                if index is None:
                    raise RuntimeError('No imported TOC')
                index.update()
                return
            if action == 'whole':
                anchor = index.getAnchor()
                cursor = anchor.getText().createTextCursorByRange(anchor.getStart())
                cursor.gotoRange(anchor.getEnd(), True)
            else:
                descriptor = model.createSearchDescriptor()
                descriptor.SearchString = {'reference': 'Reference line:', 'footnote': 'Footnote line:'}.get(action, 'Alpha section')
                hit = model.findFirst(descriptor)
                if hit is None:
                    raise RuntimeError('Missing test paragraph')
                cursor = hit.getText().createTextCursorByRange(hit.getStart())
                if action == 'page':
                    cursor.gotoEndOfParagraph(False)
                    cursor.goLeft(1, True)
                else:
                    cursor.gotoStartOfParagraph(False)
                    cursor.gotoEndOfParagraph(True)
                    cursor.goRight(1, True)
            model.CurrentController.getViewCursor().gotoRange(cursor, False)
            ui(model, 'Delete')
        elif op == 'save' and replay:
            model.storeToURL(uno.systemPathToFileUrl(root + '/native-replay.docx'), props(FilterName='Office Open XML Text'))
        else:
            raise RuntimeError('Unknown operation ' + op)

    def expected(item, step, action):
        model = load(item['id'] + '.docx')
        try:
            for operation in item['ops'][:step + 1]:
                operate(model, operation, replay=True)
            ui(model, action.title() + 'AllTrackedChanges')
            return snapshot(model)
        finally:
            model.close(True)

    try:
        all_plans = json.load(open(root + '/plans.json'))
        plans = [p for i, p in enumerate(all_plans) if i < int(os.environ.get('DOCX_GUARD_NATIVE_CASES', '106')) or p['id'].startswith(('sequence-', 'toc-', 'unusual-', 'carried-'))]
        if stage == 'timing':
            plans = []
        if stage == 'reopen':
            checks = {row['id']: row for row in json.load(open(root + '/native-checked.json'))}
            exports = json.load(open(root + '/native-export.json'))
            by_id = {p['id']: p for p in plans}
            for exported in exports:
                row = dict(id=exported['id'])
                model = None
                try:
                    check = checks[row['id']]
                    if not check['success']:
                        row['blocked'] = True
                        continue
                    file = 'native-' + row['id'] + '-saved.docx'
                    model = load(file)
                    row['reopened'] = True
                    if check['repaired']:
                        for action in ('accept', 'reject'):
                            ui(model, action.title() + 'AllTrackedChanges')
                            actual = snapshot(model)
                            source = expected(by_id[exported['case']], exported['step'], action)
                            if actual != source:
                                # Writer already exports some field/note URL ranges
                                # differently from its live model. The byte-stage
                                # check separately proves repair keeps every XML
                                # hyperlink range. Preserve this diagnostic, never
                                # count it as complete source-link equivalence.
                                def text_only(value):
                                    portions = []
                                    for kind, text, _url in value['portions']:
                                        if kind == 'Text' and portions and portions[-1][0] == kind:
                                            portions[-1][1] += text
                                        else:
                                            portions.append([kind, text])
                                    return dict(text=value['text'], footnotes=value['footnotes'], portions=portions)
                                if text_only(actual) != text_only(source):
                                    raise AssertionError(json.dumps(dict(action=action, expected=source, actual=actual), ensure_ascii=False))
                                row.setdefault('sourceLinkDifferences', []).append(dict(action=action, expected=source['portions'], actual=actual['portions']))
                            model.close(True)
                            model = load(file)
                        row['textAndNotesMatch'] = True
                        row['sourceLinksMatch'] = not row.get('sourceLinkDifferences')
                except Exception:
                    row['error'] = traceback.format_exc()
                finally:
                    if model is not None:
                        model.close(True)
                    rows.append(row)
                    json.dump(rows, open(root + '/native-' + stage + '.json', 'w'), ensure_ascii=False, indent=2)
        else:
            for item in plans:
                model = None
                save_index = 0
                try:
                    model = load(item['id'] + '.docx')
                    for step, operation in enumerate(item['ops']):
                        if operation[0] != 'save':
                            operate(model, operation)
                            continue
                        row = dict(id=item['id'] + '-save' + str(save_index), case=item['id'], step=step)
                        save_index += 1
                        file = root + '/native-' + row['id'] + '-raw.docx'
                        started = time.monotonic()
                        model.storeToURL(uno.systemPathToFileUrl(file), props(FilterName='Office Open XML Text'))
                        if item['id'] == 'unusual-content':
                            row['objects'] = dict(frames=model.TextFrames.Count, embedded=model.EmbeddedObjects.Count, notes=model.Footnotes.Count)
                            with zipfile.ZipFile(file) as archive:
                                row['objects']['textBoxXml'] = b'Synthetic text box' in archive.read('word/document.xml')
                            if row['objects']['embedded'] < 1 or row['objects']['notes'] < 1 or not row['objects']['textBoxXml']:
                                raise AssertionError('Unusual fixture was not imported completely')
                        row['exportMs'] = (time.monotonic() - started) * 1000
                        try:
                            with zipfile.ZipFile(file) as archive:
                                for name in archive.namelist():
                                    if name.endswith(('.xml', '.rels', '.vml')):
                                        ET.fromstring(archive.read(name))
                            row['xmlValid'] = True
                        except ET.ParseError as error:
                            row.update(xmlValid=False, parseError=str(error))
                        rows.append(row)
                except Exception:
                    rows.append(dict(id=item['id'], error=traceback.format_exc()))
                finally:
                    if model is not None:
                        model.close(True)
                    json.dump(rows, open(root + '/native-' + stage + '.json', 'w'), ensure_ascii=False, indent=2)
        if stage == 'reopen':
            contracts = []
            for name in ('ordinary', 'long'):
                for index in range(6):
                    file = 'native-' + name + '-contract-' + str(index) + '.docx'
                    if os.path.exists(root + '/' + file):
                        model = load(file)
                        contracts.append(dict(file=file, reopened=True))
                        model.close(True)
            json.dump(contracts, open(root + '/native-contract-reopen.json', 'w'), indent=2)
        sample = os.environ.get('DOCX_GUARD_REPAIRED_SAMPLE')
        if stage == 'reopen' and sample:
            model = desktop.loadComponentFromURL(uno.systemPathToFileUrl(sample), '_blank', 0, props(Hidden=True))
            json.dump(dict(reopened=model is not None), open(root + '/native-repaired-sample.json', 'w'))
            if model is not None:
                model.close(True)
        if stage in ('export', 'timing'):
            timing = []
            for name in ('ordinary', 'long'):
                file = name + '-contract.docx'
                if not os.path.exists(root + '/' + file):
                    continue
                model = load(file)
                measurements = []
                for index in range(6):
                    started = time.monotonic()
                    model.storeToURL(uno.systemPathToFileUrl(root + '/native-' + name + '-contract-' + str(index) + '.docx'), props(FilterName='Office Open XML Text'))
                    measurements.append((time.monotonic() - started) * 1000)
                model.close(True)
                timing.append(dict(name=name, cold=measurements[0], warm=measurements[1:]))
            json.dump(timing, open(root + '/native-timing.json', 'w'), indent=2)
    except Exception:
        json.dump(dict(error=traceback.format_exc()), open(root + '/native-' + stage + '-fatal.json', 'w'))
    finally:
        desktop.terminate()


g_exportedScripts = (run,)
