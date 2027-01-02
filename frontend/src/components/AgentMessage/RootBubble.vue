<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <div class="root-bubble-wrapper">

    <div class="active-bubble-wrapper">
        <div ref="bubbleRoot" class="root-bubble-container">
          <!-- 每一条都留在原位，收成一行时各自收起：不换容器，里面点开过的明细还在 -->
          <div v-for="(entry, index) in timeline" :key="entry.key" class="turn-row">
            <AwdFold :open="!!workAt(index)">
              <div class="turn-entry">
                <component :is="'button'" v-if="workAt(index)" type="button" class="turn-work" :class="{ 'has-error': workHasError(workAt(index)) }"
                  :aria-expanded="isWorkOpen(workAt(index))" @click="toggleWork(workAt(index))">
                  <span>{{ workLabel(workAt(index)) }}</span>
                  <span class="activity-chevron" :class="{ open: isWorkOpen(workAt(index)) }" aria-hidden="true">›</span>
                </component>
              </div>
            </AwdFold>
            <AwdFold :open="isShown(index)">
              <div class="turn-entry">
                <ThinkingCard
                  v-if="entry.type === 'thinking'"
                  :status="isActive(entry, index) ? 'thinking' : 'done'"
                  :duration="entry.data.duration || 0"
                  :content="entry.data.content"
                  :start-time="entry.data.startTime || 0"
                  :received-delta="!!entry.data.receivedDelta"
                  :provider-retried="!!entry.data.providerRetried"
                  :stoppable="!!(isLatest && bubble.isStreaming)"
                  variant="ghost"
                  :quiet="!!quietThinking"
                  @stop="$emit('stop-generation')"
                  @reading-interaction="emit('reading-interaction')"
                />
                <div v-else-if="entry.type === 'title'" class="stream-title">{{ bubble.title }}</div>
                <section v-else-if="entry.type === 'execution' || entry.type === 'plan'" class="activity-entry" :class="{ 'activity-entry--plan': entry.type === 'plan' }">
                  <button v-if="!isSpread(index)" type="button" class="activity-summary" :class="{ 'is-working': isActive(entry, index), 'has-error': hasError(entry) }"
                    :aria-expanded="isExpanded(entry, index)" @click="toggleEntry(entry, index)">
                    <span>{{ activityLabel(entry, index) }}</span>
                    <span class="activity-chevron" :class="{ open: isExpanded(entry, index) }" aria-hidden="true">›</span>
                  </button>
                  <AwdFold :open="isSpread(index) || isExpanded(entry, index)">
                    <div class="activity-details">
                      <TodoProgressCard v-if="entry.type === 'plan'" :todos="entry.data" :live="bubble.isStreaming" />
                      <ProcessCard v-else v-for="(proc, pi) in entry.procs" :key="pi" :process="proc" @reading-interaction="emit('reading-interaction')" />
                    </div>
                  </AwdFold>
                </section>
                <template v-else-if="entry.type === 'artifact'">
                   <div
                     class="artifact-wrapper"
                     :data-chat-attention="isApprovalPending(entry.data) ? '' : null"
                     :class="{ 'artifact-wrapper--approval': isApprovalPending(entry.data) }"
                   >
                      <div v-if="isApprovalPending(entry.data)" class="approval-flag">
                         <span class="approval-flag-dot"></span>
                         <span class="approval-flag-text">{{ $t('chat.approvalNeededFlag') }}</span>
                      </div>
                      <ArtifactCard
                        :artifact="entry.data"
                        :id="entry.data.id"
                        :type="entry.data.type"
                        :status="entry.data.status"
                        :file-name="entry.data.fileName"
                        :data="entry.data.data"
                        :actionable="isLatest && !bubble.isStreaming"
                        :file-id="entry.data.fileId || null"
                        :saved-path="savedPath"
                        :review-state="entry.data.fileId ? reviewStates[entry.data.fileId] || null : null"
                        @open-tab="$emit('open-artifact-tab', $event)"
                        @approve="$emit('approve', $event)"
                        @open-review="$emit('open-review', $event)"
                      />
                   </div>
                </template>
                <div v-else-if="entry.type === 'text'" class="main-content" data-chat-answer>
                  <template v-for="(part, pi) in legalMessageParts(bubble.content.slice(entry.start, entry.end), bubble.isStreaming, allowPlainJson)" :key="pi">
                    <LegalReferenceCard v-if="part.type === 'reference'" :reference="corroborateReference(part.reference, liveLawOutputs)" @open="openReference" />
                    <MarkdownPreview v-else :content="humanizeToolNames(stripEmoji(part.text))" :vault-links="vaultEnabled" @vault-link="openVaultNote" @tabular-cell-link="openTabularCell" />
                  </template>
                </div>
              </div>
            </AwdFold>
          </div>

            <LegalReferenceCard v-for="reference in toolReferences" :key="reference.id" :reference="reference" @open="openReference" />
            <!-- 平台 AI 被跨境同意闸拦下：原地征求，同意后由 ChatInterface 把这一问原样重发 -->
            <CrossBorderConsentCard v-if="bubble.consentRequired" class="bubble-consent-card" can-switch @accepted="onConsentAccepted" @use-mainland="onUseMainland" />
            <details v-if="inlineReference" open class="legal-inline-reader">
              <summary>{{ inlineReference.title }}</summary>
              <LegalReferencePane :reference="inlineReference" />
            </details>

            <!-- 团队知识库出处（A3，dev-board#1998）：回答里以 [[笔记名]] 引用的笔记，点一下在知识库标签里打开 -->
            <div v-if="vaultSources.length" class="vault-sources" data-vault-sources>
               <svg class="vault-sources-icon" xmlns="http://www.w3.org/2000/svg" width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"></path>
                  <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2Z"></path>
               </svg>
               <span>{{ $t('vault.aiSourcesLabel') }}</span>
               <span v-for="source in vaultSources" :key="source" role="button" tabindex="0" class="vault-source-chip"
                 :title="$t('vault.aiSourceOpen')" @click.stop="openVaultNote(source)" @keydown.enter.stop="openVaultNote(source)">{{ displayVaultSource(source) }}</span>
            </div>

            <!-- 依据（dev-board#2467，走查 AG2）：这一轮读过 / 逐份核查命中的文件，灰字一行，文件名可点开 -->
            <div v-if="basisFiles.length" class="file-basis" data-file-basis>
               <span class="file-basis-label">{{ $t('chat.basisLabel') }}</span>
               <span v-for="file in shownBasisFiles" :key="String(file.fileId ?? file.fileName)" role="button" tabindex="0"
                 class="file-basis-name" :title="file.path" @click.stop="$emit('open-file', file)"
                 @keydown.enter.stop="$emit('open-file', file)">{{ file.fileName }}</span>
               <span v-if="basisFiles.length > shownBasisFiles.length" role="button" tabindex="0" class="file-basis-more"
                 @click.stop="basisExpanded = true" @keydown.enter.stop="basisExpanded = true">{{ $t('chat.basisShowAll') }}</span>
               <span class="file-basis-count">{{ $t('chat.basisCount', { n: basisFiles.length }) }}</span>
            </div>

            <!-- 5b. 气泡底部操作条。
                 「复制」与「重新生成」刻意<b>不</b>挂在 showUseInDocument 那条判据上：
                 那条判据管的是「这段话值不值得放进当前文书」，而复制的去处是邮件、微信、
                 另一份文档——恰恰是 AI 刚写过文档的那一轮（showUseInDocument 判 false）
                 用户最想把修改说明拷走（审查 D-07 / F2）。判据只要「有正文、流已结束」。
                 「重新生成」只给最新一条：回退会连带删掉它之后的所有对话，
                 对着历史中间某条点下去会静默毁掉后面好几轮（dev-board#790）。 -->
            <div v-if="showCopy || showRegenerate || showUseInDocument" class="bubble-toolbar">
               <div v-if="showCopy" class="msg-act-trigger msg-copy-btn" :title="$t('chat.copyAnswer')" @click.stop="copyAnswer">
                  <svg xmlns="http://www.w3.org/2000/svg" width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                     <rect x="9" y="9" width="13" height="13" rx="2" ry="2"></rect>
                     <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"></path>
                  </svg>
                  <span>{{ $t('chat.copyAnswer') }}</span>
               </div>
               <!-- 存入团队 vault（dev-board#1895）：回答原样作为 Markdown 笔记 -->
               <div v-if="showSaveVault" class="msg-act-trigger msg-vault-btn" :title="$t('vault.saveToVault')" @click.stop="sendAction('save-vault')">
                  <svg xmlns="http://www.w3.org/2000/svg" width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                     <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"></path>
                     <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2Z"></path>
                  </svg>
                  <span>{{ $t('vault.saveToVaultShort') }}</span>
               </div>
               <div v-if="showRegenerate" class="msg-act-trigger msg-regen-btn" :title="$t('chat.regenerateTitle')" @click.stop="$emit('regenerate')">
                  <svg xmlns="http://www.w3.org/2000/svg" width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                     <path d="M21 12a9 9 0 1 1-2.64-6.36"></path>
                     <polyline points="21 3 21 9 15 9"></polyline>
                  </svg>
                  <span>{{ $t('chat.regenerate') }}</span>
               </div>
            <!-- 插入/替换/导出收进一个图标，点开再选（用户反馈三个平铺按钮太占地方）。
                 菜单向上弹，透明遮罩点外即收。按需展示：本轮已经改过文档、正在反问、
                 或只是一句回执时都不出（判据在 utils/useInDocumentVisibility.js，dev-board#728）。 -->
            <div v-if="showUseInDocument" class="message-actions">
               <div class="msg-act-trigger" :class="{ active: showActions }" @click.stop="toggleActions">
                  <svg xmlns="http://www.w3.org/2000/svg" width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                     <path d="M14.5 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7.5L14.5 2z"></path>
                     <polyline points="14 2 14 8 20 8"></polyline>
                     <line x1="9" y1="15" x2="15" y2="15"></line>
                  </svg>
                  <span>{{ $t('chat.useInDocument') }}</span>
               </div>
               <div v-if="showActions" ref="actMenu" class="msg-act-menu awd-float" :class="{ below: actMenuBelow }" :style="actMenuStyle">
                  <div class="msg-act-item" @click="pickAction('insert')">{{ $t('chat.insertToDocument') }}</div>
                  <div class="msg-act-item" @click="pickAction('replace')">{{ $t('chat.replaceSelection') }}</div>
                  <div class="msg-act-item" @click="pickAction('export')">{{ $t('chat.exportAsWord') }}</div>
               </div>
               <div v-if="showActions" class="msg-act-mask" @click.stop="showActions = false"></div>
            </div>
            </div>

            <!-- 5c. 反问卡（<question>）：模型缺关键前提时停机等回答。
                 放在正文之后——若正文还在 bubble.content 里（旧格式历史消息），
                 选项也要出现在那段话下面，读起来才是「先问、再给选项」。
                 可操作性与计划卡同一条链（仅最新一条助手消息、且流已结束）。 -->
            <QuestionCard
              data-chat-attention
              v-if="bubble.question"
              :text="bubble.question.text || ''"
              :options="bubble.question.options || []"
              :answered="!!bubble.question.answered"
              :actionable="isLatest && !bubble.isStreaming && !bubble.question.answered"
              :kind="bubble.question.kind || ''"
              :question-id="bubble.question.id || ''"
              :header="bubble.question.header || ''"
              :descriptions="bubble.question.descriptions || []"
              :multi-select="!!bubble.question.multiSelect"
              :allow-other="bubble.question.allowOther !== false"
              :confirm-kind="bubble.question.confirmKind || ''"
              :model-name="bubble.question.modelName || ''"
              :submitting="!!bubble.question.submitting"
              :answer="bubble.question.answer || null"
              @answer="$emit('answer-question', $event)"
            />

            <!-- 5d. Harness² 对齐（dev-board#1481）：独立只读核验报告（仅在开启 Challenger 核验的技能收尾时出现）；
                 自进化规则由后端自动判定作用域与技能晋升并静默写入记忆，不在对话流中弹卡打扰用户。 -->
            <VerificationReportCard v-if="bubble.verificationReport" :report="bubble.verificationReport" />

            <!-- 一句话写 Skill：create_skill 成功后的结果卡（client_action skill_created） -->
            <SkillCreatedCard v-for="sk in (bubble.createdSkills || [])" :key="'skill-' + sk.id" :skill="sk" />

            <!-- 文件中途关掉或切走：写进了哪几处按回执列出来，正文里 AI 的说法与它不符时以它为准 -->
            <div v-if="writeNotice" class="write-notice" role="note">
              <div>{{ writeNotice.text }}</div>
              <ul v-if="writeNotice.places.length">
                <li v-for="(place, i) in writeNotice.places" :key="i"><bdi>{{ place }}</bdi></li>
              </ul>
              <div v-if="writeNotice.unsure">{{ writeNotice.unsure }}</div>
            </div>

            <div v-if="fileChanges.length" class="turn-files">
              <div v-if="fileChanges.length > 1" class="turn-files-head">{{ $t('chat.filesChanged', { n: fileChanges.length }, fileChanges.length) }}</div>
              <template v-for="file in shownFiles" :key="String(file.fileId || file.fileName)">
              <div class="turn-file-row">
              <button type="button" class="turn-file" @click="openFileAt(file)">
                <svg class="turn-file-icon" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M14.5 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7.5L14.5 2z"></path>
                  <polyline points="14 2 14 8 20 8"></polyline>
                </svg>
                <span class="turn-file-name">{{ file.fileName }}</span>
                <span class="turn-file-kind" :class="{ added: file.changeType === 'ADDED' }">{{ $t(file.changeType === 'ADDED' ? 'chat.fileCreated' : 'chat.fileModified') }}{{ fileEditNote(file) }}</span>
                <svg class="turn-file-open" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <line x1="7" y1="17" x2="17" y2="7"></line>
                  <polyline points="7 7 17 7 17 17"></polyline>
                </svg>
              </button>
              <!-- 助理写的文件只在它自己那里（dev-board#2588）：存进案件，或把文件本身存入知识库 -->
              <template v-if="fileActions && file.fileId">
                <component :is="'button'" type="button" class="turn-file-action" aria-haspopup="menu" @click="fileAction('save-matter', file, $event)">{{ $t('assistants.file.saveToMatter') }}</component>
                <component :is="'button'" v-if="vaultEnabled" type="button" class="turn-file-action" @click="fileAction('save-vault', file, $event)">{{ $t('assistants.file.saveToVault') }}</component>
              </template>
              <component :is="'button'" v-if="editsIn(file)" type="button" class="turn-file-toggle" :aria-expanded="isFileOpen(file)" :aria-label="$t('chat.fileEditsShow', { name: file.fileName })" @click="toggleFile(file)">
                <span class="activity-chevron" :class="{ open: isFileOpen(file) }" aria-hidden="true">›</span>
              </component>
              </div>
              <AwdFold v-if="editsIn(file)" :open="isFileOpen(file)">
                <div class="turn-edits">
                  <component :is="'button'" v-for="(edit, ei) in editsIn(file).rows" :key="ei" type="button" class="turn-edit" @click="openFileAt(file, edit)">
                    <del v-if="edit.from" dir="auto">{{ brief(edit.from, 60) }}</del>
                    <span v-else class="turn-edit-step">{{ toolDisplayName(edit.item.code) || $t('chat.toolCallFallback') }}</span>
                    <span v-if="edit.to" class="turn-edit-new" dir="auto">{{ brief(edit.to, 120) }}</span>
                    <span v-if="edit.n > 1" class="turn-edit-step">×{{ edit.n }}</span>
                  </component>
                </div>
              </AwdFold>
              </template>
              <component :is="'button'" v-if="shownFiles.length < fileChanges.length" type="button" class="turn-files-more" @click="showAllFiles">{{ $t('chat.filesMore', { n: fileChanges.length - shownFiles.length }, fileChanges.length - shownFiles.length) }}</component>
            </div>

            <!-- 6. Walkthrough (Summary) - Temporarily hidden as per user request -->
            <!-- <WalkthroughCard
              v-if="bubble.walkthrough"
              :content="bubble.walkthrough"
              :is-streaming="bubble.isStreaming"
              :show-header="true"
              @open-tab="$emit('open-artifact-tab', $event)"
            /> -->
        </div>

        <!-- 7. 停止提示：系统状态行，刻意放在 root-bubble-container 之外且不参与
             isReady/hasContent 判定——它不是模型正文，不该让空产出的回合长出
             「用到文档」操作 chip（dev-board#212）。 -->
        <div v-if="bubble.stopNotice" class="stop-notice">{{ bubble.stopNotice }}</div>
        <!-- 金额提醒（dev-board#2810）：只给律师看，不在 content 里，所以不会进文档、导出、复制与知识库 -->
        <div v-if="bubble.amountNote" class="amount-note">{{ bubble.amountNote }}</div>
        <!-- 中途换到备用模型时，说明这条回答是哪个模型写的；同样不在 content 里 -->
        <div v-if="bubble.answeredModel" class="answered-model">{{ $t('chat.answeredByModel', { name: bubble.answeredModel }) }}</div>
        <!-- X7：这一轮失败了——目录文案 + 重试/登录 + 详情；原始错误只在详情里 -->
        <!-- X39：长回答中途断开（非停止、非工具半途、文档没变、续写没连败两次）时多一个「继续」 -->
        <AwdInlineError v-if="bubble.errorNotice" class="bubble-error-notice" :error="errorShown"
          :actionable="isLatest || bubble.errorNotice.action === 'signIn' || bubble.errorNotice.action === 'reconnect' || bubble.errorNotice.action === 'topUp' || bubble.errorNotice.action === 'openAiSettings' || bubble.errorNotice.action === 'switchAccount' || bubble.errorNotice.action === 'switchModel' || !!bubble.errorNotice.secondaryAction"
          :lead-action="continueOffered ? { key: 'continue', title: $t('errors.actions.continueTooltip') } : null"
          @lead="$emit('continue-answer')" @retry="$emit('retry-failed')" @sign-in="signInForAi" @reconnect="reconnectForAi"
          @open-ai-settings="p => $emit('open-ai-settings', p)" @switch-account="p => $emit('switch-account', p)" @switch-model="$emit('switch-model')" />
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch, inject } from 'vue'
import ThinkingCard from './ThinkingCard.vue'
import TodoProgressCard from './TodoProgressCard.vue'
import ProcessCard from './ProcessCard.vue'
import AwdFold from '../AwdFold.vue'
import { turnBasisFiles } from './fileBasis.mjs'
import { groupTurn, runCounts } from './turnWork.mjs'
import ArtifactCard from '../ArtifactCard.vue'
import QuestionCard from './QuestionCard.vue'
import VerificationReportCard from './VerificationReportCard.vue'
import SkillCreatedCard from './SkillCreatedCard.vue'
import LegalReferenceCard from '../legal/LegalReferenceCard.vue'
import CrossBorderConsentCard from '../account/CrossBorderConsentCard.vue'
import LegalReferencePane from '../legal/LegalReferencePane.vue'
import { legalMessageParts, referencesFromTools, legalReadableText, allowPlainJsonLegalReferences, liveLawToolOutputs, corroborateReference } from '@/utils/legalReferences.js'
import { vaultDisplayPath } from '@/components/vault/vaultTree.js'
import MarkdownPreview from '../MarkdownPreview.vue'
import AwdInlineError from '../AwdInlineError.vue'
import { continueDecision } from '@/utils/continueDecision.js'
import { isDesktopHost } from '@/services/host.js'
import { requireAccount } from '@/utils/requireAccount.js'
import { stripEmoji } from '@/utils/stripEmoji.js'
import { t } from '@/i18n'
import { visibleChatTimeline, isTimelineEntryActive } from './chatTimeline.mjs'
import { APPROVAL_PLAN_TYPES } from './chatTurns.mjs'
import { shouldShowUseInDocument, isAssignmentConfirmationReply } from '@/utils/useInDocumentVisibility.js'
import { answerPlainText, copyToClipboard } from '@/utils/chatClipboard.js'
import { recordAnswerCopied } from '@/services/api.js'
import { visibleLabelFor, withVisibleLabel } from '@/utils/visibleLabel.js'
import { toolDisplayName, humanizeToolNames } from '@/utils/toolDisplayNames.js'
import { hasUnrecoveredError, unwrittenEdits, interruptedWrites, startFileOf, fileEdits } from '@/utils/executionErrors.js'
import { resolveSavedPath } from '@/utils/planReview.js'
import { vaultCitations } from '@/utils/markdownRenderer.js'
import { visibleTop, menuPosition } from '@/utils/visibleTop.js'

