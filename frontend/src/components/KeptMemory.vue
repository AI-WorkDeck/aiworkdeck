<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- 「AI 记住的」（dev-board#2816 第四步）：一条一句，就地改、删、在本案与所有案件之间挪。较长的笔记在它后面，原样保留。 -->
<template>
  <SettingsSection v-if="notes || !here" :title="$t('chat.memoryTitle')">
    <template v-if="here" #actions>
      <component :is="'button'" type="button" class="kept-btn" @click="notes = false">{{ $t('shell.back') }}</component>
    </template>
    <MemoryBrowser inline :open="true" :project-id="projectId" :hide-kept="here" :scope="scope" />
  </SettingsSection>
  <template v-else>
    <SettingsSection :title="$t('chat.keptTitle')">
      <p v-if="failed" class="kept-empty" role="alert">
        {{ $t('chat.memoryLoadFailed') }}
        <component :is="'button'" type="button" class="kept-btn" @click="load">{{ $t('chat.memoryRetry') }}</component>
      </p>
      <p v-else-if="loaded && !lines.length" class="kept-empty">{{ $t('chat.keptEmpty') }}</p>
      <!-- 组名和句子排在同一层：挪到另一组时看得见它走过去 -->
      <TransitionGroup v-else ref="list" tag="div" name="kept" class="kept">
        <div v-for="row in rows" :key="row.key" :class="[row.group ? 'kept-group' : 'kept-line', { 'is-busy': row.busy, 'is-new': shown.includes(row.key) }]" :data-kept="row.group ? null : row.key"
          :role="row.group ? 'heading' : null" :aria-level="row.group ? 3 : null">
          <template v-if="row.group">{{ $t(row.group === HERE ? 'chat.keepHere' : 'chat.keepAll') }}</template>
          <p v-else-if="row.gone" class="kept-gone" role="status" :style="{ minHeight: row.tall + 'px' }">
            <span>{{ $t('chat.keptDeleted') }}</span>
            <component :is="'button'" type="button" class="kept-btn" :aria-label="named('chat.keepUndo', row)" @click="restore(row)">{{ $t('chat.keepUndo') }}</component>
            <span v-if="row.note" class="kept-note">{{ $t(row.note) }}</span>
          </p>
          <template v-else>
            <component :is="'textarea'" class="kept-text" rows="1" spellcheck="false" :value="row.draft"
              :maxlength="Math.max(300, row.text.length)" :readonly="!row.writable || !!row.busy" :aria-label="$t('chat.keptTitle')"
              @input="write(row, $event.target.value)" @blur="edit(row)"
              @keydown.enter.prevent="$event.isComposing || $event.target.blur()" @keydown.esc="cancel(row, $event)" />
            <div class="kept-foot">
              <span data-kept-date>{{ day(row.date) }}</span>
              <span v-if="row.writable" class="kept-acts">
                <component :is="'button'" v-if="matter" type="button" class="kept-btn" data-move :aria-label="named(row.space === HERE ? 'chat.keptMoveAll' : 'chat.keepOnlyHere', row)" @click="move(row)">{{ $t(row.space === HERE ? 'chat.keptMoveAll' : 'chat.keepOnlyHere') }}</component>
                <component :is="'button'" type="button" class="kept-btn" :aria-label="named('chat.memoryDelete', row)" @click="remove(row)">{{ $t('chat.memoryDelete') }}</component>
              </span>
            </div>
            <!-- 个人笔记里写进了本案的人和事：问一下，默认留在个人笔记；关掉、按 Esc、点别处都是留下 -->
            <div v-if="row.ask" class="kept-ask" role="alertdialog" :aria-label="$t('chat.keptMoveAsk')" data-kept-ask @keydown.esc.stop.prevent="stay(row, true)">
              <span class="kept-ask-text">{{ $t('chat.keptMoveAsk') }}</span>
              <component :is="'button'" type="button" class="kept-btn" data-stay @click="stay(row, true)">{{ $t('chat.keptStayPersonal') }}</component>
              <component :is="'button'" type="button" class="kept-btn" data-move-here @click="moveHere(row)">{{ $t('chat.keptMoveToProject') }}</component>
              <component :is="'button'" type="button" class="kept-btn kept-ask-close" data-ask-close :aria-label="$t('chat.keptStayPersonal')" @click="stay(row, true)">×</component>
            </div>
            <p v-if="row.note" class="kept-note" :class="{ 'is-error': row.again }" :role="row.again ? 'alert' : 'status'">
              {{ $t(row.note) }}
              <component :is="'button'" v-if="row.again" type="button" class="kept-btn" :aria-label="named('chat.memoryRetry', row)" @click="row.again()">{{ $t('chat.memoryRetry') }}</component>
            </p>
          </template>
        </div>
      </TransitionGroup>
    </SettingsSection>
    <component :is="'button'" type="button" class="kept-btn kept-notes" data-kept-notes @click="notes = true">{{ $t('chat.memoryTitle') }}</component>
  </template>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { changeKeptLine, getKeptLines } from '@/services/api.js'
