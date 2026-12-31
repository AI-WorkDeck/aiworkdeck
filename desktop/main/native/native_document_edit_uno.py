# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Bounded text edits on the existing Writer model and its issued anchors.

The host supplies identity/permission, serializes with all native input, and
wraps edits in its existing undo lineage guard. A failure after starting an
edit is unknown: never replay it automatically. No transport/model is created.
The Myers plan is a direct adaptation of office_thread.js minimalEdits, wordEdits and lineEdits; a
range over several paragraphs and text with surrogate pairs use Writer's whole-range path.
"""
from contextlib import contextmanager
import os
import re
import unicodedata
import native_document_uno as document

ACTIONS = frozenset(('replace_at_position', 'replace_selection', 'insert_at_cursor',
                     'modify_paragraph', 'collapse_selection', 'apply_review_edit'))
MAX_DIFF_DISTANCE = 2000
MARKDOWN = re.compile(r'(\*\*[^*\n]+\*\*|\*[^*\n]+\*|`[^`\n]+`|\[[^\]\n]+\]\([^)\s]+\)|^\s*#{1,6}\s|^\s*>\s)', re.M)


def myers_edits(a, b, maximum):
    n, m = len(a), len(b)
    limit = min(n + m, maximum)
    offset = limit + 1
    values, snapshots = [0] * (2 * limit + 3), []
    distance = -1
    for d in range(limit + 1):
        for k in range(-d, d + 1, 2):
            if k == -d or (k != d and values[offset + k - 1] < values[offset + k + 1]):
                x = values[offset + k + 1]
            else:
                x = values[offset + k - 1] + 1
            y = x - k
            while x < n and y < m and a[x] == b[y]:
                x, y = x + 1, y + 1
            values[offset + k] = x
            if x >= n and y >= m:
                distance = d
                break
        snapshots.append(values[offset - d - 1:offset + d + 2])
        if distance >= 0:
            break
    if distance < 0:
        return None
    edits, current = [], None
    x, y = n, m
    for d in range(distance, 0, -1):
        previous, k = snapshots[d - 1], x - y
        previous_k = k + 1 if k == -d or (k != d and previous[d + k - 1] < previous[d + k + 1]) else k - 1
        previous_x = previous[d + previous_k]
        previous_y = previous_x - previous_k
        down = previous_k == k + 1
        if down:
            if current is not None and current['start'] == previous_x:
                current['insText'] = b[previous_y] + current['insText']
            else:
                if current is not None:
                    edits.append(current)
                current = dict(start=previous_x, delLen=0, insText=b[previous_y])
        elif current is not None and current['start'] == previous_x + 1:
            current['start'] = previous_x
            current['delLen'] += 1
        else:
            if current is not None:
                edits.append(current)
            current = dict(start=previous_x, delLen=1, insText='')
        x, y = previous_x, previous_y
    if current is not None:
        edits.append(current)
    return edits


def minimal_edits(old, new):
    prefix, suffix = 0, 0
    maximum = min(len(old), len(new))
    while prefix < maximum and old[prefix] == new[prefix]:
        prefix += 1
    while suffix < maximum - prefix and old[len(old) - 1 - suffix] == new[len(new) - 1 - suffix]:
        suffix += 1
    old_middle, new_middle = old[prefix:len(old) - suffix], new[prefix:len(new) - suffix]
    if not old_middle and not new_middle:
        return []
    edits = myers_edits(old_middle, new_middle, MAX_DIFF_DISTANCE) if old_middle and new_middle else None
    if edits is None:
        return numeric_token_edits(old, new, [dict(start=prefix, delLen=len(old_middle), insText=new_middle)])
    for item in edits:
        item['start'] += prefix
    index = 0
    while index + 1 < len(edits):
        right, left = edits[index], edits[index + 1]
        gap = right['start'] - left['start'] - left['delLen']
        if 0 <= gap <= 1:
            left['insText'] += old[left['start'] + left['delLen']:right['start']] + right['insText']
            left['delLen'] += gap + right['delLen']
            del edits[index]
        else:
            index += 1
    return numeric_token_edits(old, new, edits)


# Same rule as MINIMAL_EDITS_WORD in office_thread.js (dev-board#2866; the oracle test compares both): languages that
# put spaces between words change a word whole. Han, Hiragana, Katakana, Bopomofo, Thai, Lao, Khmer and Myanmar
# (Python's re has no script property, so their BMP ranges are listed) stay one character each.
NO_SPACES = re.compile(
    '['
    '\u02ea-\u02eb\u0e01-\u0e3a\u0e40-\u0e5b\u0e81-\u0e82\u0e84\u0e86-\u0e8a\u0e8c-\u0ea3\u0ea5'
    '\u0ea7-\u0ebd\u0ec0-\u0ec4\u0ec6\u0ec8-\u0ece\u0ed0-\u0ed9\u0edc-\u0edf\u1000-\u109f\u1780-\u17dd'
    '\u17e0-\u17e9\u17f0-\u17f9\u19e0-\u19ff\u2e80-\u2e99\u2e9b-\u2ef3\u2f00-\u2fd5\u3005\u3007'
    '\u3021-\u3029\u3038-\u303b\u3041-\u3096\u309d-\u309f\u30a1-\u30fa\u30fc-\u30ff\u3105-\u312f\u31a0-\u31bf'
    '\u31f0-\u31ff\u32d0-\u32fe\u3300-\u3357\u3400-\u4dbf\u4e00-\u9fff\ua9e0-\ua9fe\uaa60-\uaa7f\uf900-\ufa6d'
    '\ufa70-\ufad9\uff66-\uff6f\uff71-\uff9d'
    ']')
JS_SPACE = re.compile('[\t-\r \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]')
WORD = re.compile("d*w+(?:'w+)*")
UNIT = re.compile("d*w+(?:'w+)*|d+|[^s]")


def kinds(text):
    """One letter per character: w in a word, d digit, ' apostrophe, s space, x anything else."""
    def kind(char):
        if char in '0123456789':
            return 'd'
        if char in "'\u2019":
            return "'"
        if JS_SPACE.match(char):
            return 's'
        return 'w' if unicodedata.category(char)[0] in 'LM' and not NO_SPACES.match(char) else 'x'
    return ''.join(map(kind, text))