const props = defineProps({
  bubble: { type: Object, required: true },
  userMessage: { type: String, default: '' },
  /** 提问时编辑器里开着的文件编号；历史对话里没有 */
  startFileId: { type: [Number, String], default: null },
  /** 复制时判断要不要带「AI生成内容」（dev-board#3062） */
  conversationId: { type: String, default: '' },
  fileChanges: { type: Array, default: () => [] },
  // 助理对话：文件卡片旁给「存到案件…」「存入知识库」
  fileActions: { type: Boolean, default: false },
  /** 是否为最新一条助手消息（决定计划卡是否可操作） */
  isLatest: { type: Boolean, default: false },
  /** 「用到文档」那组动作；助理对话里没有对应的正文，关掉（dev-board#2588） */
  documentActions: { type: Boolean, default: true },
  /** 计划审阅（dev-board#1022）：编辑器回传的审阅态，按 fileId 索引，由 ChatInterface 持有 */
  reviewStates: { type: Object, default: () => ({}) }
})

const emit = defineEmits(['open-artifact-tab', 'approve', 'message-action', 'answer-question', 'regenerate', 'retry-failed', 'consent-use-mainland', 'continue-answer', 'open-review', 'stop-generation', 'open-file', 'reading-interaction', 'consent-accepted', 'file-action', 'open-ai-settings', 'switch-account', 'switch-model'])
const fileAction = (action, file, event) => emit('file-action', { action, file: { fileId: file.fileId, name: file.fileName }, anchor: event.currentTarget })

