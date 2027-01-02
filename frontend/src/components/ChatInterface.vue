<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="chat-interface" :class="{ 'is-empty': bubbles.length === 0 && !isStreaming, 'is-opening': conversationOpening, 'in-pane': !!pane }">

    <view v-if="contextFiles.length > 10 || contextFiles.some(file => file.isDir)" class="attachment-status" role="status">
      <text>{{ $t('chat.attachmentBatchHint') }}</text>
    </view>
    <view v-if="contextProgress && isStreaming && !conversationOpening" class="attachment-status" role="status" aria-live="polite">
      <text>{{ $t('chat.contextPreparingProgress', contextProgress) }}</text>
      <text v-if="contextProgress.name">{{ contextProgress.name }}</text>
      <button type="button" @click="handleAbort">{{ $t('chat.cancel') }}</button>
    </view>
    <view v-if="saveWaiting && isStreaming && !conversationOpening" class="attachment-status" role="status" aria-live="polite">
      <text>{{ $t('chat.saveWaiting') }}</text>
    </view>
    <view v-if="importBatch" class="attachment-status" role="status" aria-live="polite">
      <text v-if="importBatch.running || importScanning">{{ $t('chat.attachmentBatchHint') }}</text>
      <text v-if="importScanning">{{ $t('chat.attachmentScanning', { count: importBatch.items.length }) }}</text>
      <text v-else-if="importBatch.scanIncomplete">{{ $t('chat.attachmentScanIncomplete', { count: importBatch.items.length }) }}</text>
      <text v-else-if="importSkipped > 0">{{ $t('chat.attachmentImportPartial', { count: importFileCount, skipped: importSkipped }) }}</text>
      <text v-else>{{ $t('chat.attachmentImportProgress', { completed: importBatch.completed, total: importBatch.items.length }) }}</text>
      <text v-if="importBatch.current">{{ importBatch.current }}</text>
      <text v-if="importBatch.uncertain">{{ $t('chat.attachmentImportUncertain') }}</text>
      <text v-for="item in importBatch.items.filter(item => item.state === 'failed' && item.dropCode)" :key="item.relativePath || item.name">{{ item.name }}: {{ $t('fileTree.' + item.dropCode) }}</text>
      <text v-if="!importBatch.uncertain && !importBatch.scanIncomplete && (importFailed || importBatch.cancelled)">{{ $t('chat.attachmentImportPaused') }}</text>
      <button v-if="importBatch.running || importScanning" type="button" @click="cancelImport">{{ $t('chat.cancel') }}</button>
      <button v-else-if="importRemaining" type="button" @click="runPendingImports">{{ $t('chat.attachmentRetryRemaining', { count: importRemaining }) }}</button>
      <button v-if="!importBatch.running && !importScanning" type="button" @click="importBatch = null">{{ $t('common.close') }}</button>
    </view>
    <!-- Upload File Modal (reused from FileTree pattern) -->
    <view v-awd-modal="cancelUpload" v-if="showUploadDialog" class="awd-dialog-mask awd-scrim" @tap="cancelUpload">
      <view class="awd-dialog awd-dialog-large" @tap.stop>
        <view class="awd-dialog-header">
          <view class="header-row">
            <text class="awd-dialog-title">{{ $t('chat.uploadFileTitle') }}</text>
            <text class="awd-dialog-subtitle">{{ $t('chat.uploadFileSubtitle') }}</text>
          </view>
          <!-- 两个来源：传一份新的 / 从项目里挑一份已有的（dev-board#794 K15 ③） -->
          <view class="pick-tabs" role="tablist">
            <view class="pick-tab" :class="{ active: uploadTab === 'local' }" role="tab" tabindex="0"
                  :aria-selected="uploadTab === 'local' ? 'true' : 'false'"
                  @tap="uploadTab = 'local'"
                  @keydown.enter="onOptionKey($event, () => (uploadTab = 'local'))"
                  @keydown.space="onOptionKey($event, () => (uploadTab = 'local'))">
              {{ $t('chat.uploadTabLocal') }}
            </view>
            <view class="pick-tab" :class="{ active: uploadTab === 'project' }" role="tab" tabindex="0"
                  :aria-selected="uploadTab === 'project' ? 'true' : 'false'"
                  @tap="uploadTab = 'project'"
                  @keydown.enter="onOptionKey($event, () => (uploadTab = 'project'))"
                  @keydown.space="onOptionKey($event, () => (uploadTab = 'project'))">
              {{ $t('chat.uploadTabProject') }}
            </view>
          </view>
        </view>
        <view v-if="uploadTab === 'project'" class="awd-dialog-body">
          <input class="pick-search" type="text" :maxlength="-1"
                 :placeholder="$t('chat.projectPickPlaceholder')"
                 :value="projectPickQuery" @input="onProjectPickInput" />
          <scroll-view v-if="projectPickMatches.length" class="pick-list" scroll-y>
            <view v-for="item in projectPickMatches" :key="item.id" class="pick-row"
                  :class="{ picked: isPicked(item) }" role="option"
                  :aria-selected="isPicked(item) ? 'true' : 'false'" tabindex="0"
                  @tap="pickProjectFile(item)"
                  @keydown.enter="onOptionKey($event, () => pickProjectFile(item))"
                  @keydown.space="onOptionKey($event, () => pickProjectFile(item))">
              <image class="pick-icon" :src="item.isDir ? '/static/folder-closed.png' : '/static/document.png'" mode="aspectFit" />
              <text class="pick-name">{{ item.name }}</text>
              <text v-if="item.dirLabel" class="pick-path">{{ item.dirLabel }}</text>
              <text v-if="isPicked(item)" class="pick-done">{{ $t('chat.projectPickAdded') }}</text>
            </view>
          </scroll-view>
          <view v-else class="pick-empty">
            <text>{{ projectPickQuery ? $t('files.noMatchingFiles') : $t('chat.projectPickEmpty') }}</text>
          </view>
        </view>
        <view v-else class="awd-dialog-body">
          <view class="form-group">
            <text class="form-label">{{ $t('chat.uploadLocation') }}</text>
            <view class="awd-field clickable" @tap="openFolderSelector">
              <image src="/static/folder-closed.png" class="field-icon-img" mode="aspectFit" />
              <text class="field-value">
                {{ selectedUploadParent ? getFolderPath(selectedUploadParent) : $t('chat.rootFolder') }}
              </text>
            </view>
          </view>

          <!-- H5 Folder Upload -->
          <!-- #ifdef H5 -->
          <view class="form-group">
            <text class="form-label">{{ $t('chat.uploadFolder') }}</text>
            <view class="awd-field clickable" @tap="triggerFolderUploadInput">
               <view v-if="isFolderUpload && uploadSelectedFiles.length > 0" class="field-content-row">
                  <text class="field-value">{{ $t('chat.filesSelected', { count: uploadSelectedFiles.length }, uploadSelectedFiles.length) }}</text>
               </view>
               <view v-else>
                  <text class="field-placeholder">{{ $t('chat.clickSelectFolder') }}</text>
               </view>
            </view>
          </view>
          <!-- #endif -->

          <view class="form-group">
            <text class="form-label">{{ $t('chat.uploadFileTitle') }}</text>
            <view class="awd-field clickable" @tap="selectFilesForUpload">
              <view v-if="uploadSelectedFiles.length === 0 || isFolderUpload">
                <text class="field-placeholder">{{ $t('chat.selectFilesMulti') }}</text>
              </view>
              <view v-else class="selected-files-list">
                <text v-for="(file, index) in uploadSelectedFiles" :key="index" class="selected-file-tag">
                  {{ file.name }}
                </text>
              </view>
            </view>
          </view>
        </view>
        <view class="awd-dialog-footer">
          <view v-if="uploadTab === 'project'" class="awd-btn awd-btn-primary" @tap="cancelUpload">{{ $t('chat.projectPickDone') }}</view>
          <template v-else>
            <view class="awd-btn awd-btn-secondary" @tap="cancelUpload">{{ $t('chat.cancel') }}</view>
            <view
              class="awd-btn awd-btn-primary"
              :class="{ disabled: !uploadSelectedFiles.length }"
              @tap="uploadSelectedFiles.length ? confirmUploadAndAddContext() : null"
            >
              {{ $t('chat.confirmUpload') }}
            </view>
          </template>
        </view>
      </view>
    </view>

    <!-- Folder Selector Popup (Nested) - Matching FileTree design -->
    <view v-awd-modal="() => (showFolderSelector = false)" v-if="showFolderSelector" class="awd-dialog-mask awd-scrim" style="z-index: 3000;" @tap="showFolderSelector = false">
      <view class="awd-dialog" @tap.stop>
        <view class="awd-dialog-header">
          <view class="header-row folder-selector-header">
            <text class="awd-dialog-title">{{ $t('chat.selectFolderTitle') }}</text>
            <view class="new-folder-btn" @tap="handleSelectorCreateFolder">
              <text class="btn-plus">+</text>
              <text>{{ $t('chat.newFolder') }}</text>
            </view>
          </view>
        </view>
        <view class="awd-dialog-body scrollable-body">
          <view
            class="folder-tree-item root"
            :class="{ active: tempSelectedParent === null }"
            @tap="selectUploadParent(null)"
          >
            <view class="tree-expand-icon-wrapper" @tap.stop="toggleFolderSelectorExpand('root')">
              <image
                class="tree-expand-icon-img"
                :src="folderSelectorExpanded['root'] !== false ? '/static/down.png' : '/static/right.png'"
                mode="aspectFit"
              />
            </view>
            <image
              :src="folderSelectorExpanded['root'] !== false ? '/static/folder-opened.png' : '/static/folder-closed.png'"
              class="folder-icon-img"
              :class="{ 'is-opened': folderSelectorExpanded['root'] !== false }"
              style="margin-right: 8px;"
              mode="aspectFit"
            />
            <text class="folder-name">{{ $t('chat.rootFolder') }}</text>
          </view>

          <view
            v-for="folder in folderTree"
            :key="folder.id"
            class="folder-tree-item"
            :class="{ active: tempSelectedParent === folder.id }"
            @tap="selectUploadParent(folder.id)"
          >
            <view class="indent" :style="{ width: (folder.level * 20) + 'px' }"></view>
            <view class="tree-expand-icon-wrapper" @tap.stop="toggleFolderSelectorExpand(folder.id)">
              <image
                class="tree-expand-icon-img"
                :src="folderSelectorExpanded[String(folder.id)] === true ? '/static/down.png' : '/static/right.png'"
                mode="aspectFit"
              />
            </view>
            <image
              :src="folderSelectorExpanded[String(folder.id)] === true ? '/static/folder-opened.png' : '/static/folder-closed.png'"
              class="folder-icon-img"
              :class="{ 'is-opened': folderSelectorExpanded[String(folder.id)] === true }"
              mode="aspectFit"
            />
            <text class="folder-name">{{ folder.name }}</text>
          </view>
          <view v-if="folderTree.length === 0" class="empty-tip">{{ $t('chat.noOtherFolders') }}</view>
        </view>
        <view class="awd-dialog-footer">
          <view class="awd-btn awd-btn-secondary" @tap="showFolderSelector = false">{{ $t('chat.cancel') }}</view>
          <view class="awd-btn awd-btn-primary" @tap="confirmFolderSelection">{{ $t('chat.confirm') }}</view>
        </view>
      </view>
    </view>

    <!-- Rollback Confirmation Dialog -->
    <view v-awd-modal="cancelRollback" v-if="showRollbackDialog && !conversationOpening" class="awd-dialog-mask awd-scrim" style="z-index: 3100;" @tap="cancelRollback">
      <view class="awd-dialog" @tap.stop>
        <view class="awd-dialog-header warning-header">
          <text class="awd-dialog-title warning-title">{{ rollbackResend ? $t('chat.regenerateConfirmTitle') : $t('chat.rollbackConfirmTitle') }}</text>
        </view>
        <view class="awd-dialog-body">
          <view class="rollback-warning-content">
            <text class="warning-text">{{ rollbackResend ? $t('chat.regenerateWarning') : $t('chat.rollbackWarning') }}</text>
            <!-- 存档说明对两种用法都成立：重新生成走的就是这条截断通道（dev-board#790） -->
            <text class="warning-text rollback-archive-note">{{ $t('chat.rollbackArchiveNote') }}</text>
            <view class="doc-tip-box">
              <svg class="doc-tip-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                <path d="M12 3a6 6 0 0 0-3.5 10.9V17h7v-3.1A6 6 0 0 0 12 3Z" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
                <path d="M10 20h4" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" />
              </svg>
              <view class="doc-tip-text">
                <text>{{ $t('chat.rollbackDocTip') }}</text>
                <text class="doc-link-text">{{ $t('chat.rollbackDocTipLink') }}</text>
              </view>
            </view>
            <view class="rollback-preview">
              <text class="preview-label">{{ rollbackResend ? $t('chat.regeneratePreviewLabel') : $t('chat.rollbackPreviewLabel') }}</text>
              <text class="preview-content">"{{ truncateName(rollbackTargetContent, 50) }}"</text>
            </view>
          </view>
        </view>
        <view class="awd-dialog-footer">
          <view class="awd-btn awd-btn-secondary" @tap="cancelRollback">{{ $t('chat.cancel') }}</view>
          <view class="awd-btn awd-btn-danger" data-rollback-confirm @tap="confirmRollback">{{ rollbackResend ? $t('chat.regenerateConfirmTitle') : $t('chat.rollbackConfirmTitle') }}</view>
        </view>
      </view>
    </view>

    <!-- PPT Config Dialog -->
    <view v-awd-modal="cancelPptConfig" v-if="showPptConfigDialog && !conversationOpening" class="awd-dialog-mask awd-scrim" style="z-index: 3200;" @tap="cancelPptConfig">
      <view class="awd-dialog" @tap.stop>
        <view class="awd-dialog-header">
           <text class="awd-dialog-title">{{ $t('chat.pptConfigTitle') }}</text>
        </view>
        <view class="awd-dialog-body">
           <view class="ppt-config-section">
              <text class="section-title">{{ $t('chat.pptSelectFormat') }}</text>

              <!-- Option 1: Editable (Beta) -->
              <view class="ppt-option-card"
                   :class="{ active: pptExportEditable === true }"
                   @tap="pptExportEditable = true">
                 <view class="option-header">
                    <svg class="option-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                       <path d="M4 20h4L19 9a2.8 2.8 0 0 0-4-4L4 16v4Z" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
                       <path d="M14.5 5.5 18.5 9.5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" />
                    </svg>
                    <text class="option-name">{{ $t('chat.pptEditableName') }}</text>
                    <text v-if="pptExportEditable === true" class="check-mark">✔</text>
                 </view>
                 <view class="option-desc">
                    {{ $t('chat.pptEditableDesc') }}
                    <text class="warning-text">{{ $t('chat.pptEditableWarn') }}</text>
                 </view>
              </view>

              <!-- Option 2: Image (Stable) -->
              <view class="ppt-option-card"
                   :class="{ active: pptExportEditable === false }"
                   @tap="pptExportEditable = false">
                 <view class="option-header">
                    <svg class="option-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
                       <path d="M4 5h16v14H4z" stroke="currentColor" stroke-width="1.6" stroke-linejoin="round" />
                       <path d="m4 16 4.5-4.5 3 3L15 11l5 5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" />
                       <path d="M9 9.5h.01" stroke="currentColor" stroke-width="2" stroke-linecap="round" />
                    </svg>
                    <text class="option-name">{{ $t('chat.pptImageName') }}</text>
                    <text v-if="pptExportEditable === false" class="check-mark">✔</text>
                 </view>
                 <view class="option-desc">
                    {{ $t('chat.pptImageDesc') }}
                    <text class="highlight-text">{{ $t('chat.pptImageHighlight') }}</text>
                 </view>
              </view>
           </view>
        </view>
        <view class="awd-dialog-footer">
           <view class="awd-btn awd-btn-secondary" @tap="cancelPptConfig">{{ $t('chat.cancel') }}</view>
           <view class="awd-btn awd-btn-primary" @tap="confirmPptGeneration">{{ $t('chat.pptStart') }}</view>
        </view>
      </view>
    </view>

    <!-- "Official AI this once" was approved but the cross-border consent is missing: ask here, then send the same request again -->
    <view v-awd-modal="declineImageConsent" v-if="imageConsentDialog && !conversationOpening" class="awd-dialog-mask" style="z-index: 3250;" @tap="declineImageConsent">
      <view class="awd-dialog" role="dialog" aria-modal="true" @tap.stop>
        <view class="awd-dialog-body">
          <CrossBorderConsentCard bare @accepted="acceptImageConsent" />
        </view>
        <view class="awd-dialog-footer">
          <button class="awd-btn awd-btn-secondary" @tap="declineImageConsent">{{ $t('onboarding.unlock.consentLater') }}</button>
        </view>
      </view>
    </view>

    <!-- Official AI one-time image confirmation modal for retrying missing PPT slides (INTERFACE.md §7.4) -->
    <view
      v-awd-modal="cancelOfficialImageRetry"
      v-if="officialImageRetryDialog && !conversationOpening"
      class="awd-dialog-mask"
      style="z-index: 3250;"
      @tap="cancelOfficialImageRetry"
      @keydown.esc.stop.prevent="cancelOfficialImageRetry"
    >
      <view class="awd-dialog official-image-retry-dialog" role="dialog" aria-modal="true" @tap.stop>
        <view class="awd-dialog-header">
          <text class="awd-dialog-title">{{ $t('chat.officialImageRetryTitle') }}</text>
        </view>
        <view class="awd-dialog-body">
          <text class="official-image-retry-body">
            {{ $t('chat.officialImageRetryBody', { provider: officialImageRetryDialog.providerName }) }}
          </text>
          <view class="official-image-retry-options" role="group">
            <button
              type="button"
              class="official-image-opt"
              data-official-image-action="use-once"
              @click="confirmOfficialImageRetry"
            >
              <text class="official-image-opt-label">{{ $t('chat.officialImageUseOnceLabel') }}</text>
              <text class="official-image-opt-desc">{{ $t('chat.officialImageUseOnceDesc') }}</text>
            </button>
            <button
              type="button"
              class="official-image-opt"
              data-official-image-action="switch-account"
              @click="switchAccountFromOfficialImageRetry"
            >
              <text class="official-image-opt-label">{{ $t('chat.officialImageSwitchLabel') }}</text>
              <text class="official-image-opt-desc">{{ $t('chat.officialImageSwitchDesc') }}</text>
            </button>
          </view>
        </view>
        <view class="awd-dialog-footer">
          <button
            ref="officialImageRetryCancelBtn"
            type="button"
            class="awd-btn awd-btn-secondary official-image-cancel-btn"
            data-official-image-action="cancel"
            @click="cancelOfficialImageRetry"
          >{{ $t('common.cancel') }}</button>
        </view>
      </view>
    </view>

    <!-- 1. Header Actions (Round-2 P1: clean two-row header so matter title is never crushed to 5 chars) -->
    <view class="chat-header">
       <view class="chat-header-title-row">
          <slot name="title">
          <view class="header-left">
             <text ref="projectNameEl" class="project-name-display" :title="projectNameOverflow ? chatHeaderTitle : null" @mouseenter="syncProjectNameOverflow">{{ chatHeaderTitle }}</text>
          </view>
          </slot>
          <view class="header-window-actions">
             <component :is="'button'" v-if="pane" type="button" class="icon-btn chat-split-btn" :disabled="!canSplit" :title="$t('workbench.firm.splitChat')" :aria-label="$t('workbench.firm.splitChat')" @click="$emit('split')">
                <svg class="btn-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path v-for="(d, i) in SPLIT_ICON" :key="i" :d="d" />
                </svg>
             </component>
             <view v-if="!pane" class="icon-btn" @tap="startNewChat" :title="$t('chat.newConversation')">
                <svg class="btn-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M12 5v14M5 12h14" />
                </svg>
             </view>
             <!-- Round-4 Bug #11: keep history clock icon cleanly in the top icon-actions group (not mixed beside 交办/记忆 text pills) -->
             <view v-if="!pane" class="icon-btn" @tap="$emit('toggle-history')" :title="$t('workbench.historyConversations')">
                <svg class="btn-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <circle cx="12" cy="12" r="9" />
                  <path d="M12 7v5l3 2" />
                </svg>
                <view v-if="historyBadge" class="conv-dot header-dot" :class="historyBadge"></view>
             </view>
             <!-- 「⋯」：工作方式、模型、编辑规则、高级设置都收在这里（dev-board#2460 方案 B） -->
             <view class="chat-more-anchor">
                <component :is="'button'" type="button" class="icon-btn chat-more-btn" :title="$t('chat.moreMenuTitle')" :aria-label="$t('chat.moreMenuTitle')"
                        :aria-expanded="showMoreMenu ? 'true' : 'false'" aria-haspopup="dialog" ref="moreBtn" @click="toggleMoreMenu">
                   <svg class="btn-svg" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                     <circle cx="5" cy="12" r="1.6" /><circle cx="12" cy="12" r="1.6" /><circle cx="19" cy="12" r="1.6" />
                   </svg>
                </component>
                <ChatMoreMenu v-if="showMoreMenu" :matter-options="!assistantMode" :links="moreLinks" @open-link="key => { showMoreMenu = false; $emit('open-link', key) }"
                   :mode-id="currentModeId" :local-only="isLocalOnlyProvider"
                   :model-name="currentModelName" :model-groups="modelGroups" :current-model-id="currentModelId"
                   :price-display="modelPriceDisplay" :network-region-basis="networkRegionBasis" :region-limited="modelsRegionLimited" :models-state="modelsState"
                   :suggestion-available="!!chatSuggestions.available" :suggestion-enabled="!!suggestionEnabled"
                   :decision-assist-enabled="!!decisionAssistEnabled" :decision-assist-available="decisionAssistAvailable"
                   :hide-decision-assist="hideDecisionAssist"
                   :initial-model-open="moreMenuModelOpen"
                   @close="closeMoreMenuByKey" @set-mode="setModeById" @select-model="selectModel" @retry-models="refreshChangedAiState"
                   @edit-rules="showMoreMenu = false; openBuiltinWorkflowEditor(contractReviewWorkflow, contractReviewWorkflow?.activeVersionId)"
                   @toggle-suggestion="chatSuggestions.toggle" @toggle-decision-assist="toggleDecisionAssist" />
             </view>
             <view v-if="!assistantMode && !pane" class="icon-btn" data-role="chat-close-btn" @tap="$emit('close')" :title="$t('common.close')">
                <svg class="btn-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M18 6L6 18M6 6l12 12" />
                </svg>
             </view>
          </view>
       </view>
       <view v-if="!assistantMode && !pane" class="chat-header-tools-row">
          <view class="header-actions">
             <!-- 交办（dev-board#2509）：仅桌面端、仅正式项目。带清晰悬停说明与运行状态点 -->
             <component :is="'button'" v-if="assignmentsAvailable" type="button" class="memory-header-btn chat-assign-btn"
                     :class="{ 'is-active-work': assignmentsRunning || !!assignmentsWaiting }"
                     :title="assignmentsWaiting && !assignmentsRunning ? assignmentsWaiting : $t('assignments.header.tooltip')"
                     :aria-description="assignmentsWaiting && !assignmentsRunning ? assignmentsWaiting : (assignmentsLabel.state || null)"
                     :aria-expanded="assignmentsOpen ? 'true' : 'false'" @click="$emit('toggle-assignments')">{{ assignmentsLabel.text }}<span v-if="assignmentsLabel.state" class="assign-state"> · {{ assignmentsLabel.state }}</span><view v-if="assignmentsRunning || assignmentsWaiting" class="conv-dot header-dot" :class="assignmentsRunning ? 'dot-running' : 'dot-waiting'" aria-hidden="true"></view></component>
             <view class="memory-header-btn" @tap="$emit('open-settings', { nav: 'memory' })">{{ $t('chat.memoryButton') }}</view>
          </view>
       </view>
    </view>

    <!-- Round-2 P0 / Round-4 Bug #3: compact two-line non-blocking running strip so rule title is never crushed to 新... -->
    <component :is="'button'" v-if="assignmentsAvailable && assignmentActivityBanner" type="button"
      class="assign-activity-strip" role="status" aria-live="polite"
      :title="assignmentActivityBanner.tooltip" @click="$emit('toggle-assignments')">
      <span class="assign-activity-row">
        <span class="assign-activity-dot" :class="assignmentActivityBanner.phase === 'running' ? 'is-running' : 'is-waiting'" aria-hidden="true"></span>
        <span class="assign-activity-text">{{ assignmentActivityBanner.text }}</span>
        <span v-if="assignmentActivityBanner.elapsed" class="assign-activity-elapsed">{{ assignmentActivityBanner.elapsed }}</span>
      </span>
      <span v-if="assignmentActivityBanner.sub" class="assign-activity-sub">{{ assignmentActivityBanner.sub }}</span>
    </component>

    <AwdLoadingBlock v-if="conversationOpening" class="conversation-opening" />

    <!-- Thinking, tools and replies stay in chronological order in the transcript.
         .message-area 是为钢琴键导航列加的定位层（dev-board#791）：滚动容器自己
         overflow 两层全裁，浮层只能挂在它外面。 -->
    <div v-if="bubbles.length > 0 || isStreaming" class="message-area" :inert="conversationOpening">
      <div
        class="message-list"
        ref="messageList"
        @scroll="handleHistoryScroll"
      >
      <view ref="messageContent" class="message-list-content">
        <view
          v-for="turn in chatTurns"
          :key="turn.key"
          v-memo="[turn, isStreaming, bubbles.length, reviewRunsVersion,
                   turn.user && turn.user.bubble.contentHtml,
                   turn.user && turn.user.bubble.content,
                   turn.user && turn.user.bubble.displayContent,
                   turn.user && turn.user.bubble.timestamp,
                   turn.user && turn.user.bubble.receiptState,
                   turn.user && turn.user.bubble.submissionMode,
                   turn.user && turn.user.bubble.wasPendingInbox,
                   turn.user && turn.user.bubble.dbMessageId,
                   turn.user && turn.user.bubble.clientRequestId,
                   turn.user && turn.user.bubble.images,
                   turn.user && turn.user.bubble.images && turn.user.bubble.images.length,
                   turn.user && turn.user.bubble.contextFiles,
                   turn.user && turn.user.bubble.contextFiles && turn.user.bubble.contextFiles.length,
                   turn.user && turn.user.bubble.contextNotices,
                   turn.user && turn.user.bubble.contextNotices && turn.user.bubble.contextNotices.length,
                   pptRetryMemo(turn)]"
          :data-turn-key="turn.key"
          class="conversation-turn"
        >
        <view
          v-for="{ bubble: msg, index } in (turn.user ? [turn.user, ...turn.assistants] : turn.assistants)"
          :key="msg.id || index"
          :data-message-index="index"
          class="message-row"
          :class="msg.role.toLowerCase()"
        >
          <!-- User Message -->
          <template v-if="msg.role === 'USER'">
          <div class="user-bubble" :class="{ 'is-unread': msg.receiptState === 'pending' }">
            <!-- Image Thumbnails (above message) -->
            <view v-if="msg.images && msg.images.length > 0" class="user-bubble-images">
               <image v-for="(img, idx) in msg.images" :key="idx" :src="img.path" mode="aspectFill" class="bubble-image-thumb" />
            </view>
            <!-- Content with inline file tags preserved at their original positions -->
            <!-- displayContent（契约 D）：点按钮产生的消息里，模型要的细节在 content，
                 用户气泡只显示那句人话；为空则回退 content，与今天行为完全一致。
                 contentHtml 仍优先——它只在用户手打输入那条路上存在（带内联文件标签）。 -->
            <div
              class="user-bubble-content"
              v-html="msg.contentHtml || escapeHtml(msg.displayContent || msg.content)"
            ></div>
            <!-- 历史里那一轮带过的附件（dev-board#793 K14 ④）。
                 只在没有 contentHtml 时渲染：手打输入那条路的附件是**内联标签**，
                 已经在正文里了，再挂一排就是显示两遍。历史回灌拿到的是纯 content，
                 附件清单来自 GET /api/ai/history 的 attachments。 -->
            <view v-if="!msg.contentHtml && msg.contextFiles && msg.contextFiles.length" class="bubble-attachments">
              <text v-for="(f, fi) in msg.contextFiles" :key="fi" class="bubble-attachment">{{ '@' + (f.name || f.id) }}</text>
            </view>
            <!-- 本轮附件的降级/截断/丢弃（dev-board#801 K21 ⑦）。
                 一行小字，不弹 toast——它说的是既成事实，不需要用户点确认；
                 历史回灌不重放（刷新后再弹一次只是噪音）。 -->
            <view v-if="shownContextNotices(msg.contextNotices).length" class="context-notices">
              <text v-for="(n, ni) in shownContextNotices(msg.contextNotices)" :key="ni" class="context-notice">{{ contextNoticeText(n) }}
                <text v-if="redactedCopyOf(n)" class="context-notice-action" role="link" tabindex="0"
                      @click="$emit('open-file', { name: redactedCopyOf(n).name, fileId: redactedCopyOf(n).id })"
                      @keydown.enter="$emit('open-file', { name: redactedCopyOf(n).name, fileId: redactedCopyOf(n).id })">{{ $t('fileTree.aiAccessOpenCopy', { name: redactedCopyOf(n).name }) }}</text>
                <text v-else-if="n.kind === 'ai_blocked_earlier'" class="context-notice-action" role="button" tabindex="0"
                      @click="startNewChat" @keydown.enter="startNewChat">{{ $t('chat.newConversation') }}</text>
                <text v-else-if="n.kind === 'local_only_withheld'" class="context-notice-action" role="button" tabindex="0"
                      @click="openAiAccountSettings('custom')" @keydown.enter="openAiAccountSettings('custom')">{{ $t('vault.localAiSetup') }}</text>
              </text>
            </view>
          </div>
            <div class="bubble-footer">
              <!-- 从此分叉（dev-board#779 K18，审查 D-06/F4）：非破坏。原对话一个字不动，
                   只把「到这条为止」复制成一条新对话并切过去。可用性判据与回退同源
                   （rollbackLocator），因为两者用的是同一套定位键。排在回退左边：
                   不销毁任何东西的那个动作应该先被读到。 -->
              <view v-if="!isStreaming && !assistantMode" class="branch-btn"
                    :class="{ 'is-disabled': !rollbackLocator(msg) }"
                    @tap.stop="branchFromMessage(msg)"
                    :title="rollbackLocator(msg) ? $t('chat.branchBtnTitle') : $t('chat.branchUnavailable')">
                 <!-- 内层沿用 rollback-icon-svg / rollback-text 两个类：两个键在 footer 里
                      是同一种视觉物件，另起一套一模一样的 CSS 只会多一处要同步的地方 -->
                 <div class="rollback-icon-svg">
                    <svg xmlns="http://www.w3.org/2000/svg" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round">
                        <line x1="6" y1="3" x2="6" y2="15"></line>
                        <circle cx="18" cy="6" r="3"></circle>
                        <circle cx="6" cy="18" r="3"></circle>
                        <path d="M18 9a9 9 0 0 1-9 9"></path>
                    </svg>
                 </div>
                 <text class="rollback-text">{{ $t('chat.branchBtn') }}</text>
              </view>
              <!-- Rollback Button -->
              <!-- 拿不到定位键（消息还没落库、也没有客户端幂等键）时置灰：点下去注定失败，
                   而那恰恰是最想用它的时刻——刚发现自己问错了（审查 D-02） -->
              <view v-if="!isStreaming" class="rollback-btn"
                    :class="{ 'is-disabled': !rollbackLocator(msg) }"
                    @tap.stop="openRollbackDialog(msg, index)"
                    :title="rollbackLocator(msg) ? $t('chat.rollbackBtnTitle') : $t('chat.rollbackUnavailable')">
                 <div class="rollback-icon-svg">
                    <svg xmlns="http://www.w3.org/2000/svg" width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round">
                        <path d="M9 14 4 9l5-5"></path>
                        <path d="M4 9h12a5 5 0 0 1 5 5v3"></path>
                    </svg>
                 </div>
                 <text class="rollback-text">{{ $t('chat.rollbackBtn') }}</text>
              </view>
              <!-- 送达状态（dev-board#779 K7②）：判据只从 receiptState / submissionMode 取，
                   不另起一份状态。AI 正在跑工具时插话，消息立刻以普通气泡出现，和一条
                   模型已经读过的消息长得一模一样——真正被读取要等到下一个工具边界。 -->
              <span v-if="receiptLabel(msg)" class="bubble-receipt" :class="{ 'is-pending': msg.receiptState === 'pending' }">{{ receiptLabel(msg) }}</span>
              <span v-if="msg.timestamp" class="bubble-timestamp user">{{ msg.timestamp }}</span>
            </div>
          </template>

          <!-- Assistant Message (Root Bubble) -->
          <div v-else-if="msg.role === 'ASSISTANT'" class="assistant-root-wrapper">
             <RootBubble
               :bubble="reviewBubbleView(turn, msg)"
               :conversation-id="currentConversationId"
               :user-message="turn.user?.bubble.content || ''"
               :start-file-id="turn.user?.bubble.openFileId"
               :is-latest="index === bubbles.length - 1"
               :review-states="reviewStates"
               :file-changes="filesForBubble(msg)"
               :file-actions="assistantMode"
               @file-action="$emit('file-action', $event)"
               :document-actions="!assistantMode && !otherMatter"
               @open-file="handleOpenFile"
               @open-artifact-tab="handleArtifactOpenTab"
               @approve="handleArtifactApprove"
               @open-review="handleArtifactOpenReview"
               @answer-question="handleQuestionAnswer"
               @message-action="$emit('message-action', { ...$event, conversationId: currentConversationId })"
               @regenerate="openRegenerateDialog(index)"
               @retry-failed="retryFailedTurn(index)"
               @continue-answer="continueAnswer(msg)"
               @consent-accepted="retryAfterConsent(index)" @consent-use-mainland="m => { switchToMainland(m); retryAfterConsent(index) }"
               @open-ai-settings="p => openAiAccountSettings(p)"
               @switch-account="() => openAiAccountSettings('')"
               @switch-model="openModelPicker"
               @stop-generation="handleAbort"
               @reading-interaction="followLatest = false"
             />
             <!-- 逐份核查表（dev-board#2460 方案 B 流程二）：这一轮跑过 review_files 就挂在最后一条回答下 -->
             <FileCheckTable v-if="fileCheckFor(turn, msg)" :table="fileCheckFor(turn, msg)" :can-open-tab="!!openFileCheckTab"
                             @open-tab="openFileCheckTab(fileCheckFor(turn, msg))"
                             @open-file="row => $emit('open-file', { name: row.name, fileId: row.fileId })"
                             @copy="copyToClipboard(fileCheckText(fileCheckFor(turn, msg)))" />
             <!-- 「审合同并修订」结果卡（dev-board#2460）：挂在这一轮最后一条回答下 -->
             <ReviewResultCard v-if="reviewCardFor(turn, msg)" v-bind="reviewCardFor(turn, msg)"
                               :busy="isStreaming || reviewActionBusy"
                               @adopt="i => adoptDecision(turn, i)" @keep="i => keepDecision(turn, i)"
                               @copy="copyDecisionsForClient(turn)" @export="openReviewExport(turn)"
                               @open-file="f => $emit('open-file', { name: f.name, fileId: f.id })" />
             <!-- PPT 生成出文件：「已创建：文件名」，点文件名打开 -->
             <view v-if="msg.pptFile" class="ppt-file-row">
                <text class="ppt-retry-note">{{ $t('chat.pptFileCreated') }}</text>
                <text class="ppt-file-link" role="link" tabindex="0"
                      @click="$emit('open-file', { name: msg.pptFile.fileName, fileId: msg.pptFile.fileId })"
                      @keydown.enter="$emit('open-file', { name: msg.pptFile.fileName, fileId: msg.pptFile.fileId })">{{ msg.pptFile.fileName || $t('chat.pptFileOpen') }}</text>
             </view>
             <!-- PPT 只做出一部分：只重新生成缺的页。出错原因写在这一行里，不用会被关掉的轻提示 -->
             <view v-if="msg.pptRetry" class="ppt-retry-row">
                <text v-if="msg.pptRetry.state === 'started'" class="ppt-retry-note">{{ $t('chat.pptRetryStarted') }}</text>
                <text v-else-if="msg.pptRetry.state === 'ended'" class="ppt-retry-note">{{ $t('chat.pptRetryEnded') }}</text>
                <text v-else class="ppt-retry-link" :class="{ 'is-running': msg.pptRetry.state === 'running' }" role="button" tabindex="0"
                      :aria-disabled="msg.pptRetry.state === 'running'"
                      @click="retryMissingPages(msg)" @keydown.enter="retryMissingPages(msg)">{{ msg.pptRetry.state === 'running' ? $t('chat.pptRetryRunning') : $t('chat.pptRetryMissing') }}</text>
                <text v-if="msg.pptRetry.error" class="ppt-retry-error">{{ $t('chat.pptRetryStartFailed', { message: msg.pptRetry.error }) }}</text>
             </view>
             <!-- 说了「以后都这样」：答完问一句要不要记（dev-board#2816）。只跟着最后一条，不进历史 -->
             <KeepAsk v-if="keepAsk && index === bubbles.length - 1 && !isStreaming" :ask="keepAsk"
                      @save="saveKeep" @skip="skipKeep" @undo="undoKeep" @view="viewKept" />
             <!-- 撤销本次 AI 修改（用户控制 3/4）：只挂在最后一条、改过文档且快照仍在的气泡下 -->
             <view v-if="showRunUndo(msg, index)" class="run-undo-row">
                <text v-if="runUndo.state === 'done'" class="run-undo-done">{{ $t('chat.undoRunDoneLabel') }}</text>
                <text v-else class="run-undo-link" :class="{ 'is-busy': runUndo.state === 'running' }"
                      :title="$t('chat.undoRunTitle')" @tap="handleUndoRun">{{ runUndo.state === 'running' ? $t('chat.undoRunRunning') : $t('chat.undoRun') }}</text>
             </view>
             <!-- <span v-if="msg.timestamp" class="bubble-timestamp assistant">{{ msg.timestamp }}</span> -->
          </div>
        </view>
      </view>
      </view>
      </div>
      <ChatTurnRail :turns="chatTurns" :active-key="activeTurnKey" @jump="handleTurnJump" />
      <ReviewExportDialog v-if="reviewExport.open" :names="reviewExport.names" :output="reviewExport.output" :source="reviewExport.source"
                          :pending="reviewExport.pending" :busy="reviewExport.busy" :error="reviewExport.error"
                          @close="reviewExport.open = false" @export="runReviewExport" />
    </div>
    <!-- 定位条住在消息列表与输入区之间的留白带里（dev-board#870）：原来是贴着列表底边的
         0 高度浮层，列表一往上滚按钮就压在过程卡/正文上。留白带常驻（有消息就在），
         按钮出现/消失不改列表高度——列表高度一变就会夹紧 scrollTop，反过来把
         followLatest 打回 false，按钮在「跟随/不跟随」之间来回闪。 -->
    <view v-if="bubbles.length" class="return-to-latest">
      <view v-if="attentionNotice || !followLatest" class="locator-row">
        <button v-if="attentionNotice" class="attention-locator" @click="jumpToAttention">{{ $t(attentionNotice.key, { n: attentionNotice.n }) }}</button>
        <button v-if="!followLatest" class="back-to-latest" @click="scrollToBottom">{{ $t(keepAsk && keepAsk.lines.length && keepAsk.state !== 'saved' ? 'chat.keepTitle' : 'chat.activityBackToLatest') }} ↓</button>
      </view>
    </view>

    <!-- 3. Integrated Empty & Input Layout -->
    <view v-if="bubbles.length === 0 && !isStreaming" class="empty-flow-container">
       <!-- Top: Welcome Text (between header and input) -->
       <!-- 第一屏问事情，不问工具（dev-board#2460 方案 B）：一句话 + 四个常用任务 + 一个输入框 -->
       <view class="empty-top-section">
          <slot name="home-lead"><text v-if="!assistantMode" class="welcome-text">{{ $t('chat.homeAsk') }}</text></slot>
          <ReviewTaskCard v-if="reviewTask.open" :file="reviewTask.file" :files="reviewTask.files" :parties="reviewTask.parties"
                          :parties-loading="reviewTask.partiesLoading" :hint-index="reviewTask.hintIndex" :output-name="reviewTask.outputName"
                          :busy="reviewTask.busy" :error="reviewTask.error" :blocked="isLocalOnlyProvider ? $t('chat.reviewNeedsCloud') : ''" :choice="reviewTask.choice"
                          @pick-file="pickReviewFile" @start="startReviewTask" @close="closeReviewTask" />
          <BatchScopeCard v-else-if="batchTask.open" :total="batchTask.total" :folder="batchTask.folder" :loading="batchTask.loading"
                          :busy="batchTask.busy" :error="batchTask.error" :initial-question="batchTask.question"
                          @start="startBatchTask" @close="closeBatchTask" />
          <!-- 助理对话（dev-board#2588）：三句开场，点了就发 -->
          <view v-else-if="assistantMode" class="home-tasks">
             <component :is="'button'" v-for="text in openers" :key="text" type="button" class="home-task" @click="sendOpener(text)">
                <text class="home-task-name">{{ text }}</text>
             </component>
          </view>
          <view v-else class="home-tasks">
             <component :is="'button'" v-for="task in homeTasks" :key="task.id" type="button"
                     class="home-task" :data-home-task="task.id"
                     @click="applyHomeTask(task)"
                     @contextmenu.prevent.stop="task.workflow && openBuiltinWorkflowContextMenu($event, task.workflow)">
                <text class="home-task-name">{{ task.title }}</text>
                <text class="home-task-desc">{{ task.desc }}</text>
             </component>
          </view>
       </view>

       <!-- 近期对话 -->
       <view v-if="recentHistory && recentHistory.length > 0" class="empty-bottom-section">
          <view class="recent-history-header">
             <text>{{ $t('chat.recentChats') }}</text>
             <text class="recent-history-all" role="button" @tap="$emit('toggle-history')">{{ $t('chat.recentChatsAll') }}</text>
          </view>
          <view class="recent-history">
             <view v-for="h in recentHistory" :key="h.id" class="history-item" @tap="$emit('load-history', h)">
                <view v-if="recentDotClass(h)" class="conv-dot" :class="recentDotClass(h)"></view>
                <text class="history-title">{{ cleanTitle(h.title) }}</text>
                <text class="history-time">{{ formatRelativeTime(h.updatedAt) }}</text>
             </view>
          </view>
       </view>

       <!-- Center: Input -->
       <view class="empty-middle-section">
          <text v-if="assistantMode && localModeNotice" class="input-images-note assistant-mode-note">{{ localModeNotice }}</text>
          <view v-if="modelsUnavailable" class="models-unavailable" :class="{ 'is-signin': modelsState === 'signin' }" :role="modelsState === 'signin' ? 'status' : 'alert'">
            <text>{{ $t(modelsState === 'signin' ? 'chat.modelsUnavailableSignin' : 'chat.modelsUnavailableFailed') }}</text>
            <component :is="'button'" type="button" class="models-unavailable-action" @click="modelsState === 'signin' ? signInForModels() : refreshChangedAiState()">{{ modelsState === 'signin' ? $t('welcome.signIn') : $t('common.retry') }}</component>
          </view>
          <CrossBorderConsentCard v-if="pendingModel" :key="pendingModel.id" class="composer-consent" can-switch :model-name="pendingModel.name" @accepted="usePendingModel" @use-mainland="switchToMainland" />
          <view class="input-card centered-style" :class="{ 'is-drop-target': dragActive }">
               <!-- Image Thumbnails Preview (top-left) -->
               <view v-if="pastedImages.length > 0" class="input-images-preview">
                  <view v-for="(img, index) in pastedImages" :key="index" class="preview-image-item">
                     <image v-if="img.path" :src="img.path" mode="aspectFill" class="preview-thumb" />
                     <text :title="$t('common.remove')" class="preview-remove" @tap="removePastedImage(index)">×</text>
                  </view>
               </view>
               <!-- 当前文档 chip（K14 ①）：看得见、摘得掉。摘掉只对这一轮生效 -->
               <view v-if="activeDocChip" class="active-doc-chip" :title="$t('chat.activeDocChipTitle')">
                  <text class="active-doc-label">{{ $t('chat.activeDocChipLabel') }}</text>
                  <text class="active-doc-name">{{ activeDocChip.name }}</text>
                  <text :title="$t('common.remove')" class="active-doc-remove" @tap.stop="dismissActiveDoc">×</text>
               </view>
               <!-- 当前文档选区 chip（dev-board#1430）：选中正文后自动浮出，可直接对选区提修订意见 -->
               <view v-if="activeSelectionChip" class="active-doc-chip active-selection-chip" :title="$t('chat.activeSelectionChipTitle')">
                  <text class="active-doc-label">{{ $t('chat.activeSelectionChipLabel') }}</text>
                  <text class="active-doc-name">{{ $t('chat.activeSelectionChipPreview', { text: activeSelectionChip.preview }) }}</text>
                  <text class="active-selection-count">{{ $t('chat.activeSelectionChipCount', { n: activeSelectionChip.length }) }}</text>
                  <text :title="$t('common.remove')" class="active-doc-remove" @tap.stop="dismissActiveSelection">×</text>
               </view>
               <!-- 「模型看不了图」常驻提示（K21 ⑨）：粘的、拖的图片都覆盖；能力未知一律不提示 -->
               <text v-if="visionNotice" class="input-images-note">{{ $t(visionNotice) }}</text>
               <!-- 上一轮带过的附件（虚线标签）会继续带上：常驻一句说清楚，不靠用户自己去悬停（BUG-19） -->
               <text v-if="carriedHintVisible" class="carried-attachment-hint">{{ $t('chat.carriedAttachmentHint') }}</text>
              <div
                ref="richInput"
                class="chat-input-rich"
                contenteditable="true"
                @input="handleRichInput"
                @paste="handlePaste"
                @keydown="handleInputKeydown"
                @click="handleInputClick"
                :data-placeholder="$t(assistantMode ? 'chat.inputPlaceholder' : 'chat.inputPlaceholderEmpty')"
              ></div>
              <!-- `@` 引用选择器（dev-board#794 K15）：浮在输入卡上沿 -->
              <MentionPicker v-if="mentionOpen" ref="mentionPicker" :files="mentionCandidates" :skills="mentionSkills"
                             :query="mentionQuery" :loading="mentionLoading" @select="chooseMentionFile" />
              <!-- Note: Context files are now shown as inline tags inside the rich input -->
              <!-- 本轮生效的 Skill：手动选的带 × 可移除，自动命中的新出现时闪一下 -->
              <view v-if="skillChips.length" class="skill-chip-row">
                 <view v-for="chip in skillChips" :key="chip.id"
                       class="skill-chip"
                       :class="{ auto: chip.source === 'auto', 'is-builtin': chip.builtinWorkflow, flash: chip.justActivated }">
                    <text class="skill-chip-name">{{ chip.builtinWorkflow ? $t('chat.builtinWorkflowChipPrefix', { name: chip.customVersion && chip.versionName ? `${chip.name} · ${chip.versionName}` : chip.name }) : chip.name }}</text>
                    <text :title="$t('common.remove')" v-if="chip.source === 'manual'" class="skill-chip-remove"
                          @tap.stop="removeSelectedSkill(chip.id)">×</text>
                 </view>
              </view>
              <view class="input-footer" :class="{ 'is-streaming': isStreaming }">
                 <view class="action-bar-left">
                    <view v-if="!assistantMode" class="icon-btn mini file-add-btn" @tap="triggerFileSelect" :title="$t('chat.uploadFileTitle')">
                   <svg class="plus-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>
                 </view>
                    <!-- 模式和模型收进了右上角「⋯」；非默认工作方式时留一枚可摘掉的标签，免得悄悄停在「只回答」里 -->
                    <view v-if="currentModeId !== 'AGENT'" class="mode-chip" :data-mode="currentModeId">
                       <text data-mode-chip-label>{{ currentModeId === 'PLAN' ? $t('chat.modeChipPlan') : $t('chat.modeChipAsk') }}</text>
                       <component :is="'button'" v-if="!isLocalOnlyProvider" type="button" class="mode-chip-remove" :title="$t('chat.modeChipReset')" :aria-label="$t('chat.modeChipReset')" @click.stop="setModeById('AGENT')">×</component>
                    </view>
                    <!-- Skill Selector：触发词自动匹配始终生效，这里是「额外主动加载」的多选入口 -->
                    <view v-if="!assistantMode" class="skill-selector" :class="{ pinned: selectedSkillIds.length > 0, muted: skillDisabledByMode }" :title="skillDisabledByMode ? $t('chat.skillAskDisabled') : $t('chat.skillDefaultTitle')" @tap="toggleSkillDropdown">
                       <svg class="skill-glyph-svg" viewBox="0 0 24 24" fill="none">
                          <path v-for="(d, gi) in ICONS.skill" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                       </svg>
                       <text v-if="selectedSkillIds.length && !skillDisabledByMode" class="skill-count">{{ selectedSkillIds.length }}</text>
                       <view v-if="showSkillDropdown" class="skill-dropdown down awd-float" role="listbox">
                          <view class="skill-builtin-section">
                             <view class="skill-builtin-head">
                                <text class="skill-builtin-title">{{ $t('chat.builtinWorkflowsHeader') }}</text>
                                <view class="skill-builtin-head-actions">
                                   <text class="skill-builtin-badge">{{ $t('chat.builtinWorkflowBadge') }}</text>
                                   <text class="skill-builtin-adv-link" @tap.stop="openBuiltinWorkflowEditor(builtinQuickWorkflows[0], builtinQuickWorkflows[0]?.activeVersionId)">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
                                </view>
                             </view>
                             <text class="skill-builtin-sub">{{ $t('chat.builtinWorkflowsSub') }}</text>
                             <view class="skill-builtin-pills">
                                <view v-for="bw in builtinQuickWorkflows" :key="bw.id"
                                      class="skill-builtin-pill" :data-bw-pill="bw.id"
                                      :class="{ 'is-custom': !bw.activeIsSystemDefault }"
                                      :title="$t('chat.builtinWorkflowRightClickHint')"
                                      @tap.stop="applyBuiltinWorkflow(bw)"
                                      @contextmenu.prevent.stop="openBuiltinWorkflowContextMenu($event, bw)">
                                   <text class="skill-builtin-pill-label">{{ bw.activeIsSystemDefault ? bw.title : `${bw.title} · ${bw.activeVersionName}` }}</text>
                                   <text :title="$t('chat.builtinWorkflowRightClickHint')" class="skill-builtin-pill-more" :data-bw-actions="bw.id" @tap.stop="openBuiltinWorkflowContextMenu($event, bw)" @click.stop="openBuiltinWorkflowContextMenu($event, bw)">⋯</text>
                                </view>
                             </view>
                          </view>
                          <view class="skill-divider"></view>
                          <view class="skill-dropdown-head">
                             <text class="skill-dropdown-title">{{ $t('chat.skillPickerTitle') }}</text>
                             <text class="skill-dropdown-hint">{{ skillDisabledByMode ? $t('chat.skillAskDisabled') : $t('chat.skillPickerHint') }}</text>
                          </view>
                          <view v-if="availableSkills.length" class="skill-divider"></view>
                          <view v-for="s in availableSkills" :key="s.id"
                                class="skill-option"
                                :class="{ active: selectedSkillIds.includes(s.id), muted: skillDisabledByMode }"
                                role="option" tabindex="0" :aria-selected="selectedSkillIds.includes(s.id) ? 'true' : 'false'"
                                @keydown.enter.stop="onOptionKey($event, () => (skillDisabledByMode ? null : toggleSkillSelection(s.id)))"
                                @keydown.space.stop="onOptionKey($event, () => (skillDisabledByMode ? null : toggleSkillSelection(s.id)))"
                                @tap.stop="skillDisabledByMode ? null : toggleSkillSelection(s.id)">
                             <text class="skill-check">{{ selectedSkillIds.includes(s.id) ? '✓' : '' }}</text>
                             <view class="skill-option-text">
                                <text class="skill-option-name">{{ skillDisplayName(s) }}</text>
                                <text v-if="s.sourcePluginId" class="skill-option-desc">{{ $t('market.fromPluginTag') }}</text>
                                <text class="skill-option-desc">{{ s.activationMode === 'manual' ? $t('chat.skillManualOnly') : (s.triggers || []).join(' / ') || $t('chat.skillNoTriggers') }}</text>
                             </view>
                          </view>
                          <view v-if="!availableSkills.length" class="skill-empty">{{ $t('chat.skillNoneInstalled') }}</view>
                          <view class="skill-divider"></view>
                          <view class="skill-manage" @tap.stop="goToSkillManagement">{{ $t('chat.skillManage') }}</view>
                          <view class="skill-manage" @tap.stop="goToMcpManagement">{{ $t('mcp.title') }}</view>
                       </view>
                    </view>
                 </view>
                 <view class="composer-actions">
                    <text v-if="conversationOpening" class="opening-hint" role="status">{{ $t('chat.openingHint') }}</text>
                    <view v-if="isStreaming && inputPrompt.trim() && !conversationOpening" class="follow-mode" @tap="toggleFollowUpMode">
                       {{ followUpMode === 'steer' ? $t('chat.followUpSteer') : $t('chat.followUpQueue') }}
                    </view>
                    <view v-if="isStreaming && inputPrompt.trim() && !conversationOpening" class="alternate-send" @tap="handleSubmit(followUpMode === 'steer' ? 'queue' : 'steer')">
                       {{ followUpMode === 'steer' ? $t('chat.queueInstead') : $t('chat.steerInstead') }}
                    </view>
                    <AiAccountSwitch v-if="pane" compact :conversation-id="currentConversationId"
                      :selected-provider="conversationSelectedProvider" :selected-problem="conversationSelectedProblem"
                      :on-pick="pickConversationAiAccount" @settings="openAiAccountSettings" />
                    <ComposerModel v-if="pane" placement="down" :name="currentModelName" :efforts="currentModelEfforts" :effort="currentEffort" :groups="modelGroups" :current-model-id="currentModelId"
                      :price-display="modelPriceDisplay" :network-region-basis="networkRegionBasis" :region-limited="modelsRegionLimited" :empty-state="modelsState"
                      @open="refreshAiState" @select="selectModel" @effort="pickEffort" @retry="refreshChangedAiState" />
                    <DictationButton v-if="dictationShown" :state="dictationState" @toggle="toggleDictation" />
                    <button :title="$t('chat.stop')" v-if="isStreaming && !conversationOpening" type="button" class="stop-btn" :aria-label="$t('chat.stop')" @click="handleAbort"><text>■</text></button>
                    <button :title="$t('chat.sendAria')" type="button" class="send-btn" :class="{ disabled: !inputPrompt.trim() || isUploadingPasted || conversationOpening }" :aria-disabled="conversationOpening || null" :aria-label="$t('chat.sendAria')" @click="handleSubmit(followUpMode)">
                       <text class="send-icon">↑</text>
                    </button>
                 </view>
              </view>
          </view>
          <ChatSuggestionControl v-if="chatSuggestions.available && visibleSuggestion" :suggestion="visibleSuggestion" :show-settings="false"
            @edit="chatSuggestions.edit" @dismiss="chatSuggestions.dismiss" />
       </view>

       <view class="history-disclaimer">{{ $t('chat.aiDisclaimer') }}</view>
    </view>

    <!-- 4. Regular Bottom Input -->
    <view v-else class="input-area-wrapper">
       <!-- 插件镜像会话只读（dev-board#298）：输入区整体换成说明条，
            唯一动作是「另起分支继续」（fork 后由宿主切到新会话并解除只读） -->
       <view v-if="externalReadOnly" class="readonly-bar">
          <text class="readonly-text">{{ $t('chat.pluginReadOnlyNotice', { source: externalReadOnly }) }}</text>
          <view class="readonly-fork-btn" @tap="!conversationOpening && $emit('fork-conversation')">{{ $t('chat.forkToContinue') }}</view>
       </view>
       <template v-else>
       <!-- 任务清单进度卡已随消息流内联展示（RootBubble），不再常驻输入框上方，
            避免与气泡内的步骤分组重复（用户反馈：线性时序结构） -->
       <!-- 步数超限暂停 / 上次进程被杀：一键继续，免得用户手动输入「继续」 -->
       <!-- 用户点了暂停：后端在下一个安全步骤（当前这批工具跑完、下一次调用模型前）才停 -->
       <view v-if="isStreaming && pausePending" class="link-bar">
          <text class="link-hint">{{ $t('chat.pausePending') }}</text>
       </view>
       <view v-if="agentPaused && !isStreaming" class="continue-bar" :inert="conversationOpening">
          <text class="continue-hint">{{ continueHint }}</text>
          <view class="continue-btn" @tap="handleContinue">{{ $t('chat.continueRun') }}</view>
       </view>
       <!-- SSE 断连提示（dev-board#364）：心跳 45s 没到或流意外结束时后台在自动重连；
            之前只写 console.warn，用户看到的是思考计时器一直走、分不清模型在想还是连接死了 -->
       <view v-if="linkStatus && linkStatus.state === 'reconnecting'" class="link-bar">
          <text class="link-hint">{{ $t('chat.linkReconnecting', { attempt: linkStatus.attempt }) }}</text>
       </view>
       <!-- 同一条会话被另一个窗口接上了（dev-board#803）：这里已经停止重连，
            不说一句的话用户看到的是一个永远不再更新、也不报错的窗口 -->
       <view v-else-if="linkStatus && linkStatus.state === 'superseded'" class="link-bar">
          <text class="link-hint">{{ $t('chat.linkSuperseded') }}</text>
       </view>
       <!-- 长任务可控：进度条在浮窗里（BackgroundTaskIndicator），控制放在输入框上方——
            用户想停的时候手在输入区，不该先去浮窗里找按钮。
            文案只说「正在停止」：取消打不断已经发出去的调用（PPT 服务那边还会跑完）。 -->
       <view v-if="runningTasks.length > 0" class="task-control-bar" :inert="conversationOpening">
          <view v-for="t in runningTasks" :key="t.taskId" class="task-control-row">
             <text class="task-control-name">{{ taskTypeName(t.type) }}</text>
             <text class="task-control-msg">{{ t.message }}</text>
             <view class="task-control-btn" :class="{ pending: !!stoppingTasks[t.taskId] }" @tap.stop="handleCancelTask(t)">
                <text>{{ stoppingTasks[t.taskId] ? $t('chat.stoppingEllipsis') : $t('chat.stop') }}</text>
             </view>
          </view>
       </view>
       <!-- File Changes & Token Usage Bar (dev-board#2520: hide 0-count noise) -->
       <view v-if="modifiedFiles.length > 0 || createdFiles.length > 0 || legacyFileChanges.length > 0 || (tokenUsage && tokenUsage.totalTokens > 0)" class="status-bar-row" :class="{ 'status-bar-quiet': modifiedFiles.length === 0 && createdFiles.length === 0 && legacyFileChanges.length === 0 && !showTurnUsage }" :inert="conversationOpening">
           <!-- Left: File Changes -->
           <view class="status-bar-left">
               <!-- Modified Files -->
                <view v-if="modifiedFiles.length > 0" class="status-btn-wrapper">
                    <view class="status-btn modified" @tap.stop="toggleModifiedPopup()">
                        <svg class="status-icon" xmlns="http://www.w3.org/2000/svg" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20h9"/><path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z"/></svg>
                        <text class="status-btn-label">{{ $t('chat.modifiedCount', { count: modifiedFiles.length }) }}</text>
                    </view>
                   <view v-if="showModifiedPopup" class="status-popup up awd-float">
                       <view v-for="(f, i) in modifiedFiles" :key="i" class="status-popup-item" @tap.stop="handleOpenFile(f)">
                           <image src="/static/document.png" class="file-icon-mini"/>
                           <text class="file-name-text">{{ fileChangeLabel(f) }}</text>
                       </view>
                   </view>
                   <view v-if="showModifiedPopup" class="popup-mask-transparent" @tap.stop="showModifiedPopup = false"></view>
               </view>

               <!-- New Files -->
               <view v-if="createdFiles.length > 0" class="status-btn-wrapper">
                   <view class="status-btn created" @tap.stop="toggleNewPopup()">
                       <svg class="status-icon" xmlns="http://www.w3.org/2000/svg" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="12" y1="5" x2="12" y2="19"></line><line x1="5" y1="12" x2="19" y2="12"></line></svg>
                       <text class="status-btn-label">{{ $t('chat.createdCount', { count: createdFiles.length }) }}</text>
                   </view>
                   <view v-if="showNewPopup" class="status-popup up awd-float">
                       <view v-for="(f, i) in createdFiles" :key="i" class="status-popup-item"
                             :draggable="canDragCreatedFile(f, projectId)"
                             @dragstart="handleCreatedFileDragStart($event, f)" @dragend="handleCreatedFileDragEnd"
                             @tap.stop="handleOpenFile(f)">
                           <image src="/static/document.png" class="file-icon-mini"/>
                           <text class="file-name-text">{{ fileChangeLabel(f) }}</text>
                       </view>
                   </view>
                   <view v-if="showNewPopup" class="popup-mask-transparent"
                         :style="{ pointerEvents: draggingCreatedFile ? 'none' : '' }" @tap.stop="showNewPopup = false"></view>
               </view>
               <view v-if="legacyFileChanges.length" class="status-btn-wrapper">
                 <button type="button" class="status-btn" @click="showLegacyFilesPopup = !showLegacyFilesPopup">{{ $t('chat.earlierFiles') }}</button>
                 <view v-if="showLegacyFilesPopup" class="status-popup up awd-float">
                   <button v-for="(file, i) in legacyFileChanges" :key="i" type="button" class="status-popup-item" @click="handleOpenFile(file); showLegacyFilesPopup = false">{{ fileChangeLabel(file) }}</button>
                 </view>
               </view>
           </view>

           <!-- Right: Token Usage
                本轮用量（dev-board#792 / 审查 F3①）。采集一直都在，此前整块被注释掉，
                于是「这一轮花了多少」用户完全看不见——而账户余额就是这样花掉的。
                低调一行、只在有数时出现：为 0 说明后端还没回 token_usage（Ollama 档不回），
                挂一个 0 会像是「这一轮不要钱」。 -->
           <view v-if="showTurnUsage" class="status-bar-right">
               <!-- INTERFACE-PLANS §5: subscription plans show "Using your plan" instead of a dollar/CNY amount. -->
               <text v-if="isOwnPlanAccount" class="token-value">{{ $t('chat.turnCostUserPlan') }}</text>
               <!-- Q24 / Round-7 P1-2：平台通道的律师按实扣金额计费；后台结算期间保持安静留白（「后台处理尽量无感」），
                    实扣金额到达后安静显示，超时或不可查时回落「查看用量」，token 数留在悬停提示里。自带密钥（BYOK）的用户照旧看 token。 -->
               <text v-else-if="tokenUsage.platform && turnCost && turnCost.amount && turnCost.partial" class="token-value token-usage-link" role="link" tabindex="0"
                     :title="turnCost.exactAmount ? `${turnCost.exactAmount} · ${$t('chat.tokenUsageLine', { n: tokenUsage.totalTokens.toLocaleString() })}` : $t('chat.tokenUsageLine', { n: tokenUsage.totalTokens.toLocaleString() })"
                     @tap="openUsageSettings" @keydown.enter.prevent="openUsageSettings">{{ $t('chat.turnCostPartial', { amount: turnCost.amount }) }}</text>
               <text v-else-if="tokenUsage.platform && turnCost && turnCost.amount" class="token-value"
                     :title="turnCost.exactAmount ? `${turnCost.exactAmount} · ${$t('chat.tokenUsageLine', { n: tokenUsage.totalTokens.toLocaleString() })}` : $t('chat.tokenUsageLine', { n: tokenUsage.totalTokens.toLocaleString() })">{{ $t(turnCost.source === 'subscription' ? 'chat.turnCostSubscription' : turnCost.source === 'bqt' ? 'chat.turnCostBqt' : 'chat.turnCost', { amount: turnCost.amount }) }}</text>
               <text v-else-if="tokenUsage.platform" class="token-value token-usage-link" role="link" tabindex="0"
                     :title="$t('chat.tokenUsageLine', { n: tokenUsage.totalTokens.toLocaleString() })"
                     @tap="openUsageSettings" @keydown.enter.prevent="openUsageSettings">{{ $t('chat.viewUsage') }}</text>
               <text v-else class="token-value">{{ $t('chat.tokenUsageLine', { n: tokenUsage.totalTokens.toLocaleString() }) }}</text>
           </view>
       </view>
       <NowDoingStrip :active="isStreaming" :bubble="nowDoingBubble" :follow-latest="followLatest" />
       <AgentInbox
         :inert="conversationOpening"
         class="previous-chat"
         :items="pendingInbox"
         :stream-ids="inboxStreamIds"
         :run-active="inboxRunActive"
         @edit="handleInboxEdit"
         @delete="handleInboxDelete"
         @move="handleInboxMove"
         @send-now="handleInboxSendNow"
         @locate="handleInboxLocate"
       />
       <!-- 音频附件没有转写稿（dev-board#814）：模型读的是转写稿，不是音频本身。
            不说的话用户会以为 AI 听过这段录音，然后照着一个凭空的回答往下走。
            「转写」走的就是文件树右键那条动作，用户不必先去把文件找出来。 -->
       <view v-if="pendingAudioFiles.length > 0" class="audio-transcribe-bar">
          <text class="audio-transcribe-hint">{{ pendingAudioFiles.length > 1
             ? $t('chat.audioNotTranscribedMore', { name: pendingAudioFiles[0].name, count: pendingAudioFiles.length - 1 })
             : $t('chat.audioNotTranscribed', { name: pendingAudioFiles[0].name }) }}</text>
          <view class="audio-transcribe-btn" @tap="handleTranscribeAudio(pendingAudioFiles[0])">{{ $t('chat.audioTranscribeAction') }}</view>
       </view>
       <text v-if="assistantMode && localModeNotice" class="input-images-note assistant-mode-note">{{ localModeNotice }}</text>
       <view v-if="modelsUnavailable" class="models-unavailable" :class="{ 'is-signin': modelsState === 'signin' }" :role="modelsState === 'signin' ? 'status' : 'alert'">
            <text>{{ $t(modelsState === 'signin' ? 'chat.modelsUnavailableSignin' : 'chat.modelsUnavailableFailed') }}</text>
            <component :is="'button'" type="button" class="models-unavailable-action" @click="modelsState === 'signin' ? signInForModels() : refreshChangedAiState()">{{ modelsState === 'signin' ? $t('welcome.signIn') : $t('common.retry') }}</component>
          </view>
          <CrossBorderConsentCard v-if="pendingModel" :key="pendingModel.id" class="composer-consent" can-switch :model-name="pendingModel.name" @accepted="usePendingModel" @use-mainland="switchToMainland" />
          <view class="input-card" :class="{ 'is-drop-target': dragActive }">
           <!-- Image Thumbnails Preview (top-left) -->
           <view v-if="pastedImages.length > 0" class="input-images-preview">
              <view v-for="(img, index) in pastedImages" :key="index" class="preview-image-item">
                 <image v-if="img.path" :src="img.path" mode="aspectFill" class="preview-thumb" />
                 <text :title="$t('common.remove')" class="preview-remove" @tap="removePastedImage(index)">×</text>
              </view>
           </view>
           <!-- 当前文档 chip（K14 ①）：看得见、摘得掉。摘掉只对这一轮生效 -->
           <view v-if="activeDocChip" class="active-doc-chip" :title="$t('chat.activeDocChipTitle')">
              <text class="active-doc-label">{{ $t('chat.activeDocChipLabel') }}</text>
              <text class="active-doc-name">{{ activeDocChip.name }}</text>
              <text :title="$t('common.remove')" class="active-doc-remove" @tap.stop="dismissActiveDoc">×</text>
           </view>
           <!-- 当前文档选区 chip（dev-board#1430）：选中正文后自动浮出，可直接对选区提修订意见 -->
           <view v-if="activeSelectionChip" class="active-doc-chip active-selection-chip" :title="$t('chat.activeSelectionChipTitle')">
              <text class="active-doc-label">{{ $t('chat.activeSelectionChipLabel') }}</text>
              <text class="active-doc-name">{{ $t('chat.activeSelectionChipPreview', { text: activeSelectionChip.preview }) }}</text>
              <text class="active-selection-count">{{ $t('chat.activeSelectionChipCount', { n: activeSelectionChip.length }) }}</text>
              <text :title="$t('common.remove')" class="active-doc-remove" @tap.stop="dismissActiveSelection">×</text>
           </view>
           <!-- 「模型看不了图」常驻提示（K21 ⑨）：粘的、拖的图片都覆盖；能力未知一律不提示 -->
           <text v-if="visionNotice" class="input-images-note">{{ $t(visionNotice) }}</text>
           <!-- 上一轮带过的附件（虚线标签）会继续带上：常驻一句说清楚，不靠用户自己去悬停（BUG-19） -->
           <text v-if="carriedHintVisible" class="carried-attachment-hint">{{ $t('chat.carriedAttachmentHint') }}</text>
          <div
            ref="richInput"
            class="chat-input-rich"
            contenteditable="true"
            @input="handleRichInput"
            @paste="handlePaste"
            @keydown="handleInputKeydown"
            @click="handleInputClick"
            :data-placeholder="composerPlaceholder"
          ></div>
          <!-- `@` 引用选择器（dev-board#794 K15）：浮在输入卡上沿 -->
          <MentionPicker v-if="mentionOpen" ref="mentionPicker" :files="mentionCandidates" :skills="mentionSkills"
                         :query="mentionQuery" :loading="mentionLoading" @select="chooseMentionFile" />
          <!-- Note: Context files are now shown as inline tags inside the rich input -->
          <!-- 本轮生效的 Skill：手动选的带 × 可移除，自动命中的新出现时闪一下 -->
          <view v-if="skillChips.length" class="skill-chip-row">
             <view v-for="chip in skillChips" :key="chip.id"
                   class="skill-chip"
                   :class="{ auto: chip.source === 'auto', 'is-builtin': chip.builtinWorkflow, flash: chip.justActivated }">
                <text class="skill-chip-name">{{ chip.builtinWorkflow ? $t('chat.builtinWorkflowChipPrefix', { name: chip.customVersion && chip.versionName ? `${chip.name} · ${chip.versionName}` : chip.name }) : chip.name }}</text>
                <text :title="$t('common.remove')" v-if="chip.source === 'manual'" class="skill-chip-remove"
                      @tap.stop="removeSelectedSkill(chip.id)">×</text>
             </view>
          </view>
          <view class="input-footer" :class="{ 'is-streaming': isStreaming }">
             <view class="action-bar-left">
                <view v-if="!assistantMode" class="icon-btn mini" @tap="triggerFileSelect" :title="$t('chat.uploadFileTitle')">
                   <svg class="plus-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>
                </view>
                <!-- 模式和模型收进了右上角「⋯」；非默认工作方式时留一枚可摘掉的标签，免得悄悄停在「只回答」里 -->
                    <view v-if="currentModeId !== 'AGENT'" class="mode-chip" :data-mode="currentModeId">
                       <text data-mode-chip-label>{{ currentModeId === 'PLAN' ? $t('chat.modeChipPlan') : $t('chat.modeChipAsk') }}</text>
                       <component :is="'button'" v-if="!isLocalOnlyProvider" type="button" class="mode-chip-remove" :title="$t('chat.modeChipReset')" :aria-label="$t('chat.modeChipReset')" @click.stop="setModeById('AGENT')">×</component>
                    </view>
                    <!-- Skill Selector：触发词自动匹配始终生效，这里是「额外主动加载」的多选入口 -->
                <view v-if="!assistantMode" class="skill-selector" :class="{ pinned: selectedSkillIds.length > 0, muted: skillDisabledByMode }" :title="skillDisabledByMode ? $t('chat.skillAskDisabled') : $t('chat.skillDefaultTitle')" @tap="toggleSkillDropdown">
                   <svg class="skill-glyph-svg" viewBox="0 0 24 24" fill="none">
                      <path v-for="(d, gi) in ICONS.skill" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
                   </svg>
                   <text v-if="selectedSkillIds.length && !skillDisabledByMode" class="skill-count">{{ selectedSkillIds.length }}</text>
                   <view v-if="showSkillDropdown" class="skill-dropdown up awd-float" role="listbox">
                      <view class="skill-builtin-section">
                         <view class="skill-builtin-head">
                            <text class="skill-builtin-title">{{ $t('chat.builtinWorkflowsHeader') }}</text>
                            <view class="skill-builtin-head-actions">
                               <text class="skill-builtin-badge">{{ $t('chat.builtinWorkflowBadge') }}</text>
                               <text class="skill-builtin-adv-link" @tap.stop="openBuiltinWorkflowEditor(builtinQuickWorkflows[0], builtinQuickWorkflows[0]?.activeVersionId)">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
                            </view>
                         </view>
                         <text class="skill-builtin-sub">{{ $t('chat.builtinWorkflowsSub') }}</text>
                         <view class="skill-builtin-pills">
                            <view v-for="bw in builtinQuickWorkflows" :key="bw.id"
                                  class="skill-builtin-pill" :data-bw-pill="bw.id"
                                  :class="{ 'is-custom': !bw.activeIsSystemDefault }"
                                  :title="$t('chat.builtinWorkflowRightClickHint')"
                                  @tap.stop="applyBuiltinWorkflow(bw)"
                                  @contextmenu.prevent.stop="openBuiltinWorkflowContextMenu($event, bw)">
                               <text class="skill-builtin-pill-label">{{ bw.activeIsSystemDefault ? bw.title : `${bw.title} · ${bw.activeVersionName}` }}</text>
                               <text :title="$t('chat.builtinWorkflowRightClickHint')" class="skill-builtin-pill-more" :data-bw-actions="bw.id" @tap.stop="openBuiltinWorkflowContextMenu($event, bw)" @click.stop="openBuiltinWorkflowContextMenu($event, bw)">⋯</text>
                            </view>
                         </view>
                      </view>
                      <view class="skill-divider"></view>
                      <view class="skill-dropdown-head">
                         <text class="skill-dropdown-title">{{ $t('chat.skillPickerTitle') }}</text>
                         <text class="skill-dropdown-hint">{{ skillDisabledByMode ? $t('chat.skillAskDisabled') : $t('chat.skillPickerHint') }}</text>
                      </view>
                      <view v-if="availableSkills.length" class="skill-divider"></view>
                      <view v-for="s in availableSkills" :key="s.id"
                            class="skill-option"
                            :class="{ active: selectedSkillIds.includes(s.id), muted: skillDisabledByMode }"
                            role="option" tabindex="0" :aria-selected="selectedSkillIds.includes(s.id) ? 'true' : 'false'"
                            @keydown.enter.stop="onOptionKey($event, () => (skillDisabledByMode ? null : toggleSkillSelection(s.id)))"
                            @keydown.space.stop="onOptionKey($event, () => (skillDisabledByMode ? null : toggleSkillSelection(s.id)))"
                            @tap.stop="skillDisabledByMode ? null : toggleSkillSelection(s.id)">
                         <text class="skill-check">{{ selectedSkillIds.includes(s.id) ? '✓' : '' }}</text>
                         <view class="skill-option-text">
                            <text class="skill-option-name">{{ skillDisplayName(s) }}</text>
                            <text v-if="s.sourcePluginId" class="skill-option-desc">{{ $t('market.fromPluginTag') }}</text>
                            <text class="skill-option-desc">{{ s.activationMode === 'manual' ? $t('chat.skillManualOnly') : (s.triggers || []).join(' / ') || $t('chat.skillNoTriggers') }}</text>
                         </view>
                      </view>
                      <view v-if="!availableSkills.length" class="skill-empty">{{ $t('chat.skillNoneInstalled') }}</view>
                      <view class="skill-divider"></view>
                      <view class="skill-manage" @tap.stop="goToSkillManagement">{{ $t('chat.skillManage') }}</view>
                      <view class="skill-manage" @tap.stop="goToMcpManagement">{{ $t('mcp.title') }}</view>
                   </view>
                </view>
             </view>
             <view class="composer-actions">
                <text v-if="conversationOpening" class="opening-hint" role="status">{{ $t('chat.openingHint') }}</text>
                <view v-if="isStreaming && inputPrompt.trim() && !conversationOpening" class="follow-mode" @tap="toggleFollowUpMode">
                   {{ followUpMode === 'steer' ? $t('chat.followUpSteer') : $t('chat.followUpQueue') }}
                </view>
                <view v-if="isStreaming && inputPrompt.trim() && !conversationOpening" class="alternate-send" @tap="handleSubmit(followUpMode === 'steer' ? 'queue' : 'steer')">
                   {{ followUpMode === 'steer' ? $t('chat.queueInstead') : $t('chat.steerInstead') }}
                </view>
                <AiAccountSwitch v-if="pane" compact :conversation-id="currentConversationId"
                      :selected-provider="conversationSelectedProvider" :selected-problem="conversationSelectedProblem"
                      :on-pick="pickConversationAiAccount" @settings="openAiAccountSettings" />
                <ComposerModel v-if="pane" placement="up" :name="currentModelName" :efforts="currentModelEfforts" :effort="currentEffort" :groups="modelGroups" :current-model-id="currentModelId"
                  :price-display="modelPriceDisplay" :network-region-basis="networkRegionBasis" :region-limited="modelsRegionLimited" :empty-state="modelsState"
                  @open="refreshAiState" @select="selectModel" @effort="pickEffort" @retry="refreshChangedAiState" />
                <DictationButton v-if="dictationShown" :state="dictationState" @toggle="toggleDictation" />
                <button :title="$t('chat.stop')" v-if="isStreaming && !conversationOpening" type="button" class="stop-btn" :aria-label="$t('chat.stop')" @click="handleAbort"><text>■</text></button>
                <button :title="$t('chat.sendAria')" type="button" class="send-btn" :class="{ disabled: !inputPrompt.trim() || isUploadingPasted || conversationOpening }" :aria-disabled="conversationOpening || null" :aria-label="$t('chat.sendAria')" @click="handleSubmit(followUpMode)">
                   <text class="send-icon">↑</text>
                </button>
             </view>
          </view>
       </view>
          <ChatSuggestionControl v-if="chatSuggestions.available && visibleSuggestion" :suggestion="visibleSuggestion" :show-settings="false"
            @edit="chatSuggestions.edit" @dismiss="chatSuggestions.dismiss" />
       </template>
    </view>

    <!-- Background Task Progress Indicator -->
    <BackgroundTaskIndicator
      :inert="conversationOpening"
      class="previous-chat"
      :backgroundTasks="backgroundTasks"
      :lastHeartbeat="lastHeartbeat"
      @dismiss="dismissBackgroundTask"
    />

    <!-- 可选组件缺失（设计 §4.2）：确认前把体积、解锁什么、不装则什么不可用都说全，
         确认后卡片就地跳进度，装完自动重发原消息。下载中可「后台下载」收起卡片继续用对话
         （dev-board#581），装完是否重发见 useComponentRequired.shouldAutoResend。 -->
    <OcrRoutingCard v-if="ocrRouteState" v-show="!conversationOpening" :key="ocrRouteState.decisionId" :state="ocrRouteState" :price="ocrPrice" @retry-price="cardPrice.load" @choose="chooseOcrRoute" @cancel="cancelOcrRoute" />
    <OcrConsentCard v-if="ocrConsentState" v-show="!conversationOpening" :key="ocrConsentState.decisionId" :state="ocrConsentState" :price="ocrPrice" @retry-price="cardPrice.load" @choose="chooseOcrConsentChoice" @cancel="dismissOcrConsent" />
    <view v-if="componentReadyContinue && !conversationOpening" class="chat-component-ready">
      <text class="ccr-text">{{ $t('components.chatReadyContinue') }}</text>
      <view class="cg-btn primary" :class="{ disabled: isStreaming }" @tap="continueComponentPending">{{ $t('components.chatReadyContinueBtn') }}</view>
    </view>
    <view v-if="componentGateItem && !conversationOpening" class="chat-component-gate">
      <view class="cg-panel">
        <text class="cg-title">{{ $t('components.chatTitle') }}</text>
        <OptionalComponentCard :item="componentGateItem" :selectable="false" :busy="true" />
        <view v-if="componentGateResolved" class="cg-installing">
          <text class="cg-installing-text">{{ $t('components.chatStage.' + (componentGateItem.stageKey || 'preparing')) }}</text>
          <view class="cg-actions">
            <view class="cg-btn cg-background" @tap="backgroundComponentGate">{{ $t('components.backgroundDownload') }}</view>
          </view>
        </view>
        <view v-else class="cg-actions">
          <view class="cg-btn primary" @tap="resolveComponentGate(true)">{{ $t('components.chatConfirm') }}</view>
          <view class="cg-btn" @tap="resolveComponentGate(false)">{{ $t('components.chatCancel') }}</view>
        </view>
      </view>
    </view>

    <!-- 内置常驻工作流右键菜单：快速切换当前项目版本 / 打开规则与版本编辑器（dev-board#1438） -->
    <Teleport to="body">
    <view v-if="builtinWorkflowMenu.visible && activeMenuWorkflow"
          class="bw-context-mask"
          @tap="closeBuiltinWorkflowContextMenu"
          @contextmenu.prevent="closeBuiltinWorkflowContextMenu">
      <view class="bw-context-menu awd-float"
            :style="builtinWorkflowMenu.bottom
              ? { left: `${builtinWorkflowMenu.x}px`, bottom: `${builtinWorkflowMenu.bottom}px`, maxHeight: `calc(100vh - ${builtinWorkflowMenu.bottom + 12}px)` }
              : { left: `${builtinWorkflowMenu.x}px`, top: `${builtinWorkflowMenu.y}px`, maxHeight: `calc(100vh - ${builtinWorkflowMenu.y + 12}px)` }"
            @tap.stop>
        <view class="bw-menu-head">
          <text class="bw-menu-title">{{ activeMenuWorkflow.title }}</text>
          <text class="bw-menu-sub">{{ projectId ? $t('chat.builtinWorkflowMenuSwitchTitle') : $t('chat.builtinWorkflowMenuGlobalTitle') }}</text>
        </view>
        <view class="bw-menu-versions">
          <view v-for="ver in activeMenuWorkflow.versions" :key="ver.id"
                class="bw-menu-version-item"
                :class="{ active: activeMenuWorkflow.activeVersionId === ver.id }"
                @tap.stop="switchBuiltinWorkflowVersion(activeMenuWorkflow, ver.id)">
            <text class="bw-menu-check">{{ activeMenuWorkflow.activeVersionId === ver.id ? '✓' : '' }}</text>
            <view class="bw-menu-version-main">
              <text class="bw-menu-version-name">{{ ver.name }}</text>
              <text v-if="ver.systemDefault" class="bw-menu-version-tag">{{ $t('chat.builtinWorkflowReadOnlyTag') }}</text>
            </view>
            <text class="bw-menu-version-edit"
                  @tap.stop="openBuiltinWorkflowEditor(activeMenuWorkflow, ver.id)">{{ $t('chat.builtinWorkflowsAdvancedBtn') }}</text>
          </view>
        </view>
        <view class="skill-divider"></view>
        <view class="bw-menu-action" @tap.stop="openBuiltinWorkflowEditor(activeMenuWorkflow, activeMenuWorkflow.activeVersionId)">
          <text>{{ $t('chat.builtinWorkflowMenuEditCurrent') }}</text>
        </view>
        <view class="bw-menu-action accent" @tap.stop="openBuiltinWorkflowEditor(activeMenuWorkflow, '__new__')">
          <text>{{ $t('chat.builtinWorkflowMenuCreateNew') }}</text>
        </view>
      </view>
    </view>
    </Teleport>



  </view>
</template>

<script>
import { newConversationId } from '@/utils/conversationId.js'
import { showRegionNotice, announceSavedModelFallback } from '@/utils/modelRegion.js'
import { errorText } from '@/utils/errorToast.js'
import { aiBlockedFeatureOn, redactedCopyOf } from '@/utils/aiAccess.js'
import { selectableChatSkills } from '@/utils/chatSelectableSkills.mjs'
import { getPendingAgentRestarts, resumeAgentRestart, getCloudAccountGeneration, getTurnCost } from '@/services/api.js'
import { pollTurnCost } from '@/utils/turnCost.js'
import { modelsSignedOut } from '@/utils/modelsEmptyState.js'
import { EFFORT_KEY, modelEfforts, usableEffort } from '@/utils/reasoningEffort.js'
import { rememberTurnRun, forgetTurnRun, uniTurnRunStore } from '@/utils/turnCostRuns.js'
import { fileChangesForBubble, summarizeFileChanges } from '@/utils/chatFileChange.js'
import RootBubble from './AgentMessage/RootBubble.vue'
import ChatTurnRail from './AgentMessage/ChatTurnRail.vue'
import MentionPicker from './AgentMessage/MentionPicker.vue'
import { buildChatTurns, isPlanSnapshotCall, pendingAttention, recoverPlanTodos } from './AgentMessage/chatTurns.mjs'
import { useChatReadingPosition } from '@/composables/useChatReadingPosition.js'
import BackgroundTaskIndicator from './BackgroundTaskIndicator.vue'
import AgentInbox from './AgentInbox.vue'
import NowDoingStrip from './AgentMessage/NowDoingStrip.vue'
import { useAgentStream } from '@/composables/useAgentStream.js'
import { beginUndoHold, formatUndoFiles, isEmptyFailedTurn, needsServerRollback, shouldOfferRunUndo, takeUnfinishedUndo, undoResultView } from '@/utils/agentRunControl.js'
import { announceAiChangesWithdrawn } from '@/utils/aiChangesWithdrawn.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { useBuiltinWorkflows, notifyBuiltinWorkflowsChanged } from '@/composables/useBuiltinWorkflows.js'
import { ref, reactive, watch, onMounted, onBeforeUnmount, nextTick, getCurrentInstance, computed, inject, provide } from 'vue'
import { dropChatDraft, stashChatDraft, takeChatDraft } from '@/utils/chatDraftCarry.js'
import { askedId, lastAsked, turnState } from '@/utils/askedTurn.js'
import { dictateLocally, probeLocalAsr, getCloudWriteHeaders, createFolder, createFile, importLocalFile, getProjectFiles, getApiBaseUrl, getAiHistory, rollbackConversation, performPptGeneration, getSkills, selectBuiltinWorkflowVersion, getCurrentUser as getCurrentUserApi, fetchAiModels, getAiConfig, getConversationOwnAiAccount, setConversationOwnAiAccount, cancelBackgroundTask, listPluginJobs, cancelPluginJob, getMeetingRecordings, resolveProjectFileByPath, retryMissingPptPages } from '@/services/api.js'
import { createConversationOwnAiStore, normalizeConversationBinding } from '@/utils/conversationOwnAi.js'
import { extractOfficialImageRetryRequired, isOfficialPermitInvalid, isSwitchAccountChoice } from '@/utils/officialImageConfirm.js'
import { ownAiProviderDisplayName } from '@/utils/ownAiAccounts.js'
import { audioNeedingTranscription, isTranscribableMedia, transcribedAudioFileIds } from '@/utils/audioAttachment.js'
import { getAuthHeaders, getCurrentUser, getSessionId } from '@/utils/auth.js'
import { host, isDesktopHost } from '@/services/host.js'
import { watchLocalServiceRecovery } from '@/utils/localServiceRecovery.js'
import { captureDroppedFiles, importDroppedFile, isPreImportReadError, savedUnderAnotherName } from '@/utils/fileTreeExternalDrop.js'
import ChatSuggestionControl from './ChatSuggestionControl.vue'
import { useChatSuggestions } from '@/composables/useChatSuggestions.js'
import { useKeepAsk } from '@/composables/useKeepAsk.js'
import { isDictationKey, spaced, useDictation } from '@/composables/useDictation.js'
import { memoryToOpen } from '@/composables/memoryToOpen.js'
import KeepAsk from './AgentMessage/KeepAsk.vue'
import AwdLoadingBlock from './AwdLoadingBlock.vue'
import ChatMoreMenu from './chat/ChatMoreMenu.vue'
import AiAccountSwitch from './firm/AiAccountSwitch.vue'

// Per-conversation AI account bindings shared across panes by conversationId (isolated per conversation).
const conversationOwnAi = createConversationOwnAiStore({
  getBinding: getConversationOwnAiAccount,
  setBinding: setConversationOwnAiAccount,
  wrap: reactive,
})
import ComposerModel from './chat/ComposerModel.vue'
import DictationButton from './chat/DictationButton.vue'
import CrossBorderConsentCard from './account/CrossBorderConsentCard.vue'
import { mayLeaveMainland, processingGroups } from '@/utils/modelProcessing.js'
import ReviewTaskCard from './chat/ReviewTaskCard.vue'
import ReviewResultCard from './chat/ReviewResultCard.vue'
import BatchScopeCard from './chat/BatchScopeCard.vue'
import FileCheckTable from './chat/FileCheckTable.vue'
import { suggestFolder, batchMessage, fileCheckFromProcesses, tableText } from '@/utils/fileCheck.js'
import ReviewExportDialog from './chat/ReviewExportDialog.vue'
import { parseDecisions, countEdits, formatDuration, adoptPrompt, clientText, exportNames } from '@/utils/reviewResult.js'
import { copyToClipboard } from '@/utils/chatClipboard.js'
import { batchCopyFiles, renameFile, getFileText, cleanCopyFile } from '@/services/api.js'
import { extractParties, guessOurParty, reviewOutputName, renameToFreeVersion, isReviewableDoc, buildReviewPrompt, partyOptionLabel } from '@/utils/reviewTask.js'
import { isPlanProvider } from '@/utils/ownAiAccounts.js'
import { createDecisionAssistState, decisionAssistPreferenceKey, decisionAssistUser } from '@/utils/decisionAssistPreference.js'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { applyPptResult } from '@/utils/pptGenerationResult.js'
import { t } from '@/i18n'
import { ICONS } from '@/config/icons.js'
import { priceLines } from '@/utils/priceNoticeGate.js'
import { createCardPrice } from '@/utils/priceNotice.js'
import OcrRoutingCard from '@/components/OcrRoutingCard.vue'
import OcrConsentCard from '@/components/OcrConsentCard.vue'
import { createOcrRoutingHandler } from '@/composables/useOcrRouting.js'
import { chooseOcrRouting, cancelOcrRouting, chooseOcrConsent, getCrossBorderConsent } from '@/services/api.js'
import OptionalComponentCard from '@/components/OptionalComponentCard.vue'
import { componentDownloads } from '@/services/componentDownloads.js'
import { createComponentRequiredHandler, shouldAutoResend } from '@/composables/useComponentRequired.js'
import { pendingInboxItems } from '@/composables/agentInboxState.mjs'
import { saveLastConversation } from '@/utils/lastConversation.js'
import { uniStorage } from '@/utils/uniStorage.js'
import { isContextEligibleTab } from '@/pages/project-overview/activeTabContext.js'
import { buildActiveSelectionChip, buildPointerFields } from '@/pages/project-overview/activeSelectionContext.js'
import { isCurrentDocSentinel } from '@/utils/chatFileChange.js'
import { canDragCreatedFile, startCreatedFileDrag, endCreatedFileDrag } from '@/utils/generatedFileDrag.js'
import { warmDragImage } from '@/utils/dragImage.js'
import {
  DEFAULT_CONTEXT_LIMITS,
  normalizeContextLimits,
  normalizeContextItem,
  visionNoticeKey,
  admitFileToContext,
  admitPastedImage,
  formatBytes,
} from '@/utils/chatContextLimits.js'
import { createImportBatch, runImportBatch, captureDropEntries, walkDropEntries } from '@/utils/chatImportBatch.js'
import { attachmentRecord, attachmentsFromHistory, fileListFromBubble } from '@/utils/chatAttachments.js'
import { formatAskUserAnswer, parseAskUserAnswer } from '@/utils/askUserAnswer.mjs'
import { confirmAssignmentCard } from '@/services/assignments.js'
import { isEnglish } from '@/utils/appLanguage.js'
import { requireAccount, ACCOUNT_CHANGED_EVENT } from '@/utils/requireAccount.js'
import { requiresAiAccount } from '@/utils/requireAccountCore.js'
import {
  dirLabelOf,
  excludeSystemFolders,
  matchProjectFiles,
} from '@/utils/aiContextFiles.js'
import {
  beginChatSubmission,
  failChatSubmission,
  receiptChatSubmission,
  sameChatDraft,
  shouldClearChatDraft,
  submitChatAttempt,
} from '@/composables/chatSubmissionState.mjs'

export default {
  name: 'ChatInterface',
  components: { AwdLoadingBlock, OcrRoutingCard, OcrConsentCard, ChatSuggestionControl, ChatMoreMenu, AiAccountSwitch, ComposerModel, DictationButton, CrossBorderConsentCard, ReviewTaskCard, ReviewResultCard, ReviewExportDialog, BatchScopeCard, FileCheckTable, RootBubble, KeepAsk, ChatTurnRail, MentionPicker, BackgroundTaskIndicator, AgentInbox, NowDoingStrip, OptionalComponentCard },
  inject: { openSettingsTab: { default: null }, openFileCheckTab: { default: null } },
  methods: {
    goToMcpManagement() {
      this.showSkillDropdown = false
      if (this.openSettingsTab) this.openSettingsTab({ nav: 'mcp' })
      else uni.navigateTo({ url: '/pages/admin/admin?nav=mcp' })
    },
    // Q24：页脚「查看用量」→ 设置 · 账户（平台通道的用量与余额在那里）
    openUsageSettings() {
      if (this.openSettingsTab) this.openSettingsTab({ nav: 'account' })
      else uni.navigateTo({ url: '/pages/admin/admin?nav=account' })
    },
    // dev-board#2863 (INTERFACE.md §§4, 7.3, 7.4): open Settings › AI (optionally focusing one provider).
    // Never calls PUT /api/ai/own-account/active — user explicitly chooses inside Settings.
    openAiAccountSettings(provider = '') {
      const service = provider ? `own-ai:${provider}` : ''
      if (this.openSettingsTab) this.openSettingsTab(service ? { nav: 'ai', service } : { nav: 'ai' })
      else uni.navigateTo({ url: service ? `/pages/admin/admin?nav=ai&service=${encodeURIComponent(service)}` : '/pages/admin/admin?nav=ai' })
    },
  },
  props: {
    visible: { type: Boolean, default: true },
    // 助理页里的对话（dev-board#2588）：对话属于助理、不属于某个案件，凡是要案件或正文的入口一处关掉
    // （导入附件、@ 引用、Skill、常用任务、交办与记忆按钮、分叉、插入文档、工作方式），也不碰案件对话的草稿接力。
    assistantMode: { type: Boolean, default: false },
    // 助理页空对话的开场句，点了就发（输入框里已经有字就不动它）
    openers: { type: Array, default: () => [] },
    // D11：临时工作区里没发出去的问题，换到下一个项目时带过去（工作台 reLaunch 会整页重挂）
    carryDraftOnLeave: { type: Boolean, default: false },
    // 事务所布局里的一格：'main' 是主对话，'side' 是并排开的另一条。标题行只留并排、「⋯」和关闭，模型名放进输入框；
    // 「上次那段对话」、没撤完的提示和没发出去的字只归主对话管，并排的一格不碰。
    pane: { type: String, default: '' },
    canSplit: { type: Boolean, default: true },
    // 并排的这一格属于另一个案件时，那个案件的名字：标题前写出来，「用到文档里」收起（编辑器里开着的是别的案件的文件）
    otherMatter: { type: String, default: '' },
    moreLinks: { type: Array, default: () => [] },
    projectId: String,
    projectName: String,
    conversationTitle: {
      type: String,
      default: ''
    },
    recentHistory: {
      type: Array,
      default: () => []
    },
    // 历史入口聚合状态点：'' | 'dot-attention' | 'dot-running' | 'dot-unread'（宿主计算）
    historyBadge: {
      type: String,
      default: ''
    },
    // 交办入口（dev-board#2509）：宿主判定桌面端 + 正式项目才为真；网页端不渲染入口
    assignmentsAvailable: { type: Boolean, default: false },
    assignmentsOpen: { type: Boolean, default: false },
    // 本项目的交办条数：{ active, total }（宿主轮询时数好）；全部暂停时标签写「交办 · 已暂停」
    assignmentsSummary: { type: Object, default: null },
    // 本项目有一次交办正在运行：入口上挂与历史入口同款的运行点
    assignmentsRunning: { type: Boolean, default: false },
    // 新文件已到、交办稍后开始时那句话（宿主给）；空 = 没在等
    assignmentsWaiting: { type: String, default: '' },
    // 正在等待/运行中的交办实时摘要：{ phase: 'waiting'|'running', title, target, startedAt, count }
    assignmentsActivity: { type: Object, default: null },
    // NEW: Current active tab for auto-context injection
    activeTab: {
      type: Object,
      default: null
    },
    activeTabPane: {
      type: String,
      default: null // 'left' | 'right' | null
    },
    /** 眼前开着的是助理写在自己工作区里的文件：不当活跃文档带，但要让后端知道（dev-board#2588） */
    assistantFileOpen: { type: Boolean, default: false },
    activeSelection: {
      type: [Object, String],
      default: null
    },
    // 插件镜像会话只读态（dev-board#298）：非空 = 当前会话是插件同步过来的镜像，
    // 值是来源文案（如「Word 插件」，由宿主用 utils/conversationSource.js 算好传入）。
    // 输入区整体换成说明条 +「另起分支继续」按钮（emit 'fork-conversation'）。
    externalReadOnly: {
      type: String,
      default: ''
    },
    // 宿主（project-overview 的 .side-panel-ai）正在被拖拽悬停。高亮画在输入框卡片上，
    // 与占位文案「拖拽文件/文件夹至此」指向同一处（dev-board#779 K6 ④）。
    dragActive: {
      type: Boolean,
      default: false
    },
    /** 宿主正在换到另一条对话：眼前的内容还是上一条的。这期间照常能打字，不发送，也停不到、续不了上一条 */
    conversationOpening: { type: Boolean, default: false },
    /**
     * 发消息前把当前活跃文档落盘（dev-board#793 K14 ⑤）。宿主传进来的函数，
     * 签名 `(fileId, { timeoutMs }) => Promise<boolean>`，返回 false = 没能落盘。
     *
     * 做成 prop 而不是 emit：emit 拿不到结果，而这里必须知道成没成
     * （没成就把活跃文档降级成「只带壳」，让模型走编辑器桥读实时正文）。
     * 不传（插件/测试宿主）时整段跳过，行为与改动前一致。
     */
    // 发送时读 Writer 指针（选区/光标段落 + 锚点 + 段号），签名 (fileId) => Promise<pointer|null>
    readActivePointer: {
      type: Function,
      default: null
    },
    flushActiveDocument: {
      type: Function,
      default: null
    }
  },
  setup(props, { emit, expose }) {
    const {
      bubbles,
      contextProgress,
      saveWaiting,
      isStreaming,
      sendMessage: sendAgentMessage,
      abort,
      pause,
      pausePending,
      setConversationId,
      handOff,
      clearBubbles,
      parseAssistantHistory,
      onClientAction,
      onTitleUpdate,
      onPptGenerationResult,
      onTurnFinished,
      backgroundTasks,
      dismissBackgroundTask,
      upsertPluginJob,
      lastHeartbeat,
      tokenUsage,
      fileChanges,
      agentPaused,
      agentRunStatus,
      linkStatus,
      activeSkills,
      skillNotice,
      routedModelInfo,
      addContextNotice,
      reattachSSE,
      rollbackToMessage,
      currentConversationId,
      loadConversationMetadata,
      inboxState,
      updateInbox,
      deleteInbox,
    } = useAgentStream({ reasoningEffort: () => currentEffort.value })

    // 可选组件缺失闸（设计 §4.2）。下载走应用级单例（dev-board#581）：与首次登录面板、
    // 组件管理页同一份编排、同一份进度，顺序 pack → 模型 → ensure(service) 不能换。
    const componentGateItem = ref(null)
    const componentReadyContinue = ref(null) // 装完但没自动重发时挂着的「待继续」原消息
    const dropComponentPending = () => {
      ocrRouteHandler.cancel()
      if (typeof componentRequiredHandler !== 'undefined') componentRequiredHandler.dismissPending()
      componentReadyContinue.value = null
    }
    const continueComponentPending = async () => {
      if (isStreaming.value) return
      const ok = await componentRequiredHandler.continuePending({ streaming: isStreaming.value })
      if (ok) componentReadyContinue.value = null
    }
    const componentGateResolved = ref(false)
    const componentGateResolve = ref(null)
    // 前台认领：对话组件活着就由它交代结果（重发或提示可重试）；卸载时释放，交给全局提示
    const componentClaims = new Map()
    const backgroundedPacks = new Set()
    let chatAlive = true
    // 装完组件、选完识别方式后自动重发的是原来那条，仍按那时开着的文件算
    const openFileWhenAsked = () =>
      [...bubbles.value].reverse().find(b => String(b?.role).toUpperCase() === 'USER')?.openFileId ?? null
    const userMessageCount = () =>
      bubbles.value.filter((b) => b && String(b.role).toUpperCase() === 'USER').length
    // 换走又换回来，气泡是按页重新取的：条数和开着的文件都不能再现查，改认最近三句、沿用拦下那一刻的文件
    const lastAsks = () => JSON.stringify(
      bubbles.value.filter((b) => b && String(b.role).toUpperCase() === 'USER').slice(-3).map((b) => b.content || ''))
    let conversationSwitches = 0
    const releaseComponentClaim = (packId) => {
      const release = componentClaims.get(packId)
      if (release) release()
      componentClaims.delete(packId)
      backgroundedPacks.delete(packId)
    }
    /** 只收起属于这个 packId 的卡片：后台装完时卡片上可能已经换成了另一个组件 */
    const closeComponentGate = (packId) => {
      if (componentGateItem.value && componentGateItem.value.packId === packId) componentGateItem.value = null
    }
    const componentRequiredHandler = createComponentRequiredHandler({
      adopt: (item) => componentDownloads.adopt(item),
      isInstalling: (packId) => componentDownloads.isInstalling(packId),
      // 别的入口已经在下这个组件：卡片直接进「下载中」，不再问一遍
      attach: (item) => {
        componentGateItem.value = item
        componentGateResolved.value = true
      },
      installOne: (item) => {
        if (!componentClaims.has(item.packId)) componentClaims.set(item.packId, componentDownloads.claim(item.packId))
        return componentDownloads.installOne(item)
      },
      fillSizes: (item) => componentDownloads.fillSizes(item),
      mark: () => ({ count: userMessageCount(), asks: lastAsks(), switches: conversationSwitches, openFileId: openFileWhenAsked() }),
      conversation: () => currentConversationId.value,
      shouldResend: (mark, item) => shouldAutoResend({
        alive: chatAlive,
        backgrounded: backgroundedPacks.has(item.packId),
        streaming: isStreaming.value || props.conversationOpening,
        userCountAtGate: mark.count,
        userCountNow: mark.switches !== conversationSwitches && lastAsks() === mark.asks ? mark.count : userMessageCount(),
      }),
      readyNotice: (item, opts) => {
        closeComponentGate(item.packId)
        if (opts && opts.canContinue) {
          componentReadyContinue.value = componentRequiredHandler.pendingContinue()
          // 正在打开别的对话：「继续」要等退回这条才看得见，先说一声装好了
          if (!props.conversationOpening) return
        }
        if (chatAlive) uni.showToast({ title: t('components.chatReadyRetry'), icon: 'none', duration: 3500 })
      },
      // 弹窗确认：把 item 挂上去，等模板里的按钮 resolve
      confirm: (item) => new Promise((resolve) => {
        componentGateItem.value = item
        componentGateResolved.value = false
        componentGateResolve.value = resolve
      }),
      lastUserMessage: () => {
        for (let i = bubbles.value.length - 1; i >= 0; i--) {
          const b = bubbles.value[i]
          if (b && String(b.role).toUpperCase() === 'USER') return b.content || ''
        }
        return ''
      },
      resend: async (text, item, mark) => {
        closeComponentGate(item.packId)
        uni.showToast({ title: t('components.chatResending'), icon: 'none' })
        await sendMessage({
          prompt: text,
          fileId: mark.openFileId,
          projectId: props.projectId,
          modelId: currentModelId.value,
          mode: currentModeId.value,
          skillIds: currentSkillIds()
        })
        scrollToBottom()
      },
      toast: (msg, item) => {
        closeComponentGate(item.packId)
        // 已卸载时认领早已释放，失败由全局提示交代
        if (chatAlive) uni.showToast({ title: t('components.stateFailed', { msg }), icon: 'none' })
      },
    })
    /** 「后台下载」：收起卡片继续用对话；装完时按 shouldAutoResend 决定重发还是只提示 */
    const backgroundComponentGate = () => {
      const item = componentGateItem.value
      if (!item) return
      backgroundedPacks.add(item.packId)
      componentGateItem.value = null
      uni.showToast({ title: t('components.backgroundStarted'), icon: 'none', duration: 3000 })
    }
    onBeforeUnmount(() => {
      chatAlive = false
      for (const packId of [...componentClaims.keys()]) releaseComponentClaim(packId)
    })
    /** 确认走下载（弹窗留着，卡片就地跳进度）；取消则直接收起 */
    const resolveComponentGate = (ok) => {
      const resolve = componentGateResolve.value
      componentGateResolve.value = null
      componentGateResolved.value = !!ok
      if (!ok) componentGateItem.value = null
      if (resolve) resolve(ok)
    }
    // 卡属于上一条对话：没回答的收掉，正在装的转到后台，不挡着换过去的这条
    watch(currentConversationId, () => {
      conversationSwitches++
      showPptConfigDialog.value = false
      pptConfigData.value = null
      if (componentGateResolve.value) resolveComponentGate(false)
      else backgroundComponentGate()
    })

    const ocrRouteState = ref(null)
    const ocrRouteHandler = createOcrRoutingHandler({
      t,
      conversation: () => currentConversationId.value,
      identity: () => JSON.stringify([getApiBaseUrl(), getSessionId(), getCloudAccountGeneration()]),
      userCount: userMessageCount,
      streaming: () => isStreaming.value || props.conversationOpening,
      onState: (state) => { ocrRouteState.value = state },
      lastUserMessage: () => [...bubbles.value].reverse().find(b => String(b?.role).toUpperCase() === 'USER')?.content || '',
      choose: chooseOcrRouting,
      captureCancel: () => {
        const scope = { baseUrl: getApiBaseUrl(), headers: { ...getAuthHeaders(), 'X-Session-Id': getSessionId() || '' } }
        return body => cancelOcrRouting(body, scope)
      },
      resend: async (prompt) => {
        await sendMessage({ prompt, fileId: openFileWhenAsked(), projectId: props.projectId, modelId: currentModelId.value,
          mode: currentModeId.value, skillIds: currentSkillIds() })
        scrollToBottom()
      },
    })
    // AI 读取的云端识别确认卡（dev-board#1901）：与上面同一套续跑——选完重发原消息，工具据此重读或跳过
    const ocrConsentState = ref(null)
    const ocrConsentHandler = createOcrRoutingHandler({
      t,
      conversation: () => currentConversationId.value,
      identity: () => JSON.stringify([getApiBaseUrl(), getSessionId(), getCloudAccountGeneration()]),
      userCount: userMessageCount,
      streaming: () => isStreaming.value || props.conversationOpening,
      onState: (state) => { ocrConsentState.value = state },
      lastUserMessage: () => [...bubbles.value].reverse().find(b => String(b?.role).toUpperCase() === 'USER')?.content || '',
      choose: ({ decisionId, conversationId, version, choice }) => chooseOcrConsent({ decisionId, conversationId, version, choice }),
      // 关掉卡片不撤销任何东西：服务端的这张卡 30 分钟后自行过期，没有在途的上传
      cancel: () => Promise.resolve(),
      resend: async (prompt) => {
        await sendMessage({ prompt, fileId: openFileWhenAsked(), projectId: props.projectId, modelId: currentModelId.value,
          mode: currentModeId.value, skillIds: currentSkillIds() })
        scrollToBottom()
      },
    })
    const chooseOcrConsentChoice = (choice) => { if (choice === 'skip' || cardPrice.current()) return ocrConsentHandler.choose(choice) }
    const dismissOcrConsent = () => ocrConsentHandler.cancel()
    // 正在打开别的对话时不续发；没打开、退回原来这条，再接着发
    watch(() => isStreaming.value || props.conversationOpening, (busy) => { if (!busy) ocrConsentHandler.continueReady() })
    watch(currentConversationId, () => ocrConsentHandler.cancel())
    onBeforeUnmount(() => ocrConsentHandler.cancel())
    const chooseOcrRoute = (choice, remember) => { if (choice === 'local' || cardPrice.current()) return ocrRouteHandler.choose(choice, remember) }
    const cancelOcrRoute = () => ocrRouteHandler.cancel()
    watch(() => isStreaming.value || props.conversationOpening, (busy) => { if (!busy) ocrRouteHandler.continueReady() })
    // 0.91.0：平台通道的一轮结束后刷新钱包余额（设置页钱包卡与顶栏 chip），跳过后端缓存；
    // 官网结算有一两秒延迟，所以稍等再拉
    watch(isStreaming, (streaming, was) => {
      if (streaming || !was || !(tokenUsage.value && tokenUsage.value.platform)) return
      setTimeout(() => uni.$emit('awd:wallet-refresh', { fresh: true }), 3000)
    })
    watch(currentConversationId, () => ocrRouteHandler.cancel())
    onBeforeUnmount(() => ocrRouteHandler.cancel())

    // 问「要不要送云端识别」的两张卡上写明单价（dev-board#2827）；价格出来之前收费的按钮不能点
    const ocrPrice = ref({ state: 'loading', text: '' })
    const cardPrice = createCardPrice(() => priceLines(['ocr']), (value) => { ocrPrice.value = value }, getCloudAccountGeneration)
    watch(() => [ocrRouteState.value?.decisionId, ocrConsentState.value?.decisionId].join(), (ids) => {
      if (ids === ',') cardPrice.stop()
      else cardPrice.load()
    })

    // Bridge Stream Events to Component Events
    onClientAction((action) => {
        if (action.action === 'ppt_config_required') {
           // Show PPT config dialog (guarded against late events after Stop / switch / unmount)
           handlePptConfigAction(action)
        } else if (action.action === 'skill_created') {
           // 一句话写 Skill 落盘后：刷新本输入框的可选 Skill（好让 @ 立刻点得到），
           // 并通知插件广场左栏 / 详情页与工作台入口刷新（与广场自己安装后发的两个事件一致）。
           // 卡片本身由 useAgentStream 挂到当轮气泡上。
           loadAvailableSkills()
           uni.$emit('awd:market-changed')
           uni.$emit('awd:market-changed-from-sidebar')
        } else if (action.action === 'assignment_changed') {
           // 交办刚建好（dev-board#2509）：开着的交办列表按项目刷新；不是编辑器命令，不往下 emit
           uni.$emit('awd:assignments-changed', { projectId: action.projectId })
        } else if (action.action === 'ocr_route_required') {
           ocrRouteHandler.onAction(action)
        } else if (action.action === 'ocr_consent_required') {
           ocrConsentHandler.onAction(action)
        } else if (action.action === 'component_required') {
           // 可选组件缺失（设计 §4.2）：就地弹窗 → 装 → 自动重发原消息。
           // 刻意不往下 emit：它不是编辑器命令，执行器只会回 Unknown action。
           componentRequiredHandler.onAction(action).then((r) => {
              if (r.duplicate) return
              closeComponentGate(action.packId)
              releaseComponentClaim(action.packId)
           })
        } else {
           emit('client-action', action)
        }
    })

    // Bridge Title Update Event to Parent
    onTitleUpdate((title) => {
        emit('title-update', title)
        emit('refresh-history') // Trigger history refresh to show new title
    })
    const decisionAssistEnabled = ref(false)
    // local-mode 免登下 checkba_user 永远为空（dev-board#877）：用 GET /api/auth/me 解析出的
    // 真实用户补上身份，不把它写回 checkba_user（那是浏览器登录态的判别位）。
    let decisionAssistResolvedUser = null
    const decisionAssistIdentity = () => decisionAssistPreferenceKey(decisionAssistUser(getCurrentUser(), decisionAssistResolvedUser), getApiBaseUrl())
    const decisionAssistState = createDecisionAssistState({
      storage: uniStorage,
      identity: decisionAssistIdentity,
      onChange: (value) => { decisionAssistEnabled.value = value },
    })
    decisionAssistEnabled.value = decisionAssistState.enabled
    let decisionAssistOwner = decisionAssistState.owner
    const syncDecisionAssistPreference = (reload = false) => {
      const value = decisionAssistState.sync(reload)
      decisionAssistOwner = decisionAssistState.owner
      return value
    }
    const toggleDecisionAssist = () => {
      // 先翻转界面（身份未解析时只留在内存，解析后由该身份落盘）；换账号绝不继承同意。
      decisionAssistState.toggle()
      decisionAssistOwner = decisionAssistState.owner
    }
    const resolveDecisionAssistUser = async () => {
      // 浏览器登录态已有缓存身份时不必再问服务端
      if (decisionAssistUser(getCurrentUser(), null)) { chatSuggestions.sync(); return syncDecisionAssistPreference() }
      try {
        const res = await getCurrentUserApi()
        decisionAssistResolvedUser = res && res.code === 0 && res.data ? res.data : null
      } catch (e) {
        decisionAssistResolvedUser = null
      }
      syncDecisionAssistPreference()
      chatSuggestions.sync()
    }
    // 上一轮实际发出的模式：答问题卡、续写都是在接那一轮，不按输入框当前模式走——
    // 计划卡「执行」以 AGENT 起跑，输入框仍停在 PLAN，而 PLAN 不下发写入工具（dev-board#1978）
    let lastRunMode = null
    const continuationMode = () => lastRunMode || currentModeId.value
    const sendMessage = (options) => {
      // Only a truly new turn (when no turn is currently streaming) invalidates the previous turn's
      // permit/clientRequestId. Steer or queue while a turn is running keeps that turn alive.
      const continuingRun = typeof isStreaming !== 'undefined' && isStreaming && isStreaming.value === true
      const clientRequestId = beginPptTurn(options && options.clientRequestId, { continuingRun })
      lastRunMode = options.mode || lastRunMode
      return sendAgentMessage({
      // 眼前开着助理写的文件：每条发送路径都要带（有当前文档时 useAgentStream 会丢掉它，dev-board#2588）
      assistantFileOpen: props.assistantFileOpen,
      // 此刻开着的那份，用户摘掉「当前文档」也照记：只用来核对编辑器指令，不发给后端
      fileId: props.activeTab?.id ?? null,
      ...options,
      ownAccountProvider: options.ownAccountProvider !== undefined
        ? options.ownAccountProvider
        : (conversationSelectedProvider.value || null),
      clientRequestId,
      decisionAssistEnabled: Object.prototype.hasOwnProperty.call(options, 'decisionAssistEnabled')
        ? options.decisionAssistEnabled === true && decisionAssistState.ownerStillCurrent(options.decisionAssistOwner)
        : syncDecisionAssistPreference(),
    }) }
    const refreshDecisionAssistPreference = () => { syncDecisionAssistPreference(true); chatSuggestions.sync() }
    // X39：接着写中途断开的回答。续写追加进同一个气泡；后端不落用户行、写回同一条回答。
    const continueAnswer = async (bubble) => {
      if (!bubble || bubble.isStreaming) return
      await sendMessage({
        prompt: 'continue',
        projectId: props.projectId,
        modelId: currentModelId.value,
        mode: continuationMode(),
        skillIds: currentSkillIds(),
        continueBubble: bubble,
      })
    }
    // X39：断开之后文档又保存过，就不再提供「继续」（续写会基于过期的正文）。保守：任一文件保存都算。
    const markDocumentChangedSinceCut = () => {
      for (const b of bubbles.value) {
        if (b && b.role === 'ASSISTANT' && b.errorNotice && b.cutAt) b.documentChangedSinceCut = true
      }
    }
    let stopLocalServiceWatch = null
    onMounted(() => {
      window.addEventListener('focus', refreshDecisionAssistPreference)
      window.addEventListener('storage', refreshDecisionAssistPreference)
      uni.$on('awd:identity-updated', resolveDecisionAssistUser)
      uni.$on('awd:file-saved', markDocumentChangedSinceCut)
      resolveDecisionAssistUser()
      // C34 leftover (dev-board#1868): the local service is back after a crash/restart → the chat stream
      // reconnects at once, so the interrupted run's Resume banner appears without a reload
      stopLocalServiceWatch = watchLocalServiceRecovery(host.backend, () => window.dispatchEvent(new Event('awd:local-service-recovered')))
    })
    onBeforeUnmount(() => {
      window.removeEventListener('focus', refreshDecisionAssistPreference)
      window.removeEventListener('storage', refreshDecisionAssistPreference)
      uni.$off('awd:identity-updated', resolveDecisionAssistUser)
      uni.$off('awd:file-saved', markDocumentChangedSinceCut)
      if (stopLocalServiceWatch) { stopLocalServiceWatch(); stopLocalServiceWatch = null }
    })

    const inputPrompt = ref('')
    const richInput = ref(null)
    const submissionTracker = { failed: null, inflight: {} }
    const followUpMode = ref('steer')
    try {
      followUpMode.value = uni.getStorageSync('awd_agent_follow_up_mode') === 'queue' ? 'queue' : 'steer'
    } catch (e) { /* storage unavailable */ }
    const pendingInbox = computed(() => pendingInboxItems(inboxState))
    /**
     * 「这条会话现在有没有轮次在跑」（dev-board#802），决定 steer 项要不要露出「立即发送」。
     *
     * 判据就是 isStreaming：切回一条后台仍在跑的会话时，后端 connect 必发的
     * run_state=RUNNING 会把它置起（见 useAgentStream 的 run_state 分支），所以它不只是
     * 「本窗口从头看到尾的那一轮」。
     *
     * **刻意不再与 agentRunStatus === 'RUNNING' 取或**：用户点停止之后，本地 isStreaming
     * 立刻置 false，而 agentRunStatus 要等后端的 cancelled 事件才落终态——SSE 正好死了的话
     * 它会永远停在 RUNNING。而「点了停止，插话卡住」恰恰是本卡要修的那条链，用一个可能
     * 永远不归位的状态去挡救命按钮，等于把病灶换了个地方。宁可多显示一次：真有轮次在跑时
     * 点它，后端 acceptInboxSubmission 是幂等的（进去先查活跃轮次，有就原样返回）。
     */
    const inboxRunActive = computed(() => isStreaming.value)
    /**
     * 输入框占位语（用户控制 1）：轮次在跑时告诉用户「现在打字会怎样」——
     * 插话模式下一步就改方向，排队模式等这轮做完再跑。判据与发送路径同源
     * （isStreaming + followUpMode），不另起状态。空态那只输入框只在没轮次时出现，不用跟。
     */
    // 常驻条读的是正在写的那条助手气泡（插话会另起一段，取最后一条即可）
    const nowDoingBubble = computed(() => {
      if (!isStreaming.value) return null
      for (let i = bubbles.value.length - 1; i >= 0; i--) {
        if (bubbles.value[i].role === 'ASSISTANT') return bubbles.value[i]
      }
      return null
    })
    // Round-5 P2 #5: 顶栏已完整展示项目名，右栏副标题展示当前对话标题（无标题时为「新对话」），不再重复截断项目名
    const chatHeaderTitle = computed(() => {
      const explicit = (props.conversationTitle || '').trim()
      if (explicit) return explicit
      const cid = currentConversationId.value
      if (cid && Array.isArray(props.recentHistory)) {
        const hit = props.recentHistory.find(c => c && String(c.conversationId || c.id) === String(cid))
        if (hit && hit.title && String(hit.title).trim()) return String(hit.title).trim()
      }
      return t('chat.newConversation')
    })
    const projectNameEl = ref(null)
    const projectNameOverflow = ref(false)
    let projectNameObserver = null
    const syncProjectNameOverflow = (ev) => {
      const target = (ev && ev.currentTarget) || projectNameEl.value
      const node = target && (target.$el || target)
      projectNameOverflow.value = !!(node && node.scrollWidth > node.clientWidth + 1)
    }
    const attachProjectNameObserver = () => {
      projectNameObserver?.disconnect()
      projectNameObserver = null
      const node = projectNameEl.value && (projectNameEl.value.$el || projectNameEl.value)
      if (!node) return
      syncProjectNameOverflow()
      if (typeof ResizeObserver !== 'undefined') {
        projectNameObserver = new ResizeObserver(() => syncProjectNameOverflow())
        projectNameObserver.observe(node)
      }
    }
    watch([() => props.projectName, chatHeaderTitle], () => nextTick(() => syncProjectNameOverflow()))
    onMounted(() => nextTick(() => attachProjectNameObserver()))
    onBeforeUnmount(() => { projectNameObserver?.disconnect(); projectNameObserver = null })

    // 交办标签（拍摄第一轮）：「交办」/「交办 2」（在办条数）/「交办 · 已暂停」（有交办但都停着；最窄的栏里只剩「交办」，
    // 已暂停仍在描述里）
    const assignmentsLabel = computed(() => {
      const summary = props.assignmentsSummary || {}
      const active = Number(summary.active) || 0, total = Number(summary.total) || 0
      if (active > 0) return { text: t('assignments.header.active', { count: active }), state: '' }
      return { text: t('assignments.header.label'), state: total > 0 ? t('assignments.header.paused') : '' }
    })
    // Round-2 P0: live elapsed timer for persistent standing-assignment status strip (zero silent wait gap)
    const activityNow = ref(Date.now())
    let activityTimer = null
    const stopActivityTimer = () => { if (activityTimer) { clearInterval(activityTimer); activityTimer = null } }
    watch(() => !!props.assignmentsActivity, active => {
      stopActivityTimer()
      if (active) {
        activityNow.value = Date.now()
        activityTimer = setInterval(() => { activityNow.value = Date.now() }, 1000)
      }
    }, { immediate: true })
    onBeforeUnmount(stopActivityTimer)
    const parseActivityStart = (value) => {
      if (!value) return null
      if (typeof value === 'number') return Number.isFinite(value) ? value : null
      const s = String(value).trim()
      const m = /^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})(?::(\d{2}))?/.exec(s)
      if (m && !/[zZ]|[+-]\d{2}:?\d{2}$/.test(s)) {
        return new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), Number(m[4]), Number(m[5]), Number(m[6] || 0)).getTime()
      }
      const ts = Date.parse(s)
      return Number.isFinite(ts) ? ts : null
    }
    const assignmentActivityBanner = computed(() => {
      const act = props.assignmentsActivity
      if (!act) return null
      const startMs = parseActivityStart(act.startedAt)
      let elapsed = ''
      if (startMs != null) {
        const sec = Math.max(0, Math.floor((activityNow.value - startMs) / 1000))
        elapsed = `${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, '0')}`
      }
      let text = ''
      if (act.phase === 'waiting') {
        text = act.count === 1 && act.target
          ? t('assignments.activity.waitingFile', { file: act.target })
          : t('assignments.activity.waitingMany', { count: act.count || 1 }, act.count || 1)
      } else {
        text = act.target
          ? t('assignments.activity.runningFile', { file: act.target })
          : t('assignments.activity.runningGeneric', { title: act.title || t('assignments.title') })
      }
      const sub = act.title && !text.includes(act.title) ? act.title : ''
      const tooltip = sub ? `${text} · ${sub}` : text
      return { phase: act.phase, text, sub, elapsed, tooltip }
    })
    const composerPlaceholder = computed(() => {
      const lead = !isStreaming.value ? t('chat.inputPlaceholder')
        : followUpMode.value === 'queue' ? t('chat.inputPlaceholderQueue') : t('chat.inputPlaceholderSteer')
      return props.assistantMode ? lead : lead + '\n' + t('chat.inputKeysHint') // 那行提示里有「@ 引用文件」，助理对话没有
    })
    const messageList = ref(null)
    const messageContent = ref(null)
    // 内容没变的轮次要保持同一个 turn 对象（dev-board#811 K31）：模板上那条 v-memo
    // 以它为第一依赖，身份一变就整棵重建。**这个 cache 必须是普通对象，不能进响应式数据**
    // ——它每次求值都会被写一遍，放进 ref/reactive 会让 computed 自己把自己弄脏。
    const turnCache = {}
    const chatTurns = computed(() => buildChatTurns(bubbles.value, {
      isStreaming: isStreaming.value, runStatus: agentRunStatus.value, cache: turnCache
    }))
    // 待处理定位条：长会话里反问卡/审批卡会被滚出视野，用户既看不见也回不去（#663）。
    // 只在「确实测量到它不在可视区」时出现——看得见的卡再挂一条提示只是噪音。
    const attentionTarget = computed(() => pendingAttention(chatTurns.value))
    const attentionOffscreen = ref(false)
    const syncAttentionLocator = () => {
      const target = attentionTarget.value
      // 贴着底读就一定看得见这张卡（它恒是最后一条）——历史回灌那一帧 DOM 已渲染、
      // 自动贴底还没执行，不挡住的话浮条会闪一下再自己消失。
      attentionOffscreen.value = !followLatest.value && !!target && isMessageOffscreen({ index: target.index, target: 'attention' })
    }
    const { followLatest, addWithoutMoving, handleMessageScroll, scrollToBottom, navigateToMessage, isMessageOffscreen } =
      useChatReadingPosition(messageList, messageContent, () => syncAttentionLocator())
    // 气泡答完要不要马上把步骤收起来：人正往上翻着读时先不收
    provide('chatReading', () => !followLatest.value)
    // 事务所里思考一律是收着的一行字；另外两种布局照旧
    provide('quietThinking', computed(() => !!props.pane))
    watch(attentionTarget, syncAttentionLocator, { flush: 'post' })
    const attentionNotice = computed(() => {
      const target = attentionOffscreen.value ? attentionTarget.value : null
      if (!target) return null
      return { index: target.index, key: target.kind === 'question' ? 'chat.attentionLocatorQuestion' : 'chat.attentionLocatorApproval', n: target.count }
    })
    const jumpToAttention = () => {
      const notice = attentionNotice.value
      const card = notice && navigateToMessage({ index: notice.index, target: 'attention' })
      if (!card) return
      // 滚到位还不够：长会话里卡片和周围的正文长得一样，不闪一下用户仍要自己找。
      card.classList.add('chat-attention-flash')
      setTimeout(() => card.classList.remove('chat-attention-flash'), 1600)
      syncAttentionLocator()
    }
    // 钢琴键会话导航（dev-board#791 K12）：当前在看哪一轮。
    // observer 只观察轮级元素（几十个），**不观察每条消息**，更不在 scroll 回调里逐轮量
    // getBoundingClientRect——那正是长会话掉帧的写法。root 取滚动容器本身，当前轮 =
    // 视口内最靠上的那一轮（律师读到哪儿，哪一轮就顶在屏幕上沿）；顶边内缩 8% 是为了
    // 让只剩一条边还挂在上沿的上一轮及时让位给真正在读的那一轮。
    const activeTurnKey = ref('')
    const visibleTurnEls = new Map()
    let turnObserver = null
    const syncTurnObserver = () => {
      turnObserver?.disconnect()
      turnObserver = null
      visibleTurnEls.clear()
      const list = messageList.value?.$el || messageList.value
      if (!list || typeof IntersectionObserver === 'undefined') return
      turnObserver = new IntersectionObserver((entries) => {
        for (const entry of entries) {
          const key = entry.target.getAttribute('data-turn-key')
          if (!key) continue
          if (entry.isIntersecting) visibleTurnEls.set(key, entry.target)
          else visibleTurnEls.delete(key)
        }
        // 取「最靠上的那一轮」。这里现读 rect 而不是用回调里那份快照：仍然在屏的条目
        // 不会再来回调，存下来的坐标滚两下就过期了。命中的通常只有一两条。
        let best = null
        for (const [key, el] of visibleTurnEls) {
          const top = el.getBoundingClientRect().top
          if (!best || top < best.top) best = { key, top }
        }
        if (best) activeTurnKey.value = best.key
      }, { root: list, rootMargin: '-8% 0px 0px 0px', threshold: 0 })
      for (const el of list.querySelectorAll('[data-turn-key]')) turnObserver.observe(el)
    }
    // 轮次集合真的变了才重挂：chatTurns 每个 token 都会重算，跟着它重挂 200 个 observer
    // 就等于把「不在 scroll 里量 rect」这条纪律从另一头丢掉。
    const turnSignature = computed(() => {
      const turns = chatTurns.value
      return `${turns.length}|${turns[0]?.key || ''}|${turns.at(-1)?.key || ''}`
    })
    watch([turnSignature, messageList], () => nextTick(syncTurnObserver), { flush: 'post' })
    onBeforeUnmount(() => { turnObserver?.disconnect(); turnObserver = null })
    // 跳转必须复用 navigateToMessage：它和 isMessageOffscreen 共用同一个元素解析，
    // 自己 scrollTo 会变成「量一张卡、滚到另一张」。
    const handleTurnJump = ({ key, index }) => {
      if (!(index >= 0)) return
      activeTurnKey.value = key
      navigateToMessage({ index, target: 'turn' })
    }
    watch(currentConversationId, () => { followLatest.value = true })
    // 刷新后回到上次那段对话（dev-board#779 K7④）：会话 id 归本组件所有——新会话是
    // handleSubmit 现造的，工作台页那边的 currentConversationId 只在点历史时才更新，
    // 所以写在这里、读在工作台。清空（点了「新对话」）即抹掉记录。
    // 刻意不加 immediate：挂载那一刻 currentConversationId 还是 null，立刻回写会把
    // 工作台正要读的那条记录当场抹掉——恢复永远不会发生，而且一点报错都没有。
    watch(currentConversationId, (id) => { if (props.pane !== 'side') saveLastConversation(uniStorage, props.projectId, id) })
    watch(currentConversationId, (id) => emit('conversation-changed', id || null), { immediate: true })

    // Per-conversation own-AI account selection (0.100.0 items 735 + 920):
    // Each ChatInterface (main or cross-matter side pane) tracks its own conversation binding without mutating global or sibling panes.
    const pendingOwnAccount = ref(undefined)
    const conversationSelectedProvider = computed(() => {
      const cid = currentConversationId.value
      return cid ? conversationOwnAi.overrideOf(cid) : pendingOwnAccount.value
    })
    const conversationSelectedProblem = computed(() => {
      const cid = currentConversationId.value
      return cid ? conversationOwnAi.problemOf(cid) : ''
    })
    watch(currentConversationId, async (id, prev) => {
      if (id && !prev && pendingOwnAccount.value !== undefined) {
        conversationOwnAi.seed(id, pendingOwnAccount.value)
        pendingOwnAccount.value = undefined
        return
      }
      if (!id) {
        pendingOwnAccount.value = undefined
        return
      }
      pendingOwnAccount.value = undefined
      if (props.pane) {
        await conversationOwnAi.load(id)
        if (currentConversationId.value === id) refreshAiState(true)
      }
    }, { immediate: true })

    const pickConversationAiAccount = async ({ provider, conversationId }) => {
      const targetId = conversationId || currentConversationId.value
      const normalized = normalizeConversationBinding(provider ?? null)
      if (!targetId) {
        pendingOwnAccount.value = normalized
        return true
      }
      await conversationOwnAi.pick(targetId, provider || null)
      clearPersistedOwnModelId()
      await refreshChangedAiState()
      return true
    }

    // Context Files (for drag-drop file context)
    const contextFiles = ref([])

    // 上一轮已经带走、本轮继续沿用的附件 id（dev-board#793 K14 ③）。
    //
    // 病灶（审查 E-2）：原来收到 receipt 就把本次带走的 contextFiles 从草稿里过滤掉、
    // 连输入框里的内联标签一起清空。于是「把这份合同发给 AI → 它答了 → 再问一句
    // 『第 8 条有没有问题』」这个最自然的两轮交互里，第二轮的 system prompt 里
    // 已经没有任何 <file> 段——模型既看不到原文，也不知道那份文件的 fileId。
    // Office 插件那一侧的 attachedFiles 本来就跨轮保留，两端行为分叉。
    //
    // 现在：附件留着（下一轮照样带上，这才是 E-2 要的），只是渲染成淡态让用户知道
    // 「这是上一轮带过的」，随时可以点 × 摘掉、或点标签本体确认沿用（回到常态）。
    const carriedFileIds = ref([])
    // 输入框里还挂着上一轮带过的附件时才出提示；× 摘掉 / 退格删掉 / 点一下确认沿用后自然消失
    const carriedHintVisible = computed(() => carriedFileIds.value.some((id) =>
      contextFiles.value.some((f) => String(f.id) === id)))

    // Pasted Images (for paste/drop images)
    const pastedImages = ref([])
    // 发送时把粘贴图片上传成项目文件的那一小段窗口（此时 isStreaming 还是 false）
    const isUploadingPasted = ref(false)

    // 上下文层的各项上限（GET /api/ai/config 下发，长期原则 5「单一事实来源」）。
    // 拉不到时用与后端一致的兜底值——前端写死一份就是第二处事实来源。
    const contextLimits = ref({ ...DEFAULT_CONTEXT_LIMITS })

    // 当前文档 chip 是否被用户摘掉（dev-board#793 K14 ①，审查 E-8）。
    // **只活在组件里、不持久化**：摘除是「这一轮别带」的意思，不是一项设置。
    // 换会话/换项目时跟着组件状态一起复位。
    const activeDocDismissed = ref(false)
    watch(() => props.activeTab && props.activeTab.id, () => { activeDocDismissed.value = false })
    // 换项目：附件草稿里的 fileId 属于上一个项目，带过去后端 ToolFileGuard 必拒
    watch(() => props.projectId, () => { clearAttachmentDraft(); dropComponentPending() })

    /**
     * 输入框上方那枚「当前文档 · <名称>」chip 的数据（null = 不显示）。
     *
     * 合格性判据复用 activeTabContext.js 的 isContextEligibleTab（#914 K8）：
     * 浏览器标签、AI 计划 artifact、设置页这些虚拟标签不是文档，带给后端只会让
     * read_document 抛 NumberFormatException，异常文案被当成正文注进 <active_document>。
     */
    const activeDocChip = computed(() => {
      if (activeDocDismissed.value) return null
      const tab = props.activeTab
      if (!isContextEligibleTab(tab)) return null
      return { id: String(tab.id), name: tab.name || '' }
    })

    const dismissActiveDoc = () => { activeDocDismissed.value = true }

    // 当前文档选区 chip（dev-board#1430）：选中正文时自动浮出，点 × 仅本轮不带，重选或换标签即复位。
    const activeSelectionDismissed = ref(false)
    watch(
      [
        () => (typeof props.activeSelection === 'string' ? props.activeSelection : props.activeSelection?.text),
        () => (props.activeSelection && typeof props.activeSelection === 'object' ? props.activeSelection.fileId : null),
        () => props.activeTab && props.activeTab.id,
      ],
      () => { activeSelectionDismissed.value = false }
    )
    const activeSelectionChip = computed(() => {
      if (activeSelectionDismissed.value) return null
      return buildActiveSelectionChip(props.activeSelection, activeDocChip.value)
    })
    const dismissActiveSelection = () => { activeSelectionDismissed.value = true }

    // 「不给 AI 看」开关关着时（dev-board#2801），「可能读过原件」那条不显示
    const shownContextNotices = (list) => (list || []).filter(n => aiBlockedFeatureOn() || !n || n.kind !== 'ai_blocked_earlier')
    /**
     * 一条 context_notice 的人话（dev-board#801 K21 ⑦）。
     *
     * 六种 kind 对用户是六句不同的话，混成一句「未能处理」等于什么都没说：
     * 该换模型的、该少贴几张的、该压缩图片的、该删掉几份材料的，处置完全不同。
     * 认不出的 kind 回退成一句通用说明——后端将来加新 kind 时，
     * 老前端也不该把它整条吞掉（那就又变回静默降级了）。
     */
    const contextNoticeText = (n) => {
      const name = n && n.name ? n.name : t('chat.contextNoticeThisFile')
      switch (n && n.kind) {
        case 'deferred': return t('chat.contextNoticeDeferred', { count: n.detail || '' })
        case 'truncated': return t('chat.contextNoticeTruncated', { name, chars: n.detail || '' })
        case 'dropped': return t('chat.contextNoticeDropped', { name, max: n.detail || '' })
        case 'ocr_fallback': return t('chat.contextNoticeOcrFallback', { name })
        case 'image_limit': return t('chat.contextNoticeImageLimit', { name, max: n.detail || '' })
        case 'image_too_large': return t('chat.contextNoticeImageTooLarge', { name })
        case 'unreadable': return t('chat.contextNoticeUnreadable', { name })
        // 本轮材料正文的合计额度用完了（dev-board#812 K32 ⑦）。刻意不并进 'dropped'：
        // 那句话说的是「一轮最多带 N 份材料」、detail 是份数，而这里的 detail 是字数，
        // 套进去会渲染成「一轮最多带 120000 份材料」。
        case 'budget_exhausted': return t('chat.contextNoticeBudgetExhausted', { name, max: n.detail || '' })
        // 整轮的处境而不是某一份材料：上下文超出模型窗口且压不动了（K32 ⑥）。
        // 它不带 name，所以文案里不出现文件名。
        case 'overflow': return t('chat.contextNoticeOverflow')
        // AI 脱敏读不到加密的项目映射表（dev-board#1897）：只说事实和去处，不带文件名
        case 'sensitive_mapping_not_applied': return t('chat.contextNoticeSensitiveMappingNotApplied')
        // 设为「不给 AI 看」的文件（dev-board#2801）：没有交给 AI
        case 'ai_blocked': return t(aiBlockedFeatureOn() ? 'fileTree.aiAccessChatNotice' : 'fileTree.aiAccessChatNoticeOff', { name })
        // 设标记以前这段对话可能已经读过原件：提示一次，由律师决定要不要新开
        case 'ai_blocked_earlier': return t('fileTree.aiAccessEarlier')
        // 还原出来的文件（开关关着时）：说清楚含有真实信息、请用脱敏后的那一份
        case 'ai_blocked_restored': return t('fileTree.aiAccessRefusalRestored')
        // Notes in local-AI-only folders that match the question (dev-board#3009): the detail is only a count
        case 'local_only_withheld': return t('vault.localAiWithheld', { count: n.detail })
        // 案件对话的编辑器命令被拦下：开着的是助理写的文件。与给模型的回执是同一句
        case 'assistant_file': return t('assistants.file.notInMatter')
        default: return t('chat.contextNoticeGeneric', { name })
      }
    }

    // Model Selection
    // 模型清单唯一来源是后端 GET /api/ai/models（后端 AllowedModels 白名单派生）。
    // 这里曾经硬编码过 8 条，是「三份互不同步的事实来源」之一：前端写的 id 一旦
    // 不在白名单里，工厂会静默回落成默认模型——用户以为在用贵模型，实际不是。
    const availableModels = ref([])
    // D38：清单为空时是哪种情况（'signin' / 'loading' / 'failed'），由 ModelSelectorDropdown 说清楚
    const modelsState = ref('loading')
    const defaultModelId = ref('')
    // 网络区域判定依据（后端本机 JVM 信号判的，不是官网回传、也不是 navigator.language）：
    // 境内清单里不含国际档模型，这句人读的判据用来解释「国际模型为什么不见了」
    const networkRegionBasis = ref('')
    // item 302: some closed-weight models were hidden for region reasons (one line in the model menu)
    const modelsRegionLimited = ref(false)
    // 价格显示口径（dev-board#853）：实付价（平台通道，站点币种）还是厂商美元标价，
    // 由后端按供应商与官网扣费汇率决定，前端只负责写出来（见 ModelSelectorDropdown）
    const modelPriceDisplay = ref(null)

    const currentModelId = ref('')
    const currentModelName = computed(() => {
      if (currentModelId.value === 'auto') {
        const routedName = routedModelInfo.value?.effectiveModelName
        return routedName
          ? t('chat.autoModelRoutedLabel', { name: routedName })
          : t('chat.autoModelName')
      }
      const hit = availableModels.value.find(m => m.id === currentModelId.value)
      return hit ? hit.name : (currentModelId.value || t('chat.selectModel'))
    })

    // 模型选择持久化以供组件重建恢复；工作台也会通过 v-show 保留聊天实例，
    // 此时刷新目录须保留当前选择，不能因重新读取清单而悄悄改计价对象。
    const MODEL_STORAGE_KEY = 'ai_selected_model'
    // Own-account manual picks are stored separately from official `ai_selected_model` so switching
    // to a user's own account and back never overwrites official 'auto' or pins a shared model ID.
    const OWN_MODEL_STORAGE_KEY = 'ai_selected_model_own'

    const readPersistedModelId = (isOwnAccount = false) => {
      try {
        const v = uni.getStorageSync(isOwnAccount ? OWN_MODEL_STORAGE_KEY : MODEL_STORAGE_KEY)
        // uni 的 storage 会按写入类型还原，非字符串一律视为脏数据丢弃
        return typeof v === 'string' ? v.trim() : ''
      } catch (e) {
        console.warn('[ChatInterface] 读取模型选择失败:', e)
        return ''
      }
    }

    const persistModelId = (id, isOwnAccount = false) => {
      try {
        if (isOwnAccount) {
          uni.setStorageSync(OWN_MODEL_STORAGE_KEY, id || '')
          return
        }
        uni.setStorageSync(MODEL_STORAGE_KEY, id || '')
        // 设置页的「默认模型」提示要如实反映对话框的当前选择（巡检 1203-1530）
        uni.$emit?.('awd:composer-model-changed', id || '')
      } catch (e) {
        console.warn('[ChatInterface] 保存模型选择失败:', e)
      }
    }

    const clearPersistedOwnModelId = () => {
      try {
        if (typeof uni.removeStorageSync === 'function') uni.removeStorageSync(OWN_MODEL_STORAGE_KEY)
        else uni.setStorageSync(OWN_MODEL_STORAGE_KEY, '')
      } catch (e) { /* ignore */ }
    }

    // 按厂商分组；region=INTERNATIONAL 的组排在后面并标注「需国际网络」
    const modelGroups = computed(() => {
      const byPlace = processingGroups(availableModels.value, t)
      if (byPlace) return byPlace
      const groups = []
      const index = new Map()
      for (const m of availableModels.value) {
        const key = `${m.region}|${m.vendor}`
        let g = index.get(key)
        if (!g) {
          g = { key, vendor: m.vendor || t('chat.vendorOther'), region: m.region, models: [] }
          index.set(key, g)
          groups.push(g)
        }
        g.models.push(m)
      }
      // 组内顺序保持后端下发顺序（白名单里已按国内在前、同厂商相邻排好）
      return groups.sort((a, b) => (a.region === 'INTERNATIONAL' ? 1 : 0) - (b.region === 'INTERNATIONAL' ? 1 : 0))
    })

    const applyModelSelection = (id) => {
      if (id === 'auto') {
        currentModelId.value = 'auto'
        return
      }
      const hit = availableModels.value.find(m => m.id === id)
      currentModelId.value = hit ? hit.id : (id || '')
    }

    // 思考深度：只有事务所的输入框旁有得选，别的布局看不到也就不带
    const pickedEffort = ref(String(uni.getStorageSync(EFFORT_KEY) || ''))
    const currentModelEfforts = computed(() => props.pane ? modelEfforts(availableModels.value, currentModelId.value) : [])
    const currentEffort = computed(() => usableEffort(currentModelEfforts.value, pickedEffort.value))
    const pickEffort = (level) => {
      pickedEffort.value = level
      uni.setStorageSync(EFFORT_KEY, level)
    }

    // 当前模型能不能直接读图。**三态**：true 支持 / false 不支持 / null 未知。
    // 「未知」不许并到 false：拉不到模型目录时 availableModels 是空数组而 currentModelId
    // 还留着上次的值，applyModelSelection 也允许选中清单外的旧 id——把 undefined 当不支持，
    // 就会在这两种情况下对所有模型误报「不支持读图」。未知一律不提示。
    const currentModelVision = computed(() => {
      if (currentModelId.value === 'auto') {
        if (!availableModels.value.length) return null
        return availableModels.value.some(m => m.vision === true)
      }
      const hit = availableModels.value.find(m => m.id === currentModelId.value)
      if (!hit || typeof hit.vision !== 'boolean') return null
      return hit.vision
    })

    /**
     * 「当前模型看不了图」的常驻提示文案键（空串 = 不提示）。
     *
     * 判据在 chatContextLimits.js，与 Office 插件的 visionNotice 同一套：
     * **只要附件里有图就恒提示**。原来这条提示嵌在 `v-if="pastedImages.length > 0"`
     * 的缩略图块里，从文件树拖进来的项目图片（走 contextFiles）完全不触发——
     * 用户把一张现场照片拖进对话、模型读不了图时界面上没有任何线索，
     * 而模型收到的是 OCR 转写文本，回答里的数字可能是识别错的（审查 E-6）。
     *
     * activeDoc：预览标签里打开一张 jpg 时，它以「当前文档」chip 随消息上送，
     * 既不在 pastedImages 也不在 contextFiles 里，原来这条路零提示（dev-board#1013）。
     */
    const visionNotice = computed(() => visionNoticeKey({
      modelVision: currentModelVision.value,
      pastedImages: pastedImages.value,
      contextFiles: contextFiles.value,
      // chip 只有 id/name，fileType 从 activeTab 补上——与发送时 activeContext 的形状一致，两条判据都能命中
      activeDoc: activeDocChip.value
        ? { ...activeDocChip.value, fileType: props.activeTab ? props.activeTab.fileType : '' }
        : null,
    }))

    // 选中读不了图的模型时说一声：降级是后端自动做的，不说用户会以为模型看到了图
    const noticeIfNoVision = (m) => {
      if (!m || m.vision !== false) return
      uni.showToast({ title: t('chat.modelNoVisionToast'), icon: 'none', duration: 3000 })
    }

    /** 选了可能离开内地的模型、又还没同意：先出同意卡，点了才换过去；输入框里写好的话不动 */
    const pendingModel = ref(null)
    const usePendingModel = () => {
      const m = pendingModel.value
      pendingModel.value = null
      if (m) useModel(m)
    }
    const switchToMainland = (m) => {
      pendingModel.value = null
      // The card may still be open after the user moved to an own AI account: an official model is not one of its models (dev-board#2863)
      if (!m || modelPriceDisplay.value?.channel === 'byok') return
      applyModelSelection(m.id)
      persistModelId(m.id)
      uni.showToast({ title: t('chat.modelConsentSwitched', { name: m.name }), icon: 'none', duration: 3000 })
    }
    let modelChoice = 0
    const selectModel = async (m) => {
      const choice = ++modelChoice
      pendingModel.value = null
      if (mayLeaveMainland(m, availableModels.value)) {
        // 查不到状态就照样出卡：宁可多问一次，后端那道闸也会拦
        const state = await getCrossBorderConsent().then(r => (r && (r.data || r)) || {}).catch(() => ({}))
        if (choice !== modelChoice) return   // 等的时候又选了别的
        if (!state.consentAt) {
          pendingModel.value = m
          return
        }
      }
      useModel(m)
    }

    const useModel = (m) => {
      console.log('Switching model to:', m.name)
      const isOwn = modelPriceDisplay.value?.channel === 'byok' || modelPriceDisplay.value?.channel === 'plan'
      applyModelSelection(m.id)
      persistModelId(m.id, isOwn)
      // 只提示不换模型：静默改用户的计价对象是这个面板治理过一轮的老毛病
      noticeIfNoVision(m)
    }

    let aiRefreshGeneration = 0
    let aiRefreshPromise = null
    let aiRefreshQueued = false
    let aiRefreshDisposed = false

    const loadModelCatalog = async (generation) => {
      if (!availableModels.value.length) modelsState.value = 'loading'
      try {
        // Mount/account/settings refreshes are passive; only an explicit AI action asks for login.
        const cid = (typeof props !== 'undefined' && props && props.pane && typeof currentConversationId !== 'undefined')
          ? (currentConversationId.value || undefined)
          : undefined
        const res = await fetchAiModels({ accountPrompt: false, conversationId: cid })
        if (generation !== aiRefreshGeneration || aiRefreshDisposed) return
        const list = Array.isArray(res?.models) ? res.models : []
        const prevIsOwnAccount = modelPriceDisplay.value?.channel === 'byok' || modelPriceDisplay.value?.channel === 'plan'
        const isOwnAccountCatalog = res?.priceDisplay?.channel === 'byok' || res?.priceDisplay?.channel === 'plan'
        modelsState.value = list.length ? 'signin' : 'failed'
        availableModels.value = list
        defaultModelId.value = res?.defaultModel || ''
        networkRegionBasis.value = res?.networkRegionBasis || ''
        modelsRegionLimited.value = showRegionNotice(res)
        modelPriceDisplay.value = res?.priceDisplay || null

        if (!list.length) {
          // 清单为空只有配置异常一种可能，此时不要伪造一个 id 发出去
          applyModelSelection('')
          return
        }

        // 默认模型取端点回的 defaultModel（DB 的 ai.defaultModel 优先于 yml），
        // 不能自己取清单第一条：那会与后端实际发出去的模型不一致
        const fallbackId = list.some(m => m.id === defaultModelId.value)
          ? defaultModelId.value
          : list[0].id

        // When using an own account (byok), only honor an explicit manual own-account pick
        // so Settings default-model changes take effect immediately in open chats; when switching
        // back from byok to official, read official storage instead of carrying over byok's model ID.
        const saved = isOwnAccountCatalog
          ? readPersistedModelId(true)
          : (prevIsOwnAccount ? readPersistedModelId(false) : (currentModelId.value || readPersistedModelId(false)))
        const savedModel = saved && list.find(m => m.id === saved || (Array.isArray(m.aliases) && m.aliases.includes(saved)))
        if (savedModel || (saved === 'auto' && !isOwnAccountCatalog)) {
          const restoredId = saved === 'auto' ? saved : savedModel.id
          applyModelSelection(restoredId)
          if (restoredId !== saved) persistModelId(restoredId, isOwnAccountCatalog)
          return
        }

        if (!saved && !isOwnAccountCatalog) {
          // 首次使用（未持久化过具体模型）时默认开启智能模式（auto），免除选模负担
          applyModelSelection('auto')
          persistModelId('auto', false)
          return
        }

        applyModelSelection(fallbackId)
        // INTERFACE.md §3 & REVIEW-FRONTEND-1 #6: when using own account, auto-selected defaults
        // stay in memory only and NEVER overwrite official `ai_selected_model` or own storage.
        if (isOwnAccountCatalog) {
          if (props.pane !== 'side') noticeIfNoVision(list.find(m => m.id === fallbackId))
          return
        }
        persistModelId(fallbackId, false)
        // item 302: a saved closed-weight pick the region rule removed falls back silently; anything else is announced
        if (!announceSavedModelFallback(saved, res)) return
        if (saved) {
          // 存过的模型已不在可用集合（被移出白名单，或换了网络区域后拿不到国际档）：
          // 换了模型就必须说一声，静默改计价对象是这次要修的老毛病
          uni.showToast({
            title: t('chat.modelUnavailableSwitch', { name: currentModelName.value }),
            icon: 'none',
            duration: 3000
          })
        } else {
          // 用户从没手动选过，默认模型是自动落到他头上的——今天的默认档恰好读不了图，
          // 「不支持看图」是常态而不是边缘情况，第一次落定就得说清楚。
          // 与上面那条互斥：两条 toast 叠在一起，后一条会顶掉前一条。
          if (props.pane !== 'side') noticeIfNoVision(list.find(m => m.id === fallbackId))
        }
      } catch (e) {
        // 拉不到目录不该让面板不可用：保留上次选择（可能为空），由发送时的后端校验兜底
        if (generation !== aiRefreshGeneration || aiRefreshDisposed) return
        console.warn('[ChatInterface] 加载模型目录失败:', e)
        // D38：没登录才说「请登录」，已登录却拿不到就给「重试」
        modelsState.value = modelsSignedOut(e) ? 'signin' : 'failed'
        const saved = readPersistedModelId(modelPriceDisplay.value?.channel === 'byok' || modelPriceDisplay.value?.channel === 'plan')
        if (saved && !currentModelId.value) applyModelSelection(saved)
      }
    }

    // Agent Mode Selection (Ask, Plan, Agent)
    const ALL_MODES = [
      { id: 'AGENT', name: t('chat.modeAgentName'), nameKey: 'chat.modeAgentName', icon: '', desc: t('chat.modeAgentDesc'), descKey: 'chat.modeAgentDesc' },
      { id: 'ASK', name: t('chat.modeAskName'), nameKey: 'chat.modeAskName', icon: '', desc: t('chat.modeAskDesc'), descKey: 'chat.modeAskDesc' },
      { id: 'PLAN', name: t('chat.modePlanName'), nameKey: 'chat.modePlanName', icon: '', desc: t('chat.modePlanDesc'), descKey: 'chat.modePlanDesc' }
    ]
    // 当前供应商（GET /api/ai/config 的 activeProvider）：模型目录端点不回 provider，
    // 而模式可选范围是按供应商定的，只能另取这个信号
    const activeProvider = ref('')
    const ownAccountProvider = ref('')
    const ownAccountAskOnly = ref(false)
    const isOwnPlanAccount = computed(() =>
      String(activeProvider.value).toUpperCase() === 'OWN_ACCOUNT' && isPlanProvider(ownAccountProvider.value)
    )
    // INTERFACE-PLANS §5: smart tool preselection only exists on OpenRouter; hide switch on plans & non-OpenRouter own accounts.
    const hideDecisionAssist = computed(() =>
      String(activeProvider.value).toUpperCase() === 'OWN_ACCOUNT' && String(ownAccountProvider.value || '').toLowerCase() !== 'openrouter'
    )
    // 本地 Ollama（或 INTERFACE.md §2 的 ownAccountAskOnly，如本机地址 custom）只支持 ASK：
    // 选 AGENT/PLAN 会报错或不能改文件，所以在选择器里收回到只问答
    const isLocalOnlyProvider = computed(() => String(activeProvider.value).toUpperCase() === 'OLLAMA' || ownAccountAskOnly.value === true)
    // 巡检 1203-0430：决策辅助只走 OpenRouter，国内平台（百炼）通道不跑——后端按同一判据下发；取不到按可用处理
    const decisionAssistAvailable = ref(true)
    const availableModes = computed(() => {
      const list = isLocalOnlyProvider.value ? ALL_MODES.filter(m => m.id === 'ASK') : ALL_MODES
      return list.map(m => ({ ...m, name: t(m.nameKey), desc: t(m.descKey) }))
    })
    const localModeNotice = computed(() =>
      isLocalOnlyProvider.value ? t('chat.localModeNotice') : ''
    )

    // 律师刻意选的 Ask / Plan 要跨重载与重启保留（patrol 1205-0330）：之前每次挂载都回到 Agent，
    // 也就是会直接改文件的那一档，只有角落的小标签变了。口径同上面的模型选择。
    const MODE_STORAGE_KEY = 'ai_selected_mode'
    const readPersistedMode = () => {
      try {
        const v = uni.getStorageSync(MODE_STORAGE_KEY)
        return ALL_MODES.find(m => m.id === v) || null
      } catch (e) {
        return null
      }
    }
    const initialMode = readPersistedMode() || ALL_MODES[0]
    const currentModeId = ref(initialMode.id)

    // persist=false：系统替用户收回的（本地供应商只能 Ask）不覆盖用户自己的选择
    const selectMode = (mode, { persist = true } = {}) => {
      console.log('Switching agent mode to:', mode.name)
      currentModeId.value = mode.id
      if (persist) {
        try { uni.setStorageSync(MODE_STORAGE_KEY, mode.id) } catch (e) { /* storage 不可用：本次会话仍生效 */ }
      }
    }

    // 「⋯」里的两个开关只在「先给计划」「只回答」与默认的智能体之间切换
    const setModeById = (id) => {
      const mode = availableModes.value.find(m => m.id === id)
      if (mode) selectMode(mode)
    }
    // 没有可用模型时才在输入框上方说一句（模型选择本身已收进「⋯」）
    const modelsUnavailable = computed(() => !availableModels.value.length && modelsState.value !== 'loading')
    const signInForModels = () => requireAccount({ reason: 'ai' })

    const loadAiProvider = async (generation) => {
      try {
        const cid = (typeof props !== 'undefined' && props && props.pane && typeof currentConversationId !== 'undefined')
          ? (currentConversationId.value || undefined)
          : undefined
        const res = await getAiConfig({ conversationId: cid })
        if (generation !== aiRefreshGeneration || aiRefreshDisposed) return
        activeProvider.value = res?.activeProvider || ''
        ownAccountProvider.value = res?.ownAccountProvider || ''
        ownAccountAskOnly.value = res?.ownAccountAskOnly === true
        decisionAssistAvailable.value = res?.decisionAssistAvailable !== false
        // 上下文上限随同一条配置下发（dev-board#801 K21 ⑧）：前端拦截用的数字
        // 与后端真正执行的必须是同一份，各写一份的表现是「界面说还能加、后端已经在丢」
        contextLimits.value = normalizeContextLimits(res?.contextLimits)
      } catch (e) {
        // 读取失败时保留上一次的供应商与「只能问答」状态，避免未登录官方的自带账户用户被误判为官方而弹登录
        if (generation !== aiRefreshGeneration || aiRefreshDisposed) return
        console.warn('[ChatInterface] 加载 AI 供应商配置失败:', e)
      }
      // 供应商是本地档时把当前模式收回 ASK：默认值是 AGENT，不收就会一发即报错
      if (isLocalOnlyProvider.value && currentModeId.value !== 'ASK') {
        selectMode(ALL_MODES.find(m => m.id === 'ASK'), { persist: false })
      }
    }

    // Persistent chats survive settings/account changes. Coalesce opens; invalidate old
    // responses on change events and follow them with one fresh pair of requests.
    const refreshAiState = (invalidate = false) => {
      if (aiRefreshDisposed) return
      if (aiRefreshPromise) {
        if (invalidate) {
          aiRefreshGeneration++
          aiRefreshQueued = true
        }
        return aiRefreshPromise
      }
      aiRefreshPromise = (async () => {
        do {
          aiRefreshQueued = false
          const generation = ++aiRefreshGeneration
          await Promise.all([loadModelCatalog(generation), loadAiProvider(generation)])
        } while (aiRefreshQueued && !aiRefreshDisposed)
      })().finally(() => { aiRefreshPromise = null })
      return aiRefreshPromise
    }
    const refreshChangedAiState = () => {
      // 上一个账户还没定下来的选择作废
      modelChoice++
      pendingModel.value = null
      return refreshAiState(true)
    }
    const onAiConfigChanged = () => {
      clearPersistedOwnModelId()
      refreshChangedAiState()
    }

    // All external AI requires an account, including legacy OPENROUTER settings.
    // Only explicit local Ollama can run without an account.
    const ensureAiAccount = async () => {
      if (!requiresAiAccount(activeProvider.value)) return true
      return requireAccount({ reason: 'ai' })
    }

    // ---- Skill：本轮生效清单 + 主动选择 ----
    // 两个来源刻意分开：
    // - 手动选的（selectedSkillIds）是本地状态，勾上立刻可见、可以 × 掉，不必等发完消息；
    // - 自动命中的（activeSkills 里 source==='auto'）只能由后端在轮次开始时告诉我们，
    //   前端没有触发词表也不该有第二份（那是又一份会漂移的副本）。
    // 后端 skill_update 里的 manual 条目只是回执，渲染仍以本地选择为准——否则第一条消息发出去
    // 之前，用户勾了却什么都看不见。
    const showSkillDropdown = ref(false)
    // D9/D10：下拉原来靠一层全屏透明遮罩收起——遮罩吃掉了点击（点设置导航「没反应」），
    // Esc 也关不掉。改成捕获阶段监听：点到下拉与触发器之外就收起，点击照常落到目标上；
    // Esc 与窗口失焦（点进编辑器 webview）也收起。
    const DROPDOWN_ZONE = '.mode-selector, .model-selector, .skill-selector, .mode-dropdown, .model-dropdown, .skill-dropdown, .chat-more-anchor'
    // 右上角「⋯」菜单（dev-board#2460 方案 B）：模式、模型、编辑规则、高级设置收在这里
    const showMoreMenu = ref(false)
    const moreMenuModelOpen = ref(false)
    const closeChatDropdowns = () => { showSkillDropdown.value = false; showMoreMenu.value = false; moreMenuModelOpen.value = false }
    const toggleMoreMenu = () => {
      const open = !showMoreMenu.value
      closeChatDropdowns()
      showMoreMenu.value = open
      if (open) refreshAiState()
    }
    const openModelPicker = () => {
      closeChatDropdowns()
      moreMenuModelOpen.value = true
      showMoreMenu.value = true
      refreshAiState()
    }
    const onDropdownOutsidePointer = (e) => {
      const target = e && e.target
      if (target && typeof target.closest === 'function' && target.closest(DROPDOWN_ZONE)) return
      closeChatDropdowns()
    }
    // Esc 关「⋯」菜单时焦点回到「⋯」按钮，不掉到页面上；点外面关时焦点跟着点击走，不抢回来
    const moreBtn = ref(null)
    const closeMoreMenuByKey = () => {
      const active = typeof document !== 'undefined' ? document.activeElement : null
      const inMenu = !!(showMoreMenu.value && active && typeof active.closest === 'function' && active.closest('.chat-more-menu'))
      closeChatDropdowns()
      const btn = moreBtn.value && (moreBtn.value.$el || moreBtn.value)
      if (inMenu && btn && typeof btn.focus === 'function') btn.focus()
    }
    const onDropdownKeydown = (e) => { if (e && e.key === 'Escape') closeMoreMenuByKey() }
    const detachDropdownListeners = () => {
      if (typeof document === 'undefined') return
      document.removeEventListener('pointerdown', onDropdownOutsidePointer, true)
      document.removeEventListener('keydown', onDropdownKeydown, true)
      window.removeEventListener('blur', closeChatDropdowns)
    }
    watch(() => showSkillDropdown.value || showMoreMenu.value, (open) => {
      detachDropdownListeners()
      if (!open || typeof document === 'undefined') return
      document.addEventListener('pointerdown', onDropdownOutsidePointer, true)
      document.addEventListener('keydown', onDropdownKeydown, true)
      window.addEventListener('blur', closeChatDropdowns)
    })
    onBeforeUnmount(detachDropdownListeners)
    const availableSkills = ref([])
    const selectedSkillIds = ref([])

    // ASK 模式下 skill 整体不生效（不传工具、也不注入指引），选择器禁用并给出说明，
    // 而不是让用户勾一堆东西然后什么都不发生。
    const skillDisabledByMode = computed(() => currentModeId.value === 'ASK')

    // 非中文界面优先 name_en：/api/skills/list 不做语言过滤，展示名要自己按语言挑
    const skillDisplayName = (s) => {
      if (!s) return ''
      return (isEnglish() && s.nameEn) || s.name || s.id
    }

    const selectedSkills = computed(() =>
      selectedSkillIds.value
        .map(id => availableSkills.value.find(s => s.id === id) || { id, name: id })
        .map(s => ({ id: s.id, name: skillDisplayName(s), source: 'manual', justActivated: false }))
    )
    // 自动命中的技能：手动已选的不重复出条（后端也会把重叠的那枚标成 manual）
    const autoSkills = computed(() =>
      (activeSkills.value || []).filter(
        s => s.source === 'auto' && !selectedSkillIds.value.includes(s.id)
      )
    )
    // chip 行：手动在前（可移除），自动在后（新出现的会闪一下）。助理对话里没有技能入口，自动命中的也不列：摘不掉、也没处看说明
    const skillChips = computed(() =>
      skillDisabledByMode.value || props.assistantMode ? [] : [...selectedSkills.value, ...autoSkills.value]
    )

    // 已安装 Skill 为 0 时不显示选择器，避免输入区堆无用控件。
    // available=false 的一律不列：那些在当前应用语言下永远不会生效，能勾但不生效比看不见更糟。
    // builtinWorkflow=true 的高频内置工作流（合同审查、证据整理、法律意见书核查等）走懒人模式自动接管，
    // 不出现在手动勾选清单里，降低用户选择负担。
    const loadAvailableSkills = async () => {
      try {
        const res = await getSkills()
        const list = Array.isArray(res) ? res : (res?.data || [])
        availableSkills.value = selectableChatSkills(list)
        // 列表变了（管理员停用/卸载）就把选不中的清掉，别留一个永远不生效的 chip
        selectedSkillIds.value = selectedSkillIds.value.filter(
          id => availableSkills.value.some(s => s.id === id)
        )
      } catch (e) {
        // Skill 列表拉取失败不该影响对话，静默降级为"无可选 Skill"
        console.warn('[ChatInterface] 加载 Skill 列表失败:', e)
        availableSkills.value = []
      }
    }

    // ---- 内置常驻工作流（懒人模式，dev-board#1438）：多版本与按项目切换偏好 ----
    const { builtinWorkflowStates, builtinQuickWorkflows, loadBuiltinWorkflowStates } = useBuiltinWorkflows(props)
    const builtinWorkflowMenu = ref({ visible: false, x: 0, y: 0, bottom: null, workflowId: '' })
    const openWorkflowEditorTab = inject('openWorkflowEditorTab', null)


    const activeMenuWorkflow = computed(() =>
      builtinQuickWorkflows.value.find(w => w.id === builtinWorkflowMenu.value.workflowId) || null
    )
    const openBuiltinWorkflowContextMenu = (event, bw) => {
      if (!bw) return
      const rawEv = (event && typeof event.clientX === 'number')
        ? event
        : ((typeof window !== 'undefined' && window.event) || event?.$orig || event)
      const domTarget = [
        rawEv?.currentTarget,
        rawEv?.target,
        event?.currentTarget,
        event?.target,
        event?.currentTarget?.$el,
        event?.target?.$el,
      ].find(el => el && typeof el.getBoundingClientRect === 'function')
      let anchorEl = domTarget?.closest?.('.skill-builtin-pill, .home-task') || domTarget
      if (!anchorEl && typeof document !== 'undefined') {
        const candidates = document.querySelectorAll(`[data-bw-actions="${bw.id}"], [data-bw-pill="${bw.id}"]`)
        anchorEl = Array.from(candidates).find(el => {
          const r = el.getBoundingClientRect()
          return r.width > 0 && r.height > 0
        }) || null
      }
      const rect = anchorEl?.getBoundingClientRect?.() || null
      const pointerX = (typeof rawEv?.clientX === 'number' && rawEv.clientX > 0)
        ? rawEv.clientX
        : (event?.detail?.x || rawEv?.changedTouches?.[0]?.clientX || rawEv?.touches?.[0]?.clientX || event?.changedTouches?.[0]?.clientX || 0)
      const pointerY = (typeof rawEv?.clientY === 'number' && rawEv.clientY > 0)
        ? rawEv.clientY
        : (event?.detail?.y || rawEv?.changedTouches?.[0]?.clientY || rawEv?.touches?.[0]?.clientY || event?.changedTouches?.[0]?.clientY || 0)

      const maxW = (typeof window !== 'undefined' && window.innerWidth) || 1024
      const maxH = (typeof window !== 'undefined' && window.innerHeight) || 768
      const menuW = Math.min(260, maxW - 24)
      const menuEstH = 236

      let x = 220
      let y = 260
      let bottom = null

      if (rawEv?.type === 'contextmenu' && pointerX > 0 && pointerY > 0) {
        x = pointerX
        y = pointerY
        if (y + menuEstH > maxH - 12 && rect && rect.top > menuEstH) {
          bottom = Math.max(12, maxH - rect.top + 6)
        }
      } else if (rect && (rect.width > 0 || rect.height > 0)) {
        x = rect.width < 140 ? Math.max(12, rect.right - menuW) : rect.left
        if (rect.bottom + menuEstH > maxH - 12 && rect.top > menuEstH) {
          bottom = Math.max(12, maxH - rect.top + 6)
        } else {
          y = rect.bottom + 6
        }
      } else if (pointerX > 0 || pointerY > 0) {
        x = pointerX
        y = pointerY
      }

      x = Math.max(12, Math.min(x, maxW - menuW - 12))
      y = Math.max(12, Math.min(y, maxH - menuEstH))

      builtinWorkflowMenu.value = {
        visible: true,
        x,
        y,
        bottom,
        workflowId: bw.id
      }
      loadBuiltinWorkflowStates()
    }

    const closeBuiltinWorkflowContextMenu = () => {
      builtinWorkflowMenu.value = { ...builtinWorkflowMenu.value, visible: false }
    }

    const workflowMenuHolder = `builtin-workflow-menu-${getCurrentInstance().uid}`
    const dismissWorkflowMenu = (event) => {
      if (event.key !== 'Escape' || !builtinWorkflowMenu.value.visible) return
      event.preventDefault()
      event.stopImmediatePropagation()
      closeBuiltinWorkflowContextMenu()
    }
    watch(() => builtinWorkflowMenu.value.visible, open => setGlobalOverlay(open, workflowMenuHolder), { flush: 'sync' })
    watch([() => props.visible, () => props.projectId], closeBuiltinWorkflowContextMenu)
    onMounted(() => {
      window.addEventListener('keydown', dismissWorkflowMenu, true)
    })
    onBeforeUnmount(() => {
      window.removeEventListener('keydown', dismissWorkflowMenu, true)
      setGlobalOverlay(false, workflowMenuHolder)
    })

    const switchBuiltinWorkflowVersion = async (bw, versionId, scopeOverride) => {
      if (!bw || !versionId) return
      closeBuiltinWorkflowContextMenu()
      const projectId = props.projectId
      try {
        const scope = scopeOverride || (props.projectId ? 'project' : 'global')
        const res = await selectBuiltinWorkflowVersion(bw.id, {
          versionId,
          scope,
          projectId: props.projectId || ''
        })
        if (projectId !== props.projectId) { notifyBuiltinWorkflowsChanged(); return }
        const workflows = res?.workflows || res?.data?.workflows
        if (Array.isArray(workflows) && workflows.length) {
          builtinWorkflowStates.value = workflows
        } else {
          await loadBuiltinWorkflowStates()
        }
        notifyBuiltinWorkflowsChanged()
        const updatedWf = builtinQuickWorkflows.value.find(w => w.id === bw.id)
        const verName = updatedWf?.activeVersionName || versionId
        if (typeof uni !== 'undefined' && uni.showToast) {
          uni.showToast({
            title: t('chat.builtinWorkflowSwitchedToast', { workflow: bw.title, version: verName }),
            icon: 'none',
            duration: 2200
          })
        }
      } catch (e) {
        console.error('[ChatInterface] 切换内置工作流版本失败:', e)
      }
    }

    const openBuiltinWorkflowEditor = (bw, targetVersionId) => {
      if (!bw || !openWorkflowEditorTab) return
      closeBuiltinWorkflowContextMenu()
      showSkillDropdown.value = false
      openWorkflowEditorTab({ workflowId: bw.id, versionId: targetVersionId || bw.activeVersionId || 'default' })
    }

    // 工作流卡片、常用任务、审阅任务卡都要改文件：「只回答」下临时切回智能体，不写进偏好
    const switchToAgentForTask = () => {
      if (currentModeId.value !== 'ASK' || isLocalOnlyProvider.value) return
      const agentMode = availableModes.value.find(m => m.id === 'AGENT')
      if (agentMode) selectMode(agentMode, { persist: false })
    }

    const applyBuiltinWorkflow = (bw) => {
      if (!bw || !bw.prompt) return
      showSkillDropdown.value = false
      switchToAgentForTask()
      inputPrompt.value = bw.prompt
      // 卡片点名的工作流随这条消息显式带上（skillIds），不靠后端按触发词猜：
      // 卡片措辞一改、或命中门槛漏了某个动词，技能就静默不生效（tutorial #146）
      pendingWorkflowSkillId.value = bw.id
      if (richInput.value) {
        const existingTags = Array.from(richInput.value.querySelectorAll('[data-file-id]'))
          .map(el => el.outerHTML)
          .join(' ')
        richInput.value.innerHTML = (existingTags ? existingTags + ' ' : '') + escapeHtml(bw.prompt)
        richInput.value.focus()
      }
    }

    // 第一屏的四个常用任务（dev-board#2460 方案 B）。「审合同并修订」就是内置合同审查工作流
    // （沿用项目版本与右键菜单）；其余三项把一句起头的话填进输入框，律师补完再发。
    const contractReviewWorkflow = computed(() => builtinQuickWorkflows.value.find(w => w.id === 'contract-review') || null)
    const homeTasks = computed(() => {
      const list = [
        { id: 'review', title: t('chat.homeTaskReview'), desc: t('chat.homeTaskReviewDesc'), workflow: contractReviewWorkflow.value },
        { id: 'batch-check', title: t('chat.homeTaskBatch'), desc: t('chat.homeTaskBatchDesc') },
        { id: 'draft', title: t('chat.homeTaskDraft'), desc: t('chat.homeTaskDraftDesc'), prompt: t('chat.homeTaskDraftPrompt') },
        { id: 'compare', title: t('chat.homeTaskCompare'), desc: t('chat.homeTaskCompareDesc'), prompt: t('chat.homeTaskComparePrompt') }
      ]
      if (props.assignmentsAvailable) {
        list.push({ id: 'standing', title: t('chat.homeTaskStanding'), desc: t('chat.homeTaskStandingDesc'), prompt: t('chat.homeTaskStandingPrompt') })
      }
      return list
    })
    // 「审合同并修订」任务卡（流程一第 1 步）：先问代表哪一方、商业条款怎么处理；
    // 开始后复制出「…-我方修订vN.docx」、打开它，再带着立场与分界发给合同审查工作流。
    const reviewTask = reactive({ open: false, file: null, files: [], parties: [], partiesLoading: false, hintIndex: -1, outputName: '', busy: false, error: '', copy: null, choice: null })
    // 任务卡发出的消息：模型读完整指令，气泡只显示一句人话；不经输入框，律师正在写的草稿原样留着
    const pendingTaskMessage = ref(null)
    let reviewTreeCache = []
    let reviewLoadSeq = 0
    let reviewRunSeq = 0
    const reviewSiblingNames = (file) => reviewTreeCache
      .filter(f => !f.isFolder && String(f.parentId ?? '') === String(file?.parentId ?? ''))
      .map(f => f.name)
    const pickReviewFile = async (file) => {
      const seq = ++reviewLoadSeq
      const fromTree = reviewTreeCache.find(f => String(f.id) === String(file.id))
      reviewTask.file = { ...(fromTree || {}), ...file, parentId: fromTree ? fromTree.parentId : file.parentId }
      reviewTask.parties = []
      reviewTask.hintIndex = -1
      reviewTask.error = ''
      reviewTask.outputName = reviewOutputName(file.name, reviewSiblingNames(reviewTask.file), reviewSuffixFor(file.name))
      reviewTask.partiesLoading = true
      try {
        const res = await getFileText(file.id, 'read')
        if (seq !== reviewLoadSeq) return
        const text = res && typeof res === 'object' && 'data' in res ? res.data : res
        reviewTask.parties = extractParties(typeof text === 'string' ? text : '')
        reviewTask.hintIndex = guessOurParty(reviewTask.parties, { fileName: file.name, projectName: props.projectName || '' })
      } catch (e) {
        // 读不出首页就让律师自己写我们代表谁，不挡路
        if (seq === reviewLoadSeq) reviewTask.parties = []
      } finally {
        if (seq === reviewLoadSeq) reviewTask.partiesLoading = false
      }
    }
    // 中文合同在英文界面里也叫「…-我方修订v1」，文件名不中英混排
    const reviewSuffixFor = (name) => {
      const suffix = t('chat.reviewOutputSuffix')
      return /[\u4e00-\u9fff]/.test(name || '') && !/[\u4e00-\u9fff]/.test(suffix) ? '我方修订' : suffix
    }
    const focusInChat = (selector) => nextTick(() => {
      const el = typeof document !== 'undefined' ? document.querySelector(`.chat-interface ${selector}`) : null
      if (el && typeof el.focus === 'function') el.focus()
    })
    const openReviewTask = async () => {
      // 上次建好但没打开的副本留着，再开始时接着用（找不到了再复制）
      const previousCopy = reviewTask.copy
      Object.assign(reviewTask, { open: true, file: null, files: [], parties: [], partiesLoading: false, hintIndex: -1, outputName: '', busy: false, error: '', copy: null, choice: null })
      focusInChat('.review-card')
      const tab = props.activeTab
      const activeDoc = isContextEligibleTab(tab) && isReviewableDoc(tab.name) ? { id: String(tab.id), name: tab.name } : null
      if (activeDoc) reviewTask.file = activeDoc
      try {
        const resp = props.projectId ? await getProjectFiles(props.projectId, null, true) : []
        reviewTreeCache = Array.isArray(resp) ? resp : (resp?.data || [])
      } catch (e) { reviewTreeCache = [] }
      if (!reviewTask.open) return
      if (previousCopy && reviewTreeCache.some(f => String(f.id) === previousCopy.id)) reviewTask.copy = previousCopy
      reviewTask.files = reviewTreeCache.filter(f => !f.isFolder && isReviewableDoc(f.name)).map(f => ({ id: String(f.id), name: f.name, parentId: f.parentId }))
      if (activeDoc) pickReviewFile(activeDoc)
    }
    // 关掉卡片就是取消：正在准备的这一次在下一个等待点停下，不发消息
    const closeReviewTask = () => {
      reviewLoadSeq++
      reviewRunSeq++
      reviewTask.open = false
      reviewTask.busy = false
      focusInChat('[data-home-task="review"]')
    }
    const waitForActiveTab = (fileId, timeoutMs = 15000) => new Promise((resolve) => {
      if (String(props.activeTab?.id) === String(fileId)) return resolve(true)
      const timer = setTimeout(() => { stop(); resolve(false) }, timeoutMs)
      const stop = watch(() => props.activeTab && props.activeTab.id, (id) => {
        if (String(id) === String(fileId)) { clearTimeout(timer); stop(); resolve(true) }
      })
    })
    const startReviewTask = async ({ party, commercial, choice }) => {
      const file = reviewTask.file
      if (!file || reviewTask.busy || !props.projectId || isLocalOnlyProvider.value) return
      reviewTask.choice = choice || null
      const run = ++reviewRunSeq
      const cancelled = () => run !== reviewRunSeq || !reviewTask.open
      const askedIn = currentConversationId.value
      reviewTask.busy = true
      reviewTask.error = ''
      try {
        if (!(await ensureAiAccount()) || cancelled()) return
        // 树没读到（拿不到所在文件夹）就不复制：不然副本会落到项目根目录
        if (!reviewTreeCache.some(f => String(f.id) === String(file.id))) {
          const resp = await getProjectFiles(props.projectId, null, true)
          reviewTreeCache = Array.isArray(resp) ? resp : (resp?.data || [])
          if (cancelled()) return
          const found = reviewTreeCache.find(f => String(f.id) === String(file.id))
          if (!found) throw new Error('source file not in tree')
          file.parentId = found.parentId
        }
        // 上一次已经建出副本、只是没打开：沿用它，不再多复制一份
        let copy = reviewTask.copy && reviewTask.copy.sourceId === String(file.id) ? reviewTask.copy : null
        if (!copy) {
          const res = await batchCopyFiles(props.projectId, [Number(file.id)], file.parentId ?? null)
          const created = (res?.data?.files || res?.files || [])[0]
          if (!created || created.id == null) throw new Error('copy returned no file')
          copy = { id: String(created.id), name: created.name || '', sourceId: String(file.id), renamed: false }
          reviewTask.copy = copy
          emit('files-imported', { projectId: props.projectId })
          if (cancelled()) return
        }
        if (!copy.renamed) {
          copy.name = await renameToFreeVersion(
            (name) => renameFile(props.projectId, copy.id, name),
            reviewTask.outputName,
            (refused) => reviewOutputName(file.name, [...reviewSiblingNames(file), ...refused], reviewSuffixFor(file.name)),
            cancelled,
          )
          copy.renamed = true
          emit('files-imported', { projectId: props.projectId })
          if (cancelled()) return
        }
        const finalName = copy.name
        reviewTask.outputName = finalName
        emit('open-file', { name: finalName, fileId: copy.id })
        // 没切到副本就不发：否则 AI 会在对方稿上改
        const opened = await waitForActiveTab(copy.id)
        if (cancelled()) return
        if (!opened) {
          reviewTask.error = t('chat.reviewOpenFailed', { output: finalName })
          return
        }
        // 等副本打开的工夫换了对话：不发进后来那条
        if (currentConversationId.value !== askedIn) {
          reviewTask.error = t('chat.reviewSendFailed', { output: finalName })
          return
        }
        const workflow = builtinQuickWorkflows.value.find(w => w.id === 'contract-review')
        switchToAgentForTask()
        pendingTaskMessage.value = {
          prompt: buildReviewPrompt(t, { outputName: finalName, sourceName: file.name, party, commercial }),
          display: t(commercial === 'edit' ? 'chat.reviewDisplayEdit' : 'chat.reviewDisplaySuggest', { output: finalName, party: party.label ? partyOptionLabel(party) : party.name }),
        }
        pendingWorkflowSkillId.value = workflow ? workflow.id : 'contract-review'
        reviewTask.open = false
        const accepted = await handleSubmit()
        if (accepted) {
          reviewRuns[accepted] = { projectId: String(props.projectId), copyId: copy.id, copyName: finalName, sourceName: file.name,
            parentId: file.parentId ?? null, startedAt: Date.now(), decisions: {}, exported: [] }
          saveReviewRuns()
        }
        if (!accepted) {
          // 没发出去（余额不足、上传中等）：卡片回来，选择都在，副本也留着
          reviewTask.open = true
          reviewTask.error = t('chat.reviewSendFailed', { output: finalName })
        }
      } catch (e) {
        console.warn('[review-task] start failed', e)
        if (!cancelled()) reviewTask.error = t('chat.reviewStartFailed', { output: reviewTask.outputName })
      } finally {
        pendingTaskMessage.value = null
        if (run === reviewRunSeq) reviewTask.busy = false
      }
    }

    // ── 结果卡（流程一第 3–4 步）：按发出消息的 clientRequestId 记在本机，刷新后还在 ──
    const REVIEW_RUNS_KEY = 'awd.reviewRuns.v1'
    const reviewRuns = reactive((() => {
      try { return JSON.parse(localStorage.getItem(REVIEW_RUNS_KEY) || '{}') || {} } catch (e) { return {} }
    })())
    const reviewRunsVersion = ref(0)
    const saveReviewRuns = () => {
      reviewRunsVersion.value++
      try {
        const keep = Object.entries(reviewRuns).sort((a, b) => (b[1].startedAt || 0) - (a[1].startedAt || 0)).slice(0, 50)
        localStorage.setItem(REVIEW_RUNS_KEY, JSON.stringify(Object.fromEntries(keep)))
      } catch (e) { /* 本机存不下只影响刷新后的状态 */ }
    }
    const reviewActionBusy = ref(false)
    const reviewRunOf = (turn) => {
      const id = turn && turn.user && turn.user.bubble && turn.user.bubble.clientRequestId
      return id && reviewRuns[id] ? { id, run: reviewRuns[id] } : null
    }
    const isLastAnswerOf = (turn, msg) => {
      const list = (turn && turn.assistants) || []
      const last = list[list.length - 1]
      return !!last && last.bubble === msg
    }
    // 跑完那一刻记下用时（刷新回来的历史不再改）
    watch(() => isStreaming.value, (streaming) => {
      if (streaming) return
      let changed = false
      for (const turn of chatTurns.value) {
        const hit = reviewRunOf(turn)
        if (hit && !hit.run.finishedAt && turn.assistants && turn.assistants.length) { hit.run.finishedAt = Date.now(); changed = true }
      }
      if (changed) saveReviewRuns()
    })
    const decisionsCache = new WeakMap()
    const decisionsOf = (msg) => {
      const content = String(msg.content || '')
      const hit = decisionsCache.get(msg)
      if (hit && hit.content === content) return hit.parsed
      const parsed = parseDecisions(content)
      decisionsCache.set(msg, { content, parsed, view: parsed.items.length ? { ...msg, content: parsed.text } : msg })
      return parsed
    }
    const reviewDone = (turn, msg) => !!reviewRunOf(turn) && isLastAnswerOf(turn, msg) && !msg.isStreaming
      && !(isStreaming.value && turn === chatTurns.value[chatTurns.value.length - 1]) && !!String(msg.content || '').trim()
    // 结果卡已经逐项列出「需要你定」，回答里不再重复那几行
    const reviewBubbleView = (turn, msg) => {
      if (!reviewDone(turn, msg)) return msg
      decisionsOf(msg)
      return decisionsCache.get(msg).view
    }
    const reviewCardFor = (turn, msg) => {
      if (!reviewDone(turn, msg)) return null
      const { run } = reviewRunOf(turn)
      const items = decisionsOf(msg).items
      const edits = (turn.assistants || []).reduce((n, a) => n + countEdits(a.bubble.processes), 0)
      const time = formatDuration(t, (run.finishedAt || Date.now()) - run.startedAt)
      return {
        summary: edits > 0
          ? t('chat.reviewResultSummary', { count: edits, output: run.copyName, time })
          : t('chat.reviewResultSummaryNone', { output: run.copyName, time }),
        decisions: items,
        states: items.map((_, i) => run.decisions[i]),
        exported: run.exported || [],
      }
    }
    const pendingDecisions = (turn) => {
      const hit = reviewRunOf(turn)
      const msg = turn.assistants[turn.assistants.length - 1].bubble
      return hit ? decisionsOf(msg).items.filter((_, i) => !hit.run.decisions[i]) : []
    }
    const keepDecision = (turn, i) => {
      const hit = reviewRunOf(turn)
      if (!hit) return
      hit.run.decisions[i] = 'kept'
      saveReviewRuns()
    }
    const adoptDecision = async (turn, i) => {
      const hit = reviewRunOf(turn)
      if (!hit || reviewActionBusy.value || isStreaming.value) return
      const item = decisionsOf(turn.assistants[turn.assistants.length - 1].bubble).items[i]
      if (!item) return
      const askedIn = currentConversationId.value
      reviewActionBusy.value = true
      try {
        // 采纳要改的是我方修订稿：先切过去，没切到不发
        emit('open-file', { name: hit.run.copyName, fileId: hit.run.copyId })
        if (!(await waitForActiveTab(hit.run.copyId))) {
          uni.showToast({ title: t('chat.reviewAdoptOpenFailed', { output: hit.run.copyName }), icon: 'none' })
          return
        }
        if (currentConversationId.value !== askedIn) return
        switchToAgentForTask()
        pendingTaskMessage.value = { prompt: adoptPrompt(t, item, hit.run.copyName), display: t('chat.reviewAdoptDisplay', { clause: item.clause }) }
        if (await handleSubmit()) {
          hit.run.decisions[i] = 'adopted'
          saveReviewRuns()
        }
      } finally {
        pendingTaskMessage.value = null
        reviewActionBusy.value = false
      }
    }
    const copyDecisionsForClient = (turn) => {
      const items = pendingDecisions(turn)
      if (items.length) copyToClipboard(clientText(t, items))
    }
    const reviewExport = reactive({ open: false, turn: null, names: { redline: '', clean: '' }, output: '', source: '', pending: 0, busy: false, error: '' })
    // 与「我方修订」同一条规矩：中文文件名配中文后缀
    const reviewCleanSuffixFor = (name) => {
      const suffix = t('chat.reviewCleanSuffix')
      return /[\u4e00-\u9fff]/.test(name || '') && !/[\u4e00-\u9fff]/.test(suffix) ? '清洁稿' : suffix
    }
    const openReviewExport = (turn) => {
      const hit = reviewRunOf(turn)
      if (!hit) return
      Object.assign(reviewExport, {
        open: true, turn, names: exportNames(hit.run.copyName, reviewCleanSuffixFor(hit.run.copyName)),
        output: hit.run.copyName, source: hit.run.sourceName, pending: pendingDecisions(turn).length, busy: false, error: '',
      })
    }
    const runReviewExport = async ({ redline, clean }) => {
      const hit = reviewRunOf(reviewExport.turn)
      if (!hit || reviewExport.busy) return
      const { run } = hit
      reviewExport.busy = true
      reviewExport.error = ''
      try {
        // 编辑器里还没落盘的修改先存下来，导出的是现在的样子
        if (String(props.activeTab?.id) === String(run.copyId) && typeof props.flushActiveDocument === 'function') {
          try { await props.flushActiveDocument(run.copyId, { timeoutMs: 3000 }) } catch (e) { /* 存不上就按磁盘上的导出 */ }
        }
        const folderName = t('chat.reviewExportFolder')
        const resp = await getProjectFiles(props.projectId, null, true)
        const tree = Array.isArray(resp) ? resp : (resp?.data || [])
        let folder = tree.find(f => f.isFolder && f.name === folderName && String(f.parentId ?? '') === String(run.parentId ?? ''))
        if (!folder) {
          const made = await createFolder(props.projectId, run.parentId ?? null, folderName)
          folder = made?.data || made
          if (!folder || folder.id == null) throw new Error('folder not created')
        }
        const out = []
        if (redline) {
          const res = await batchCopyFiles(props.projectId, [Number(run.copyId)], folder.id)
          const created = (res?.data?.files || res?.files || [])[0]
          if (!created || created.id == null) throw new Error('copy returned no file')
          out.push({ id: String(created.id), name: created.name || reviewExport.names.redline })
        }
        if (clean) {
          const res = await cleanCopyFile(props.projectId, run.copyId, folder.id, reviewExport.names.clean)
          const created = res?.data || res
          if (!created || created.id == null) throw new Error('clean copy returned no file')
          out.push({ id: String(created.id), name: created.name || reviewExport.names.clean })
        }
        run.exported = out
        saveReviewRuns()
        emit('files-imported', { projectId: props.projectId })
        reviewExport.open = false
      } catch (e) {
        console.warn('[review-export] failed', e)
        reviewExport.error = t('chat.reviewExportFailed')
      } finally {
        reviewExport.busy = false
      }
    }

    // 「在一批文件里查条款」范围卡（流程二第 1 步）：先说有多少份、要多久，由律师选范围
    const batchTask = reactive({ open: false, total: 0, folder: null, loading: false, busy: false, error: '', question: '' })
    let batchSeq = 0
    const openBatchTask = async () => {
      const seq = ++batchSeq
      Object.assign(batchTask, { open: true, total: 0, folder: null, loading: true, busy: false, error: '' })
      focusInChat('.batch-card')
      let tree = []
      try {
        const resp = props.projectId ? await getProjectFiles(props.projectId, null, true) : []
        tree = Array.isArray(resp) ? resp : (resp?.data || [])
      } catch (e) { tree = [] }
      if (seq !== batchSeq) return
      batchTask.total = tree.filter(f => !f.isFolder).length
      batchTask.folder = suggestFolder(tree)
      batchTask.loading = false
    }
    const closeBatchTask = () => {
      batchSeq++
      batchTask.open = false
      batchTask.busy = false
      focusInChat('[data-home-task="batch-check"]')
    }
    const startBatchTask = async ({ question, scope }) => {
      if (batchTask.busy || !props.projectId) return
      const seq = ++batchSeq
      const askedIn = currentConversationId.value
      batchTask.busy = true
      batchTask.error = ''
      batchTask.question = question
      try {
        if (!(await ensureAiAccount()) || seq !== batchSeq) return
        if (currentConversationId.value !== askedIn) {
          batchTask.error = t('chat.batchSendFailed')
          return
        }
        switchToAgentForTask()
        pendingTaskMessage.value = batchMessage(t, question, scope)
        batchTask.open = false
        if (!(await handleSubmit())) {
          // 没发出去：卡片带着刚写的问题回来
          batchTask.open = true
          batchTask.error = t('chat.batchSendFailed')
        } else {
          batchTask.question = ''
        }
      } finally {
        if (seq === batchSeq) batchTask.busy = false
      }
    }
    const fileCheckCache = new WeakMap()
    const fileCheckFor = (turn, msg) => {
      if (!isLastAnswerOf(turn, msg) || msg.isStreaming || (isStreaming.value && turn === chatTurns.value[chatTurns.value.length - 1])) return null
      const list = (turn.assistants || []).map(a => a.bubble)
      const key = list.map(b => (b.processes || []).length + ':' + String(b.content || '').length).join(',')
      const hit = fileCheckCache.get(msg)
      if (hit && hit.key === key) return hit.table
      let table = null
      for (const b of list) table = fileCheckFromProcesses(b.processes) || table
      fileCheckCache.set(msg, { key, table })
      return table
    }
    const fileCheckText = (table) => table ? tableText(t, table) : ''

    const applyHomeTask = (task) => {
      if (!task) return
      if (task.id === 'review') return openReviewTask()
      if (task.id === 'batch-check') return openBatchTask()
      if (task.workflow) return applyBuiltinWorkflow(task.workflow)
      switchToAgentForTask()
      inputPrompt.value = task.prompt
      if (richInput.value) {
        const existingTags = Array.from(richInput.value.querySelectorAll('[data-file-id]'))
          .map(el => el.outerHTML)
          .join(' ')
        richInput.value.innerHTML = (existingTags ? existingTags + ' ' : '') + escapeHtml(task.prompt)
        richInput.value.focus()
        // 光标落到末尾，律师接着写要查的内容
        try {
          const range = document.createRange()
          range.selectNodeContents(richInput.value)
          range.collapse(false)
          const sel = window.getSelection()
          sel.removeAllRanges()
          sel.addRange(range)
        } catch (e) { /* 非浏览器环境无选区 */ }
      }
    }

    // 每个 sendMessage 出口都要带上它。「继续」「按此推进」「点选项」都是同一件任务的后续轮次，
    // 漏带的话用户选的技能会在这些路径上静默掉线（旧的 pinnedSkillId 就只有主发送路径带）。
    // 点内置工作流卡片后待发的那个工作流 id：同一份草稿发出（或清空）前一直带着，发完随草稿清掉
    const pendingWorkflowSkillId = ref(null)
    watch(inputPrompt, (value) => {
      if (!String(value || '').trim()) pendingWorkflowSkillId.value = null
    })
    const currentSkillIds = () => {
      if (skillDisabledByMode.value) return []
      const ids = [...selectedSkillIds.value]
      if (pendingWorkflowSkillId.value && !ids.includes(pendingWorkflowSkillId.value)) ids.push(pendingWorkflowSkillId.value)
      return ids
    }

    const toggleSkillSelection = (skillId) => {
      if (!skillId) return
      const idx = selectedSkillIds.value.indexOf(skillId)
      if (idx >= 0) selectedSkillIds.value.splice(idx, 1)
      else selectedSkillIds.value.push(skillId)
    }

    const removeSelectedSkill = (skillId) => {
      const idx = selectedSkillIds.value.indexOf(skillId)
      if (idx >= 0) selectedSkillIds.value.splice(idx, 1)
    }

    const toggleSkillDropdown = () => {
      showSkillDropdown.value = !showSkillDropdown.value
      if (showSkillDropdown.value) {
        loadAvailableSkills()
      }
    }

    // 自动命中新技能时给一句轻提示：用户只是说了句话就被加载了一个技能，
    // 不吭声就是黑箱（chip 上的闪现动画是同一件事的视觉表达）。
    watch(skillNotice, (n) => {
      if (!n) return
      try {
        if (typeof uni !== 'undefined' && uni.showToast) {
          const toastKey = n.builtinWorkflow ? 'chat.builtinWorkflowAutoToast' : 'chat.skillAutoLoadedToast'
          uni.showToast({ title: t(toastKey, { name: n.name }), icon: 'none', duration: 2500 })
        }
      } catch (e) { /* toast 失败不影响对话 */ }
    })

    const goToSkillManagement = () => {
      showSkillDropdown.value = false
      emit('manage-skills')
    }

    // Rollback Dialog State
    const showRollbackDialog = ref(false)
    const rollbackTargetIndex = ref(-1)
    const rollbackTargetContent = ref('')
    const rollbackTargetId = ref(null)
    // 这次确认框是「重新生成」而不是「回退」：只改结尾那一步（重发 vs 回填输入框）
    // 与三处文案，截断与存档完全共用（见 openRegenerateDialog）
    const rollbackResend = ref(false)

    // Upload Dialog State
    const showUploadDialog = ref(false)
    // 「+」对话框的两个页签：上传本机文件 / 从项目里挑一份已有的（dev-board#794 K15 ③）
    const uploadTab = ref('local') // 'local' | 'project'
    const projectPickQuery = ref('')
    const uploadSelectedFiles = ref([])
    const selectedUploadParent = ref(null)
    const isFolderUpload = ref(false)
    const showFolderSelector = ref(false)
    const tempSelectedParent = ref(null)
    const allProjectFiles = ref([])
    const isUploading = ref(false)
    const folderSelectorExpanded = ref({}) // Folder expand state for selector

    // Computed: Folder tree for selector (matching FileTree logic with expand/collapse)
    const folderTree = computed(() => {
      if (!Array.isArray(allProjectFiles.value) || allProjectFiles.value.length === 0) {
        return []
      }

      // 只取文件夹
      const folders = allProjectFiles.value.filter(f => f && f.isFolder)
      if (folders.length === 0) return []

      // 构建 id -> 节点 映射
      const nodeMap = new Map()
      folders.forEach(f => {
        nodeMap.set(String(f.id), {
          ...f,
          children: [],
          level: 0
        })
      })

      // 构建树结构
      const roots = []
      folders.forEach(f => {
        const node = nodeMap.get(String(f.id))
        const pId = node.parentId ? String(node.parentId) : null
        if (pId && nodeMap.has(pId)) {
          const parent = nodeMap.get(pId)
          parent.children.push(node)
        } else {
          roots.push(node)
        }
      })

      const result = []
      // 默认只展开根目录（即显示第一层级）
      const isRootExpanded = folderSelectorExpanded.value['root'] !== false

      if (isRootExpanded) {
        const traverse = (nodes, level) => {
          if (!Array.isArray(nodes)) return
          nodes
            .slice()
            .sort((a, b) => (a.name || '').localeCompare(b.name || '', 'zh-CN', { numeric: true }))
            .forEach(node => {
              node.level = level
              result.push(node)
              const hasChildren = node.children && node.children.length > 0
              // 一级及以下文件夹默认收起，必须显式标记为 true 才展示下级
              const expanded = folderSelectorExpanded.value[String(node.id)] === true
              if (hasChildren && expanded) {
                traverse(node.children, level + 1)
              }
            })
        }
        traverse(roots, 1)
      }
      return result
    })

    // Computed: Selected folder name (for backward compatibility)
    const selectedUploadParentName = computed(() => {
      if (selectedUploadParent.value === null) return t('chat.rootFolder')
      const folder = allProjectFiles.value.find(f => f.id === selectedUploadParent.value)
      return folder ? folder.name : t('chat.rootFolder')
    })

    warmDragImage()
    // --- File Changes Logic ---
    const showModifiedPopup = ref(false)
    const showNewPopup = ref(false)
    const draggingCreatedFile = ref(false)
    const handleCreatedFileDragStart = (event, file) => {
        draggingCreatedFile.value = startCreatedFileDrag(event, file, props.projectId)
        if (draggingCreatedFile.value) uni.$emit('file-drag-start')
    }
    const handleCreatedFileDragEnd = () => {
        if (draggingCreatedFile.value) uni.$emit('file-drag-end')
        draggingCreatedFile.value = false
        endCreatedFileDrag()
    }

    const filesForBubble = (bubble) => fileChangesForBubble(bubble, fileChanges.value || [])
    const latestFileChanges = computed(() => {
        const latest = [...bubbles.value].reverse().find(b => b.role === 'ASSISTANT')
        return latest ? filesForBubble(latest) : []
    })
    const legacyFileChanges = computed(() => summarizeFileChanges((fileChanges.value || [])
        .filter(f => !f.assistantMessageId && !f.assistantBubbleId)))
    const showLegacyFilesPopup = ref(false)
    const createdFiles = computed(() => {
        return latestFileChanges.value.filter(f => f.changeType === 'ADDED')
    })

    const modifiedFiles = computed(() => {
        return latestFileChanges.value.filter(f => f.changeType === 'MODIFIED')
    })

    const toggleModifiedPopup = () => {
        showModifiedPopup.value = !showModifiedPopup.value
        if (showModifiedPopup.value) showNewPopup.value = false
    }

    const toggleNewPopup = () => {
        showNewPopup.value = !showNewPopup.value
        if (showNewPopup.value) showModifiedPopup.value = false
    }

    // 「当前文档」占位（含历史会话里的 "Current Document"）按界面语言显示
    const fileChangeLabel = (f) => isCurrentDocSentinel(f && f.fileName)
        ? t('chat.activeDocChipLabel') : (f && f.fileName)

    const handleOpenFile = (f) => {
        // Emit open-file event to parent
        // f.fileName is the name. Backend might need full path if it's nested.
        // But for now we just emit what we have.
        // Assuming parent can handle opening by name or request details if needed.
        // Or send { name: f.fileName, path: f.fileName }
        console.log('Opening file:', f.fileName, f.fileId)
        // fileId（dev-board#852）一并抛出：父级按 id 优先找，找不到再按名字
        emit('open-file', { name: f.fileName, fileId: f.fileId ?? null, ...(f.locator ? { locator: f.locator } : {}) })
        showModifiedPopup.value = false
        showNewPopup.value = false
    }

    // v-show 保留的聊天不会重新挂载，因此还需账户/配置事件与打开选择器时刷新。
    onMounted(() => {
      uni.$on(ACCOUNT_CHANGED_EVENT, refreshChangedAiState)
      uni.$on('awd:ai-config-changed', onAiConfigChanged)
      refreshAiState()
      restoreRunningPluginJobs()
    })
    onBeforeUnmount(() => {
      aiRefreshDisposed = true
      aiRefreshGeneration++
      uni.$off(ACCOUNT_CHANGED_EVENT, refreshChangedAiState)
      uni.$off('awd:ai-config-changed', onAiConfigChanged)
    })

    // 插件后台任务跨页面/跨重连仍在跑：SSE 只在进度变化时推一次，刷新页面或切回工作台的用户
    // 要等下一次 progress 才能看到它。挂载时按项目拉一次在跑的，接回浮窗。
    const restoreRunningPluginJobs = async () => {
      if (!props.projectId) return
      try {
        const list = await listPluginJobs(props.projectId)
        if (!Array.isArray(list)) return
        list.filter(j => j && (j.status === 'queued' || j.status === 'running')).forEach(upsertPluginJob)
      } catch (e) {
        console.warn('[ChatInterface] restore plugin jobs failed:', e)
      }
    }

    // Follow new messages only while the reader is already at the bottom.
    watch(() => bubbles.value.length, () => {
      if (followLatest.value) scrollToBottom()
    })

    const currentInst = getCurrentInstance()
    const openAiAccountSettings = (provider = '') => {
      if (currentInst && currentInst.proxy && typeof currentInst.proxy.openAiAccountSettings === 'function') {
        currentInst.proxy.openAiAccountSettings(provider)
      }
    }

    // --- PPT Config Logic ---
    // Rule 1: PPT config events/dialogs WITHOUT `officialPermit` (Official AI users) follow exact master behavior,
    // except that switching conversation closes the dialog: its confirm would act on the conversation now open.
    // Rule 2: Permit-bearing events/dialogs invalidate by `clientRequestId` on Stop, truly new turns (not steer/queue),
    // unmount, and (for already-open dialogs only) conversation switch; untagged permit events are dropped only
    // between Stop and the next new-turn send (or after unmount).
    let officialImagePromptEpoch = 0
    let dropUntaggedPermitAfterStop = false
    let pptComponentUnmounted = false
    const activePptRequestIdsByConv = new Map()
    const invalidatedPptRequestIds = new Set()
    const showPptConfigDialog = ref(false)
    const pptConfigData = ref(null)
    let pptConfigFrom = null // 设置框是哪条对话要的
    const pptExportEditable = ref(false)

    // The backend checks the consent before it takes the permit, so the same permit is still good for one use.
    const imageConsentDialog = ref(null)
    const acceptImageConsent = () => {
       const pending = imageConsentDialog.value
       imageConsentDialog.value = null
       return pending ? pending.resend() : undefined
    }
    const declineImageConsent = () => {
       const pending = imageConsentDialog.value
       imageConsentDialog.value = null
       if (pending) pending.declined()
    }

    const nextPptClientRequestId = () => {
       try {
          if (typeof crypto !== 'undefined' && crypto.randomUUID) return crypto.randomUUID()
       } catch (e) { /* fallback below */ }
       return `chat-${Date.now()}-${Math.random().toString(36).slice(2)}`
    }

    const activePptSetForConv = (cid) => {
       const key = String(cid || '')
       let set = activePptRequestIdsByConv.get(key)
       if (!set) {
          set = new Set()
          activePptRequestIdsByConv.set(key, set)
       }
       return set
    }

    const invalidateOfficialImagePrompts = ({
       invalidateRunning = true,
       invalidateAllConversations = false,
       blockUntaggedAfterStop = false,
       unmounting = false,
    } = {}) => {
       officialImagePromptEpoch += 1
       if (invalidateAllConversations) {
          for (const set of activePptRequestIdsByConv.values()) {
             for (const id of set) invalidatedPptRequestIds.add(id)
          }
          activePptRequestIdsByConv.clear()
       } else if (invalidateRunning) {
          const key = String((typeof currentConversationId !== 'undefined' && currentConversationId && currentConversationId.value) || '')
          const set = activePptRequestIdsByConv.get(key)
          if (set) {
             for (const id of set) invalidatedPptRequestIds.add(id)
             set.clear()
          }
       }
       // Only touch PPT config dialog if it carries an officialPermit (Rule 1: non-permit matches master).
       if (pptConfigData.value && pptConfigData.value.officialPermit) {
          if (pptConfigData.value.clientRequestId) {
             invalidatedPptRequestIds.add(String(pptConfigData.value.clientRequestId))
          }
          showPptConfigDialog.value = false
          pptConfigData.value = null
       }
       if (blockUntaggedAfterStop) dropUntaggedPermitAfterStop = true
       if (unmounting) pptComponentUnmounted = true
       if (typeof officialImageRetryDialog !== 'undefined') officialImageRetryDialog.value = null
       imageConsentDialog.value = null
    }

    const beginPptTurn = (clientRequestId, { continuingRun = false } = {}) => {
       const id = clientRequestId ? String(clientRequestId) : nextPptClientRequestId()
       const cid = (typeof currentConversationId !== 'undefined' && currentConversationId && currentConversationId.value) || ''
       if (continuingRun) {
          // Steer or queue while current turn is still running: NOT a new turn.
          // Do not invalidate the running turn's request IDs or close any already-open dialog.
          invalidatedPptRequestIds.delete(id)
          activePptSetForConv(cid).add(id)
          return id
       }
       invalidateOfficialImagePrompts({ invalidateRunning: true })
       invalidatedPptRequestIds.delete(id)
       activePptSetForConv(cid).add(id)
       dropUntaggedPermitAfterStop = false
       return id
    }

    const handlePptConfigAction = (action) => {
       pptConfigFrom = currentConversationId.value
       // Rule 1: Events without officialPermit (Official AI) always open cleanly as in master.
       if (!(action && action.officialPermit)) {
          pptConfigData.value = action
          pptExportEditable.value = false // Default to safe option
          showPptConfigDialog.value = true
          return true
       }
       // Rule 2: Permit-bearing events
       if (pptComponentUnmounted || !currentConversationId.value) return false
       if (action.conversationId && String(action.conversationId) !== String(currentConversationId.value)) return false
       if (action.clientRequestId) {
          if (invalidatedPptRequestIds.has(String(action.clientRequestId))) return false
       } else if (dropUntaggedPermitAfterStop) {
          return false
       }
       pptConfigData.value = action
       pptExportEditable.value = false // Default to safe option
       showPptConfigDialog.value = true
       return true
    }

    const cancelPptConfig = () => {
       if (pptConfigData.value && pptConfigData.value.officialPermit && pptConfigData.value.clientRequestId) {
          invalidatedPptRequestIds.add(String(pptConfigData.value.clientRequestId))
       }
       showPptConfigDialog.value = false
       pptConfigData.value = null
       // Optionally notify backend of cancellation? Not strictly needed as AI task handles timeout or just hangs.
       // Ideally we should tell user "Cancelled".
       pushPptNote(t('chat.pptCancelled'))
    }

    const pushPptNote = (content) => {
       // 形状必须与 useAgentStream.createAssistantBubble 一致：RootBubble 对
       // thinking.status / processes.length / artifacts.length 都是裸解引用，
       // 少字段就在渲染时抛 TypeError，Vue 3 把这条气泡换成空注释节点——
       // 用户根本看不到「已取消」。
       bubbles.value.push({
          role: 'ASSISTANT',
          thinking: { status: 'done', content: '', duration: 0 },
          title: '',
          planTodos: [],
          processes: [],
          artifacts: [],
          walkthrough: '',
          question: null,
          isStreaming: false,
          content,
          timestamp: new Date().toLocaleTimeString()
       })
    }

    const confirmPptGeneration = async () => {
       if (!pptConfigData.value || props.conversationOpening) return
       if (pptConfigFrom && pptConfigFrom !== currentConversationId.value) {
          showPptConfigDialog.value = false
          pptConfigData.value = null
          return
       }

       // Snapshot and clear immediately so any one-time `officialPermit` is sent at most once (INTERFACE.md §7.4).
       const epoch = officialImagePromptEpoch
       const snapshot = pptConfigData.value
       const hasPermit = Boolean(snapshot && snapshot.officialPermit)
       pptConfigData.value = null
       showPptConfigDialog.value = false

       const params = {
          ...snapshot, // contains topic, projectId, and optional officialPermit
          exportEditable: pptExportEditable.value,
          conversationId: currentConversationId.value
       }

       await sendPptGeneration(params, hasPermit, epoch)
    }

    const sendPptGeneration = async (params, hasPermit, epoch) => {
       const moved = () => params.conversationId !== currentConversationId.value
       if (moved() || props.conversationOpening) return
       // 结果可能比这次请求的回执先到（任务还没登记就失败）：那时不能再补一条「开始生成」
       const resultSeqAtStart = pptResultSeq
       try {
          // Call backend API
          await performPptGeneration(params)
          if ((hasPermit && officialImagePromptEpoch !== epoch) || pptResultSeq !== resultSeqAtStart || moved()) return

          // Add a system bubble saying "Starting generation..."
          // 同上：字段少了这条提示会被 Vue 的渲染错误兜底吞成空节点。
          bubbles.value.push({
             role: 'ASSISTANT',
             thinking: { status: 'done', content: '', duration: 0 },
             title: '',
             planTodos: [],
             processes: [],
             artifacts: [],
             walkthrough: '',
             question: null,
             isStreaming: false,
             content: t('chat.pptStarting', { variant: pptExportEditable.value ? t('chat.pptVariantEditable') : t('chat.pptVariantImage') }),
             timestamp: new Date().toLocaleTimeString(),
             // 结果到达时据此把这条改写掉，不让「开始生成」一直挂着
             pptStarting: true
          })

       } catch (err) {
          console.error("Failed to start PPT generation:", {
             status: err && err.status,
             reason: err && err.reason,
             message: err && err.message,
          })
          if (hasPermit && officialImagePromptEpoch !== epoch) return
          if (hasPermit && !moved() && err && err.reason === 'cross_border_consent_required') {
             imageConsentDialog.value = {
                resend: () => sendPptGeneration(params, hasPermit, epoch),
                declined: () => pushPptNote(t('chat.officialImageConsentDeclined')),
             }
             return
          }
          const title = isOfficialPermitInvalid(err)
             ? t('chat.officialImagePermitInvalid')
             : t('chat.pptStartFailed')
          uni.showToast({ title, icon: 'none' })
       }
    }

    // PPT 生成结果（SSE ppt_generation_result，useAgentStream 已按会话过滤）
    let pptResultSeq = 0
    onPptGenerationResult((evt) => {
       pptResultSeq += 1
       applyPptResult(bubbles.value, evt, { t, locale: getAppLanguage() })
    })

    // 「只重新生成缺的页」这一行直接写在 v-memo 的轮次模板里（不在 RootBubble 内）：状态变了要让 memo 失效
    const pptRetryMemo = (turn) => turn.assistants.map(a => (a.bubble.pptRetry ? a.bubble.pptRetry.state + ':' + a.bubble.pptRetry.error : '')
       + (a.bubble.pptFile ? ':f' + a.bubble.pptFile.fileId : '')).join('|')

    const officialImageRetryDialog = ref(null)
    const officialImageRetryCancelBtn = ref(null)
    const currentOfficialImageEpoch = () => (typeof officialImagePromptEpoch === 'number' ? officialImagePromptEpoch : 0)

    // Always place initial focus on Cancel when opening so Enter/Esc can never trigger a paid action.
    watch(officialImageRetryDialog, (val) => {
       if (!val) return
       nextTick(() => {
          const r = officialImageRetryCancelBtn.value
          const el = r && (r.$el || r)
          if (el && typeof el.focus === 'function') el.focus()
       })
    })

    if (typeof currentConversationId !== 'undefined' && typeof invalidateOfficialImagePrompts === 'function') {
       watch(currentConversationId, () => {
          // Switching conversation closes any already-open permit dialog (and invalidates its ID),
          // without invalidating still-running turns that haven't opened a dialog yet.
          invalidateOfficialImagePrompts({ invalidateRunning: false })
       }, { flush: 'sync' })
    }
    if (typeof onBeforeUnmount === 'function' && typeof invalidateOfficialImagePrompts === 'function') {
       onBeforeUnmount(() => {
          invalidateOfficialImagePrompts({ invalidateAllConversations: true, blockUntaggedAfterStop: true, unmounting: true })
       })
    }

    const cancelOfficialImageRetry = () => {
       officialImageRetryDialog.value = null
    }

    const switchAccountFromOfficialImageRetry = () => {
       officialImageRetryDialog.value = null
       openAiAccountSettings('')
    }

    const confirmOfficialImageRetry = async () => {
       const pending = officialImageRetryDialog.value
       if (!pending) return
       // Clear immediately so the one-time officialPermit is sent at most once (INTERFACE.md §7.4).
       const epoch = currentOfficialImageEpoch()
       officialImageRetryDialog.value = null
       await sendOfficialImageRetry(pending, epoch)
    }

    const sendOfficialImageRetry = async (pending, epoch) => {
       const { msg, retry, officialPermit } = pending
       msg.pptRetry = { ...retry, state: 'running', error: '' }
       try {
          await retryMissingPptPages({ ...retry.body, officialPermit })
          if (currentOfficialImageEpoch() !== epoch) {
             if (msg.pptRetry.state === 'running') msg.pptRetry = { ...retry, state: 'idle', error: '' }
             return
          }
          if (msg.pptRetry.state === 'running') msg.pptRetry = { ...msg.pptRetry, state: 'started' }
       } catch (err) {
          if (currentOfficialImageEpoch() !== epoch) {
             msg.pptRetry = { ...retry, state: 'idle', error: '' }
             return
          }
          if (err && err.reason === 'cross_border_consent_required') {
             msg.pptRetry = { ...retry, state: 'idle', error: '' }
             imageConsentDialog.value = {
                resend: () => sendOfficialImageRetry(pending, epoch),
                declined: () => { msg.pptRetry = { ...msg.pptRetry, error: t('chat.officialImageConsentDeclined') } },
             }
             return
          }
          const message = isOfficialPermitInvalid(err)
             ? t('chat.officialImagePermitInvalid')
             : ((err && err.message) || t('chat.pptStartFailed'))
          msg.pptRetry = { ...msg.pptRetry, state: 'idle', error: message }
       }
    }

    const retryMissingPages = async (bubble) => {
       // 模板里拿到的可能是原始对象（chatTurns 不经代理）：改它界面不会更新，取同一气泡的响应式代理
       const msg = reactive(bubble)
       const retry = msg.pptRetry
       if (!retry || retry.state === 'running') return
       const epoch = currentOfficialImageEpoch()
       // 先说清会发生什么：另存一份新文件、原文件不动，缺的页会再出一次图
       const confirmed = await new Promise(resolve => uni.showModal({
          title: t('chat.pptRetryConfirmTitle'),
          content: t('chat.pptRetryConfirmBody'),
          confirmText: t('chat.pptRetryMissing'),
          success: (res) => resolve(!!(res && res.confirm)),
          fail: () => resolve(false),
       }))
       if (!confirmed || currentOfficialImageEpoch() !== epoch) return
       msg.pptRetry = { ...retry, state: 'running', error: '' }
       try {
          await retryMissingPptPages(retry.body)
          if (currentOfficialImageEpoch() !== epoch) {
             if (msg.pptRetry.state === 'running') msg.pptRetry = { ...retry, state: 'idle', error: '' }
             return
          }
          if (msg.pptRetry.state === 'running') msg.pptRetry = { ...msg.pptRetry, state: 'started' }
       } catch (err) {
          if (currentOfficialImageEpoch() !== epoch) {
             msg.pptRetry = { ...retry, state: 'idle', error: '' }
             return
          }
          const retryRequired = extractOfficialImageRetryRequired(err)
          if (retryRequired) {
             msg.pptRetry = { ...retry, state: 'idle', error: '' }
             officialImageRetryDialog.value = {
                msg,
                retry,
                officialPermit: retryRequired.officialPermit,
                provider: retryRequired.provider,
                providerName: ownAiProviderDisplayName(retryRequired.provider, t),
             }
             return
          }
          msg.pptRetry = { ...msg.pptRetry, state: 'idle', error: (err && err.message) || t('chat.pptStartFailed') }
       }
    }

    // --- Rollback Functions ---
    /**
     * 「回退到这条消息」的定位键，拿不到就返回 null（按钮据此置灰）。
     *
     * 两种气泡两种键：从 GET /api/ai/history 回灌的有 dbMessageId（project_ai_message 主键），
     * 本次会话内发出的只有 clientRequestId——主键要等编排器在 turnExecutor 线程上落库才生成，
     * 而 POST /api/agent/chat 的回执早就发走了。气泡自己的 id 是前端自造的 msg-<毫秒>-<序号>，
     * 任何时候都不许拿它当定位键（那正是 D-02：请求在进 handler 之前就被 Jackson 拒掉）。
     */
    const rollbackLocator = (msg) => {
      if (!msg) return null
      const messageId = msg.dbMessageId == null ? null : String(msg.dbMessageId)
      const clientRequestId = msg.clientRequestId || null
      return (messageId || clientRequestId) ? { messageId, clientRequestId } : null
    }

    /**
     * 从此分叉（dev-board#779 K18）：非破坏，所以<b>不弹确认框</b>——原对话一个字不动，
     * 没有什么需要用户点头承担的后果。真正的动作在宿主：fork 出新会话再切过去
     * （复用插件镜像「另起分支继续」那条已有的切换路径）。
     */
    const branchFromMessage = (msg) => {
      if (isStreaming.value) {
        uni.showToast({ title: t('chat.waitCurrentChat'), icon: 'none' })
        return
      }
      const locator = rollbackLocator(msg)
      if (!locator) {
        uni.showToast({ title: t('chat.branchUnavailable'), icon: 'none' })
        return
      }
      if (!currentConversationId.value) return
      emit('fork-from-message', { conversationId: currentConversationId.value, ...locator })
    }

    const openRollbackDialog = (msg, index) => {
      if (isStreaming.value) {
        uni.showToast({ title: t('chat.waitCurrentChat'), icon: 'none' })
        return
      }
      const locator = rollbackLocator(msg)
      if (!locator) {
        uni.showToast({ title: t('chat.rollbackUnavailable'), icon: 'none' })
        return
      }
      rollbackTargetIndex.value = index
      // 预览与「回填到输入框重发」都用用户看到的那份（契约 D）：把回喂给模型的
      // 长文案塞回输入框，用户没法在上面继续编辑，只会一头雾水
      rollbackTargetContent.value = msg.displayContent || msg.content || ''
      rollbackTargetId.value = locator
      showRollbackDialog.value = true
    }

    /**
     * 「重新生成」：换一份回答，走的是和「回退到这条消息」<b>完全同一条链路</b>——
     * 同一个确认框、同一次 rollbackConversation（后端先把原路径整条存成一条存档会话再截断），
     * 唯一的区别在结尾：确认之后不是把原文回填输入框等用户改，而是原样重发一次（审查 D-07）。
     *
     * <p>刻意不另起一条「重放这一轮」的通道：那会变成第二份截断语义，
     * 而截断是会删用户数据的动作，两份实现迟早在存档这件事上漂移。
     *
     * @param assistantIndex 被点的那条助手气泡在 bubbles 里的下标
     */
    const openRegenerateDialog = (assistantIndex) => {
      if (isStreaming.value) {
        uni.showToast({ title: t('chat.waitCurrentChat'), icon: 'none' })
        return
      }
      // 往回找这条回答对应的提问。找不到（开场白、系统确认气泡）就不做——
      // 没有提问就没有「再问一次」可言。
      let userIndex = Number(assistantIndex)
      while (userIndex >= 0 && bubbles.value[userIndex] && bubbles.value[userIndex].role !== 'USER') userIndex--
      const target = userIndex >= 0 ? bubbles.value[userIndex] : null
      if (!target) {
        uni.showToast({ title: t('chat.regenerateNoSource'), icon: 'none' })
        return
      }
      openRollbackDialog(target, userIndex)
      // 只有对话框真开了才算数：openRollbackDialog 可能在流式中 / 定位不到时提前返回，
      // 那时把标志留成 true，下一次普通回退就会莫名其妙地自动重发。
      rollbackResend.value = showRollbackDialog.value
    }

    // 错误卡上的「重试」（Q22）：这一轮什么都没产出就直接原样重发（同一条截断+存档+重发链路，
    // 只是不弹确认框）；有产出（正文、工具步骤、改过文件）时仍走「重新生成」确认框。
    const retryFailedTurn = async (assistantIndex) => {
      if (isEmptyFailedTurn(bubbles.value[assistantIndex])) return retryAfterConsent(assistantIndex)
      openRegenerateDialog(assistantIndex)
    }

    // 同意卡点了「同意并继续」：用户的意图就是「接着问刚才那句」，走重新生成同一条链路
    // （截断 + 存档 + 原样重发），只是不再弹确认框——确认刚刚已经做过了
    // 重发开始前同意卡一直在：连点两下只走一次
    let consentRetrying = false
    const retryAfterConsent = async (assistantIndex) => {
      if (consentRetrying) return
      consentRetrying = true
      try {
        openRegenerateDialog(assistantIndex)
        if (rollbackResend.value) await confirmRollback()
      } finally {
        consentRetrying = false
      }
    }

    // 被同意卡拦下、还没发出去的那条提问：{ requestId, text, stashed, canned, editorHtml, fileIds, imageKeys, files, images, fileList }。
    // 不回填输入框，但用户没点同意就离开这段对话时，字要还给他。
    let blockedDraft = null
    /** 这次发的是现成的一句（示例、开场句），不是用户自己写的 */
    let sendingCanned = false
    /** 输入框里有没有字（「@文件」标签不算） */
    const composerHasWords = () => {
      if (!richInput.value) return false
      const words = richInput.value.cloneNode(true)
      words.querySelectorAll('[data-file-id]').forEach((el) => el.remove())
      return !!words.textContent.trim()
    }
    /** 只剩在同意卡那里的、用户自己写的字；输入框里有别的字、那条已经撤下、或是现成的示例句，都给空 */
    const blockedWords = () => (blockedDraft && !blockedDraft.canned && !composerHasWords()
      && bubbles.value.some((b) => b.clientRequestId === blockedDraft.requestId) ? blockedDraft.text : '')
    const giveBackBlockedWords = async (words) => {
      blockedDraft = null
      if (!words) return
      await nextTick() // 空状态与有对话时是两个输入框
      if (!composerHasWords()) applyRecall(words)
    }
    /** 同意之后那条提问的下落：收下了就清掉还原样留着的草稿，用户后来写的字、加的附件不动；没收下就继续留着 */
    const settleBlockedDraft = async (held, receipt, conversationId) => {
      if (!receiptChatSubmission(submissionTracker, { clientRequestId: held.requestId }, receipt)) {
        held.requestId = bubbles.value.filter((b) => b.role === 'USER').at(-1)?.clientRequestId || held.requestId
        return
      }
      if (blockedDraft === held) blockedDraft = null
      if (typeof sessionStorage !== 'undefined') dropChatDraft(draftStorage, held.stashed)
      if (currentConversationId.value !== conversationId) return
      const unchanged = sameChatDraft(held, {
        editorHtml: richInput.value ? richInput.value.innerHTML : '',
        fileIds: contextFiles.value.map((file) => file.id),
        imageKeys: pastedImages.value.map((image, index) => image.path || `image-${index}`),
      })
      if (!unchanged && composerHasWords()) return
      if (unchanged) {
        inputPrompt.value = ''
        closeMention()
        disarmEsc()
        historyRecall.value = { index: -1, text: '' }
      }
      pastedImages.value = pastedImages.value.filter((image) => !held.images.includes(image))
      if (unchanged) await restoreCarriedTags(held.files, { clearText: true })
    }

    const cancelRollback = () => {
      showRollbackDialog.value = false
      rollbackTargetIndex.value = -1
      rollbackTargetContent.value = ''
      rollbackTargetId.value = null
      rollbackResend.value = false
    }
    // 确认框问的是那一条对话里的话：换到别的对话就收掉，不能带过去
    watch(currentConversationId, cancelRollback)

    const confirmRollback = async () => {
      if (props.conversationOpening) { cancelRollback(); return }
      const askedIn = currentConversationId.value
      const resendDecisionAssist = syncDecisionAssistPreference()
      const resendDecisionAssistOwner = decisionAssistOwner
      const openFileId = props.activeTab?.id ?? null
      const targetIndex = rollbackTargetIndex.value
      const locator = rollbackTargetId.value
      const content = rollbackTargetContent.value
      // 「重新生成」与「回退」的唯一分叉点，先取下来：下面重置状态时它会被清掉
      const resend = rollbackResend.value
      // 这条气泡上的东西**必须在截断之前全部取下来**：rollbackToMessage 会把它摘掉。
      // prompt 取 content（模型当初读到的那份），displayText 取 displayContent，
      // 契约 D 的两条通道各归各位。
      const source = bubbles.value[targetIndex] || null
      const held = resend && source && blockedDraft?.requestId === source.clientRequestId ? blockedDraft : null
      const resendPrompt = resend && source ? (source.content || '') : ''
      const resendDisplay = resend && source ? (source.displayContent || '') : ''
      // 那一轮带过的材料（dev-board#793 K14 ④）。两条路都要它：
      // 回退要把 @附件标签 还原回输入框——只还原文字的话，用户改一个字重发材料就悄悄少了；
      // 重新生成要原样再带一次——同一个问题重问一次而材料没跟着走，模型当然给出不一样的答案，
      // 用户却以为这是「换一份回答」的正常波动。
      const rolledBackAttachments = fileListFromBubble(source)
      // 缺少历史快照不能当成明确无文档；目标切走时也不能让原问落在另一份编辑器。
      if (resend && (!source || source.activeContext === undefined)) {
        cancelRollback()
        uni.showToast({ title: t('chat.regenerateContextLost'), icon: 'none' })
        return
      }
      if (resend && source?.activeContext &&
          String(source.activeContext.id) !== String(activeDocChip.value?.id ?? '')) {
        cancelRollback()
        uni.showToast({ title: t('chat.regenerateTargetChanged', { name: source.activeContext.name }), icon: 'none' })
        return
      }
      // 重放原目标身份，正文是否已落盘不能沿用旧发送时的判断。
      const resendActiveContext = resend && source?.activeContext
        ? { ...source.activeContext, staleBody: true }
        : null

      // 关闭对话框
      showRollbackDialog.value = false

      try {
        // 1. 后端：先把原路径整条存档（不可丢），再删掉目标及其之后的记录。
        //    两步在服务端同一个事务里——存档没成就不截断。
        let archived = null
        // 服务端没受理过的那一轮（QA rc-0.94.0 N1）库里没有，回退无从定位；只在本地撤下再重发
        if (locator && currentConversationId.value && needsServerRollback({ resend, source })) {
          const res = await rollbackConversation(currentConversationId.value, locator)
          archived = res && (res.archivedConversationId || (res.data && res.data.archivedConversationId))
        }

        // 等服务端的工夫换了对话：眼前已是另一条，不去截断它，也不往它里面重发
        if (currentConversationId.value !== askedIn) {
          cancelRollback()
          emit('refresh-history')
          return
        }

        // 2. 在前端删除bubbles（目标一起删——与后端同语义，用户接着在输入框里改了重发）
        chatSuggestions.clear()
        const rolledBackContent = rollbackToMessage(targetIndex)
        // 回退后没有「本轮」：页脚的用量与记住的 runId 都属于被撤下的那一轮（patrol 1204-0900）
        tokenUsage.value = { promptTokens: 0, completionTokens: 0, totalTokens: 0 }
        forgetTurnRun(uniTurnRunStore, currentConversationId.value)

        // 3. 回退：把原文连同那一轮带过的附件标签放回输入框等用户改；
        //    重新生成：原样再问一次，不碰输入框（用户此刻可能已经在里面打了别的东西，
        //    覆盖掉就是丢他的字）。
        //    回填必须等重渲染落地：模板里有两个 ref="richInput" 的 contenteditable
        //    （空状态的欢迎输入框、有对话时的底部输入框）。回退到第一条时 bubbles 变空、
        //    两者互换，紧接着同步写 innerHTML 只会写进马上被销毁的那一个——
        //    表现是「回退了，但输入框是空的，原文没了」。
        //    重新生成反过来**不能等**：等了，第一条提问的重发就会经过一次空状态，
        //    底部输入框被换掉，用户刚打的字跟着没了。
        if (!resend) await nextTick()
        if (!resend && richInput.value && content) {
          richInput.value.innerHTML = escapeHtml(content)
          inputPrompt.value = content
        }
        if (!resend) restoreAttachmentsToInput(rolledBackAttachments)

        // 4. 通知父组件刷新历史（存档会话要在「近期对话」里立刻看得见）
        emit('refresh-history')

        uni.showToast({
          title: resend
            ? t('chat.regenerateSending')
            : (archived ? t('chat.rollbackDoneArchived') : t('chat.rollbackDone')),
          icon: 'none'
        })

        // 5. 重新生成：重发原提问。放在最后——前面任何一步抛异常都不该再发出去
        //    （历史没截断就重发，等于同一个问题在库里问了两遍）。
        //    发的是 resendPrompt 而不是 content：content 是「用户看到的那份」
        //    （displayContent 优先，回填输入框用），而重发要给模型的是它当初读到的那份
        //    （契约 D）。点计划审批卡产生的那类消息两者差一整篇修订稿。
        if (resend && resendPrompt) {
          const conversationId = currentConversationId.value
          const receipt = await sendMessage({
            prompt: resendPrompt,
            decisionAssistEnabled: resendDecisionAssist,
            decisionAssistOwner: resendDecisionAssistOwner,
            displayText: resendDisplay,
            // 原问带过的材料原样再带一次（dev-board#793 K14 ④）：传空数组的话
            // 「重新生成」就成了「换一个问题」——模型手上没有当初那几份材料
            fileList: rolledBackAttachments,
            projectId: props.projectId,
            modelId: currentModelId.value,
            mode: currentModeId.value,
            fileId: openFileId,
            skillIds: currentSkillIds(),
            activeContext: resendActiveContext,
            askedAs: askedId(source),
            // 被同意卡拦下的那条原样重发（粘贴的图只在 held.fileList 里），可能再被拦一次：附件记录要跟着新气泡走。
            // 服务端明说没收，请求号就沿用，与输入框重发失败草稿同一口径
            ...(held ? {
              fileList: held.fileList,
              contentHtml: source.contentHtml,
              clientRequestId: source.sendRejected ? held.requestId : '',
              _userImages: source.images,
              _userContextFiles: held.files,
            } : {})
          })
          if (held) await settleBlockedDraft(held, receipt, conversationId)
          scrollToBottom()
        }
      } catch (err) {
        console.error('[ChatInterface] Rollback failed:', err)
        uni.showToast({ title: t('chat.rollbackFailed', { error: errorText(err) }), icon: 'none' })
      }

      // 重置状态
      rollbackTargetIndex.value = -1
      rollbackTargetContent.value = ''
      rollbackTargetId.value = null
      rollbackResend.value = false
    }

    /**
     * 清掉输入框里的附件草稿（dev-board#793 K14 ③）。
     *
     * **附件跨轮保留只在同一段对话里成立**：换会话/换项目时必须清干净。
     * 不清的话，上一段对话挂着的材料会跟着进下一段——换项目更糟，
     * 那个 fileId 属于别的项目，后端 ToolFileGuard 会拒，用户看到的是
     * 「该附件内容暂不可读」，而他压根不知道自己带了这份东西。
     */
    const clearAttachmentDraft = (before = null) => {
      attachedBefore = null
      addedWhileOpening = null
      cancelImport()
      importBatch.value = null
      isUploading.value = false
      contextFiles.value = before ? contextFiles.value.filter((f) => !before.files.has(String(f.id))) : []
      carriedFileIds.value = []
      pastedImages.value = before ? pastedImages.value.filter((image) => !before.images.has(image)) : []
      if (richInput.value) {
        const kept = new Set(contextFiles.value.map((f) => String(f.id)))
        richInput.value.querySelectorAll('[data-file-id]').forEach((el) => { if (!kept.has(el.getAttribute('data-file-id'))) el.remove() })
        inputPrompt.value = richInput.value.innerText
      }
    }

    // 开始换对话时已经挂着的材料和选好的技能属于上一条；之后才加的跟着写了一半的话走。
    // 没打开就退回来：途中加的记着，再点一次时仍算新的，不当成上一条的
    let attachedBefore = null
    let addedWhileOpening = null
    const attachedNow = () => ({
      files: new Set(contextFiles.value.map((f) => String(f.id))),
      images: new Set(pastedImages.value),
      skills: new Set(selectedSkillIds.value),
    })
    const without = (all, some) => Object.fromEntries(Object.entries(all)
      .map(([kind, ids]) => [kind, new Set([...ids].filter((id) => !some[kind].has(id)))]))
    watch(() => props.conversationOpening, (opening) => {
      if (opening) attachedBefore = addedWhileOpening ? without(attachedNow(), addedWhileOpening) : attachedNow()
      else if (attachedBefore) {
        addedWhileOpening = without(attachedNow(), attachedBefore)
        attachedBefore = null
      }
    })

    const startNewChat = () => {
      dropComponentPending()
      const unsent = blockedWords()
      // New conversation detaches this panel from the old SSE. The server run keeps working
      // and remains visible from history; Stop is the explicit cancellation action.
      setConversationId(null)  // This now triggers resetSSE internally
      pendingOwnAccount.value = undefined
      clearBubbles()           // Use composable method
      selectedSkillIds.value = [] // 手动选的技能属于这一段对话，新会话从干净状态开始
      clearAttachmentDraft()   // 附件跨轮保留只在同一段对话里成立
      giveBackBlockedWords(unsent)
      emit('new-chat')
    }

    const handleSubmit = async (requestedMode = 'steer') => {
      // 对话还没打开：不发，也不留着等会儿补发。字在框里，打开后由用户自己按
      if (props.conversationOpening) {
        pendingTaskMessage.value = null
        sendingCanned = false
        return
      }
      const taskMessage = pendingTaskMessage.value
      pendingTaskMessage.value = null
      dropComponentPending()
      const openFileId = props.activeTab?.id ?? null   // 点发送的这一刻；下面还要存盘、传图，其间可能换文件
      const canned = sendingCanned
      sendingCanned = false
      const askedIn = currentConversationId.value
      // 插件镜像会话只读（dev-board#298）：输入区已换成说明条，这里再拦一道
      // 兜住空态输入框等旁路（后端对镜像会话追加也会拒，这是省一次报错）
      if (props.externalReadOnly) return
      if (isUploadingPasted.value || isUploading.value || importScanning.value) return
      addedWhileOpening = null   // 用在这一条里了，就属于这一条
      // Keep inline reference positions in the model prompt without mutating the editor.
      let text = ''
      let hasAuthoredText = false
      let displayText = ''
      let contentHtml = ''
      if (richInput.value) {
        // 1. First, capture the HTML with inline tags for display in bubble
        // Clone and sanitize for display, keeping file tags
        const displayClone = richInput.value.cloneNode(true)
        // Clean up contenteditable artifacts but keep file tags
        let rawHtml = displayClone.innerHTML
        // Replace <br> with <br/> for consistency
        rawHtml = rawHtml.replace(/<br\s*>/gi, '<br/>')
        // Replace <div> blocks with <br/> + content (preserve line breaks)
        rawHtml = rawHtml.replace(/<div[^>]*>/gi, '<br/>')
        rawHtml = rawHtml.replace(/<\/div>/gi, '')
        // Clean leading <br/> if starts with one
        rawHtml = rawHtml.replace(/^<br\/?>/, '')
        contentHtml = rawHtml.trim()

        // 2. Serialize references in place: removing chips loses source/target roles.
        const authoredClone = richInput.value.cloneNode(true)
        authoredClone.querySelectorAll('[data-file-id]').forEach(tag => tag.remove())
        hasAuthoredText = Boolean(authoredClone.textContent.trim())
        const textClone = richInput.value.cloneNode(true)
        const filesById = new Map(contextFiles.value.map(file => [String(file.id), file]))
        textClone.querySelectorAll('[data-file-id]').forEach(tag => {
          const file = filesById.get(tag.getAttribute('data-file-id'))
          // Only serialize admitted attachments, using full metadata rather than truncated UI labels.
          if (!file) { tag.remove(); return }
          const reference = JSON.stringify({
            [file.isDir ? 'folderId' : 'fileId']: String(file.id), name: file.name,
            ...(file.projectId ? { projectId: String(file.projectId) } : {}),
          })
          tag.replaceWith(document.createTextNode(` @${reference} `))
        })

        displayClone.querySelectorAll('[data-file-id]').forEach(tag => {
          const file = filesById.get(tag.getAttribute('data-file-id'))
          tag.replaceWith(document.createTextNode(file ? ` @${file.name} ` : ''))
        })
        // Use the same newline/entity handling for model text and persisted display text.
        const plainTextOf = (node) => {
          let html = node.innerHTML
          // Replace <br> with newline
          html = html.replace(/<br\s*\/?>/gi, '\n')
          // Replace <div> and <p> with newline (start of block)
          html = html.replace(/<(?:div|p)[^>]*>/gi, '\n')
          // Remove closing tags (implicit newline separation handled by start tags)
          html = html.replace(/<\/(?:div|p)>/gi, '')

          // Decode entities and strip remaining tags
          const temp = document.createElement('div')
          temp.innerHTML = html
          return temp.textContent.trim()
        }
        text = plainTextOf(textClone)
        displayText = plainTextOf(displayClone)
      }
      // 任务卡发出的长指令：模型读全文，气泡只显示一句人话（审阅任务卡）
      if (taskMessage) {
        text = taskMessage.prompt
        hasAuthoredText = true
        displayText = taskMessage.display
        contentHtml = escapeHtml(taskMessage.display)
      }

      const hasImages = pastedImages.value.length > 0
      const hasFiles = contextFiles.value.length > 0

      // 附件跨轮保留之后，「只剩上一轮带过的附件、没有任何新内容」也算空消息
      // （dev-board#793 K14 ③）：否则发完一轮之后误按一次回车，就会把同一批材料
      // 顶着一句空 prompt 再发一遍——白烧一轮钱，用户还不知道自己按了什么。
      const onlyCarriedAttachments = hasFiles && !hasImages
        && contextFiles.value.every((f) => carriedFileIds.value.includes(String(f.id)))

      // 禁止发送纯空消息：必须有文本、图片或文件上下文至少其一
      if (!hasAuthoredText && !hasImages && (!hasFiles || onlyCarriedAttachments)) {
        if (isStreaming.value) {
          // 如果正在流式传输，允许中断操作
          return
        }
        // 显示提示
        if (typeof uni !== 'undefined') {
          uni.showToast({ title: t('chat.emptyMessageToast'), icon: 'none' })
        }
        return
      }

      // 只有图片、没有文字：图片本身现在会随消息真的发出去（模型支持读图就直送、
      // 不支持则降级 OCR），但 prompt 是空串——用户看着自己的图片气泡等回答，
      // 模型收到的是一条没说要做什么的空消息。先问清楚要干嘛。
      if (!hasAuthoredText && hasImages && typeof uni !== 'undefined') {
        uni.showModal({
          title: t('chat.imageNeedsCaptionTitle'),
          content: t('chat.imageNeedsCaptionContent'),
          showCancel: false,
          confirmText: t('chat.gotIt')
        })
        return
      }

      // 平台通道且这台电脑还没登录账户：发送前就地登录（登录后置，dev-board#1046）。
      // 取消就停在原地，草稿与附件一个都不动；已连接时 requireAccount 走缓存，不多一次请求。
      if (!(await ensureAiAccount())) return
      // 登录、存盘、传图都要等。其间真的换成了别的对话，这句话就不发，留在框里
      const movedOn = (id) => {
        if (chatAlive && currentConversationId.value === id) return false
        if (chatAlive && !taskMessage) uni.showToast({ title: t('chat.sendFailedDraftKept'), icon: 'none' })
        return true
      }
      if (movedOn(askedIn)) return

      const suggestionSnapshot = chatSuggestions.capture()
      const prompt = text
      const submissionMode = isStreaming.value && requestedMode === 'queue' ? 'queue' : 'steer'
      const editorHtml = richInput.value ? richInput.value.innerHTML : ''
      const selectedSkillSnapshot = currentSkillIds()
      const decisionAssistSnapshot = syncDecisionAssistPreference()
      const decisionAssistOwnerSnapshot = decisionAssistOwner
      const conversationId = currentConversationId.value || newConversationId()
      if (!currentConversationId.value) setConversationId(conversationId)

      // 先定住本次要带走的那几张，再去上传：上传要走网络，其间用户还可能继续粘贴，
      // 拿 pastedImages 的实时值会一边漏掉新贴的、一边把它顺手清掉。
      const pastedBatch = pastedImages.value.slice()

      // 发消息之前先把当前文档落盘（dev-board#793 K14 ⑤，审查 E-9）。
      //
      // 病灶：桌面端只上送 activeContext 的 id/name，后端回落到 read_document 去读
      // **磁盘上已保存的那一版**；而 LOWA 的自动保存是防抖的（最长 2.5 秒 + 一次导出上传）。
      // 用户敲完一段话立刻回车问「我刚改的这段有没有问题」，模型看到的是改动之前的版本，
      // 而末位提醒还斩钉截铁地说「其正文已内联注入…可直接阅读分析」。
      //
      // 超时 1.5 秒：这一步串在用户按下回车到消息发出之间，等不起 10 秒。
      // **失败不阻断发送**——落不了盘也要把消息发出去，只是活跃文档降级成「只带壳」，
      // 让模型用 doc_get_document_text 走编辑器桥拿实时正文（那条路读的是内存里的当前状态）。
      const chipTab = activeDocChip.value
      let activeDocFlushed = true
      if (chipTab && typeof props.flushActiveDocument === 'function') {
        try {
          activeDocFlushed = await props.flushActiveDocument(chipTab.id, { timeoutMs: 1500 }) !== false
        } catch (e) {
          console.warn('[ChatInterface] flush active document failed', e)
          activeDocFlushed = false
        }
      }

      // 互斥已去除（审查 E-4）：挂了附件也照样带上当前文档。
      // 原来的判据是 `(!hasFiles && !hasImages && props.activeTab)`——只要有任何附件，
      // 活跃文档就是 null，后端整个 # Active Document 段与末位 [系统提醒] 都不生成，
      // 「对照这份对方发来的 docx 改一下当前文档第 3 条」这类跨材料工作流整条被切断。
      // 有附件时后端只注入 id/name + readHint 不注入正文（控 token），判据在后端一处。
      //
      // chip 被用户摘掉时 activeDocChip 为 null，本轮就真的不带——
      // 「帮我查一下最新的司法解释」这类与文档无关的提问不该每轮都拖着几万字的合同。
      const selectionChip = activeSelectionChip.value
      // 发送瞬间再读一次实时指针：胶囊是事件驱动的快照，可能已过期，也不含光标段落/锚点。
      // 用户摘掉了选区胶囊就不带；读失败（null）退回胶囊原行为。
      let pointerFields = {}
      if (chipTab && !activeSelectionDismissed.value && typeof props.readActivePointer === 'function') {
        try {
          pointerFields = buildPointerFields(await props.readActivePointer(chipTab.id))
        } catch (e) {
          console.warn('[ChatInterface] read active pointer failed', e)
        }
      }
      if (movedOn(conversationId)) return
      const pointerKnown = Object.keys(pointerFields).length > 0
      const activeContext = chipTab ? {
        id: chipTab.id,
        name: chipTab.name,
        fileType: props.activeTab.fileType,
        wpsFileId: props.activeTab.wpsFileId,
        pane: props.activeTabPane,
        // 没能落盘：告诉后端别用磁盘上那份旧正文，改走 readHint 分支
        staleBody: !activeDocFlushed,
        ...(!pointerKnown && selectionChip ? { selectionText: selectionChip.text } : {}),
        ...pointerFields
      } : null
      const attempt = beginChatSubmission(submissionTracker, {
        prompt,
        contentHtml,
        editorHtml,
        fileIds: contextFiles.value.map((file) => file.id),
        imageKeys: pastedBatch.map((image, index) => image.path || `image-${index}`),
        submissionMode,
        conversationId,
        projectId: props.projectId,
        modelId: currentModelId.value,
        mode: currentModeId.value,
        skillIds: selectedSkillSnapshot,
        decisionAssistEnabled: decisionAssistSnapshot,
        decisionAssistOwner: decisionAssistOwnerSnapshot,
        activeContext,
        assistantFileOpen: props.assistantFileOpen,
      }, () => {
        try { return crypto.randomUUID() } catch (e) { return `chat-${Date.now()}-${Math.random().toString(36).slice(2)}` }
      })
      let pastedFileList = Array.isArray(attempt.pastedFileList) ? attempt.pastedFileList : []
      if (pastedBatch.length && !attempt.pastedPrepared) {
        // 上传这段时间里 isStreaming 还是 false、输入框也还没清空，再按一次回车
        // 会把同一批图重复上传、同一条消息发两遍——自己上一道闩。
        // 上传结束到 sendMessage 之间只有同步代码，而 sendMessage 是同步置起
        // isStreaming 的，所以这道闩到这里就可以撤。
        isUploadingPasted.value = true
        try {
          const uploaded = await uploadPastedImages(pastedBatch)
          pastedFileList = uploaded.files
          if (uploaded.failed > 0) {
            // 上传失败的不并入附件，这条提示是用户唯一能知道「模型没收到图」的地方
            uni.showToast({
              title: t('chat.pastedImageUploadFailed', { count: uploaded.failed }),
              icon: 'none',
              duration: 3000
            })
          }
        } finally {
          isUploadingPasted.value = false
        }
        attempt.pastedFileList = pastedFileList
        attempt.pastedPrepared = true
        if (movedOn(conversationId)) {
          failChatSubmission(submissionTracker, attempt)
          return
        }
      }

      // Use context files as fileList；粘贴的图片走同一条 contextItems 通道
      const fileListToSend = contextFiles.value.map(f => ({
        id: f.id,  // useAgentStream.js uses f.id to extract fileIds
        fileName: f.name,
        fileType: f.fileType,
        wpsFileId: f.wpsFileId,
        isDir: f.isDir,
        projectId: f.projectId,
        projectName: f.projectName,
        readOnly: f.readOnly
      })).concat(pastedFileList.map(f => ({
        id: f.id,
        fileName: f.name,
        fileType: f.fileType,
        wpsFileId: f.wpsFileId,
        isDir: false
      })))

      // Save images and context files for user bubble display
      const imagesToShow = pastedBatch.map(img => ({ path: img.path }))
      // 挂到用户气泡上的**完整**附件记录（dev-board#793 K14 ④）。
      // 原来只存 {id,name,isDir} 的精简副本，于是「重新生成」（K11）只能传 fileList: []——
      // 同一个问题重问一次、材料却没跟着走，模型当然给出不一样的答案。
      const contextFilesToShow = contextFiles.value.map(attachmentRecord).filter(Boolean)

      if (activeContext) {
        console.log('[ChatInterface] Auto-attaching active context:', activeContext.name)
      }

      const typedAtSend = typedText()
      const receipt = await submitChatAttempt(attempt, () => sendMessage({
        prompt,
        displayText,
        contentHtml, // Pass HTML with inline tags for bubble display
        fileList: fileListToSend,
        projectId: props.projectId,
        modelId: attempt.modelId,
        mode: attempt.mode, // Agent 模式: ASK, PLAN, AGENT
        activeContext: attempt.activeContext, // NEW: Auto-detected active tab context
        assistantFileOpen: attempt.assistantFileOpen,
        fileId: openFileId,
        // ASK 模式下 skill 不生效，一律不带——省得后端与面板的状态各说各话
        skillIds: attempt.skillIds,
        decisionAssistEnabled: attempt.decisionAssistEnabled,
        decisionAssistOwner: attempt.decisionAssistOwner,
        submissionMode,
        clientRequestId: attempt.clientRequestId,
        // Pass for user bubble display
        _userImages: imagesToShow,
        _userContextFiles: contextFilesToShow
      }))

      if (!receiptChatSubmission(submissionTracker, attempt, receipt)) {
        failChatSubmission(submissionTracker, attempt)
        // Q33: a turn refused before the server accepted it (e.g. an empty wallet) is not saved anywhere; keep
        // the kept draft across a reload too, so the lawyer doesn't lose the question they typed.
        // On the first message the welcome box is swapped for the bottom box, so the visible box can be empty here
        // although the draft was "kept": put the question back where the lawyer can see it.
        // 任务卡的指令不回填输入框：卡片自己回来报错
        if (taskMessage) return false
        // 被同意卡拦下不是发送失败：不提示、不回填，卡片就在那条回答里；点了同意原样重发
        if (bubbles.value.some((b) => b.originClientRequestId === attempt.clientRequestId && b.consentRequired)) {
          const boxText = richInput.value ? (richInput.value.innerText || '').trim() : ''
          const untouched = !!boxText && richInput.value.innerHTML === editorHtml
          blockedDraft = {
            requestId: attempt.clientRequestId, canned,
            text: untouched ? boxText : (displayText || prompt),
            stashed: canned ? '' : (boxText || displayText || prompt),
            editorHtml, fileIds: attempt.fileIds, imageKeys: attempt.imageKeys,
            files: contextFilesToShow, images: pastedBatch, fileList: fileListToSend,
          }
          keepUnsentDraftAcrossReload(blockedDraft.stashed)
          // 第一条提问发出时输入框整块换过：附件标签照正常发送那样挂回去
          if (!boxText) await restoreCarriedTags(contextFilesToShow, { clearText: false })
          return
        }
        const visibleText = richInput.value ? (richInput.value.innerText || '').trim() : ''
        const refusedText = visibleText || displayText || prompt
        if (!visibleText && refusedText && currentConversationId.value === conversationId) { await nextTick(); applyRecall(refusedText) }
        keepUnsentDraftAcrossReload(refusedText)
        uni.showToast({ title: t('chat.sendFailedDraftKept'), icon: 'none' })
        return
      }
      keepUnsentDraftAcrossReload('')
      if (blockedDraft?.requestId === attempt.clientRequestId) blockedDraft = null

      // 话已送到原来那条，人已在另一条：框里还是这句就清掉，附件不挂过来
      if (currentConversationId.value !== conversationId) {
        if (!taskMessage && typedAtSend && typedText() === typedAtSend && !contextFiles.value.length) clearComposer()
        return attempt.clientRequestId || true
      }

      chatSuggestions.received(suggestionSnapshot, attempt.clientRequestId)

      // Receipt is the durability boundary. Only clear the exact draft and attachments that
      // produced it; text/images added while the request was in flight stay for the next send.
      const currentDraft = {
        prompt,
        contentHtml,
        editorHtml: richInput.value ? richInput.value.innerHTML : '',
        fileIds: contextFiles.value.map((file) => file.id),
        imageKeys: pastedImages.value.map((image, index) => image.path || `image-${index}`),
        submissionMode: attempt.submissionMode,
        conversationId: currentConversationId.value,
        projectId: props.projectId,
        modelId: currentModelId.value,
        mode: currentModeId.value,
        skillIds: currentSkillIds(),
        activeContext: attempt.activeContext,
        assistantFileOpen: attempt.assistantFileOpen,
        decisionAssistEnabled: syncDecisionAssistPreference(),
        decisionAssistOwner,
      }
      // 任务卡的消息不是输入框里的草稿：律师写了一半的话不跟着清掉
      const draftUnchanged = !taskMessage && shouldClearChatDraft(attempt, currentDraft)
      if (draftUnchanged) {
        inputPrompt.value = ''
        // 草稿没了，挂在草稿上的三个瞬态也一并复位（K15/K16）
        closeMention()
        disarmEsc()
        historyRecall.value = { index: -1, text: '' }
        // 附件不在这里清（K14 附件跨轮保留，见下方注释）。
        // 粘贴图发后即清：它们已经被上传成项目文件，要继续用就从文件树拖回来
        // （contextFiles 那条路），把 base64 缩略图一直挂在输入框里既占内存又没有摘除入口
        pastedImages.value = pastedImages.value.filter((image) => !pastedBatch.includes(image))
      }

      // 附件跨轮保留（dev-board#793 K14 ③，审查 E-2）：清文字，**不清附件**。
      //
      // 「把这份合同发给 AI → 它答了 → 再问一句『第 8 条有没有问题』」是最自然的两轮交互，
      // 而原来收到 receipt 就把本轮 contextFiles 过滤掉、连输入框里的内联标签一起清空，
      // 第二轮的 system prompt 里一个 <file> 段都没有——模型既看不到原文、
      // 也不知道那份文件的 fileId（那个 id 只出现在上一轮的 system prompt 里）。
      // Office 插件那一侧本来就跨轮保留，两端行为分叉。
      //
      // **必须挂在 draftUnchanged 外面**：首条消息发出去时输入卡片整块被 v-if 换掉
      //（空状态 ⇄ 有对话），editorHtml 已经变成空串、指纹必然不匹配。挂在里面的话，
      // 表现就是「第一条之后附件全没了，第二条之后才正常」（真机实测到的形态）。
      await restoreCarriedTags(contextFilesToShow, { clearText: draftUnchanged })

      scrollToBottom()
      return attempt.clientRequestId || true
    }

    // ---- 长任务可控（停止本轮 / 停止单个后台任务）----
    // 硬规则：文案一律「正在停止」，不许写「已停止」。后端的取消是
    // future.cancel(true) + 簿记，打不断已经发出去的 HTTP 读——在途的 LLM 调用会跑完，
    // 交给 pptx-service 的活儿也会跑完并落盘。说「已停止」就是骗人。
    const stoppingTasks = ref({}) // taskId -> true（按钮进入「正在停止…」）

    // 停止本轮生成：仍走既有 abort（POST /api/agent/cancel/{cid} + 断前端连接），
    // 这里只补一句诚实的提示。慢工具（dispatch_subtask 能跑 630 秒、AI PPT 十几分钟）
    // 中间的取消响应点已由编排器在每个工具前检查 isCancelled 提供。
    // 返回 abort 的 promise：菜单栏那条「停止当前任务」要等它真发完取消请求再去收
    // 后台任务，两个入口必须是同一条路（menuStop 复用本函数）。
    const handleAbort = () => {
      if (props.conversationOpening) return
      invalidateOfficialImagePrompts({ invalidateRunning: true, blockUntaggedAfterStop: true })
      uni.showToast({ title: t('chat.abortToast'), icon: 'none' })
      return abort()
    }

    // 暂停（用户控制 5）：后端在下一个安全步骤收尾成 paused/user_pause，之后用「继续执行」续跑
    const handlePause = async () => {
      if (!isStreaming.value || pausePending.value || props.conversationOpening) return
      const outcome = await pause()
      if (outcome === 'failed') uni.showToast({ title: t('chat.pauseFailed'), icon: 'none' })
    }

    // 撤销本次 AI 修改（用户控制 3/4）。快照只在后端内存里（24 小时、新一轮开始即替换），
    // 所以入口出不出要问后端；按「会话 + 最后一条气泡」记一份，换了就重新问。
    const runUndo = ref({ key: '', available: false, files: [], state: 'idle' })
    const agentRunApi = (path, method = 'GET', id = currentConversationId.value) => fetch(`${getApiBaseUrl()}/api/agent/${path}/${id}`, {
      method,
      headers: { 'Content-Type': 'application/json', 'X-Session-Id': getSessionId() || '' }
    })
    const lastBubbleUndoKey = computed(() => {
      const list = bubbles.value
      const last = list.length ? list[list.length - 1] : null
      if (!currentConversationId.value || !shouldOfferRunUndo(last, { isLatest: true, isStreaming: isStreaming.value })) return ''
      return `${currentConversationId.value}:${last.id}`
    })
    watch(lastBubbleUndoKey, async (key) => {
      if (runUndo.value.key === key) return
      runUndo.value = { key, available: false, files: [], state: 'idle' }
      if (!key) return
      try {
        const response = await agentRunApi('undo')
        const body = response.ok ? await response.json() : null
        if (runUndo.value.key !== key) return
        runUndo.value = { key, available: !!(body && body.available), files: (body && body.files) || [], state: 'idle' }
      } catch (e) {
        console.warn('[ChatInterface] undo status unavailable:', e)
      }
    })
    const showRunUndo = (msg, index) => {
      if (!runUndo.value.key || !(runUndo.value.available || runUndo.value.state === 'done')) return false
      return shouldOfferRunUndo(msg, { isLatest: index === bubbles.value.length - 1, isStreaming: isStreaming.value })
    }
    const handleUndoRun = () => {
      const current = runUndo.value
      const conversationId = currentConversationId.value
      if (current.state !== 'idle' || !current.available || isStreaming.value) return
      uni.showModal({
        title: t('chat.undoRunConfirmTitle'),
        content: t('chat.undoRunConfirmContent', { files: formatUndoFiles(current.files, t) }),
        confirmText: t('chat.undoRunConfirmOk'),
        success: async (res) => {
          if (!res.confirm || runUndo.value !== current) return
          current.state = 'running'
          const files = formatUndoFiles(current.files, t)
          const release = beginUndoHold({ files, title: t('chat.undoRunRunning'), ui: { showLoading: o => uni.showLoading(o), hideLoading: () => uni.hideLoading() }, overlay: on => setGlobalOverlay(on, 'undo-run') })
          let view
          try {
            // dev-board#1963：轮次结束时后端关掉了本会话的 SSE，恢复要下发给编辑器的
            // doc_checkpoint_restore 没有通道可走。先接回来；接不上由后端回 EDITOR_DISCONNECTED。
            await reattachSSE(conversationId)
            const response = await agentRunApi('undo', 'POST', conversationId)
            let body = null
            try { body = await response.json() } catch (e) { /* 读不出来按状态码判 */ }
            view = undoResultView(response.status, body, t, files)
            if (view.state === 'done' || body?.status === 'partial') announceAiChangesWithdrawn()
          } catch (e) {
            console.warn('[ChatInterface] undo result unknown:', e)
            view = undoResultView(0, null, t, files)
          } finally {
            release()
          }
          // 接回连接会重建气泡，入口可能已换成同一段对话的新一份；人在别的对话时只告知结果
          const shown = runUndo.value.key.startsWith(`${conversationId}:`) ? runUndo.value : current
          shown.state = view.state === 'gone' ? 'idle' : view.state
          if (view.state === 'gone') shown.available = false
          if (view.state === 'done') uni.showToast({ title: view.message, icon: 'none' })
          else uni.showModal({ title: t('chat.undoRunConfirmTitle'), content: view.message, showCancel: false, confirmText: t('chat.gotIt') })
        }
      })
    }
    onMounted(() => {
      if (props.assistantMode || props.pane === 'side' || typeof localStorage === 'undefined') return
      const files = takeUnfinishedUndo(localStorage)
      if (files) uni.showModal({ title: t('chat.undoRunConfirmTitle'), content: t('chat.undoRunUnconfirmed', { files }), showCancel: false, confirmText: t('chat.gotIt') })
    })

    const toggleFollowUpMode = () => {
      followUpMode.value = followUpMode.value === 'steer' ? 'queue' : 'steer'
      try { uni.setStorageSync('awd_agent_follow_up_mode', followUpMode.value) } catch (e) { /* ignore */ }
    }

    const inboxAction = async (action) => {
      try {
        await action()
      } catch (e) {
        uni.showToast({ title: errorText(e, t('chat.inboxUpdateFailed')), icon: 'none' })
      }
    }
    const handleInboxEdit = ({ item, message }) => inboxAction(() =>
      updateInbox(item.id, { message, expectedRevision: item.revision }))
    const handleInboxDelete = (item) => inboxAction(() => deleteInbox(item.id, item.revision))
    const handleInboxMove = ({ item, position }) => inboxAction(() =>
      updateInbox(item.id, { position, expectedRevision: item.revision }))
    const handleInboxSendNow = (item) => inboxAction(() =>
      updateInbox(item.id, { submissionMode: 'steer', expectedRevision: item.revision }))

    /**
     * 用户气泡下那行送达状态（dev-board#779 K7②）。
     *
     * 判据只有 receiptState / submissionMode 这两个既有字段，不另起一份状态机。
     * 只有「曾经排过队」的插话在被读取后才报「已送达」：普通消息发出去就是 applied，
     * 每条下面都挂一行回执只是噪音。历史回灌出来的气泡没有 receiptState，自然无角标。
     */
    const receiptLabel = (msg) => {
      if (!msg || msg.role !== 'USER') return ''
      if (msg.receiptState === 'pending') {
        return msg.submissionMode === 'queue' ? t('chat.receiptPendingQueued') : t('chat.receiptPendingSteer')
      }
      return msg.wasPendingInbox && msg.receiptState === 'applied' ? t('chat.receiptApplied') : ''
    }

    // 待处理区与对话流的关联（dev-board#779 K7③）：正文留在对话流（那是阅读主场，
    // 这条被读取后待处理区就消失了，正文只放在那里等于一读即丢），待处理区退成引用行
    // ——它是操作台（编辑/排序/立即发送/删除），就在输入框上方，越矮越好。
    // 这里只告诉 AgentInbox 哪几条在流里已经有完整气泡了。
    const inboxStreamIds = computed(() => bubbles.value
      .filter((b) => b.role === 'USER' && b.inboxMessageId)
      .map((b) => b.inboxMessageId))
    const handleInboxLocate = (item) => {
      const index = bubbles.value.findIndex((b) => b.role === 'USER' && b.inboxMessageId === item.id)
      if (index < 0) return
      const row = navigateToMessage({ index })
      if (!row) return
      // 滚到位还不够：长会话里自己那条插话和上下文长得一样，不闪一下仍要自己找
      // （同 jumpToAttention 的手法，闪的类名不同是因为那套样式在 RootBubble 的
      // scoped style 里，这里闪的是 ChatInterface 自己渲染的 .message-row）。
      row.classList.add('chat-inbox-flash')
      setTimeout(() => row.classList.remove('chat-inbox-flash'), 1600)
    }

    // 只列还在跑的：已完成/失败的条目留在浮窗里供用户核对结果，控制条不该再给停止按钮
    const runningTasks = computed(() =>
      Object.values(backgroundTasks.value || {}).filter(t => t && t.status === 'running')
    )

    // 与 BackgroundTaskIndicator.getTaskTypeName 同一张表（两处都要改，取值来自后端 TaskInfo.TaskType）
    const taskTypeName = (type) => ({
      'PPTX_GENERATE': t('chat.taskPptGenerate'),
      'PPTX_MODIFY': t('chat.taskPptModify'),
      'FILE_PROCESS': t('chat.taskFileProcess'),
      'WEB_FETCH': t('chat.taskWebFetch'),
      'OTHER': t('chat.taskOther'),
      'PLUGIN_JOB': t('chat.taskPluginJob')
    })[type] || type || t('chat.taskBackgroundFallback')

    const handleCancelTask = async (task) => {
      if (!task || !task.taskId || stoppingTasks.value[task.taskId]) return
      // 插件后台任务（PluginJobService）按 jobId 取消，归属校验是项目成员，不走会话那条路
      if (task.type === 'PLUGIN_JOB') {
        stoppingTasks.value = { ...stoppingTasks.value, [task.taskId]: true }
        try {
          await cancelPluginJob(task.taskId)
          uni.showToast({ title: t('chat.stoppingTask'), icon: 'none' })
        } catch (e) {
          console.warn('[ChatInterface] 停止插件后台任务失败:', e)
          uni.showToast({ title: t('chat.stopNotEffective'), icon: 'none' })
          stoppingTasks.value = { ...stoppingTasks.value, [task.taskId]: false }
        }
        return
      }
      // conversationId 优先取任务自己带的：后台任务跨会话切换仍在跑，
      // 拿当前会话去停别的会话的任务会被后端 403 挡掉
      const cid = task.conversationId || currentConversationId.value
      if (!cid) return
      stoppingTasks.value = { ...stoppingTasks.value, [task.taskId]: true }
      try {
        await cancelBackgroundTask(cid, task.taskId)
        uni.showToast({ title: t('chat.stoppingTask'), icon: 'none' })
      } catch (e) {
        // 后端对「任务已经结束」返 404——那不是故障，只是按晚了；两种情况给同一句可读提示
        console.warn('[ChatInterface] 停止后台任务失败:', e)
        uni.showToast({ title: t('chat.stopNotEffective'), icon: 'none' })
        stoppingTasks.value = { ...stoppingTasks.value, [task.taskId]: false }
      }
    }

    // 续跑提示文案：区分「步数用完」和「上次进程被杀」两种中断来源
    const continueHint = computed(() => {
      const reason = agentPaused.value && agentPaused.value.reason
      if (reason === 'process_interrupted') return t('chat.continueHintInterrupted')
      if (reason === 'user_pause') return t('chat.continueHintUserPaused')
      if (reason === 'max_depth') return t('chat.continueHintPaused')
      return t('chat.continueHintPausedGeneric')
    })

    // 一键续跑（步数超限暂停 / 进程中断）：等价于用户输入「继续」（后端 depth 归零重新起循环），
    // 复用 sendMessage 的会话/模型/助手上下文。
    const handleContinue = async () => {
      if (isStreaming.value || props.conversationOpening) return
      await sendMessage({
        prompt: t('chat.continuePrompt'),
        projectId: props.projectId,
        modelId: currentModelId.value,
        mode: currentModeId.value,
        skillIds: currentSkillIds()
      })
      scrollToBottom()
    }

    // --- History Loading Logic ---
    /**
     * 历史消息 → 气泡。首屏与「向上翻更早」两条路共用同一份映射：各写一份的话
     * 翻上去的那几轮会和首屏那几轮长得不一样（附件、回退键、时间戳都在这里补）。
     */
    const historyBubbles = (loadedMsgs) => {
       const built = []
       ;(loadedMsgs || []).forEach(msg => {
          const role = msg.role?.toUpperCase() || 'USER'

          if (role === 'USER') {
              built.push({
                  id: msg.id,
                  // 回退定位键：回灌的气泡有真正的主键，用它；clientRequestId 是本字段上线后
                  // 落库的行才有（存量行为 null），两者任给其一就够（见 rollbackLocator）
                  dbMessageId: msg.id,
                  clientRequestId: msg.clientRequestId || null,
                  role: 'USER',
                  content: msg.content,
                  // 契约 D：后端 GET /api/ai/history 带 displayContent（可空）。
                  // 渲染一律 displayContent || content——不带这个字段时与今天完全一致。
                  // 助手消息刻意不走这条回退：那边的 content 是协议 XML，要解析而不是直显，
                  // 而 displayContent 只会写在用户消息上。
                  displayContent: msg.displayContent || '',
                  // 消息 ↔ 附件持久关联（dev-board#793 K14 ④）：后端
                  // GET /api/ai/history 带 attachments（可空）。没有这个字段时是空数组，
                  // 与今天完全一致；有的话历史里就能看见「这一轮我发过哪几份材料」。
                  // 形状必须与 live 那条路一致（attachmentRecord），否则会变成
                  // 「刷新前能重新生成、刷新后不能」，而这种差别不会有任何东西报错
                  contextFiles: attachmentsFromHistory(msg.attachments),
                  // 降级提示刻意不回放：它说的是「那一轮发生的事」
                  contextNotices: [],
                  timestamp: formatTime(msg.createdAt)
              })
          } else {
              const bubble = parseAssistantHistory(msg.content || '', msg.reasoning)
              bubble.id = msg.id
              bubble.originClientRequestId = [...built].reverse().find(b => b.role === 'USER')?.clientRequestId || null
              bubble.timestamp = formatTime(msg.createdAt)
              bubble.amountNote = msg.amountNote || ''
              bubble.answeredModel = msg.answeredModel || ''
              const recoveredTodos = recoverPlanTodos(bubble.processes)
              if (recoveredTodos !== null) {
                  bubble.planTodos = recoveredTodos
                  // 判据必须与 recoverPlanTodos 同源：各写一份时失败的 todo_write 也会命中，
                  // 而 findLastIndex 落空（-1）会把计划卡 splice 到整条时间线最前面
                  const planIndex = bubble.timeline.findLastIndex(entry => entry.type === 'process' && entry.data.items.some(isPlanSnapshotCall))
                  bubble.timeline.splice(planIndex < 0 ? bubble.timeline.length : planIndex + 1, 0, { type: 'plan', data: recoveredTodos })
              }
              built.push(bubble)
          }
       })
       return built
    }

    // 问题卡的已回答判定：这条助手消息后面还有用户消息，说明那一问已经答过了。
    // 只写 answered（历史态徽标），不靠它控制可操作性——那条链仍是 RootBubble 的
    // isLatest（仅最新一条助手消息可操作）。两者一致：真正未答的那一问必然是末条。
    const markAnsweredQuestions = () => {
       // 「已交给〈助理〉」这句回执（AssignmentTools.confirmationSentence）恰好一行、以句号收尾，点的名字与卡片上写的一致；
       // 没有这么严的话，「好，已交给法院的材料有三份：…」这样的普通回答会被当成已确认
       const ASSIGN_CONFIRMED_RE = /^交办已设好[：:]|^Standing instruction set:/i
       const ASSIGN_HANDED_RE = /^好，已交给.+：.+。$|^Okay, .+ will take care of it: .+\.$/
       const confirmedBy = (text, card) => {
          if (ASSIGN_CONFIRMED_RE.test(text)) return true
          if (!ASSIGN_HANDED_RE.test(text)) return false
          const named = /^(?:交给：|Assistant: )(.+)$/m.exec(String(card.text || ''))
          const name = named && named[1].replace(/[“”‘’「」『』《》"']/g, '').replace(/[。．.！!；;，,、：:\s]+$/, '')
          return !name || text.startsWith('好，已交给' + name + '：') || text.startsWith('Okay, ' + name + ' will take care of it: ')
       }
       const ASSIGN_CANCELLED_RE = /^好的，已取消设置这条交办|^Okay,\s*I(?:'ve| have)?\s+cancelled/i
       let seenLaterUser = false
       let nextUser = null
       for (let i = bubbles.value.length - 1; i >= 0; i--) {
          const b = bubbles.value[i]
          if (b.role === 'USER') { seenLaterUser = true; nextUser = b; continue }
          if (b.question && b.question.confirmKind === 'assignment') {
             // Round-2 P0 (SF-2): inspect the immediately following bubble FIRST for explicit
             // confirmed/cancelled reply prefix regardless of later USER messages in the thread.
             const immediateNext = bubbles.value[i + 1]
             if (immediateNext && immediateNext.role === 'ASSISTANT') {
                const nextText = String(immediateNext.content || '').trim()
                const matchedConfirmed = confirmedBy(nextText, b.question)
                const matchedCancelled = ASSIGN_CANCELLED_RE.test(nextText)
                if (matchedConfirmed || matchedCancelled) {
                   b.question.answered = true
                   if (!b.question.answer && Array.isArray(b.question.options) && b.question.options.length >= 2) {
                      b.question.answer = { selected: [matchedCancelled ? b.question.options[1] : b.question.options[0]], other: '' }
                   }
                   continue
                }
             }
          }
          if (b.question && seenLaterUser) {
             b.question.answered = true
             // ask_user（dev-board#868）：紧跟着的那条用户消息就是回答，读回「当时选了什么」
             // 给只读态高亮。id 对不上（用户没点卡、自己打了一句）就不高亮，只显示已作答
             if (b.question.kind === 'ask_user' && !b.question.answer && nextUser) {
                const parsed = parseAskUserAnswer(nextUser.content)
                if (parsed && (!b.question.id || parsed.id === b.question.id)) {
                   b.question.answer = { selected: parsed.selected, other: parsed.other }
                }
             }
          }
       }
    }

    // 历史分页（dev-board#811 K31，审查 C-12）。首屏只取最近一页，向上滚再补更早的。
    // hasMore 为假时这三个状态恒定，翻页那条链整条不参与——旧后端（不认 limit，回裸数组）
    // 与夹具直接传数组的调用一样落在这一档。
    // 首屏取多少条。60 ≈ 30 轮问答，桌面端一屏往上翻两三次的量；再大就退回「打开历史
    // 先卡一下」，再小则几乎每次打开都要立刻补一页。
    const HISTORY_PAGE_SIZE = 60
    const historyHasMore = ref(false)
    const historyBefore = ref(null)
    const historyLoadingOlder = ref(false)

    /**
     * @param loaded 整条会话的数组（旧调用形态、夹具、旧后端），或
     *   `{ messages, hasMore, nextBefore }` 信封（带 limit 请求时后端回的形状）
     */
    const loadMessages = (conversationId, loaded) => {
       chatSuggestions.clear()
       dropComponentPending()
       const page = Array.isArray(loaded) ? { messages: loaded, hasMore: false, nextBefore: null } : (loaded || {})
       const loadedMsgs = page.messages || []
       const unsent = blockedWords()
       console.log('[ChatInterface] Loading history...', loadedMsgs.length)
       setConversationId(conversationId)  // This triggers resetSSE internally
       clearBubbles()  // Clear existing using composable method
       // 切会话即重置手动选择：技能是按轮携带的，不该跨会话粘住；打开途中新选的是给这一条的，留下
       selectedSkillIds.value = attachedBefore ? selectedSkillIds.value.filter((id) => !attachedBefore.skills.has(id)) : []
       clearAttachmentDraft(attachedBefore) // 同理：上一段对话挂着的材料不该跟进这一段
       const composer = richInput.value
       const typed = composer?.innerHTML
       // 空状态与有对话时是两个输入框：换过去之后把写了一半的话放回来
       if (typed) nextTick(() => {
         if (!richInput.value || richInput.value === composer || richInput.value.innerHTML) return
         richInput.value.innerHTML = typed
         inputPrompt.value = richInput.value.innerText
       })
       giveBackBlockedWords(unsent)
       historyHasMore.value = !!page.hasMore
       historyBefore.value = page.nextBefore ?? null
       historyLoadingOlder.value = false

       bubbles.value.push(...historyBubbles(loadedMsgs))
       markAnsweredQuestions()

       // 后台续跑关键一步：切回会话时重连 SSE。后端 connect 会推 run_state
       // （运行中还会推 state_recovery 全量续流 + plan_update 恢复任务清单），
       // 已结束的会话则只是挂一条静默连接，不影响静态历史展示。
       reattachSSE(conversationId)

       scrollToBottom()
    }

    /**
     * 向上补一页更早的消息。
     *
     * **补完必须把阅读位置钉回原处**：prepend 会把内容整体往下推，不补偿的话用户每翻一页
     * 就被弹到一段完全不相干的对话上。先量高度，插完再把 scrollTop 加上长出来的那一截。
     */
    const loadOlderMessages = async () => {
       const conversationId = currentConversationId.value
       if (!historyHasMore.value || historyLoadingOlder.value || !conversationId) return
       historyLoadingOlder.value = true
       const list = messageList.value?.$el || messageList.value
       const heightBefore = list ? list.scrollHeight : 0
       try {
          const page = await getAiHistory({
             projectId: props.projectId,
             conversationId,
             limit: HISTORY_PAGE_SIZE,
             before: historyBefore.value
          })
          // 竞态防护：翻页途中切了会话，这一页就不是这条会话的了，插进去会串会话
          if (currentConversationId.value !== conversationId) return
          // 旧后端不认 limit，回的是整条会话的裸数组——那就是已经全在手上了，收起翻页
          if (Array.isArray(page)) {
             historyHasMore.value = false
             historyBefore.value = null
             return
          }
          const older = (page && page.messages) || []
          if (older.length) {
             bubbles.value.unshift(...historyBubbles(older))
             markAnsweredQuestions()
          }
          historyHasMore.value = !!(page && page.hasMore)
          historyBefore.value = (page && page.nextBefore) ?? historyBefore.value
          await nextTick()
          if (list) list.scrollTop += list.scrollHeight - heightBefore
       } catch (e) {
          console.error('[ChatInterface] load older history failed', e)
       } finally {
          historyLoadingOlder.value = false
       }
    }

    // 滚到顶就补上一页。判据用「离顶不到一屏」而不是 scrollTop===0：等撞到顶再拉，
    // 用户必然先看到一下空白。
    const handleHistoryScroll = (event) => {
       handleMessageScroll(event)
       if (!historyHasMore.value || historyLoadingOlder.value) return
       const list = messageList.value?.$el || messageList.value
       if (list && list.scrollTop < list.clientHeight) loadOlderMessages()
    }

    // 近期对话列表的状态点（数据字段由宿主 fetchChatHistory 映射）
    const recentDotClass = (h) => {
       if (!h) return ''
       if (h.runStatus === 'RUNNING') return 'dot-running'
       // AWAITING_INPUT（模型反问后等回答）与待审批同为「等用户」，共用黄点；
       // 文案上要分开（待回答 / 待审批），文案表在宿主 project-overview.convStatusLabel
       if (h.runStatus === 'PAUSED' || h.runStatus === 'AWAITING_APPROVAL'
           || h.runStatus === 'AWAITING_INPUT' || h.runStatus === 'INTERRUPTED') return 'dot-attention'
       if (h.runStatus === 'ERROR') return 'dot-error'
       if (h.unread) return 'dot-unread'
       return ''
    }

    const formatTime = (ts) => {
       if (!ts) return ''
       const d = new Date(ts)
       return `${d.getMonth()+1}/${d.getDate()} ${d.getHours()}:${d.getMinutes().toString().padStart(2,'0')}`
    }

    // Relative time format for recent history display
    const formatRelativeTime = (ts) => {
       if (!ts) return ''
       const now = new Date()
       const d = new Date(ts)
       const diffMs = now - d
       const diffMins = Math.floor(diffMs / (1000 * 60))
       const diffHours = Math.floor(diffMs / (1000 * 60 * 60))
       const diffDays = Math.floor(diffMs / (1000 * 60 * 60 * 24))

       if (diffMins < 1) return t('chat.justNow')
       if (diffMins < 60) return t('chat.minutesAgo', { n: diffMins })
       if (diffHours < 24) return t('chat.hoursAgo', { n: diffHours })
       if (diffDays < 7) return t('chat.daysAgo', { n: diffDays })
       return `${d.getMonth()+1}/${d.getDate()}`
    }

    // Clean title - strip XML tags like <thinking>, <process>, etc.
    const cleanTitle = (title) => {
       if (!title) return t('chat.newConversation')
       // Remove common XML tags
       let cleaned = String(title)
       let prev
       do {
         prev = cleaned
         cleaned = cleaned
           .replace(/<thinking>[\s\S]*?<\/thinking>/gi, '')
           .replace(/<process[^>]*>[\s\S]*?<\/process>/gi, '')
           .replace(/<step>[\s\S]*?<\/step>/gi, '')
           .replace(/<tool_code>[\s\S]*?<\/tool_code>/gi, '')
           .replace(/<tool_output>[\s\S]*?<\/tool_output>/gi, '')
           .replace(/<artifact[^>]*>[\s\S]*?<\/artifact>/gi, '')
           .replace(/<final>[\s\S]*?<\/final>/gi, '')
           // 反问块整体剥掉：不剥的话「以纯反问收尾」的那一轮会把问题正文
           // 当成会话标题（下面的兜底只摘标记、留内容）
           .replace(/<question[^>]*>[\s\S]*?<\/question>/gi, '')
           .replace(/<[^>]+>/g, '') // Remove any remaining tags
       } while (cleaned !== prev)
       cleaned = cleaned.replace(/[<>]/g, '').trim()
       return cleaned || t('chat.newConversation')
    }

    const handleRichInput = (e) => {
      chatSuggestions.inputChanged()
        inputPrompt.value = e.target.innerText

        // Sync inline tags with contextFiles ref
        // When user deletes a tag from the input, also remove it from contextFiles
        syncContextFilesWithInlineTags()

        // 用户自己改了字 → 退出「翻历史」态、撤掉待确认的 Esc、重算 `@` 引用（K15/K16）
        if (historyRecall.value.index >= 0 && inputPrompt.value !== historyRecall.value.text) {
          historyRecall.value = { index: -1, text: '' }
        }
        disarmEsc()
        detectMention()
    }

    const handleInputClick = (e) => {
      // Check if clicked the close button of a tag
      if (e.target.classList.contains('tag-close')) {
        const tag = e.target.closest('.context-tag-inline')
        if (tag) {
          const removedId = tag.getAttribute('data-file-id')
          tag.remove()
          if (removedId) {
            carriedFileIds.value = carriedFileIds.value.filter((x) => x !== String(removedId))
          }
          syncContextFilesWithInlineTags()
          // Update text model
          if (richInput.value) {
            inputPrompt.value = richInput.value.innerText
          }
        }
        return
      }
      // 点淡态标签本体 = 「是的，这份继续用」，回到常态（dev-board#793 K14 ③ 的「一键沿用」）。
      // 它本来就还在带着，这一下只是把「上一轮带过的」这层提示摘掉。
      const carriedTag = e.target.closest && e.target.closest('.context-tag-inline.is-carried')
      if (carriedTag) {
        confirmCarriedFile(carriedTag.getAttribute('data-file-id'))
      }
    }

    // --- Sync contextFiles with actual inline tags in the input ---
    const syncContextFilesWithInlineTags = () => {
      if (!richInput.value) return

      // Get all file IDs from inline tags currently in the input
      const inlineTagElements = richInput.value.querySelectorAll('[data-file-id]')
      const inlineTagIds = new Set()
      inlineTagElements.forEach(el => {
        const fileId = el.getAttribute('data-file-id')
        if (fileId) {
          inlineTagIds.add(fileId)
        }
      })

      // Remove any contextFiles that no longer have a corresponding inline tag
      contextFiles.value = contextFiles.value.filter(f => inlineTagIds.has(String(f.id)))
    }

    // --- Handle Paste (Images & Plain Text) ---
    const handlePaste = (e) => {
      // Always prevent default to stop rich text/HTML paste
      e.preventDefault()

      const clipboardData = e.clipboardData || (e.originalEvent && e.originalEvent.clipboardData)
      if (!clipboardData) return

      const items = clipboardData.items
      let hasProcessedImage = false

      // 1. Try to handle images from clipboard
      if (items && !props.assistantMode) {
        for (let i = 0; i < items.length; i++) {
          if (items[i].type.indexOf('image') !== -1) {
            const file = items[i].getAsFile()
            if (file) {
              hasProcessedImage = true
              // 张数/体积上限在**贴进来的那一刻**就说（dev-board#801 K21 ⑧，审查 E-7）。
              // 原来这两种情况都是静默的：贴 6 张图，第 5、6 张在后端悄悄变成 OCR 文本；
              // 贴一张 12MB 的扫描件，模型拿到的「正文」是一句 [System: 文件超过大小限制]，
              // 却包在「以下正文由 OCR 从图片转写而来」的前言里。
              const verdict = admitPastedImage({
                size: file.size,
                pastedImages: pastedImages.value,
                contextFiles: contextFiles.value,
                limits: contextLimits.value,
              })
              if (!verdict.ok) {
                if (typeof uni !== 'undefined') {
                  uni.showToast({
                    title: verdict.reason === 'imageBytes'
                      ? t('chat.imageTooLargeToast', { size: formatBytes(verdict.max) })
                      : t('chat.imageCountCapToast', { max: verdict.max }),
                    icon: 'none',
                    duration: 3000,
                  })
                }
                continue
              }
              // 同步先占位、再异步补 path：path 只用来画缩略图，真正要发出去的是 file 这份 blob。
              // 原来整条 push 都压在 FileReader.onload 里，粘完立刻回车时 onload 还没触发，
              // 这张图就整个丢了——以前丢的只是一张缩略图，现在丢的是要发给模型的附件。
              pastedImages.value.push({ file: file, path: '' })
              // 必须取回数组里那个响应式代理：直接改 push 进去的原对象不会触发视图更新
              const entry = pastedImages.value[pastedImages.value.length - 1]
              const reader = new FileReader()
              reader.onload = (evt) => {
                entry.path = evt.target.result
              }
              reader.readAsDataURL(file)
            }
          }
        }
      }

      // 2. Handle Text (Insert as Plain Text)
      // Only insert text if we didn't just process an image, OR if there is text content
      // (sometimes image paste has no meaning text).
      // But usually we want to allow pasting text AND images if mixed?
      // Safe bet: if there is text data, insert it.
      const text = clipboardData.getData('text/plain')
      if (text) {
        document.execCommand('insertText', false, text)
      } else if (props.assistantMode && Array.from(items || []).some(item => item.type.indexOf('image') !== -1)) {
        // 助理对话还收不了图片：说一声，不当作没发生
        uni.showToast({ title: t('assistants.noImages'), icon: 'none' })
      }
    }

    const { ask: keepAsk, finished: keepFinished, save: saveKeep, skip: skipKeep, undo: undoKeep } = useKeepAsk({
      conversationId: currentConversationId, projectId: () => props.projectId, streaming: isStreaming, hold: addWithoutMoving, input: richInput,
    })
    const viewKept = (saved) => { memoryToOpen.value = saved; emit('open-settings', { nav: 'memory' }) }
    // 事务所：发出第一句，输入框从中间移到底部；打开旧对话不移
    const firmRoot = props.pane ? getCurrentInstance() : null
    const firmComposerTop = () => [...(firmRoot.proxy?.$el?.querySelectorAll?.('.input-card') || [])].map(el => [el, el.getBoundingClientRect()]).find(([, box]) => box.height)
    watch(() => bubbles.value.length === 0 && !isStreaming.value, async (empty) => {
      if (!firmRoot || empty || props.conversationOpening || matchMedia('(prefers-reduced-motion: reduce)').matches) return
      const from = firmComposerTop()?.[1].top
      await nextTick()
      const [card, box] = firmComposerTop() || []
      if (from && card && Math.abs(from - box.top) > 1) {
        card.animate([{ transform: `translateY(${from - box.top}px)` }, { transform: 'none' }], { duration: 200, easing: 'ease-out' })
      }
    })
    // 语音输入：桌面版的事务所里才有，只走本机识别
    const dictationShown = !!props.pane && isDesktopHost()
    const dictation = useDictation({
      t,
      probe: probeLocalAsr,
      transcribe: dictateLocally,
      confirm: options => new Promise(resolve => uni.showModal({ ...options, success: res => resolve(!!res.confirm), fail: () => resolve(false) })),
      say: title => uni.showToast({ title, icon: 'none' }),
      // 正在换对话时哪条都不算
      conversation: () => (props.conversationOpening ? {} : currentConversationId.value),
      install: () => emit('open-settings', { nav: 'components' }),
      allowMic: () => (host.permissions ? host.permissions.openSettings('microphone') : emit('open-settings', { nav: 'permissions' })),
      insert: writeDictation,
    })
    // 光标还在框里就写在光标处，不在就接在最后，不把焦点抢过来；正用输入法选字时等选完
    let composing = false
    function writeDictation(text) {
      const box = richInput.value?.$el || richInput.value
      if (!box) return
      if (composing) { box.addEventListener('compositionend', () => setTimeout(() => writeDictation(text)), { once: true }); return }
      const caret = window.getSelection()
      if (box.contains(document.activeElement) && caret.rangeCount && box.contains(caret.getRangeAt(0).startContainer)) {
        const before = caret.getRangeAt(0).cloneRange()
        before.collapse(true)
        before.setStart(box, 0)
        document.execCommand('insertText', false, spaced(before.toString(), text))
        return
      }
      box.append(spaced(box.innerText, text))
      box.dispatchEvent(new Event('input', { bubbles: true }))
    }
    const chatRoot = getCurrentInstance()
    const noteComposing = (e) => { composing = e.type === 'compositionstart' }
    const onDictationKey = (e) => {
      if (!isDictationKey(e) || !props.visible || !richInput.value) return
      const at = document.activeElement
      if (!chatRoot.proxy.$el?.contains?.(at) && !(props.pane === 'main' && (!at || at === document.body))) return
      e.preventDefault()
      dictation.toggle()
    }
    const DICTATION_EVENTS = { keydown: onDictationKey, compositionstart: noteComposing, compositionend: noteComposing }
    if (dictationShown) onMounted(() => { for (const [name, run] of Object.entries(DICTATION_EVENTS)) document.addEventListener(name, run) })
    onBeforeUnmount(() => {
      for (const [name, run] of Object.entries(DICTATION_EVENTS)) document.removeEventListener(name, run)
      dictation.dispose()
    })
    let suggestAfterTurn = null
    // 一轮最多问一件事：要问「以后都这样」时，不再给下一句建议
    onTurnFinished((end) => (end?.keepAsk ? keepFinished() : suggestAfterTurn?.()))
    const chatSuggestions = useChatSuggestions({
      conversationId: currentConversationId, modelId: currentModelId,
      projectId: () => props.projectId, activeFileId: () => props.activeTab?.id,
      input: richInput, inputPrompt, streaming: isStreaming, readOnly: () => props.externalReadOnly,
      identity: decisionAssistIdentity, onFinished: (run) => { suggestAfterTurn = run },
      runId: () => tokenUsage.value && tokenUsage.value.runId,
    })
    const suggestionEnabled = chatSuggestions.enabled
    const visibleSuggestion = computed(() => chatSuggestions.show.value ? chatSuggestions.suggestion.value : null)
    // Q24 / Round-7 P1-2：平台通道的轮次结束后去官网账上取这一轮的实扣金额；结算期间保持安静留白，取不到确定值再回落「查看用量」
    const turnCost = ref(null)
    const showTurnUsage = computed(() => {
      if (!tokenUsage.value || !(tokenUsage.value.totalTokens > 0)) return false
      if (tokenUsage.value.platform && (isStreaming.value || (turnCost.value && turnCost.value.settling))) return false
      return true
    })
    let turnCostSeq = 0
    // 轮次结束后的「下一句建议」也记在这一轮上，等它跑完再去查，否则显示出来的数会比实扣少一笔
    watch(() => [isStreaming.value, tokenUsage.value && tokenUsage.value.runId, currentConversationId.value, chatSuggestions.loading.value],
      ([streaming, runId, conversationId, suggesting]) => {
      const seq = ++turnCostSeq
      if (streaming || !runId || !conversationId || !tokenUsage.value.platform) { turnCost.value = null; return }
      turnCost.value = { settling: true }
      // 重开这段对话时页脚还能再查这一轮（会话元数据里只有 token 合计）；这里会话 id 与 runId 都已确定，
      // 新对话的第一轮在流里拿到 runId 时会话 id 可能还没定
      rememberTurnRun(uniTurnRunStore, conversationId, runId)
      if (suggesting) return
      pollTurnCost(async () => {
        const res = await getTurnCost(conversationId, runId)
        const data = res && res.data
        return data && typeof data === 'object' && 'available' in data ? data : null
      }, { stillCurrent: () => seq === turnCostSeq, onLate: shown => { if (seq === turnCostSeq) turnCost.value = shown } }).then(shown => {
        if (seq === turnCostSeq) turnCost.value = shown
      })
    })

    // --- Handle Enter Key ---
    // 用户自己按的发送都走这里：从按下到有了回执、框里清掉，都算「正在送」
    const sendsUnderway = new Set()
    const sendDraft = (mode) => {
      const send = handleSubmit(mode).finally(() => sendsUnderway.delete(send))
      sendsUnderway.add(send)
      return send
    }
    const sendSettled = () => (sendsUnderway.size ? Promise.allSettled([...sendsUnderway]) : null)

    const handleEnterKey = (e) => {
      // 输入法组合中按下的 Enter 是「上屏候选词」，不是「发送」。
      // 中文/日文/韩文输入时浏览器照样派发 keydown（isComposing=true，部分浏览器 keyCode=229），
      // 不挡住的话这一下会把还没上屏的拼音直接当成消息发出去——中文用户天天撞。
      // 编辑器侧（zetaOfficeImeOverlay / editor-main）早就为同一类问题做了 composing 闩，
      // 聊天输入框一直漏着。
      if (e.isComposing || e.keyCode === 229) return
      if (!e.shiftKey) {
        // Plain Enter -> Send
        e.preventDefault()
        sendDraft(followUpMode.value)
      } else {
        // Shift+Enter -> New line (default behavior, do not prevent)
      }
    }

    // ================= `@` 引用选择器（dev-board#794 K15） =================
    // 输入框里敲 `@` 再接字符 → 弹项目文件浮层；选中后删掉 `@查询` 那一段、调 addFile
    // 插内联标签并同步 contextFiles。范围只到项目文件（记忆 / 参考来源另议）。
    const mentionOpen = ref(false)
    const mentionQuery = ref('')
    const mentionLoading = ref(false)
    const mentionPicker = ref(null)
    // `@查询` 在 DOM 里的位置。鼠标点选会把光标带走，所以必须提前记下来而不是选中时现取；
    // 浮层的行用 @mousedown.prevent 正是为了别让 contenteditable 先 blur。
    let mentionAnchor = null

    const projectFileIndexKey = ref('')
    const ensureProjectFileIndex = async (force = false) => {
      if (!props.projectId) return
      if (!force && projectFileIndexKey.value === String(props.projectId) && allProjectFiles.value.length) return
      mentionLoading.value = true
      try {
        await loadProjectFolders()
      } finally {
        mentionLoading.value = false
      }
    }

    // 项目文件与文件夹的扁平候选集（两处共用：`@` 浮层与上传对话框的「从项目选择」页签）
    const mentionCandidates = computed(() => {
      // 文件暂存区是产品内部实现，不该出现在「挑一份文件」的清单里（真机实测第一行就是它）
      const all = excludeSystemFolders(allProjectFiles.value)
      const byId = new Map(all.map((f) => [f.id, f]))
      return all
        .filter((f) => f && f.id != null && !f.isDeleted)
        .map((f) => ({
          id: f.id,
          name: f.name,
          fileType: f.fileType,
          wpsFileId: f.wpsFileId,
          parentId: f.parentId,
          isDir: !!(f.isFolder || f.isDir),
          dirLabel: dirLabelOf(f, byId),
        }))
        .sort((a, b) => String(a.name).localeCompare(String(b.name), 'zh'))
    })

    const closeMention = () => {
      mentionOpen.value = false
      mentionQuery.value = ''
      mentionAnchor = null
    }

    // 光标前那段 `@xxx`：必须落在同一个文本节点里，且 `@` 前面是行首或空白
    //（插完标签补的那个 &nbsp; 也算空白，所以「标签后面接着打 @」照样能触发）。
    // 内联标签里画出来的那个 `@` 在 contenteditable=false 的 span 里，光标进不去，不会误触发。
    let skillsLoadedForMention = false
    const detectMention = () => {
      if (!richInput.value || props.assistantMode) return closeMention()
      const sel = typeof window !== 'undefined' && window.getSelection ? window.getSelection() : null
      if (!sel || !sel.isCollapsed || sel.rangeCount === 0) return closeMention()
      const node = sel.anchorNode
      if (!node || node.nodeType !== 3 || !richInput.value.contains(node)) return closeMention()
      const before = String(node.textContent || '').slice(0, sel.anchorOffset)
      const m = before.match(/(^|\s)@([^\s@]{0,40})$/)
      if (!m) return closeMention()
      mentionAnchor = { node, start: before.length - m[2].length - 1, end: sel.anchorOffset }
      mentionQuery.value = m[2]
      if (!mentionOpen.value) {
        mentionOpen.value = true
        ensureProjectFileIndex()
        // 「@」写着「引用项目文件或 Skill」：Skill 清单之前只在打开 Skill 下拉时才拉，
        // 没开过下拉的 @ 只会说「没有匹配的项目文件」（patrol 1205-2010）。第一次 @ 时补拉一次。
        if (!skillsLoadedForMention) { skillsLoadedForMention = true; loadAvailableSkills() }
      }
    }

    const addFileWithLimit = (file) => {
      if (!file || file.id == null) return false
      return addFile(file)
    }

    // `@` 也能点名 Skill（一句话写 Skill：`@股东会签字页 生成本次股东会的全部签字页`）。
    // ASK 模式下 skill 不生效，就不列；选中 = 把它勾进本轮（与技能选择器同一个 selectedSkillIds）。
    const mentionSkills = computed(() => (skillDisabledByMode.value ? [] : availableSkills.value.map(s => ({
      id: s.id,
      name: skillDisplayName(s),
      description: (isEnglish() && s.descriptionEn) || s.description || '',
    }))))

    const chooseMentionSkill = (skill, anchor) => {
      if (!selectedSkillIds.value.includes(skill.id)) {
        selectedSkillIds.value = [...selectedSkillIds.value, skill.id]
      }
      // `@查询` 换成 `@名称 `，让输入里看得见点了谁；真正生效靠上面的 selectedSkillIds（chip 行可移除）。
      if (anchor && anchor.node && anchor.node.isConnected && richInput.value && richInput.value.contains(anchor.node)) {
        try {
          const len = String(anchor.node.textContent || '').length
          const range = document.createRange()
          range.setStart(anchor.node, Math.min(anchor.start, len))
          range.setEnd(anchor.node, Math.min(anchor.end, len))
          range.deleteContents()
          const text = document.createTextNode('@' + skill.name + '\u00a0')
          range.insertNode(text)
          richInput.value.focus()
          const sel = window.getSelection()
          const after = document.createRange()
          after.setStartAfter(text)
          after.collapse(true)
          sel.removeAllRanges()
          sel.addRange(after)
        } catch (err) {
          console.warn('[ChatInterface] mention skill insert failed', err)
        }
      }
      if (richInput.value) inputPrompt.value = richInput.value.innerText
    }

    const chooseMentionFile = (file) => {
      const anchor = mentionAnchor
      closeMention()
      if (!file) return
      if (file.kind === 'skill') return chooseMentionSkill(file, anchor)
      // 先把 `@查询` 那段删掉并把光标留在原处——addFile → insertContextTagToInput
      // 正是往当前 Range 插标签，位置天然对得上。
      if (anchor && anchor.node && anchor.node.isConnected && richInput.value && richInput.value.contains(anchor.node)) {
        try {
          const len = String(anchor.node.textContent || '').length
          const range = document.createRange()
          range.setStart(anchor.node, Math.min(anchor.start, len))
          range.setEnd(anchor.node, Math.min(anchor.end, len))
          range.deleteContents()
          richInput.value.focus()
          const sel = window.getSelection()
          sel.removeAllRanges()
          sel.addRange(range)
        } catch (err) {
          // 锚点失效（用户在浮层开着时改了结构）：退化成「标签追加到末尾」，
          // 不因为一次定位失败就把选中的文件整个丢掉
          console.warn('[ChatInterface] mention anchor removal failed', err)
        }
      }
      addFileWithLimit(file)
      if (richInput.value) inputPrompt.value = richInput.value.innerText
    }

    // ================= 输入框局部键位（dev-board#795 K16） =================
    // Esc 只挂在输入框上，**不进 config/commands**：那条硬规则说 Esc 一旦成为菜单
    // 加速键就会吞掉编辑器和所有输入框的 Esc（config/commands/ai.js:6）。
    const historyRecall = ref({ index: -1, text: '' })
    const escArmed = ref(false)
    let escArmTimer = null
    const disarmEsc = () => {
      escArmed.value = false
      if (escArmTimer) {
        clearTimeout(escArmTimer)
        escArmTimer = null
      }
    }

    const clearDraft = () => {
      if (richInput.value) richInput.value.innerHTML = ''
      inputPrompt.value = ''
      // 内联标签没了 → contextFiles 跟着空掉（附件本来就是草稿的一部分）。
      // 粘进来的图片刻意不动：它们各自有 × 可以摘，清草稿不该顺手销毁。
      syncContextFilesWithInlineTags()
      historyRecall.value = { index: -1, text: '' }
      closeMention()
      uni.showToast({ title: t('chat.escCleared'), icon: 'none' })
    }

    // 清空草稿是会丢东西的动作，所以要按两次：第一次只给提示并上闩，3 秒内再按才真清。
    const handleEscape = () => {
      if (mentionOpen.value) {
        closeMention()
        return
      }
      if (isStreaming.value && !props.conversationOpening) {
        disarmEsc()
        handleAbort()
        return
      }
      const draft = richInput.value ? richInput.value.innerText : ''
      if (!draft.trim() && contextFiles.value.length === 0) {
        disarmEsc()
        return
      }
      if (!escArmed.value) {
        escArmed.value = true
        uni.showToast({ title: t('chat.escClearArmed'), icon: 'none' })
        escArmTimer = setTimeout(() => {
          escArmed.value = false
          escArmTimer = null
        }, 3000)
        return
      }
      disarmEsc()
      clearDraft()
    }

    // 上箭头翻历史：只在输入框为空时起步，之后只要草稿还等于刚回填的那条就继续翻，
    // 用户一改字就退出（handleRichInput 里重置）——不能把人正在写的东西顶掉。
    const recallableUserMessages = () =>
      bubbles.value
        .filter((b) => b && b.role === 'USER')
        .map((b) => String(b.displayContent || b.content || ''))
        .filter((s) => s.trim())

    // D11：草稿跨一次 reLaunch。只在离开临时工作区时存；任何聊天框挂上时取一次（10 分钟内有效）。
    const draftStorage = {
      get: (k) => { try { return JSON.parse(sessionStorage.getItem(k) || 'null') } catch (e) { return null } },
      set: (k, v) => sessionStorage.setItem(k, JSON.stringify(v)),
      remove: (k) => sessionStorage.removeItem(k),
    }
    // Q33: also used after a refused send; a blank text clears it once a send is accepted.
    function keepUnsentDraftAcrossReload(text) {
      if (typeof sessionStorage === 'undefined' || props.assistantMode || props.pane === 'side') return
      stashChatDraft(draftStorage, text)
    }
    onBeforeUnmount(() => {
      if (!props.carryDraftOnLeave || typeof sessionStorage === 'undefined') return
      stashChatDraft(draftStorage, blockedWords() || (richInput.value ? richInput.value.innerText : ''))
    })
    onMounted(() => {
      if (typeof sessionStorage === 'undefined' || props.assistantMode || props.pane === 'side') return
      nextTick(() => {
        if (!richInput.value || (richInput.value.innerText || '').trim()) return
        const carried = takeChatDraft(draftStorage)
        if (carried) applyRecall(carried)
      })
    })
    const applyRecall = (text) => {
      if (!richInput.value) return
      richInput.value.textContent = text
      inputPrompt.value = text
      syncContextFilesWithInlineTags()
      try {
        const range = document.createRange()
        range.selectNodeContents(richInput.value)
        range.collapse(false)
        const sel = window.getSelection()
        sel.removeAllRanges()
        sel.addRange(range)
        richInput.value.focus()
      } catch (err) {
        console.warn('[ChatInterface] recall caret placement failed', err)
      }
    }

    const recallHistory = (direction) => {
      const list = recallableUserMessages()
      if (!list.length) return false
      const cur = historyRecall.value
      const draft = richInput.value ? richInput.value.innerText : ''
      const navigating = cur.index >= 0 && draft === cur.text
      if (!navigating) {
        if (direction !== 'older') return false
        if (draft.trim()) return false
        const text = list[list.length - 1]
        historyRecall.value = { index: list.length - 1, text }
        applyRecall(text)
        return true
      }
      const next = cur.index + (direction === 'older' ? -1 : 1)
      if (next < 0) return true // 已经到最上面，停住（别绕回最新那条）
      if (next > list.length - 1) {
        historyRecall.value = { index: -1, text: '' }
        applyRecall('')
        return true
      }
      historyRecall.value = { index: next, text: list[next] }
      applyRecall(list[next])
      return true
    }

    // 输入框上唯一的 keydown 入口：Enter 仍走 handleEnterKey（isComposing 闩在那里），
    // 这里只多接管 Esc / Cmd+Enter / 上下箭头 / 引用浮层的键盘导航。
    const handleInputKeydown = (e) => {
      if (e.isComposing || e.keyCode === 229) return
      const key = e.key
      if (key !== 'Escape') disarmEsc()
      if (key === 'Escape') {
        e.preventDefault()
        handleEscape()
        return
      }
      const pickerItem = mentionOpen.value && mentionPicker.value ? mentionPicker.value.activeItem() : null
      if (key === 'Enter') {
        // Cmd/Ctrl+Enter 是明确的「发出去」，排在引用浮层之前：浮层开着时按它，
        // 用户要的是发送而不是再选一个文件。
        if (e.metaKey || e.ctrlKey) {
          e.preventDefault()
          closeMention()
          sendDraft(followUpMode.value)
          return
        }
        if (pickerItem) {
          e.preventDefault()
          chooseMentionFile(pickerItem)
          return
        }
        handleEnterKey(e)
        return
      }
      if (key === 'Tab' && !mentionOpen.value) {
        chatSuggestions.tab(e, () => sendDraft(followUpMode.value), mentionOpen.value)
        return
      }
      if (key === 'Tab' && pickerItem) {
        e.preventDefault()
        chooseMentionFile(pickerItem)
        return
      }
      if (key === 'ArrowUp' || key === 'ArrowDown') {
        if (mentionOpen.value && mentionPicker.value) {
          e.preventDefault()
          mentionPicker.value.moveActive(key === 'ArrowDown' ? 1 : -1)
          return
        }
        if (recallHistory(key === 'ArrowUp' ? 'older' : 'newer')) e.preventDefault()
      }
    }

    // 下拉选项的键盘选择（K16 ⑤）：选项本身是 uni <view>，靠 tabindex + role=option
    // 进 Tab 序，Enter/空格等同点击。
    const onOptionKey = (e, handler) => {
      e.preventDefault()
      handler()
    }

    onBeforeUnmount(() => disarmEsc())

    // --- Truncate filename for display ---
    const truncateName = (name, maxLen = 15) => {
      if (!name) return ''
      return name.length > maxLen ? name.slice(0, maxLen) + '...' : name
    }

    // --- Escape HTML for safe rendering (fallback for plain text content) ---
    const escapeHtml = (text) => {
      if (!text) return ''
      return String(text)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/\"/g, '&quot;')
        .replace(/'/g, '&#039;')
        .replace(/\n/g, '<br/>')
    }

    // --- File Context Methods ---
    const addFile = (file) => {
      const verdict = admitFileToContext({
        file,
        contextFiles: contextFiles.value,
        pastedImages: pastedImages.value,
        limits: contextLimits.value,
      })
      if (!verdict.ok) {
        // duplicate 静默：同一份拖两遍是常见误操作，弹提示只是噪音
        return false
      }
      const fileData = normalizeContextItem(file)
      contextFiles.value.push(fileData)
      // 只有真挂了音视频才去问「它转写过没有」（dev-board#814 K34；视频见 #1024）
      if (isTranscribableMedia(fileData)) refreshTranscribedAudio()

      // Insert inline tag into rich input
      insertContextTagToInput(fileData)

      return true
    }

    // --- Insert inline tag into contenteditable ---
    const insertContextTagToInput = (file, carried = false, { append = false } = {}) => {
      if (!richInput.value) return

      // 裸 HTML 的 <img> 不经过 uni <image> 的路径换算：桌面端是 file:// 页面，/static/x 会落到磁盘根
      // （file:///static/x，裂图，dev-board#975）。写成 ./static/x，与 uni 在 router.base='./' 下换算的结果一致。
      const icon = file.isDir ? './static/folder-closed.png' : './static/document.png'
      const displayName = truncateName(file.name)
      // 文件名由项目成员自由命名（后端只挡路径分隔符），这段字符串会直接进 DOM，必须转义
      const safeDisplayName = escapeHtml(displayName)
      const projectBadge = file.projectName
        ? `<span class="ctx-project-badge">${escapeHtml(file.projectName)} /</span>`
        : ''
      // 淡态 = 上一轮带过的，仍然会继续带上（这才是 E-2 要的跨轮保留）；
      // title 里明说这件事，否则用户会以为淡态是「已失效」
      const carriedClass = carried ? ' is-carried' : ''
      const tagTitle = escapeHtml(carried ? t('chat.carriedAttachmentTitle', { name: file.name }) : file.name)

      const tagHtml = `
        <span class="context-tag-inline${carriedClass}" contenteditable="false" data-file-id="${file.id}" data-is-dir="${file.isDir ? 'true' : 'false'}" title="${tagTitle}">
          <img src="${icon}" class="tag-icon"/>
          <span class="tag-at">@</span>
          ${projectBadge}
          <span class="tag-name">${safeDisplayName}</span>
          <span class="tag-close">×</span>
        </span>&nbsp;`.replace(/\s+/g, ' ').trim()

      // Insert at cursor or append to end
      // append=true：强制挂到末尾。发送后补挂淡态标签走这条——此刻光标可能落在
      // 用户刚打的新字中间，插到那儿会把他的句子从中劈开。
      const sel = append ? null : window.getSelection()
      if (sel && sel.rangeCount > 0) {
        const range = sel.getRangeAt(0)
        if (richInput.value.contains(range.commonAncestorContainer)) {
          range.deleteContents()
          const fragment = range.createContextualFragment(tagHtml)
          range.insertNode(fragment)
          range.collapse(false)
        } else {
          richInput.value.insertAdjacentHTML('beforeend', tagHtml)
        }
      } else {
        richInput.value.insertAdjacentHTML('beforeend', tagHtml)
      }

      // Update text model
      inputPrompt.value = richInput.value.innerText
    }

    /**
     * 发送后重建输入框：文字清掉，本轮带走的附件标签留下并置成淡态（dev-board#793 K14 ③）。
     *
     * 为什么要整段重建而不是「只删文字节点」：输入框是 contenteditable，
     * 用户敲进去的内容形态五花八门（div/br/裸文本节点混排），逐节点删既啰嗦又容易删漏；
     * 而标签本身是我们自己生成的、可以按 contextFiles 原样重新插一遍。
     *
     * carriedFileIds 记住「哪些是上一轮带过的」，供 is-carried 淡态与
     * 「只有旧附件、没有新内容」的空发守卫用。
     */
    const restoreCarriedTags = async (sentFiles, { clearText }) => {
      const kept = contextFiles.value.filter((f) =>
        (sentFiles || []).some((sent) => String(sent.id) === String(f.id)))
      carriedFileIds.value = kept.map((f) => String(f.id))
      // 眼前这个输入框先清掉文字（用户刚按下回车，文字不能还杵在那儿）
      if (clearText && richInput.value) richInput.value.innerHTML = ''
      // **必须等重渲染落地再插标签**：模板里有两个 ref="richInput" 的 contenteditable
      // （空状态的欢迎输入框 v-if / 有对话时的底部输入框 v-else）。本会话第一条消息发出去之后
      // bubbles 由空变非空，两者整块互换成一个全新的空 div——同步写只会写进马上被销毁的那一个。
      // （这同时也是 shouldClearChatDraft 在首条消息上恒为 false 的原因：它的指纹含 editorHtml，
      //  而此刻元素已经换了、innerHTML 已经是空串。所以「把附件挂回去」不能挂在那个分支下面。）
      await nextTick()
      if (!richInput.value) return
      // 只补缺的、不重建：用户可能在这一小段时间里已经打了新的字，
      // 整段重写会把他刚打的东西抹掉。
      const present = new Map([...richInput.value.querySelectorAll('[data-file-id]')]
        .map((e) => [e.getAttribute('data-file-id'), e]))
      for (const f of kept) {
        const existing = present.get(String(f.id))
        // 已经在框里的（用户在途中又打了字、没触发清空那一支）只补淡态，
        // 不然 carriedFileIds 说它是上一轮的、界面上却还是常态，两边对不上
        if (existing) existing.classList.add('is-carried')
        else insertContextTagToInput(f, true, { append: true })
      }
      inputPrompt.value = richInput.value.innerText
    }

    /**
     * 把一份附件记录还原成输入框里的 @标签 + contextFiles（dev-board#793 K14 ④）。
     *
     * 用在「回退到这条消息」的回填上：只还原文字、附件不回来的话，用户改一个字重发，
     * 材料就悄悄少了——而他以为自己只是改了个措辞。
     * 「重新生成」不走这里（它不碰输入框，直接把 fileListFromBubble 的结果发出去）。
     *
     * @param fileList fileListFromBubble 的结果（{id, fileName, fileType, wpsFileId, isDir}）
     */
    const restoreAttachmentsToInput = (fileList) => {
      if (!Array.isArray(fileList) || !fileList.length) return
      carriedFileIds.value = []
      for (const f of fileList) {
        addFile({ id: f.id, name: f.fileName, fileType: f.fileType, wpsFileId: f.wpsFileId, isDir: f.isDir, projectId: f.projectId, projectName: f.projectName, readOnly: f.readOnly })
      }
      if (richInput.value) inputPrompt.value = richInput.value.innerText
    }

    /** 点淡态标签本体 = 确认沿用，回到常态（× 仍然是移除）。 */
    const confirmCarriedFile = (fileId) => {
      const id = String(fileId)
      carriedFileIds.value = carriedFileIds.value.filter((x) => x !== id)
      if (!richInput.value) return
      const el = richInput.value.querySelector(`[data-file-id="${CSS.escape(id)}"]`)
      if (el) el.classList.remove('is-carried')
    }

    const removeContextFile = (index) => {
      contextFiles.value.splice(index, 1)
    }

    // --- 音频附件（dev-board#814）---------------------------------------------------
    //
    // 模型读的是转写稿，不是音频。没有转写稿时后端只会回一句「先转写」，用户却已经把
    // 问题问出去、等着一个基于录音内容的回答。所以判定要提前到发送之前。
    //
    // 判据来自既有的会议记录（audioFileId 就是音频↔转写稿的关联），走既有的
    // GET /api/meetings/projects/{id}，不新增任何出站请求；只在真的挂了音频附件时才拉一次。
    const transcribedAudioIds = ref(new Set())
    const refreshTranscribedAudio = async () => {
      if (!props.projectId) return
      try {
        // 载荷是 { meetings, configured }（MeetingRecordingController.list），
        // 与 MeetingRecordingPanel.loadMeetings 读的是同一个字段
        const res = await getMeetingRecordings(props.projectId)
        transcribedAudioIds.value = transcribedAudioFileIds(res && res.meetings)
      } catch (e) {
        // 拉不到就按「都没转写」处理：多提示一次，好过让用户以为 AI 听过这段录音
        console.warn('[ChatInterface] 会议记录拉取失败，音频附件按未转写提示', e)
      }
    }
    const pendingAudioFiles = computed(
      () => audioNeedingTranscription(contextFiles.value, transcribedAudioIds.value))
    // 「转写」复用文件树右键那条动作（project-overview 的 onTranscribeAudio）：
    // 同一个 register-file 接口、同一个面板落点，不另起一套流程。
    const handleTranscribeAudio = (file) => emit('transcribe-audio', file)

    const removePastedImage = (index) => {
      pastedImages.value.splice(index, 1)
    }

    // --- Upload Dialog Methods ---
    const triggerFileSelect = async () => {
      // Load project folders for folder selector
      await loadProjectFolders()

      // Reset state
      uploadTab.value = 'local'
      projectPickQuery.value = ''
      uploadSelectedFiles.value = []
      selectedUploadParent.value = null
      isFolderUpload.value = false
      showFolderSelector.value = false
      tempSelectedParent.value = null

      // Show upload dialog
      showUploadDialog.value = true
    }

    const loadProjectFolders = async () => {
      if (!props.projectId) return
      try {
        const files = await getProjectFiles(props.projectId, null, true) // tree=true
        allProjectFiles.value = files || []
        projectFileIndexKey.value = String(props.projectId)
        console.log('[ChatInterface] Loaded project files for folder selector:', files?.length)
      } catch (e) {
        console.error('[ChatInterface] Failed to load project folders:', e)
        allProjectFiles.value = []
      }
    }

    // 「从项目选择」页签：与 `@` 浮层同一份候选集、同一个检索（utils/aiContextFiles.js）
    const projectPickMatches = computed(() => matchProjectFiles(mentionCandidates.value, projectPickQuery.value, 60))
    const isPicked = (file) => contextFiles.value.some((f) => String(f.id) === String(file.id))
    const onProjectPickInput = (e) => {
      projectPickQuery.value = (e.detail && e.detail.value) || ''
    }
    const pickProjectFile = (file) => {
      if (isPicked(file)) return
      if (addFileWithLimit(file)) {
        uni.showToast({ title: t('workbench.fileAdded', { name: file.name }), icon: 'none' })
      }
    }

    const selectFilesForUpload = () => {
      // #ifdef H5
      const picker = document.createElement('input')
      picker.type = 'file'
      picker.multiple = true
      picker.onchange = () => {
        isFolderUpload.value = false
        uploadSelectedFiles.value = Array.from(picker.files || []).map(fileObject => ({ name: fileObject.name, size: fileObject.size, relativePath: fileObject.name, fileObject }))
      }
      picker.click()
      return
      // #endif
      // H5/uni-app file selection
      uni.chooseFile({
        count: Number.MAX_SAFE_INTEGER,
        success: (res) => {
          isFolderUpload.value = false
          uploadSelectedFiles.value = res.tempFiles.map(file => ({
            name: file.name,
            path: file.path,
            size: file.size,
            relativePath: file.name,
            fileObject: file
          }))
        },
        fail: (err) => {
          console.error('选择文件失败:', err)
          uni.showToast({ title: t('chat.chooseFileFailed'), icon: 'none' })
        }
      })
    }

    // #ifdef H5
    const triggerFolderUploadInput = () => {
      const input = document.createElement('input')
      input.type = 'file'
      input.webkitdirectory = true
      input.directory = true
      input.multiple = true

      input.onchange = (e) => {
        const files = Array.from(e.target.files || [])
        if (files.length === 0) return

        isFolderUpload.value = true
        uploadSelectedFiles.value = files.map(f => ({
          name: f.name,
          size: f.size,
          fileObject: f,
          relativePath: f.webkitRelativePath || f.name
        }))
      }

      input.click()
    }
    // #endif

    const selectUploadParent = (parentId) => {
      tempSelectedParent.value = parentId
    }

    const confirmFolderSelection = () => {
      selectedUploadParent.value = tempSelectedParent.value
      showFolderSelector.value = false
    }

    // Open folder selector and reset expand state
    const openFolderSelector = () => {
      folderSelectorExpanded.value = {} // Reset expand state
      tempSelectedParent.value = selectedUploadParent.value
      showFolderSelector.value = true
    }

    // Toggle folder expand/collapse in selector
    const toggleFolderSelectorExpand = (folderId) => {
      const key = String(folderId)
      if (key === 'root') {
        // Root uses reverse logic: undefined/missing means expanded
        if (folderSelectorExpanded.value['root'] === false) {
          folderSelectorExpanded.value = { ...folderSelectorExpanded.value, root: undefined }
        } else {
          folderSelectorExpanded.value = { ...folderSelectorExpanded.value, root: false }
        }
      } else {
        // Non-root: undefined means collapsed, true means expanded
        const current = folderSelectorExpanded.value[key] === true
        folderSelectorExpanded.value = { ...folderSelectorExpanded.value, [key]: !current }
      }
    }

    // Get folder path for display
    const getFolderPath = (folderId) => {
      if (typeof folderId === 'number' || typeof folderId === 'string') {
        const folder = allProjectFiles.value.find(f => f.id === folderId)
        if (folder) {
          return buildFolderPath(folder)
        }
        return t('chat.unknownFolder')
      }
      if (folderId && folderId.name) {
        return buildFolderPath(folderId)
      }
      return t('chat.rootFolder')
    }

    // Build full folder path string
    const buildFolderPath = (folder) => {
      if (!folder) return ''
      const path = [folder.name]
      let current = folder
      while (current && current.parentId !== null) {
        const parent = allProjectFiles.value.find(f => f.id === current.parentId)
        if (parent) {
          path.unshift(parent.name)
          current = parent
        } else {
          break
        }
      }
      return path.join(' / ')
    }

    // Handle create folder in selector
    const handleSelectorCreateFolder = async () => {
      const folderName = await new Promise((resolve) => {
        uni.showModal({
          title: t('chat.newFolder'),
          editable: true,
          placeholderText: t('chat.folderNamePlaceholder'),
          success: (res) => {
            if (res.confirm && res.content) {
              resolve(res.content.trim())
            } else {
              resolve(null)
            }
          },
          fail: () => resolve(null)
        })
      })

      if (!folderName) return

      try {
        const projectId = typeof props.projectId === 'string' ? Number(props.projectId) : props.projectId
        const parentId = tempSelectedParent.value

        const { createFolder } = await import('@/services/api.js')
        const newFolder = await createFolder(projectId, parentId, folderName)

        if (newFolder && newFolder.id) {
          // Add to local list
          allProjectFiles.value = [...allProjectFiles.value, { ...newFolder, isFolder: true }]
          // Select the new folder
          tempSelectedParent.value = newFolder.id
          // Expand parent if collapsed
          if (parentId) {
            folderSelectorExpanded.value = { ...folderSelectorExpanded.value, [String(parentId)]: true }
          }
          uni.showToast({ title: t('chat.folderCreated'), icon: 'success' })
        }
      } catch (error) {
        console.error('[ChatInterface] Create folder failed:', error)
        uni.showToast({ title: errorText(error, t('chat.folderCreateFailed')), icon: 'none' })
      }
    }

    const cancelUpload = () => {
      showUploadDialog.value = false
      uploadSelectedFiles.value = []
      selectedUploadParent.value = null
      isFolderUpload.value = false
    }

    const getFileTypeFromName = (fileName) => {
      if (!fileName) return 'other'
      const ext = fileName.split('.').pop()?.toLowerCase()
      const typeMap = {
        doc: 'word', docx: 'word',
        xls: 'excel', xlsx: 'excel',
        pdf: 'pdf',
        txt: 'txt',
        ppt: 'ppt', pptx: 'ppt',
        // bmp 是补的：后端的 ocr-extensions 与 vision.extensions 都含 bmp，
        // 这里漏掉会让 .bmp 落成 'other'，与另外两处判图口径对不上
        jpg: 'image', jpeg: 'image', png: 'image', gif: 'image', webp: 'image', bmp: 'image',
        md: 'markdown'
      }
      return typeMap[ext] || 'other'
    }

    // Confirm upload and add to context (like drag-drop)
    const confirmUploadAndAddContext = async () => {
      if (uploadSelectedFiles.value.length === 0) {
        uni.showToast({ title: t('chat.pleaseSelectFiles'), icon: 'none' })
        return
      }

      const parentId = selectedUploadParent.value
      const filesToUpload = [...uploadSelectedFiles.value]

      // Close dialog
      showUploadDialog.value = false
      uploadSelectedFiles.value = []

      await uploadFilesAndAttach(filesToUpload, parentId)
    }

    /**
     * 上传一批文件到项目里，再把它们挂进本轮上下文。
     * 入参形状 { name, size, fileObject }——上传对话框与「本机文件拖进对话区」
     * （dev-board#779 K6 ③）共用这一条路，不另起一套。
     */
    const importBatch = ref(null)
    const importScanning = ref(false)
    let importController = null
    const importRemaining = computed(() => (importBatch.value?.directoryUncertain || importBatch.value?.scanIncomplete) ? 0 : (importBatch.value?.items.filter(item => item.state === 'pending' || item.state === 'failed').length || 0))
    const importSkipped = computed(() => importBatch.value?.items.reduce((sum, item) => sum + (item.skippedCount || 0), 0) || 0)
    const importFileCount = computed(() => importBatch.value?.items.reduce((sum, item) => sum + (item.importedFileCount || 0), 0) || 0)
    const importFailed = computed(() => importBatch.value?.items.filter(item => item.state === 'failed').length || 0)
    const cancelImport = () => importController?.abort()
    onBeforeUnmount(cancelImport)

    const runPendingImports = async () => {
      const batch = importBatch.value
      if (!batch || batch.running || batch.directoryUncertain || batch.scanIncomplete || importScanning.value) return
      importController = new AbortController()
      const signal = importController.signal
      isUploading.value = true
      const completedBefore = batch.completed
      const foldersBefore = batch.folders.size
      const active = (item) => !signal.aborted && importBatch.value === batch && item.state === 'working'
      const ensureActive = (item) => {
        if (!active(item)) throw Object.assign(new Error('importUncertain'), { uncertain: true })
      }
      const importFailure = (error) => {
        const status = Number(error?.status ?? error?.statusCode)
        if ((!status || status >= 500) && !isPreImportReadError(error)) error.uncertain = true
        if (!error.uncertain) batch.creatingFolder = null
        throw error
      }
      try {
        await runImportBatch(batch, async (item) => {
          let parentId = batch.parentId
          const parts = (item.relativePath || item.name).split('/').filter(Boolean)
          let path = ''
          for (const name of parts.slice(0, -1)) {
            ensureActive(item)
            path += '/' + name
            if (!batch.folders.has(path)) {
              batch.creatingFolder = path
              const folder = await createFolder(batch.projectId, parentId, name).catch(importFailure)
              ensureActive(item)
              batch.folders.set(path, folder.id)
              batch.creatingFolder = null
            }
            parentId = batch.folders.get(path)
          }
          ensureActive(item)
          let imported
          if (host.fs) {
            const result = await importDroppedFile(item.fileObject, host.fs, path => {
              ensureActive(item)
              return importLocalFile(batch.projectId, path, parentId).catch(importFailure)
            })
            ensureActive(item)
            item.importedFileCount = Number(result?.importedFileCount) || 0
            item.skippedCount = Number(result?.skippedCount) || 0
            imported = result?.data
            if (!imported?.id) throw new Error('importFailed')
            if (savedUnderAnotherName(item.fileObject?.name, imported.name)) {
              uni.showToast({ title: t('editor.copySavedPlain', { name: imported.name }), icon: 'none', duration: 4000 })
            }
          } else {
            // Reuse a created row on explicit retry; never create a duplicate after upload failure.
            if (!item.created) item.created = await createFile(batch.projectId, parentId, item.name, getFileTypeFromName(item.name), item.size, null).catch(importFailure)
            ensureActive(item)
            imported = item.created
            await uploadFileContent(imported.id, item.fileObject, item.size, signal)
          }
          ensureActive(item)
          addFile({ id: imported.id, name: imported.name, fileType: imported.fileType, wpsFileId: imported.wpsFileId, isDir: !!imported.isFolder })
        }, { signal })
      } finally {
        if (batch.uncertain && batch.creatingFolder) batch.directoryUncertain = true
        if (importBatch.value === batch) isUploading.value = false
        // 文件已进项目但资源管理器不知道（QA N13）：本轮落了文件/建了文件夹，或结果不确定，就请工作台重载文件树
        if (batch.completed > completedBefore || batch.folders.size > foldersBefore || batch.uncertain) {
          emit('files-imported', { projectId: batch.projectId })
        }
      }
    }

    const uploadFilesAndAttach = async (filesToUpload, parentId) => {
      if (!filesToUpload?.length || isUploading.value || importScanning.value) return
      if (!props.projectId) {
        uni.showToast({ title: t('chat.projectIdMissing'), icon: 'none' })
        return
      }
      captureDroppedFiles({ files: filesToUpload.map(file => file.fileObject).filter(Boolean) }, host.fs)
      importBatch.value = createImportBatch(filesToUpload, parentId, Number(props.projectId))
      await runPendingImports()
    }

    /**
     * 把本机文件（Finder / 资源管理器拖进对话区）导入项目并挂上下文（dev-board#779 K6 ③）。
     * 宿主 project-overview 的 handleAiDrop 在三种应用内格式都落空、dataTransfer 里
     * 确实有文件时调这里，走的就是上传对话框那一条路（uploadFilesAndAttach：桌面壳
     * import-local，纯浏览器 createFile + uploadFileContent），不另起一套。
     *
     * 落点固定项目根目录：工作台里没有「当前文件夹」这个概念（文件树的选中项跟着编辑器
     * 标签走，是一份文件不是一个目录），跟着它走会把拖进来的材料随机塞到某份文档旁边。
     * 根目录是上传对话框的默认值，也是用户一眼能找到的地方；toast 里点名落点。
     */
    const uploadLocalFilesAndAddContext = async (fileList, dataTransfer) => {
      if (isUploading.value || importScanning.value) return
      const entries = captureDropEntries(dataTransfer)
      // Desktop directory imports reuse the atomic backend path and attach the root.
      // Browser handles require enumeration; retain relative paths for destination folders.
      if (!host.fs && entries.some(entry => entry.isDirectory)) {
        importController = new AbortController()
        const signal = importController.signal
        importBatch.value = createImportBatch([], null, Number(props.projectId))
        const batch = importBatch.value
        batch.scanIncomplete = true
        importScanning.value = true
        try {
          for await (const file of walkDropEntries(entries, signal)) {
            if (signal.aborted || importBatch.value !== batch) break
            batch.items.push({ ...file, state: 'pending' })
          }
        } catch (_) { batch.cancelled = true; return }
        finally { importScanning.value = false }
        if (signal.aborted || importBatch.value !== batch) { batch.cancelled = true; return }
        batch.scanIncomplete = false
        await runPendingImports()
        return
      }
      const files = Array.from(fileList || []).filter(f => f && f.name)
        .map(f => ({ name: f.name, size: f.size, fileObject: f }))
      await uploadFilesAndAttach(files, null)
    }

    // Upload file content to storage（纯浏览器与粘贴图片用；URL 一律用数字主键）
    const uploadFileContent = async (fileId, fileObject, totalSize, signal) => {
      const url = `${getApiBaseUrl()}/api/files/${fileId}/upload`
      const headers = await getCloudWriteHeaders(url)
      return new Promise((resolve, reject) => {
        // #ifdef H5
        const xhr = new XMLHttpRequest()
        xhr.open('POST', url)
        for (const key in headers) {
          xhr.setRequestHeader(key, headers[key])
        }
        xhr.setRequestHeader('Content-Type', 'application/octet-stream')
        xhr.setRequestHeader('X-File-Offset', '0')
        xhr.setRequestHeader('X-File-Total-Size', String(totalSize))

        xhr.onload = () => {
          if (xhr.status >= 200 && xhr.status < 300) {
            resolve()
          } else if (xhr.status === 429) {
            // 服务器按用户限频：该项标为失败、可重试（建好的文件行会被复用）
            reject(Object.assign(new Error(t('common.tooManyRequests')), { status: 429 }))
          } else {
            reject(new Error(`HTTP ${xhr.status}`))
          }
        }
        xhr.timeout = 60000
        const stop = () => xhr.abort()
        xhr.onloadend = () => signal?.removeEventListener('abort', stop)
        xhr.onerror = () => reject(new Error('Network error'))
        xhr.ontimeout = () => reject(Object.assign(new Error('importUncertain'), { uncertain: true }))
        xhr.onabort = () => reject(Object.assign(new Error('importUncertain'), { uncertain: true }))
        if (signal?.aborted) { reject(Object.assign(new Error('importUncertain'), { uncertain: true })); return }
        signal?.addEventListener('abort', stop, { once: true })
        xhr.send(fileObject)
        // #endif

        // #ifndef H5
        resolve() // Non-H5 platforms skip direct upload
        // #endif
      })
    }

    // 剪贴板 MIME → 扩展名。后端判「这是不是可直送的图」先看文件名后缀
    // （ai.context.vision.extensions = jpg/jpeg/png/gif/bmp/webp），后看 fileType，
    // 所以后缀必须与真实字节一致；认不出的 MIME 按 png 落名，不凭空造后缀。
    const PASTED_IMAGE_EXT = {
      'image/png': 'png',
      'image/jpeg': 'jpg',
      'image/gif': 'gif',
      'image/bmp': 'bmp',
      'image/webp': 'webp'
    }

    // 把粘贴进来的图片落成真实项目文件，返回 { files, failed }。
    //
    // 在此之前，粘贴的图片只有一份 dataURL 用来画气泡缩略图，blob 从没上过服务器：
    // 既没进 contextItems，也就既没走视觉直送、也没走 OCR——模型其实什么都没收到。
    // 这里让它走「+」上传的同一条链路（createFile + 字节直传），汇进同一份 fileList，
    // 由后端按模型能力决定直送还是降级。
    const uploadPastedImages = async (images) => {
      const projectId = typeof props.projectId === 'string' ? Number(props.projectId) : props.projectId
      if (!projectId) return { files: [], failed: images.length }

      const d = new Date()
      const p2 = (n) => String(n).padStart(2, '0')
      const stamp = `${d.getFullYear()}${p2(d.getMonth() + 1)}${p2(d.getDate())}-${p2(d.getHours())}${p2(d.getMinutes())}${p2(d.getSeconds())}`

      const files = []
      let failed = 0
      for (let i = 0; i < images.length; i++) {
        const blob = images[i] && images[i].file
        if (!blob) { failed++; continue }
        const ext = PASTED_IMAGE_EXT[String(blob.type).toLowerCase()] || 'png'
        // 同一秒里贴多张会重名，带上序号
        const suffix = images.length > 1 ? `${stamp}-${i + 1}` : stamp
        const name = `${t('chat.pastedImageName', { stamp: suffix })}.${ext}`
        try {
          // 落在项目根目录：粘贴没有「选目标文件夹」这一步，不该替用户猜一个
          const created = await createFile(projectId, null, name, getFileTypeFromName(name), blob.size, null)
          if (!created || !created.id) throw new Error('createFile returned no id')
          // 字节没传上去就绝不并入附件：contextItems 里挂一个服务器上没有内容的 id，
          // 模型只会回「我看不到这张图」，而用户以为自己已经把图发过去了。
          await uploadFileContent(created.id, blob, blob.size)
          files.push({
            id: created.id,
            name: created.name,
            fileType: created.fileType,
            wpsFileId: created.wpsFileId,
            isDir: false
          })
        } catch (e) {
          console.warn('[ChatInterface] 粘贴图片上传失败:', e)
          failed++
        }
      }
      return { files, failed }
    }

    const attachCrossProjectFile = (contextItem) => {
      if (!contextItem) return
      addFile(contextItem)
      uni.showToast({ title: t('chat.crossProjectAttached', { name: contextItem.name }), icon: 'none' })
    }

    const sendQuickPrompt = async (promptText) => {
      const prompt = String(promptText || '').trim()
      if (!prompt) return
      const askedIn = currentConversationId.value
      inputPrompt.value = prompt
      if (richInput.value) richInput.value.textContent = prompt
      await nextTick()
      if (props.conversationOpening || currentConversationId.value !== askedIn) return
      sendingCanned = true
      return handleSubmit()
    }

    // 外部面板（如股东大会核查）注入预设 prompt：强制 AGENT 模式发送
    // （skill 注入依赖 prompt 文本内的触发词；ASK 模式会跳过注入）。
    // 返回本次会话 ID，供调用方把业务对象绑定到该会话。
    // options.tab / options.pane：宿主在点下那一刻记的标签与窗格，等对话打开期间换了文件也以它为准。
    let externalSending = false
    const sendExternalPrompt = async (prompt, options = {}) => {
      if (!prompt || props.conversationOpening) return null
      if (isStreaming.value || externalSending) {
        uni.showToast({ title: t('chat.busyToast'), icon: 'none' })
        return null
      }
      const tab = options.tab !== undefined ? options.tab : props.activeTab
      const openFileId = tab?.id ?? null
      let activeContext = null
      const selectionText = typeof options.selectionText === 'string' ? options.selectionText.trim() : ''
      const chipTab = tab && isContextEligibleTab(tab) ? { id: String(tab.id), name: tab.name || '' } : null
      const askedIn = currentConversationId.value
      externalSending = true
      try {
        if (chipTab && (selectionText || options.fileId != null)) {
          let activeDocFlushed = true
          if (typeof props.flushActiveDocument === 'function') {
            try {
              activeDocFlushed = await props.flushActiveDocument(chipTab.id, { timeoutMs: 1500 }) !== false
            } catch (e) {
              activeDocFlushed = false
            }
            // 存盘的工夫换了对话，或用户自己先发了一句：不发，留在输入框里
            if (!chatAlive) return null
            if (currentConversationId.value !== askedIn || isStreaming.value) {
              keepUnsent(prompt)
              uni.showToast({ title: t('chat.sendFailedDraftKept'), icon: 'none' })
              return null
            }
          }
          activeContext = {
            id: chipTab.id,
            name: chipTab.name,
            fileType: tab.fileType,
            wpsFileId: tab.wpsFileId,
            pane: options.pane !== undefined ? options.pane : props.activeTabPane,
            staleBody: !activeDocFlushed,
            ...(selectionText ? { selectionText } : {})
          }
        }
        const pending = sendMessage({
          prompt,
          projectId: props.projectId,
          modelId: currentModelId.value,
          mode: 'AGENT',
          fileId: openFileId,
          skillIds: currentSkillIds(),
          ...(activeContext ? { activeContext } : {})
        })
        const conversationId = currentConversationId.value
        const receipt = await pending
        if (!receipt || receipt.status !== 'accepted' || !receipt.messageId) return null
        scrollToBottom()
        return conversationId
      } finally {
        externalSending = false
      }
    }

    // ---- 菜单栏「AI」命令入口 ----
    // 一律薄转发到面板自己已有的方法，菜单和面板上的按钮走同一条代码路径。
    // 模式切换要过 availableModes：本地 Ollama 只支持 ASK，菜单不能绕过这条闸
    // 让用户选到一个「一发即报错」的模式。
    const menuSetMode = (id) => {
      const m = availableModes.value.find((x) => x.id === id)
      if (!m) {
        uni.showToast({ title: localModeNotice.value || t('chat.modeUnavailable'), icon: 'none' })
        return false
      }
      selectMode(m)
      return true
    }
    /**
     * 停止：先停掉正在生成的那一轮 AI，再取消所有在跑的后台任务。
     *
     * 菜单项的置灰判据 `aiRunning` 把流式生成也算作「在跑」（见下面的 menuState），
     * 所以这里必须真能停下 AI。此前只遍历 runningTasks，于是最常见的那一种情形
     * ——AI 正在生成、没有任何后台任务——菜单是亮的、点得下去，循环却零次，
     * 模型照样在跑、在改文档、在烧 token，而用户以为自己已经停了。
     *
     * 停 AI 走 handleAbort（输入区那个停止键用的同一条路，附带那句诚实的提示）。
     * @returns {Promise<number>} 实际停掉的条数：AI 轮次算 1，加上取消掉的后台任务数。
     */
    const menuStop = async () => {
      if (props.conversationOpening) return 0
      const stoppedAi = isStreaming.value
      if (stoppedAi) await handleAbort()
      const list = runningTasks.value.slice()
      for (const t of list) await handleCancelTask(t)
      return (stoppedAi ? 1 : 0) + list.length
    }
    /** 菜单读勾选/置灰用的状态快照。全是布尔或短枚举，不放计数器。 */
    const menuState = () => ({
      aiRunning: !props.conversationOpening && (!!isStreaming.value || runningTasks.value.length > 0),
      aiMode: currentModeId.value,
    })
    // 菜单栏的「停止当前任务」置灰与「模式」勾选跟着这些信号走；最后一问换了也报，欢迎页示例靠它知道那一问被回退了。
    // 不轮询：变了才广播一次，宿主收到后重推菜单状态。
    watch([isStreaming, currentModeId, runningTasks, () => props.conversationOpening, () => lastAsked(bubbles.value)?.id], () => emit('menu-state'))

    // ---- 计划审阅（dev-board#1022）----
    // 编辑器回传的审阅态，按 fileId 索引，传给 RootBubble → ArtifactCard 显示「修订中 · …」。
    const reviewStates = ref({})
    // 最近一次从哪张卡打开了该文件的审阅：fileId → 卡片 id。历史回放的卡每次刷新都换新 id，
    // 而后端 open 记录幂等返回旧 artifactId，编辑器回传的状态若照旧 id 走，卡片按 id 过滤就认不出
    // 自己（没有「修订中」chip、提交后不变已修订）。回写成打开它的那张卡的 id 即可。
    const reviewOpenerCard = ref({})
    const withOpenerArtifactId = (st) => {
      const opener = st && st.fileId != null ? reviewOpenerCard.value[st.fileId] : null
      return opener ? { ...st, artifactId: opener } : st
    }
    // 计划卡「打开修订」：先定位计划文件（saved 事件给的 fileId，没有就按气泡里的保存路径反查），
    // 再交给宿主在编辑器标签里开审阅态。定位不到就退回卡内 textarea（卡片传来的 fallback）。
    const handleArtifactOpenReview = async (art) => {
      if (!art) return
      let fileId = art.fileId
      let name = ''
      if (!fileId && art.savedPath) {
        try {
          const r = await resolveProjectFileByPath(props.projectId, art.savedPath)
          fileId = r && r.fileId
          name = (r && r.name) || ''
        } catch (e) {
          fileId = null
        }
        // 反查到了就写回产物：卡片的「修订中」状态按 fileId 索引，历史卡片也要对得上
        if (fileId) {
          for (const b of bubbles.value) {
            const hit = (b.artifacts || []).find(a => a.id === art.id)
            if (hit) { if (!hit.fileId) hit.fileId = fileId; break }
          }
        }
      }
      if (!fileId) {
        uni.showToast({ title: t('chat.reviewFileMissing'), icon: 'none' })
        if (typeof art.fallback === 'function') art.fallback()
        return
      }
      if (!name) name = String(art.savedPath || '').split('/').pop() || ''
      reviewOpenerCard.value = { ...reviewOpenerCard.value, [fileId]: art.id }
      emit('open-review-tab', {
        fileId,
        name,
        review: { conversationId: currentConversationId.value, artifactId: art.id, baselineText: art.content || '' }
      })
    }
    // 编辑器里「按修订版推进」：与计划卡「按此推进」同一出口（AGENT 模式发出）。
    // ack：编辑器等它回话才落库退出审阅态（先发后落库）——sendMessage 一经调用就 ack(true)，
    // 不等整轮流结束；没消息可发 ack(false)。ack 可能被调两次时以第一次为准（编辑器侧兜住）。
    const handleReviewSubmit = async ({ fileId, artifactId, message, displayText, ack } = {}) => {
      const reply = typeof ack === 'function' ? ack : () => {}
      if (!message || props.conversationOpening) { reply(false); return }
      if (fileId != null) {
        const prev = reviewStates.value[fileId] || {}
        reviewStates.value = {
          ...reviewStates.value,
          [fileId]: withOpenerArtifactId({ ...prev, fileId, artifactId: artifactId || prev.artifactId, status: 'submitted' })
        }
      }
      const pending = sendMessage({
        prompt: message,
        displayText,
        fileList: [],
        projectId: props.projectId,
        modelId: currentModelId.value,
        mode: 'AGENT',
        skillIds: currentSkillIds()
      })
      reply(true)
      scrollToBottom()
      await pending
    }
    const handleReviewState = (st) => {
      if (!st || st.fileId == null) return
      reviewStates.value = { ...reviewStates.value, [st.fileId]: withOpenerArtifactId(st) }
    }

    let restartResuming = false
    // Called by the workbench only after the original editor reports ready.
    const resumeAfterRestart = async (activeFileId = null, canResume = () => true) => {
      if (restartResuming || !currentConversationId.value) return false
      const conversationId = currentConversationId.value
      const projectId = Number(props.projectId)
      const accountGeneration = getCloudAccountGeneration()
      const stillCurrent = () => canResume() && currentConversationId.value === conversationId
        && Number(props.projectId) === projectId && getCloudAccountGeneration() === accountGeneration
        && (activeFileId == null || String(activeDocChip.value?.id ?? '') === String(activeFileId))
      if (!stillCurrent()) return false
      restartResuming = true
      try {
        const pending = await getPendingAgentRestarts()
        if (!stillCurrent()) return false
        const target = pending.find(item => item.conversationId === conversationId && Number(item.projectId) === projectId)
        if (!target || String(target.activeFileId ?? '') !== String(activeFileId ?? '')) return false
        const connected = await reattachSSE(conversationId)
        if (!connected || !stillCurrent()) return false
        const result = await resumeAgentRestart({ conversationId, projectId, activeFileId })
        if (result.reason === 'ai_blocked') {
          // 接不下去了：检查点已作废，说清楚后按处理完算，不留「可重试」的任务
          uni.showModal({ title: t(aiBlockedFeatureOn() ? 'fileTree.aiAccessBlock' : 'chat.restartAiBlockedOffTitle'), content: t(aiBlockedFeatureOn() ? 'chat.restartAiBlocked' : 'chat.restartAiBlockedOff'), showCancel: false, confirmText: t('chat.gotIt') })
          return true
        }
        return result.resumed === true
      } finally { restartResuming = false }
    }

    const focusComposer = () => {
      const tryFocus = (retriesLeft = 2) => {
        const el = richInput.value
        const node = el && (el.$el || el)
        if (!node || typeof node.focus !== 'function') return
        if (typeof node.closest === 'function' && node.closest('[inert]') && retriesLeft > 0) {
          setTimeout(() => tryFocus(retriesLeft - 1), 0)
          return
        }
        node.focus()
        try {
          if (typeof window !== 'undefined' && typeof document !== 'undefined' && window.getSelection) {
            const sel = window.getSelection()
            const range = document.createRange()
            range.selectNodeContents(node)
            range.collapse(false)
            sel.removeAllRanges()
            sel.addRange(range)
          }
        } catch (_) { /* jsdom / non-selection fallback */ }
      }
      nextTick(() => tryFocus(2))
    }

    // 助理对话不跟随案件对话里选的「只回答 / 先给计划」：那样它就设不了交办、也记不了事
    if (props.assistantMode) currentModeId.value = ALL_MODES[0].id
    // 助理页：把一句话填进输入框（交办示例、切走再回来的草稿），以及取回还没发的字
    const fillComposer = (text) => applyRecall(String(text || ''))
    // 只清空，不抢光标：用户可能正在文档里打字
    const clearComposer = () => {
      if (!richInput.value) return
      richInput.value.textContent = ''
      inputPrompt.value = ''
      syncContextFilesWithInlineTags()
    }
    const composerText = () => (richInput.value ? String(richInput.value.innerText || '').trim() : '')
    // 用户自己写的字：不含「@文件」标签
    const typedText = () => [...(richInput.value?.querySelectorAll('.context-tag-inline') || [])]
      .reduce((text, tag) => text.replace(String(tag.innerText || ''), ''), composerText()).trim()
    // 软件替用户发的话没发成：放回输入框，框里已有的字和附件标签都不动
    const keepUnsent = (text) => {
      const words = String(text || '').trim()
      const box = richInput.value
      if (!words || !box) return false // 只读对话没有输入框
      if (composerText().includes(words)) return true
      if (composerText()) box.append(document.createElement('br'))
      box.append(words)
      inputPrompt.value = box.innerText
      return true
    }
    // 点开场句：输入框空着才发，已经写了字就不动它，只把光标放回去
    const sendOpener = (text) => (composerText() ? focusComposer() : sendQuickPrompt(text))

    // 这一条里新加的附件；上一轮带过来的不算
    const draftFiles = () => contextFiles.value.filter((f) => !carriedFileIds.value.includes(String(f.id))).map((f) => ({ ...f }))

    // Expose methods for parent ref access
    expose({
      fillComposer, clearComposer, keepUnsent, composerText, typedText,
      addFile, loadMessages, loadConversationMetadata, sendExternalPrompt, resumeAfterRestart,
      attachCrossProjectFile, sendQuickPrompt, selectModel,
      startNewChat, menuSetMode, menuStop, menuState, handOff,
      // 某一问的下落（欢迎页示例据此给出下一步）
      lastAsked: () => lastAsked(bubbles.value),
      turnState: (id) => turnState(bubbles.value, id),
      uploadLocalFilesAndAddContext,
      handleReviewSubmit, handleReviewState,
      focusComposer,
      // 还没发出去的字：输入框里的，或停在同意卡那里的
      unsentText: () => blockedWords() || (richInput.value ? String(richInput.value.innerText || '').trim() : ''),
      sendSettled,
      draftFiles,
      addContextNotice: (notice, conversationId) => {
        if (!conversationId || conversationId === currentConversationId.value) addContextNotice(notice)
      },
      // 计划审阅提交前宿主要比对「开审阅的会话」与当前会话（expose 经 proxyRefs，读到的是值）
      currentConversationId,
    })

    return {
       continueAnswer,
      turnCost,
      showTurnUsage,
       ocrPrice, cardPrice, ocrRouteState, chooseOcrRoute, cancelOcrRoute,
       ocrConsentState, chooseOcrConsentChoice, dismissOcrConsent,
       bubbles,
       currentConversationId,
       reviewStates,
       handleArtifactOpenReview,
       isStreaming,
       componentGateItem,
       componentReadyContinue,
       continueComponentPending,
       componentGateResolved,
       resolveComponentGate,
       backgroundComponentGate,
       inputPrompt,
       richInput,
       dictationShown, dictationState: dictation.state, toggleDictation: dictation.toggle,
       decisionAssistEnabled, toggleDecisionAssist, isLocalOnlyProvider, decisionAssistAvailable, hideDecisionAssist, isOwnPlanAccount,
       chatSuggestions, suggestionEnabled, visibleSuggestion, keepAsk, saveKeep, skipKeep, undoKeep, viewKept,
       followUpMode,
       toggleFollowUpMode,
       pendingInbox,
       handleInboxEdit,
       handleInboxDelete,
       handleInboxMove,
       handleInboxSendNow,
       tokenUsage,
       messageList, messageContent, chatTurns,
       followLatest, handleMessageScroll, handleHistoryScroll, scrollToBottom, attentionNotice, jumpToAttention,
       historyHasMore, historyLoadingOlder, loadOlderMessages,
       activeTurnKey, handleTurnJump,
       receiptLabel, inboxStreamIds, inboxRunActive, composerPlaceholder, nowDoingBubble, handleInboxLocate, assignmentsLabel, assignmentActivityBanner,
       SPLIT_ICON: ICONS.splitCols, chatHeaderTitle, projectNameEl, projectNameOverflow, syncProjectNameOverflow,
       contextFiles,
       pendingAudioFiles,
       handleTranscribeAudio,
       pastedImages,
       carriedFileIds,
       carriedHintVisible,
       // 「重新生成」按用户气泡上的附件记录重建 fileList（dev-board#793 K14 ④）：
       // 同一个问题重问一次，带的材料要和当初一模一样，否则那不是「换一份回答」而是「换一个问题」
       fileListFromBubble,
       activeDocChip,
       dismissActiveDoc,
       activeSelectionChip,
       dismissActiveSelection,
       visionNotice,
       contextNoticeText,
       shownContextNotices,
       redactedCopyOf,
       isUploadingPasted,
       handleSubmit: sendDraft,
       handleAbort,
       handlePause,
       pausePending,
       runUndo,
       showRunUndo,
       handleUndoRun,
       handleRichInput,
       handleInputClick,
       handlePaste,
       handleEnterKey,
       // `@` 引用选择器与输入框键位（dev-board#794 K15 / #795 K16）
       mentionOpen,
       mentionQuery,
       mentionLoading,
       mentionCandidates,
       mentionSkills,
       mentionPicker,
       chooseMentionFile,
       handleInputKeydown,
       onOptionKey,
       startNewChat,
       conversationSelectedProvider,
       conversationSelectedProblem,
       pickConversationAiAccount,
       loadMessages,
       formatTime,
       formatRelativeTime,
       cleanTitle,
       recentDotClass,
       agentRunStatus,
       linkStatus,
       addFile,
       removeContextFile,
       removePastedImage,
       truncateName,
       escapeHtml,
       // Rollback
       showRollbackDialog,
       rollbackTargetContent,
       rollbackLocator,
       rollbackResend,
       openRegenerateDialog,
       retryAfterConsent,
       retryFailedTurn,
       branchFromMessage,
       openRollbackDialog,
       cancelRollback,
       confirmRollback,
       // Model
       currentModelId,
       currentModelName,
       selectModel,
       pendingModel,
       usePendingModel,
       switchToMainland,
       modelGroups,
       modelsState,
       refreshChangedAiState,
       modelPriceDisplay,
       networkRegionBasis,
       modelsRegionLimited,
       currentModelVision,
       currentModelEfforts,
       currentEffort,
       pickEffort,
       // 「⋯」菜单与第一屏常用任务（dev-board#2460）
       showMoreMenu,
       moreMenuModelOpen,
       moreBtn,
       closeMoreMenuByKey,
       contractReviewWorkflow,
       toggleMoreMenu,
       openModelPicker,
       setModeById,
       modelsUnavailable,
       signInForModels,
       homeTasks,
       sendOpener,
       applyHomeTask,
       reviewTask,
       reviewRunsVersion, reviewActionBusy, reviewBubbleView, reviewCardFor, adoptDecision, keepDecision,
       batchTask, closeBatchTask, startBatchTask, fileCheckFor, fileCheckText, copyToClipboard,
       copyDecisionsForClient, openReviewExport, runReviewExport, reviewExport,
       pickReviewFile,
       openReviewTask,
       closeReviewTask,
       startReviewTask,
       // Agent Mode
       currentModeId,
       selectMode,
       availableModes,
       localModeNotice,
       // Skill 选择与本轮生效清单
       ICONS,
       showSkillDropdown,
       availableSkills,
       selectedSkillIds,
       skillChips,
       skillDisabledByMode,
       skillDisplayName,
       toggleSkillDropdown,
       toggleSkillSelection,
       removeSelectedSkill,
       goToSkillManagement,
       builtinQuickWorkflows,
       applyBuiltinWorkflow,
       builtinWorkflowMenu,
       activeMenuWorkflow,
       openBuiltinWorkflowContextMenu,
       closeBuiltinWorkflowContextMenu,
       switchBuiltinWorkflowVersion,
       openBuiltinWorkflowEditor,
       // Artifact
       handleArtifactOpenTab: (art) => emit('artifact-open-tab', art),
       handleArtifactApprove: async (art) => {
          console.log('[ChatInterface] Artifact Approved:', art.id, art.revised ? `(revised x${art.changeCount})` : '')
          // 计划卡一键推进：普通批准发确认语；修订版把改动数与修订后全文一并回喂模型
          const prompt = art.revised
             ? t('chat.approvePromptRevised', { changeCount: art.changeCount, diffSummary: art.diffSummary, content: art.content })
             : (art.type === 'implementation_plan' ? t('chat.approvePromptImplPlan') : t('chat.approvePromptPlan'))
          // 契约 D 要解决的原始病灶就在这里：上面那段是模型需要的细节（尤其修订版全文），
          // 但它此前直接当成用户消息显示，于是用户在自己的气泡里读到一句自己没说过的机器口吻话。
          // 现在细节仍走 message，气泡里只显示 displayText 这句人话。
          const displayText = art.revised ? t('chat.approveDisplayRevised') : t('chat.proceedBtn')
          // 审批后使用 AGENT 模式执行计划
          await sendMessage({
             prompt,
             displayText,
             fileList: [],
             projectId: props.projectId,
             modelId: currentModelId.value,
             mode: 'AGENT', // 审批后使用 Agent 模式执行
             skillIds: currentSkillIds()
          })
          scrollToBottom()
       },
       // 反问选项被点：选项原文本来就短、就像用户自己打的，所以 message 直接用它，
       // **不传 displayText**（同值等于不传）。刻意不拼「我选择了 X」这类机器口吻长句——
       // 那正是契约 D 要消灭的东西。
       handleQuestionAnswer: async (option) => {
          // ask_user 的问题卡（dev-board#868）交上来的是结构化选择：拼成以 <ask_user_answer id=…>
          // 开头的消息让模型知道答的是哪一问（后端据此把末位提醒换成「按回答继续」），
          // 用户气泡里只显示所选的那几项（契约 D：displayText）
          if (option && typeof option === 'object' && option.kind === 'ask_user') {
             let targetQuestion = null
             for (let i = bubbles.value.length - 1; i >= 0; i--) {
                const q = bubbles.value[i].question
                if (q && q.kind === 'ask_user' && q.id === option.id) {
                   targetQuestion = q
                   break
                }
             }
             // Round-2 P0: standing-assignment confirmation card calls deterministic backend save directly
             // (ZERO LLM turn, $0.00 extra cost, <500 ms, double-click safe)
             const isAssignmentConfirm = option.confirmKind === 'assignment'
                || (targetQuestion && targetQuestion.confirmKind === 'assignment')
             if (isAssignmentConfirm) {
                if (targetQuestion && (targetQuestion.answered || targetQuestion.submitting)) return
                const picked = (Array.isArray(option.selected) && option.selected[0]) || ''
                const isConfirm = (targetQuestion && Array.isArray(targetQuestion.options) && picked === targetQuestion.options[0])
                   || /^(?:确认|確認|Confirm)$/i.test(picked)
                const decision = isConfirm ? 'CONFIRM' : 'CANCEL'
                if (targetQuestion) {
                   targetQuestion.answered = true
                   targetQuestion.submitting = true
                   targetQuestion.answer = { selected: option.selected || [], other: '' }
                }
                try {
                   const res = await confirmAssignmentCard({
                      conversationId: currentConversationId.value,
                      projectId: props.projectId,
                      questionId: option.id,
                      decision,
                      modelId: currentModelId.value || undefined
                   })
                   if (res && res.status === 'ALREADY_HANDLED') {
                      if (targetQuestion) {
                         targetQuestion.answered = true
                         targetQuestion.answer = null
                      }
                      uni.$emit('awd:assignments-changed', { projectId: props.projectId })
                      emit('refresh-history')
                      return
                   }
                   if (res && res.reply) {
                      bubbles.value.push({
                         id: 'assign-confirm-' + Date.now(),
                         role: 'ASSISTANT',
                         content: res.reply,
                         isStreaming: false,
                         isAssignmentReply: true,
                         processes: [],
                         artifacts: [],
                         timestamp: Date.now()
                      })
                      scrollToBottom()
                   }
                   if (res && res.status === 'CONFIRMED') {
                      uni.$emit('awd:assignments-changed', { projectId: props.projectId })
                   }
                   emit('refresh-history')
                } catch (err) {
                   if (targetQuestion) {
                      targetQuestion.answered = false
                      targetQuestion.answer = null
                   }
                   uni.showToast({ title: errorText(err, t('assignments.actionFailed')), icon: 'none' })
                } finally {
                   if (targetQuestion) targetQuestion.submitting = false
                }
                return
             }
             const formatted = formatAskUserAnswer(option, { english: isEnglish() })
             if (!formatted) return
             // 先把选择记到卡上：发出去的那一刻卡就变只读，高亮要立刻对得上
             if (targetQuestion) {
                targetQuestion.answer = { selected: option.selected || [], other: option.other || '' }
             }
             const shouldOpenAiSettings = isSwitchAccountChoice(option, targetQuestion, t)
             await sendMessage({
                prompt: formatted.prompt,
                displayText: formatted.displayText,
                activeContext: activeDocChip.value ? {
                  ...activeDocChip.value,
                  fileType: props.activeTab.fileType,
                  wpsFileId: props.activeTab.wpsFileId,
                  pane: props.activeTabPane,
                  staleBody: true
                } : null,
                fileList: [],
                projectId: props.projectId,
                modelId: currentModelId.value,
                mode: continuationMode(),
                skillIds: currentSkillIds()
             })
             scrollToBottom()
             // INTERFACE.md §7.3: option #2 ("Switch account") opens Settings › AI without calling PUT active.
             if (shouldOpenAiSettings) {
                openAiAccountSettings('')
             }
             return
          }
          const text = typeof option === 'string' ? option.trim() : ''
          if (!text) return
          await sendMessage({
             prompt: text,
             fileList: [],
             projectId: props.projectId,
             modelId: currentModelId.value,
             mode: continuationMode(),
             skillIds: currentSkillIds()
          })
          scrollToBottom()
       },
       // Upload Dialog
       showUploadDialog,
       uploadTab,
       projectPickQuery,
       projectPickMatches,
       isPicked,
       onProjectPickInput,
       pickProjectFile,
       uploadSelectedFiles,
       selectedUploadParent,
       selectedUploadParentName,
       isFolderUpload,
       showFolderSelector,
       tempSelectedParent,
       folderTree,
       isUploading,
       importSkipped, importFileCount, contextProgress, saveWaiting, importBatch, importScanning, importRemaining, importFailed, cancelImport, runPendingImports,
       triggerFileSelect,
       selectFilesForUpload,
       triggerFolderUploadInput,
       selectUploadParent,
       confirmFolderSelection,
       cancelUpload,
       confirmUploadAndAddContext,
       // New Methods exposed to template
       folderSelectorExpanded,
       openFolderSelector,
       toggleFolderSelectorExpand,
       getFolderPath,
       handleSelectorCreateFolder,
       // Background Task Indicator
       backgroundTasks,
       dismissBackgroundTask,
       lastHeartbeat,
       // PPT Config
       showPptConfigDialog,
       pptExportEditable,
       pptConfigData,
       cancelPptConfig,
       confirmPptGeneration,
       retryMissingPages,
       officialImageRetryDialog,
       officialImageRetryCancelBtn,
       confirmOfficialImageRetry,
       switchAccountFromOfficialImageRetry,
       cancelOfficialImageRetry,
       imageConsentDialog,
       acceptImageConsent,
       declineImageConsent,
       pptRetryMemo,
       // File Changes Status
       fileChanges,
       // 步数超限 / 进程中断的一键继续
       agentPaused,
       continueHint,
       handleContinue,
       // 长任务可控：后台任务停止
       runningTasks,
       taskTypeName,
       stoppingTasks,
       handleCancelTask,
       modifiedFiles,
       filesForBubble,
       legacyFileChanges,
       showLegacyFilesPopup,
       fileChangeLabel,
       createdFiles,
       showModifiedPopup,
       showNewPopup,
       toggleModifiedPopup,
       toggleNewPopup,
       handleOpenFile, canDragCreatedFile, draggingCreatedFile, handleCreatedFileDragStart, handleCreatedFileDragEnd
    }
  }
}
</script>

<style scoped>
.chat-interface {
  display: flex;
  flex-direction: column;
  height: 100%;
  width: 100%;
  max-width: 100%;
  background: var(--awd-surface);
  position: relative;
  overflow: hidden; /* Prevent children from overflowing */
  container: chat-panel / inline-size;
  box-sizing: border-box;
}

.chat-header {
  border-bottom: 1px solid var(--awd-border-subtle);
  display: flex;
  flex-direction: column;
  padding: 5px 12px 4px;
  gap: 3px;
  background: var(--awd-surface-2);
  flex-shrink: 0;
}

.chat-header-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  min-height: 24px;
}

.header-window-actions {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: 2px;
  position: relative;
}

.chat-header-tools-row {
  display: flex;
  align-items: center;
  min-height: 24px;
}

.header-left {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex: 1;
  min-width: 0;
  margin-inline-end: 6px;
}

.header-left .project-name-display {
  display: block;
  flex: 0 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--awd-font-size-body);
  font-weight: 600;
  color: var(--awd-text);
}

.header-actions {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: 8px;
  position: relative;
}

.assign-activity-strip {
  display: flex;
  flex-direction: column;
  gap: 2px;
  width: 100%;
  margin: 0;
  padding: 6px 12px;
  box-sizing: border-box;
  border: 0;
  border-bottom: 1px solid var(--awd-border-subtle);
  background: var(--awd-accent-wash);
  color: var(--awd-accent-text);
  font: inherit;
  font-size: var(--awd-panel-fs);
  line-height: 1.4;
  text-align: start;
  cursor: pointer;
  flex-shrink: 0;
  transition: background-color 0.15s ease;
}
.assign-activity-strip::after { border: 0; }
.assign-activity-strip:hover { background: var(--awd-accent-soft); }
.assign-activity-strip:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: -2px; }
.assign-activity-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-width: 0;
}
.assign-activity-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--awd-accent);
  flex-shrink: 0;
}
.assign-activity-dot.is-running {
  animation: conv-dot-pulse 1.2s ease-in-out infinite;
}
.assign-activity-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}
.assign-activity-sub {
  display: block;
  width: 100%;
  padding-inline-start: 15px;
  box-sizing: border-box;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
}
.assign-activity-elapsed {
  flex-shrink: 0;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  font-variant-numeric: tabular-nums;
}
.chat-assign-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin: 0;
  font-family: inherit;
  line-height: 1.5;
}
.chat-assign-btn::after { border: 0; }
.chat-assign-btn.is-active-work {
  color: var(--awd-accent-text);
  border-color: var(--awd-accent);
  background: var(--awd-accent-wash);
}
.memory-header-btn {
  align-self: center;
  display: inline-flex;
  align-items: center;
  white-space: nowrap;
  padding: 2px 8px;
  min-height: 24px;
  box-sizing: border-box;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-sm);
  background: var(--awd-surface);
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease, color 0.15s ease;
}
.memory-header-btn:hover { background: var(--awd-accent-wash); border-color: var(--awd-accent); color: var(--awd-accent-text); }
.memory-header-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent); outline-offset: 1px; }

/* Wrapper for icon buttons that have dropdowns - prevents layout shift */
.icon-btn-wrapper {
  position: relative;
  display: flex;
  align-items: center;
}

.icon-btn {
  cursor: pointer;
  padding: 6px;
  border-radius: var(--awd-radius-md);
  color: var(--awd-text-2);
  display: flex;
  align-items: center;
  justify-content: center;
  position: relative;
  transition: background 0.15s ease;
}
.icon-btn .btn-icon {
  width: 15px;
  height: 15px;
  display: block;
  object-fit: contain;
}
.icon-btn .btn-icon.hover {
  display: none;
}
.icon-btn:hover {
  background: var(--awd-surface);
}
.icon-btn:hover .btn-icon.default {
  display: none;
}
.icon-btn:hover .btn-icon.hover {
  display: block;
}
/* Prevent layout shift when active */
.icon-btn.active {
  background: var(--awd-accent-soft);
  border-radius: var(--awd-radius-md);
}
.icon-btn.active .btn-icon.default {
  display: none;
}
.icon-btn.active .btn-icon.hover {
  display: block;
}
.icon-btn.mini {
  padding: 4px;
}
.icon-btn.mini .btn-icon {
  width: 14px;
  height: 14px;
}
/* 顶栏与输入栏内联 SVG 按钮：描边风格与发送键一致，hover 走 currentColor 变绿 */
.icon-btn .btn-svg,
.icon-btn .plus-svg {
  width: 15px;
  height: 15px;
  display: block;
  color: var(--awd-text-2);
  transition: color 0.15s ease;
}
.icon-btn.mini .btn-svg,
.icon-btn.mini .plus-svg {
  width: 14px;
  height: 14px;
}
.icon-btn:hover .btn-svg,
.icon-btn:hover .plus-svg {
  color: var(--awd-accent-text);
}
/* File add button with border */
.icon-btn.file-add-btn {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 3px;
}
.icon-btn.file-add-btn:hover {
  border-color: var(--awd-accent);
}

.message-area {
  position: relative; /* 钢琴键展开层的包含块，见 ChatTurnRail.vue 的定位契约 */
  display: flex;
  flex: 1;
  min-height: 0;
}

.message-list {
  flex: 1;
  min-height: 0;
  overflow-anchor: none;
  scrollbar-gutter: stable both-edges;
  overflow-y: auto;
  overflow-x: hidden; /* Prevent horizontal overflow */
  padding: 12px 12px 4px;
  min-width: 0; /* Allow flex shrinking */
  width: 100%;
  box-sizing: border-box;
}

/* 换对话：上一条的内容先隐去、也点不到。晚 200 毫秒才动，换得快时什么都不闪 */
.message-area { transition: opacity var(--awd-motion-fast); }
.is-opening .message-area { opacity: 0; pointer-events: none; transition-delay: 200ms; }
.empty-top-section > :deep(*), .empty-bottom-section { transition: opacity var(--awd-motion-fast); }
.is-opening .empty-top-section > :deep(*), .is-opening .empty-bottom-section { opacity: 0; pointer-events: none; transition-delay: 200ms; }
.conversation-opening { position: absolute; inset-inline: 0; top: 40%; z-index: 1; pointer-events: none; animation: conversation-opening var(--awd-motion-fast) 200ms both; }
/* 上一条对话的暂停、后台任务、排队的话、用量：一起隐去，占着位置，输入框不跳 */
.is-opening :is(.continue-bar, .link-bar, .task-control-bar, .status-bar-row, .previous-chat) { opacity: 0; pointer-events: none; transition: opacity var(--awd-motion-fast) 200ms; }
.opening-hint { flex: 1; min-width: 0; margin-block: -8px; font-size: var(--awd-panel-fs-meta); line-height: 1.3; color: var(--awd-text-3); text-align: end; animation: conversation-opening var(--awd-motion-fast) 200ms both; }
.is-empty .conversation-opening { top: 28%; } /* 空对话的输入框在正中，转圈放在原来那句问话的位置 */
@keyframes conversation-opening { from { opacity: 0; } }

.message-list-content {
  padding-bottom: 0; /* 底部留白改由下方常驻的定位条留白带提供（dev-board#870，Round-4 Bug #2 去掉叠底空隙） */
  max-width: 100%; /* Use full available width */
  width: 100%;
  box-sizing: border-box;
  min-width: 0; /* Allow flex shrinking */
  overflow: hidden; /* Prevent children from overflowing */
}

.conversation-turn { margin-bottom: 18px; }
.conversation-turn:last-child { margin-bottom: 0; }
.conversation-turn .message-row:last-child { margin-bottom: 0; }
.return-to-latest button::after { border: 0; }
.return-to-latest {
  flex-shrink: 0;
  height: 32px;
  padding: 0 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  min-width: 0;
  box-sizing: border-box;
}
.return-to-latest .locator-row {
  display: flex;
  gap: 8px;
  align-items: center;
  justify-content: center;
  min-width: 0;
  max-width: 100%;
}
.return-to-latest button {
  margin: 0;
  min-width: 0;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 5px 14px;
  color: var(--awd-accent-text);
  background: var(--awd-surface);
  box-shadow: var(--awd-shadow-sm);
  font-size: var(--awd-panel-fs);
  line-height: 1.6;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  cursor: pointer;
}
/* 窄窗格（320px）两颗同时出现时让待处理那颗省略，「回到最新」保持完整 */
.return-to-latest button.back-to-latest { flex-shrink: 0; }
.return-to-latest button.attention-locator {
  border-color: var(--awd-warning);
  color: var(--awd-warning-text);
  background: var(--awd-warning-soft);
}
.message-row {
  margin-bottom: 14px;
  display: flex;
  flex-direction: column;
  width: 100%;
  max-width: 100%;
  box-sizing: border-box;
  /* overflow: hidden; Prevent children from overflowing */
}

.message-row.user {
  align-items: flex-end;
}

.user-bubble {
  background: var(--awd-accent-soft); /* 品牌色 Lightest */
  padding: 8px 12px;
  border-radius: var(--awd-radius-md) var(--awd-radius-md) 0 var(--awd-radius-md);
  max-width: 80%;
  color: var(--awd-text); /* Gray-Dark for text */
  font-size: var(--awd-font-size-body);
  line-height: 1.5;
  box-shadow: none;
  border: 1px solid var(--awd-border);
  word-wrap: break-word;
  overflow-wrap: break-word;
  box-sizing: border-box;
  user-select: text;
  -webkit-user-select: text;
  position: relative;
}

.assistant-root-wrapper {
  width: 100%;
  max-width: 100%; /* Use full available width */
  min-width: 0; /* Critical: Allow flex shrinking */
  box-sizing: border-box;
  overflow: hidden; /* Prevent children from overflowing */
  user-select: text; /* Allow text selection for copying */
  -webkit-user-select: text;
}

.bubble-timestamp {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  /* margin-top: 4px; */
}
.bubble-footer .bubble-timestamp { text-align: end; white-space: nowrap; }

/* 送达状态（dev-board#779 K7②）：模型还没读到的插话先淡一档，让它和已经被读过的
   消息一眼分得开；一行小字说明它在等什么。浅色外壳不变，只降不透明度。 */
.user-bubble.is-unread {
  opacity: 0.62;
  border-style: dashed;
}
.bubble-receipt {
  margin-right: 8px;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  white-space: nowrap;
}
.bubble-receipt.is-pending { color: var(--awd-text-2); }

/* 从待处理区「在对话中查看」跳过来时闪一下（K7③）。跳转目标是 .message-row，
   由本组件渲染，所以样式必须写在这里——RootBubble 那套 chat-attention-flash
   的 scoped 选择器匹配不到这一层。 */
.message-row.chat-inbox-flash .user-bubble {
  animation: chat-inbox-flash 1.6s ease-out;
}
@keyframes chat-inbox-flash {
  0%, 60% { box-shadow: 0 0 0 2px var(--awd-accent); }
  100% { box-shadow: none; }
}
@media (prefers-reduced-motion: reduce) {
  .message-row.chat-inbox-flash .user-bubble { animation: none; box-shadow: 0 0 0 2px var(--awd-accent); }
}

/* Empty State & Input Styles */
.empty-flow-container {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: stretch;
  padding: 0 16px 12px;
  overflow-y: auto;
  min-width: 0;
  box-sizing: border-box;
}

/* 第一屏（dev-board#2460 方案 B）：上面一句话 + 常用任务，输入框贴底，和对话中的位置一致 */
.empty-top-section {
  margin-top: 16px;
  flex-shrink: 0;
  text-align: start;
}

.empty-middle-section {
  width: 100%;
  flex-shrink: 0;
  margin-top: auto;
  padding-top: 16px;
  box-sizing: border-box;
}

.empty-bottom-section {
  width: 100%;
  flex-shrink: 0;
  margin-top: 24px;
  box-sizing: border-box;
}

.welcome-text {
  font-family: var(--awd-font-sans); /* D16：对话问候是界面文字，不是品牌大标题 */
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
  font-weight: 500;
  color: var(--awd-text);
  display: block;
}

.home-tasks { display: flex; flex-direction: column; margin-top: 12px; }
.home-task {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  min-height: 40px;
  margin: 0;
  padding: 8px 6px;
  font: inherit;
  text-align: start;
  color: var(--awd-text);
  background: transparent;
  border: 0;
  border-bottom: 1px solid var(--awd-border-subtle);
  border-radius: 0;
  cursor: pointer;
  transition: background var(--awd-motion-fast, 0.12s) ease;
}
.home-task::after { border: 0; }
.home-task:hover { background: var(--awd-accent-wash); }
.home-task:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: -2px; border-radius: var(--awd-radius-sm); }
.home-task-name { flex: 0 1 auto; min-width: 0; font-size: var(--awd-font-size-body); overflow-wrap: anywhere; }
.home-task-desc { flex: 0 1 auto; min-width: 0; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2); text-align: end; overflow-wrap: anywhere; }
/* 窄栏：说明换到任务名下面，不挤成一列竖字 */
@container chat-panel (max-width: 380px) {
  .home-task { flex-direction: column; align-items: flex-start; gap: 2px; }
  .home-task-desc { text-align: start; }
}

.assistant-mode-note { display: block; margin-bottom: 8px; }

.chat-more-anchor { display: flex; align-items: center; } /* 菜单按 .header-actions 右缘对齐，窄栏里不会伸出面板左边 */
.chat-more-btn { margin: 0; padding: 6px; border: 0; background: transparent; line-height: 1; font: inherit; }
.chat-assign-btn { position: relative; margin: 0; line-height: 1.5; font-family: inherit; }
.chat-assign-btn::after { border: 0; }
.chat-assign-btn .conv-dot.header-dot { top: -2px; right: auto; inset-inline-end: -4px; }
/* 窄栏（拍摄第一轮）：交办成了文字标签，头部控件收紧间距与内边距，最窄 240px 时仍排得下 */
.chat-assign-btn .assign-state { color: var(--awd-text-3); }
@container chat-panel (max-width: 380px) {
  .header-actions { gap: 6px; }
  .header-actions .icon-btn { padding: 4px; }
  .header-actions .memory-header-btn { padding-inline: 7px; }
}
@container chat-panel (max-width: 300px) {
  .chat-assign-btn .assign-state { display: none; }
}
@container chat-panel (max-width: 260px) {
  .chat-header { padding-inline: 6px; }
  .header-actions { gap: 4px; }
  .header-actions .icon-btn { padding: 3px; }
  .header-actions .memory-header-btn { padding-inline: 5px; }
}
.chat-assign-btn[aria-expanded='true'] { color: var(--awd-accent-text); border-color: var(--awd-accent); background: var(--awd-accent-wash); }
.chat-assign-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }
.chat-more-btn::after { border: 0; }
.chat-split-btn { margin: 0; border: 0; background: none; line-height: 1; appearance: none; }
.chat-split-btn::after { border: 0; }
.chat-split-btn[disabled] { opacity: 0.4; cursor: default; }
.chat-split-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }
.chat-more-btn[aria-expanded='true'] { color: var(--awd-accent-text); background: var(--awd-accent-wash); }
.chat-more-btn:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }

.mode-chip {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  height: 24px;
  padding: 0 4px 0 8px;
  border: 1px solid var(--awd-accent);
  border-radius: var(--awd-radius-lg);
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  background: var(--awd-accent-wash);
  white-space: nowrap;
}
.mode-chip-remove {
  margin: 0; padding: 0 4px; min-width: 18px; height: 20px; line-height: 20px;
  font: inherit; color: inherit; background: transparent; border: 0; border-radius: var(--awd-radius-lg); cursor: pointer;
}
.mode-chip-remove::after { border: 0; }
.mode-chip-remove:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); }

.models-unavailable {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
  padding: 6px 10px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-danger-text, var(--awd-text));
  background: var(--awd-danger-soft);
  border: 1px solid var(--awd-danger, var(--awd-border));
  border-radius: var(--awd-radius-md);
}
/* 没登录不是错误：平静样式，失败态才用危险色（dev-board#2641）。 */
.models-unavailable.is-signin {
  color: var(--awd-text);
  background: var(--awd-surface-2);
  border-color: var(--awd-border);
}
.models-unavailable-action {
  flex-shrink: 0; margin: 0; padding: 2px 10px; font: inherit;
  color: var(--awd-accent-text); background: transparent; border: 1px solid var(--awd-accent); border-radius: var(--awd-radius-sm); cursor: pointer;
}
.models-unavailable-action::after { border: 0; }
.models-unavailable-action:focus-visible { outline: var(--awd-focus-width, 2px) solid var(--awd-accent-text); outline-offset: 1px; }

.composer-consent {
  width: 100%;
  box-sizing: border-box;
  margin-bottom: 8px;
}
.input-card {
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 12px;
  width: 100%;
  box-sizing: border-box;
  box-shadow: var(--awd-shadow-card);
  position: relative;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}
/* 拖拽悬停时的落点提示：虚线描边 + 淡底，告诉用户松手就进上下文 */
.input-card.is-drop-target {
  border-color: var(--awd-accent);
  border-style: dashed;
  background: var(--awd-accent-soft);
}

/* 输入区获得焦点时整卡亮起：品牌绿描边 + mint 光晕（浅色，不做深色 chrome） */
.input-card:focus-within {
  border-color: var(--awd-accent);
  box-shadow: 0 0 0 2px var(--awd-accent-soft);
}

/* Recent History Section - 紧凑专业样式 */
.recent-history-header {
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  color: var(--awd-text-3);
  margin-bottom: 8px;
  letter-spacing: 0.02em;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.recent-history-all {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 400;
  cursor: pointer;
}
.recent-history-all:hover { color: var(--awd-accent-text); }

.recent-history {
  display: flex;
  flex-direction: column;
  gap: var(--awd-space-1);
  border: none;
  overflow: hidden;
  background: transparent;
}

/* 会话后台任务状态点（与宿主抽屉同一套视觉）：
   动画绿=运行中、黄=等用户（暂停/待审批）、蓝=后台跑完未读、红=出错 */
.conv-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
  margin-right: 6px;
}
.conv-dot.dot-running { background: var(--awd-mint); animation: conv-dot-pulse 1.2s ease-in-out infinite; }
.conv-dot.dot-waiting { background: var(--awd-mint); }
.conv-dot.dot-attention { background: var(--awd-warning); }
.conv-dot.dot-unread { background: var(--awd-info); }
.conv-dot.dot-error { background: var(--awd-danger); }
.conv-dot.header-dot {
  position: absolute;
  top: 2px;
  right: 2px;
  width: 7px;
  height: 7px;
  margin: 0;
  border: 1px solid var(--awd-surface);
}
@keyframes conv-dot-pulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.45; transform: scale(0.8); }
}

.history-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 10px 8px;
  background: transparent;
  border-bottom: none;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
  transition: background 0.15s ease;
  box-shadow: none;
}

.history-item:last-child {
  border-bottom: none;
}

.history-item:hover {
  background: var(--awd-accent-soft);
}

.history-title {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
  text-align: start;
}

.history-time {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  margin-inline-start: 12px;
  flex-shrink: 0;
  text-align: end;
  min-width: 60px;
}


.history-disclaimer {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.6;
  color: var(--awd-text-3);
  text-align: center;
  padding: 16px 0 0;
  margin-top: 12px;
  border-top: none;
}

.chat-input-rich {
  min-height: 60px;
  max-height: 200px;
  overflow-y: auto;
  outline: none;
  font-size: var(--awd-font-size-body);
  line-height: 1.6;
  color: var(--awd-text);
}

.chat-input-rich:empty:before {
  content: attr(data-placeholder);
  white-space: pre-line;
  color: var(--awd-text-3);
}

.input-footer {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--awd-border-subtle);
}

.action-bar-left {
  display: flex;
  gap: 4px;
  align-items: center;
  min-width: 0;
}

.input-footer .icon-btn.mini,
.input-footer .skill-selector {
  width: 28px;
  height: 28px;
  padding: 0;
  box-sizing: border-box;
  flex-shrink: 0;
}
.input-footer .icon-btn.mini { border: 0; }
.input-footer.is-streaming { grid-template-columns: minmax(0, 1fr); }
.input-footer.is-streaming .composer-actions { flex-wrap: wrap; justify-content: flex-end; }
/* 事务所里的一格少几个按钮，够宽就不折行，开始和停止回答时输入框不跳高 */
@container chat-panel (min-width: 340px) {
  .in-pane:not(.is-opening) .input-footer.is-streaming { grid-template-columns: minmax(0, 1fr) auto; }
  .in-pane:not(.is-opening) .input-footer.is-streaming .composer-actions { flex-wrap: nowrap; }
}
/* 一格再窄也只缩模型名，不让右边这组盖住左边的按钮 */
.in-pane:not(.is-opening) .input-footer:not(.is-streaming) { grid-template-columns: fit-content(55%) minmax(0, 1fr); }
.in-pane:not(.is-opening) .input-footer:not(.is-streaming) .composer-actions { min-width: 0; margin-inline: 0; justify-content: flex-end; }
/* 提示句占发送键左边的空处，长的语言折行也不撑高这一行 */
.is-opening .input-footer { grid-template-columns: auto minmax(0, 1fr); }
.is-opening .input-footer .composer-actions { flex-wrap: nowrap; justify-self: stretch; margin-inline: 0; }
/* 窄处放不下整句：左边的小按钮先让出来，和提示句同时换，对话打开就回来 */
@container chat-panel (max-width: 480px) {
  .is-opening .input-footer { grid-template-columns: minmax(0, 1fr); }
  .is-opening .input-footer > * { grid-area: 1 / 1; }
  .is-opening .action-bar-left { visibility: hidden; transition: visibility 0s 200ms; }
}

@container chat-panel (max-width: 340px) {
  .action-bar-left { display: grid; grid-template-columns: 28px minmax(0, 1fr) 28px; }
  .skill-selector { grid-column: 3; grid-row: 1; }
  .input-footer { align-items: end; }
  .in-pane .input-footer { align-items: center; }
  .in-pane .action-bar-left { display: flex; }
}


.dropdown-menu {
  position: absolute;
  top: 100%;
  right: 0;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  z-index: 1000;
  min-width: 240px;
  padding: 8px 0;
  margin-top: 4px;
}

@keyframes dropdownFadeIn {
  from {
    opacity: 0;
    transform: translateY(-4px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

.menu-label {
  padding: 6px 12px;
  font-size: var(--awd-panel-fs-meta);
  font-weight: 600;
  color: var(--awd-text-2);
  background: var(--awd-bg);
  border-bottom: 1px solid var(--awd-border-subtle);
}

.menu-item {
  padding: 10px 12px;
  cursor: pointer;
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  transition: all 0.15s ease;
  border-bottom: 1px solid var(--awd-border-subtle);
}
.menu-item:hover {
  background: var(--awd-surface-2);
  color: var(--awd-accent-text);
}
.menu-item.active {
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  font-weight: 500;
}

/* Menu item name (takes up flex space) */
.menu-item-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 发送 / 停止改成真 <button>（K16 ④）：能 Tab 到、能回车按。uni-h5 的 button 自带
   一套默认样式与 ::after 边框，这里整片打平——照 .return-to-latest button 的既有写法。 */
.send-btn,
.stop-btn,
.pause-btn {
  appearance: none;
  -webkit-appearance: none;
  border: none;
  padding: 0;
  margin: 0;
  font: inherit;
  line-height: 1;
  overflow: visible;
}
.send-btn::after,
.stop-btn::after,
.pause-btn::after { border: 0; }

.send-btn {
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
  width: 32px;
  height: 32px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: background 0.15s ease;
  flex-shrink: 0;
}
.composer-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; margin-left: auto; max-width: 100%; }
.follow-mode,.alternate-send { padding: 4px 6px; border-radius: var(--awd-radius-sm); color: var(--awd-text-2); font-size: var(--awd-panel-fs-meta); cursor: pointer; }
.follow-mode { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
.alternate-send:hover { background: var(--awd-surface-2); }
.stop-btn { width: 28px; height: 28px; display: flex; align-items: center; justify-content: center; border-radius: 50%; background: var(--awd-danger); color: var(--awd-text-on-accent); font-size: var(--awd-panel-fs-meta); cursor: pointer; }
/* 暂停：与停止同尺寸的中性圆钮，不抢停止键的颜色 */
.pause-btn { width: 28px; height: 28px; display: flex; align-items: center; justify-content: center; border-radius: 50%; background: var(--awd-surface-2); color: var(--awd-text); font-size: var(--awd-panel-fs-meta); letter-spacing: -2px; cursor: pointer; }
.pause-btn.is-pending { opacity: 0.5; cursor: default; }
/* PPT 只做出一部分：只重新生成缺的页 */
.ppt-retry-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 0 4px 12px; font-size: var(--awd-panel-fs-meta); text-align: start; }
.ppt-retry-note { color: var(--awd-text-2); }
.ppt-retry-link { color: var(--awd-accent); text-decoration: underline; cursor: pointer; }
.ppt-retry-link.is-running { color: var(--awd-text-2); text-decoration: none; cursor: default; }
.ppt-retry-error { color: var(--awd-danger-text); flex-basis: 100%; }
.ppt-file-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; padding: 0 4px 8px; font-size: var(--awd-panel-fs-meta); text-align: start; }
.ppt-file-link { color: var(--awd-accent); text-decoration: underline; cursor: pointer; overflow-wrap: anywhere; }
/* 撤销本次 AI 修改：气泡下一行安静的文字操作 */
.run-undo-row { padding: 0 4px 12px; font-size: var(--awd-panel-fs-meta); text-align: start; }
.run-undo-link { color: var(--awd-text-2); text-decoration: underline; cursor: pointer; }
.run-undo-link:hover { color: var(--awd-accent-text); }
.run-undo-link.is-busy { cursor: default; text-decoration: none; opacity: 0.7; }
.run-undo-done { color: var(--awd-text-3); }
.send-btn:hover {
  background: var(--awd-accent-hover);
}
.send-btn.disabled {
  background: var(--awd-surface-3);
  color: var(--awd-text-3);
  cursor: not-allowed;
}
.send-btn.disabled:hover {
  background: var(--awd-surface-3);
}
.send-btn.stopping {
  background: var(--awd-danger);
}
.send-btn.stopping:hover {
  background: var(--awd-danger);
}
.send-icon {
  font-size: var(--awd-font-size-title);
  font-weight: bold;
  display: inline-block;
}

.input-area-wrapper {
  padding: 12px 16px 16px;
  background: var(--awd-surface);
  border-top: 1px solid var(--awd-border);
  display: flex;
  flex-direction: column;  /* Fix: Stack children vertically */
  align-items: stretch;    /* Fix: Make children full width */
  flex-shrink: 0;
  min-width: 0;
  box-sizing: border-box;
}

/* 插件镜像会话只读条（dev-board#298） */
.readonly-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  background: var(--awd-accent-wash);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
}
.readonly-text {
  flex: 1;
  min-width: 0;
  font-size: var(--awd-panel-fs);
  line-height: 18px;
  color: var(--awd-text-2);
}
.readonly-fork-btn {
  flex-shrink: 0;
  padding: 5px 12px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-on-accent);
  background: var(--awd-accent);
  border-radius: var(--awd-radius-md);
  cursor: pointer;
}
.readonly-fork-btn:hover {
  background: var(--awd-accent-hover);
}

/* Context Files Styles */
.context-files-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 8px 0;
  padding: 8px 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.context-file-tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-info);
  border-radius: var(--awd-radius-dialog);
  padding: 4px 8px 4px 6px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-info-text);
}

.context-file-icon {
  font-size: var(--awd-panel-fs);
}

.context-file-name {
  max-width: 120px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.context-file-remove {
  margin-left: 4px;
  color: var(--awd-text-3);
  cursor: pointer;
  font-size: var(--awd-font-size-reading);
  line-height: 1;
}

.context-file-remove:hover {
  color: var(--awd-danger-text);
}

/* =============================================
   Input Image Preview
   ============================================= */
.input-images-preview {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
  padding-bottom: 8px;
}

/* flex-basis 100% 让它在缩略图行下面另起一行，紧贴着图走（预览区自己的
   margin-bottom 在整块之外，说明与图之间只隔容器的 gap） */
.carried-attachment-hint {
  display: block;
  padding: 2px 2px 0;
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  color: var(--awd-text-3);
}
.input-images-note {
  flex-basis: 100%;
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  color: var(--awd-text-3);
  /* 从缩略图块里挪到输入卡片底部常驻（K21 ⑨）：拖进来的项目图片也要覆盖，
     而它们不在 pastedImages 里。display:block 是因为现在它是卡片的直接子元素。 */
  display: block;
  padding: 2px 2px 0;
}

/* 当前文档 chip（K14 ①）：与 @ 附件标签同一行高，但刻意不同色——
   一个是「系统自动带上的」，一个是「你自己挑的」，看一眼要能分清。 */
.active-doc-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  margin: 0 0 8px;
  padding: 3px 6px 3px 8px;
  box-sizing: border-box;
  border-radius: var(--awd-radius-sm);
  border: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface-2);
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.6;
  color: var(--awd-text-2);
}
.active-doc-label {
  color: var(--awd-text-3);
  flex-shrink: 0;
}
.active-doc-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--awd-text);
}
.active-doc-remove {
  flex-shrink: 0;
  padding: 0 2px;
  color: var(--awd-text-3);
  cursor: pointer;
  font-size: var(--awd-font-size-body);
  line-height: 1;
}
.active-doc-remove:hover { color: var(--awd-text); }
.active-selection-chip {
  border-style: solid;
  border-color: var(--awd-accent-soft);
  background: var(--awd-accent-wash);
}
.active-selection-count {
  flex-shrink: 0;
  color: var(--awd-text-3);
}

/* 历史里那一轮带过的附件（K14 ④）：只在历史气泡上出现——
   手打输入那条路的附件是正文里的内联标签，再挂一排就是显示两遍。 */
.bubble-attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 6px;
}
.bubble-attachment {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.6;
  padding: 0 6px;
  border-radius: var(--awd-radius-sm);
  border: 1px solid var(--awd-border);
  color: var(--awd-text-2);
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 本轮附件的降级/截断/丢弃（K21 ⑦）：一行小字挂在用户气泡下方。
   刻意不做成警告色——降级是后端自动完成的正常路径，用户只是有权知道。 */
.attachment-status {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--awd-border-subtle);
  background: var(--awd-surface);
  color: var(--awd-text-2);
  font-size: var(--awd-panel-fs-meta);
  overflow-wrap: anywhere;
}
.attachment-status button { font-size: inherit; color: var(--awd-text); background: var(--awd-surface); border: 1px solid var(--awd-border-subtle); border-radius: var(--awd-radius-sm); cursor: pointer; }
.context-notices {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin-top: 4px;
}
.context-notice {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1.5;
  color: var(--awd-text-3);
  text-align: left;
}
.context-notice-action {
  margin-inline-start: 4px;
  color: var(--awd-accent-text);
  cursor: pointer;
}

.preview-image-item {
  position: relative;
  width: 48px;
  height: 48px;
  border-radius: var(--awd-radius-dialog);
  overflow: hidden;
  box-shadow: var(--awd-shadow-sm);
}

.preview-thumb {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.preview-remove {
  position: absolute;
  top: -4px;
  right: -4px;
  width: 18px;
  height: 18px;
  background: linear-gradient(135deg, var(--awd-accent) 0%, var(--awd-accent-hover) 100%);
  color: var(--awd-text-on-accent);
  border-radius: 50%;
  font-size: var(--awd-panel-fs);
  text-align: center;
  line-height: 18px;
  cursor: pointer;
  box-shadow: var(--awd-shadow-sm);
  transition: all 0.15s ease;
}

.preview-remove:hover {
  background: linear-gradient(135deg, var(--awd-accent-hover) 0%, var(--awd-accent) 100%);
  transform: scale(1.1);
}

 /* =============================================
    Inline Context Tags (Input Box)
    Transparent background + border style
    ============================================= */
 :deep(.context-tag-inline) {
   display: inline-flex;
   align-items: center;
   gap: 3px;
   background: transparent;
   color: var(--awd-accent-text);
   padding: 3px 22px 3px 8px; /* 右侧给常显的 × 留位 */
   border-radius: var(--awd-radius-sm);
   margin: 0 4px 2px 0;
   font-size: var(--awd-panel-fs);
   font-weight: 500;
   vertical-align: middle;
   user-select: none;
   max-width: 160px;
   border: 1px solid var(--awd-accent);
   transition: all 0.15s ease;
   position: relative;
 }

 /* 上一轮带过的附件（K14 ③）。淡态只是「这是上一轮的」，它**仍然会继续带上**——
    点标签本体确认沿用（回到常态），点 × 移除。 */
 :deep(.context-tag-inline.is-carried) {
   opacity: 0.55;
   border-style: dashed;
 }
 :deep(.context-tag-inline.is-carried:hover) {
   opacity: 1;
 }
 /* 虚线标签的 × 常显（不等悬停）：提示里说了「点 × 移除」，就得一眼看得到 × 在哪（BUG-19） */
 :deep(.context-tag-inline.is-carried) {
   padding-right: 22px;
 }
 :deep(.context-tag-inline.is-carried .tag-close) {
   display: flex;
 }

 :deep(.context-tag-inline:hover) {
   background: var(--awd-accent-soft);
   border-color: var(--awd-accent);
 }

 :deep(.tag-icon) {
   width: 14px;
   height: 14px;
   flex-shrink: 0;
   border-radius: var(--awd-radius-sm);
   filter: brightness(0.3);
 }

 :deep(.tag-at) {
   color: var(--awd-accent-text);
   font-weight: 600;
 }

 :deep(.ctx-project-badge) {
   max-width: 88px;
   overflow: hidden;
   text-overflow: ellipsis;
   white-space: nowrap;
   color: var(--awd-text-3);
   font-size: var(--awd-panel-fs-meta);
 }

 :deep(.tag-name) {
   white-space: nowrap;
   overflow: hidden;
   text-overflow: ellipsis;
   max-width: 100px;
   color: var(--awd-accent-text);
 }

 /* × 常显，不等悬停（对齐标签页 ×、暂存区 ×；触控板用户找不到悬停才出的删除，dev-board#975 / BUG-19） */
 :deep(.tag-close) {
   display: flex;
   position: absolute;
   right: 6px;
   top: 50%;
   transform: translateY(-50%);
   width: 14px;
   height: 14px;
   background: var(--awd-accent-soft);
   color: var(--awd-accent-text);
   border-radius: 50%;
   align-items: center;
   justify-content: center;
   font-size: var(--awd-panel-fs-meta);
   cursor: pointer;
   transition: all 0.1s ease;
 }

 :deep(.tag-close:hover) {
   background: var(--awd-accent);
   color: var(--awd-text-on-accent);
 }

 /* =============================================
    Inline Context Tags (User Bubble)
    Lighter/transparent background for visibility
    ============================================= */
.user-bubble .context-tag-inline {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  background: transparent;
  color: var(--awd-accent-text);
  padding: 3px 8px;
  border-radius: var(--awd-radius-sm);
  margin: 0 4px 2px 0;
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  vertical-align: middle;
  user-select: none;
  max-width: 160px;
  border: 1px solid var(--awd-accent);
  transition: all 0.15s ease;
}

.user-bubble .tag-icon {
  width: 14px;
  height: 14px;
  flex-shrink: 0;
  border-radius: var(--awd-radius-sm);
  /* Ensure icon is visible on light background */
  filter: brightness(0.2);
}

.user-bubble .tag-at {
  color: var(--awd-accent-text);
  font-weight: 600;
}

.user-bubble .tag-name {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 100px;
  color: var(--awd-accent-text);
}

/* 气泡里的标签是输入框 HTML 的快照（v-html，不带 scoped 属性，故走 :deep），× 随之带过来；
   已发出的消息没有「移除」可言 */
.user-bubble :deep(.context-tag-inline .tag-close) { /* 与 .is-carried .tag-close 同权重、排在后面，淡态标签也压得住 */
  display: none;
}
.user-bubble :deep(.context-tag-inline) {
  padding-right: 8px; /* 输入框里给 × 留的右侧位，气泡里不需要 */
}

/* =============================================
   User Bubble - Image Thumbnails
   ============================================= */
.user-bubble-images {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.bubble-image-thumb {
  width: 80px;
  height: 80px;
  border-radius: var(--awd-radius-dialog);
  object-fit: cover;
  box-shadow: var(--awd-shadow-sm);
}

/* Improve user bubble content display for inline tags */
.user-bubble-content {
  line-height: 1.5;
  word-wrap: break-word;
  overflow-wrap: break-word;
  font-size: var(--awd-font-size-body);
  white-space: pre-wrap; /* Preserve newlines and spaces */
}

/* =============================================
   Skill：本轮生效清单（chip 行）+ 主动选择（多选下拉）
   ============================================= */
/* chip 行占一行、不换行、横向滚动——输入框的高度是稀缺资源，
   装了六个技能也不该把输入区顶掉半屏 */
.skill-chip-row {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  column-gap: 6px;
  overflow-x: auto;
  padding: 2px 2px 4px;
  /* 滚动条在这一行里比内容还高，藏掉 */
  scrollbar-width: none;
}
.skill-chip-row::-webkit-scrollbar {
  display: none;
}

.skill-chip {
  display: flex;
  align-items: center;
  column-gap: 4px;
  flex-shrink: 0;
  height: 20px;
  padding: 0 7px;
  border-radius: var(--awd-radius-dialog);
  background: var(--awd-accent-soft);
  border: 1px solid var(--awd-accent-soft);
}
/* 自动命中的用描边 + 更浅的底：与"我自己选的"在一行里要能一眼分开 */
.skill-chip.auto {
  background: transparent;
  border-style: dashed;
  border-color: var(--awd-accent);
}

.skill-chip-name {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  line-height: 1;
  white-space: nowrap;
}

.skill-chip-remove {
  font-size: var(--awd-panel-fs);
  line-height: 1;
  color: var(--awd-accent-text);
  cursor: pointer;
}
.skill-chip-remove:hover {
  color: var(--awd-accent-text);
}

/* 新自动命中的技能闪几秒：用户只是说了句话就被加载了一个技能，得让他看见 */
.skill-chip.flash {
  animation: skillChipFlash 1.1s ease-in-out 3;
}
@keyframes skillChipFlash {
  0%, 100% {
    background: transparent;
    border-color: var(--awd-accent);
    box-shadow: none;
  }
  50% {
    background: var(--awd-accent-soft);
    border-color: var(--awd-mint);
    box-shadow: 0 0 0 2px var(--awd-accent-soft);
  }
}

/* AI 面板窄，工具条已有模式/模型两个文字选择器，故 Skill 用定宽图标按钮，
   已选数量用角标表达，生效清单在上方 chip 行，不占横向空间 */
.skill-selector {
  cursor: pointer;
  position: static;
  display: flex;
  align-items: center;
  justify-content: center;
  column-gap: 2px;
  min-width: 24px;
  height: 24px;
  padding: 0 3px;
  border-radius: var(--awd-radius-md);
  transition: background 0.15s ease;
  flex-shrink: 0;
}
.skill-selector:hover {
  background: var(--awd-accent-wash);
}

/* 已选态：绿色实心底 + 计数，让"这轮我额外加载了 N 个技能"一眼可见 */
.skill-selector.pinned {
  background: var(--awd-accent-soft);
}
.skill-selector.pinned .skill-glyph-svg {
  color: var(--awd-accent-text);
}
/* ASK 模式下 skill 不生效，按钮压暗——下拉仍可打开，里面会说明为什么不能选 */
.skill-selector.muted .skill-glyph-svg {
  opacity: 0.45;
}

.skill-count {
  font-size: var(--awd-panel-fs-meta);
  line-height: 1;
  color: var(--awd-accent-text);
  font-weight: 600;
}

.skill-glyph-svg {
  width: 16px;
  height: 16px;
  color: var(--awd-text-2);
  flex-shrink: 0;
}
.skill-selector:hover .skill-glyph-svg {
  color: var(--awd-text);
}

.skill-dropdown {
  position: absolute;
  /* 与模式、模型菜单一样锚定输入卡，窄栏下仍完整可见。 */
  left: 0;
  right: 0;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-md);
  z-index: 1001;
  min-width: 0;
  max-height: 280px;
  overflow-y: auto;
  padding: 4px 0;
}
.skill-dropdown.down {
  top: calc(100% + 4px);
}
.skill-dropdown.up {
  bottom: calc(100% + 4px);
}

.skill-dropdown-head {
  padding: 7px 12px 5px;
  display: flex;
  flex-direction: column;
  row-gap: 2px;
}
.skill-dropdown-title {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  font-weight: 500;
}
.skill-dropdown-hint {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  white-space: normal;
}

.skill-option {
  padding: 7px 12px;
  cursor: pointer;
  transition: background 0.15s ease;
  display: flex;
  align-items: flex-start;
  column-gap: 6px;
}
.skill-option:hover {
  background: var(--awd-surface-2);
}
.skill-option.active {
  background: var(--awd-accent-soft);
}
.skill-option.muted {
  opacity: 0.5;
  cursor: default;
}

/* 定宽勾选位：勾与不勾的行文字必须左对齐，否则勾一下整列会跳 */
.skill-check {
  width: 12px;
  flex-shrink: 0;
  font-size: var(--awd-panel-fs);
  line-height: 18px;
  color: var(--awd-accent-text);
}

.skill-empty {
  padding: 7px 12px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-3);
}

.skill-option-text {
  display: flex;
  flex-direction: column;
  row-gap: 2px;
  min-width: 0;
}

.skill-option-name {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
}
.skill-option.active .skill-option-name {
  color: var(--awd-accent-text);
  font-weight: 500;
}

.skill-option-desc {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 200px;
}

.skill-divider {
  height: 1px;
  background: var(--awd-bg);
  margin: 4px 0;
}

.skill-manage {
  padding: 7px 12px;
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  cursor: pointer;
  transition: background 0.15s ease;
}
.skill-manage:hover {
  background: var(--awd-surface-2);
  color: var(--awd-accent-text);
}

/* 懒人模式：内置高频能力（免选即用） */
.skill-chip.is-builtin {
  background: var(--awd-accent-soft);
  border-style: solid;
  border-color: var(--awd-accent);
}

.skill-builtin-section {
  padding: 8px 12px 6px;
  display: flex;
  flex-direction: column;
  row-gap: 4px;
  background: var(--awd-accent-wash);
}
.skill-builtin-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  column-gap: 6px;
}
.skill-builtin-head-actions {
  display: flex;
  align-items: center;
  column-gap: 6px;
}
.skill-builtin-adv-link {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  cursor: pointer;
}
.skill-builtin-adv-link:hover {
  text-decoration: underline;
}
.skill-builtin-title {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-accent-text);
}
.skill-builtin-badge {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  background: var(--awd-accent-soft);
  padding: 1px 6px;
  border-radius: var(--awd-radius-sm);
  flex-shrink: 0;
}
.skill-builtin-sub {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  line-height: 1.4;
  white-space: normal;
}
.skill-builtin-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 2px;
}
.skill-builtin-pill {
  display: inline-flex;
  align-items: center;
  column-gap: 4px;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  padding: 2px 7px;
  border-radius: var(--awd-radius-sm);
  cursor: pointer;
  transition: all 0.15s ease;
}
.skill-builtin-pill:hover {
  border-color: var(--awd-accent);
  background: var(--awd-accent-soft);
}
.skill-builtin-pill.is-custom {
  border-color: var(--awd-accent);
  background: var(--awd-accent-soft);
  font-weight: 600;
}
.skill-builtin-pill-more {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  padding: 0 2px;
}
.skill-builtin-pill:hover .skill-builtin-pill-more {
  color: var(--awd-accent-text);
}

/* 内置常驻工作流右键菜单与版本规则配置弹窗（dev-board#1438） */
.bw-context-mask {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 2400;
  background: transparent;
}
.bw-context-menu {
  position: fixed;
  width: min(248px, calc(100vw - 24px));
  max-height: calc(100vh - 24px);
  overflow-y: auto;
  box-sizing: border-box;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  box-shadow: var(--awd-shadow-lg);
  padding: 6px;
  z-index: 2401;
  display: flex;
  flex-direction: column;
  row-gap: 2px;
}
.bw-menu-head {
  padding: 5px 8px 6px;
  border-bottom: 1px solid var(--awd-border-subtle);
  margin-bottom: 2px;
  display: flex;
  flex-direction: column;
  row-gap: 2px;
}
.bw-menu-title {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-text);
}
.bw-menu-sub {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
}
.bw-menu-versions {
  display: flex;
  flex-direction: column;
  row-gap: 2px;
  max-height: 180px;
  overflow-y: auto;
}
.bw-menu-version-item {
  display: flex;
  align-items: center;
  column-gap: 6px;
  padding: 6px 8px;
  border-radius: var(--awd-radius-sm);
  cursor: pointer;
}
.bw-menu-version-item:hover {
  background: var(--awd-accent-wash);
}
.bw-menu-version-item.active {
  background: var(--awd-accent-soft);
}
.bw-menu-check {
  width: 14px;
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-accent-text);
  flex-shrink: 0;
}
.bw-menu-version-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  column-gap: 6px;
}
.bw-menu-version-name {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text);
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.bw-menu-version-tag {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  background: var(--awd-bg);
  border: 1px solid var(--awd-border-subtle);
  padding: 0 4px;
  border-radius: var(--awd-radius-sm);
  flex-shrink: 0;
}
.bw-menu-version-edit {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  padding: 2px 6px;
  border-radius: var(--awd-radius-sm);
  flex-shrink: 0;
}
.bw-menu-version-edit:hover {
  background: var(--awd-surface);
}
.bw-menu-action {
  padding: 6px 10px;
  border-radius: var(--awd-radius-sm);
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  cursor: pointer;
}
.bw-menu-action:hover {
  background: var(--awd-accent-wash);
  color: var(--awd-text);
}
.bw-menu-action.accent {
  color: var(--awd-accent-text);
  font-weight: 500;
}


/* =============================================
   Upload Dialog Styles
   ============================================= */
.awd-dialog-mask {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background-color: var(--awd-overlay);
  backdrop-filter: blur(var(--awd-blur-scrim));
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 2000;
}

.awd-dialog {
  width: 618px; /* Golden Ratio-ish Width */
  max-width: 90vw;
  background-color: var(--awd-surface);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  overflow: hidden;
  animation: awd-dialog-in 0.2s cubic-bezier(0.16, 1, 0.3, 1);
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
}

.awd-dialog * {
  box-sizing: border-box;
}

.awd-dialog-large {
  width: 750px; /* Wider for Upload */
}

@keyframes awd-dialog-in {
  from {
    opacity: 0;
    transform: scale(0.96) translateY(10px);
  }
  to {
    opacity: 1;
    transform: scale(1) translateY(0);
  }
}

.awd-dialog-header {
  padding: 24px 24px 16px;
  flex-shrink: 0;
  border-bottom: 1px solid var(--awd-border-subtle);
}

.awd-dialog-header .header-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

/* Header with New Folder Button */
.folder-selector-header {
  flex-direction: row !important;
  justify-content: space-between;
  align-items: center;
}

.new-folder-btn {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-accent-text);
  cursor: pointer;
  padding: 4px 8px;
  border-radius: var(--awd-radius-sm);
  transition: background 0.15s ease;
}

.new-folder-btn:hover {
  background: var(--awd-accent-soft);
}

.new-folder-btn .btn-plus {
  font-size: var(--awd-font-size-title);
  font-weight: bold;
  line-height: 1;
}

.awd-dialog-title {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-accent-text); /* Forest Green */
  line-height: 1.4;
  display: block;
}

.awd-dialog-subtitle {
  margin-top: 6px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  line-height: 1.5;
  display: block;
}

.awd-dialog-body {
  padding: 0 24px 24px;
  flex: 1;
  min-height: 0;
  /* Add top padding for content separation */
  padding-top: 20px;
}

.awd-dialog-body.scrollable-body {
  max-height: 400px;
  overflow-y: auto;
  padding-top: 0; /* Remove top padding for list */
}

.awd-dialog-footer {
  display: flex;
  align-items: center;
  justify-content: center; /* Centered as requested */
  gap: 16px;
  padding: 24px;
  background-color: transparent;
  flex-shrink: 0;
  border-top: 1px solid var(--awd-border-subtle);
}

.awd-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 44px;
  padding: 0 32px;
  font-size: var(--awd-font-size-reading);
  font-weight: 500;
  border-radius: var(--awd-radius-dialog);
  cursor: pointer;
  transition: all 0.2s;
  min-width: 100px;
  border: none;
}

.awd-btn:active {
  transform: translateY(1px);
}

.awd-btn-primary {
  background-color: var(--awd-accent); /* Forest Green */
  color: var(--awd-text-on-accent);
}
.awd-btn-primary:hover {
  background-color: var(--awd-accent-hover);
}

.awd-btn-primary.disabled {
  opacity: 0.5;
  pointer-events: none;
  background-color: var(--awd-accent); /* Maintain color but transparent */
}

.awd-btn-secondary {
  background-color: var(--awd-surface);
  color: var(--awd-text);
  border: 1px solid var(--awd-border);
}
.awd-btn-secondary:hover {
  background-color: var(--awd-bg);
  border-color: var(--awd-border);
}

.form-group {
  margin-bottom: 20px;
}
.form-group:last-child {
  margin-bottom: 0;
}

/* 「+」对话框的两个来源页签与「从项目选择」列表（dev-board#794 K15 ③） */
.pick-tabs {
  display: flex;
  gap: 4px;
  margin-top: 12px;
}
.pick-tab {
  padding: 5px 12px;
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  cursor: pointer;
}
.pick-tab:hover { background: var(--awd-surface-2); }
.pick-tab.active {
  background: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  font-weight: 500;
}
.pick-search {
  width: 100%;
  height: 34px;
  padding: 0 10px;
  box-sizing: border-box;
  font-size: var(--awd-font-size-body);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  color: var(--awd-text);
}
.pick-list {
  max-height: 44vh;
  margin-top: 10px;
}
.pick-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 8px;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
}
.pick-row:hover { background: var(--awd-surface-2); }
.pick-row.picked { cursor: default; opacity: 0.65; }
.pick-icon { width: 14px; height: 14px; flex-shrink: 0; }
.pick-name {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.pick-path {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  flex-shrink: 1;
}
.pick-done {
  margin-left: auto;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  white-space: nowrap;
}
.pick-empty {
  padding: 22px 8px;
  text-align: center;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-3);
}

.form-label {
  display: block;
  font-size: var(--awd-font-size-reading);
  font-weight: 500;
  color: var(--awd-text);
  margin-bottom: 8px;
}

.awd-field {
  background-color: var(--awd-bg);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 12px 16px;
  display: flex;
  align-items: center;
  min-height: 48px;
  transition: all 0.15s ease;
  gap: 12px;
}

.awd-field.clickable {
  cursor: pointer;
}

.awd-field.clickable:hover {
  background-color: var(--awd-accent-soft);
  border-color: var(--awd-mint);
}

.awd-field .field-icon-img {
  width: 20px;
  height: 20px;
  flex-shrink: 0;
}

.awd-field .field-value {
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text);
}

.awd-field .field-placeholder {
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text-3);
}

.selected-files-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.selected-file-tag {
  font-size: var(--awd-panel-fs);
  background: var(--awd-surface);
  padding: 4px 8px;
  border-radius: var(--awd-radius-sm);
  border: 1px solid var(--awd-border);
  color: var(--awd-text);
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* Folder Tree in Dialog */
.folder-tree-item {
  display: flex;
  align-items: center;
  padding: 10px 12px;
  margin-bottom: 2px;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
  transition: background 0.15s;
}

.folder-tree-item:hover {
  background-color: var(--awd-surface-2);
}

.folder-tree-item.active {
  background-color: var(--awd-accent-soft);
  color: var(--awd-accent-text);
}

.folder-tree-item .indent {
  flex-shrink: 0;
}

.tree-expand-icon-wrapper {
  width: 24px;
  height: 24px;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.tree-expand-icon-img {
  width: 10px;
  height: 10px;
}

.folder-icon-img {
  width: 18px;
  height: 18px;
  transition: transform 0.2s;
  flex-shrink: 0;
}
.folder-icon-img.is-opened {
  transform: scale(1.2);
}

.folder-name {
  margin-left: 8px;
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text);
}

.empty-tip {
  text-align: center;
  color: var(--awd-text-3);
  font-size: var(--awd-font-size-body);
  padding: 20px 0;
}
/* Token Usage Bar */
.token-usage-bar {
  display: flex;
  align-items: center;
  justify-content: space-between; /* Spread content if needed, or keeping it left aligned but full width */
  gap: 8px;
  padding: 4px 12px;
  margin-bottom: 8px; /* Maintain margin */
  background: linear-gradient(135deg, var(--awd-accent-wash) 0%, var(--awd-accent-wash) 100%);
  border-radius: var(--awd-radius-md);
  border: 1px solid var(--awd-accent-soft);
  width: 100%; /* Fix: Full width */
  box-sizing: border-box; /* Fix: Include padding in width */
  height: 28px; /* Fix: Fixed low height */
}

.token-usage-bar .token-label {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 600;
  color: var(--awd-accent-text);
  text-transform: uppercase;
  letter-spacing: 0.5px;
}

.token-usage-bar .token-value {
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-mint);
  flex: 1; /* Allow value to take space if needed */
  margin-left: 4px;
}

.token-usage-bar .token-detail {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
}


/* 步数超限一键继续条 */
.continue-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin: 0 12px 6px;
  padding: 6px 12px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-warning);
  border-radius: var(--awd-radius-dialog);
}

.continue-hint {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-warning-text);
}

.continue-btn {
  flex-shrink: 0;
  font-size: var(--awd-panel-fs);
  font-weight: 600;
  color: var(--awd-text-on-accent);
  background: var(--awd-accent);
  border-radius: var(--awd-radius-md);
  padding: 4px 14px;
  cursor: pointer;
  transition: background 0.2s;
}

.continue-btn:hover {
  background: var(--awd-accent-hover);
}

/* SSE 断连提示条：外形对齐 continue-bar，只有一行文字、没有按钮（重连是自动的） */
.link-bar {
  display: flex;
  align-items: center;
  margin: 0 12px 6px;
  padding: 6px 12px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-warning);
  border-radius: var(--awd-radius-dialog);
}

.link-hint {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-warning-text);
}

/* 音频附件未转写（dev-board#814）：外形与 link-bar 一组，用警示色——
   它说的是「你以为 AI 听了，其实没有」，这一条错过了，后面整段回答都是凭空的 */
.audio-transcribe-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 12px 6px;
  padding: 6px 12px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-warning);
  border-radius: var(--awd-radius-dialog);
}

.audio-transcribe-hint {
  flex: 1;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-warning-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.audio-transcribe-btn {
  flex-shrink: 0;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 3px 12px;
  cursor: pointer;
  transition: all 0.15s;
}

.audio-transcribe-btn:hover {
  border-color: var(--awd-mint);
  color: var(--awd-accent-text);
  background: var(--awd-accent-soft);
}

/* 后台任务控制条（停止）：外形对齐 continue-bar，但用中性底色——
   这不是「需要你处理」的黄色警示，只是一个随时可用的控制 */
.task-control-bar {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 0 12px 6px;
}

.task-control-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 12px;
  background: var(--awd-bg);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
}

.task-control-name {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 600;
  color: var(--awd-text);
  flex-shrink: 0;
}

.task-control-msg {
  flex: 1;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.task-control-btn {
  flex-shrink: 0;
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text);
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  padding: 3px 12px;
  cursor: pointer;
  transition: all 0.15s;
}

.task-control-btn:hover {
  border-color: var(--awd-mint);
  color: var(--awd-accent-text);
  background: var(--awd-accent-soft);
}

/* 已发出停止请求：按钮变成状态显示，不再可点（重复点只会多发无用请求） */
.task-control-btn.pending {
  cursor: default;
  color: var(--awd-text-2);
  background: var(--awd-surface-2);
  border-color: var(--awd-border);
}

/* Status Bar Row (File Changes + Tokens) */
.status-bar-row {
  display: flex;
  flex-direction: row;
  flex-wrap: wrap;
  gap: 4px 8px;
  justify-content: space-between;
  align-items: center;
  /* 与下方输入卡对齐（卡自带描边），行距走 8 栅格 */
  padding: 0 2px 8px;
  background-color: transparent;
  font-size: var(--awd-panel-fs-meta);
  z-index: 10;
  width: 100%;
  box-sizing: border-box;
}

.status-bar-row.status-bar-quiet {
  display: none;
}

.status-bar-left {
  display: flex;
  flex-direction: row;
  flex-wrap: wrap;
  gap: 4px 8px;
  align-items: center;
}

.status-bar-right {
  display: flex;
  flex-direction: row;
  align-items: center;
  gap: 4px;
  opacity: 0.6;
  font-size: var(--awd-panel-fs-meta);
}

/* 本轮用量是一句说明，不是要盯着看的数字面板：去掉等宽加粗，与左侧改动/新增同重 */
.status-bar-right .token-value {
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
  font-weight: 400;
  color: var(--awd-text-2);
}

/* Status Buttons */
.status-btn-wrapper {
  position: relative;
  flex-shrink: 0;
}

.status-btn-label {
  white-space: nowrap;
}

.status-btn {
  display: flex;
  align-items: center;
  padding: 4px 12px;
  border-radius: var(--awd-radius-md);
  background-color: var(--awd-surface);
  cursor: pointer;
  font-size: var(--awd-panel-fs-meta);
  font-weight: 600;
  color: var(--awd-text-2); /* Gray-Medium */
  border: 1px solid var(--awd-border); /* Gray-Light */
  transition: all 0.2s ease;
}

.status-icon {
  margin-right: 6px;
  flex-shrink: 0;
}

.status-icon {
  margin-right: 6px;
  flex-shrink: 0;
}

.status-btn.modified {
  border-color: var(--awd-accent-soft);
  color: var(--awd-accent-text); /* Forest Green */
  background-color: var(--awd-accent-soft); /* Mint Lightest */
}

.status-btn.modified:hover {
  /* background-color: var(--awd-mint); Mint Green */
  background-color: var(--awd-mint);
  color: var(--awd-text-on-mint);
  /* border-color: var(--awd-accent-text); */
}

.status-btn.created {
  border-color: var(--awd-accent-soft);
  color: var(--awd-accent-text);
  background-color: var(--awd-accent-soft);
}

.status-btn.created:hover {
  background-color: var(--awd-mint);
  color: var(--awd-text-on-mint);
  border-color: var(--awd-accent);
}

/* Status Popup */
.status-popup {
  position: absolute;
  bottom: 100%;
  left: 0;
  margin-bottom: 8px; /* Gap */
  width: 200px;
  background: var(--awd-surface);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-md);
  padding: 4px 0;
  z-index: 100;
  border: 1px solid var(--awd-border);
  display: flex;
  flex-direction: column;
}

.status-popup-item {
  display: flex;
  align-items: center;
  padding: 8px 12px;
  cursor: pointer;
  transition: background 0.2s;
}

.status-popup-item:hover {
  background-color: var(--awd-surface-2);
}

.file-icon-mini {
  width: 14px;
  height: 14px;
  margin-right: 8px;
  opacity: 0.7;
}

.file-name-text {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.popup-mask-transparent {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 99; /* Below popup but above others */
  background: transparent;
}

/* Reuse existing token styles */
.token-label {
  font-weight: 500;
  color: var(--awd-text-2);
}
.token-value {
  font-family: system-ui, var(--awd-font-sans);
  font-variant-numeric: tabular-nums;
  font-weight: 600;
}
.token-usage-link { cursor: pointer; text-decoration: underline; text-underline-offset: 2px; }
.token-detail {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-text-3);
}

/* Empty state for file change buttons：0 项时收敛成幽灵标签——去底去框、灰字、
   更窄的内边距。刻意不隐藏：用户要能发现「改动/新增」这个功能的存在 */
.status-btn.empty {
  opacity: 1;
  cursor: default;
  background-color: transparent;
  border-color: transparent;
  color: var(--awd-text-3);
  font-weight: 500;
  padding: 4px 6px;
}
.status-btn.empty .status-icon {
  opacity: 0.65;
}
.status-btn.empty:hover {
  transform: none;
  background-color: transparent;
  border-color: transparent;
}

/* Rollback UI */
.bubble-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 4px 8px;
  width: 100%;
  margin-top: 4px;
}

.rollback-btn,
.branch-btn {
  display: flex;
  align-items: center;
  flex: none;
  white-space: nowrap;
  opacity: 0;
  transition: all 0.2s ease;
  cursor: pointer;
  padding: 4px 10px;
  border-radius: 99px;
  /* background-color: var(--awd-accent-soft); Mint Lightest */
  /* border: 1px solid rgba(46, 90, 80, 0.1); */
}

.message-row.user:hover .rollback-btn,
.message-row.user:hover .branch-btn {
  opacity: 1;
}

/* 定位不到这条消息时置灰：仍然显示（要让用户看到有这么个动作），但点了什么都不会发生，
   title 里写清原因——一个点了注定失败的按钮比没有按钮更糟 */
.rollback-btn.is-disabled,
.branch-btn.is-disabled {
  cursor: not-allowed;
}

.message-row.user:hover .rollback-btn.is-disabled,
.message-row.user:hover .branch-btn.is-disabled {
  opacity: 0.4;
}

.rollback-btn:hover {
  /* background-color: var(--awd-mint); Mint Green */
  /* border-color: var(--awd-accent-text); */
}

.rollback-icon-svg {
  display: flex;
  align-items: center;
  justify-content: center;
  margin-inline-end: 4px;
  flex: none;
  color: var(--awd-accent-text); /* Forest Green */
}

/* .rollback-btn:hover .rollback-icon-svg,
.rollback-btn:hover .rollback-text {
  color: var(--awd-text-on-accent);
} */

.rollback-text {
  font-size: var(--awd-panel-fs-meta);
  color: var(--awd-accent-text);
  font-weight: 600;
}

/* Warning Dialog */
.warning-header {
  border-bottom: 2px solid var(--awd-warning);
}

.warning-title {
  color: var(--awd-warning-text);
}

.rollback-warning-content {
  padding: 10px;
}

.warning-text {
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text);
  margin-bottom: 12px;
  display: block;
}

.doc-tip-box {
  background-color: var(--awd-surface);
  border: 1px solid var(--awd-info);
  border-radius: var(--awd-radius-md);
  padding: 10px;
  display: flex;
  flex-direction: row;
  margin-bottom: 16px;
}

.doc-tip-icon {
  width: 18px;
  height: 18px;
  margin-right: 10px;
  flex-shrink: 0;
  color: var(--awd-warning-text);
}

.doc-tip-text {
  font-size: var(--awd-font-size-body);
  color: var(--awd-info-text);
  display: flex;
  flex-direction: column;
}

.doc-link-text {
  font-weight: 500;
  margin-top: 2px;
}

.rollback-preview {
  background-color: var(--awd-surface-2);
  padding: 8px;
  border-radius: var(--awd-radius-sm);
  border-left: 3px solid var(--awd-border-strong);
}

.preview-label {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text-2);
  margin-right: 4px;
}

.preview-content {
  font-size: var(--awd-panel-fs);
  color: var(--awd-text);
  font-style: italic;
}

.awd-btn-danger {
  background-color: var(--awd-danger);
  color: var(--awd-text-on-accent);
  border: none;
}

.awd-btn-danger:hover {
  background-color: var(--awd-danger);
}
/* PPT Config Styles */
.ppt-config-section {
  padding: 10px 0;
}

.section-title {
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text-2);
  margin-bottom: 12px;
  display: block;
}

.ppt-option-card {
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  padding: 16px;
  margin-bottom: 12px;
  cursor: pointer;
  transition: all 0.2s;
  background-color: var(--awd-surface);
}

.ppt-option-card:hover {
  border-color: var(--awd-info);
  background-color: var(--awd-surface);
}

.ppt-option-card.active {
  border-color: var(--awd-info);
  background-color: var(--awd-info-soft);
  box-shadow: var(--awd-shadow-sm);
}

.option-header {
  display: flex;
  align-items: center;
  margin-bottom: 8px;
}

.option-icon {
  width: 20px;
  height: 20px;
  margin-right: 12px;
  flex-shrink: 0;
  color: var(--awd-accent-text);
}

.option-name {
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-text);
  flex: 1;
}

.check-mark {
  color: var(--awd-info-text);
  font-weight: bold;
  font-size: var(--awd-font-size-title);
}

.option-desc {
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2);
  line-height: 1.5;
  padding-left: 32px; /* align with text start */
}

.warning-text {
  color: var(--awd-warning-text);
  font-weight: 500;
  display: block;
  margin-top: 4px;
}

/* 存档说明是次要信息：与上一句同色系但不抢，避免两行一样重 */
.rollback-archive-note {
  color: var(--awd-text-2);
  font-weight: 400;
  font-size: var(--awd-font-size-body);
}

.highlight-text {
  color: var(--awd-accent-text);
  font-weight: 500;
  display: block;
  margin-top: 4px;
}

.awd-btn-secondary {
    background-color: var(--awd-surface-2);
    color: var(--awd-text);
    border: 1px solid var(--awd-border);
}
.awd-btn-secondary:hover {
    background-color: var(--awd-surface-3);
}

/* 组件装完但没自动重发：贴在输入区上方的「继续」条 */
.chat-component-ready {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin: 0 12px 8px;
    padding: 8px 12px;
    background: var(--awd-surface);
    border: 1px solid var(--awd-border);
    border-radius: var(--awd-radius-dialog);
}

.ccr-text {
    font-size: var(--awd-font-size-body);
    color: var(--awd-text);
}

.chat-component-ready .cg-btn.disabled {
    opacity: 0.5;
    pointer-events: none;
}

/* 可选组件缺失弹窗（设计 §4.2） */
.chat-component-gate {
    position: absolute;
    inset: 0;
    background: var(--awd-overlay);
    display: flex;
    align-items: center;
    justify-content: center;
    z-index: 2000;
}

.cg-panel {
    width: 420px;
    max-width: 88%;
    background: var(--awd-surface);
    border: 1px solid var(--awd-border);
    border-radius: var(--awd-radius-dialog);
    box-shadow: var(--awd-shadow-lg);
    padding: 18px;
}

.cg-title {
    display: block;
    font-size: var(--awd-font-size-reading);
    font-weight: 600;
    color: var(--awd-text);
    margin-bottom: 10px;
}

.cg-installing-text {
    font-size: var(--awd-panel-fs);
    color: var(--awd-text-2);
}

.cg-actions {
    display: flex;
    gap: 10px;
    margin-top: 12px;
}

.cg-btn {
    padding: 7px 14px;
    border: 1px solid var(--awd-border-strong);
    border-radius: var(--awd-radius-dialog);
    font-size: var(--awd-font-size-body);
    color: var(--awd-text);
    cursor: pointer;
}

.cg-btn:hover {
    background: var(--awd-surface-2);
}

.cg-btn.primary {
    background: var(--awd-accent);
    color: var(--awd-text-on-accent);
    border-color: var(--awd-accent);
}

.cg-btn.primary:hover {
    background: var(--awd-accent-hover);
}

.official-image-retry-dialog {
    width: min(440px, calc(100vw - 32px));
}

.official-image-retry-body {
    display: block;
    font-size: var(--awd-font-size-body);
    line-height: 1.55;
    color: var(--awd-text);
    margin-bottom: 14px;
}

.official-image-retry-options {
    display: flex;
    flex-direction: column;
    gap: 8px;
}

.official-image-opt {
    appearance: none;
    -webkit-appearance: none;
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 2px;
    width: 100%;
    margin: 0;
    padding: 10px 12px;
    text-align: left;
    border: 1px solid var(--awd-border);
    border-radius: var(--awd-radius-md);
    background: var(--awd-surface);
    color: var(--awd-text);
    cursor: pointer;
    box-sizing: border-box;
    transition: border-color 0.15s ease, background-color 0.15s ease;
}

.official-image-opt::after {
    border: 0;
}

.official-image-opt:hover {
    border-color: var(--awd-accent);
    background: var(--awd-accent-wash);
}

.official-image-opt:focus-visible,
.official-image-cancel-btn:focus,
.official-image-cancel-btn:focus-visible {
    outline: var(--awd-focus-width, 2px) solid var(--awd-accent);
    outline-offset: var(--awd-focus-offset, 2px);
}

.official-image-opt-label {
    font-size: var(--awd-font-size-body);
    font-weight: 500;
    color: var(--awd-text);
    line-height: 1.4;
}

.official-image-opt-desc {
    font-size: var(--awd-panel-fs-meta);
    color: var(--awd-text-2);
    line-height: 1.45;
}

.official-image-cancel-btn {
    appearance: none;
    -webkit-appearance: none;
    font: inherit;
    margin: 0;
}

.official-image-cancel-btn::after {
    border: 0;
}

</style>