def word_units(text, codes):
    """The units of text as one code each, and where each begins."""
    units, at, index = [], [], 0
    for match in WORD.finditer(kinds(text)):
        units.extend(text[index:match.start()])
        units.append(text[match.start():match.end()])
        index = match.end()
    units.extend(text[index:])
    index = 0
    for unit in units:
        at.append(index)
        index += len(unit)
    at.append(index)
    return ''.join(chr(codes.setdefault(unit, len(codes))) for unit in units), at


def word_edits(old, new):
    codes = {}
    old_code, old_at = word_units(old, codes)
    new_code, _ = word_units(new, codes)
    if len(codes) > 0xFFFF:
        return [dict(start=0, delLen=len(old), insText=new)]
    prefix, suffix = 0, 0
    maximum = min(len(old_code), len(new_code))
    while prefix < maximum and old_code[prefix] == new_code[prefix]:
        prefix += 1
    while suffix < maximum - prefix and old_code[len(old_code) - 1 - suffix] == new_code[len(new_code) - 1 - suffix]:
        suffix += 1
    old_middle, new_middle = old_code[prefix:len(old_code) - suffix], new_code[prefix:len(new_code) - suffix]
    if not old_middle and not new_middle:
        return []
    edits = (old_middle and new_middle and myers_edits(old_middle, new_middle, MAX_DIFF_DISTANCE)) \
        or [dict(start=0, delLen=len(old_middle), insText=new_middle)]
    units = list(codes)
    for item in edits:
        first = prefix + item['start']
        item['start'] = old_at[first]
        item['delLen'] = old_at[first + item['delLen']] - item['start']
        item['insText'] = ''.join(units[ord(code)] for code in item['insText'])
    index = 0
    while index + 1 < len(edits):
        right, left = edits[index], edits[index + 1]
        gap = right['start'] - left['start'] - left['delLen']
        if 0 <= gap <= 1:
            left['insText'] += old[left['start'] + left['delLen']:right['start']] + right['insText']
            left['delLen'] += gap + right['delLen']
            del edits[index]
        else:
            index += 1
    return word_phrase_edits(old, numeric_token_edits(old, new, edits))


def word_phrase_edits(old, edits):
    """Same rule as wordPhraseEdits in office_thread.js: a rewritten phrase is one replacement."""
    def size(text):
        return len(UNIT.findall(kinds(text)))

    def removed(item):
        return old[item['start']:item['start'] + item['delLen']]

    def longer(item):
        return max(size(removed(item)), size(item['insText']))

    def words(item):
        return bool(WORD.search(kinds(removed(item) + item['insText'])))

    def apart(text):
        return any(char == '\ufffc' or unicodedata.category(char)[0] == 'C' or NO_SPACES.match(char) for char in text)

    index = 0
    while index + 1 < len(edits):
        right, left = edits[index], edits[index + 1]
        between = old[left['start'] + left['delLen']:right['start']]
        gap = size(between)
        if gap < 3 and gap < longer(left) and gap < longer(right) and words(left) and words(right) and not apart(between):
            left['delLen'] = right['start'] + right['delLen'] - left['start']
            left['insText'] += between + right['insText']
            del edits[index]
            index = max(index - 1, 0)
        else:
            index += 1
    # A space both texts have at the edge of a change is not part of it.
    for item in edits:
        if not words(item):
            continue
        while item['delLen'] and old[item['start']] == ' ' and item['insText'][:1] == ' ':
            item['start'] += 1
            item['delLen'] -= 1
            item['insText'] = item['insText'][1:]
        while item['delLen'] and old[item['start'] + item['delLen'] - 1] == ' ' and item['insText'][-1:] == ' ':
            item['delLen'] -= 1
            item['insText'] = item['insText'][:-1]
    return edits


# Same rules as REWRITTEN_FROM, REWRITTEN_KEPT and SENTENCE in office_thread.js, where the numbers are explained.
REWRITTEN_FROM, REWRITTEN_KEPT = 12, 0.2
SENTENCE = re.compile(r'[^%s](?:[^\n]*?(?:[。！？；!?;]|\.(?=[%s]|$(?!\n)))|[^\n]*)' % ((JS_SPACE.pattern[1:-1],) * 2))


def line_edits(old, new):
    """Same rule as lineEdits in office_thread.js (dev-board#3097): a sentence or title both texts have is in no edit."""
    x, y = list(SENTENCE.finditer(old)), list(SENTENCE.finditer(new))
    most = [[0] * (len(y) + 1)]
    for i, one in enumerate(x):
        row = [0]
        for j, other in enumerate(y):
            row.append(max(most[i][j + 1], row[j], most[i][j] + len(one[0]) if one[0] == other[0] else 0))
        most.append(row)
    out, i, j, end_old, end_new = [], len(x), len(y), len(old), len(new)

    def between(from_old, from_new):
        for item in changed_line_edits(old[from_old:end_old], new[from_new:end_new]):
            out.append(dict(item, start=from_old + item['start']))

    while i and j:
        if x[i - 1][0] == y[j - 1][0]:
            i, j = i - 1, j - 1
            between(x[i].end(), y[j].end())
            end_old, end_new = x[i].start(), y[j].start()
        elif most[i][j] == most[i - 1][j]:
            i -= 1
        else:
            j -= 1
    between(0, 0)
    return out


