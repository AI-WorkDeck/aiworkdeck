# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""One link stays one link in the saved docx (dev-board#2881), same rules as joinSplitLinks in office_thread.js.

Taking deletions out of the model (final_text, final_view, the Final view of a save) and putting them back cuts a link
in pieces at each end of a deletion inside it. join() sets the pieces' own link over their whole range again before a
save. Two links to one address that stand side by side look like such pieces: their borders ("seams") are remembered
when the file is opened and when a link is made, as the last character of the left and the first of the right link.
Once one of the two was deleted or something came between them, nobody can say where the border is, not even after an
undo: all links to that address are then left alone and saved the way the engine does it.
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
    """Every run of touching portions with the same link: [pieces, follows another link, crowded: only
    notes, fields or comments stand between it and the next link]. A piece is a dict of its
    range, link, struck, edges: the ends of tracked changes between it and the piece before, and marked: a bookmark
    starts or ends there. A comment, bookmark, note or field inside a link ends nothing; all but the bookmark take a
    place in the text and have the link too: tail is the end of those behind a piece, and lead says that the link
    starts with one. broken: a note or field in or beside the link was deleted; written as one link Writer nests the
    tags wrongly and the file does not open again."""
    runs, pieces, edges, struck, follows, lead, broken, marked, between = [], [], [], 0, *[False] * 5
    portions = cursor.createEnumeration().nextElement().createEnumeration()

    def flush():
        nonlocal pieces, follows
        if pieces:
            runs.append([pieces, follows, False])
            follows, pieces = True, []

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
                if not pieces and follows and between:
                    runs[-1][2] = True
                pieces.append(dict(range=portion, link=link, struck=struck > 0, edges=edges, lead=lead, tail=None,
                                   broken=broken, marked=marked))
            else:
                follows = False
            edges, lead, broken, marked, between = [], False, False, False, False
        elif kind == 'Bookmark':
            marked = True
        elif kind != 'SoftPageBreak':
            between = True
            try:
                url = portion.getPropertyValue('HyperLinkURL')
            except Exception:  # cannot have a link
                url = ''
            if struck > 0 and kind != 'Annotation':
                broken = True
                if pieces:
                    pieces[0]['broken'] = True
            if pieces and pieces[0]['link'][0] != url:
                flush()
                edges = []
            if pieces:
                pieces[-1]['tail'] = portion.getEnd()
            else:
                lead = bool(url)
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


def deletes_a_mark(change, name):
    """Was a note, field or other object deleted with the text, in the paragraph where this change starts (ends)?"""
    start, end = change.getPropertyValue('RedlineStart'), change.getPropertyValue('RedlineEnd')
    text = start.getText()
    cursor = text.createTextCursorByRange(start if name == 'RedlineStart' else end)
    if name == 'RedlineStart':
        cursor.gotoEndOfParagraph(True)
        beyond = text.compareRegionEnds(cursor, end) < 0
    else:
        cursor.gotoStartOfParagraph(True)
        beyond = text.compareRegionStarts(cursor, start) > 0
    if beyond:
        cursor.gotoRange(start, False)
        cursor.gotoRange(end, True)
    portions = cursor.createEnumeration().nextElement().createEnumeration()
    while portions.hasMoreElements():
        if portions.nextElement().getPropertyValue('TextPortionType') not in (
                'Text', 'Redline', 'Annotation', 'Bookmark', 'SoftPageBreak'):
            return True
    return False


def inside(text, outer, range):
    try:
        return text.compareRegionStarts(outer, range) >= 0 and text.compareRegionEnds(range, outer) >= 0
    except Exception:
        return False  # another part of the document


def empty_link_at(at):
    """Did a deletion that was accepted leave a link without any text here? Then the position has a link, but the
    characters on both sides of it do not have one and the same."""
    cursor = at.getText().createTextCursorByRange(at)
    if not link_over(cursor):
        return False
    cursor.goLeft(1, False)
    cursor.goRight(2, True)
    return not link_over(cursor)