// X39：「继续」是否出现，以及断开提示用哪一句（可续写 / 又断开了 / 普通）
const continueState = computed(() => {
  const n = props.bubble && props.bubble.errorNotice
  if (!n) return { offerContinue: false, messageKey: '' }
  return continueDecision({
    errorKey: n.key,
    partialText: props.bubble.content,
    stoppedByUser: !!props.bubble.stopNotice,
    toolInFlight: !!props.bubble.toolInFlightAtCut,
    documentChanged: !!props.bubble.documentChangedSinceCut,
    failedContinues: props.bubble.failedContinues || 0,
  })
})
const continueOffered = computed(() => props.isLatest && continueState.value.offerContinue)
const errorShown = computed(() => {
  const n = props.bubble && props.bubble.errorNotice
  if (!n || n.key !== 'streamInterrupted') return n
  const key = continueState.value.messageKey === 'streamInterruptedTwice' ? 'streamInterruptedTwice'
    : continueOffered.value ? 'streamInterruptedResumable' : 'streamInterrupted'
  return key === n.key ? n : { ...n, key }
})
// 卡片不在这里收：重发可能没开始（换了文档标签、回退出错），那时用户还要能再点。真重发时整条气泡会被换掉
function onConsentAccepted() {
  emit('consent-accepted')
}
function onUseMainland(model) {
  emit('consent-use-mainland', model)
}