def changed_line_edits(old, new):
    """Same rule as changedLineEdits in office_thread.js: lines are paired first, what keeps next to nothing is replaced whole."""
    o, n = old.split('\n'), new.split('\n')

    def kept(line, edits, least):
        total, end = 0, len(line)
        for item in edits + [dict(start=0, delLen=0)]:
            gap = end - item['start'] - item['delLen']
            total += gap if gap >= least else 0
            end = item['start']
        return total

    def compare(a, b):
        edits, size = word_edits(a, b), min(len(a), len(b))
        rewritten = size >= REWRITTEN_FROM and kept(a, edits, 3) < size * REWRITTEN_KEPT
        return [dict(start=0, delLen=len(a), insText=b)] if rewritten else edits

    if len(o) == 1 and len(n) == 1:
        return compare(old, new)
    head, tail, most = 0, 0, min(len(o), len(n))
    while head < most and o[head] == n[head]:
        head += 1
    while tail < most - head and o[len(o) - 1 - tail] == n[len(n) - 1 - tail]:
        tail += 1
    rows, cols = len(o) - tail - head, len(n) - tail - head

    def alike(a, b):
        if a == b:
            return 1
        if not a or not b or rows * cols > 900:
            return 0
        share = kept(a, minimal_edits(a, b), 1) / max(len(a), len(b))
        return share if share > 0.3 else 0

    like = [[alike(o[head + i], n[head + j]) for j in range(cols)] for i in range(rows)]
    best = [[0] * (cols + 1) for _ in range(rows + 1)]
    for i in reversed(range(rows)):
        for j in reversed(range(cols)):
            best[i][j] = max(best[i + 1][j], best[i][j + 1], like[i][j] + best[i + 1][j + 1] if like[i][j] else 0)
    pairs = [(k, k) for k in range(head)]

    def between(from_old, to_old, from_new, to_new):  # in their order; with fewer new lines the first old ones are dropped
        count = min(to_old - from_old, to_new - from_new)
        pairs.extend((head + to_old - count + k, head + from_new + k) for k in range(count))

    i = j = from_old = from_new = 0
    while i < rows and j < cols:
        if like[i][j] and best[i][j] == like[i][j] + best[i + 1][j + 1]:
            between(from_old, i, from_new, j)
            pairs.append((head + i, head + j))
            i, j = i + 1, j + 1
            from_old, from_new = i, j
        elif best[i][j] == best[i + 1][j]:
            i += 1
        else:
            j += 1
    between(from_old, rows, from_new, cols)
    pairs.extend((len(o) - k, len(n) - k) for k in range(tail, 0, -1))
    # A line that is still there, only joined to another or taken out of one: compared as one text
    paired_old, paired_new = {a for a, _ in pairs}, {b for _, b in pairs}
    if (any(line and k not in paired_old and line in new for k, line in enumerate(o))
            or any(line and k not in paired_new and line in old for k, line in enumerate(n))):
        return word_edits(old, new)
    at = [0]
    for line in o:
        at.append(at[-1] + len(line) + 1)
    out = []

    def add(start, length, text):  # left to right; edits that touch are one
        if out and out[-1]['start'] + out[-1]['delLen'] == start:
            out[-1]['delLen'] += length
            out[-1]['insText'] += text
        else:
            out.append(dict(start=start, delLen=length, insText=text))

    done_old = done_new = 0
    for a, b in pairs:
        # lines dropped or added in front of a line that stays go with the break behind them
        if a > done_old:
            add(at[done_old], at[a] - at[done_old], '')
        if b > done_new:
            add(at[a], 0, '\n'.join(n[done_new:b]) + '\n')
        for item in reversed(compare(o[a], n[b])):
            add(at[a] + item['start'], item['delLen'], item['insText'])
        done_old, done_new = a + 1, b + 1
    # those behind the last line that stays go with the break before them
    if done_old < len(o):
        add(at[done_old] - 1, len(old) - at[done_old] + 1, '')
    if done_new < len(n):
        add(len(old), 0, '\n' + '\n'.join(n[done_new:]))
    return out[::-1]


# Q23: same rule as numericTokenEdits in office_thread.js (the oracle test compares
# both). An edit that touches a number grows over the unchanged digits, Chinese
# numerals, %/permille and separators between digits, so 70% -> 30% is redlined as
# delete 70% insert 30%, not delete 7 insert 3 (which reads as 730%).
NUMERAL = re.compile('[0-9０-９零〇一二三四五六七八九十百千万亿两壹贰叁肆伍陆柒捌玖拾佰仟萬億%％‰]')
DIGIT = re.compile('[0-9０-９]')


def numeric_char_at(text, index):
    if index < 0 or index >= len(text):
        return False
    char = text[index]
    if NUMERAL.match(char):
        return True
    # Group/decimal separators between digits, incl. the no-break and thin spaces of fr/de amounts.
    if char in '.,．，\u00a0\u202f\u2009':
        return index > 0 and index + 1 < len(text) and bool(DIGIT.match(text[index - 1])) and bool(DIGIT.match(text[index + 1]))
    return False


def numeric_token_edits(old, new, edits):
    if not edits:
        return edits
    segments, shift = [], 0
    for item in reversed(edits):
        new_start = item['start'] + shift
        segments.append([item['start'], item['start'] + item['delLen'], new_start, new_start + len(item['insText'])])
        shift += len(item['insText']) - item['delLen']
    touched = False
    for k, segment in enumerate(segments):
        numeric = any(numeric_char_at(old, i) for i in range(segment[0], segment[1])) \
            or any(numeric_char_at(new, i) for i in range(segment[2], segment[3]))
        if not numeric:
            continue
        left_limit = segments[k - 1][1] if k > 0 else 0
        right_limit = segments[k + 1][0] if k + 1 < len(segments) else len(old)
        while segment[0] > left_limit and numeric_char_at(old, segment[0] - 1):
            segment[0] -= 1
            segment[2] -= 1
            touched = True
        while segment[1] < right_limit and numeric_char_at(old, segment[1]):
            segment[1] += 1
            segment[3] += 1
            touched = True
    if not touched:
        return edits
    merged = []
    for segment in segments:
        if merged and segment[0] <= merged[-1][1]:
            merged[-1][1], merged[-1][3] = segment[1], segment[3]
        else:
            merged.append(segment)
    return [dict(start=a, delLen=b - a, insText=new[c:d]) for a, b, c, d in reversed(merged)]