def links_in(part):
    """The links as they are now in a cursor over linked text: one ends where a position has no link. None if there is a
    link without text: joining removes it, and nobody can put it back. At the start of a paragraph it cannot be seen (a
    position there always has the link), so a link that starts there is never joined."""
    text, borders = part.getText(), [part.getStart()]
    if any(link_over(text.createTextCursorByRange(at)) for at in (borders[0], part.getEnd())):
        return None
    portions = part.createEnumeration().nextElement().createEnumeration()
    while portions.hasMoreElements():
        portion = portions.nextElement()
        at, kind = portion.getStart(), portion.getPropertyValue('TextPortionType')
        if text.compareRegionStarts(borders[-1], at) <= 0:
            if len(borders) == 1 and kind in ('TextField', 'Footnote'):
                return None  # Writer puts a field that a link starts with behind the first piece of its text
            continue
        if not link_over(text.createTextCursorByRange(at)):
            borders.append(at)
        elif empty_link_at(at):
            return None
    cursors = []
    for start, end in zip(borders, borders[1:] + [part.getEnd()]):
        cursor = text.createTextCursorByRange(start)
        cursor.gotoRange(end, True)
        cursors.append(cursor)
    return cursors


class Seam:
    """A border between two links with the same address: the character before it and the one behind it."""
    def __init__(self, at):
        self.text = at.getText()
        self.left, self.right = self.text.createTextCursorByRange(at), self.text.createTextCursorByRange(at)
        self.whole = self.left.goLeft(1, True) and self.right.goRight(1, True)
        self.link = link_of(self.right)
        self.letters = self._letters()

    def _letters(self):
        return self.left.getString() + self.right.getString()

    def real(self):
        return self.whole and '\n' not in self.letters and self.link[0] and link_of(self.left) == self.link

    def lost(self):
        """Nobody can say any more where the border is."""
        return (self.left.isCollapsed() or self.right.isCollapsed()
                or self.text.compareRegionStarts(self.left.getEnd(), self.right) != 0
                or self._letters() != self.letters)