// 计划文件的相对路径：历史回放没有 saved 事件，计划卡靠它反查 fileId。流式中不算（正文还在长）。
const savedPath = computed(() => (props.bubble.isStreaming ? '' : resolveSavedPath(props.bubble.content) || ''))
const allowPlainJson = computed(() => allowPlainJsonLegalReferences(props.userMessage, props.bubble.content))

// 载荷形状对齐 project-overview.handleChatInterfaceAction({ type, msg })，msg 只需 content
function sendAction(type) {
  emit('message-action', { type, msg: { content: legalReadableText(props.bubble.content, t, allowPlainJson.value) } })
}

const openLegalReferenceTab = inject('openLegalReferenceTab', null)
const inlineReference = ref(null)
const toolReferences = computed(() => referencesFromTools(props.bubble.processes || []))
const liveLawOutputs = computed(() => liveLawToolOutputs(props.bubble.processes || []))
function openReference(reference) {
  emit('reading-interaction')
  if (openLegalReferenceTab) openLegalReferenceTab(reference)
  else inlineReference.value = reference
}
const showActions = ref(false)
// 「用到文档」那组操作的可见性。判定整体在纯函数里（可单测），这里只做响应式包装。
const showUseInDocument = computed(() => props.documentActions && shouldShowUseInDocument(props.bubble))
function pickAction(type) {
  showActions.value = false
  sendAction(type)
}
// 菜单默认向上弹；回答贴着对话区顶部时上面放不下，第一项「插入到当前文档」会被滚动区裁掉（patrol 1202-1550）。
// 打开后量一下：上方被裁就改向下弹。
// 菜单是 position: fixed：absolute 时它在回答自己的 overflow:hidden 外框里，向下弹也只露出 12px（QA #2140 复测）。
// 量好之前先藏着；固定定位不跟着对话滚，所以一滚动 / 改窗口就收起。
const actMenu = ref(null)
const actMenuBelow = ref(false)
const actMenuStyle = ref({ visibility: 'hidden' })
function toggleActions() {
  showActions.value = !showActions.value
  actMenuBelow.value = false
  actMenuStyle.value = { visibility: 'hidden' }
  if (showActions.value) nextTick(placeActMenu)
}
function placeActMenu() {
  const menu = actMenu.value
  const trigger = menu?.parentElement?.querySelector('.msg-act-trigger')
  if (!menu || !trigger) return
  const r = trigger.getBoundingClientRect()
  const p = menuPosition({ trigger: r, left: menu.parentElement.getBoundingClientRect().left + 16, height: menu.offsetHeight,
    bound: visibleTop(trigger), viewportHeight: window.innerHeight })
  actMenuBelow.value = p.below
  actMenuStyle.value = { top: p.top + 'px', left: p.left + 'px' }
}
function closeActMenu() { showActions.value = false }
watch(showActions, (open) => {
  if (typeof window === 'undefined') return
  const method = open ? 'addEventListener' : 'removeEventListener'
  window[method]('scroll', closeActMenu, true)
  window[method]('resize', closeActMenu)
})
onBeforeUnmount(() => {
  if (typeof window === 'undefined') return
  window.removeEventListener('scroll', closeActMenu, true)
  window.removeEventListener('resize', closeActMenu)
})

// ---- 复制 / 重新生成（dev-board#790）----
// 复制拿的是纯文本化之后的正文：粘进邮件里的不该是 **加粗** 与 <final>（见 utils/chatClipboard.js）。
// 这里同时当作可见性判据——纯文本化后为空（整条只有工具执行、没有一个字的回答）就不出按钮，
// 出一颗点下去什么都没复制走的按钮比没有按钮更糟。
const isAssignmentReply = computed(() =>
  typeof isAssignmentConfirmationReply === 'function' ? isAssignmentConfirmationReply(props.bubble) : false
)
const copyableText = computed(() => (props.bubble.isStreaming ? '' : answerPlainText(humanizeToolNames(legalReadableText(props.bubble.content, t, allowPlainJson.value)))))
const showCopy = computed(() => !!copyableText.value && !isAssignmentReply.value)
// vault 是本机文件夹，只在桌面端可用；交办确认回执不挂「复制」「存入知识库」「重新生成」「用到文档」
const showSaveVault = computed(() => showCopy.value && isDesktopHost() && !isAssignmentReply.value)
// 团队知识库引用（A3）：[[笔记名]] 渲染成链接 + 回答下方的出处条；打开由工作台提供（无工作台时不出）
const openVaultNoteHost = inject('openVaultNote', null)
const openTabularCellHost = inject('openTabularCell', null)
const vaultEnabled = computed(() => isDesktopHost() && !!openVaultNoteHost)
// 只看回答正文（时间线里的 text 段），思考过程里提到的不算出处
// 依据文件（dev-board#2467）：只在这一轮答完后显示；多于 8 份先收起
const BASIS_COLLAPSED = 8
const basisExpanded = ref(false)
const basisFiles = computed(() => props.bubble.isStreaming ? [] : turnBasisFiles(props.bubble.processes))
const shownBasisFiles = computed(() => basisExpanded.value ? basisFiles.value : basisFiles.value.slice(0, BASIS_COLLAPSED))