import { t } from '@/i18n'
import { memoryToOpen } from '@/composables/memoryToOpen.js'
import { formatDay } from '@/utils/projectHomeFormat.js'
import MemoryBrowser from '@/components/MemoryBrowser.vue'
import SettingsSection from '@/components/settings/SettingsSection.vue'

const HERE = 'project'
const ALL = 'user'
const props = defineProps({
  projectId: { type: [String, Number], default: null },
  // 'project'：从「查看并清理」进来，直接到较长的笔记里的本项目记忆（dev-board#2801）
  scope: { type: String, default: '' },
})

const here = ref(true) // 网页版没有这一页，直接是笔记
const notes = ref(props.scope === 'project' && !memoryToOpen.value) // 「查看」指着某一句时，先给那一句
const loaded = ref(false)
const failed = ref(false)
const matter = ref(false)
const lines = ref([])
const shown = ref([])
const list = ref(null)
let turn = 0
let opened // 页面上的句子是哪个案件的：切案后、新案件载回来之前，还是前一个
let closed = false
let fading

const day = (date) => formatDay(date)
const rows = computed(() => [HERE, ALL].flatMap((group) => {
  const own = lines.value.filter((l) => l.space === group)
  return own.length ? [{ key: group, group }, ...own] : []
}))

const keyOf = (line) => `${line.space}/${line.path}` // 挪了组也不换，才看得见它走过去
const fresh = (project) => (line) => ({ ...line, matter: line.space === HERE ? project : null, writtenIn: project, key: keyOf(line), draft: line.text, busy: '', gone: false, note: '', again: null, held: false, lost: false, ask: false })
const named = (words, line) => `${t(words)} ${line.text}` // 读屏时听得出是哪一句

async function load() {
  const mine = ++turn
  const project = props.projectId
  failed.value = false
  try {
    const page = await getKeptLines(project)
    if (mine !== turn) return
    matter.value = page.matter
    const pending = lines.value.filter((l) => unfinished(l) && (l.space === ALL || l.matter === project)
      && !(l.gone && page.lines.some((n) => n.path === l.path && n.revision >= l.revision)))
    lines.value = pending.reduce(insert, page.lines.filter((n) => !pending.some((l) => l.path === n.path)).map(fresh(project)))
    opened = project
    loaded.value = true
    await show()
  } catch (e) {
    if (mine !== turn) return
    if (e?.status === 404) here.value = false
    else failed.value = true
  }
}

/** 等着撤销的、正在存的、写了还没存的：重新载入时留着。 */
const unfinished = (line) => line.gone || line.busy || line.draft !== line.text

/** 从「查看」来的：滚到刚记下的几条，亮一下。 */
async function show() {
  const wanted = memoryToOpen.value
  if (!wanted) return
  memoryToOpen.value = null
  shown.value = wanted.map(keyOf)
  await nextTick()
  element(rows.value.find((r) => shown.value.includes(r.key)))?.scrollIntoView({ block: 'center' })
  clearTimeout(fading)
  fading = setTimeout(() => { shown.value = [] }, 2400)
}

const element = (line) => line && [...(list.value?.$el.querySelectorAll('[data-kept]') || [])].find((el) => el.dataset.kept === line.key)
const target = (line, project, more) => ({ projectId: project || null, space: line.space, path: line.path, revision: line.revision, ...more })

/** 这一下是替哪个案件做的，点的时候就定下来：本案的句子跟它自己的案件，改字跟写字时的案件，其余跟页面上这一个。 */
const projectOf = (line, action) => (line.space === HERE ? line.matter : action === 'edit' ? line.writtenIn : opened)

/** 改完字马上点「删除」也算数：等前一个做完再做；前一个没成，就停在那里。 */
async function change(line, action, more, done, project = projectOf(line, action)) {
  if (line.waiting || line.busy === action) return
  if (line.busy) {
    line.waiting = true
    await line.work
    line.waiting = false
    if (line.again || line.space === HERE && line.matter !== project) return // 等的时候留在了另一个案件：不替那边做
  }
  line.busy = action
  line.note = ''
  line.again = null
  line.work = send(line, project, action, more, done)
  await line.work
}

