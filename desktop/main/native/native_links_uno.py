# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""One link stays one link in the saved docx (dev-board#2881), same rules as joinSplitLinks in office_thread.js.

Taking deletions out of the model (final_text, final_view, the Final view of a save) and putting them back cuts a link
in pieces at each end of a deletion inside it. join() sets the pieces' own link over their whole range again before a
save. Two links to one address that stand side by side look like such pieces: their borders ("seams") are remembered
when the file is opened and when a link is made, as the last character of the left and the first of the right link.
"""
import re
import time
import zipfile

LINK_PROPS = ('HyperLinkURL', 'HyperLinkName', 'HyperLinkTarget')
# Neither opening nor saving may wait longer for the links; the session gives up a call after 45 s.
BUDGET_SECONDS = 10
TEXT_PARTS = re.compile(r'word/(document|header|footer|footnotes|endnotes)[^/]*\.xml$')
TOKEN = re.compile(r'<w:hyperlink[\s>]|</w:(?:hyperlink|fldSimple|p)>|<w:(?:t|delText)(?:\s[^>]*)?>[^<]'
                   r'|<w:(?:tab|br|cr|sym|drawing|pict|object|footnoteReference|endnoteReference)[\s/>]'
                   r'|<w:fldChar\s[^>]*w:fldCharType="end"|\bHYPERLINK\s')


def has_touching_links(path):
    with zipfile.ZipFile(path) as source:
        for name in filter(TEXT_PARTS.match, source.namelist()):
            closed = False
            for token in TOKEN.findall(source.read(name).decode('utf-8', 'replace')):
                if token.startswith(('<w:hyperlink', 'HYPERLINK')):
                    if closed:
                        return True
                else:
                    closed = token in ('</w:hyperlink>', '</w:fldSimple>') or token.startswith('<w:fldChar')
    return False


def link_of(range):
    return tuple(str(range.getPropertyValue(name) or '') for name in LINK_PROPS)


def linked_paragraphs(text):
    """A cursor over each paragraph with a link in it. One cursor for the whole text: every UNO object that crosses
    the process border costs about 0.5 ms, a call on a known one 0.1 ms."""
    cursor = text.createTextCursor()
    cursor.gotoStart(False)
    more = True
    while more:
        cursor.gotoEndOfParagraph(True)
        # Asks the whole paragraph at once; must be asked on a text cursor.
        yield cursor if cursor.getPropertyState('HyperLinkURL').value != 'DEFAULT_VALUE' else None
        cursor.collapseToEnd()
        more = cursor.gotoNextParagraph(False)


def stories(model):
    """Every text: body, table cells, notes, frames, text boxes, headers and footers."""
    yield model.getText()
    tables = model.getTextTables()
    for index in range(tables.getCount()):
        table = tables.getByIndex(index)
        for name in table.getCellNames():
            yield table.getCellByName(name)
    for notes in (model.getFootnotes(), model.getEndnotes()):
        for index in range(notes.getCount()):
            yield notes.getByIndex(index)
    frames = model.getTextFrames()
    for index in range(frames.getCount()):
        yield frames.getByIndex(index).getText()
    page = model.getDrawPage()
    for index in range(page.getCount()):
        shape = page.getByIndex(index)
        if shape.getPropertySetInfo().hasPropertyByName('TextBox') and shape.getPropertyValue('TextBox'):
            yield shape.getText()
    styles = model.getStyleFamilies().getByName('PageStyles')
    for index in range(styles.getCount()):
        style = styles.getByIndex(index)
        for part in ('Header', 'Footer'):
            if style.getPropertyValue(part + 'IsOn'):
                for side in ('', 'Left', 'First'):
                    text = style.getPropertyValue(part + 'Text' + side)
                    if text:
                        yield text


def link_runs(cursor):
    """Every run of touching portions with the same link: (pieces, follows another link). A piece is a dict of its
    range, link, struck, and edges: the ends of tracked changes between it and the piece before."""
    runs, pieces, edges, struck, follows = [], [], [], 0, False
    portions = cursor.createEnumeration().nextElement().createEnumeration()

    def flush():
        nonlocal pieces, follows
        if len(pieces) > 1:
            runs.append((pieces, follows))
        follows, pieces = bool(pieces), []

    while portions.hasMoreElements():
        portion = portions.nextElement()
        kind = portion.getPropertyValue('TextPortionType')
        if kind == 'Redline':
            change = portion.getPropertyValue('RedlineType')
            if change == 'Delete':
                struck += 1 if portion.getPropertyValue('IsStart') else -1
            edges.append(change)
        elif kind == 'Text':
            link = link_of(portion) if portion.getPropertyValue('HyperLinkURL') else None
            if not pieces or pieces[0]['link'] != link:
                flush()
            if link:
                pieces.append(dict(range=portion, link=link, struck=struck > 0, edges=edges))
            else:
                follows = False
            edges = []
        elif kind not in ('Bookmark', 'SoftPageBreak'):
            flush()
            follows, edges = False, []
    flush()
    return runs


def link_over(cursor):
    """The link that every character in the cursor has, or None."""
    name, target, url = cursor.getPropertyValues(('HyperLinkName', 'HyperLinkTarget', 'HyperLinkURL'))
    return (url, name or '', target or '') if url else None


def grow(cursor, at, step, link):
    """The cursor holds one character with this link, next to the position: extend it as far as the link goes. False if
    it met a line end: over a paragraph end link_over() may speak for the first paragraph only."""
    held, size, doubling = 1, 8, True
    while size:
        moved = step(size, True)
        if moved and link_over(cursor) == link:
            if '\n' in cursor.getString():
                return False
            held += size
            size = size * 2 if doubling else size // 2
            continue
        # Not by going back the same way: at the end of the text it went less far, and it takes a table as a whole.
        cursor.gotoRange(at, False)
        step(held, True)
        size, doubling = size // 2, False
    return True


def paragraph_of(range):
    cursor = range.getText().createTextCursorByRange(range)
    cursor.gotoStartOfParagraph(False)
    cursor.gotoEndOfParagraph(True)
    return cursor


def inside(text, outer, range):
    try:
        return text.compareRegionStarts(outer, range) >= 0 and text.compareRegionEnds(range, outer) >= 0
    except Exception:
        return False  # another part of the document


class NativeLinks:
    def __init__(self):
        self._reset(None)

    def _own(self, model):
        if self.model != model:
            self._reset(model)

    def _reset(self, model):
        # cut: deletions were hidden since the last join. touching: links stand side by side in this document.
        self.model, self.seams, self.unsure, self.cut, self.touching = model, [], False, False, False

    def _remember(self, at):
        text = at.getText()
        left, right = text.createTextCursorByRange(at), text.createTextCursorByRange(at)
        if (left.goLeft(1, True) and right.goRight(1, True) and '\n' not in (left.getString(), right.getString())
                and link_of(left)[0] and link_of(left) == link_of(right)):
            self.touching = True
            self.seams.append((link_of(left), left, right))

    def hiding(self, model):
        self._own(model)
        self.cut = True

    def opened(self, model, path):
        """Nothing was hidden yet in this document: every border between two pieces may be a seam."""
        self._reset(model)
        self.unsure = True  # until the look is complete nothing may be joined
        deadline = time.monotonic() + BUDGET_SECONDS
        self.touching = has_touching_links(path)
        for text in stories(model) if self.touching else ():
            for paragraph in linked_paragraphs(text):
                if time.monotonic() > deadline:
                    return dict(success=True, unsure=True)
                for pieces, _ in link_runs(paragraph) if paragraph else ():
                    for piece in pieces[1:]:
                        self._remember(piece['range'].getStart())
        self.unsure = False
        return dict(success=True, seams=len(self.seams))

    def made(self, model, cursor):
        """A link was just made here: next to one with the same address it is a link of its own."""
        self._own(model)
        try:
            for at in (cursor.getStart(), cursor.getEnd()):
                self._remember(at)
        except Exception:
            self.unsure = True

    def _seams_in(self, pieces):
        seams = [seam for seam in self.seams if seam[0] == pieces[0]['link']]
        found = set()
        if not seams:
            return found
        text = pieces[0]['range'].getText()
        starts = [piece['range'].getStart() for piece in pieces]
        last = pieces[-1]['range'].getEnd()
        for _, left, right in seams:
            try:
                if (text.compareRegionStarts(starts[0], right.getEnd()) < 0
                        or text.compareRegionStarts(left.getStart(), last) < 0):
                    continue
            except Exception:
                continue  # another part of the document
            left_gone, right_gone = left.isCollapsed(), right.isCollapsed()
            first, end = text.createTextCursorByRange(left.getStart()), text.createTextCursorByRange(right.getEnd())
            if not left_gone:
                first.goRight(1, False)
            if not right_gone:
                end.goLeft(1, False)
            # A struck character comes back beside its cursor, not in it: then the other cursor tells where the seam is.
            if left_gone and not right_gone:
                first.gotoRange(end, False)
            if right_gone and not left_gone:
                end.gotoRange(first, False)
            at = [index for index in range(1, len(pieces)) if text.compareRegionStarts(first, starts[index]) >= 0
                  and text.compareRegionStarts(starts[index], end) >= 0]
            # Both characters struck: the seam is somewhere in the deletion that ends here.
            if left_gone and right_gone and at:
                index = at[0] - 1
                while index > 0 and pieces[index]['struck']:
                    at.append(index)
                    index -= 1
            found.update(at)
        return found

    def _collect(self, pieces, follows, joins):
        borders = sorted(self._seams_in(pieces)) + [len(pieces)]
        start = 0
        for end in borders:
            edges = [edge for piece in pieces[start + 1:end] for edge in piece['edges']]
            if (follows or start) and edges:
                # The docx filter drops the rest of a link that starts right where another link ended if a tracked
                # change begins or ends inside it. Written piece by piece, all of its text stays a link.
                spans = [(index, index) for index in range(start, end)]
            else:
                spans = [(start, end - 1)] if 'Delete' in edges else []
            for first, last in spans:
                cursor = pieces[first]['range'].getText().createTextCursorByRange(pieces[first]['range'].getStart())
                cursor.gotoRange(pieces[last]['range'].getEnd(), True)
                joins.append((cursor, pieces[0]['link']))
            start = end

    def _whole_link(self, at, text, right, left, forward):
        """The link of the character after (before) this position: a cursor over all of it, and whether its paragraph
        must be looked at piece by piece. None if there is no link."""
        right.gotoRange(at, False)
        left.gotoRange(at, False)
        first, second = (right, left) if forward else (left, right)
        step = lambda cursor: cursor.goRight if cursor is right else cursor.goLeft
        link = step(first)(1, True) and link_over(first)
        if not link:
            return None
        sure = grow(first, at, step(first), link)
        if step(second)(1, True) and link_over(second) == link:
            sure = grow(second, at, step(second), link) and sure
        else:
            second.gotoRange(at, False)
        whole = text.createTextCursorByRange(right)
        whole.gotoRange(left, True)
        left.collapseToStart()
        follows = left.goLeft(1, True) and link_over(left) is not None
        return whole, link, follows or not sure or self._seam_in(text, whole, link)

    def _seam_in(self, text, whole, link):
        for url, left, right in self.seams:
            try:
                if (url == link and text.compareRegionStarts(whole, right) >= 0
                        and text.compareRegionEnds(left, whole) >= 0):
                    return True
            except Exception:
                pass  # another part of the document
        return False

    def join(self, model):
        """Sets the link only: no revision, no undo step, not a change of the document."""
        self._own(model)
        if self.unsure or not (self.cut or self.touching):
            return dict(success=True, joined=0, unsure=self.unsure)
        deadline, joins, complete = time.monotonic() + BUDGET_SECONDS, [], True
        text = cursors = whole = seen = queued = None
        changes = model.getRedlines().createEnumeration()
        while changes.hasMoreElements():
            if time.monotonic() > deadline:
                complete = False
                break
            change = changes.nextElement()
            kind = change.getPropertyValue('RedlineType')
            if kind != 'Delete' and not (kind == 'Insert' and self.touching):
                continue
            for name in ('RedlineStart', 'RedlineEnd'):
                at = change.getPropertyValue(name)
                if at is None or (seen and inside(text, seen, at)):
                    continue
                if whole and inside(text, whole, at):
                    if kind == 'Delete' and not queued:
                        joins.append((whole, link))
                        queued = True
                    continue
                try:
                    cursors[0].gotoRange(at, False)
                except Exception:  # the first one, or another part of the document
                    text = at.getText()
                    cursors, whole, seen = (text.createTextCursorByRange(at), text.createTextCursorByRange(at)), None, None
                found = self._whole_link(at, text, *cursors, name == 'RedlineStart')
                if not found:
                    continue
                whole, link, by_piece = found
                if by_piece:
                    whole = None
                    seen = paragraph_of(at)
                    for pieces, follows in link_runs(seen):
                        self._collect(pieces, follows, joins)
                    break
                queued = kind == 'Delete'
                if queued:
                    joins.append((whole, link))
        if joins:
            undo, recording = model.getUndoManager(), model.getPropertyValue('RecordChanges')
            modified = model.isSetModifiedEnabled()
            if modified:
                model.disableSetModified()
            undo.lock()
            try:
                if recording:
                    model.setPropertyValue('RecordChanges', False)
                for cursor, link in joins:
                    for name, value in zip(LINK_PROPS, link):
                        if value:
                            cursor.setPropertyValue(name, value)
            finally:
                if recording:
                    model.setPropertyValue('RecordChanges', True)
                undo.unlock()
                if modified:
                    model.enableSetModified()
        self.cut = not complete
        return dict(success=True, joined=len(joins), complete=complete)


links = NativeLinks()