const vaultSources = computed(() => {
  if (!vaultEnabled.value) return []
  const content = props.bubble.content || ''
  return vaultCitations(timeline.value.filter((e) => e.type === 'text').map((e) => content.slice(e.start, e.end)).join('\n\n'))
})
const displayVaultSource = (source) => vaultDisplayPath(source, t)
function openVaultNote(target) {
  emit('reading-interaction')
  if (openVaultNoteHost && target) openVaultNoteHost(target)
}
function openTabularCell(payload) {
  emit('reading-interaction')
  if (openTabularCellHost && payload && payload.tableId && payload.fileId && payload.colId) {
    openTabularCellHost(payload)
  }
}
const showRegenerate = computed(() => props.isLatest && !props.bubble.isStreaming && !!props.bubble.content && !isAssignmentReply.value)
function signInForAi() {
  return requireAccount({ reason: 'ai' })
}
// Q21：账户已连着、但 AI 通道连接要刷新（Key 被拒 / 通道与站点不符）：重新登录一次就好，
// 所以不看本地「已连接」缓存，直接开登录层
function reconnectForAi() {
  return requireAccount({ reason: 'ai', force: true })
}
async function copyAnswer() {
  const text = copyableText.value, conversationId = props.conversationId
  const label = await visibleLabelFor(conversationId)
  if (copyToClipboard(withVisibleLabel(text, label)) && label) recordAnswerCopied(conversationId, label.label).catch(() => {})
}

// ---- 运行状态条的秒表（dev-board#792）----
// 只在本条气泡还在流式时走，1 秒一跳；写法与 ThinkingCard 的思考秒表同源。
// beforeUnmount 必须清：气泡在切换会话 / 回退时会整片销毁，留着的 interval
// 会一直持有已销毁组件的 ref。
const now = ref(Date.now())
let ticker = null
const stopTicker = () => {
  if (ticker) {
    clearInterval(ticker)
    ticker = null
  }
}
const startTicker = () => {
  stopTicker()
  now.value = Date.now()
  ticker = setInterval(() => { now.value = Date.now() }, 1000)
}
watch(() => props.bubble.isStreaming, streaming => (streaming ? startTicker() : stopTicker()), { immediate: true })
onBeforeUnmount(stopTicker)

/**
 * 这一段执行里最后一个仍在跑的工具。
 * items 只追加不重排，所以倒着找到的第一个 loading 就是当前这个。
 */
const runningTool = entry => {
  for (let p = entry.procs.length - 1; p >= 0; p--) {
    const items = entry.procs[p].items || []
    for (let i = items.length - 1; i >= 0; i--) {
      if (items[i].type === 'tool' && items[i].status === 'loading') return items[i]
    }
  }
  return null
}