async function send(line, project, action, more, done) {
  let elsewhere = false
  try {
    const answer = await changeKeptLine(action, target(line, project, more))
    elsewhere = project !== props.projectId || !lines.value.includes(line)
    await done(answer, project)
  } catch (e) {
    if (e?.status === 409) await reread(line, project, action)
    line.note = 'chat.keptFailed'
    if (!line.gone) line.again = () => change(line, action, more, done, project)
  } finally {
    line.busy = ''
  }
  if (elsewhere && !closed) load() // 做的时候切了案：这一页可能是做完之前读的
}

/** 别处改过：换成那边的版本，律师这边写的字留着，再点一次或再写几个字才盖过去；别处删了的，写了的字也留着。 */
async function reread(line, project, action) {
  try {
    const now = (await getKeptLines(project)).lines.find((l) => l.path === line.path)
    const written = line.draft !== line.text
    if (now) take(line, now, project, written ? { held: true } : { draft: now.text })
    else if (written && action === 'edit') Object.assign(line, { held: true, lost: true })
    else if (!line.gone) drop(line)
  } catch { /* 说了没有改成，可以再试 */ }
}

/** 换成新的版本；成了另一个案件的，就不在这一页上。 */
function take(line, now, project, more) {
  Object.assign(line, now, { matter: now.space === HERE ? project : null }, more)
  if (now.space === HERE && project !== opened) drop(line)
}

function drop(line) {
  lines.value = lines.value.filter((l) => l !== line)
}

const plain = (text) => text.replace(/\s+/g, ' ').trim()

function write(line, text) {
  line.draft = text.replace(/\n/g, ' ')
  line.writtenIn = opened
  line.held = false
}

function edit(line) {
  const text = plain(line.draft)
  if (!text || text === plain(line.text)) {
    if (line.lost) { drop(line); return }
    line.draft = line.text
    if (line.again) Object.assign(line, { note: '', again: null })
    return
  }
  if (line.held) return
  return change(line, 'edit', { text }, async (answer, project) => {
    place(line, answer.line, project)
    if (answer.here) line.note = 'chat.keptStays'
    if (answer.askMove && lines.value.includes(line)) {
      line.ask = true
      await refocus(line, '[data-stay]') // 默认是留下：回车就是留下；律师已经到别处写字了就不抢
    }
  })
}

/** 留在个人笔记：什么都不用做。 */
async function stay(line, back) {
  if (!line.ask) return
  line.ask = false
  if (back) await refocus(line, 'textarea')
}

/** 律师同意了才挪到本案。 */
function moveHere(line) {
  line.ask = false
  if (line.space === ALL) return move(line)
}

/** 点在提示外面也是留下。 */
function outside(event) {
  if (event.target?.closest?.('[data-kept-ask]')) return
  for (const line of lines.value) if (line.ask) stay(line, false)
}

function cancel(line, event) {
  if (event.isComposing) return
  event.stopPropagation()
  line.draft = line.text
  nextTick(() => event.target.blur())
}

function move(line) {
  return change(line, 'move', { to: line.space === HERE ? ALL : HERE }, async (answer, project) => {
    if (answer.here) { line.note = 'chat.keptStays'; return }
    if (answer.line.path !== line.path) { drop(line); return } // 那边已经有这一句
    place(line, answer.line, project)
    await refocus(line, '[data-move]')
  })
}

/** 换了组的，按日期插进那一组。 */
function place(line, now, project) {
  const moved = line.space !== now.space
  take(line, now, project, { draft: now.text })
  if (moved && lines.value.includes(line)) lines.value = insert(lines.value.filter((l) => l !== line), line)
}

function insert(rest, line) {
  const at = rest.findIndex((l) => l.space === line.space && l.date < line.date)
  return at < 0 ? [...rest, line] : [...rest.slice(0, at), line, ...rest.slice(at)]
}

/** 光标跟着这一条走；律师已经到别处去写字了就不抢。 */
async function refocus(line, selector) {
  await nextTick()
  if (!lines.value.includes(line)) return
  const at = document.activeElement
  if (!at || at === document.body || element(line)?.contains(at)) element(line)?.querySelector(selector)?.focus({ preventScroll: true })
}