def set_display(model, uno_mod, value, expected_show):
    enabled = model.isSetModifiedEnabled()
    if enabled:
        model.disableSetModified()
    try:
        uno_mod.invoke(model, 'setPropertyValue', ('RedlineDisplayType', uno_mod.Any('short', value)))
        if model.getPropertyValue('ShowChanges') is not expected_show:
            raise RuntimeError('Display write was not confirmed')
    finally:
        if enabled:
            model.enableSetModified()


@contextmanager
def final_view(model, uno_mod, agent):
    if not agent:
        yield
        return
    show = model.getPropertyValue('ShowChanges')
    if type(show) is not bool:
        raise RuntimeError('FINAL_TEXT_UNAVAILABLE')
    if not show:
        yield
        return
    display = model.getPropertyValue('RedlineDisplayType')
    try:
        set_display(model, uno_mod, 0, False)
        try:
            yield
        except Exception as error:
            raise RuntimeError(str(error)) from error
    finally:
        try:
            set_display(model, uno_mod, display, show)
        except Exception as error:
            raise RuntimeError('EDIT_OUTCOME_UNKNOWN: final view restoration failed: ' + str(error)) from error


def profile_access(context, uno_mod):
    provider = context.ServiceManager.createInstanceWithContext('com.sun.star.configuration.ConfigurationProvider', context)
    node = uno_mod.createUnoStruct('com.sun.star.beans.PropertyValue')
    node.Name, node.Value = 'nodepath', '/org.openoffice.UserProfile/Data'
    return provider.createInstanceWithArguments('com.sun.star.configuration.ConfigurationUpdateAccess', (node,))


def write_author(access, given, surname):
    access.replaceByName('givenname', given)
    access.replaceByName('sn', surname)
    access.commitChanges()
    if access.getByName('givenname') != given or access.getByName('sn') != surname:
        raise RuntimeError('Author write was not confirmed')


@contextmanager
def mutation(model, uno_mod, context, agent, title=None):
    # Display suppression may never span an actual edit or future saves would
    # miss the modified signal. Refuse an already suppressed model.
    if model.isSetModifiedEnabled() is not True:
        raise RuntimeError('EDIT_STATE_UNAVAILABLE: modified tracking is disabled')
    access = profile_access(context, uno_mod) if agent else None
    old_author = (access.getByName('givenname'), access.getByName('sn')) if access else None
    manager = model.getUndoManager()
    try:
        manager.enterUndoContext(title or ('AI 文本修改' if agent else '文本修改'))
    except Exception as error:
        raise RuntimeError('EDIT_OUTCOME_UNKNOWN: undo context could not be entered: ' + str(error)) from error
    try:
        if access:
            write_author(access, os.environ['AWD_AI_AUTHOR'], '')
        yield
    except Exception as error:
        raise RuntimeError('EDIT_OUTCOME_UNKNOWN: ' + str(error)) from error
    finally:
        try:
            try:
                if access:
                    write_author(access, *old_author)
            finally:
                manager.leaveUndoContext()
        except Exception as error:
            raise RuntimeError('EDIT_OUTCOME_UNKNOWN: author/undo restoration failed: ' + str(error)) from error


def live_range(range):
    cursor = range.getText().createTextCursorByRange(range.getStart())
    cursor.gotoRange(range.getEnd(), True)
    return cursor


def story_snapshot(range):
    text = range.getText()
    before = text.createTextCursorByRange(range.getStart())
    before.gotoStart(True)
    after = text.createTextCursorByRange(range.getEnd())
    after.gotoEnd(True)
    prefix, old, suffix = before.getString(), range.getString(), after.getString()
    if text.getString() != prefix + old + suffix:
        raise RuntimeError('UNSUPPORTED_TEXT_RANGE: story boundaries cannot be verified')
    return text, prefix, old, suffix


ECHO_MIN_CHARS = 6


def outside_anchor_echo(anchor_text, before, after, new_text):
    """与 LOWA worker 的 outsideAnchorEcho 同口径（eval 2026-11-11 g16/s01）：newText 里有至少
    6 个非空白字的片段在同段锚点前后原样出现、却不在锚点原文里 = 模型把锚点外的原文也写进来了，
    替换后这段文字会重复。返回该片段，否则 None。"""
    if len(''.join(new_text.split())) < ECHO_MIN_CHARS:
        return None
    # newText 自带换行（要写多段）时前后相邻段也比，否则只比同一段
    if re.search(r'[\r\n]', new_text):
        sides = [before, after]
    else:
        sides = [re.split(r'[\r\n]', before)[-1], re.split(r'[\r\n]', after)[0]]
    best = ''
    for side in sides:
        prev = [0] * (len(side) + 1)
        for i in range(1, len(new_text) + 1):
            cur = [0] * (len(side) + 1)
            for j in range(1, len(side) + 1):
                if new_text[i - 1] != side[j - 1]:
                    continue
                length = cur[j] = prev[j - 1] + 1
                if length <= len(best):
                    continue
                sub = new_text[i - length:i]
                if len(''.join(sub.split())) >= ECHO_MIN_CHARS and sub not in anchor_text:
                    best = sub
            prev = cur
    return best.strip() or None


def echo_edit_error(anchor_text, echo, paragraph=''):
    clip = lambda text: text[:30] + '…' if len(text) > 30 else text
    para = paragraph.strip()
    if para and len(para) <= 120 and '"' not in para:
        how = ('要改写或删除这一整段：先 doc_find_text(keyword="' + para + '") 取覆盖整段的 anchorId，'
               + '再一次替换（删除传 newText=""），不要逐句拆开删。')
    else:
        how = '要改写或删除整句/整段，先 doc_find_text 查完整原句/原段取得覆盖它的 anchorId，再替换（删除传 newText=""）。'
    return ('未执行编辑：newText 里的「' + clip(echo) + '」在锚点之外本来就有，锚点只覆盖「' + clip(anchor_text)
            + '」，照此替换这段文字会重复出现。newText 只写锚点文字本身的新版本；' + how)