const isAssignmentGateProcess = (entry) => {
  if (!entry || entry.type !== 'execution' || !Array.isArray(entry.procs) || !entry.procs.length) return false
  const isProposalOrReply = (props.bubble.question && props.bubble.question.confirmKind === 'assignment')
    || (props.bubble.question && props.bubble.question.allowOther === false && (props.bubble.question.header === '交办' || props.bubble.question.header === 'Instruction'))
    || isAssignmentReply.value
  if (!isProposalOrReply) return false
  const toolItems = entry.procs.flatMap(p => (p.items || []).filter(item => item.type === 'tool'))
  return toolItems.length > 0 && toolItems.every(item => /^\s*(?:\w+\.)?create_assignment\s*\(/.test(String(item.code || '')))
}

const timeline = computed(() => visibleChatTimeline(props.bubble).filter(entry => !isAssignmentGateProcess(entry)))
const entryToggles = ref({})
const isActive = (entry, index) => isTimelineEntryActive(entry, index, timeline.value, props.bubble.isStreaming)
// The plan stays open while its steps are still running and folds to「计划 · n/n」once the turn ends.
// It does not take the working highlight: that belongs to the step actually executing.
const opensByDefault = (entry, index) => entry.type === 'plan'
  ? !!props.bubble.isStreaming && entry.data.some(todo => todo.status === 'pending' || todo.status === 'in_progress')
  : isActive(entry, index)
const isExpanded = (entry, index) => {
  const open = opensByDefault(entry, index)
  const override = entryToggles.value[entry.key]
  return override && override.active === open ? override.expanded : open
}
const toggleEntry = (entry, index) => {
  emit('reading-interaction')
  entryToggles.value = { ...entryToggles.value, [entry.key]: { active: opensByDefault(entry, index), expanded: !isExpanded(entry, index) } }
}
// 失败后同名工具又成功了不算（dev-board#2086）：展开里那条失败照旧可见
// AI 要改却没写进去的那几处按整轮算：补写可能落在后面另一组操作里
const turnProcs = computed(() => timeline.value.flatMap(entry => (entry.type === 'execution' ? entry.procs : [])))
const startFile = computed(() => props.startFileId ?? startFileOf(turnProcs.value, props.fileChanges))
const missedEdits = computed(() => unwrittenEdits(turnProcs.value, startFile.value))
const missedIn = entry => missedEdits.value.filter(edit => entry.procs.some(proc => (proc.items || []).includes(edit.item)))
const missedText = (edits, missingText, unknownText) => {
  const missing = edits.filter(edit => edit.kind === 'missing').length
  const unknown = edits.length - missing
  return [missing && missingText(missing), unknown && unknownText(unknown)].filter(Boolean).join(' · ')
}
// 文件关掉或切走后停下来：写进几处、写了哪几处只按回执说，不看 AI 的话
const stoppedWrites = computed(() => interruptedWrites(turnProcs.value, startFile.value))
const wroteText = n => (n ? t('chat.wroteOnly', { n }, n) : t('chat.wroteNone'))
const writeNotice = computed(() => {
  const stopped = stoppedWrites.value
  if (!stopped || props.bubble.isStreaming) return null
  const unsure = missedEdits.value.filter(edit => edit.kind === 'unknown').length
  return {
    text: stopped.total ? t('chat.wroteOnlyNotice', { n: stopped.total }, stopped.total) : t('chat.wroteNoneNotice'),
    places: stopped.written.map(w => (w.name || toolDisplayName(w.item.code) || t('chat.toolCallFallback')) + (w.n > 1 ? ` ×${w.n}` : '')),
    unsure: unsure ? t('chat.editsMaybeWritten', { n: unsure }, unsure) : ''
  }
})
const fileEditNote = file => {
  // 认不出是哪份文件的，只在本轮只有一份、又没有在别处点过它的名时才标上去
  const only = props.fileChanges.length === 1
  const edits = missedEdits.value.filter(edit => (file.fileId && (edit.fileId || only) ? edit.mayBeIn(file.fileId) : only))
  if (edits.length) return ' · ' + missedText(edits, n => t('chat.fileEditsNotWritten', { n }, n), n => t('chat.fileEditsToCheck', { n }, n))
  const stopped = stoppedWrites.value
  const written = !stopped ? 0 : file.fileId ? stopped.inFile(file.fileId) : only ? stopped.total : 0
  if (written) return ' · ' + wroteText(written)
  const made = editsIn(file)
  return made ? ' · ' + t('chat.fileEdits', { n: made.n }, made.n) : ''
}
const hasError = entry => entry.type === 'execution' && (missedIn(entry).length > 0 || hasUnrecoveredError(entry.procs))
const RUN_TEXT = {
  read: n => t('chat.runRead', { n }, n),
  edited: n => t('chat.runEdited', { n }, n),
  created: n => t('chat.runCreated', { n }, n),
  reviewed: n => t('chat.runReviewed', { n }, n),
  lookedUp: n => t('chat.runLookedUp', { n }, n),
  other: n => t('chat.runOther', { n }, n),
}
const runText = procs => runCounts(procs, startFile.value).map(({ kind, n }) => RUN_TEXT[kind](n)).join(t('chat.runJoin'))
const activityLabel = (entry, index) => {
  if (entry.type === 'plan') return t('chat.timelinePlan', { done: entry.data.filter(todo => todo.status === 'completed').length, total: entry.data.length })
  const count = entry.procs.reduce((n, proc) => n + (proc.items || []).filter(item => item.type === 'tool').length, 0) || entry.procs.length
  // 正在跑某个工具时先报工具名与秒数：「正在执行 3 项操作」分不清 AI 是在读合同、
  // 在查企查查、还是卡在某个超时的外部调用上，用户只能盯着一个不动的计数干等（审查 F5）。
  // 先于 hasError 判：前面某一步失败了、现在又在跑下一个，说「有操作未完成」既不准也没信息量——
  // 那个红色徽章展开就在里面。没有工具在跑时才退回原来的两条文案，行为一字未变。
  const running = isActive(entry, index) ? runningTool(entry) : null
  if (running) {
    return t('chat.timelineExecutingTool', {
      name: toolDisplayName(running.code) || t('chat.toolCallFallback'),
      sec: running.startTime ? Math.max(0, Math.round((now.value - running.startTime) / 1000)) : 0
    })
  }
  const missed = missedIn(entry)
  if (missed.length) {
    const done = count - missed.length
    return [done > 0 && t('chat.timelineExecuted', { n: done }, done), missedText(missed, n => t('chat.editsNotWritten', { n }, n), n => t('chat.editsMaybeWritten', { n }, n))]
      .filter(Boolean).join(' · ')
  }
  const stopped = stoppedWrites.value
  if (stopped && entry.procs.some(proc => (proc.items || []).some(item => stopped.stops.includes(item)))) return wroteText(stopped.total)
  if (hasError(entry)) return t('chat.timelineExecutionError', { n: count }, count)
  // 计划停机等审批（dev-board#2110）：这一轮只做了准备，「已执行 N 项操作」会被读成计划已经跑了
  if (!isActive(entry, index) && timeline.value.some(e => e.type === 'artifact' && isApprovalPending(e.data))) {
    return t('chat.timelineAwaitingApproval', { n: count }, count)
  }
  return isActive(entry, index) ? t('chat.timelineExecuting', { n: count }, count) : runText(entry.procs) || t('chat.timelineExecuted', { n: count }, count)
}

// ---- 做完以后，连着的几步收成一行 ----
// 正在回答时一步一步摊着；答完收成一句，点一下再展开。没写进去、出错、等确认照样写在这一行上。
const bubbleRoot = ref(null)
const chatReading = inject('chatReading', null)
const quietThinking = inject('quietThinking', null)

// ---- 事务所里的改动文件：先列几份，Word 点开看改了哪几处 ----
const SHOWN_FILES = 5
const allFiles = ref(false)
const shownFiles = computed(() => (quietThinking && quietThinking.value && !allFiles.value ? props.fileChanges.slice(0, SHOWN_FILES) : props.fileChanges))
const showAllFiles = () => {
  emit('reading-interaction')
  allFiles.value = true
}
const fileEditMap = computed(() => new Map(!quietThinking || !quietThinking.value || props.bubble.isStreaming ? []
  : props.fileChanges.map(file => [file, fileEdits(turnProcs.value, startFile.value, file)])))
const editsIn = file => fileEditMap.value.get(file) || null
const openFiles = ref({})
const isFileOpen = file => !!openFiles.value[file.fileId]
const toggleFile = file => {
  emit('reading-interaction')
  openFiles.value = { ...openFiles.value, [file.fileId]: !isFileOpen(file) }
}
const brief = (text, max) => {
  const chars = [...text.replace(/\s+/g, ' ').trim()]
  return chars.length > max ? chars.slice(0, max).join('') + '…' : chars.join('')
}
/** 打开文件并停在这一处；点文件名停在第一处。 */
const openFileAt = (file, edit) => {
  const edits = editsIn(file)
  const at = edit || (edits && edits.rows.find(row => row.quote))
  emit('open-file', at && at.quote ? { ...file, locator: { quote: at.quote } } : file)
}

const works = computed(() => (props.bubble.isStreaming ? [] : groupTurn(timeline.value, props.bubble.content)))
const workOpen = ref({})
const workAt = index => works.value.find(work => work.first === index)
const workOf = index => works.value.find(work => work.members.includes(index))
const isWorkOpen = work => !!workOpen.value[work.key]
const isShown = index => { const work = workOf(index); return !work || isWorkOpen(work) }
// 点开过总述那一行，里面就直接是每一步，不再各带一行总述；计划照旧留着「计划 · 2/3」
const isSpread = index => { const work = workOf(index); return !!work && work.key in workOpen.value && timeline.value[index].type === 'execution' }
const toggleWork = work => {
  emit('reading-interaction')
  workOpen.value = { ...workOpen.value, [work.key]: !isWorkOpen(work) }
}
const workEntries = work => work.members.map(index => timeline.value[index])
const workRun = work => ({ type: 'execution', procs: workEntries(work).flatMap(entry => (entry.type === 'execution' ? entry.procs : [])) })
const workHasError = work => hasError(workRun(work))
const workLabel = work => {
  const run = workRun(work)
  if (run.procs.length) return activityLabel(run, -1)
  const entries = workEntries(work)
  const plan = entries.find(entry => entry.type === 'plan')
  if (plan) return activityLabel(plan, -1)
  const seconds = entries.reduce((sum, entry) => sum + ((entry.data && entry.data.duration) || 0), 0)
  return seconds > 0 ? t('chat.thoughtFor', { duration: t('chat.secondsUnit', { n: seconds < 10 ? seconds.toFixed(1) : Math.round(seconds) }) }) : t('chat.thinkingProcess')
}
// 刚答完那一刻：人正往上翻着读、选着里面的字、或点开过里面的明细，就先摊着不收，免得眼前的内容没了
const isReadingWork = work => {
  if (chatReading && chatReading()) return true
  if (workEntries(work).some(entry => entryToggles.value[entry.key]?.expanded)) return true
  const root = bubbleRoot.value
  if (!root || typeof window === 'undefined') return false
  const selection = window.getSelection ? window.getSelection() : null
  return work.members.some(index => {
    const row = root.children[index]
    return !!row && (!!row.querySelector('.tool-output, .thinking-card.is-opened')
      || (!!selection && !selection.isCollapsed && selection.containsNode(row, true)))
  })
}
watch(() => props.bubble.isStreaming, (streaming, before) => {
  if (streaming || !before) return
  const kept = works.value.filter(isReadingWork).map(work => [work.key, true])
  if (kept.length) workOpen.value = { ...workOpen.value, ...Object.fromEntries(kept) }
})

// ---- 审批卡视觉强调 ----
// 判据刻意跟 ArtifactCard.showApprovalBar 完全对齐（审批类计划 && actionable &&
// effectiveStatus === 'draft'）：只有「确实弹出了按此推进/修订按钮」的那一张才
// 值得强调，历史消息里已解决/不可操作的计划卡保持普通样式，不制造假的紧迫感。
// task_list 不在审批类里（后端契约：task_list 继续、implementation_plan 才停机，
// dev-board#1106）——它是内部执行清单，轮次 finished 后不该再挂「待确认」。
function isApprovalPending(art) {
  return APPROVAL_PLAN_TYPES.includes(art.type) && art.status === 'draft' && props.isLatest && !props.bubble.isStreaming
}

</script>

<style scoped>
.write-notice { margin-top: var(--awd-space-3); padding: var(--awd-space-2) var(--awd-space-3); color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-subtle); border-inline-start: 3px solid var(--awd-danger); border-radius: var(--awd-radius-sm); font-size: var(--awd-panel-fs); line-height: 1.6; text-align: start; overflow-wrap: anywhere; }
.write-notice ul { margin: 0; padding-inline-start: 1.4em; list-style: disc; }
.turn-files { display: grid; gap: var(--awd-space-1); margin-top: var(--awd-space-3); }
.turn-files-head { padding-bottom: var(--awd-space-1); color: var(--awd-text-2); font-size: var(--awd-panel-fs); line-height: 1.5; }
.turn-file-row { display: flex; align-items: center; gap: var(--awd-space-3); min-width: 0; }
.turn-file-action { flex: none; margin: 0; padding: 2px 0; border: 0; background: transparent; color: var(--awd-accent-text); font: inherit; font-size: var(--awd-panel-fs-meta); line-height: 1.6; cursor: pointer; }
.turn-file-action:hover { text-decoration: underline; text-underline-offset: 2px; }
.turn-file-action:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: var(--awd-focus-offset); }
.turn-file { display: flex; align-items: center; gap: var(--awd-space-2); width: 100%; min-width: 0; min-height: var(--awd-control-height); margin: 0; padding: var(--awd-space-2) var(--awd-space-3); color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-sm); cursor: pointer; font: inherit; text-align: start; transition: background 0.15s, border-color 0.15s; }
.turn-file:hover { background: var(--awd-surface-2); border-color: var(--awd-border); }
.turn-file:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: var(--awd-focus-offset); }
.turn-file-icon { width: 14px; height: 14px; flex-shrink: 0; color: var(--awd-text-3); }
.turn-file-name { flex: 1; min-width: 0; font-size: var(--awd-panel-fs); line-height: 1.4; overflow-wrap: anywhere; }
.turn-file-kind { flex-shrink: 0; font-size: var(--awd-panel-fs-meta); font-weight: 600; line-height: 1.6; padding: 1px 6px; border-radius: var(--awd-radius-sm); background: var(--awd-bg); color: var(--awd-text-2); }
.turn-file-kind.added { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.turn-file-open { width: 12px; height: 12px; flex-shrink: 0; color: var(--awd-text-3); transition: color 0.15s; }
.turn-file:hover .turn-file-open { color: var(--awd-accent-text); }
.turn-file-toggle, .turn-files-more, .turn-edit { margin: 0; border: 0; background: transparent; color: var(--awd-text-3); font: inherit; cursor: pointer; }
.turn-file-toggle::after, .turn-files-more::after, .turn-edit::after { border: 0; }
.turn-file-toggle { display: inline-flex; flex: none; align-items: center; justify-content: center; width: var(--awd-control-height); height: var(--awd-control-height); margin-inline-start: calc(var(--awd-space-2) * -1); padding: 0; border-radius: var(--awd-radius-sm); }
.turn-file-toggle:hover, .turn-edit:hover { background: var(--awd-surface-2); color: var(--awd-text); }
.turn-files-more { justify-self: start; padding: var(--awd-space-1) 0; font-size: var(--awd-panel-fs); line-height: 1.5; }
.turn-files-more:hover { color: var(--awd-text); }
.turn-file-toggle:focus-visible, .turn-files-more:focus-visible, .turn-edit:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent); outline-offset: var(--awd-focus-offset); }
.turn-edits { display: grid; max-height: 320px; overflow-y: auto; padding: var(--awd-space-1); }
.turn-edit { display: block; width: 100%; padding: var(--awd-space-1) var(--awd-space-2); border-radius: var(--awd-radius-sm); font-size: var(--awd-panel-fs); line-height: 1.6; text-align: start; overflow-wrap: anywhere; }
.turn-edit del { text-decoration-thickness: 1px; }
.turn-edit-new { color: var(--awd-text); }
.turn-edit-step { color: var(--awd-text-3); font-size: var(--awd-panel-fs-meta); font-variant-numeric: tabular-nums; }
.turn-edit > * + * { margin-inline-start: var(--awd-space-2); }