class NativeLinks:
    def __init__(self):
        self._reset(None)

    def _own(self, model):
        if self.model != model:
            self._reset(model)

    def _reset(self, model):
        # cut: deletions were hidden since the last join. touching: links stand side by side in this document.
        # lost: links with a border that can no longer be trusted.
        self.model, self.seams, self.lost, self.unsure, self.cut, self.touching = model, [], set(), False, False, False
        self.before = []  # ([cursors], link) as they were before join()

    def _remember(self, at):
        seam = Seam(at)
        if seam.real():
            self.touching = True
            self.seams.append(seam)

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
                for pieces, _, _ in link_runs(paragraph) if paragraph else ():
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
        """Indexes with a seam before that piece. None: hands off these links. A tab or a change of formatting inside
        one link can look like a seam too; with a field or bookmark in it, cutting there loses text."""
        found, link = set(), pieces[0]['link']
        mixed = (pieces[0]['lead'] or any(piece['tail'] for piece in pieces)
                 or any(piece['marked'] for piece in pieces[1:]))
        text = pieces[0]['range'].getText()
        starts = [piece['range'].getStart() for piece in pieces]
        last = pieces[-1]['range'].getEnd()
        for seam in self.seams:
            if seam.link != link:
                continue
            try:
                if (text.compareRegionStarts(starts[0], seam.right.getEnd()) < 0
                        or text.compareRegionStarts(seam.left.getStart(), last) < 0):
                    continue
                index = next((i for i, at in enumerate(starts)
                              if text.compareRegionStarts(at, seam.right) == 0), 0)
            except Exception:
                continue  # another part of the document
            if not index or mixed or pieces[index]['edges'] or pieces[index]['struck'] or pieces[index - 1]['struck']:
                self.lost.add(link)
            else:
                found.add(index)
        return None if link in self.lost else found

    def _collect(self, pieces, follows, crowded, joins):
        # Joined, a crowded link would take the note or field behind it in and touch the next link, which would lose text.
        hands_off = crowded or pieces[0]['link'] in self.lost or any(piece['broken'] for piece in pieces)
        seams = None if hands_off else self._seams_in(pieces)
        if seams is None:
            return
        borders = sorted(seams) + [len(pieces)]
        start = 0
        for end in borders:
            edges = [edge for piece in pieces[start + 1:end] for edge in piece['edges']]
            if (follows or start) and edges:
                # The docx filter drops the rest of a link that starts right where another link ended if a tracked
                # change begins or ends inside it. Written piece by piece, all of its text stays a link; with a comment,
                # note or field in it that would only cut it once more.
                mixed = any(piece['lead'] or piece['tail'] for piece in pieces[start:end])
                spans = [] if mixed else [(index, index) for index in range(start, end)]
            else:
                spans = [(start, end - 1)] if 'Delete' in edges and not pieces[start]['lead'] else []
            if spans:
                over = lambda first, last: self._over(pieces[first], pieces[last])
                joins.append((over(start, end - 1), pieces[0]['link'], [over(*span) for span in spans]))
            start = end

    def _over(self, first, last):
        cursor = first['range'].getText().createTextCursorByRange(first['range'].getStart())
        cursor.gotoRange(last['tail'] or last['range'].getEnd(), True)
        return cursor

    def _whole_link(self, at, text, right, left, forward, marks):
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
        touches = left.goLeft(1, True) and link_over(left) is not None
        if marks and not touches:
            right.collapseToEnd()
            right.goRight(8, True)  # another link behind a few notes, too
            touches = right.getPropertyState('HyperLinkURL').value != 'DEFAULT_VALUE'
        return whole, link, touches or not sure or link in self.lost or self._seam_in(text, whole, link)

    def _seam_in(self, text, whole, link):
        for seam in self.seams:
            try:
                if (seam.link == link and text.compareRegionStarts(whole, seam.right) >= 0
                        and text.compareRegionEnds(seam.left, whole) >= 0):
                    return True
            except Exception:
                pass  # another part of the document
        return False

    def join(self, model):
        """Sets the link only: no revision, no undo step, not a change of the document. Once the file is written,
        cut_again() must follow: left joined, a link that later touches the one before it loses more text than its pieces."""
        self._own(model)
        if self.before:  # could not be put back after an earlier save: this document is not joined any more
            self.unsure = True
        if self.unsure or not (self.cut or self.touching):
            return dict(success=True, joined=0, unsure=self.unsure)
        deadline, joins, complete = time.monotonic() + BUDGET_SECONDS, [], True
        self.lost.update(seam.link for seam in self.seams if seam.lost())
        marks = bool(model.getFootnotes().getCount() or model.getEndnotes().getCount() or model.getDrawPage().getCount()
                     or model.getTextFields().createEnumeration().hasMoreElements())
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
                    if kind == 'Delete':
                        if not queued:
                            joins.append((whole, link, [whole]))
                            queued = True
                        if marks and deletes_a_mark(change, name):
                            joins[-1] = None  # hands off this link, whatever else was deleted in it
                    continue
                try:
                    cursors[0].gotoRange(at, False)
                except Exception:  # the first one, or another part of the document
                    text = at.getText()
                    cursors, whole, seen = (text.createTextCursorByRange(at), text.createTextCursorByRange(at)), None, None
                found = self._whole_link(at, text, *cursors, name == 'RedlineStart', marks)
                if not found:
                    continue
                whole, link, by_piece = found
                if by_piece:
                    whole = None
                    seen = paragraph_of(at)
                    for run in link_runs(seen):
                        self._collect(*run, joins)
                    break
                queued = kind == 'Delete'
                if queued:
                    joins.append((whole, link, [whole]) if not (marks and deletes_a_mark(change, name)) else None)
        ready, before = [], []
        for join in joins:
            if join and time.monotonic() > deadline:
                complete = False
                break
            if join:
                part, link, cursors = join
                pieces = links_in(part)
                if pieces:
                    before.append((pieces, link))
                    ready.append((cursors, link))
        if ready:
            self.before = before
            try:
                self._set(model, ready)
            except Exception:
                self.cut_again(model)
                raise
        self.cut = bool(ready) or not complete
        return dict(success=True, joined=sum(len(cursors) for cursors, _ in ready), complete=complete)

    def cut_again(self, model):
        self._own(model)
        # No edit gets in between. If one did: a piece that is no longer one link all over is left alone.
        before = [([cursor for cursor in pieces if not cursor.isCollapsed() and '\n' not in cursor.getString()
                    and link_over(cursor) == link], link) for pieces, link in self.before]
        if before:
            try:
                self._set(model, before)
            except Exception:
                self._set(model, before)
            self.before = []  # not reached if it failed twice: see join()
        return dict(success=True, cut=len(before))

    @staticmethod
    def _set(model, spans):
        undo, recording = model.getUndoManager(), model.getPropertyValue('RecordChanges')
        modified = model.isSetModifiedEnabled()
        if modified:
            model.disableSetModified()
        undo.lock()
        try:
            if recording:
                model.setPropertyValue('RecordChanges', False)
            for cursors, link in spans:
                for cursor in cursors:
                    for name, value in zip(LINK_PROPS, link):
                        if value:
                            cursor.setPropertyValue(name, value)
        finally:
            if recording:
                model.setPropertyValue('RecordChanges', True)
            undo.unlock()
            if modified:
                model.enableSetModified()


links = NativeLinks()