def insert_text(cursor, text, soft=False):
    story = cursor.getText()
    for index, part in enumerate(text.split('\n')):
        if index:
            story.insertControlCharacter(cursor, 1 if soft else 0, False)  # ControlCharacter.LINE_BREAK, PARAGRAPH_BREAK
        if part:
            story.insertString(cursor, part, False)


def extend(cursor, count):
    """Select count characters of the text. goRight also counts a comment anchor, which has no text, and counts a
    field, which can have many characters, as one."""
    begin, length = cursor.getText().createTextCursorByRange(cursor.getStart()), 0
    while length < count and cursor.goRight(count - length, True):
        length = len(cursor.getString())
    if length != count:  # a field on the way: one step at a time
        cursor.gotoRange(begin, False)
        while len(cursor.getString()) < count and cursor.goRight(1, True):
            pass
        if len(cursor.getString()) != count:
            raise RuntimeError('Native edit offset was not reached')


def is_plain_piece(piece):
    """Same rule as isPlainPiece in office_thread.js: true only when the portions of the piece and one character on
    each side say it is part of ONE text portion with nothing else inside or touching it, and no edge of a link."""
    text, first, last, home = piece.getText(), piece.getStart(), piece.getEnd(), 0
    around, end = text.createTextCursorByRange(first), text.createTextCursorByRange(last)
    around.goLeft(1, False)
    end.goRight(1, False)
    around.gotoRange(end, True)
    paragraphs = around.createEnumeration()
    while paragraphs.hasMoreElements():
        portions = paragraphs.nextElement().createEnumeration()
        while portions.hasMoreElements():
            portion = portions.nextElement()
            kind = portion.getPropertyValue('TextPortionType')
            if kind == 'SoftPageBreak':
                continue
            begin, stop = portion.getStart(), portion.getEnd()
            # compareRegionStarts(a, b): 1 = a begins before b, 0 = same place, -1 = after
            left, right = text.compareRegionStarts(stop, first), text.compareRegionStarts(last, begin)
            if left > 0 or right > 0:
                continue
            if kind != 'Text':
                return False
            link = portion.getPropertyValue('HyperLinkURL')
            if left == 0 or right == 0:
                if link:
                    return False
                continue
            begins, ends = text.compareRegionStarts(begin, first), text.compareRegionStarts(last, stop)
            if begins < 0 or ends < 0 or (link and (begins == 0 or ends == 0)):
                return False
            home += 1
    return home == 1


def replacement_plan(old, new, place):
    """Whole words where the word is one plain piece of text, otherwise only the characters that differ."""
    plan = []
    for item in line_edits(old, new):
        small = minimal_edits(old[item['start']:item['start'] + item['delLen']], item['insText'])
        if item['delLen'] and not (len(small) == 1 and small[0]['delLen'] == item['delLen']):
            try:
                whole = is_plain_piece(place(item))
            except Exception:  # any doubt: the small change
                whole = False
            if not whole:
                plan.extend(dict(part, start=item['start'] + part['start']) for part in small)
                continue
        plan.append(item)
    return plan


# Same rules as CHAR_FORMAT and the functions behind it in office_thread.js (dev-board#3097): written text takes the format
# of the character before it, which is the title's where a bold title ends and the plain body begins.
CHAR_FORMAT = ('CharBackColor', 'CharCaseMap', 'CharColor', 'CharEscapement', 'CharEscapementHeight', 'CharFontName',
               'CharFontNameAsian', 'CharHeight', 'CharHeightAsian', 'CharHighlight', 'CharPosture', 'CharPostureAsian',
               'CharStrikeout', 'CharStyleName', 'CharUnderline', 'CharWeight', 'CharWeightAsian')


def char_format(range):
    """name -> (value, is it inherited)"""
    return {name: (range.getPropertyValue(name), range.getPropertyState(name).value == 'DEFAULT_VALUE') for name in CHAR_FORMAT}


def same_format(a, b):
    return all(a[name][0] == b[name][0] for name in CHAR_FORMAT)


def set_char_format(range, wanted):
    now = char_format(range)
    for name, (value, inherited) in wanted.items():
        if value != now[name][0]:
            try:
                if inherited:
                    range.setPropertyToDefault(name)
                else:
                    range.setPropertyValue(name, value)
            except Exception:  # Writer refuses this one: the others count, and the text is already written
                pass


def in_one_paragraph(range):
    """Is every line break in the range a soft one?"""
    paragraphs = range.getText().createTextCursorByRange(range).createEnumeration()
    paragraphs.nextElement()
    return not paragraphs.hasMoreElements()


def character_before(range):
    """The character in front of the range in its own paragraph and its format, which new text at the start would take."""
    cursor = range.getText().createTextCursorByRange(range.getStart())
    try:
        if cursor.goLeft(1, True) and cursor.getString() and in_one_paragraph(cursor):
            return cursor.getString(), char_format(cursor)
    except Exception:  # nothing readable in front: new text keeps the format Writer gives it
        return None
    return None


def format_parts(cursor):
    """The text of the cursor by format: [text, format]."""
    parts, portions = [], cursor.createEnumeration().nextElement().createEnumeration()
    while portions.hasMoreElements():
        portion = portions.nextElement()
        text = portion.getString()
        if portion.getPropertyValue('TextPortionType') not in ('Text', 'LineBreak') or not text:
            continue
        form = char_format(portion)
        if parts and same_format(parts[-1][1], form):
            parts[-1][0] += text
        else:
            parts.append([text, form])
    return parts