function remove(line) {
  return change(line, 'delete', {}, async (answer) => {
    line.revision = answer.revision
    line.tall = (element(line)?.clientHeight || 14) - 14 // 行高不变，不然下一条的「删除」正好移到鼠标下面
    line.gone = true
    await refocus(line, '.kept-btn')
  })
}

function restore(line) {
  return change(line, 'restore', { date: line.date }, async (now, project) => {
    line.gone = false
    place(line, now, project)
    await refocus(line, 'textarea')
  })
}

watch(() => props.projectId, load)
watch(() => props.scope, (scope) => { if (scope === 'project') notes.value = true })
watch(memoryToOpen, (wanted) => { if (wanted) { notes.value = false; load() } })
onMounted(() => { document.addEventListener('pointerdown', outside, true); load() })
onBeforeUnmount(() => { closed = true; turn += 1; clearTimeout(fading); document.removeEventListener('pointerdown', outside, true) })
</script>

<style scoped>
/* uni 会把样式里的 button 改名，原生按钮只能按类名写 */
.kept { position: relative; z-index: 0; color: var(--awd-text); font-size: 13px; line-height: 1.6; }
.kept-empty { margin: 0; color: var(--awd-text-2); font-size: 13px; line-height: 1.6; }
.kept-group { padding: 18px 0 2px; color: var(--awd-text-2); font-size: 12px; }
.kept-group:first-child { padding-top: 0; }
.kept-line { position: relative; padding: 7px 0; }
.is-new::before { content: ''; position: absolute; inset: 0 -8px; z-index: -1; background: var(--awd-accent-soft); animation: kept-shown 2.4s ease-in both; }
.kept-text {
  display: block;
  width: 100%;
  box-sizing: border-box;
  margin: 0;
  padding: 0 0 1px;
  border: 0;
  border-bottom: 1px solid transparent;
  border-radius: 0;
  outline: none;
  resize: none;
  field-sizing: content;
  overflow: hidden;
  background: transparent;
  color: inherit;
  font: inherit;
  line-height: inherit;
}
.kept-text:hover:not(:read-only) { border-bottom-color: var(--awd-border); }
.kept-text:focus:not(:read-only) { border-bottom-color: var(--awd-accent); }
@keyframes kept-shown { 60% { opacity: 1; } 100% { opacity: 0; } }
.kept-foot .kept-btn, .kept-note .kept-btn { font-size: 12px; }
.kept-foot { display: flex; flex-wrap: wrap; align-items: center; gap: 2px 14px; min-height: 20px; color: var(--awd-text-2); font-size: 12px; }
.kept-acts { display: inline-flex; flex-wrap: wrap; gap: 2px 14px; transition: opacity 0.12s ease; }
@media (hover: hover) {
  .kept-line:not(:hover, :focus-within) .kept-acts { opacity: 0; }
}
.kept-gone { display: flex; flex-wrap: wrap; align-items: center; align-content: center; gap: 2px 14px; margin: 0; color: var(--awd-text-2); }
.kept-ask { display: flex; flex-wrap: wrap; align-items: center; gap: 2px 14px; margin: 4px 0 0; padding: 6px 8px; border-radius: 6px; background: var(--awd-accent-soft); font-size: 12px; }
.kept-ask .kept-btn { font-size: 12px; }
.kept-ask-text { flex: 1 1 100%; color: var(--awd-text); }
.kept-ask-close { margin-inline-start: auto; color: var(--awd-text-2); }
.kept-note { margin: 2px 0 0; color: var(--awd-text-2); font-size: 12px; }
.kept-note.is-error { color: var(--awd-danger-text); }
.kept-btn {
  appearance: none;
  -webkit-appearance: none;
  margin: 0;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--awd-accent-text);
  font: inherit;
  font-size: 13px;
  line-height: 1.6;
  cursor: pointer;
}
.kept-btn:hover { text-decoration: underline; }
.is-busy .kept-btn { cursor: default; opacity: 0.55; }
.kept-btn:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 2px; border-radius: 2px; }
.kept-notes { margin-inline-start: 14px; color: var(--awd-text-2); font-size: 12px; }
.kept-move { transition: transform 0.26s cubic-bezier(0.2, 0, 0, 1); }
.kept-enter-active { transition: opacity 0.18s ease; }
.kept-enter-from { opacity: 0; }
@media (prefers-reduced-motion: reduce) {
  .kept-move, .kept-enter-active { transition: none; }
  .is-new::before { animation: none; }
}
</style>
