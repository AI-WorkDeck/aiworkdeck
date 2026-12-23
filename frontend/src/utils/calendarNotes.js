// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 回答里日期旁的日历注（dev-board#2588）是后端 WeekdayCheck 加给人看的，不进文书、不进笔记、不进剪贴板。
// 形状与 WeekdayCheck.NOTE 逐字一致：tests/chat/calendar-notes.test.mjs 直接读 Java 源码比对。
const NOTE = /（(?:按日[历曆]，\d{4}年\d{1,2}月\d{1,2}日是|若指\d{4}年，[这這]一天是)[周週][一二三四五六日]）| \((?:calendar: [A-Z][a-z]+day, [A-Z][a-z]+ \d{1,2}, \d{4}|if this means \d{4}, that day is a [A-Z][a-z]+day)\)/g

export const withoutCalendarNotes = (text) => String(text == null ? '' : text).replace(NOTE, '')