def split_by_format(texts, new):
    """How much of the new text belongs to each format of the struck one, as splitByFormat in office_thread.js."""
    out, begin, k = [0] * len(texts), 0, 0
    while k + 1 < len(texts):
        last = texts[k][-1]
        at = new.find(last, begin) if unicodedata.category(last)[0] == 'P' or JS_SPACE.match(last) else -1
        if at < 0:
            break
        out[k], begin, k = at + 1 - begin, at + 1, k + 1
    out[max(range(k, len(texts)), key=lambda index: len(texts[index]))] += len(new) - begin
    return out


def formats_of(old, item, cursor, place, outside):
    """The formats of the new text [length, format] where it must not simply go on in the format before it, and the struck
    text whose format must be written out [start, length, {name: value}]. None = nothing to do."""
    start, end = item['start'], item['start'] + item['delLen']
    read = lambda begin, count, what: what(place(dict(start=begin, delLen=count)))
    leading = outside if not start else None
    before = read(start - 1, 1, char_format) if start else leading and leading[1]
    if not item['delLen']:  # at the start of a line, or behind punctuation or a space: the text that follows leads
        char = old[start - 1] if start else leading and leading[0]
        if (not before or end == len(old) or old[end] == '\n'
                or not (unicodedata.category(char)[0] == 'P' or JS_SPACE.match(char))):
            return None
        behind = read(end, 1, char_format)
        return None if same_format(behind, before) else ([(len(item['insText']), behind)], [])
    parts = format_parts(cursor)
    if ''.join(text for text, _ in parts) != old[start:end]:
        return None
    if len(parts) < 2 and (not before or same_format(before, parts[0][1])):
        return None
    pins, at = [], start
    for text, form in parts:
        own = {name: value for name, (value, inherited) in form.items() if before and inherited and value != before[name][0]}
        if own:
            pins.append((at, len(text), own))
        at += len(text)
    lengths = split_by_format([text for text, _ in parts], item['insText'])
    return [(length, form) for length, (_, form) in zip(lengths, parts) if length], pins


def edit_plan(range, new):
    """Every change of an edit in words, right to left: [item, cursor, formats of the new text or None], and the struck text
    whose format has to be written out [cursor, {name: value}]. None: only the whole range can be replaced."""
    old = range.getString()
    if not old or any(char == '\r' or 0xD800 <= ord(char) <= 0xDFFF or ord(char) > 0xFFFF for char in old + new):
        return None
    if '\n' in old and not in_one_paragraph(range):
        return None
    text = range.getText()
    start = text.createTextCursorByRange(range.getStart())

    def place(item):
        cursor = text.createTextCursorByRange(start.getStart())
        extend(cursor, item['start'])
        cursor.gotoRange(cursor.getEnd(), False)
        if item['delLen']:
            probe = text.createTextCursorByRange(cursor)
            while probe.goRight(1, True) and not probe.getString():  # a comment anchor before the text stays out
                probe.gotoRange(probe.getEnd(), False)
                cursor.gotoRange(probe, False)
            extend(cursor, item['delLen'])
            if cursor.getString() != old[item['start']:item['start'] + item['delLen']]:
                raise RuntimeError('Native edit range is not the text to replace')
        return cursor

    outside = character_before(range)
    changes, pins = [], []
    for item in replacement_plan(old, new, place):
        cursor = place(item)
        try:
            formats, struck = formats_of(old, item, cursor, place, outside) or (None, [])
        except Exception:  # a format that cannot be read is left as Writer writes it, the text is not held up
            formats, struck = None, []
        changes.append((item, cursor, formats))
        pins.extend((place(dict(start=begin, delLen=count)), own) for begin, count, own in struck)
    return changes, pins


def pin_char_format(model, range, new):
    """Every AI command hides the struck text and shows it again (final_view); shown again behind a bold title, text that is
    plain only because nothing says otherwise turns bold, and rejecting the change leaves it so. Its own format is written
    out before it is struck. It looks the same, so that is not a change to track. Returns what was written, for unpin."""
    plan = edit_plan(range, new) if model.getPropertyValue('RecordChanges') is True and range.getString() != new else None
    written = []
    if not plan or not plan[1]:
        return written
    with untracked(model):
        for cursor, own in plan[1]:
            for name, value in own.items():
                try:
                    cursor.setPropertyValue(name, value)
                    written.append((cursor, name))
                except Exception:  # behind a character style or a link: "no character style" has no name to write
                    pass
    return written


def unpin_char_format(model, written):
    """The text was not written after all: what pin_char_format wrote was inherited before, and is again."""
    if written:
        with untracked(model):
            for cursor, name in written:
                cursor.setPropertyToDefault(name)


@contextmanager
def untracked(model):
    model.setPropertyValue('RecordChanges', False)
    try:
        yield
    finally:
        model.setPropertyValue('RecordChanges', True)
        if model.getPropertyValue('RecordChanges') is not True:
            raise RuntimeError('Tracking was not turned on again')


def apply_replacement(range, new, tracked):
    old = range.getString()
    if old == new:
        return
    # All places are found and all formats read before the first write; right to left, so the text left of a later piece
    # never moves
    plan = edit_plan(range, new) if tracked else None
    if plan:
        soft = '\n' in old  # a line added to a paragraph of several lines is one more of them
        for item, cursor, formats in plan[0]:
            if not formats and '\n' not in item['insText']:
                if item['delLen']:
                    cursor.setString(item['insText'])
                else:
                    cursor.getText().insertString(cursor, item['insText'], False)
                continue
            text = cursor.getText()
            at = text.createTextCursorByRange(cursor.getEnd())
            if item['delLen']:
                cursor.setString('')
            begin = text.createTextCursorByRange(at)
            inside = begin.goLeft(1, False)  # a cursor in front of the new text, which its insertion does not move
            insert_text(at, item['insText'], soft)
            if not formats:
                continue
            if inside:
                begin.goRight(1, False)
            else:
                begin.gotoStart(False)
            for length, form in formats:
                begin.gotoRange(begin.getEnd(), False)
                extend(begin, length)
                set_char_format(begin, form)
        return
    # Native range APIs handle surrogate pairs. Newlines must use paragraph
    # control characters; insertString alone would produce a single paragraph.
    if old:
        range.setString('')
    range.collapseToEnd()
    insert_text(range, new)


