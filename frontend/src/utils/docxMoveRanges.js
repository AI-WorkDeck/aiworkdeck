// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

const TAG = /<mc:Fallback>[^]*?<\/mc:Fallback>|<(\/?)w:(moveFrom|moveTo|txbxContent)(?:\s(?:[^>]*[^/>])?)?>|<w:move(From|To)Range(Start|End)\s[^>]*\/>|<w:(?:t|delText)(?:\s[^>]*[^/>])?>([^<]+)</g
const FIRST_ID = 994000000
const attr = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
/** The words as they compare: a file and the engine may write signs differently, and the engine gets marks of our own. */
const plain = words => words.replace(/&#(x?)([0-9a-f]+);/gi, (all, hex, code) => String.fromCodePoint(parseInt(code, hex ? 16 : 10)))
  .replace(/&\w+;|[&\s"'<>\u200b\u2060-\u2064]/g, '')

/** The moved text of a part (`changes`, each with words) and the ranges that say where a move starts and ends. */
function movesOf(xml) {
  const open = [], changes = [], ranges = [], byId = new Map()
  for (const m of xml.matchAll(TAG)) {
    const [tag, close, name, side, edge, words] = m, end = m.index + tag.length
    if (words) { if (open.at(-1)?.side) { open.at(-1).words += plain(words); open.at(-1).spots.push(m.index) } }
    else if (close) { const change = open.pop(); if (change?.words) changes.push({ ...change, end }) }
    else if (name) open.push({ side: name.startsWith('move') && name.slice(4), at: m.index, author: attr(tag, 'w:author')?.replace(/\u2062/g, ''), words: '', spots: [] })
    else if (edge === 'Start') {
      const range = { side, tag, name: attr(tag, 'w:name'), start: [m.index, end] }
      byId.set(side + attr(tag, 'w:id'), range)
    } else if (edge) {
      const range = byId.get(side + attr(tag, 'w:id'))
      if (range && !range.stop) ranges.push(Object.assign(range, { stop: [m.index, end] }))
    }
  }
  changes.sort((a, b) => a.at - b.at)
  const covers = (range, change) => range.side === change.side && change.spots.some(at => at > range.start[0] && at < range.stop[0])
  return { changes, ranges, covers }
}

const wordsOf = changes => changes.map(change => change.words).join('')

/** Notes the moves of a file before it is opened, in the order of the places they went to. */
export function noteMoves(xml, moves) {
  if (typeof xml !== 'string' || !xml.includes('<w:moveToRangeStart')) return
  const { changes, ranges, covers } = movesOf(xml)
  for (const To of ranges.filter(r => r.side === 'To').sort((a, b) => a.start[0] - b.start[0])) {
    const From = ranges.find(r => r.side === 'From' && r.name === To.name), move = { name: To.name }
    for (const range of From ? [From, To] : []) {
      const inside = changes.filter(change => covers(range, change))
      if (inside.length) move[range.side] = { author: inside[0].author, words: wordsOf(inside), by: [...range.tag.matchAll(/ w:(?:author|date)="[^"]*"/g)].join('') }
    }
    if (move.From && move.To) moves.push(move)
  }
  for (const change of changes) if (!ranges.some(range => covers(range, change))) moves.push({ [change.side]: { author: change.author, words: change.words } })
}

/** Where `part` ends in `whole` from `at` on, also with words taken out of its middle; -1 when it is not in there. */
function endOf(part, whole, at = 0) {
  const start = whole.indexOf(part, at)
  if (start >= 0) return start + part.length
  for (const letter of part) {
    const next = whole.indexOf(letter, at)
    if (next < 0) return -1
    at = next + letter.length
  }
  return at
}

/** The one stretch of `changes` that holds the words of this end of a move, or what is left of them: [first, last]. */
function placeOf({ author, words: wanted }, changes) {
  const parts = []
  let longest = 0
  for (let first = 0; first < changes.length; first++) {
    let words = '', from = 0, size = 0, last = first - 1
    for (let i = first; i < changes.length && !changes[i].taken && changes[i].author === author; i++) {
      words += changes[i].words
      if (words === wanted) return [first, i]
      if (from >= 0) from = endOf(changes[i].words, wanted, from)
      if (from >= 0) { size += changes[i].words.length; last = i }
      if (words.length > wanted.length) break
    }
    if (size && size >= longest) { if (size > longest) parts.length = 0; longest = size; parts.push([first, last]) }
  }
  return parts.length === 1 ? parts[0] : undefined
}

/** Of a move over several paragraphs or cells the engine writes a start without an end and then a whole range by the same name: one range again, from the first start on. */
function joinStarts(xml) {
  const edits = []
  for (const side of ['From', 'To']) {
    const ends = new Set([...xml.matchAll(new RegExp(`<w:move${side}RangeEnd\\s[^>]*>`, 'g'))].map(([tag]) => attr(tag, 'w:id')))
    const first = new Map()
    for (const m of xml.matchAll(new RegExp(`<w:move${side}RangeStart\\s[^>]*>`, 'g'))) {
      const name = attr(m[0], 'w:name'), id = attr(m[0], 'w:id'), start = first.get(name)
      if (!ends.has(id)) { if (!start) first.set(name, m) }
      else if (start) {
        edits.push([start.index, start[0], start[0].replace(/(\sw:id=")[^"]*/, (all, head) => head + id)], [m.index, m[0], ''])
        first.delete(name)
      }
    }
  }
  let out = '', done = 0
  for (const [at, tag, text] of edits.sort((a, b) => a[0] - b[0])) { out += xml.slice(done, at) + text; done = at + tag.length }
  return out + xml.slice(done)
}

/**
 * Word shows a move by the two ranges that say where it starts and where it goes, under one name. Of text that was deleted
 * again where it went, the engine writes the first one only, or after a switch of the view of changes neither; of text
 * deleted there in part it writes a second pair that leaves that part out. Word then shows no move, and rejecting all
 * changes loses text. Here every move of the file gets its one pair back. `lost` is called when a place cannot be told.
 */
export function pairMoves(xml, moves, lost = () => {}) {
  if (!xml.includes('<w:moveFrom')) return xml
  xml = joinStarts(xml)
  const { changes, ranges, covers } = movesOf(xml), edits = []
  const inside = range => changes.filter(change => covers(range, change))
  const at = { From: changes.filter(c => c.side === 'From'), To: changes.filter(c => c.side === 'To') }
  const find = (side, test) => ranges.find(range => range.side === side && !range.used && test(range.name || ''))
  const other = range => ranges.find(r => r.side !== range.side && r.name === range.name)
  const drop = range => edits.push([...range.start, ''], [...range.stop, ''])
  // Opened again, a file has the names the engine gave it: of two ranges by one name, the one around the other stays.
  for (const range of [...ranges]) {
    if (!moves.some(({ name }) => name === range.name) || !ranges.some(r => r !== range && r.side === range.side && r.name === range.name && inside(range).every(change => covers(r, change)))) continue
    ranges.splice(ranges.indexOf(range), 1)
    drop(range)
  }
  for (const change of changes) change.taken = ranges.some(range => covers(range, change))
  for (const move of moves.filter(move => !move.name)) {
    const [side] = Object.keys(move), change = at[side].find(c => !c.taken && c.words === move[side].words && c.author === move[side].author)
    if (change) change.taken = true
  }
  const open = []
  for (const move of moves.filter(move => move.name)) {
    const own = side => find(side, name => name === move.name) || find(side, name => name.startsWith(move.name + '_'))
    const From = own('From'), To = own('To')
    if (From) From.used = true
    if (To) To.used = true
    if (From && To) continue
    // The pair the engine wrote for this move under a name of its own.
    const pair = ranges.find(range => range.side === 'From' && !range.used && other(range) && !moves.some(({ name }) => name === range.name) &&
      (From ? inside(From).every(change => covers(range, change)) : wordsOf(inside(range)) === move.From.words || wordsOf(inside(other(range))) === move.To.words))
    if (!pair) { open.push({ move, From, To }); continue }
    const mate = other(pair), kept = From || To
    pair.used = mate.used = true
    // The wider one of each end stays, under the name the move has in the file.
    for (const [mine, theirs] of kept ? [[From, pair], [To, mate]] : []) {
      const wider = mine && inside(theirs).every(change => covers(mine, change))
      if (mine) drop(wider ? theirs : mine)
      if (!wider) edits.push([...theirs.start, theirs.tag.replace(/ w:name="[^"]*"/, () => ` w:name="${kept.name}"`)])
    }
  }
  // Whole ones first, so that what is left of one is not looked for in another.
  let id = FIRST_ID
  for (const whole of [true, false]) for (const entry of open) {
    const { move } = entry, missing = ['From', 'To'].filter(side => !entry[side])
    const places = missing.map(side => placeOf(move[side], at[side]))
    if (entry.done || places.some((place, i) => !place || whole && wordsOf(at[missing[i]].slice(place[0], place[1] + 1)) !== move[missing[i]].words)) continue
    entry.done = true
    const name = (entry.From || entry.To || move).name
    missing.forEach((side, i) => {
      const held = at[side].slice(places[i][0], places[i][1] + 1)
      edits.push([held[0].at, held[0].at, `<w:move${side}RangeStart w:id="${++id}"${move[side].by} w:name="${name}"/>`], [held.at(-1).end, held.at(-1).end, `<w:move${side}RangeEnd w:id="${id}"/>`])
      for (const change of held) change.taken = true
    })
  }
  const left = (side, { author, words }, near) => at[side].some(c => !c.taken && c.author === author && (!near || endOf(c.words, words) >= 0 || c.words.includes(words)))
  if (open.some(({ move, From, To, done }) => !done && move.held !== false && (From || To ? left(From ? 'To' : 'From', From ? move.To : move.From) : left('From', move.From, true) && left('To', move.To, true)))) lost()
  let out = '', done = 0
  for (const [from, to, text] of edits.sort((a, b) => a[0] - b[0] || a[1] - b[1])) { out += xml.slice(done, from) + text; done = to }
  return out + xml.slice(done)
}