.root-bubble-wrapper {
    width: 100%;
}

.root-bubble-container {
  display: flex;
  flex-direction: column;
  gap: 12px;
  background: transparent;
  max-width: 100%;
  min-width: 0;
  box-sizing: border-box;
  word-wrap: break-word;
  overflow-wrap: break-word;
  margin-bottom: 0; /* Outer .message-row owns row spacing; avoiding double bottom margin prevents premature scroll clipping (Round-4 Bug #2) */
  user-select: text;
  -webkit-user-select: text;
}

/* 条目之间的 12px 跟着条目一起收：收起后不留空档，动画末尾也不跳 */
.turn-row { min-width: 0; margin-bottom: -12px; }
.turn-entry { min-width: 0; padding-bottom: 12px; }

/* Connect artifacts visually */
.artifact-wrapper {
  border-bottom: 1px solid var(--awd-border-subtle);
}

.turn-row:last-child .artifact-wrapper {
    border-bottom: none;
}

/* ---- 审批卡（需要用户点按的 task_list/plan/implementation_plan draft） ----
   与普通过程卡/已确认的产出卡明显区分：独立卡片 + 留白 + 强调边框 + 顶部色条 +
   「待确认」标识，一眼能看出这里需要点按，不再被夹在执行过程和正文之间漏看。 */
.artifact-wrapper.artifact-wrapper--approval {
  border-bottom: none;
  margin: 10px 12px 12px;
  border: 1.5px solid var(--awd-mint); /* Mint Green */
  border-radius: var(--awd-radius-dialog);
  overflow: hidden;
  box-shadow: var(--awd-shadow-sm);
}

/* 顶部色条：森林绿→薄荷绿，视觉上先声夺人 */
.artifact-wrapper--approval::before {
  content: '';
  display: block;
  height: 4px;
  background: linear-gradient(90deg, var(--awd-accent), var(--awd-mint));
}

.approval-flag {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 9px 16px 0;
  background: var(--awd-surface);
}

.approval-flag-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--awd-mint); /* Mint Green */
  flex-shrink: 0;
}

.approval-flag-text {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 700;
  color: var(--awd-accent-text); /* Forest Green */
  letter-spacing: 0.3px;
}

.bubble-error-notice { margin-top: 8px; margin-bottom: 0; }
.stop-notice, .amount-note, .answered-model {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  padding: 2px 4px 0;
  margin-top: 8px;
  margin-bottom: 0;
}
.amount-note { white-space: pre-line; }

.main-content {
  padding: 0;
  font-size: var(--awd-font-size-body);
  line-height: 1.7;
  color: var(--awd-text); /* Gray-Dark */
}

/* 气泡底部操作条：复制 / 重新生成 / 用到文档，横排在一行 */
.vault-sources {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin: 2px 0 6px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
}

.file-basis {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 2px 10px;
  margin: 2px 0 6px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
}

.file-basis-label,
.file-basis-count {
  color: var(--awd-text-3);
}

.file-basis-name,
.file-basis-more {
  color: var(--awd-text-2);
  cursor: pointer;
  overflow-wrap: anywhere;
  border-bottom: 1px dotted currentColor;
}

.file-basis-name:hover,
.file-basis-more:hover,
.file-basis-name:focus-visible,
.file-basis-more:focus-visible {
  color: var(--awd-accent-text);
}

.vault-sources-icon {
  flex-shrink: 0;
  color: var(--awd-accent-text);
}

/* 回答正文里的 [[笔记名]] 引用（MarkdownPreview 的 v-html 内容） */
.main-content :deep(a.vault-link) {
  color: var(--awd-accent-text);
  text-decoration: none;
  border-bottom: 1px dashed currentColor;
}