def table_cell(model, range):
    # Where an emptied paragraph sits in a table, as office_thread.js tableCellOf reports it (dev-board#3097).
    try:
        cell, table = range.getPropertyValue('Cell'), range.getPropertyValue('TextTable')
        if not cell or not table:
            return None
        name = cell.getPropertyValue('CellName')
        result = dict(tableIndex=list(model.getTextTables().getElementNames()).index(table.getName()), cell=name)
        plain = re.match(r'^[A-Za-z]+(\d+)$', name)
        if plain:
            result['row'] = int(plain.group(1))
        return result
    except Exception:
        # The edit is done and verified: a missing location must not turn it into a failure.
        return None


class NativeDocumentEdits:
    def __init__(self, document_commands):
        self.document = document_commands

    def anchor_range(self, model, epoch, name):
        if (not isinstance(name, str) or not name or self.document.model != model
                or self.document.identity != (model.getURL(), epoch)):
            raise ValueError('ANCHOR_CHANGED: find the text again')
        anchor = self.document.anchors.get(name)
        try:
            if anchor is None:
                raise ValueError('missing snapshot')
            range = anchor['bookmark'].getAnchor() if anchor['bookmark'] else anchor['range']
            if range.getString() != anchor['text']:
                raise ValueError('target text changed')
            return live_range(range)
        except Exception as error:
            raise ValueError('ANCHOR_CHANGED: find the text again') from error

    def execute(self, action, params, model, uno_mod, context, *, document_epoch, revision, read_only):
        if action not in ACTIONS:
            raise ValueError('UNSUPPORTED_NATIVE_DOCUMENT_EDIT')
        if (type(read_only) is not bool or type(document_epoch) is not int or document_epoch < 1
                or type(revision) is not int or revision < 0 or not isinstance(params, dict)):
            raise ValueError('Native document identity, revision and permission are required')
        if action != 'collapse_selection' and (read_only or model.isReadonly()):
            raise RuntimeError('READ_ONLY')
        if not model.getURL():
            raise ValueError('Native document URL is required')
        agent = bool(params.get('__agent'))
        if action == 'apply_review_edit':
            return self.review_edit(params, model, uno_mod, context, revision, agent)
        if action == 'collapse_selection':
            to = params.get('to', 'end')
            if to not in ('start', 'end'):
                raise ValueError('collapse_selection requires start or end')
            with final_view(model, uno_mod, agent):
                cursor = model.getCurrentController().getViewCursor()
                boundary = cursor.getStart() if to == 'start' else cursor.getEnd()
                expected = cursor.getText().createTextCursorByRange(boundary)
                (cursor.collapseToStart if to == 'start' else cursor.collapseToEnd)()
                story = cursor.getText()
                if (story.compareRegionStarts(cursor, expected) != 0
                        or story.compareRegionEnds(cursor, expected) != 0):
                    raise RuntimeError('Native cursor collapse was not verified')
                return dict(success=True, to=to)
        key = 'newText' if action in ('replace_at_position', 'modify_paragraph') else 'text'
        new = params.get(key)
        if not isinstance(new, str):
            raise ValueError(key + ' must be a string; empty means deletion')
        if '\x00' in new or any(0xD800 <= ord(char) <= 0xDFFF for char in new):
            raise ValueError('Invalid text encoding')
        if action == 'insert_at_cursor' and MARKDOWN.search(new):
            raise ValueError('UNSUPPORTED_NATIVE_MARKDOWN_INSERT')
        if 'replaceSelection' in params and type(params['replaceSelection']) is not bool:
            raise ValueError('replaceSelection must be a boolean')
        with final_view(model, uno_mod, agent):
            if action == 'replace_at_position':
                target = self.anchor_range(model, document_epoch, params.get('anchor'))
            elif action == 'modify_paragraph':
                index = params.get('index')
                available = document.paragraphs(model)
                if type(index) is not int or not 0 <= index < len(available):
                    raise ValueError('paragraph index out of range (zero based)')
                target = live_range(available[index])
            else:
                target = live_range(model.getCurrentController().getViewCursor())
                if action == 'insert_at_cursor' and not params.get('replaceSelection', False):
                    target.collapseToEnd()
            story, prefix, old, suffix = story_snapshot(target)
            if action == 'replace_at_position':
                echo = outside_anchor_echo(old, prefix[-200:], suffix[:200], new)
                if echo:
                    paragraph = (re.split(r'[\r\n]', prefix)[-1] + old + re.split(r'[\r\n]', suffix)[0]
                                 if not re.search(r'[\r\n]', old) else '')
                    raise ValueError(echo_edit_error(old, echo, paragraph))
            force_tracking = action in ('replace_at_position', 'modify_paragraph')
            recording = model.getPropertyValue('RecordChanges')
            if type(recording) is not bool:
                raise RuntimeError('TRACKING_STATE_UNAVAILABLE')
            if old == new and not (force_tracking and not recording):
                self.finish_selection(model, action, target)
                return self.result(model, action, params, target, new, False)
            # Human commands retain their actual current-view editing semantics.
            # Only verification uses final text: an all-markup string still
            # contains deleted runs after a successful tracked replacement.
            with final_view(model, uno_mod, True):
                _, final_prefix, _, final_suffix = story_snapshot(target)
                expected = final_prefix + new + final_suffix
            with mutation(model, uno_mod, context, agent):
                if force_tracking and not recording:
                    model.setPropertyValue('RecordChanges', True)
                    if model.getPropertyValue('RecordChanges') is not True:
                        raise RuntimeError('Tracking enablement was not confirmed')
                if story.getString() != prefix + old + suffix or target.getString() != old:
                    raise RuntimeError('Target changed before publication')
                # Match actual visible selection to the range, including cells.
                ctrl = model.getCurrentController()
                if ctrl.select(target) is False:
                    raise RuntimeError('Native selection failed')
                view = ctrl.getViewCursor()
                if (story.compareRegionStarts(view, target) != 0
                        or story.compareRegionEnds(view, target) != 0):
                    raise RuntimeError('Native selection was not verified')
                pinned = pin_char_format(model, target, new)
                try:
                    apply_replacement(target, new, force_tracking or recording)
                except Exception:
                    if story.getString() == prefix + old + suffix:
                        unpin_char_format(model, pinned)
                    raise
                with final_view(model, uno_mod, True):
                    if story.getString() != expected:
                        raise RuntimeError('Edited story does not match the expected text')
                # Keep the user cursor at the edited range; never report only
                # the intended string as evidence that the native edit worked.
                self.finish_selection(model, action, target)
                return self.result(model, action, params, target, new, old != new, force_tracking and not recording)

    @staticmethod
    def review_edit(params, model, uno_mod, context, revision, agent):
        unchanged = dict(changed=False, textChanged=False, trackingChanged=False)
        with final_view(model, uno_mod, True):
            checked = document.check_review_range(model, params, revision)
            if not checked['success']:
                return dict(checked, **unchanged)
            replacement = params.get('replacement')
            if (not isinstance(replacement, str) or document.utf16_length(replacement) > 15000
                    or any(char in '\r\n\x00' or 0xD800 <= ord(char) <= 0xDFFF for char in replacement)):
                return dict(document.review_unavailable('invalid-replacement'), **unchanged)
            target, paragraph = checked['range'], checked['paragraph']
            # Range validation excludes surrogates through end, so these offsets
            # are also Python/UNO character offsets. The trailing text stays exact.
            expected = params['expectedParagraph'][:params['start']] + replacement + params['expectedParagraph'][params['end']:]
            recording = model.getPropertyValue('RecordChanges')
            if type(recording) is not bool:
                raise RuntimeError('TRACKING_STATE_UNAVAILABLE')
            if replacement == params['quote'] and recording:
                return dict(success=True, revision=revision, **unchanged)
            manager, title = model.getUndoManager(), '采用审校建议'
            before = list(manager.getAllUndoActionTitles())
            try:
                with mutation(model, uno_mod, context, agent, title):
                    if not recording:
                        model.setPropertyValue('RecordChanges', True)
                        if model.getPropertyValue('RecordChanges') is not True:
                            raise RuntimeError('Tracking enablement was not confirmed')
                    # No partial replacement is published before both the current
                    # paragraph and the exact live quote have been checked again.
                    if paragraph.getString() != params['expectedParagraph'] or target.getString() != params['quote']:
                        raise RuntimeError('Review range changed before publication')
                    pin_char_format(model, target, replacement)
                    apply_replacement(target, replacement, True)
                    if paragraph.getString() != expected:
                        raise RuntimeError('Review edit verification failed')
            except Exception as error:
                try:
                    after = list(manager.getAllUndoActionTitles())
                    # Only this command's newly appended group may be undone.
                    if len(after) == len(before) + 1 and after[1:] == before and after[0] == title:
                        manager.undo()
                    if model.getPropertyValue('RecordChanges') is not recording:
                        model.setPropertyValue('RecordChanges', recording)
                    if (paragraph.getString() != params['expectedParagraph']
                            or model.getPropertyValue('RecordChanges') is not recording
                            or list(manager.getAllUndoActionTitles()) != before):
                        raise RuntimeError('Review rollback verification failed')
                except Exception as rollback_error:
                    raise RuntimeError('EDIT_OUTCOME_UNKNOWN: ' + str(rollback_error)) from error
                # A rollback can replace the redo branch. Do not leave the host's
                # retained inline-undo identities usable after a failed mutation.
                raise RuntimeError('EDIT_OUTCOME_UNKNOWN: review edit rolled back; ' + str(error)) from error
            text_changed = replacement != params['quote']
            return dict(success=True, revision=revision, changed=text_changed or not recording,
                        textChanged=text_changed, trackingChanged=not recording)

    @staticmethod
    def finish_selection(model, action, target):
        # Selection replacement and cursor insertion leave a caret, including
        # the minimal-diff and no-op paths. Otherwise the next key would replace
        # a still-selected tail of the just-edited text.
        if action in ('replace_selection', 'insert_at_cursor'):
            target.collapseToEnd()
        ctrl = model.getCurrentController()
        if ctrl.select(target) is False:
            raise RuntimeError('Post-edit selection failed')
        view, story = ctrl.getViewCursor(), target.getText()
        if story.compareRegionStarts(view, target) != 0 or story.compareRegionEnds(view, target) != 0:
            raise RuntimeError('Post-edit selection was not verified')

    @staticmethod
    def result(model, action, params, target, new, text_changed, tracking_changed=False):
        paragraph = document.paragraph_text(target)
        # These are internal, verified facts for the host undo guard. A state-only
        # tracking enablement may leave both stacks unchanged; it is not a text
        # edit and must not be mistaken for replacement of an inline undo entry.
        result = dict(success=True, changed=text_changed or tracking_changed,
                      textChanged=text_changed, trackingChanged=tracking_changed)
        if action == 'replace_at_position':
            result.update(anchor=params['anchor'], newText=new, paragraphAfterEdit=document.utf16_slice(paragraph, 200),
                          paragraphAfterEditLength=document.utf16_length(paragraph),
                          paragraphAfterEditTruncated=document.utf16_length(paragraph) > 200)
        elif action == 'modify_paragraph':
            result.update(index=params['index'], paragraphAfterEdit=document.utf16_slice(paragraph, 200))
        else:
            result.update(paragraphAfterEdit=paragraph, selectedText=target.getString())
            result['inserted' if action == 'insert_at_cursor' else 'text'] = new
        cell = table_cell(model, target) if not paragraph else None
        if cell:
            result['tableCell'] = cell
        return result
