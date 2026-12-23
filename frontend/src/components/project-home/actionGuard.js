// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览里防误触的唯一一处（dev-board#2641）。界面是立刻变的：按下「标为完成」，下一件就顶到同一个按钮上，
// 焦点去了「撤销」。于是连按两下、按住不放、鼠标双击，第二下会落在另一个会写数据的动作上。

/** 一次写动作结束后这么久之内，不接受下一次 */
export const DOUBLE_CLICK_MS = 600

/**
 * 写动作的闸：完成、撤销、行内勾选共用一个。进行中、以及刚结束的一小段时间内，begin() 返回 false。
 */
export function createActionGuard() {
  return {
    busy: false,
    until: 0,
    begin() {
      if (this.busy || Date.now() < this.until) return false
      this.busy = true
      return true
    },
    end() {
      this.busy = false
      this.until = Date.now() + DOUBLE_CLICK_MS
    },
  }
}

const isPress = (event) => event.key === 'Enter' || event.key === ' '

/** 拦下这一次按键：按钮不再变成点击，也传不到里面的组件 */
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
  if (isPress(event) && Date.now() - shownAt < DOUBLE_CLICK_MS && event.target.getAttribute('role') === 'option') dropKey(event)
}
