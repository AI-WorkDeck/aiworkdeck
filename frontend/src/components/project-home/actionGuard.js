// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览里防误触的唯一一处（dev-board#2641）。界面是立刻变的：按下「标为完成」，下一件就顶到同一个按钮上，
// 焦点去了「撤销」。于是连按两下、按住不放、鼠标双击，第二下会落在另一个会写数据的动作上。
// 两条原则：程序移动焦点时不落在会写数据的按钮上（唯一例外：键盘完成后移到「撤销」）；
// 按钮底下换了东西（列表展开、弹窗开合、撤销条出没、主角换人、换项目）就冷却一小段时间。

/** 一次写动作结束后这么久之内，不接受下一次 */
export const DOUBLE_CLICK_MS = 600

/**
 * 键盘比鼠标更容易误触：焦点是程序移过去的，手还停在回车上。连按的第二下可能隔到一秒，
 * 所以刚接过焦点的「撤销」、刚弹出来的确认，键盘要等这么久才算（鼠标仍是 DOUBLE_CLICK_MS）
 */
export const CONFIRM_MS = 1200

/**
 * 写动作的闸：完成、撤销、行内勾选共用一个。进行中、以及刚结束的一小段时间内，begin() 返回 false。
 */
export function createActionGuard() {
  return {
    busy: false,
    until: 0,
    /** 在这之前，键盘触发的「撤销」不算 */
    keyUndoAt: 0,
    begin() {
      if (this.busy || this.cooling()) return false
      this.busy = true
      return true
    },
    end() {
      this.busy = false
      this.cool()
      this.keyUndoAt = Date.now() + CONFIRM_MS
    },
    /** 按钮底下换了东西：这一小段时间内的点击多半是冲着原来那样东西去的 */
    cool() {
      this.until = Date.now() + DOUBLE_CLICK_MS
    },
    cooling() {
      return Date.now() < this.until
    },
  }
}

const isPress = (event) => event.key === 'Enter' || event.key === ' '

/** 页面上任何地方最近一次点击。主列可能就是被这一下带出来的（关掉最后一个标签、从切换器换项目） */
let lastClickAt = 0
if (typeof window !== 'undefined') window.addEventListener('click', () => { lastClickAt = Date.now() }, true)
export const clickedJustNow = () => Date.now() - lastClickAt < DOUBLE_CLICK_MS

/**
 * 点在盖着这块面板的东西上（新建文档菜单、资源管理器的右键菜单、下拉的遮罩、对话框）：第一下就把它关掉了，
 * 双击的第二下会落到底下的按钮上。遮罩没有统一的角色，按位置认：落点在面板范围里，点中的却不是面板里的东西。
 */
export function pressedOnCover(event, el) {
  if (event.type === 'keydown' && !isPress(event)) return false
  if (el.contains(event.target)) return false
  if (event.target.closest && event.target.closest('[role=menu], [role=dialog], [role=alertdialog]')) return true
  if (event.type === 'keydown') return false
  const box = el.getBoundingClientRect()
  return event.clientX >= box.left && event.clientX < box.right && event.clientY >= box.top && event.clientY < box.bottom
}

/** 拦下这一次按键或点击：按钮不再变成点击，也传不到里面的组件 */
export function dropKey(event) {
  event.preventDefault()
  event.stopPropagation()
}

/**
 * 按住回车 / 空格不放，系统会连发 keydown。挂在面板根上的捕获段，重复的一律不算，面板里所有按钮与行都在内。
 * 在输入框里连打空格、Shift+回车换行照常。
 */
export function dropHeldKey(event) {
  if (!event.repeat || !isPress(event)) return
  if (['INPUT', 'TEXTAREA'].includes(event.target.tagName) && (event.key === ' ' || event.shiftKey)) return
  dropKey(event)
}

/** 选项刚展开的一小段时间内，回车 / 空格不当成选中：连按两下会替律师选中第一项 */
export function dropEarlyPick(event, shownAt) {
  if (isPress(event) && Date.now() - shownAt < CONFIRM_MS && event.target.getAttribute('role') === 'option') dropKey(event)
}

/**
 * 回车打开了一样东西，而那样东西一打开就把焦点放在「再按一下回车就会写」的地方（任务弹窗的标题框、
 * 新建文档菜单的第一项）。打开后的 CONFIRM_MS 内、那次按键还没松开之前，回车一律不放进去；
 * untilTouched：之后也要他在里面动过手（按过别的键、点过、打过字）才放，什么都没改就不会整张表单存一遍。
 * within：只管落在这个选择器里的按键。返回摘除函数。要在对方自己的 window 捕获监听之前挂上，并连它一起挡住。
 */
export function shieldEnter({ untilTouched = false, within = '' } = {}) {
  const until = Date.now() + CONFIRM_MS
  let released = false, touched = !untilTouched
  const onKeydown = (event) => {
    if (!isPress(event) || (event.key === ' ' && untilTouched)) {
      touched = true
      return
    }
    if (within && !event.target.closest(within)) return
    if (touched && Date.now() >= until && (released || !event.repeat)) return
    event.preventDefault()
    event.stopImmediatePropagation()
  }
  const onKeyup = (event) => { if (event.key === 'Enter') released = true }
  const onTouch = () => { touched = true }
  const listeners = [['keydown', onKeydown], ['keyup', onKeyup], ['pointerdown', onTouch], ['input', onTouch]]
  for (const [name, fn] of listeners) window.addEventListener(name, fn, true)
  return () => { for (const [name, fn] of listeners) window.removeEventListener(name, fn, true) }
}