.vault-source-chip {
  font: inherit;
  padding: 2px 8px;
  border-radius: var(--awd-radius-sm);
  border: 1px solid var(--awd-border);
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  cursor: pointer;
}

.vault-source-chip:hover {
  border-color: var(--awd-mint);
}

.bubble-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.message-actions {
  position: relative;
  display: flex;
  padding: 0;
  margin-top: 0;
}

.msg-act-trigger {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: var(--awd-panel-fs);
  padding: 3px 10px;
  border-radius: var(--awd-radius-sm);
  border: 1px solid var(--awd-border);
  color: var(--awd-text-2);
  background: var(--awd-surface);
  cursor: pointer;
  transition: all 0.2s;
  user-select: none;
}

.msg-act-trigger:hover, .msg-act-trigger.active {
  border-color: var(--awd-mint);
  color: var(--awd-accent-text);
  background: var(--awd-accent-soft);
}

.msg-act-menu {
  position: fixed; /* coordinates from placeActMenu: escapes the answer's overflow:hidden wrapper */
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-md);
  padding: 4px;
  z-index: 99;
  min-width: 140px;
}


.msg-act-item {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  padding: 6px 10px;
  border-radius: var(--awd-radius-sm);
  cursor: pointer;
  white-space: nowrap;
}

.msg-act-item:hover {
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
}

.msg-act-mask {
  position: fixed;
  inset: 0;
  z-index: 98;
  background: transparent;
}

.stream-title { color: var(--awd-text-2); font-size: var(--awd-font-size-body); }
.activity-summary, .turn-work {
  display: flex; align-items: center; gap: 8px; max-width: 100%;
  border: 0; background: transparent; padding: 0; margin: 0;
  color: var(--awd-text-2); font: inherit; font-size: var(--awd-panel-fs); line-height: 1.6;
  text-align: left; cursor: pointer; overflow-wrap: anywhere;
}
.activity-summary::after, .turn-work::after { border: 0; }
.activity-summary:hover, .turn-work:hover { color: var(--awd-text); }
.activity-summary:focus-visible, .turn-work:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: 4px; border-radius: var(--awd-radius-sm); }
.activity-summary.has-error, .turn-work.has-error { color: var(--awd-danger); }
/* 合成的那句由几个小写开头的短语拼成，句首在这里转大写 */
.activity-summary > span:first-child::first-letter, .turn-work > span:first-child::first-letter { text-transform: uppercase; }
.activity-chevron { display: inline-block; transition: transform .18s; font-size: var(--awd-font-size-title); }
.activity-chevron.open { transform: rotate(90deg); }
.activity-summary.is-working > span:first-child { animation: activity-breathe 1.8s ease-in-out infinite; }
@keyframes activity-breathe { 50% { opacity: .5; } }
@media (prefers-reduced-motion: reduce) { .activity-summary.is-working > span:first-child { animation: none; } .activity-chevron { transition: none; } }
.activity-details { margin: 8px 0 0 3px; padding-left: 12px; border-left: 1px solid var(--awd-border); }
.activity-details :deep(.process-card) { border: 0; background: transparent; box-shadow: none; }
.activity-details :deep(.process-header) { background: transparent; padding-left: 0; }
.activity-details :deep(.title), .activity-details :deep(.step-text) { color: var(--awd-text-2); font-weight: 400; }
.activity-details :deep(.todo-progress-card) { margin: 0; border: 0; background: transparent; }
.activity-details :deep(.todo-header) { background: transparent; }

.main-content:deep(p) {
  margin: 0 0 8px 0;
}

.main-content:deep(p:last-child) {
  margin-bottom: 0;
}

.main-content:deep(ul), .main-content:deep(ol) {
  /* margin: 8px 0; */
  padding-left: 20px;
}

/* Inline Code Style - Mint Green Tint */
.main-content:deep(code) {
  background: var(--awd-accent-soft); /* Subtle Mint Green Tint */
  padding: 2px 5px;
  border-radius: var(--awd-radius-sm);
  font-size: 85%;
  color: var(--awd-accent-text); /* Forest Green */
  font-family: ui-monospace, SFMono-Regular, SF Mono, Menlo, Consolas, Liberation Mono, monospace;
}

/* Block Code Style */
.main-content:deep(pre) {
  background: var(--awd-bg); /* Gray-Pale */
  padding: 16px;
  border-radius: var(--awd-radius-dialog);
  overflow-x: auto;
  border: 1px solid var(--awd-border);
  font-size: var(--awd-font-size-body);
  margin: 12px 0;
}

.main-content:deep(pre code) {
  background: transparent;
  color: inherit;
  padding: 0;
}

/* Override MarkdownPreview default padding in main-content */
.main-content :deep(.markdown-preview) {
  padding: 0 !important;
  background: transparent !important;
  min-height: auto;
  height: auto;
  margin: 0;
  overflow: visible;
}

.main-content :deep(.markdown-body) {
  font-size: var(--awd-font-size-body);
  line-height: 1.7;
  margin: 0;
  padding: 0;
  color: var(--awd-text);
}

/* Headings */
.main-content :deep(.markdown-body h1),
.main-content :deep(.markdown-body h2),
.main-content :deep(.markdown-body h3) {
  margin-top: 14px !important;
  margin-bottom: 8px !important;
  font-weight: 600;
  color: var(--awd-text);
}

/* 定位条跳过来之后的短暂高亮（ChatInterface.jumpToAttention 挂/摘这个 class）。
   样式留在本文件：带 data-chat-attention 的两处（审批卡外壳、QuestionCard 根节点）
   都由本组件模板渲染，父组件的 scoped 选择器匹配不到它们。 */
.chat-attention-flash {
  border-radius: var(--awd-radius-dialog);
  box-shadow: 0 0 0 2px var(--awd-warning);
  animation: awd-attention-flash 1.4s ease-out;
}
@keyframes awd-attention-flash {
  from { box-shadow: 0 0 0 6px var(--awd-warning-soft), 0 0 0 2px var(--awd-warning); }
  to { box-shadow: 0 0 0 2px var(--awd-warning); }
}
@media (prefers-reduced-motion: reduce) {
  .chat-attention-flash { animation: none; }
}
@media (pointer: coarse) {
  .turn-file, .turn-edit { min-height: var(--awd-control-height-touch); }
  .turn-file-toggle { width: var(--awd-control-height-touch); height: var(--awd-control-height-touch); }
}
.bubble-consent-card {
  margin-top: var(--awd-space-2);
}
/* 没有阅读标签页可开时（如全局对话），法规原文就地展开 */
.legal-inline-reader {
  margin-top: var(--awd-space-2);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
  overflow: hidden;
}
.legal-inline-reader > summary {
  padding: var(--awd-space-2) var(--awd-space-3);
  color: var(--awd-text-2); font-size: var(--awd-panel-fs); line-height: 1.6;
  cursor: pointer; overflow-wrap: anywhere;
}
.legal-inline-reader > summary:hover { color: var(--awd-text); }
.legal-inline-reader > summary:focus-visible { outline: 2px solid var(--awd-accent); outline-offset: -2px; }
.legal-inline-reader[open] > summary { border-bottom: 1px solid var(--awd-border); }
.legal-inline-reader > .legal-reference-pane { height: auto; max-height: min(70vh, 640px); }
</style>
