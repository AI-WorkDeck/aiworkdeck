<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="file-tree" tabindex="0" @keydown="handleKeyDown" @mousedown="focusTree" @click.capture="focusTree">

    <!-- Modals -->
    <!-- 删除确认（单个/批量、软删/硬删）走应用内对话框 AwdDialog（showDeleteConfirmDialog
         方法里的 showDialog 调用），不再是这里内联的 awd-dialog-mask：这块以前只认 @tap，
         Esc 不关（BUG-10，v0.49.0 真机批次 I）。 -->

    <!-- 4. Manage Tags Modal -->
    <view v-awd-modal v-if="showTagEditDialog" class="awd-dialog-mask awd-scrim" @tap="showTagEditDialog = false">
      <view class="awd-dialog" @tap.stop>
        <view class="awd-dialog-header">
          <view class="header-row is-stacked">
            <text class="awd-dialog-title">{{ $t('fileTree.manageTags') }}</text>
            <text class="awd-dialog-subtitle">{{ targetFileForTags ? targetFileForTags.name : '' }}</text>
          </view>
        </view>
        <view class="awd-dialog-body" style="min-height: 200px;">
           <view class="form-group">
              <text class="form-label">{{ $t('fileTree.currentTags') }}</text>
              <view class="tags-container" style="display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; min-height: 32px;">
                  <view v-if="!targetFileForTags || !targetFileForTags.tags || targetFileForTags.tags.length === 0" class="empty-tags">
                     <text style="color: var(--awd-text-2); font-size: 13px;">{{ $t('fileTree.noTags') }}</text>
                  </view>
                  <TagChip
                    v-for="tag in (targetFileForTags ? targetFileForTags.tags : [])"
                    :key="tag.id"
                    :tag="tag"
                    :closable="true"
                    @close="handleRemoveTag(tag)"
                  />
              </view>
           </view>

           <view class="form-group">
              <text class="form-label">{{ $t('fileTree.addTag') }}</text>
              <TagSelector
                ref="tagSelector"
                :available-tags="projectTags"
                :existing-tag-ids="(targetFileForTags && targetFileForTags.tags) ? targetFileForTags.tags.map(t => t.id) : []"
                :project-id="projectId"
                inline
                @select="handleAddTag"
                @create="handleCreateNewTag"
                @manage="showTagManager = true"
              />
           </view>
        </view>
        <view class="awd-dialog-footer">
          <view class="awd-btn awd-btn-primary" @tap="finishTagEdit">{{ $t('fileTree.done') }}</view>
        </view>
      </view>
    </view>

    <!-- 5. Tag Manager (Global) -->
    <view v-awd-modal v-if="showTagManager" class="awd-dialog-mask awd-scrim" style="z-index: 3100;" @tap="showTagManager = false">
       <view @tap.stop>
          <TagManager :project-id="projectId" @close="showTagManager = false" />
       </view>
    </view>

    <!-- 6. Folder Selector Popup (Nested) -->
    <view v-awd-modal v-if="showFolderSelector" class="awd-dialog-mask awd-scrim" style="z-index: 3000;" @tap="showFolderSelector = false">
      <view class="awd-dialog" @tap.stop>
        <view class="awd-dialog-header">
          <view class="header-row">
            <text class="awd-dialog-title">{{ folderSelectorTitle }}</text>
            <view class="new-folder-btn" @tap="handleSelectorCreateFolder">
              <text class="btn-plus">+</text>
              <text>{{ $t('fileTree.newFolder') }}</text>
            </view>
          </view>
        </view>
        <view class="awd-dialog-body scrollable-body">
          <view
            class="folder-tree-item root"
            :class="{ active: tempSelectedParent === null }"
            @tap="selectTempParent(null)"
          >
            <view class="tree-expand-icon-wrapper" @tap.stop="toggleFolderSelectorExpand('root')">
              <svg class="tree-expand-svg" :class="{ 'is-open': folderSelectorExpanded['root'] !== false }" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M6 4l4 4-4 4" />
              </svg>
            </view>
            <view class="folder-icon-svg-wrap" :class="{ 'is-opened': folderSelectorExpanded['root'] !== false }" style="margin-right: 8px;">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />
              </svg>
            </view>
            <text class="folder-name">{{ $t('fileTree.rootDirectory') }}</text>
          </view>

          <view
            v-for="folder in folderTree"
            :key="folder.id"
            class="folder-tree-item"
            :class="{ active: tempSelectedParent === folder.id }"
            @tap="selectTempParent(folder.id)"
          >
            <view class="indent" :style="{ width: (folder.level * 20) + 'px' }"></view>
            <view class="tree-expand-icon-wrapper" @tap.stop="toggleFolderSelectorExpand(folder.id)">
              <svg class="tree-expand-svg" :class="{ 'is-open': folderSelectorExpanded[String(folder.id)] === true }" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M6 4l4 4-4 4" />
              </svg>
            </view>
            <view class="folder-icon-svg-wrap" :class="{ 'is-opened': folderSelectorExpanded[String(folder.id)] === true }">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />
              </svg>
            </view>
            <view v-if="renamingId === folder.id" class="rename-input-wrapper dialog-rename" @tap.stop>
              <input
                class="rename-input"
                :confirm-hold="true"
                :ignore-composition-event="false"
                v-model="tempRenameValue"
                :focus="true"
                @confirm="handleRenameConfirm"
                @blur="commitRename"
                @keydown.esc="!renameComposing && (renamingId = null)"
                @compositionstart="renameComposing = true"
                @compositionend="renameComposing = false"
              />
            </view>
            <text v-else class="folder-name">{{ folder.name }}</text>
          </view>
          <view v-if="folderTree.length === 0" class="empty-tip">{{ $t('fileTree.noOtherFolders') }}</view>
        </view>
        <view class="awd-dialog-footer">
          <view class="awd-btn awd-btn-secondary" @tap="showFolderSelector = false">{{ $t('fileTree.cancel') }}</view>
          <view class="awd-btn awd-btn-primary" @tap="confirmFolderSelection">{{ $t('fileTree.confirm') }}</view>
        </view>
      </view>
    </view>

    <ExplorerCreateMenu ref="createMenu" @select="onCreateMenuSelect" @close="createMenuOpen = false" />

    <!-- 右键上下文菜单：分组之间的分隔线由 CSS 按「非空组」画（.context-menu-group:empty 隐藏）；
         识别文字、其他两个子菜单悬停展开为侧边浮层，menu-aim 防斜移误关（同 ExplorerCreateMenu） -->
    <view
      v-if="contextMenu.visible"
      class="context-menu-mask"
      @tap="closeContextMenu"
      @contextmenu.prevent="closeContextMenu"
    >
      <view
        class="context-menu awd-float"
        role="menu"
        :style="{ left: contextMenu.x + 'px', top: contextMenu.y + 'px' }"
        @tap.stop
        @mousemove="onCtxPointerMove"
      >
        <view v-if="isContextMulti()" class="context-menu-header">
          <text class="context-menu-header-text">{{ $t('fileTree.selectedCount', { count: contextMenu.selectionIds.length }) }}</text>
        </view>
        <view class="context-menu-group">
          <view v-if="isContextMulti() && canCompareDocuments()" class="context-menu-item" @tap="startDocumentCompare">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M9 19V5M15 19V5" stroke-linecap="round" stroke-linejoin="round"/>
                <rect x="3" y="3" width="18" height="18" rx="2" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.compareDocuments') }}</text>
          </view>
          <view v-if="contextMenu.targetItem && !isContextMulti() && transcribeEnabled && isTranscribableMedia(contextMenu.targetItem)" class="context-menu-item" @tap="$emit('transcribe-audio', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M12 1a3 3 0 0 0-3 3v8a3 3 0 0 0 6 0V4a3 3 0 0 0-3-3z" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M19 10v2a7 7 0 0 1-14 0v-2" stroke-linecap="round" stroke-linejoin="round"/>
                <line x1="12" y1="19" x2="12" y2="23" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.transcribe') }}</text>
          </view>
          <!-- 识别文字（OCR，tutorial-series#155）：PDF 与图片，单选/多选均可；点开五项子菜单（后两项为保留版式 Word / 可搜索 PDF），
               执行交给宿主 onExplorerOcr（批量队列、进度与取消、云端告知、并排校对都在宿主） -->
          <view v-if="canOcrContext()" class="context-menu-item" :class="{ 'is-open': ctxSub === 'ocr' }" data-sub="ocr" aria-haspopup="menu" :aria-expanded="ctxSub === 'ocr' ? 'true' : 'false'" @tap="openCtxSub('ocr')" @mouseenter="openCtxSub('ocr')">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M4 7V5a1 1 0 0 1 1-1h2M17 4h2a1 1 0 0 1 1 1v2M20 17v2a1 1 0 0 1-1 1h-2M7 20H5a1 1 0 0 1-1-1v-2" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M8 9h8M12 9v7" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.ocrMenu') }}</text>
            <text class="context-menu-submenu-arrow" aria-hidden="true">›</text>
          </view>
          <!-- 加入 AI 对话（dev-board#794 K15 ②）：与拖到 AI 面板同一条路，
               文件夹同样受 10 个文件的上限约束（宿主 addDraggedFileToAiContext 判） -->
          <view v-if="contextMenu.targetItem" class="context-menu-item" @tap="handleContextAddToAi">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.addToAiChat') }}</text>
          </view>
          <!-- 存入团队 vault（dev-board#1895）：文档转成 Markdown 笔记；紧跟「加入 AI 对话」，排第 2 项（dev-board#2472）；AI 助手计划文件不支持存入知识库（dev-board#2117） -->
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder && isDesktopVault && !isAiAssistantItem(contextMenu.targetItem)" class="context-menu-item"
            @tap="$emit('save-to-vault', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2Z" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('vault.saveToVault') }}</text>
          </view>
        </view>
        <view class="context-menu-group">
          <view v-if="contextMenu.targetItem && !isContextMulti()" class="context-menu-item" @tap="handleRename(contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M11 4H4a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M18.5 2.5a2.121 2.121 0 0 1 3 3L12 15l-4 1 1-4 9.5-9.5z" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.rename') }}</text>
          </view>
          <view v-if="contextMenu.targetItem" class="context-menu-item" @tap="handleContextDuplicate">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <rect x="9" y="9" width="13" height="13" rx="2" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.duplicate') }}</text>
          </view>
          <view v-if="canMoveContext()" class="context-menu-item" @tap="handleContextMove">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M5 9l-3 3 3 3M9 5l3-3 3 3M15 19l-3 3-3-3M19 9l3 3-3 3M2 12h20M12 2v20" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.moveTo') }}</text>
          </view>
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder" class="context-menu-item" @tap="openTagEditDialog(contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M20.59 13.41l-7.17 7.17a2 2 0 0 1-2.83 0L2 12V2h10l8.59 8.59a2 2 0 0 1 0 2.82z" stroke-linecap="round" stroke-linejoin="round"/>
                <line x1="7" y1="7" x2="7.01" y2="7" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.manageTags') }}</text>
          </view>
        </view>
        <view class="context-menu-group">
          <!-- 事项（dev-board#900）：「添加事项…」交给宿主开工作台唯一的 TaskDialog（预置关联这份文件）；
               这份文件有未完成事项时多一项「查看事项 (N)」，宿主打开 rail 日程面板并按文件过滤 -->
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder" class="context-menu-item" @tap="$emit('add-task', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M5 4h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2Z" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M16 2v4" stroke-linecap="round"/>
                <path d="M8 2v4" stroke-linecap="round"/>
                <path d="M3 10h18" stroke-linecap="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('calendar.fileAddTask') }}</text>
          </view>
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder && openTaskCount(contextMenu.targetItem.id) > 0" class="context-menu-item" @tap="$emit('view-tasks', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M9 6h11M9 12h11M9 18h11" stroke-linecap="round"/>
                <path d="M4 6h.01M4 12h.01M4 18h.01" stroke-linecap="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('calendar.fileViewTasks', { count: openTaskCount(contextMenu.targetItem.id) }) }}</text>
          </view>
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder && !contextMenu.targetItem.readOnly && viewMode !== 'recycle' && !isAiAssistantItem(contextMenu.targetItem)" class="context-menu-item" @tap="handleFileClientAccess(contextMenu.targetItem)">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                <rect x="5" y="10" width="14" height="11" rx="2"/>
                <path d="M8 10V6a4 4 0 0 1 8 0v4" stroke-linecap="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.clientAccessTitle') }}</text>
          </view>
          <view v-if="aiBlockedOn() && contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder && !contextMenu.targetItem.readOnly && viewMode !== 'recycle'" class="context-menu-item" @tap="handleFileAiAccess(contextMenu.targetItem)">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z" stroke-linecap="round" stroke-linejoin="round"/>
                <path v-if="!contextMenu.targetItem.aiBlocked" d="M4 4l16 16" stroke-linecap="round"/>
                <circle v-else cx="12" cy="12" r="3"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t(contextMenu.targetItem.aiBlocked ? 'fileTree.aiAccessAllow' : 'fileTree.aiAccessBlock') }}</text>
          </view>
        </view>
        <view class="context-menu-group">
          <view v-if="canPrintContext()" class="context-menu-item" @tap="handleContextPrint">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M6 9V2h12v7M6 18H4a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2h-2" stroke-linecap="round" stroke-linejoin="round"/>
                <rect x="6" y="14" width="12" height="8" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.print') }}</text>
          </view>
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder && canShareFile" class="context-menu-item"
            @tap="$emit('share-file', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M22 2L11 13" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M22 2L15 22l-4-9-9-4z" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.sendFile') }}</text>
          </view>
          <view v-if="canConvertContextToPdf()" class="context-menu-item" @tap="handleContextConvertToPdf">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" stroke-linecap="round" stroke-linejoin="round"/>
                <polyline points="14 2 14 8 20 8" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M9 15h6" stroke-linecap="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.convertToPdf') }}</text>
          </view>
          <view v-if="canMergeContextToPdf()" class="context-menu-item" @tap="handleContextMergeToPdf">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2v-2" stroke-linecap="round" stroke-linejoin="round"/>
                <rect x="4" y="2" width="12" height="16" rx="2" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M8 10h4M10 8v4" stroke-linecap="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.mergeToPdf') }}</text>
          </view>
          <view v-if="canCompressContext()" class="context-menu-item" @tap="handleContextCompress">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M21 8v13H3V8M1 3h22v5H1zM10 12h4" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.compressToZip') }}</text>
          </view>
          <view v-if="canExtractContext()" class="context-menu-item" @tap="handleContextExtract">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M21 8v13H3V8M1 3h22v5H1z" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M12 11v7M9 15l3 3 3-3" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.extractHere') }}</text>
          </view>
        </view>
        <view class="context-menu-group">
          <view v-if="contextMenu.targetItem && !isContextMulti() && isDesktopShell" class="context-menu-item"
            @tap="$emit('reveal-file', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t(revealInFolderKey) }}</text>
          </view>
          <view v-if="contextMenu.targetItem && !isContextMulti() && !contextMenu.targetItem.isFolder" class="context-menu-item"
            @tap="$emit('file-history', contextMenu.targetItem); closeContextMenu()">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2" stroke-linecap="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.fileHistory') }}</text>
          </view>
          <!-- 其他（悬停展开）：不常用的放这里，主菜单保持短 -->
          <view v-if="contextMenu.targetItem && !isContextMulti()" class="context-menu-item" :class="{ 'is-open': ctxSub === 'more' }" data-sub="more" aria-haspopup="menu" :aria-expanded="ctxSub === 'more' ? 'true' : 'false'" @tap="openCtxSub('more')" @mouseenter="openCtxSub('more')">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <circle cx="5" cy="12" r="1"/><circle cx="12" cy="12" r="1"/><circle cx="19" cy="12" r="1"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.moreActions') }}</text>
            <text class="context-menu-submenu-arrow" aria-hidden="true">›</text>
          </view>
        </view>
        <view class="context-menu-group">
          <view v-if="contextMenu.targetItem" class="context-menu-item context-menu-item-danger" @tap="handleContextDelete">
            <view class="context-menu-icon" style="display: flex; align-items: center; justify-content: center;">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                <polyline points="3 6 5 6 21 6" stroke-linecap="round" stroke-linejoin="round"/>
                <path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2" stroke-linecap="round" stroke-linejoin="round"/>
              </svg>
            </view>
            <text class="context-menu-text">{{ $t('fileTree.delete') }}</text>
          </view>
        </view>
      </view>
      <view
        v-if="ctxSub"
        class="context-menu context-menu-flyout awd-float"
        role="menu"
        :style="{ left: ctxSubPos.x + 'px', top: ctxSubPos.y + 'px' }"
        @tap.stop
        @mouseenter="clearCtxAimTimer"
      >
        <template v-if="ctxSub === 'ocr'">
          <view class="context-menu-item" @tap="handleContextOcr('copy')">
            <text class="context-menu-text">{{ $t('fileTree.ocrCopy') }}</text>
          </view>
          <view class="context-menu-item" @tap="handleContextOcr('txt')">
            <text class="context-menu-text">{{ $t('fileTree.ocrExportTxt') }}</text>
          </view>
          <view class="context-menu-item" @tap="handleContextOcr('docx')">
            <text class="context-menu-text">{{ $t('fileTree.ocrExportDocx') }}</text>
          </view>
          <view class="context-menu-item" @tap="handleContextOcr('layoutDocx')">
            <text class="context-menu-text">{{ $t('fileTree.ocrExportLayoutDocx') }}</text>
          </view>
          <view class="context-menu-item" @tap="handleContextOcr('searchablePdf')">
            <text class="context-menu-text">{{ $t('fileTree.ocrSearchablePdf') }}</text>
          </view>
        </template>
        <template v-else>
          <view v-if="isDesktopShell && contextMenu.targetItem && !contextMenu.targetItem.isFolder" class="context-menu-item" @tap="handleContextCopyPath(false)">
            <text class="context-menu-text">{{ $t('fileTree.copyPath') }}</text>
          </view>
          <view v-if="contextMenu.targetItem" class="context-menu-item" @tap="handleContextCopyPath(true)">
            <text class="context-menu-text">{{ $t('fileTree.copyRelativePath') }}</text>
          </view>
        </template>
      </view>
    </view>
    <!-- 回收站里的右键菜单只给「还原 / 彻底删除」：对已删除的文件提供发送、加入对话、改标签等
         正常文件的操作既无意义又让人困惑（巡检 1202-0230） -->
    <view
      v-if="recycleMenu.visible"
      class="context-menu-mask"
      @tap="closeRecycleMenu"
      @contextmenu.prevent="closeRecycleMenu"
    >
      <view class="context-menu recycle-context-menu awd-float" role="menu" :style="{ left: recycleMenu.x + 'px', top: recycleMenu.y + 'px' }" @tap.stop>
        <view class="context-menu-group">
          <view class="context-menu-item" role="menuitem" @tap="onRecycleMenu('restore')">
            <text class="context-menu-text">{{ $t('fileTree.restore') }}</text>
          </view>
          <view class="context-menu-item context-menu-item-danger" role="menuitem" @tap="onRecycleMenu('delete')">
            <text class="context-menu-text">{{ $t('fileTree.hardDeleteTitle') }}</text>
          </view>
        </view>
      </view>
    </view>
    <view v-if="isTagView" class="tag-view-summary" aria-live="polite">
      <component :is="'button'" type="button" class="tag-view-back" @click.stop="setTagView(false)">
        <text aria-hidden="true">‹</text> {{ $t('files.tagViewFolders') }}
      </component>
      <text>{{ $t('files.tagViewFileCount', { count: displayFiles.length }, displayFiles.length) }}</text>
    </view>

    <view
      class="tree-content"
      :class="{ 'external-drag-over': externalDragActive || stagingDragOver, 'view-mode-recycle': viewMode === 'recycle', 'view-mode-tags': isTagView, 'has-tag-sidebar': enableTagView && viewMode !== 'recycle' }"
      @contextmenu.prevent="onBlankContextMenu"
      @mousedown="onMarqueeStart" @mousemove="onMarqueeMove" @mouseup="onMarqueeEnd" @tap="closeContextMenu"
      @dragenter="onTreeDragEnter" @dragover="onTreeDragOver" @dragleave="onTreeDragLeave" @drop="onTreeDrop"
    >
      <!-- Recycle Bin Header -->
      <view v-if="viewMode === 'recycle'" class="tree-toolbar" style="background: var(--awd-accent-soft); border-bottom: 1px solid var(--awd-surface-3); justify-content: space-between;">
         <svg class="recycle-glyph" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
           <path v-for="(d, gi) in ICONS.trash" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
         </svg>
         <text style="font-size: 12px; color: var(--awd-accent-text); display: flex; align-items: center; font-weight: 500;">{{ $t('fileTree.recycleBinCount', { count: recycleBin.length }) }}</text>
         <text class="action-btn recycle-back-btn" @tap="exitRecycleBin">{{ $t('fileTree.back') }}</text>
      </view>

      <!-- Sort Menu (Dropdown) -->
      <view v-if="showSortMenu" class="sort-menu-mask" @tap="showSortMenu = false">
         <view class="sort-menu awd-float" @tap.stop>
            <view class="sort-item" :class="{ active: sortMode === 'name' }" @tap="setSortMode('name')">
               <text>{{ $t('fileTree.sortName') }}</text>
               <text v-if="sortMode === 'name'">✓</text>
            </view>
            <view class="sort-item" :class="{ active: sortMode === 'date' }" @tap="setSortMode('date')">
               <text>{{ $t('fileTree.sortDate') }}</text>
               <text v-if="sortMode === 'date'">✓</text>
            </view>
            <view class="sort-item" :class="{ active: sortMode === 'type' }" @tap="setSortMode('type')">
               <text>{{ $t('fileTree.sortType') }}</text>
               <text v-if="sortMode === 'type'">✓</text>
            </view>
         </view>
      </view>

      <!-- X-S1：加载 / 失败 / 空三态用统一组件。加载失败不能落成「还没有文件」——文件明明在。 -->
      <AwdLoadingBlock v-if="loading && displayFiles.length === 0" class="tree-loading" :rows="6" :label="$t('fileTree.loading')" />
      <AwdInlineError v-else-if="loadError && displayFiles.length === 0" class="tree-load-error" :error="loadError" @retry="loadFiles" @refresh="loadFiles" />
      <view v-else-if="displayFiles.length === 0" class="tree-empty">
        <AwdEmptyState class="empty-content" :title="$t(viewMode === 'recycle' ? 'fileTree.recycleEmpty' : isTagView ? 'files.tagViewNoFiles' : 'fileTree.noFiles')" />
        <!-- Root Drop Zone for empty folders -->
        <!-- #ifdef H5 -->
        <view
          v-if="isAnyDragging || externalDragActive"
          class="root-drop-zone-empty"
          :class="{ 'drop-active': rootDropActive }"
          @dragover.prevent="onRootDragOver"
          @dragleave="onRootDragLeave"
          @drop.prevent="onRootDrop"
        >
          <text>{{ $t(externalDragActive ? 'fileTree.dropFilesToRoot' : 'fileTree.dropToRoot') }}</text>
        </view>
        <!-- #endif -->
      </view>
      <view v-else class="tree-list">
          <!-- 框选区域（H5） -->
          <view v-if="marquee.active" class="marquee" :style="marqueeStyle"></view>

          <!-- H5端使用HTML5拖拽API -->
          <!-- #ifdef H5 -->
          <template v-for="(item, index) in windowedDisplayFiles" :key="item.id">
          <view
            v-if="!item.__loadMore"
            class="tree-item"
            :class="{
              'tree-item-selected': selectedFileId === item.id,
              'tree-item-multi-selected': multiSelectedIds.includes(item.id),
              'tree-item-drop-target': dragOverIndex === index
            }"
          :data-file-id="item.id"
          :draggable="viewMode !== 'recycle'"
          @mouseenter="onItemPrimeDrag(item)"
          @mousedown="onItemPrimeDrag(item)"
          @tap="handleItemClick(item, $event)"
          @contextmenu.prevent.stop="handleContextMenu(item, $event)"
          @dragstart="handleDragStart($event, item, index)"
          @dragover.prevent="handleDragOver($event, index)"
          @drop="handleDrop($event, index)"
          @dragend="handleDragEnd"
        >
          <!-- Tag Strip (Vertical color bar on left) -->
          <view
            v-if="!item.isFolder && item.tags && item.tags.length"
            class="tag-strip"
            :style="getTagStripStyle(item.tags)"
          ></view>
          <view class="tree-item-content" :style="{ paddingLeft: getItemPadding(item) }">
            <view v-if="selectionMode" class="tree-checkbox" @tap.stop="toggleChecked(item)">
              <view
                class="checkbox-box"
                :class="{
                  checked: getCheckState(item) === 'checked',
                  indeterminate: getCheckState(item) === 'indeterminate'
                }"
              ></view>
            </view>
            <view v-if="item.isFolder && showTree" class="tree-expand-icon-wrapper" @tap.stop="toggleFolder(item.id)">
              <image
                :src="expandedFolders.has(item.id) ? '/static/down.png' : '/static/right.png'"
                class="tree-expand-icon-img"
                mode="aspectFit"
              />
            </view>
            <view v-else class="tree-expand-placeholder"></view>

            <!-- Icon Logic: Folder uses CSS, Files use SVG Component -->
            <view
              v-if="isTemplateFolder(item)"
              class="tree-item-icon-wrapper tree-template-folder-icon"
              :title="$t('files.templateFolderHint')"
            >
              <svg viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
                <path d="M3 6.5A1.5 1.5 0 0 1 4.5 5h4.6l1.8 2h8.6A1.5 1.5 0 0 1 21 8.5v9A1.5 1.5 0 0 1 19.5 19h-15A1.5 1.5 0 0 1 3 17.5v-11z" fill="#EFE6CF" stroke="#8A7340" stroke-width="1.2" />
                <path d="M9 11.2h6M12 11.2v5.3" stroke="#6B4E16" stroke-width="1.6" stroke-linecap="round" />
              </svg>
            </view>
            <image
              v-else-if="item.isFolder"
              class="tree-item-icon-img"
              :class="{ 'is-opened': expandedFolders.has(item.id) }"
              :src="expandedFolders.has(item.id) ? '/static/folder-opened.png' : '/static/folder-closed.png'"
              mode="aspectFit"
            />
            <view v-else class="tree-item-icon-wrapper">
               <FileTypeIcon :type="item.fileType" :active="selectedFileId === item.id" />
            </view>
            <view v-if="renamingId === item.id" class="rename-input-wrapper" @tap.stop @mousedown.stop>
              <input
                class="rename-input"
                :confirm-hold="true"
                :ignore-composition-event="false"
                v-model="tempRenameValue"
                @confirm="handleRenameConfirm"
                @blur="commitRename"
                :focus="true"
                @keydown.stop="handleRenameKeydown"
                @compositionstart="renameComposing = true"
                @compositionend="renameComposing = false"
              />
            </view>
            <text v-else class="tree-item-name">
               {{ displayName(item) }}
               <text v-if="!item.isFolder && refCounts[item.id] > 0" class="tree-item-ref-count">
                 {{ $t('fileTree.referencedCount', { count: refCounts[item.id] }) }}
               </text>
            </text>
            <text v-if="isTagView && renamingId !== item.id" class="tag-file-location" :title="tagFileLocation(item)">{{ tagFileLocation(item) }}</text>
            <text
              v-if="aiBlockedOn() && !item.isFolder && item.aiBlocked && viewMode !== 'recycle'"
              class="tree-item-due"
              :title="$t('fileTree.aiAccessRefusal')"
            >{{ $t('fileTree.aiAccessBadge') }}</text>
            <!-- C12：仅在本机（未共享）/ 仅在同事的电脑上 -->
            <text
              v-if="!item.isFolder && viewMode !== 'recycle' && localOnlyByFileId[item.id]"
              class="tree-item-due is-local-only"
              :title="localOnlyTip(item)"
            >{{ localOnlyLabel(item) }}</text>
            <!-- 最近到期徽标（dev-board#900）：这份文件未完成事项里最早的那条 -->
            <text
              v-if="!item.isFolder && renamingId !== item.id && viewMode !== 'recycle' && fileDueIndex[item.id] && fileDueIndex[item.id].text"
              class="tree-item-due"
              :class="'is-' + fileDueIndex[item.id].kind"
              :title="fileDueIndex[item.id].title"
            >{{ fileDueIndex[item.id].text }}</text>
            <!-- 外部 Agent 待审修订角标（MCP propose_revision） -->
            <text
              v-if="!item.isFolder && renamingId !== item.id && viewMode !== 'recycle' && pendingRevisionCounts[item.id]"
              class="tree-item-due is-soon"
              :title="$t('revision.bannerCount', { count: pendingRevisionCounts[item.id] })"
            >{{ pendingRevisionCounts[item.id] }}</text>
            <view v-if="viewMode === 'recycle'" class="tree-item-actions" @tap.stop>
                <view
                  class="action-btn icon-btn"
                  :title="$t('fileTree.restore')"
                  @tap="restoreFile(item)"
                  @mouseenter="hoverRestore = { ...hoverRestore, [item.id]: true }"
                  @mouseleave="hoverRestore = { ...hoverRestore, [item.id]: false }"
                >
                  <image
                    :src="hoverRestore[item.id] ? '/static/restore.png' : '/static/restore_unselected.png'"
                    class="action-icon"
                    mode="aspectFit"
                  />
                </view>
                <view
                  class="action-btn icon-btn"
                  :title="$t('fileTree.hardDeleteTitle')"
                  @tap="permDeleteFile(item)"
                  @mouseenter="hoverPermDelete = { ...hoverPermDelete, [item.id]: true }"
                  @mouseleave="hoverPermDelete = { ...hoverPermDelete, [item.id]: false }"
                >
                  <image
                    :src="hoverPermDelete[item.id] ? '/static/permnently_delete.png' : '/static/permnently_delete_unselected.png'"
                    class="action-icon"
                    mode="aspectFit"
                  />
                </view>

            </view>
          </view>
        </view>
        <!-- 窗口化「展开更多」占位行（dev-board#107 单元 F3）：文件夹子项超过 100 时，
             其余项先不挂进 DOM，点这一行一次性多渲染 200 项。 -->
        <view v-else class="tree-item tree-item-load-more" @tap="revealMore(item.parentId)">
          <view class="tree-item-content" :style="{ paddingLeft: getItemPadding(item) }">
            <view class="tree-expand-placeholder"></view>
            <text class="tree-item-load-more-text">{{ $t('fileTree.loadMoreItems', { count: item.remaining }) }}</text>
          </view>
        </view>
        </template>
        <!-- #endif -->
        <!-- 非H5端使用触摸事件 -->
        <!-- #ifndef H5 -->
        <template v-for="(item, index) in windowedDisplayFiles" :key="item.id">
        <view
          v-if="!item.__loadMore"
          class="tree-item"
          :class="{
            'tree-item-selected': selectedFileId === item.id,
            'tree-item-multi-selected': multiSelectedIds.includes(item.id),
            'tree-item-dragging': draggingIndex === index
          }"
          :data-file-id="item.id"
          @tap="handleItemClick(item, $event)"
          @contextmenu.prevent.stop="handleContextMenu(item, $event)"
          @touchstart="handleTouchStart($event, index)"
          @touchmove="handleTouchMove($event, index)"
          @touchend="handleTouchEnd($event, index)"
        >
          <!-- Tag Strip (Vertical color bar on left) -->
          <view
            v-if="!item.isFolder && item.tags && item.tags.length"
            class="tag-strip"
            :style="getTagStripStyle(item.tags)"
          ></view>
          <view class="tree-item-content" :style="{ paddingLeft: getItemPadding(item) }">
            <view v-if="selectionMode" class="tree-checkbox" @tap.stop="toggleChecked(item)">
              <view
                class="checkbox-box"
                :class="{
                  checked: getCheckState(item) === 'checked',
                  indeterminate: getCheckState(item) === 'indeterminate'
                }"
              ></view>
            </view>
            <view v-if="item.isFolder && showTree" class="tree-expand-icon-wrapper" @tap.stop="toggleFolder(item.id)">
              <image
                :src="expandedFolders.has(item.id) ? '/static/down.png' : '/static/right.png'"
                class="tree-expand-icon-img"
                mode="aspectFit"
              />
            </view>
            <view v-else class="tree-expand-placeholder"></view>

             <!-- Icon Logic: Folder uses CSS, Files use SVG Component -->
            <view
              v-if="isTemplateFolder(item)"
              class="tree-item-icon-wrapper tree-template-folder-icon"
              :title="$t('files.templateFolderHint')"
            >
              <svg viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">
                <path d="M3 6.5A1.5 1.5 0 0 1 4.5 5h4.6l1.8 2h8.6A1.5 1.5 0 0 1 21 8.5v9A1.5 1.5 0 0 1 19.5 19h-15A1.5 1.5 0 0 1 3 17.5v-11z" fill="#EFE6CF" stroke="#8A7340" stroke-width="1.2" />
                <path d="M9 11.2h6M12 11.2v5.3" stroke="#6B4E16" stroke-width="1.6" stroke-linecap="round" />
              </svg>
            </view>
            <image
              v-else-if="item.isFolder"
              class="tree-item-icon-img"
              :class="{ 'is-opened': expandedFolders.has(item.id) }"
              :src="expandedFolders.has(item.id) ? '/static/folder-opened.png' : '/static/folder-closed.png'"
              mode="aspectFit"
            />
            <view v-else class="tree-item-icon-wrapper">
               <FileTypeIcon :type="item.fileType" :active="selectedFileId === item.id" />
            </view>
            <view v-if="renamingId === item.id" class="rename-input-wrapper" @tap.stop @mousedown.stop>
              <input
                class="rename-input"
                :confirm-hold="true"
                :ignore-composition-event="false"
                v-model="tempRenameValue"
                @confirm="handleRenameConfirm"
                @blur="commitRename"
                :focus="true"
                @keydown.stop="handleRenameKeydown"
                @compositionstart="renameComposing = true"
                @compositionend="renameComposing = false"
              />
            </view>
            <text v-else class="tree-item-name">
               {{ displayName(item) }}
               <text v-if="!item.isFolder && refCounts[item.id] > 0" class="tree-item-ref-count">
                 {{ $t('fileTree.referencedCount', { count: refCounts[item.id] }) }}
               </text>
            </text>
            <text v-if="isTagView && renamingId !== item.id" class="tag-file-location" :title="tagFileLocation(item)">{{ tagFileLocation(item) }}</text>
            <text
              v-if="aiBlockedOn() && !item.isFolder && item.aiBlocked && viewMode !== 'recycle'"
              class="tree-item-due"
              :title="$t('fileTree.aiAccessRefusal')"
            >{{ $t('fileTree.aiAccessBadge') }}</text>
            <!-- C12：仅在本机（未共享）/ 仅在同事的电脑上 -->
            <text
              v-if="!item.isFolder && viewMode !== 'recycle' && localOnlyByFileId[item.id]"
              class="tree-item-due is-local-only"
              :title="localOnlyTip(item)"
            >{{ localOnlyLabel(item) }}</text>
            <!-- 最近到期徽标（dev-board#900）：这份文件未完成事项里最早的那条 -->
            <text
              v-if="!item.isFolder && renamingId !== item.id && viewMode !== 'recycle' && fileDueIndex[item.id] && fileDueIndex[item.id].text"
              class="tree-item-due"
              :class="'is-' + fileDueIndex[item.id].kind"
              :title="fileDueIndex[item.id].title"
            >{{ fileDueIndex[item.id].text }}</text>
            <!-- 外部 Agent 待审修订角标（MCP propose_revision） -->
            <text
              v-if="!item.isFolder && renamingId !== item.id && viewMode !== 'recycle' && pendingRevisionCounts[item.id]"
              class="tree-item-due is-soon"
              :title="$t('revision.bannerCount', { count: pendingRevisionCounts[item.id] })"
            >{{ pendingRevisionCounts[item.id] }}</text>
            <view v-if="viewMode === 'recycle'" class="tree-item-actions" @tap.stop>
                              <view
                  class="action-btn icon-btn"
                  :title="$t('fileTree.restore')"
                  @tap="restoreFile(item)"
                  @mouseenter="hoverRestore = { ...hoverRestore, [item.id]: true }"
                  @mouseleave="hoverRestore = { ...hoverRestore, [item.id]: false }"
                >
                  <image
                    :src="hoverRestore[item.id] ? '/static/restore.png' : '/static/restore_unselected.png'"
                    class="action-icon"
                    mode="aspectFit"
                  />
                </view>
                <view
                  class="action-btn icon-btn"
                  :title="$t('fileTree.hardDeleteTitle')"
                  @tap="permDeleteFile(item)"
                  @mouseenter="hoverPermDelete = { ...hoverPermDelete, [item.id]: true }"
                  @mouseleave="hoverPermDelete = { ...hoverPermDelete, [item.id]: false }"
                >
                  <image
                    :src="hoverPermDelete[item.id] ? '/static/permnently_delete.png' : '/static/permnently_delete_unselected.png'"
                    class="action-icon"
                    mode="aspectFit"
                  />
                </view>

            </view>
          </view>
        </view>
        <!-- 窗口化「展开更多」占位行，非 H5 端同理（见上方 H5 分支的说明） -->
        <view v-else class="tree-item tree-item-load-more" @tap="revealMore(item.parentId)">
          <view class="tree-item-content" :style="{ paddingLeft: getItemPadding(item) }">
            <view class="tree-expand-placeholder"></view>
            <text class="tree-item-load-more-text">{{ $t('fileTree.loadMoreItems', { count: item.remaining }) }}</text>
          </view>
        </view>
        </template>
        <!-- #endif -->

        <!-- Root Drop Zone: 拖拽到此区域可移动到根目录 -->
        <!-- #ifdef H5 -->
        <view
          v-if="isAnyDragging || externalDragActive"
          class="root-drop-zone"
          :class="{ 'drop-active': rootDropActive }"
          @dragover.prevent="onRootDragOver"
          @dragleave="onRootDragLeave"
          @drop.prevent="onRootDrop"
        >
          <text>{{ $t(externalDragActive ? 'fileTree.dropFilesToRoot' : 'fileTree.dropToRoot') }}</text>
        </view>
        <!-- #endif -->
      </view> <!-- Close tree-list -->

      <TagFilter
        :key="projectId"
        v-if="enableTagView && viewMode !== 'recycle'"
        class="file-tag-sidebar"
        @mousedown.stop
        @contextmenu.stop
        sidebar
        :browsing="isTagView"
        :tags="projectTags"
        :model-value="selectedTagIds"
        :counts="tagFileCounts"
        :loading="tagsLoading"
        :error="tagsError"
        @update:model-value="setTagFilter"
        @browse-all="showAllTaggedFiles"
        @retry="refreshProjectTags"
      />
    </view> <!-- Close tree-content -->

    <!-- 文档对比按钮（选中 2 个文档时显示） -->
    <view v-if="canCompareDocuments()" class="compare-bar">
      <view class="compare-bar-content">
        <text class="compare-bar-text">{{ $t('fileTree.twoDocsSelected') }}</text>
        <button class="btn-compare" @tap="startDocumentCompare">
          <svg class="compare-icon" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
            <path v-for="(d, gi) in ICONS.compare" :key="gi" :d="d" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
          <text>{{ $t('fileTree.compareDocsBtn') }}</text>
        </button>
      </view>
    </view>

    <!-- 底部工具栏 -->
    <view v-if="showFooterActions" class="tree-footer">
       <view class="footer-row">
        <button class="btn-new-folder" @tap="handleCreateFolder()">
          {{ $t('fileTree.newFolder') }}
        </button>
        <button class="btn-new-word" data-create-trigger @click.stop="openCreateMenu">
          {{ $t('fileTree.newItem') }}
        </button>
      </view>
    </view>

    <!-- Recycle Bin Dialog -->
    <view v-if="showRecycleBin" class="form-dialog-mask awd-scrim" @tap="showRecycleBin = false">
      <view class="form-dialog-modal" @tap.stop>
         <view class="form-dialog-header">
           <text class="form-dialog-title">{{ $t('fileTree.recycleBin') }}</text>
         </view>
         <view class="form-dialog-body" style="max-height: 300px; overflow-y: auto;">
            <view v-if="recycleBin.length === 0" class="tree-empty">{{ $t('fileTree.recycleBinEmpty') }}</view>
            <view v-else v-for="f in recycleBin" :key="f.id" style="display: flex; justify-content: space-between; padding: 10px; border-bottom: 1px solid #eee;">
               <text>{{ f.name }}</text>
               <view style="display: flex; gap: 10px;">
                  <text @tap="restoreFile(f)" style="color: blue; cursor: pointer;">{{ $t('fileTree.restore') }}</text>
                  <text @tap="permDeleteFile(f)" style="color: red; cursor: pointer;">{{ $t('fileTree.hardDeleteTitle') }}</text>
               </view>
            </view>
         </view>
      </view>
    </view>



    <!-- 重命名对话框 -->
    <view v-if="showRenameDialog" class="dialog-overlay awd-scrim" @tap="showRenameDialog = false">
      <view class="dialog-content" @tap.stop>
        <view class="dialog-header">
          <text class="dialog-title">{{ $t('fileTree.rename') }}</text>
        </view>
        <view class="dialog-body">
          <input
            v-model="renameValue"
            class="dialog-input"
            :placeholder="$t('fileTree.newNamePlaceholder')"
            @confirm="handleConfirmRename"
          />
        </view>
        <view class="dialog-footer">
          <button class="dialog-btn dialog-btn-default" @tap="showRenameDialog = false">{{ $t('fileTree.cancel') }}</button>
          <button class="dialog-btn dialog-btn-primary" @tap="handleConfirmRename">{{ $t('fileTree.confirm') }}</button>
        </view>
      </view>
    </view>
  </view>
</template>

<script>
import { onServerRecovered } from '@/services/maintenance.js'
import { errorText } from '@/utils/errorToast.js'
import { subscribeLocalProjectFileChanges, getProjectFiles, createFolder, createFile, renameFile, deleteFile, deleteFilePerm, getFilePermDiskPaths, restoreFile as restoreFileApi, getRecycleBinFiles, moveFile, batchDeleteFiles, batchMoveFiles, batchCopyFiles, getContributedTemplates, createFileFromContributedTemplate, importLocalFile, getProjectFileAccess, updateProjectFileAccess, convertFileToPdf, mergeFilesToPdf, getMergePdfProgress, fetchPrintablePdf, compressFilesToZip, extractArchive, getFileLocalPath, getApiBaseUrl } from '@/services/api.js'
import { getAuthHeaders } from '@/utils/auth.js'
import { host, isDesktopHost } from '@/services/host.js'
import { showDialog } from '@/utils/dialog.js'
import { aiBlockedFeatureOn, askGuessedFiles, changeAiAccess, loadAiBlockedFeature } from '@/utils/aiAccess.js'
import { findTopmostDeletedAncestor, summarizeDeleteResults, collapseToTopmostSelected, computeDisplayFiles, collectSubtreeIds } from '@/utils/fileTreeRecycle.js'
import { groupByParent, buildTreeFromGroups } from '@/utils/fileTreeBuild.js'
import { evidenceRefCounts } from '@/services/api.js'
import { createRefCountsFetcher } from '@/utils/fileTreeRefCounts.js'
import { warmDragImage, applyDragImage } from '@/utils/dragImage.js'
import { readArchiveEntryDrag, isArchiveEntryDrag } from '@/utils/archiveEntryDrag.js'
import { importArchiveEntry } from '@/services/api.js'
import { getCloudLocalOnly } from '@/services/api.js'
import { nativeEvent, nativeDataTransfer, isExternalFileDrag, compatibleDropEffect, claimExternalDrop, captureDroppedFiles, importDroppedFile, savedUnderAnotherName } from '@/utils/fileTreeExternalDrop.js'
import { prefetchLocalFilePath, startExternalFileDrag, clearLocalPathCache } from '@/utils/fileLocalDrag.js'
import { isTranscribableMedia as isTranscribableMediaItem } from '@/utils/audioAttachment.js'
import { t as t$ } from '@/i18n'
import { canConvertItemToPdf, canMergeItemsToPdf, pdfConversionRecoveryOptions, pdfDoneTitle, builtInPdfFallbackTarget, trackMergeProgress } from '@/utils/fileTreePdfActions.js'
import { canPrintItem, canExtractItem, canMoveItems, canCompressItems, isAiAssistantFileItem, printPdfBlob } from '@/utils/fileTreeExtraActions.js'
import { isWithinSubmenuAim } from '@/utils/menuAim.js'
import { copyToClipboard } from '@/utils/chatClipboard.js'
import { canOcrItems } from '@/utils/explorerOcr.js'
import FileTypeIcon from '@/components/FileTypeIcon.vue'
import ExplorerCreateMenu from '@/components/ExplorerCreateMenu.vue'
import TagChip from '@/components/TagChip.vue'
import TagFilter from '@/components/TagFilter.vue'
import TagSelector from '@/components/TagSelector.vue'
import TagManager from '@/components/TagManager.vue'
import { taskStore, loadProjectTasks, noteLinkedFilesChanged } from '@/utils/taskStore.js'
import { pendingRevisionsOf, startRevisionRefresh } from '@/utils/pendingRevisionStore.js'
import { countsByFile } from '@/utils/pendingRevision.js'
import { isDone, dueBadge, compareDue, taskFileIds } from '@/components/calendar/taskUtils.js'
import { ICONS } from '@/config/icons.js'
import { revealInFolderKey } from '@/utils/windowChrome.js'
import {
  getProjectTags,
  addTagToFile,
  removeTagFromFile,
  createTag
} from '@/services/api.js'

// 空白区落根的最小拖动位移（dev-board#989）
const DRAG_MOVE_THRESHOLD_PX = 8

// 按项目缓存最近一次加载的文件树快照与展开态（dev-board#1427）：
// 从其他页面/面板切回工作台或收起再展开侧栏导致 FileTree 重新挂载时，首帧直接从内存快照恢复展示，
// 后台静默重拉对齐（Stale-While-Revalidate），消除切回界面时闪现「加载中…」并丢失目录展开态的问题。
const projectFileTreeSnapshotCache = new Map()

// 移动接口失败时会在服务端把 parentId 回滚再照常返回成功（物理文件被占用，常见于
// Windows 上文件正被 Word/编辑器打开，见 ProjectFileService.moveSingleFileWithPhysical）——
// 前端只能靠比对响应里的 parentId 与本次请求的目标 parentId 识别"其实没移成"。
// 根目录用 null 表示，但请求参数和响应字段可能是 string/number，这里统一转字符串再比较。
function parentIdsEqual(a, b) {
  const norm = (v) => (v === null || v === undefined || v === '') ? null : String(v)
  return norm(a) === norm(b)
}

export default {
  name: 'FileTree',
  components: {
    ExplorerCreateMenu,
    FileTypeIcon,
    TagChip,
    TagFilter,
    TagSelector,
    TagManager
  },
  props: {
    projectId: {
      type: [Number, String],
      required: true
    },
    enableTagView: { type: Boolean, default: false },
    // 宿主监听了 file-export-pdf 才开：没有内置引擎可走的宿主（文件选择器）照旧弹失败说明（dev-board#2608）。
    builtInPdfExport: { type: Boolean, default: false },
    // 仅已确认的本机文件夹项目订阅磁盘变化；托管项目和文件选择器默认不订阅。
    watchLocalFiles: {
      type: Boolean,
      default: false
    },
    parentId: {
      type: Number,
      default: null
    },
    // 批量选择模式：由父组件控制（默认关闭）
    selectionMode: {
      type: Boolean,
      default: false
    },
    // 是否展示底部“新建”操作区（默认展示；在 IDE 风格页面由父组件放到头部工具栏）
    showFooterActions: {
      type: Boolean,
      default: true
    },
    hiddenFileIds: {
      type: Array,
      default: () => []
    },
    // 右键「转写」项的可见性：随会议录音 skill 的启用状态（父组件传 meetingRecorderEnabled）
    transcribeEnabled: {
      type: Boolean,
      default: false
    },
    // 移入回收站之前由工作台把这些文件的已打开编辑器落盘（dev-board#2024）。
    // 收到将被删除的 id（含文件夹子孙），返回没能落盘的文件名；非空则不删。
    beforeSoftDelete: {
      type: Function,
      default: null
    }
  },
  data() {
    return {
      files: [],
      fileLoadRequest: 0,
      // C12：fileId → {mine, sharedBy}，来自 /api/cloud/projects/{id}/local-only
      localOnlyByFileId: {},
      fileAccessRequest: 0,
      fileAccessBusy: false,
      loading: false,
      // X-S1：最近一次加载失败（且没有可展示的文件）时的错误；成功即清空
      loadError: null,
      selectedFileId: null,
      showRenameDialog: false,
      creatingItem: false,
      createMenuOpen: false,
      createMenuParentId: null,
      renameValue: '',
      renamingFile: null,
      // 拖拽相关
      draggingIndex: -1,
      dragStartY: 0,
      dragCurrentY: 0,
      isDragging: false,
      dragOverIndex: -1, // H5拖拽悬停索引
      draggedIndex: -1, // H5拖拽源索引（仅用于"是不是原地放下"的快速判断，实际
                         // 移动谁必须靠下面的 draggedFileId 重新按 id 查，见 handleDrop）
      dragSequence: 0,
      draggedFileIds: [], // Snapshot the full selection for this drag, including checkbox selection.
      draggedFileId: null, // H5拖拽源文件 id：dragstart 时记下，drop 时按 id（而不是
                            // 下标）在（可能已经因为后台重载而重排过的）displayFiles
                            // 里重新定位，防止把并发上传触发的 loadFiles() 期间
                            // 挪了位置的另一个文件当成拖拽源移走
      // 树形结构相关
      allFiles: [], // 完整文件树
      expandedFolders: new Set(), // 展开的文件夹ID集合
      showTree: true, // 是否显示完整树形结构（默认false，只显示当前文件夹）
      // 窗口化渲染（dev-board#107 单元 F3）：文件夹 id -> 当前渲染的子项上限，
      // 缺省 WINDOW_PAGE_SIZE；点「展开更多」一次加 WINDOW_PAGE_SIZE。
      // 不引入虚拟列表，只是把渲染节点数从「整个子树」封顶到「已展开量」。
      revealCounts: {},
      // 「被引用 N 次」角标（dev-board#107 单元 F3）：文件 id -> 引用计数，
      // 树刷新后对当前渲染的文件 id 批量拉取，接口不存在/出错时静默不显示角标。
      refCounts: {},
      // 批量选择（勾选/框选）
      checkedMap: {}, // { [id]: true }
      pendingBatchAction: null, // 'move'|'cut'|'copy'
      contextActionIds: null, // 右键「移动到…」的对象；为空时批量操作读勾选
      batchTargetParentId: null,
      // 框选状态（H5）
      marquee: {
        active: false,
        startX: 0,
        startY: 0,
        x: 0,
        y: 0,
        w: 0,
        h: 0
      },
      showFolderSelector: false,
      tempSelectedParent: null, // 临时选中的父文件夹（用于文件夹选择器）
      // 文件夹选择器展开状态（id -> bool），默认 true
      folderSelectorExpanded: {},

      // New Features State
      rootDropActive: false,
      // 外部（Finder/资源管理器/微信）文件正拖在树上：根投放区据此出现、容器点亮（dev-board#363）
      externalDragActive: false,
      // 暂存区文件拖过树时点亮容器（与外部文件拖入同一样式类，dev-board#974）；
      // 树内文件拖到空白区时也用它（dev-board#989）。
      // 不复用 externalDragActive：那个还决定根投放区显示「导入」文案。
      stagingDragOver: false,
      // 本次应用内拖拽的起点 {x, y}（dragstart 的原生事件坐标）。空白区落根前按位移
      // 判误拖（dev-board#916：2px 微拖也会形成完整的 drag-drop，dev-board#989）。
      dragStartPoint: null,
      activeFolderId: null,
      lastClickTime: 0,
      lastClickItemId: null,
      recycleBin: [],
      showRecycleBin: false,
      viewMode: 'files', // 'files' | 'recycle'
      renamingId: null,
      renameComposing: false,
      keyboardDeletePending: false,
      tempRenameValue: '',

      // Sort
      sortMode: 'name', // 'name' | 'date' | 'type'
      sortOrder: 'asc', // 'asc' | 'desc'
      showSortMenu: false,


      // Delete Confirmation：这几个只是待确认的删除意图状态，确认框本身走 AwdDialog
      // （showDeleteConfirmDialog），不再有本地的弹窗开关
      deleteTargetItem: null, // The item being deleted
      deleteMode: 'soft', // 'soft' | 'hard'
      deleteIsBatch: false,
      deleteBatchIds: [],
      // Hover states for Recycle Bin icons
      hoverRestore: {}, // { [fileId]: boolean }
      hoverPermDelete: {},

      // Cmd/Ctrl 多选支持
      multiSelectedIds: [], // 多选的文件 ID 数组

      // 右键菜单状态
      ctxSub: null, // 右键子菜单浮层：'ocr' | 'more' | null
      ctxSubPos: { x: 0, y: 0 },
      ctxSubSide: 'right',
      contextMenu: {
        visible: false,
        x: 0,
        y: 0,
        targetItem: null,
        selectionIds: []
      },
      recycleMenu: { visible: false, x: 0, y: 0, item: null, selectionIds: [] },
      // Global Drag Support
      isAnyDragging: false,

      // Tag Management
      showTagManager: false,
      showTagEditDialog: false,
      projectTags: [],
      tagView: false,
      tagFolderScrollTop: 0,
      selectedTagIds: [],
      tagsLoading: false,
      tagsError: '',
      tagsRequest: 0,
      targetFileForTags: null,
      editingFileId: null // ID of file currently editing tags for
    }

  },
  computed: {
    // 复制与移动共用「选择文件夹」弹窗：标题写明是哪个动作、几项（巡检 1202-2130）
    folderSelectorTitle() {
      const action = this.pendingBatchAction
      if (action !== 'copy' && action !== 'move') return this.$t('fileTree.selectFolder')
      const count = (this.contextActionIds || this.normalizedCheckedIds()).length
      return this.$t(action === 'copy' ? 'fileTree.copyToTitle' : 'fileTree.moveToTitle', { count })
    },
    // 在访达 / 资源管理器中显示：按平台切文案（Windows 叫资源管理器）
    revealInFolderKey() {
      return revealInFolderKey()
    },
    ICONS() { return ICONS },
    /**
     * 文件 id → 最近到期的未完成事项徽标 { text, kind, title, count }（dev-board#900）。
     * 按项目事项清单一次性建索引（O(事项数 × 关联文件数)），每行渲染只查表——
     * 文件树几百个节点时逐行调 tasksForFile 会变成 O(节点 × 事项)。
     * 数据是 taskStore 的响应式缓存，事项增删改后自动重算。
     */
    pendingRevisionCounts() {
      return countsByFile(pendingRevisionsOf(this.projectId))
    },
    fileDueIndex() {
      const entry = taskStore.byProject[String(this.projectId)]
      const list = (entry && entry.list) || []
      const best = {}
      const counts = {}
      for (const t of list) {
        if (!t || isDone(t)) continue
        for (const id of taskFileIds(t)) {
          counts[id] = (counts[id] || 0) + 1
          if (!t.dueDate) continue
          if (!best[id] || compareDue(t, best[id]) < 0) best[id] = t
        }
      }
      const out = {}
      const tr = (k, p) => this.$t(k, p)
      for (const id of Object.keys(counts)) {
        const t = best[id]
        const badge = t ? dueBadge(t, tr) : null
        if (!badge || !badge.text) {
          // 有未完成事项但都没日期：不画徽标，但右键「查看事项 (N)」仍要计数
          out[id] = { text: '', kind: '', title: '', count: counts[id] }
          continue
        }
        out[id] = {
          text: badge.text,
          kind: badge.kind,
          title: t.title + ' · ' + badge.text + (badge.time ? ' ' + badge.time : ''),
          count: counts[id],
        }
      }
      return out
    },
    isDesktopShell() {
      return !!(host.fs && host.fs.showItemInFolder)
    },
    // 桌面壳：彻底删除把磁盘上的文件送进系统废纸篓而不是直接删掉（dev-board#1051）。
    // 本机文件夹项目的文件就是律师自己文件夹里的真文件，直接删找不回来。
    trashesToSystem() {
      return this.isDesktopShell && !!(host.fs && host.fs.trashItems)
    },
    // 「发送…」只在桌面壳且壳版本带 shareFile 时出现（dev-board#382）
    canShareFile() {
      return !!(host.fs && host.fs.shareFile)
    },
    // vault 是本机文件夹，只在桌面端有（后端 /api/vault 仅单机模式开放）
    isDesktopVault() {
      return isDesktopHost()
    },
    sortLabel() {
      const map = { name: this.$t('fileTree.sortName'), date: this.$t('fileTree.sortModifiedTime'), type: this.$t('fileTree.sortType') }
      return map[this.sortMode] || this.$t('fileTree.sortLabelDefault')
    },
    // 全量文件按 id 建 Map（O(N) 一次构建），供 getItemPadding 等高频路径 O(1) 反查父节点，
    // 避免 30,000 文件项目在每行渲染时跑 allFiles.find 退化成 O(渲染行数 × N)。
    allFilesById() {
      const map = new Map()
      for (const f of (this.allFiles || [])) {
        if (f && f.id != null) map.set(f.id, f)
      }
      return map
    },
    isTagView() {
      return this.enableTagView && this.tagView && this.viewMode !== 'recycle'
    },
    taggedFiles() {
      // Traverse collapsed folders without changing the user's folder expansion state.
      const files = this.buildTreeView(this.allFiles, this.parentId, true)
      return computeDisplayFiles({ files, viewMode: 'files', recycleBin: this.recycleBin, hiddenFileIds: this.hiddenFileIds })
        .filter(file => !file.isFolder && file.tags?.length)
    },
    tagFileCounts() {
      const counts = {}
      for (const file of this.taggedFiles) {
        for (const id of new Set(file.tags.map(tag => String(tag.id)))) counts[id] = (counts[id] || 0) + 1
      }
      return counts
    },
    displayFiles() {
      // 回收站视图不做系统文件夹/暂存区过滤：标题按 recycleBin.length 计数，藏掉的行
      // 会变成看不见也删不掉的幽灵计数（dev-board#1019），见 utils/fileTreeRecycle.js
      return computeDisplayFiles({
        viewMode: this.viewMode,
        files: this.isTagView
          ? this.taggedFiles.filter(file => this.selectedTagIds.every(id => file.tags.some(tag => String(tag.id) === String(id))))
          : this.files,
        recycleBin: this.recycleBin,
        hiddenFileIds: this.hiddenFileIds
      })
    },
    // 窗口化渲染（dev-board#107 单元 F3）：只用于模板 v-for 的渲染层，displayFiles 本身
    // 保持不变——选择/拖拽/批量操作等既有逻辑继续对完整列表生效，只是超过 100 项的
    // 文件夹在 DOM 里只挂前 N 项 + 一行「展开更多」占位（不引入虚拟列表）。
    windowedDisplayFiles() {
      const WINDOW_INITIAL = 100
      const list = this.displayFiles
      const totalByParent = new Map()
      for (const item of list) {
        const key = this.windowParentKey(this.isTagView ? null : item.parentId)
        totalByParent.set(key, (totalByParent.get(key) || 0) + 1)
      }
      const emittedByParent = new Map()
      const result = []
      for (const item of list) {
        const key = this.windowParentKey(this.isTagView ? null : item.parentId)
        const emitted = emittedByParent.get(key) || 0
        const limit = this.revealCounts[key] || WINDOW_INITIAL
        if (emitted >= limit) {
          if (emitted === limit) {
            result.push({
              __loadMore: true,
              id: `__loadmore_${key}`,
              parentId: this.isTagView ? null : item.parentId,
              remaining: totalByParent.get(key) - limit
            })
          }
          emittedByParent.set(key, emitted + 1)
          continue
        }
        result.push(item)
        emittedByParent.set(key, emitted + 1)
      }
      return result
    },
    checkedIds() {
      return Object.keys(this.checkedMap)
        .filter(k => this.checkedMap[k])
        .map(k => Number(k))
        .filter(v => !isNaN(v))
    },
    checkedCount() {
      return this.checkedIds.length
    },
    marqueeStyle() {
      const m = this.marquee
      return {
        left: `${m.x}px`,
        top: `${m.y}px`,
        width: `${m.w}px`,
        height: `${m.h}px`
      }
    },
    folders() {
      return this.allFiles.filter(f => f.isFolder)
    },
    // 用于“选择目标文件夹”弹窗的文件夹树（扁平化列表）
    // 始终返回数组，避免 undefined.length 报错
    folderTree() {
      if (!Array.isArray(this.allFiles) || this.allFiles.length === 0) {
        return []
      }

      // 只取文件夹
      const folders = this.allFiles.filter(f => f && f.isFolder)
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
       const isRootExpanded = this.folderSelectorExpanded['root'] !== false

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
               // 一级及以下文件夹默认收起，必须显式在 folderSelectorExpanded 标记为 true 才展示下级
               const expanded = this.folderSelectorExpanded[String(node.id)] === true
               if (hasChildren && expanded) {
                 traverse(node.children, level + 1)
               }
             })
         }
         traverse(roots, 1)
       }
      return result
    }
  },
  watch: {
    displayFiles(files) {
      if (!this.isTagView) return
      const visible = new Set(files.map(file => String(file.id)))
      if (this.contextMenu.visible && (
        !visible.has(String(this.contextMenu.targetItem?.id)) ||
        this.contextMenu.selectionIds?.some(id => !visible.has(String(id)))
      )) this.closeContextMenu()
      const checked = Object.fromEntries(Object.entries(this.checkedMap).filter(([id]) => visible.has(id)))
      if (Object.keys(checked).length !== this.checkedIds.length) {
        this.checkedMap = checked
        this.$emit('checked-change', this.checkedIds)
      }
      this.multiSelectedIds = this.multiSelectedIds.filter(id => visible.has(String(id)))
      if (this.selectedFileId != null && !visible.has(String(this.selectedFileId))) {
        this.selectedFileId = null
        this.activeFolderId = null
      }
    },
    showTagManager(open, previous) {
      if (!open && previous) this.loadFiles()
    },
    watchLocalFiles() {
      this.subscribeLocalFileChanges()
    },
    projectId: {
      immediate: true,
      handler(newVal, oldVal) {
        this.subscribeLocalFileChanges()
        this.fileAccessRequest++
        this.fileAccessBusy = false
        const key = newVal != null ? String(newVal) : ''
        const prevKey = oldVal != null ? String(oldVal) : ''
        if (key !== prevKey) {
          this.stopMergeProgress()
          this.$refs?.createMenu?.close()
          this.refCounts = {}
          this.tagView = false
          this.tagFolderScrollTop = 0
          this.selectedTagIds = []
          this.projectTags = []
          this.tagsError = ''
          this.tagsRequest++
          this.tagsLoading = false
          this.showTagEditDialog = false
          this.showTagManager = false
          this.targetFileForTags = null
          const cached = key ? projectFileTreeSnapshotCache.get(key) : null
          if (cached && Array.isArray(cached.allFiles) && cached.allFiles.length > 0) {
            this.allFiles = cached.allFiles
            this.expandedFolders = new Set(cached.expandedFolderIds || [])
            this.revealCounts = { ...(cached.revealCounts || {}) }
            this.files = this.showTree
              ? this.buildTreeView(this.allFiles, this.parentId)
              : (cached.files || [])
          } else {
            this.allFiles = []
            this.files = []
            this.expandedFolders = new Set()
            this.revealCounts = {}
          }
        }
        this.loadFiles()
        // 到期徽标的数据（taskStore 有缓存与在途合并，工作台 onLoad 已预热时不会重发）
        if (this.projectId) loadProjectTasks(this.projectId).catch(() => {})
        if (this._stopRevisionRefresh) this._stopRevisionRefresh()
        this._stopRevisionRefresh = this.projectId ? startRevisionRefresh(this.projectId) : null
      }
    },
    parentId: {
      handler() {
        this.$refs?.createMenu?.close()
        this.loadFiles()
      }
    },
    selectionMode(val) {
      if (!val) {
        this.clearChecked()
      }
    },
    // 打开文件夹选择器时，初始化展开状态并同步当前选择
    showFolderSelector(val) {
      if (val) {
        // 重置为默认状态：根目录展开(undefined !== false)，其他收起(undefined !== true)
        this.folderSelectorExpanded = {}
        this.tempSelectedParent = this.batchTargetParentId
      }
    }
  },
  mounted() {
    this._stopServerWatch = onServerRecovered(() => { if (this.loadError?.maintenance) this.loadFiles() })
    this._fileChangesMounted = true
    loadAiBlockedFeature()
    this.subscribeLocalFileChanges()
    // 预加载拖拽 ghost 小徽标（dragstart 现场加载来不及，见 utils/dragImage.js）
    warmDragImage()
    // uni <view> drops native dblclick fields; delegate from the actual DOM root.
    this.$el?.addEventListener?.('dblclick', this.onFileDoubleClick)
    // selectionMode 关闭时，确保不残留选中态
    if (!this.selectionMode) {
      this.clearChecked()
    }

    // Listen for global drag events to show/hide root drop zone
    // 具名 handler + Vue3 的 beforeUnmount（beforeDestroy 在 Vue3 不触发，导致监听泄漏）；
    // $off 必须带 handler，否则会连带移除其它 FileTree 实例（FileStagingArea 内嵌）的同名监听。
    // 暂存区的 dragstart 只经 uni 的 file-drag-start 通知本树：$emit 是同步的，此刻
    // window.event 就是那次原生 dragstart，起点从它上面取。
    this._onDragStart = () => { this.isAnyDragging = true; this.recordDragStartPoint() }
    this._onDragEnd = () => { this.isAnyDragging = false; this.stagingDragOver = false; this.rootDropActive = false; this.externalDragActive = false; this.dragStartPoint = null }
    uni.$on('file-drag-start', this._onDragStart)
    uni.$on('file-drag-end', this._onDragEnd)
    this._onArchiveDragEnd = () => this.resetExternalDrag()
    uni.$on('archive-drag-end', this._onArchiveDragEnd)
    // 「管理标签」「标签管理」两个内联弹窗的 Esc（v0.49.0 BUG-74）：它们是 awd-dialog-mask，
    // 不走 AwdDialog，只认鼠标；捕获段挂 window，与 TaskDialog 的 attachKeys 同法。
    this._onTagDialogKeydown = (e) => { this.onContextMenuKeydown(e); this.onTagDialogKeydown(e) }
    if (typeof window !== 'undefined') window.addEventListener('keydown', this._onTagDialogKeydown, true)
  },
  beforeUnmount() {
    this.stopMergeProgress()
    this._stopServerWatch?.()
    if (this._stopRevisionRefresh) this._stopRevisionRefresh()
    this._fileChangesMounted = false
    this.tagsRequest++
    this._fileChangesStop?.()
    this._fileChangesStop = null
    this.fileLoadRequest++
    this.fileAccessRequest++
    this.$el?.removeEventListener?.('dblclick', this.onFileDoubleClick)
    if (this._marqueeRaf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(this._marqueeRaf)
    uni.$off('file-drag-start', this._onDragStart)
    uni.$off('file-drag-end', this._onDragEnd)
    uni.$off('archive-drag-end', this._onArchiveDragEnd)
    if (typeof window !== 'undefined') window.removeEventListener('keydown', this._onTagDialogKeydown, true)
  },
  methods: {
    subscribeLocalFileChanges() {
      this._fileChangesStop?.()
      this._fileChangesStop = null
      if (!this._fileChangesMounted || !this.watchLocalFiles || !this.projectId || !isDesktopHost()) return
      const projectId = this.projectId
      this._fileChangesStop = subscribeLocalProjectFileChanges(projectId, () => {
        if (this._fileChangesMounted && this.watchLocalFiles && String(this.projectId) === String(projectId)) {
          // Round-9 P0 #2: 磁盘对账 SSE 一到就并行通知交办状态条，不必串行等待文件树+标签全量返回
          if (typeof uni !== 'undefined' && typeof uni.$emit === 'function') uni.$emit('awd:local-files-changed', { projectId })
          return this.loadFiles()
        }
      })
    },
    async handleFileClientAccess(item) {
      this.closeContextMenu()
      if (!item || item.isFolder || item.readOnly || this.viewMode === 'recycle' || this.fileAccessBusy) return
      const projectId = this.projectId
      const requestId = ++this.fileAccessRequest
      const current = () => requestId === this.fileAccessRequest && String(projectId) === String(this.projectId)
      this.fileAccessBusy = true
      try {
        const access = await getProjectFileAccess(projectId, item.id)
        if (!current()) return
        const visible = access.clientVisible === true
        const canManage = access.canManageAccess === true
        const explanation = this.$t('fileTree.clientAccessExplain')
        const result = await showDialog({
          title: this.$t('fileTree.clientAccessTitle'),
          content: `${item.name}\n${this.$t('fileTree.clientAccessCurrent', { state: visible ? this.$t('fileTree.clientAccessVisible') : this.$t('fileTree.clientAccessInternal') })}\n${explanation}\n${canManage ? (visible ? this.$t('fileTree.clientAccessRevokeNote') : this.$t('fileTree.clientAccessGrantNote')) : this.$t('fileTree.clientAccessReadOnly')}`,
          showCancel: canManage,
          confirmText: canManage ? (visible ? this.$t('fileTree.clientAccessRevoke') : this.$t('fileTree.clientAccessGrant')) : this.$t('fileTree.clientAccessOk'),
          cancelText: this.$t('fileTree.cancel'),
        })
        if (!current() || !canManage || !result?.confirm) return
        const saved = await updateProjectFileAccess(projectId, item.id, !visible)
        if (!current()) return
        item.clientVisible = saved.clientVisible === true
        uni.showToast({ title: item.clientVisible ? this.$t('fileTree.clientAccessGranted') : this.$t('fileTree.clientAccessRevoked'), icon: 'none' })
        await this.loadFiles()
      } catch (error) {
        if (current()) this.showErrorModal(error.message || this.$t('fileTree.clientAccessFailed'), this.$t('fileTree.clientAccessTitle'))
      } finally {
        if (current()) this.fileAccessBusy = false
      }
    },
    aiBlockedOn() { return aiBlockedFeatureOn() },
    async handleFileAiAccess(item) {
      this.closeContextMenu()
      if (!item || item.isFolder || item.readOnly || this.viewMode === 'recycle' || this.fileAccessBusy) return
      const projectId = this.projectId
      const requestId = ++this.fileAccessRequest
      const isCurrent = () => requestId === this.fileAccessRequest && String(projectId) === String(this.projectId)
      this.fileAccessBusy = true
      try {
        const changed = await changeAiAccess({ projectId, file: item, blocked: !item.aiBlocked, isCurrent,
          openSettings: opts => uni.$emit('awd:open-settings', opts),
          openVault: path => uni.$emit('awd:open-vault', path ? { path } : {}) })
        if (changed) await this.loadFiles()
      } finally {
        if (isCurrent()) this.fileAccessBusy = false
      }
    },
    isAiAssistantItem(item) {
      return isAiAssistantFileItem(item, this.allFiles)
    },
    // BUG-40：Plan 模式落盘的根目录物理名是英文 "AI Assistant Files"（后端契约，
    // ProjectOverviewService.AI_ARTIFACT_FOLDER_NAME，改物理名要动落盘路径/统计条剔除
    // 逻辑等多处后端代码，风险不小）。这里只在文件树的展示层加一个中文别名，
    // 不改物理文件夹名、不影响任何按名字匹配的后端逻辑。只认项目根级那一个（与后端
    // saveArtifactFile 的 ensureFolder(projectId, null, ...) 对应），子目录里同名的不动。
    displayName(item) {
      if (item && item.isFolder && item.name === 'AI Assistant Files' && item.parentId == null) {
        return this.$t('fileTree.aiAssistantFilesFolder')
      }
      // 文件缓存区只会在回收站视图里露面（文件视图按名字藏掉了），别让律师看到内部目录名
      if (item && item.isFolder && item.name === '__staging_area__' && item.parentId == null) {
        return this.$t('files.stagingTitle')
      }
      return item ? item.name : ''
    },
    // 让文件树容器可聚焦，接收键盘事件（H5）
    // uni-h5 keeps key/code but drops DOM targets and keyboard flags. Resolve the
    // currently dispatching event by type; an unrelated window.event is never reused.
    treeInputEvent(event, type) {
      if (!event) return event
      const native = typeof window !== 'undefined' ? window.event : null
      return native?.type === type ? native : event
    },
    isTreeControlTarget(target) {
      return !!target?.closest?.('input, textarea, select, button, a, [contenteditable]:not([contenteditable="false"]), [role="textbox"], [role="button"], [role="dialog"], .rename-input-wrapper, .awd-dialog-mask, .dialog-overlay, .context-menu, .tree-footer')
    },
    focusTree(event) {
      if (this.createMenuOpen) return
      // A row's default mousedown can move focus back to body after our handler.
      // Refocus on click too, without cancelling mousedown/native drag initiation. The click is
      // taken on the way down (capture): after the row has opened its file the keyboard belongs
      // to the document, and taking it back then loses what is typed next (dev-board#3089).
      const e = this.treeInputEvent(event, event?.type === 'click' ? 'click' : 'mousedown')
      if (e && this.isTreeControlTarget(e.target)) return
      try {
        const el = this.$el
        if (el?.focus) el.focus({ preventScroll: true })
      } catch (e) { /* A native-only surface may have no DOM. */ }
    },
    toggleSortMenu() {
      this.showSortMenu = !this.showSortMenu
    },
    // 公开方法：打开回收站
    openRecycleBin() {
      this.viewMode = 'recycle'
      this.loadFiles()
    },
    exitRecycleBin() {
      this.viewMode = 'files'
      this.loadFiles()
    },
    saveSnapshotToCache() {
      if (!this.projectId || this.viewMode === 'recycle') return
      const key = String(this.projectId)
      projectFileTreeSnapshotCache.set(key, {
        allFiles: this.allFiles,
        files: this.files,
        expandedFolderIds: Array.from(this.expandedFolders || []),
        revealCounts: { ...(this.revealCounts || {}) }
      })
    },
    loadFiles() {
      const pending = this.loadFilesRequest()
      this._fileLoadPromise = pending
      // C12 badges are a side read: never let it disturb the listing (or harnesses that bind a subset of methods)
      pending.then(() => typeof this.loadLocalOnly === 'function' && this.loadLocalOnly(), () => {})
      return pending
    },
    // C12：哪些文件只在共享人的电脑上（自己的：仅在本机；同事的：占位，打不开）。读失败就不画徽标。
    async loadLocalOnly() {
      const projectId = this.projectId
      if (!projectId) { this.localOnlyByFileId = {}; return }
      try {
        const res = await getCloudLocalOnly(projectId)
        if (String(projectId) !== String(this.projectId)) return
        const files = (res && res.data && res.data.files) || []
        const map = {}
        for (const f of files) if (f && f.fileId != null) map[f.fileId] = { mine: !!f.mine, sharedBy: f.sharedBy || '' }
        this.localOnlyByFileId = map
      } catch {
        this.localOnlyByFileId = {}
      }
    },
    localOnlyLabel(item) {
      const e = this.localOnlyByFileId[item.id]
      if (!e) return ''
      if (e.mine) return this.$t('fileTree.localOnlyMine')
      return e.sharedBy ? this.$t('fileTree.localOnlyOther', { name: e.sharedBy }) : this.$t('fileTree.localOnlyOtherUnknown')
    },
    localOnlyTip(item) {
      const e = this.localOnlyByFileId[item.id]
      if (!e) return ''
      if (e.mine) return this.$t('fileTree.localOnlyMineTip')
      return this.$t('fileTree.localOnlyOtherTip', { name: e.sharedBy || this.$t('fileTree.localOnlyColleague') })
    },
    // 同事那份只是占位：本机没有字节，说明原因而不是去打开一个不存在的文件
    isColleaguePlaceholder(item) {
      const e = this.localOnlyByFileId[item && item.id]
      return !!e && !e.mine
    },
    explainLocalOnly(item) {
      if (!this.isColleaguePlaceholder(item)) return false
      // A double-click is a click (select) plus a dblclick: explain once, not twice.
      const now = Date.now()
      const last = this.localOnlyExplained
      if (last && last.id === item.id && now - last.at < 1000) return true
      this.localOnlyExplained = { id: item.id, at: now }
      uni.showModal({
        title: this.localOnlyLabel(item),
        content: this.localOnlyTip(item),
        showCancel: false,
        confirmText: this.$t('fileTree.localOnlyOk'),
      })
      return true
    },
    async loadFilesRequest() {
      const requestId = ++this.fileLoadRequest
      const current = () => requestId === this.fileLoadRequest
      if (!this.projectId) {
        console.warn('FileTree: projectId 未设置，无法加载文件列表')
        return
      }
      // 仅当当前还没有任何可展示条目（冷启动首屏且无内存快照）时才置 loading=true，
      // 已经有目录树展示时（如从别的窗口/页面切回触发 focus 刷新、后台 SSE 刷新）保持既有树不闪烁，
      // 待新数据返回后原地无感替换（dev-board#1427）。
      const visibleCount = Array.isArray(this.displayFiles)
        ? this.displayFiles.length
        : ((this.files && this.files.length) || (this.allFiles && this.allFiles.length) || 0)
      if (visibleCount === 0) {
        this.loading = true
      }
      clearLocalPathCache()
      try {
        // 确保 projectId 是数字类型
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        if (isNaN(projectId)) {
          throw new Error(this.$t('fileTree.projectIdInvalid'))
        }
        if (this.viewMode === 'recycle') {
           this.files = [] // Clear existing
           const recycleBin = await getRecycleBinFiles(projectId)
           if (!current()) return
           this.recycleBin = recycleBin
           // Recycle mode usually displays `recycleBin` data, not `files`.
           // Ensure the template uses `recycleBin`.
        } else if (this.showTree) {
          // 加载完整文件树
          const allFiles = await getProjectFiles(projectId, null, true)
          if (!current()) return
          // 过滤掉系统文件夹（在 allFiles 层面过滤，确保所有地方都不会显示）
          const hiddenNames = new Set(['.stagezone', '__staging_area__'])
          this.allFiles = (allFiles || []).filter(f => !hiddenNames.has(f.name))
          // 整棵树确实写进来的是哪一次：概览借用 allFiles 之前凭它判断（卸载、被顶掉、失败时与 fileLoadRequest 对不上）
          this._treeLoadedBy = requestId

          this.files = this.buildTreeView(this.allFiles, this.parentId)
          if (typeof this.saveSnapshotToCache === 'function') this.saveSnapshotToCache()
          const here = () => String(projectId) === String(this.projectId)
          askGuessedFiles({ projectId, files: this.allFiles.filter(f => !f.readOnly), isCurrent: here })
            .then(changed => { if (changed) this.loadFiles() }).catch(() => {})
        } else {
          // 只加载当前文件夹下的文件
          let files = await getProjectFiles(projectId, this.parentId)
          if (!current()) return

          // 过滤掉系统文件夹
          const hiddenNames = new Set(['.stagezone', '__staging_area__'])
          this.files = (files || []).filter(f => !hiddenNames.has(f.name))
          if (typeof this.saveSnapshotToCache === 'function') this.saveSnapshotToCache()
        }
        if (this.viewMode !== 'recycle') {
          if (this.targetFileForTags) {
            this.targetFileForTags = this.allFiles.find(file => String(file.id) === String(this.targetFileForTags.id)) || null
            if (!this.targetFileForTags) this.showTagEditDialog = false
          }
          this.refreshProjectTags()
        }
        clearLocalPathCache()
        this.scheduleRefCountsFetch({ reload: true })
        // 插件事件通道（规范 v2.7）：文件清单刷新的单一汇聚点——SSE refresh_files、
        // 窗口 focus 兜底、用户增删改、目录/项目切换全部流经这里；PluginPane 按订阅转发
        uni.$emit('awd:files-changed', { projectId })
        this.loadError = null
        console.log('加载文件列表成功:', this.files)
      } catch (error) {
        if (!current()) return
        // 完整打印错误信息，包括堆栈、响应数据等
        console.error('加载文件列表失败:', error)
        console.error('错误详情:', {
          message: error.message,
          stack: error.stack,
          name: error.name,
          response: error.response,
          data: error.data,
          statusCode: error.statusCode,
          errMsg: error.errMsg,
          toString: error.toString()
        })
        // 已经有树在显示时（后台刷新失败）只提示一下；没有任何可显示的才落成面板内错误态
        const shown = Array.isArray(this.displayFiles) ? this.displayFiles.length : ((this.files && this.files.length) || 0)
        if (shown === 0) {
          this.loadError = error
        } else {
          uni.showToast({
            title: errorText(error, this.$t('fileTree.loadFailed')),
            icon: 'none',
            duration: 3000
          })
        }
      } finally {
        if (current()) this.loading = false
      }
    },
    // Old handleItemClick removed
    /*
    handleItemClick(item) {
       ... moved to below ...
    }
    */
    // 新建（文件夹 / 文档 / 模板文档）的落点：当前选中的文件夹，或选中文件所在的文件夹；
    // 没有选中时是当前浏览层级。选中的那个文件夹后来进了回收站（或已不在树里）时退回当前
    // 层级——后端会拒收一个已删除的父节点，律师只会看到一句「创建失败」。
    createTargetParentId() {
      const id = this.activeFolderId
      if (id != null && id !== 0) {
        const inBin = (this.recycleBin || []).some(f => f && f.id === id)
        const all = this.allFiles || []
        const known = all.length === 0 || all.some(f => f && f.id === id && f.isFolder)
        if (!inBin && known) return id
      }
      return this.parentId
    },
    openCreateMenu(event) {
      if (this.viewMode === 'recycle' || this.creatingItem) return
      const e = nativeEvent(event) || event
      const trigger = e?.target?.closest?.('[data-create-trigger]') || event?.currentTarget
      const rect = trigger?.getBoundingClientRect?.()
      this.closeContextMenu()
      this.createMenuParentId = this.createTargetParentId()
      this.createMenuOpen = true
      this.$refs.createMenu.open({ x: rect?.left ?? e?.clientX ?? 0, y: rect?.bottom ?? e?.clientY ?? 0, trigger })
    },
    onBlankContextMenu(event) {
      const e = nativeEvent(event) || event
      // Only the blank area owns this menu; file rows retain their existing actions.
      if (this.viewMode === 'recycle' || e?.target?.closest?.('.tree-item, .tree-toolbar, button, input')) return
      e?.preventDefault?.()
      e?.stopPropagation?.()
      this.closeContextMenu()
      this.createMenuParentId = this.parentId
      this.createMenuOpen = true
      this.$refs.createMenu.open({ x: e?.clientX ?? 0, y: e?.clientY ?? 0, mode: 'context', trigger: this.$el })
    },
    onCreateMenuSelect(kind) {
      const parentId = this.createMenuParentId
      if (kind === 'folder') return this.handleCreateFolder(parentId)
      if (kind === 'recording') { this.$emit('create-recording'); return }
      if (kind === 'docx') return this.handleCreateWord(parentId)
      if (['pptx', 'xlsx', 'md', 'txt'].includes(kind)) return this.openCreateFileDialog(undefined, kind, parentId)
    },
    uniqueCreateName(base, extension, parentId) {
      const names = new Set([...(this.allFiles || []), ...(this.files || [])].filter(f => f && parentIdsEqual(f.parentId || null, parentId || null)).map(f => f.name.toLocaleLowerCase()))
      let name = base + extension
      let number = extension ? 1 : 2
      while (names.has(name.toLocaleLowerCase())) {
        name = extension ? `${base} (${number++})${extension}` : `${base} ${number++}`
      }
      return name
    },
    async handleCreateFolder(parentId = this.createTargetParentId()) {
      if (this.creatingItem || !this.projectId || this.viewMode === 'recycle') return
      this.creatingItem = true
      const projectId = Number(this.projectId)
      try {
        const name = this.uniqueCreateName(this.$t('fileTree.untitledFolder'), '', parentId)
        const created = await createFolder(projectId, parentId, name)
        if (Number(this.projectId) !== projectId) return
        if (parentId != null && this.showTree) this.expandedFolders.add(parentId)
        let refresh = this.loadFiles()
        for (;;) {
          await refresh
          // 刷新广播下一帧同步标签选中态；若通知又发起刷新，继续等当前请求。
          await this.$nextTick()
          if (Number(this.projectId) !== projectId) return
          if (!this._fileLoadPromise || refresh === this._fileLoadPromise) break
          refresh = this._fileLoadPromise
        }
        if (this.isTagView) this.setTagView(false)
        const createdId = created.id || created.data?.id
        if (this.revealFile(createdId)) {
          this.activeFolderId = this.selectedFileId
          uni.showToast({ title: this.$t('fileTree.createSuccess'), icon: 'success' })
          // 建好直接进入行内重命名、默认名全选，敲字即改名（巡检 1204-2250：此前要事后右键重命名）
          const node = (this.allFiles || []).find(f => String(f.id) === String(createdId))
          if (node) {
            this.handleRename(node)
            this.$nextTick(() => setTimeout(() => {
              const input = this.$el && this.$el.querySelector && this.$el.querySelector('.rename-input-wrapper input')
              if (input && typeof input.select === 'function') input.select()
            }, 0))
          }
        }
      } catch (error) {
        uni.showToast({ title: errorText(error, this.$t('fileTree.createFailed')), icon: 'none' })
      } finally {
        this.creatingItem = false
      }
    },
    // 「新建 Word」入口（规范 v2.9 P4）：装了带模板的插件时先给选择，「空白文档」永远第一项；
    // 没有贡献模板或清单拉取失败时，直接进入空白文档命名框。
    async handleCreateWord(targetParentId = this.createTargetParentId()) {
      const projectId = this.projectId
      let templates = []
      try {
        const res = await getContributedTemplates()
        const body = res && res.templates !== undefined ? res : (res && res.data) || {}
        templates = Array.isArray(body.templates) ? body.templates : []
      } catch (e) {
        templates = []
      }
      if (this.projectId !== projectId) return
      if (!templates.length) {
        return this.openCreateFileDialog(undefined, 'docx', targetParentId)
      }
      // actionsheet 项数有限：只列前 5 份，更多模板走 AI 对话（list_contributed_templates）
      const shown = templates.slice(0, 5)
      uni.showActionSheet({
        itemList: [this.$t('fileTree.blankDocOption'), ...shown.map(t => t.name || t.id)],
        success: async (r) => {
          if (this.projectId !== projectId) return
          if (r.tapIndex === 0) {
            this.openCreateFileDialog(undefined, 'docx', targetParentId)
            return
          }
          const t = shown[r.tapIndex - 1]
          try {
            const res2 = await createFileFromContributedTemplate(
              t.pluginId, t.id, Number(projectId), targetParentId || null, null)
            const body2 = res2 && res2.code !== undefined ? res2 : (res2 && res2.data) || {}
            if (body2.code !== 0) {
              throw new Error(body2.message || this.$t('fileTree.templateCreateFailed'))
            }
            await this.loadFiles()
            uni.showToast({ title: String(body2.name || ''), icon: 'none' })
          } catch (e) {
            uni.showToast({
              title: errorText(e, this.$t('fileTree.templateCreateFailed')),
              icon: 'none'
            })
          }
        }
      })
    },

    // Keep document naming in AwdDialog; folders are created directly.
    async openCreateFileDialog(initial, type = 'docx', targetParentId = this.createTargetParentId()) {
      const projectId = this.projectId
      const defaultNameKey = type === 'pptx' ? 'fileTree.defaultPresentationName' : type === 'xlsx' ? 'fileTree.defaultSpreadsheetName' : 'fileTree.defaultDocumentName'
      const r = await showDialog({
        title: this.$t('fileTree.newFileDialogTitle'),
        editable: true,
        content: initial === undefined ? this.$t(defaultNameKey) : initial,
        placeholderText: this.$t('fileTree.fileNamePlaceholder'),
      })
      if (!r || !r.confirm || this.projectId !== projectId) return
      const name = (r.content || '').trim()
      if (!name) {
        uni.showToast({ title: this.$t('fileTree.fileNamePlaceholder'), icon: 'none' })
        return this.openCreateFileDialog('', type, targetParentId)
      }
      return this.createBlankOffice(type, name, targetParentId)
    },

    createBlankWord(desiredName) {
      return this.createBlankOffice('docx', desiredName)
    },
    async createBlankOffice(type, desiredName, targetParentId = this.createTargetParentId()) {
      if (!['docx', 'pptx', 'xlsx', 'md', 'txt'].includes(type) || this.creatingItem) return
      if (!this.projectId) {
        uni.showToast({
          title: this.$t('fileTree.projectIdMissingCreateFile'),
          icon: 'none'
        })
        return
      }

      try {
        // 确保 projectId 是数字类型
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        if (isNaN(projectId)) {
          throw new Error(this.$t('fileTree.projectIdInvalid'))
        }

        const ext = '.' + type
        // desiredName 来自命名对话框，用户可能已经带了 .docx 后缀，去重避免出现 "xx.docx.docx"
        let baseName = (desiredName || this.$t('fileTree.defaultDocumentName')).trim()
        if (baseName.toLowerCase().endsWith(ext)) {
          baseName = baseName.slice(0, -ext.length)
        }
        if (!baseName) baseName = this.$t('fileTree.defaultDocumentName')
        const name = this.uniqueCreateName(baseName, ext, targetParentId)
        this.creatingItem = true
        await createFile(
          projectId,
          targetParentId,
          name,
          type,
          null, // fileSize
          null // filePath
        )

        if (Number(this.projectId) !== Number(projectId)) return
        if (targetParentId != null && this.showTree && this.expandedFolders) {
          this.expandedFolders.add(targetParentId)
        }
        await this.loadFiles()
        uni.showToast({
          title: this.$t('fileTree.createSuccess'),
          icon: 'success'
        })
      } catch (error) {
        console.error('创建Office文件失败:', error)
        // 使用模态对话框显示错误
        this.showErrorModal(error.message || this.$t('fileTree.createFileFailedRetry'), this.$t('fileTree.createFailed'))
      } finally {
        this.creatingItem = false
      }
    },
    handleRenameConfirm(event) {
      // uni-h5 emits confirm on keyup. The Enter that opens rename would otherwise
      // reach the newly mounted input and immediately submit it again.
      if (typeof window !== 'undefined' && window.event?.type === 'keyup') return
      const e = this.treeInputEvent(event, 'keydown')
      if (this.renameComposing || e?.isComposing || e?.keyCode === 229) return
      return this.commitRename(e || event)
    },
    async handleRenameKeydown(event) {
      const e = this.treeInputEvent(event, 'keydown')
      if (!e) return
      if (this.renameComposing || e.isComposing || e.keyCode === 229) return
      if (e.key !== 'Enter' && e.key !== 'Escape') return
      e.preventDefault?.()
      if (e.key === 'Escape') {
        this.renamingId = null
        this.tempRenameValue = ''
      } else {
        await this.commitRename(e)
      }
      this.$nextTick(() => this.focusTree())
    },
    // 右键「创建副本」：在原位置建「【副本】xxx」。资源管理器没有文件粘贴，所以不写剪贴板——
    // 以前这里叫「复制」还调 uni.setClipboardData，它自带一条「Content copied」toast，
    // 与下面这条叠成中英两条（v0.49.0 BUG-80）。多项时按父目录分组，各建在各自原位置。
    async handleDuplicate(items) {
       if (!this.projectId) return
       const list = (Array.isArray(items) ? items : [items]).filter(Boolean)
       if (!list.length) return
       try {
         const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
         const byParent = new Map()
         list.forEach(it => {
           const key = it.parentId == null ? null : it.parentId
           if (!byParent.has(key)) byParent.set(key, [])
           byParent.get(key).push(it.id)
         })
         for (const [parentId, ids] of byParent) {
           await batchCopyFiles(projectId, ids, parentId)
         }
         uni.showToast({ title: this.$t('fileTree.duplicateCreated'), icon: 'none' })

         await this.loadFiles()
       } catch (error) {
         console.error('复制失败:', error)
         this.showErrorModal(error.message || this.$t('fileTree.copyFileFailedRetry'), this.$t('fileTree.copyFailed'))
       }
    },
    handleRename(item) {
      this.renameComposing = false
      this.renamingId = item.id
      this.tempRenameValue = item.name
      // this.showRenameDialog = true
    },
    async commitRename(e) {
      const native = this.treeInputEvent(e, e?.type === 'keydown' || e?.key ? 'keydown' : 'blur')
      if (!this.renamingId || this.renameComposing || native?.isComposing || native?.keyCode === 229) return
      const inputValue = native?.target?.value ?? e?.detail?.value ?? e?.target?.value
      if (typeof inputValue === 'string') this.tempRenameValue = inputValue

      const fileId = this.renamingId
      const newName = (this.tempRenameValue || '').trim()

      // Reset state first to exit edit mode
      this.renamingId = null
      this.tempRenameValue = ''

      if (!newName) {
        uni.showToast({ title: this.$t('fileTree.nameEmpty'), icon: 'none' })
        return
      }

      // 检查是否使用了系统保留名称
      const reservedNames = ['.stagezone', '__staging_area__']
      if (reservedNames.includes(newName)) {
        uni.showToast({
          title: this.$t('fileTree.reservedNameNotAllowed'),
          icon: 'none'
        })
        return
      }

      // Find file object
      const file = this.allFiles.find(f => f.id === fileId)
      if (!file) return

      if (file.name === newName) return // No change

      if (!this.projectId) return

      try {
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        const updated = await renameFile(projectId, fileId, newName)
        const finalName = (updated && updated.name) || newName
        await this.loadFiles()
        // 树只是这份文件名的其中一处：已开的标签、窗口标题、底栏、AI「当前文档」
        // 都各自持有自己的一份文件对象，只刷树不会让它们跟着变（dev-board#882）。
        this.$emit('file-renamed', { id: fileId, name: finalName })
        noteLinkedFilesChanged(this.projectId, [fileId])
        uni.showToast({ title: this.$t('fileTree.renameSuccess'), icon: 'success' })
      } catch (error) {
        console.error('重命名失败:', error)
        this.showErrorModal(error.message || this.$t('fileTree.renameFailedRetry'), this.$t('fileTree.renameFailed'))
      }
    },
    // Deprecated dialog method
    async handleConfirmRename() {
      if (!this.renameValue.trim()) {
        uni.showToast({
          title: this.$t('fileTree.newNamePlaceholder'),
          icon: 'none'
        })
        return
      }

      if (!this.projectId) {
        uni.showToast({
          title: this.$t('fileTree.projectIdMissing'),
          icon: 'none'
        })
        return
      }

      try {
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        if (isNaN(projectId)) {
          throw new Error(this.$t('fileTree.projectIdInvalid'))
        }
        const fileId = this.renamingFile.id
        const newName = this.renameValue.trim()
        const updated = await renameFile(projectId, fileId, newName)
        const finalName = (updated && updated.name) || newName
        this.showRenameDialog = false
        this.renamingFile = null
        this.renameValue = ''
        await this.loadFiles()
        this.$emit('file-renamed', { id: fileId, name: finalName })
        noteLinkedFilesChanged(this.projectId, [fileId])
        uni.showToast({
          title: this.$t('fileTree.renameSuccess'),
          icon: 'success'
        })
      } catch (error) {
        console.error('重命名失败:', error)
        uni.showToast({
          title: errorText(error, this.$t('fileTree.renameFailed')),
          icon: 'none'
        })
      }
    },
    async handleDelete(item) {
      if (!this.projectId) {
        uni.showToast({ title: this.$t('fileTree.projectIdMissing'), icon: 'none' })
        return
      }
      this.deleteTargetItem = item
      this.deleteMode = 'soft'
      this.deleteIsBatch = false
      await this.showDeleteConfirmDialog()
    },

    // 删除确认框（单个/批量、软删/硬删共用）：走应用内对话框 AwdDialog（utils/dialog.js
    // 的 showDialog），danger:true 给红色确认按钮、默认焦点落在取消——Esc 取消、Enter 只在
    // 焦点在按钮上时才触发对应按钮，都是 AwdDialog 内置的键位语义（resolveDialogKey）。
    // 以前这里是内联的 awd-dialog-mask，只认鼠标 @tap，Esc 关不掉（BUG-10）。
    async showDeleteConfirmDialog() {
      const isHard = this.deleteMode === 'hard'
      const title = isHard ? this.$t('fileTree.hardDeleteTitle') : this.$t('fileTree.softDeleteTitle')
      let content = ''
      if (this.deleteIsBatch) {
        content = this.$t(isHard ? 'fileTree.deleteConfirmBatchHard' : 'fileTree.deleteConfirmBatchSoft', { count: this.deleteBatchIds.length })
        if (isHard) content += this.$t(this.trashesToSystem ? 'fileTree.systemTrashNote' : 'fileTree.irreversibleNote')
        else content += this.linkedTasksNote(this.deleteBatchIds)
      } else if (this.deleteTargetItem) {
        const item = this.deleteTargetItem
        content = this.$t(isHard ? 'fileTree.deleteConfirmItemHard' : 'fileTree.deleteConfirmItemSoft', {
          kind: item.isFolder ? this.$t('fileTree.folder') : this.$t('fileTree.file'),
          name: item.name
        })
        if (item.isFolder && !isHard) content += this.$t('fileTree.folderSoftDeleteNote')
        if (!isHard) content += this.linkedTasksNote([item.id])
        if (isHard) content += this.$t(this.trashesToSystem ? 'fileTree.systemTrashNote' : 'fileTree.irreversibleNote')
      }

      const r = await showDialog({
        title,
        content,
        danger: true,
        confirmText: this.$t('fileTree.confirmDeleteBtn'),
        cancelText: this.$t('fileTree.cancel')
      })
      if (!r || !r.confirm) {
        this.deleteTargetItem = null
        this.deleteBatchIds = []
        return
      }

      try {
        if (this.deleteIsBatch) {
           await this.executeBatchDelete()
        } else {
           if (this.deleteMode === 'hard') {
             await this.executePermDelete(this.deleteTargetItem)
           } else {
             await this.executeSoftDelete(this.deleteTargetItem)
           }
        }
      } catch (error) {
        console.error('操作失败:', error)
        this.showErrorModal(error.message || this.$t('fileTree.deleteOpFailedRetry'), this.$t('fileTree.opFailed'))
      } finally {
        this.deleteTargetItem = null
        this.deleteBatchIds = []
      }
    },

    async executeSoftDelete(item) {
      const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
      if (isNaN(projectId)) throw new Error(this.$t('fileTree.projectIdInvalid'))

      // 删除前：文件夹连同子孙一起算，已打开的先落盘（落不下就不删，改动不能悄悄丢）
      const ids = collectSubtreeIds([item.id], this.allFiles)
      if (!(await this.flushBeforeSoftDelete(ids))) return

      // 2. Call API (Soft Delete)
      try {
        await deleteFile(projectId, item.id)
      } catch (e) {
        // 如果文件不存在，视为删除成功
        if (e.statusCode === 404 || e.status === 404) {
          console.warn('文件已不存在，跳过删除报错:', item.id)
        } else {
          throw e
        }
      }
      
      await this.loadFiles()
      uni.showToast({ title: this.$t('fileTree.movedToRecycleBin'), icon: 'success' })
      
      // Emit events：带上子孙，工作台据此关掉文件夹里已打开的标签
      this.$emit('file-deleted', { ids })
      noteLinkedFilesChanged(this.projectId, ids)

      if (this.selectedFileId === item.id) {
        this.selectedFileId = null
        this.$emit('file-select', null)
      }
    },

    async flushBeforeSoftDelete(ids) {
      if (typeof this.beforeSoftDelete !== 'function') return true
      const failed = await this.beforeSoftDelete(ids)
      if (!Array.isArray(failed) || failed.length === 0) return true
      uni.showToast({ title: this.$t('fileTree.deleteBlockedUnsaved', { name: failed[0] }), icon: 'none' })
      return false
    },

    // Wrapper for perm delete with dialog
    async permDeleteFile(item) {
       this.deleteTargetItem = item
       this.deleteMode = 'hard'
       this.deleteIsBatch = false
       await this.showDeleteConfirmDialog()
    },

    /**
     * 彻底删除一项。桌面壳（trashesToSystem）三步走，顺序即保证（dev-board#1051）：
     * 取后端报的物理路径 → 主进程送进系统废纸篓 → 全部成功才让后端只清行（diskHandled）。
     * 送废纸篓有一项失败就抛 trashFailed，行留在回收站里，不会出现「行没了、字节还在」。
     * 其他环境（纯浏览器、服务端部署）走原路，由后端删磁盘。
     */
    async permDeleteOne(projectId, id) {
        if (!this.trashesToSystem) return deleteFilePerm(projectId, id)
        const res = await getFilePermDiskPaths(projectId, id)
        const paths = (res && res.data && Array.isArray(res.data.paths)) ? res.data.paths : []
        if (paths.length > 0) {
            const r = await host.fs.trashItems(paths)
            if (!r || !r.ok) {
                console.error('送系统废纸篓失败:', id, r)
                const err = new Error('trash-failed')
                err.trashFailed = true
                throw err
            }
        }
        return deleteFilePerm(projectId, id, { diskHandled: true })
    },

    async executePermDelete(item) {
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        try {
            await this.permDeleteOne(projectId, item.id)
            // Remove from local bin UI
            const idx = this.recycleBin.findIndex(f => f.id === item.id)
            if (idx > -1) {
              this.recycleBin.splice(idx, 1)
            }
            // 文件夹在服务端级联带走了子孙，回收站里那些子行要跟着消失：以服务端为准重拉
            if (item.isFolder && this.viewMode === 'recycle') await this.loadFiles()
            uni.showToast({ title: this.$t('fileTree.permDeleteSuccess'), icon: 'success' })
            this.$emit('file-deleted', { ids: [item.id] })
            noteLinkedFilesChanged(this.projectId, [item.id])
        } catch (e) {
             if (e.statusCode === 404 || e.status === 404) {
               console.warn('文件已不存在(彻底删除)，视为成功:', item.id)
               const idx = this.recycleBin.findIndex(f => f.id === item.id)
               if (idx > -1) {
                 this.recycleBin.splice(idx, 1)
               }
               uni.showToast({ title: this.$t('fileTree.permDeleteSuccess'), icon: 'success' })
               this.$emit('file-deleted', { ids: [item.id] })
               noteLinkedFilesChanged(this.projectId, [item.id])
             } else {
               uni.showToast({ title: e && e.trashFailed ? this.$t('fileTree.systemTrashFailed') : errorText(e, this.$t('fileTree.deleteFailed'), { fixed: true }), icon: 'none' })
             }
        }
    },

    async executeBatchDelete() {
        const ids = this.deleteBatchIds
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId

        if (this.deleteMode === 'hard') {
            // Batch Perm Delete：逐条调用结果先收集，不能循环完就无条件当全体成功——
            // 否则某一条服务端真的失败时，界面显示全部删除成功且行全部消失，
            // 但服务端其实还留着那份文档。404（服务端已经没有这条）按成功处理。
            // 勾选的文件夹在服务端会级联带走子孙：祖先也被勾选的子孙不再单独请求，
            // 结果跟着祖先走（v0.49.0 BUG-03：否则子行请求全部「文件不存在」→ 100/104 失败）。
            const { roots, coveredBy } = collapseToTopmostSelected(ids, this.recycleBin)
            const results = []
            for (const id of roots) {
                 try {
                   await this.permDeleteOne(projectId, id)
                   results.push({ id, ok: true })
                 } catch (e) {
                   const isMissing = e.statusCode === 404 || e.status === 404
                   if (!isMissing) {
                     console.error('Batch perm delete fail:', id, e)
                   }
                   results.push({ id, ok: isMissing })
                 }
            }
            const okById = new Map(results.map(r => [r.id, r.ok]))
            coveredBy.forEach((rootId, id) => results.push({ id, ok: okById.get(rootId) === true }))
            const { succeededIds, failedIds } = summarizeDeleteResults(results)
            // Update local state：只把真正删掉的从本地列表摘掉，失败的原样留着
            const deletedSet = new Set(succeededIds.map(Number));
            this.recycleBin = this.recycleBin.filter(f => !deletedSet.has(f.id));
            // 级联还会带走没勾选的子孙，本地清单对不上服务端——以服务端为准重拉一遍，
            // 陈旧行不会永远卡在回收站里
            if (this.viewMode === 'recycle') await this.loadFiles()
            if (failedIds.length > 0) {
              uni.showToast({ title: this.$t('fileTree.permDeletePartialFail', { failed: failedIds.length, total: ids.length }), icon: 'none' })
            } else {
              uni.showToast({ title: this.$t('fileTree.permDeleted'), icon: 'success' })
            }
            this.$emit('file-deleted', { ids: succeededIds })
            noteLinkedFilesChanged(this.projectId, succeededIds)
        } else {
            // Soft Batch Delete
             const subtree = collectSubtreeIds(ids, this.allFiles)
             if (!(await this.flushBeforeSoftDelete(subtree))) return
             try {
                await batchDeleteFiles(projectId, ids)
             } catch (e) {
                // Batch delete API might not return granular 404s, but if it fails completely, we throw
                console.error('Batch soft delete fail:', e)
                throw e
             }
             await this.loadFiles()
             uni.showToast({ title: this.$t('fileTree.movedToRecycleBin'), icon: 'success' })
             this.$emit('file-deleted', { ids: subtree })
             noteLinkedFilesChanged(this.projectId, subtree)
        }
        this.clearChecked()
    },

    async restoreFile(item) {
        if (!item) return
        // 后端还原只向下递归子节点、从不向上恢复祖先：如果 item 的父文件夹（或更上层）
        // 仍在回收站里，直接还原 item 会让它的 parentId 指向一个还是软删除状态的文件夹——
        // 文件树建树时根层只收 parentId 为空的节点、子层只收「已展开文件夹」的子节点，
        // 那个父文件夹压根不在列表里、永不展开，还原出来的文件因此永久不可见。
        const blocker = findTopmostDeletedAncestor(item, this.recycleBin)
        if (blocker) {
            uni.showModal({
                title: this.$t('fileTree.restoreBlockedTitle'),
                content: this.$t('fileTree.restoreBlockedContent', { folderName: this.displayName(blocker) }),
                confirmText: this.$t('fileTree.restoreBlockedConfirm'),
                cancelText: this.$t('fileTree.cancel'),
                success: (res) => {
                    if (!res.confirm) return
                    // 还原最上层的祖先文件夹：后端会向下级联，把 item（以及同批其它
                    // 子孙）一并带出来。级联影响的不止 blocker 一条本地记录，splice
                    // 单条不够，还原后整体重拉回收站清单，避免残留幽灵行。
                    this.restoreFile(blocker).then(() => {
                        if (this.viewMode === 'recycle') this.loadFiles()
                    })
                }
            })
            return
        }
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        try {
            await restoreFileApi(projectId, item.id)
            // 事项上的文件链接随之恢复（dev-board#2100）；文件夹的子孙 id 本地不知道，一律作废
            noteLinkedFilesChanged(projectId, item.isFolder ? null : [item.id])
            // 还原向下级联：文件夹连同回收站里的子孙一起出来；它们若开着回收站版的标签要换新
            const restoredIds = [item.id]
            if (item.isFolder) {
              const under = new Set([String(item.id)])
              for (let grew = true; grew;) {
                grew = false
                for (const f of this.recycleBin) {
                  if (f && f.parentId != null && under.has(String(f.parentId)) && !under.has(String(f.id))) {
                    under.add(String(f.id)); restoredIds.push(f.id); grew = true
                  }
                }
              }
            }
            this.$emit('file-restored', { ids: restoredIds })
            // Remove from local bin UI
            const idx = this.recycleBin.findIndex(f => f.id === item.id)
            if (idx > -1) {
              this.recycleBin.splice(idx, 1)
            }
            uni.showToast({ title: this.$t('fileTree.restored'), icon: 'success' })
            // 文件夹的还原在后端向下级联：子孙也出了回收站，但本地清单只摘了这一行。
            // 回收站里的 id 会被资源管理器当成「已删除」藏起来，所以要重拉回收站清单，
            // 否则子文件既还挂在回收站里，又在资源管理器的文件夹里看不见（巡检 1204-2150）
            if (this.viewMode !== 'recycle') {
                this.loadFiles()
            } else if (item.isFolder) {
                await this.loadFiles()
            }
        } catch (e) {
            console.error('还原失败:', e)
            uni.showToast({ title: errorText(e, this.$t('fileTree.restoreFailed'), { fixed: true }), icon: 'none' })
        }
    },

    // 构建树形视图。分组/递归的纯逻辑抽在 utils/fileTreeBuild.js（node:test 单测，
    // 见 tests/evidence/treeBuild.test.mjs）：此前每递归一层都对全量 allFiles 做一次
    // filter+sort，千节点树、多层展开时是 O(N × 展开文件夹数)；现在先一次 O(N) 按
    // parentId 分组，递归只在分组表里取子集。
    buildTreeView(allFiles, parentId, expandAll = false) {
      const byParent = groupByParent(allFiles)
      const compareFn = (a, b) => {
         // 文件夹始终置顶
         if (a.isFolder && !b.isFolder) return -1
         if (!a.isFolder && b.isFolder) return 1

         let result = 0
         if (this.sortMode === 'date') {
            // Newest first by default in 'date' mode?
            // Existing was timeB - timeA. We now make it controllable.
            const timeA = new Date(a.updatedAt || a.createdAt || 0).getTime()
            const timeB = new Date(b.updatedAt || b.createdAt || 0).getTime()
            result = timeA - timeB
         } else if (this.sortMode === 'type') {
            // 按类型 A-Z
            const typeA = (a.fileType || '').toLowerCase()
            const typeB = (b.fileType || '').toLowerCase()
            if (typeA !== typeB) {
              result = typeA.localeCompare(typeB)
            } else {
              result = (a.name || '').localeCompare(b.name || '', 'zh-CN', { numeric: true })
            }
         } else {
            // 默认：按名称 A-Z (中文拼音)
            result = (a.name || '').localeCompare(b.name || '', 'zh-CN', { numeric: true })
         }

         // Date mode default desc (newest first)
         if (this.sortMode === 'date') {
            return this.sortOrder === 'asc' ? result : -result
         }

         return this.sortOrder === 'desc' ? -result : result
      }
      return buildTreeFromGroups(byParent, parentId, compareFn, id => expandAll || this.expandedFolders.has(id))
    },
    setSortMode(mode) {
      this.sortMode = mode
      this.showSortMenu = false
      // 触发重绘
      this.refreshTreeView()
    },
    toggleSortOrder() {
      this.sortOrder = this.sortOrder === 'asc' ? 'desc' : 'asc'
      uni.showToast({
        title: this.sortOrder === 'asc' ? this.$t('fileTree.ascOrder') : this.$t('fileTree.descOrder'),
        icon: 'none'
      })
      this.refreshTreeView()
    },
    refreshTreeView() {
      if (this.showTree && Array.isArray(this.allFiles) && this.allFiles.length > 0) {
        this.files = this.buildTreeView(this.allFiles, this.parentId)
        this.scheduleRefCountsFetch()
      } else {
        this.loadFiles()
      }
    },
    // 切换文件夹展开/收起
    /**
     * 根级 `_模板` 文件夹（dev-board#112）：模板画像的权威存放处，换模板图标 + 悬浮说明。
     * 只认根级同名文件夹——子目录里叫 _模板 的只是普通文件夹，画像解析也不会去读它。
     */
    isTemplateFolder(item) {
      return !!(item && item.isFolder && item.name === '_模板' && item.parentId == null)
    },
    toggleFolder(folderId) {
      if (this.expandedFolders.has(folderId)) {
        this.expandedFolders.delete(folderId)
      } else {
        this.expandedFolders.add(folderId)
      }
      // 重新构建树形视图
      if (this.showTree && this.allFiles.length > 0) {
        this.files = this.buildTreeView(this.allFiles, this.parentId)
        this.saveSnapshotToCache()
        this.scheduleRefCountsFetch()
      }
    },
    // 窗口化渲染的分组 key：根（null/undefined/0）统一归一成 '__root__'，
    // 与 utils/fileTreeBuild.js 的 normalizeParentId 语义一致。
    windowParentKey(parentId) {
      return (parentId === null || parentId === undefined || parentId === 0) ? '__root__' : String(parentId)
    },
    // 「展开更多」：每点一次给该文件夹的渲染上限加 200，直到全部展开。
    revealMore(folderId) {
      const key = this.windowParentKey(folderId)
      const current = this.revealCounts[key] || 100
      this.revealCounts = { ...this.revealCounts, [key]: current + 200 }
      this.saveSnapshotToCache()
      this.scheduleRefCountsFetch()
    },
    // 「被引用 N 次」角标：树刷新/展开更多后，对当前渲染的文件 id 分批拉取引用计数。
    // 防抖/去重/过期丢弃/缺失置 0 的规则在 utils/fileTreeRefCounts.js（有 node 测试）。
    // 接口不存在或出错时静默不显示角标，不 mock 后端。
    scheduleRefCountsFetch({ reload = false } = {}) {
      if (!this.projectId) return
      if (!this._refCountsFetcher) {
        this._refCountsFetcher = createRefCountsFetcher({
          fetch: (projectId, ids) => evidenceRefCounts(projectId, ids),
          apply: (counts) => { this.refCounts = { ...this.refCounts, ...counts } }
        })
      }
      const ids = this.windowedDisplayFiles
        .filter(f => !f.__loadMore && !f.isFolder)
        .map(f => f.id)
      this._refCountsFetcher.schedule(this.projectId, ids, { reload })
    },
    // 计算项目的缩进（用于树形结构）
    getItemPadding(item) {
      if (this.isTagView || !this.showTree || !item) return '0'
      // 走 allFilesById Map O(1) 反查父节点，避免每行渲染 O(N) 线性扫描 30,000 个节点
      const byId = this.allFilesById
      let depth = 0
      let current = item
      while (current && current.parentId !== null && current.parentId !== undefined && current.parentId !== 0 && depth < 30) {
        depth++
        current = byId.get(current.parentId)
        if (!current) break
      }
      return `${depth * 24}rpx`
    },
    // 为选择器设计的新建文件夹逻辑
    async handleSelectorCreateFolder() {
      if (!this.projectId) return

      try {
        const pId = this.tempSelectedParent // 这个是当前的高亮选中项
        const folderName = this.$t('fileTree.newFolder')
        // 1. 创建文件夹
        const res = await createFolder(this.projectId, pId, folderName)
        const newFolderId = res.id || res.data?.id

        // 2. 刷新列表
        await this.loadFiles()

        // 3. 展开父节点
        if (pId) {
          this.folderSelectorExpanded = {
            ...this.folderSelectorExpanded,
            [String(pId)]: true
          }
        } else {
          // 如果是根目录创建，确保根也是展开的
          this.folderSelectorExpanded = {
            ...this.folderSelectorExpanded,
            ['root']: true
          }
        }

        // 4. 进入重命名模式
        this.$nextTick(() => {
          this.renamingId = newFolderId
          this.tempRenameValue = folderName
        })

      } catch (error) {
        console.error('新建文件夹失败:', error)
        uni.showToast({ title: errorText(error, this.$t('fileTree.newFolderFailed'), { fixed: true }), icon: 'none' })
      }
    },
    // 切换选择器中某个文件夹的展开/收起
    toggleFolderSelectorExpand(folderId) {
      const sId = String(folderId)
      const isRoot = sId === 'root'
      const current = this.folderSelectorExpanded[sId]

      // 根目录默认是展开的 (undefined 或 true)
      // 其他目录默认是收起的 (undefined 或 false)
      let nextState
      if (isRoot) {
        nextState = current === false ? true : false
      } else {
        nextState = current === true ? false : true
      }

      this.folderSelectorExpanded = {
        ...this.folderSelectorExpanded,
        [sId]: nextState
      }
    },
    isChecked(id) {
      return !!this.checkedMap[String(id)]
    },
    getCheckState(item) {
      if (!this.selectionMode || !item) return 'unchecked'
      if (!item.isFolder) {
        return this.isChecked(item.id) ? 'checked' : 'unchecked'
      }

      // 显示态按子孙里的叶子（文件与空文件夹）推，不看文件夹自己的 id（dev-board#988）：
      // 逐个勾满子项时集合里没有文件夹 id，但界面要显示已勾；空文件夹没有叶子，看它自己
      const index = this.buildChildIndex()
      let total = 0
      let checked = 0
      const stack = [String(item.id)]
      while (stack.length) {
        const kids = index.get(stack.pop()) || []
        kids.forEach(k => {
          const key = String(k.id)
          if (k.isFolder && index.has(key)) { stack.push(key); return }
          total++
          if (this.isChecked(key)) checked++
        })
      }
      if (!total) return this.isChecked(item.id) ? 'checked' : 'unchecked'
      if (checked === 0) return 'unchecked'
      if (checked === total) return 'checked'
      return 'indeterminate'
    },
    // 勾选树用的节点表：回收站视图的节点只在 recycleBin 里（allFiles 来自 getFileTree，
    // 后端只给未删除的），否则回收站里勾文件夹不带子孙、取消子项找不到祖先（dev-board#988）
    checkTreeNodes() {
      if (this.viewMode === 'recycle') return Array.isArray(this.recycleBin) ? this.recycleBin : []
      return Array.isArray(this.allFiles) && this.allFiles.length ? this.allFiles : (Array.isArray(this.files) ? this.files : [])
    },
    // 子项索引：String(parentId) → children（根为 null）。同一次计算里建一次、各处复用
    buildChildIndex(nodes = this.checkTreeNodes()) {
      const index = new Map()
      nodes.forEach(f => {
        const pid = f.parentId == null ? null : String(f.parentId)
        if (!index.has(pid)) index.set(pid, [])
        index.get(pid).push(f)
      })
      return index
    },
    getDescendantIds(folderId, includeSelf = false, index = this.buildChildIndex()) {
      const result = []
      if (includeSelf) result.push(folderId)
      const stack = [String(folderId)]
      while (stack.length) {
        const kids = index.get(stack.pop()) || []
        kids.forEach(k => {
          result.push(k.id)
          if (k.isFolder) stack.push(String(k.id))
        })
      }
      return result
    },
    toggleChecked(item) {
      if (!this.selectionMode) return
      if (!item || item.id == null) return

      // 文件夹：联动勾选/取消其全部子孙
      if (item.isFolder) {
        const state = this.getCheckState(item)
        const index = this.buildChildIndex()
        const ids = this.getDescendantIds(item.id, true, index)
        const next = { ...this.checkedMap }
        if (state === 'checked') {
          ids.forEach(id => delete next[String(id)])
        } else {
          ids.forEach(id => { next[String(id)] = true })
        }
        this.normalizeFolderChecks(next, index)
        this.checkedMap = next
        this.$emit('checked-change', this.checkedIds)
        return
      }

      const key = String(item.id)
      const next = { ...this.checkedMap }
      if (next[key]) {
        delete next[key]
      } else {
        next[key] = true
      }
      this.normalizeFolderChecks(next)
      this.checkedMap = next
      this.$emit('checked-change', this.checkedIds)
    },
    // 子项没勾满的文件夹退出 checkedMap（dev-board#988）。checkedMap 里有文件夹 id =
    // 「整个文件夹」：批量删除 / 移动 / 创建副本 / 加入 AI 对话都拿它当根、后端按文件夹级联，
    // 半选的文件夹若还留着自己的 id，用户特意取消的子项会被一起带走。
    // 只删不补：逐个勾满子项时不把文件夹加进来——用户勾的是那几份文件，不是容器（补进来会让
    // 复制多出一份「文件夹副本」、移动把子项从文件夹里拔出、回收站彻底删除带走没勾的文件夹）。
    // 「已勾」的显示态由 getCheckState 按子孙推出，不依赖这里。
    normalizeFolderChecks(next, index = this.buildChildIndex()) {
      const nodes = index
      const covered = (node, seen) => {
        const key = String(node.id)
        if (!next[key]) return false
        const kids = nodes.get(key)
        if (!node.isFolder || !kids || seen.has(key)) return true
        seen.add(key)
        let all = true
        kids.forEach(c => { if (!covered(c, seen)) all = false })
        if (!all) delete next[key]
        return all
      }
      const seen = new Set()
      nodes.forEach(kids => kids.forEach(f => {
        if (f.isFolder && next[String(f.id)] && !seen.has(String(f.id))) covered(f, seen)
      }))
    },
    onFileDoubleClick(event) {
      if (this.selectionMode || this.viewMode === 'recycle' || this.renamingId != null || event.metaKey || event.ctrlKey || event.shiftKey || this.isTreeControlTarget(event.target)) return
      const row = event.target?.closest?.('.tree-item[data-file-id]')
      const item = this.displayFiles.find(file => String(file.id) === row?.getAttribute('data-file-id'))
      if (item && !item.isFolder && !this.explainLocalOnly(item)) this.$emit('file-open', item)
    },
    handleItemClick(item, event) {
      if (!item) return

      const now = Date.now()
      // Double Click Detection: Toggle Folder
      if (this.lastClickItemId === item.id && (now - this.lastClickTime < 350)) {
        if (item.isFolder) {
          this.toggleFolder(item.id)
        }
        // Clear logic
        this.lastClickTime = 0
        this.lastClickItemId = null
        return
      }

      this.lastClickItemId = item.id
      this.lastClickTime = now

      if (this.selectionMode) {
        this.toggleChecked(item)
        return
      }

      // Cmd/Ctrl 多选逻辑
      // 使用 try-catch 包裹事件属性访问，避免 WPS iframe 的跨域错误
      // uni-h5 把 <view> 上的 click 重建成普通对象、只补坐标，metaKey/ctrlKey 不在里面
      // （@dcloudio/uni-h5 normalizeClickEvent）——回调里没有就读正在派发的原生事件
      // window.event（同 fileOpenTabs.js 的 mouseButtonOf），否则 ⌘+点击一路走单选分支
      // 把文件打开了（v0.49.0 BUG-73）。兜底只认 click：handleKeyDown 方向键移动也调本方法
      // （不带 event），那时 window.event 是 keydown，按住 ⌘ 按方向键不能变成加选。
      let isMultiSelect = false
      try {
        let native = (event && typeof event.metaKey === 'boolean') ? event : null
        if (!native && typeof window !== 'undefined' && window.event && window.event.type === 'click') {
          native = window.event
        }
        isMultiSelect = !!(native && (native.metaKey || native.ctrlKey))
      } catch (e) {
        // 忽略跨域访问错误（WPS iframe 可能会拦截事件）
        console.warn('检测多选键时出错:', e)
      }

      if (isMultiSelect) {
        // 阻止事件继续传播，避免触发 WPS iframe 的处理逻辑
        if (event && typeof event.stopPropagation === 'function') {
          event.stopPropagation()
        }
        if (event && typeof event.preventDefault === 'function') {
          event.preventDefault()
        }

        // 多选模式：切换当前项的选中状态
        const idx = this.multiSelectedIds.indexOf(item.id)
        if (idx >= 0) {
          this.multiSelectedIds.splice(idx, 1)
        } else {
          this.multiSelectedIds.push(item.id)
        }
        // 多选时也更新 selectedFileId 为最后选中的
        if (this.multiSelectedIds.length > 0) {
          this.selectedFileId = this.multiSelectedIds[this.multiSelectedIds.length - 1]
        }
        this.$emit('multi-select-change', this.multiSelectedIds)
        return
      }

      // 单选模式：清空多选，只选中当前
      this.multiSelectedIds = [item.id]
      this.selectedFileId = item.id
      // C12（lane C r2）：单击就会打开文件。同事那份占位在本机没有字节：点它只选中并说明原因，
      // 不打开播放器、不成为「当前文档」；方向键经过（不带 event）只选中，不弹窗。
      if (!item.isFolder && this.isColleaguePlaceholder(item)) {
        if (event) this.explainLocalOnly(item)
      } else {
        this.$emit('file-select', item)
      }

      // Update Active Folder for Creation Context
      if (item.isFolder) {
        this.activeFolderId = item.id
      } else {
        this.activeFolderId = item.parentId
      }
    },
    selectAll() {
      if (!this.selectionMode) return
      const next = {}
      // Select all currently displayed files (respecting viewMode and filter)
      const list = this.displayFiles || []
      list.forEach(f => {
        next[String(f.id)] = true
        // If it's a folder, select all its descendants too (hierarchical check)
        if (f.isFolder) {
            const descendantIds = this.getDescendantIds(f.id, true)
            descendantIds.forEach(did => next[String(did)] = true)
        }
      })
      this.checkedMap = next
      this.$emit('checked-change', this.checkedIds)
    },
    clearChecked() {
      this.checkedMap = {}
      this.pendingBatchAction = null
      this.batchTargetParentId = null
      this.$emit('checked-change', [])
    },
    // 发批量请求前按当前文件树再核一次：整个文件夹勾着之后 loadFiles / 外部同步加进来的新文件
    // 没勾，文件夹 id 却还在 checkedMap 里，不核的话批量操作会带上它们（dev-board#988）
    normalizedCheckedIds() {
      const map = {}
      this.checkedIds.forEach(id => { map[String(id)] = true })
      this.normalizeFolderChecks(map)
      return this.checkedIds.filter(id => map[String(id)])
    },
    openBatchAction(action) {
      const ids = this.normalizedCheckedIds()
      if (!ids.length) return

      if (action === 'delete') {
        this.deleteBatchIds = ids
        this.deleteMode = this.viewMode === 'recycle' ? 'hard' : 'soft'
        this.deleteIsBatch = true
        this.showDeleteConfirmDialog()
        return
      }

      this.contextActionIds = null
      this.pendingBatchAction = action
      this.batchTargetParentId = null
      this.showFolderSelector = true
    },
    async executeBatchAction() {
      const action = this.pendingBatchAction
      // 文件夹连子孙都勾着时只发文件夹本身（与右键 contextTargetItems 一致）：
      // 原样发 [F,a,b] 复制会多出单独的 a、b，移动会把 a、b 从 F 里拔出来
      const ids = this.contextActionIds || collapseToTopmostSelected(this.normalizedCheckedIds(), this.checkTreeNodes()).roots
      this.contextActionIds = null
      if (!action || !ids.length) return
      try {
        const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
        const targetParentId = this.batchTargetParentId
        if (action === 'move' || action === 'cut') {
          const res = await batchMoveFiles(projectId, ids, targetParentId)
          const movedFiles = (res && res.data && Array.isArray(res.data.files)) ? res.data.files : []
          const occupiedCount = movedFiles.filter((f) => !parentIdsEqual(f && f.parentId, targetParentId)).length
          if (occupiedCount > 0) {
            uni.showToast({
              title: occupiedCount === 1
                ? this.$t('workbenchOps.fileMoveOccupied')
                : this.$t('workbenchOps.filesMoveOccupiedCount', { count: occupiedCount }),
              icon: 'none'
            })
          } else {
            uni.showToast({ title: this.$t('fileTree.moveSuccess'), icon: 'success' })
          }
        } else if (action === 'copy') {
          await batchCopyFiles(projectId, ids, targetParentId)
          uni.showToast({ title: this.$t('fileTree.copySuccess'), icon: 'success' })
        }
        this.clearChecked()
        await this.loadFiles()
      } catch (e) {
        console.error('批量操作失败:', e)
        uni.showToast({ title: errorText(e, this.$t('fileTree.batchOpFailed')), icon: 'none' })
      }
    },
    handleContextMenu(item, event) {
      if (this.viewMode === 'recycle') {
        if (!event || !item) return
        event.preventDefault()
        event.stopPropagation()
        this.closeContextMenu()
        // 同正常菜单：右键落在多选里的一项上，作用于整组（#988 回收站多选）
        const current = this.currentSelectedIds()
        const inSelection = current.length > 1 && current.some(id => String(id) === String(item.id))
        this.recycleMenu = { visible: true, x: event.clientX || event.pageX || 0, y: event.clientY || event.pageY || 0, item, selectionIds: inSelection ? current.slice() : [item.id] }
        return
      }
      // 右键：展开文件夹（保持原有功能）
      if (item && item.isFolder && this.showTree && !this.expandedFolders.has(item.id)) {
        this.toggleFolder(item.id)
      }

      // 显示右键菜单
      if (event && item) {
        event.preventDefault()
        event.stopPropagation()

        // 右键落在当前多选（批量选择态的勾选 / ⌘ 加选）里的一项上：菜单作用于整组；
        // 否则只作用于这一项（v0.49.0 BUG-73：批量选择态的勾选在 checkedMap，
        // 以前这里只看 multiSelectedIds，右键一下就把多选重置成了单项）。
        const current = this.currentSelectedIds()
        const inSelection = current.length > 1 && current.some(id => String(id) === String(item.id))
        if (!inSelection && !this.multiSelectedIds.includes(item.id)) {
          this.multiSelectedIds = [item.id]
          this.selectedFileId = item.id
        }

        this.closeCtxSub()
        this.contextMenu = {
          visible: true,
          x: event.clientX || event.pageX || 0,
          y: event.clientY || event.pageY || 0,
          targetItem: item,
          selectionIds: inSelection ? current.slice() : [item.id]
        }
        this.$nextTick(() => this.clampContextMenu())
      }
    },

    // 菜单贴着点击点打开，靠近窗口底部/右侧时整体挪回可视区（项多时不再被截掉）
    clampContextMenu() {
      const el = typeof document !== 'undefined' && document.querySelector('.context-menu:not(.context-menu-flyout)')
      if (!el || !this.contextMenu.visible) return
      const r = el.getBoundingClientRect()
      this.contextMenu.x = Math.max(8, Math.min(this.contextMenu.x, window.innerWidth - r.width - 8))
      this.contextMenu.y = Math.max(8, Math.min(this.contextMenu.y, window.innerHeight - r.height - 8))
    },

    // 子菜单浮层：贴在触发行右侧（放不下翻到左侧），与行顶对齐
    openCtxSub(key) {
      this.clearCtxAimTimer()
      if (this.ctxSub === key) return
      this.ctxSub = key
      this.$nextTick(() => {
        if (typeof document === 'undefined' || this.ctxSub !== key) return
        const row = document.querySelector(`.context-menu [data-sub="${key}"]`)
        const flyout = document.querySelector('.context-menu-flyout')
        if (!row || !flyout) return
        const root = row.closest('.context-menu').getBoundingClientRect()
        const rowRect = row.getBoundingClientRect()
        const rect = flyout.getBoundingClientRect()
        this.ctxSubSide = root.right + 2 + rect.width <= window.innerWidth - 8 ? 'right' : 'left'
        const x = this.ctxSubSide === 'right' ? root.right + 2 : root.left - rect.width - 2
        this.ctxSubPos = { x, y: Math.max(8, Math.min(rowRect.top - 5, window.innerHeight - rect.height - 8)) }
        this.ctxAimOrigin = null
      })
    },

    closeCtxSub() {
      this.clearCtxAimTimer()
      this.ctxSub = null
    },

    clearCtxAimTimer() {
      clearTimeout(this.ctxAimTimer)
      this.ctxAimTimer = null
    },

    // 指针离开子菜单的触发行：朝浮层斜移时宽限 350ms，否则立即收起（menu-aim，同 ExplorerCreateMenu）
    onCtxPointerMove(event) {
      if (!this.ctxSub || typeof document === 'undefined') return
      const row = event.target && event.target.closest && event.target.closest('[data-sub]')
      if (row) {
        this.ctxAimOrigin = { x: event.clientX, y: event.clientY }
        return
      }
      const flyout = document.querySelector('.context-menu-flyout')
      if (!flyout) return
      if (isWithinSubmenuAim({ x: event.clientX, y: event.clientY }, this.ctxAimOrigin, flyout.getBoundingClientRect(), this.ctxSubSide)) {
        this.clearCtxAimTimer()
        this.ctxAimTimer = setTimeout(() => this.closeCtxSub(), 350)
      } else {
        this.closeCtxSub()
      }
    },

    // 其他 › 复制路径（本机绝对路径，同「在访达中显示」走 /local-path）/ 复制相对路径（项目内路径）
    async handleContextCopyPath(relative) {
      const item = this.contextMenu && this.contextMenu.targetItem
      this.closeContextMenu()
      if (!item) return
      if (relative) {
        const parts = []
        for (let cur = item; cur; cur = cur.parentId != null ? this.allFiles.find(f => String(f.id) === String(cur.parentId)) : null) {
          parts.unshift(cur.name)
        }
        copyToClipboard(parts.join('/'), 'fileTree.pathCopied')
        return
      }
      try {
        const res = await getFileLocalPath(item.id)
        const path = res && res.data && res.data.path
        if (!path) throw new Error(this.$t('workbench.fileNotOnDisk'))
        copyToClipboard(path, 'fileTree.pathCopied')
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('fileTree.copyPathFailed')), icon: 'none' })
      }
    },

    /**
     * 关闭右键菜单
     */
    closeContextMenu() {
      this.contextMenu.visible = false
      this.contextMenu.targetItem = null
      this.closeCtxSub()
    },
    closeRecycleMenu() {
      this.recycleMenu = { visible: false, x: 0, y: 0, item: null, selectionIds: [] }
    },
    async onRecycleMenu(action) {
      const { item, selectionIds } = this.recycleMenu
      this.closeRecycleMenu()
      if (!item) return
      if (selectionIds.length <= 1) {
        if (action === 'restore') await this.restoreFile(item)
        else await this.permDeleteFile(item)
        return
      }
      if (action === 'delete') {
        this.deleteBatchIds = selectionIds.slice()
        this.deleteMode = 'hard'
        this.deleteIsBatch = true
        await this.showDeleteConfirmDialog()
        return
      }
      // 文件夹的还原向下级联：只还原最上层的选中项，子孙跟着出来
      for (const id of collapseToTopmostSelected(selectionIds, this.recycleBin).roots) {
        const target = this.recycleBin.find(f => String(f.id) === String(id))
        if (target) await this.restoreFile(target)
      }
      this.clearChecked()
    },
    // Esc 关右键菜单（巡检 1202-2235）。确认框开着时让它先处理
    onContextMenuKeydown(e) {
      if (!e || e.key !== 'Escape' || e.defaultPrevented || e.isComposing) return
      if (!this.contextMenu.visible && !this.recycleMenu.visible) return
      if (typeof document !== 'undefined' && document.querySelector('.awd-dlg-mask')) return
      e.preventDefault()
      e.stopPropagation()
      this.closeContextMenu()
      this.closeRecycleMenu()
    },

    /** 当前多选：批量选择态读勾选（checkedMap），否则读 ⌘ 加选（multiSelectedIds） */
    currentSelectedIds() {
      const ids = this.selectionMode ? this.checkedIds : this.multiSelectedIds
      if (!this.isTagView) return ids
      const visible = new Set(this.displayFiles.map(file => String(file.id)))
      return ids.filter(id => visible.has(String(id)))
    },

    /** 右键菜单是否作用于多项（决定显示「已选 N 项」与只留批量项） */
    isContextMulti() {
      const ids = this.contextMenu && this.contextMenu.selectionIds
      return Array.isArray(ids) && ids.length > 1
    },

    /** 右键菜单作用的条目：文件夹连子孙都勾上时只算文件夹本身，子孙不重复作用 */
    contextTargetItems() {
      const ids = (this.contextMenu && this.contextMenu.selectionIds) || []
      const list = this.checkTreeNodes()
      const { roots } = collapseToTopmostSelected(ids, list)
      return roots.map(id => list.find(f => String(f.id) === String(id))).filter(Boolean)
    },

    // 多选时整组一次交给宿主（数组），宿主逐个挂进上下文、只弹一条汇总提示；
    // 逐个 emit 会让「已添加: X」一条条互相顶掉只剩最后一条
    handleContextAddToAi() {
      const items = this.contextTargetItems()
      if (items.length > 1) this.$emit('add-to-ai', items)
      else if (items.length === 1) this.$emit('add-to-ai', items[0])
      this.closeContextMenu()
    },

    async handleContextDuplicate() {
      const items = this.contextTargetItems()
      this.closeContextMenu()
      await this.handleDuplicate(items)
    },

    canOcrContext() {
      if (!this.contextMenu || !this.contextMenu.targetItem) return false
      return canOcrItems(this.contextTargetItems(), this.viewMode)
    },

    // 整组一次交给宿主：逐个 emit 会各开一批、互相抢进度与云端告知
    handleContextOcr(action) {
      const items = this.contextTargetItems()
      this.closeContextMenu()
      if (canOcrItems(items, this.viewMode)) this.$emit('ocr-files', { action, items })
    },

    canConvertContextToPdf() {
      if (this.isContextMulti()) return false
      const item = this.contextMenu && this.contextMenu.targetItem
      return canConvertItemToPdf(item, this.viewMode)
    },

    canMergeContextToPdf() {
      if (!this.isContextMulti()) return false
      return canMergeItemsToPdf(this.contextTargetItems(), this.viewMode)
    },

    canPrintContext() {
      return !this.isContextMulti() && canPrintItem(this.contextMenu && this.contextMenu.targetItem, this.viewMode)
    },

    canMoveContext() {
      return !!(this.contextMenu && this.contextMenu.targetItem) && canMoveItems(this.contextTargetItems(), this.viewMode)
    },

    canCompressContext() {
      return !!(this.contextMenu && this.contextMenu.targetItem) && canCompressItems(this.contextTargetItems(), this.viewMode)
    },

    canExtractContext() {
      return !this.isContextMulti() && canExtractItem(this.contextMenu && this.contextMenu.targetItem, this.viewMode)
    },

    async handleContextPrint() {
      const item = this.contextMenu && this.contextMenu.targetItem
      this.closeContextMenu()
      if (!item || !this.projectId) return
      uni.showLoading({ title: this.$t('fileTree.preparingPrint') })
      try {
        const blob = await fetchPrintablePdf(this.projectId, item.id)
        uni.hideLoading()
        printPdfBlob(blob)
      } catch (e) {
        console.error('打印失败:', e)
        uni.hideLoading()
        uni.showToast({ title: errorText(e, this.$t('fileTree.printFailed')), icon: 'none' })
      }
    },

    // 复用批量选择的「选择文件夹」弹窗；对象取右键作用的条目而不是勾选
    handleContextMove() {
      const ids = this.contextTargetItems().map(f => f.id)
      this.closeContextMenu()
      if (!ids.length) return
      this.pendingBatchAction = 'move'
      this.batchTargetParentId = null
      this.showFolderSelector = true
      this.contextActionIds = ids
    },

    async handleContextCompress() {
      const ids = this.contextTargetItems().map(f => f.id)
      this.closeContextMenu()
      if (!ids.length || !this.projectId) return
      await this.runContextCreateAction('fileTree.compressing', () => compressFilesToZip(this.projectId, ids), 'fileTree.compressSuccess', 'fileTree.compressFailed')
    },

    async handleContextExtract() {
      const item = this.contextMenu && this.contextMenu.targetItem
      this.closeContextMenu()
      if (!item || !this.projectId) return
      await this.runContextCreateAction('fileTree.extracting', () => extractArchive(this.projectId, item.id), 'fileTree.extractSuccess', 'fileTree.extractFailed')
    },

    // 压缩/解压：都在原位置新建一项，完成后刷新并定位到它
    async runContextCreateAction(loadingKey, call, successKey, failKey) {
      uni.showLoading({ title: this.$t(loadingKey) })
      try {
        const res = await call()
        const created = res && (res.data || res)
        await this.loadFiles()
        this.$emit('files-changed')
        if (created && created.id != null) this.revealFile(created.id)
        uni.hideLoading()
        uni.showToast({ title: this.$t(successKey, { name: (created && created.name) || '' }), icon: 'none' })
      } catch (e) {
        console.error(failKey, e)
        uni.hideLoading()
        uni.showToast({ title: errorText(e, this.$t(failKey)), icon: 'none' })
      }
    },

    async handleContextConvertToPdf() {
      const item = this.contextMenu && this.contextMenu.targetItem
      this.closeContextMenu()
      if (!item || !this.projectId) return
      const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
      if (typeof uni !== 'undefined' && typeof uni.showLoading === 'function') {
        uni.showLoading({ title: this.$t('fileTree.convertingToPdf') })
      }
      try {
        const res = await convertFileToPdf(projectId, item.id)
        const created = res && (res.data || res)
        await this.loadFiles()
        this.$emit('files-changed')
        if (created && created.id != null) {
          this.revealFile(created.id)
        }
        uni.showToast({
          title: pdfDoneTitle(res, (k, p) => this.$t(k, p), 'fileTree.convertToPdfSuccess'),
          icon: 'none',
          duration: res && res.revisionsHidden ? 5000 : 1500
        })
      } catch (e) {
        console.error('转 PDF 失败:', e)
        uni.hideLoading()
        // 本机没有 LibreOffice（dev-board#2608）：直接走内置引擎，不先弹「转 PDF 失败」
        const fallback = this.builtInPdfExport ? builtInPdfFallbackTarget(e, [item]) : null
        if (fallback) {
          if (this.projectId === projectId) this.$emit('file-export-pdf', fallback)
          return
        }
        uni.showModal(pdfConversionRecoveryOptions({
          error: e, items: [item], t: (key) => this.$t(key), canRecover: this.builtInPdfExport,
          openFile: (file) => this.$emit('file-open', file),
          exportFile: (file) => { if (this.projectId === projectId) this.$emit('file-export-pdf', file) },
        }))
      } finally {
        if (typeof uni !== 'undefined' && typeof uni.hideLoading === 'function') {
          uni.hideLoading()
        }
      }
    },

    /** 收起本面板的合并进度。换项目、卸载时合并请求照常跑完，只是不再改提示。 */
    stopMergeProgress() {
      if (!this._mergeRun) return
      this._mergeRun.stop()
      this._mergeRun = null
      uni.hideLoading()
    },

    async handleContextMergeToPdf() {
      const items = this.contextTargetItems()
      this.closeContextMenu()
      if (!Array.isArray(items) || items.length < 2 || !this.projectId) return
      const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
      // 进度提示全局只有一条：两次合并同时跑，份数会互相覆盖（dev-board#2485）
      if (this._mergeRun) {
        uni.showToast({ title: this.$t('fileTree.mergeBusy'), icon: 'none' })
        return
      }
      const fileIds = items.map(f => f.id)
      const progressId = `${Date.now()}-${Math.random().toString(36).slice(2)}`
      // 合并可能在离开项目后才结束，那时 this.$t 已随组件卸载被删，结果提示用全局的 t$
      const run = {}
      const current = () => this._mergeRun === run
      this._mergeRun = run
      run.stop = trackMergeProgress({
        total: fileIds.length,
        show: (n, total) => uni.showLoading({ title: this.$t('fileTree.mergingToPdf', { n, total }) }),
        read: () => getMergePdfProgress(projectId, progressId).then(res => res.data.current),
      })
      try {
        const res = await mergeFilesToPdf(projectId, fileIds, progressId).finally(run.stop)
        const created = res && (res.data || res)
        if (current()) {
          await this.loadFiles()
          this.$emit('files-changed')
        }
        if (current() && created && created.id != null) {
          this.revealFile(created.id)
        }
        uni.showToast({
          title: pdfDoneTitle(res, t$, 'fileTree.mergeToPdfSuccess'),
          icon: 'none',
          duration: res && res.revisionsHidden ? 5000 : 1500
        })
      } catch (e) {
        console.error('合并为 PDF 失败:', e)
        const canRecover = current() && this.builtInPdfExport
        if (current()) this.stopMergeProgress()
        uni.showModal(pdfConversionRecoveryOptions({
          error: e, items, t: t$, canRecover,
          openFile: (file) => this.$emit('file-open', file),
          exportFile: (file) => { if (this.projectId === projectId) this.$emit('file-export-pdf', file) },
        }))
      } finally {
        if (current()) this.stopMergeProgress()
      }
    },

    async handleContextDelete() {
      const multi = this.isContextMulti()
      const ids = ((this.contextMenu && this.contextMenu.selectionIds) || []).slice()
      const item = this.contextMenu && this.contextMenu.targetItem
      this.closeContextMenu()
      if (!multi) {
        if (item) await this.handleDelete(item)
        return
      }
      if (!this.projectId) {
        uni.showToast({ title: this.$t('fileTree.projectIdMissing'), icon: 'none' })
        return
      }
      this.deleteBatchIds = ids
      this.deleteMode = this.viewMode === 'recycle' ? 'hard' : 'soft'
      this.deleteIsBatch = true
      await this.showDeleteConfirmDialog()
    },

    /**
     * 检查是否可以进行文档对比（选中恰好 2 个文档文件）
     */
    canCompareDocuments() {
      const ids = this.currentSelectedIds()
      if (ids.length !== 2) return false
      const docTypes = ['doc', 'docx']
      const selectedFiles = this.getSelectedDocumentFiles()
      return selectedFiles.length === 2 && selectedFiles.every(f => !f.isFolder && docTypes.includes((f.fileType || '').toLowerCase()))
    },

    /**
     * 右键「语音转文字」项的判定：音频 ∪ 视频（dev-board#1024）。表在 utils/audioAttachment.js
     * （dev-board#814 起前端只此一份，与后端 MeetingRecordingService 的 AUDIO/VIDEO_EXTENSIONS
     * 由测试逐项对拍）——AI 对话那边判「这个附件要不要提示先转写」用的是同一个判据。
     */
    isTranscribableMedia(item) {
      return isTranscribableMediaItem(item)
    },

    /**
     * 获取选中的两个文档文件
     */
    getSelectedDocumentFiles() {
      return this.currentSelectedIds().map(id =>
        this.allFiles.find(f => String(f.id) === String(id))
      ).filter(Boolean)
    },

    /**
     * 发起文档对比
     */
    startDocumentCompare() {
      if (!this.canCompareDocuments()) return
      const docs = this.getSelectedDocumentFiles()
      this.$emit('compare-documents', docs)
      this.closeContextMenu()
    },

    /**
     * 定位并展开到指定文件
     * @param {number|string} fileId - 要定位的文件 ID
     * @returns {boolean} 是否成功定位
     */
    revealFile(fileId) {
      if (!fileId) return false

      // 确保文件数据已加载
      if (!this.allFiles || this.allFiles.length === 0) {
        console.warn('[FileTree] revealFile: allFiles 为空，无法定位')
        return false
      }

      // 查找目标文件
      const targetFile = this.allFiles.find(f => f.id === fileId || String(f.id) === String(fileId))
      if (!targetFile) {
        console.warn('[FileTree] revealFile: 未找到文件', fileId)
        return false
      }

      // 获取所有父目录 ID 链
      const parentIds = []
      let current = targetFile
      while (current && current.parentId != null) {
        parentIds.push(current.parentId)
        current = this.allFiles.find(f => f.id === current.parentId)
      }

      // 展开所有父目录
      parentIds.forEach(pid => {
        if (!this.expandedFolders.has(pid)) {
          this.expandedFolders.add(pid)
        }
      })

      // 重新构建树形视图
      if (this.showTree && this.allFiles.length > 0) {
        this.files = this.buildTreeView(this.allFiles, this.parentId)
      }

      // 目标和父目录都可能排在每目录前 100 项之外；先补足渲染窗口，再查 DOM 滚动。
      const revealIds = new Set([targetFile.id, ...parentIds].map(String))
      const counts = new Map()
      for (const file of this.displayFiles) {
        const key = this.windowParentKey(this.isTagView ? null : file.parentId)
        const count = (counts.get(key) || 0) + 1
        counts.set(key, count)
        if (revealIds.has(String(file.id)) && count > (this.revealCounts[key] || 100)) {
          this.revealCounts[key] = count
        }
      }
      this.saveSnapshotToCache()
      this.scheduleRefCountsFetch()

      // 设置选中状态（单选模式）
      this.selectedFileId = targetFile.id
      // 清空多选状态，避免旧文件保留多选样式；但用户 Cmd 多选了 ≥2 项时不覆盖
      // （关标签后同步激活文件会走到这里，不能把多选清掉）
      if (!(Array.isArray(this.multiSelectedIds) && this.multiSelectedIds.length >= 2)) {
        this.multiSelectedIds = [targetFile.id]
      }

      // 延迟滚动到目标元素
      this.$nextTick(() => {
        try {
          const el = this.$el?.querySelector?.(`.tree-item[data-file-id="${targetFile.id}"]`)
          if (el && el.scrollIntoView) {
            el.scrollIntoView({ behavior: 'smooth', block: 'center' })
          }
        } catch (e) {
          // ignore scroll errors
        }
      })

      return true
    },

    selectKeyboardItem(item) {
      if (!item) return
      this.selectedFileId = item.id
      if (!this.selectionMode) {
        this.multiSelectedIds = [item.id]
        this.$emit('multi-select-change', this.multiSelectedIds)
      }
      if (!this.selectionMode && this.viewMode !== 'recycle') this.$emit('file-navigate', item)
      this.activeFolderId = item.isFolder ? item.id : item.parentId
      this.lastClickItemId = null
      this.lastClickTime = 0
      // Reveal a row beyond the per-folder rendering limit before scrolling to it.
      const siblings = this.isTagView ? this.displayFiles : this.displayFiles.filter(f => String(f.parentId) === String(item.parentId))
      const needed = siblings.findIndex(f => String(f.id) === String(item.id)) + 1
      const key = this.windowParentKey(this.isTagView ? null : item.parentId)
      if (needed > (this.revealCounts[key] || 100)) this.revealCounts[key] = needed
      this.$nextTick(() => {
        const rows = this.$el?.querySelectorAll?.('.tree-item[data-file-id]') || []
        const row = Array.from(rows).find(el => el.getAttribute('data-file-id') === String(item.id))
        row?.scrollIntoView?.({ block: 'nearest' })
      })
    },
    async handleKeyDown(event) {
      const e = this.treeInputEvent(event, 'keydown')
      if (!e || e.defaultPrevented || e.isComposing || e.keyCode === 229 || this.renamingId != null) return
      if (this.isTreeControlTarget(e.target) || this.showFolderSelector || this.showTagEditDialog || this.showTagManager || this.showRenameDialog || this.contextMenu.visible || this.createMenuOpen) return
      if (this.keyboardDeletePending || e.altKey || e.shiftKey) return
      const key = e.key
      const deleting = key === 'Delete' || key === 'Backspace'
      if ((e.metaKey || e.ctrlKey) && !deleting && !key?.startsWith('Arrow')) return
      if (!['ArrowDown', 'ArrowUp', 'ArrowLeft', 'ArrowRight', 'Enter', 'Delete', 'Backspace', ' '].includes(key)) return
      const list = this.displayFiles
      if (!list.length) return
      e.preventDefault?.()
      e.stopPropagation?.()
      const idx = list.findIndex(f => String(f.id) === String(this.selectedFileId))
      const cur = idx < 0 ? null : list[idx]
      if (key === ' ') {
        if (!e.repeat && !this.selectionMode && this.viewMode !== 'recycle' && cur && !cur.isFolder) this.$emit('quick-look', cur)
      } else if (key === 'ArrowDown' || key === 'ArrowUp') {
        const next = idx < 0 ? 0 : Math.max(0, Math.min(list.length - 1, idx + (key === 'ArrowDown' ? 1 : -1)))
        this.selectKeyboardItem(list[next])
      } else if (key === 'ArrowLeft' || key === 'ArrowRight') {
        if (!cur) { this.selectKeyboardItem(list[0]); return }
        if (this.viewMode === 'recycle') return
        if (key === 'ArrowLeft') {
          if (cur.isFolder && this.expandedFolders.has(cur.id)) this.toggleFolder(cur.id)
          else this.selectKeyboardItem(list.find(f => String(f.id) === String(cur.parentId)))
        } else if (cur.isFolder) {
          if (!this.expandedFolders.has(cur.id)) this.toggleFolder(cur.id)
          else this.selectKeyboardItem(list.find(f => String(f.parentId) === String(cur.id)))
        }
      } else {
        if (e.repeat) return
        const selected = this.currentSelectedIds()
        const nodes = this.checkTreeNodes()
        const ids = selected.filter(id => (this.selectionMode ? nodes : list).some(f => String(f.id) === String(id)))
        if (key === 'Enter') {
          if (ids.length !== 1 || this.viewMode === 'recycle') return
          const item = nodes.find(f => String(f.id) === String(ids[0]))
          if (item && !item.readOnly) this.handleRename(item)
        } else if (ids.length) {
          if (ids.some(id => nodes.find(f => String(f.id) === String(id))?.readOnly)) return
          this.keyboardDeletePending = true
          try {
            this.deleteMode = this.viewMode === 'recycle' ? 'hard' : 'soft'
            this.deleteIsBatch = ids.length > 1
            this.deleteBatchIds = this.selectionMode ? this.normalizedCheckedIds() : ids
            this.deleteTargetItem = nodes.find(f => String(f.id) === String(ids[0]))
            await this.showDeleteConfirmDialog()
          } finally {
            this.keyboardDeletePending = false
            this.$nextTick(() => this.focusTree())
          }
        }
      }
    },
    // 框选（H5）：在空白区域按下拖动
    onMarqueeStart(e) {
      if (!this.selectionMode) return
      if (!e || e.button !== 0) return
      const target = e.target
      if (target && (target.closest?.('.tree-item') || target.closest?.('.tree-footer'))) return

      this.marquee.active = true
      this.marquee.startX = e.clientX
      this.marquee.startY = e.clientY
      this.marquee.x = e.clientX
      this.marquee.y = e.clientY
      this.marquee.w = 0
      this.marquee.h = 0
      this.clearChecked()
    },
    onMarqueeMove(e) {
      if (!this.selectionMode) return
      if (!this.marquee.active || !e) return
      const x1 = this.marquee.startX
      const y1 = this.marquee.startY
      const x2 = e.clientX
      const y2 = e.clientY
      this.marquee.x = Math.min(x1, x2)
      this.marquee.y = Math.min(y1, y2)
      this.marquee.w = Math.abs(x2 - x1)
      this.marquee.h = Math.abs(y2 - y1)
      // 命中计算一帧只算一次（mousemove 远比帧率密，大树上每次都算会卡）；没有 rAF 的环境同步算
      if (typeof requestAnimationFrame !== 'function') {
        this.applyMarqueeHits()
        return
      }
      if (this._marqueeRaf) return
      this._marqueeRaf = requestAnimationFrame(() => {
        this._marqueeRaf = null
        this.applyMarqueeHits()
      })
    },
    applyMarqueeHits() {
      // rAF 回调：拖动中途退出了选择模式 / 框选已结束，这一帧不再写勾选
      if (!this.marquee.active || !this.selectionMode) return
      const left = this.marquee.x
      const top = this.marquee.y
      const w = this.marquee.w
      const h = this.marquee.h
      try {
        const items = typeof document !== 'undefined' ? document.querySelectorAll('.file-tree .tree-item') : []
        const next = {}
        const nodes = this.checkTreeNodes()
        const byId = new Map(nodes.map(f => [String(f.id), f]))
        const index = this.buildChildIndex(nodes)
        items.forEach(el => {
          const rect = el.getBoundingClientRect()
          const hit = !(rect.right < left || rect.left > left + w || rect.bottom < top || rect.top > top + h)
          if (hit) {
            const id = el.getAttribute('data-file-id')
            if (!id) return
            next[String(id)] = true
            // 框到文件夹 = 整个文件夹（折叠时子项不在视图里，也要一起勾上），与 selectAll 一致
            const node = byId.get(String(id))
            if (node && node.isFolder) this.getDescendantIds(node.id, false, index).forEach(did => { next[String(did)] = true })
          }
        })
        this.normalizeFolderChecks(next, index)
        this.checkedMap = next
        this.$emit('checked-change', this.checkedIds)
      } catch (err) {
        // ignore
      }
    },
    onMarqueeEnd() {
      if (!this.marquee.active) return
      // 还有一帧没算就在松手时补算，保证最终勾选与最后的框一致
      if (this._marqueeRaf) {
        if (typeof cancelAnimationFrame === 'function') cancelAnimationFrame(this._marqueeRaf)
        this._marqueeRaf = null
        this.applyMarqueeHits()
      }
      this.marquee.active = false
    },

    // 供父组件快速同步文件名（例如 WPS 内重命名）
    updateFileName(fileId, newName) {
      if (!fileId || !newName) return
      if (Array.isArray(this.files)) {
        this.files.forEach(f => {
          if (f.id === fileId) f.name = newName
        })
      }
      if (Array.isArray(this.allFiles)) {
        this.allFiles.forEach(f => {
          if (f.id === fileId) f.name = newName
        })
      }
      this.$forceUpdate()
    },
    // 根据文件类型返回图标样式类
    getFileIconClass(item) {
      if (item.isFolder) return 'icon-folder'
      const t = (item.fileType || '').toLowerCase()
      if (t === 'doc' || t === 'docx') return 'icon-word'
      if (t === 'xls' || t === 'xlsx') return 'icon-excel'
      if (t === 'ppt' || t === 'pptx') return 'icon-ppt'
      if (t === 'pdf') return 'icon-pdf'
      return 'icon-file'
    },
    // 根据文件类型返回图标文字（经典 Office 首字母）
    getFileIconLabel(item) {
      if (item.isFolder) return ''
      const t = (item.fileType || '').toLowerCase()
      if (t === 'doc' || t === 'docx') return 'W'
      if (t === 'xls' || t === 'xlsx') return 'X'
      if (t === 'ppt' || t === 'pptx') return 'P'
      if (t === 'pdf') return 'PDF'
      return 'F'
    },
    // #ifdef H5
    externalDragItems(item) {
      const ids = this.currentSelectedIds()
      if (!ids.some(id => String(id) === String(item.id))) return [item]
      const nodes = this.checkTreeNodes()
      // Keep missing members so native drag rejects the whole stale selection.
      return ids.map(id => nodes.find(f => String(f.id) === String(id)))
    },
    onItemPrimeDrag(item) {
      if (!item || item.isFolder || !item.id || this.viewMode === 'recycle') return
      if (!host.fs || typeof host.fs.startDrag !== 'function') return
      for (const file of this.externalDragItems(item)) {
        if (file && !file.isFolder) prefetchLocalFilePath(file.id, getFileLocalPath)
      }
    },
    handleDragStart(e, item, index) {
      console.log('拖拽开始:', index)
      this.dragSequence++
      this.draggedIndex = index
      this.draggedFileId = (item && item.id != null) ? item.id : null
      const selectedIds = this.currentSelectedIds()
      this.draggedFileIds = selectedIds.some(id => String(id) === String(item?.id))
        ? selectedIds.slice() : (item?.id != null ? [item.id] : [])
      this.recordDragStartPoint(e)

      // Fallback: Global variable for environments where dataTransfer is cleared
      // 先在 emit 与 startExternalFileDrag 之前写入，供 LibreOfficeEditor 快照与
      // isExternalFileDrag 识别「这是应用内发起的拖拽」（dev-board#1288）。
      if (typeof document !== 'undefined') {
        try {
          if (item && item.id) {
            document.__checkbaDraggedFile = {
              fileId: item.id,
              name: item.name,
              fileType: item.isFolder ? 'folder' : item.fileType,
              wpsFileId: item.wpsFileId,
              // 暂存区移出时据此回原文件夹（根目录为 null）
              parentId: item.parentId ?? null
            }
          }
        } catch (err) {}
      }

      uni.$emit('file-drag-start')
      // 向外部暴露“拖拽文件开始”（用于 WPS 文档建立关联）
      try {
        if (item && item.id && !item.isFolder) {
          this.$emit('file-drag-start', { id: item.id, name: item.name, fileType: item.fileType, wpsFileId: item.wpsFileId })
        }
      } catch (e) {
        // ignore
      }
      // uni-h5 重建的 <view> 事件不带 dataTransfer，从原生事件回退读取
      const nativeEv = nativeEvent(e)
      const dt = nativeDataTransfer(e)
      if (dt) {
        // 允许 copy/link/move
        dt.effectAllowed = 'all'

        // 自定义拖拽影像：预加载好的小徽标（见 utils/dragImage.js——现场 new Image
        // 来不及加载，Chromium 会回退成整行元素快照，操作图标一起浮在正文上）
        applyDragImage(nativeEv || e)

        // 设置拖拽数据
        try {
          // 1. 基础索引，用于列表内排序
          dt.setData('text/plain', index.toString())

          // 2. 完整文件信息，用于跨组件拖拽（如拖到 WPS）
          if (item && item.id) {
            const fileData = JSON.stringify({
              fileId: item.id,
              name: item.name,
              fileType: item.isFolder ? 'folder' : item.fileType,
              wpsFileId: item.wpsFileId,
              parentId: item.parentId ?? null
            })
            // 标准自定义类型
            dt.setData('application/x-checkba-file', fileData)
            // 兜底
            dt.setData('text/checkba-file-json', fileData)
          }
        } catch (err) {
          // 某些环境可能不支持 setData，静默失败
          console.warn('设置拖拽数据失败:', err)
        }
      }

      // 桌面端原生文件拖出（dev-board#1288）：让微信聊天窗口 / Finder / 资源管理器能直接接收文件
      if (item && item.id && !item.isFolder && this.viewMode !== 'recycle') {
        const items = this.externalDragItems(item)
        const result = startExternalFileDrag(items.length === 1 ? items[0] : items, {
          fs: host.fs,
          event: nativeEv || e,
          baseUrl: getApiBaseUrl(),
          headers: getAuthHeaders(),
          onCleanup: () => this.handleDragEnd()
        })
        const reportFailure = res => {
          // 'released'：主进程见左键已抬起，极小距离误拖其实是一次点击，不提示（dev-board#916）
          if (host.fs?.startDrag && res?.ok === false && res.reason !== 'unsupported' && res.reason !== 'released') {
            uni.showToast({ title: this.$t('fileTree.externalDragFailed'), icon: 'none' })
          }
        }
        if (result && typeof result.then === 'function') result.then(reportFailure)
        else reportFailure(result)
      }
    },
    // #endif
    async moveDraggedSelection(targetParentId) {
      const projectId = this.projectId
      const sequence = this.dragSequence
      const nodes = this.checkTreeNodes()
      const ids = this.draggedFileIds.slice()
      const byId = new Map(nodes.map(file => [String(file.id), file]))
      try {
        if (ids.some(id => !byId.has(String(id)))) throw new Error(this.$t('fileTree.moveFailed'))
        const roots = collapseToTopmostSelected(ids, nodes).roots
        // Reject the entire drop into any selected folder or its descendants.
        const selected = new Set(roots.map(String))
        const seen = new Set()
        let parent = targetParentId
        while (parent != null && !seen.has(String(parent))) {
          if (selected.has(String(parent))) throw new Error(this.$t('fileTree.dropInvalidTarget'))
          seen.add(String(parent))
          parent = byId.get(String(parent))?.parentId
        }
        const moving = roots.filter(id => !parentIdsEqual(byId.get(String(id)).parentId, targetParentId))
        if (!moving.length) return
        const result = await batchMoveFiles(Number(projectId), moving, targetParentId)
        const moved = result?.data?.files || []
        const occupied = moving.filter(id => !moved.some(file => String(file.id) === String(id) && parentIdsEqual(file.parentId, targetParentId))).length
        if (String(this.projectId) !== String(projectId)) return
        if (sequence === this.dragSequence) {
          this.multiSelectedIds = []
          this.selectedFileId = null
          this.clearChecked()
        }
        uni.showToast({
          title: occupied > 0
            ? (occupied === 1 ? this.$t('workbenchOps.fileMoveOccupied') : this.$t('workbenchOps.filesMoveOccupiedCount', { count: occupied }))
            : this.$t(targetParentId == null ? 'fileTree.moveToRootSuccess' : 'fileTree.moveSuccess'),
          icon: occupied > 0 ? 'none' : 'success'
        })
      } catch (error) {
        if (String(this.projectId) === String(projectId)) {
          uni.showToast({ title: errorText(error, this.$t('fileTree.moveFailed')), icon: 'none' })
        }
      } finally {
        if (sequence === this.dragSequence) this.handleDragEnd()
        // A rejected batch may already have moved bytes; always read back its final state.
        if (String(this.projectId) === String(projectId)) await this.loadFiles()
      }
    },
    handleDragOver(e, index) {
      e.preventDefault()
      const dt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(dt)) {
        const payload = readArchiveEntryDrag(dt)
        if (this.viewMode === 'recycle' || (payload && String(payload.projectId) !== String(this.projectId))) return
        this.dragOverIndex = index
        try { dt.dropEffect = 'copy' } catch (_) {}
        return
      }
      if (dt) {
        try { dt.dropEffect = compatibleDropEffect(dt, 'move') } catch (err) { /* ignore */ }
      }
      if (this.dragOverIndex !== index) {
        this.dragOverIndex = index
      }
    },
    async handleDrop(e, index) {
      e.preventDefault()
      // 回收站视图守卫：:draggable 只挡住了"从回收站里拖出"，挡不住"从外部（如暂存区）
      // 拖一个文件扔到回收站的某一行"——那条分支不看 draggedIndex，直接调 moveFile，
      // 会把一个正常文件的 parentId 改写成指向一个软删除的文件夹。回收站视图整个禁止落点。
      if (this.viewMode === 'recycle') return
      console.log('拖拽放下:', { draggedIndex: this.draggedIndex, targetIndex: index })

      const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
      // BUGFIX: 用 windowedDisplayFiles 而不是 displayFiles——模板 v-for 挂的是
      // windowedDisplayFiles（窗口化渲染，dev-board#107 单元 F3），index 是那个数组里的下标。
      const targetItem = this.windowedDisplayFiles[index]
      if (!targetItem || targetItem.__loadMore) return

      // Determine Target Parent ID
      let targetParentId
      let newSortOrder = targetItem.sortOrder

      // If dropping onto a folder, move INTO it
      // If dropping onto a file, move to same parent (sibling)
      if (targetItem.isFolder) {
         targetParentId = targetItem.id
         newSortOrder = 0 // Or keep default
      } else {
         targetParentId = this.showTree ? targetItem.parentId : this.parentId
      }

      // Case 0: 外部（Finder/资源管理器/微信）文件（dev-board#363）——磁盘上有、项目里没有，
      // 走导入通道而不是移动。dataTransfer 要从原生事件上取（uni 重建的 <view> 事件没有它）。
      const externalDt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(externalDt)) {
        await this.importArchiveDrop(e, externalDt, targetParentId)
        return
      }
      if (isExternalFileDrag(externalDt)) {
          if (e.stopPropagation) e.stopPropagation()
          await this.importExternalDrop(externalDt, targetParentId)
          return
      }

      // Case 1: Internal FileTree Drag (Reordering)
      if (this.draggedIndex !== -1) {
          if (String(this.draggedFileId) === String(targetItem.id)) {
            this.dragOverIndex = -1
            this.draggedIndex = -1
            this.draggedFileId = null
            return
          }
          // 误拖（位移 < 8px，dev-board#916/#989）：不移入、不提示，只清高亮。
          // 冒泡到容器的那次由 onTreeDrop 的 isNodeDropTarget 挡掉。
          if (this.isAccidentalDrag(e)) { this.dragOverIndex = -1; return }

          if (this.draggedFileIds.length > 1) {
            await this.moveDraggedSelection(targetParentId)
            return
          }

          try {
            // BUGFIX（原用 displayFiles[this.draggedIndex]，仍会撞上同一类竞态）：
            // dragstart 与 drop 之间可能有后台重载（比如并发批量上传完成触发的
            // loadFiles()）把 displayFiles 重新排序/过滤过，draggedIndex 这个下标
            // 到 drop 时可能已经指向另一个文件——按 dragstart 时记下的 id 重新在
            // 当前 displayFiles 里查，查不到说明拖拽源已经不在列表里（被移走/
            // 删除/过滤掉了），放弃这次移动而不是把错的文件挪过去。
            const draggedItem = this.displayFiles.find(f => f.id === this.draggedFileId)
            if (!draggedItem) {
              console.warn('拖拽源文件已不在列表中，取消移动')
              uni.showToast({ title: this.$t('fileTree.moveFailed'), icon: 'none' })
              this.dragOverIndex = -1
              this.draggedIndex = -1
              this.draggedFileId = null
              return
            }

            // Prevent self-parenting or no-op moves if needed check
            if (draggedItem.id === targetParentId) return

            const moved = await moveFile(projectId, draggedItem.id, targetParentId, newSortOrder)
            await this.loadFiles()
            if (parentIdsEqual(moved && moved.parentId, targetParentId)) {
              uni.showToast({ title: this.$t('fileTree.moveSuccess'), icon: 'success' })
            } else {
              uni.showToast({ title: this.$t('workbenchOps.fileMoveOccupied'), icon: 'none' })
            }
          } catch (error) {
            console.error('移动文件失败:', error)
            uni.showToast({ title: errorText(error, this.$t('fileTree.moveFailed')), icon: 'none' })
          }
      }
      // Case 2: External Drag (e.g. from Staging Area)
      else {
          // Parse dropped data
          let droppedFileId = null
          let droppedFileName = ''

          if (e.dataTransfer) {
              try {
                  let rawData = e.dataTransfer.getData('application/x-checkba-file')
                  if (!rawData) rawData = e.dataTransfer.getData('text/checkba-file-json')

                  if (rawData) {
                      const data = JSON.parse(rawData)
                      if (data.projectId != null && String(data.projectId) !== String(projectId)) {
                          uni.showToast({ title: this.$t('fileTree.dropInvalidTarget'), icon: 'none' })
                          return
                      }
                      if (data.fileId) {
                          droppedFileId = data.fileId
                          droppedFileName = data.name
                      }
                  }
              } catch (err) {}
          }

          // Fallback global check
          if (!droppedFileId && typeof document !== 'undefined' && document.__checkbaDraggedFile) {
              if (document.__checkbaDraggedFile.projectId != null && String(document.__checkbaDraggedFile.projectId) !== String(projectId)) {
                  document.__checkbaDraggedFile = null
                  uni.showToast({ title: this.$t('fileTree.dropInvalidTarget'), icon: 'none' })
                  return
              }
              droppedFileId = document.__checkbaDraggedFile.fileId
              droppedFileName = document.__checkbaDraggedFile.name
              document.__checkbaDraggedFile = null // Consume
          }

          if (droppedFileId) {
             // 同 Case 1 的误拖判据（暂存区拖回落到节点上）
             if (this.isAccidentalDrag(e)) { this.dragOverIndex = -1; return }
             try {
                 const moved = await moveFile(projectId, droppedFileId, targetParentId, newSortOrder)
                 await this.loadFiles()
                 if (parentIdsEqual(moved && moved.parentId, targetParentId)) {
                   uni.showToast({ title: this.$t('fileTree.moveSuccess'), icon: 'success' })
                 } else {
                   uni.showToast({ title: this.$t('workbenchOps.fileMoveOccupied'), icon: 'none' })
                 }

                 // If Staging Area listens to file changes (it does via project-overview reloading),
                 // it will update automatically.
                 // However, project-overview needs to know to reload staging?
                 // Actually moveFile changes the parent, so it disappears from .stagezone
                 // Staging Area should refresh? project-overview usually listens to changes?
                 // We might need to emit an event to notify parent to refresh staging area
                 this.$emit('files-changed') // Standardize this event?

                 // Verify if project-overview handles this.
             } catch (error) {
                console.error('从暂存区移动失败:', error)
                uni.showToast({ title: errorText(error, this.$t('fileTree.moveFailed')), icon: 'none' })
             }
          } else {
             // 认不出拖进来的是哪份文件（如编辑器标签），提示而不是静默（dev-board#974）
             uni.showToast({ title: this.$t('fileTree.dropInvalidTarget'), icon: 'none' })
          }
      }

      this.dragOverIndex = -1
      this.draggedIndex = -1
      this.draggedFileId = null
    },
    handleDragEnd() {
      this.draggedFileIds = []
      this.draggedIndex = -1
      this.draggedFileId = null
      this.dragOverIndex = -1
      this.dragStartPoint = null
      this.rootDropActive = false
      this.externalDragActive = false
      this.stagingDragOver = false
      this.isAnyDragging = false
      // 同 FileStagingArea.onDragEnd：取消的拖拽不许留下全局兜底残留（dev-board#974）
      if (typeof document !== 'undefined') document.__checkbaDraggedFile = null
      this.$emit('file-drag-end')
      uni.$emit('file-drag-end')
    },
    onRootDragOver(e) {
      const dt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(dt)) {
        const payload = readArchiveEntryDrag(dt)
        if (this.viewMode === 'recycle' || (payload && String(payload.projectId) !== String(this.projectId))) return
        try { dt.dropEffect = 'copy' } catch (_) {}
      }
      e.preventDefault()
      this.rootDropActive = true
    },
    onRootDragLeave() {
      this.rootDropActive = false
    },
    async onRootDrop(e) {
      e.preventDefault()
      this.rootDropActive = false
      console.log('拖拽到根目录')

      const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
      const targetParentId = null // Move to root
      const newSortOrder = 0

      // Case 0: 外部文件落到根投放区 → 导入到项目根（同 handleDrop 的 Case 0）
      const externalDt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(externalDt)) {
        await this.importArchiveDrop(e, externalDt, targetParentId)
        return
      }
      if (isExternalFileDrag(externalDt)) {
          if (e.stopPropagation) e.stopPropagation()
          await this.importExternalDrop(externalDt, targetParentId)
          return
      }

      // Case 1: Internal FileTree Drag
      if (this.draggedIndex !== -1) {
          // 误拖（位移 < 8px，dev-board#916/#989）：不移动、不提示（高亮已在上面清掉）
          if (this.isAccidentalDrag(e)) return
          if (this.draggedFileIds.length > 1) {
            await this.moveDraggedSelection(targetParentId)
            return
          }
          try {
            // 同 handleDrop 的 BUGFIX：按 dragstart 时记下的 id 重新定位，不用可能
            // 已经因后台重载而过期的下标。
            const draggedItem = this.displayFiles.find(f => f.id === this.draggedFileId)
            if (!draggedItem) {
              console.warn('拖拽源文件已不在列表中，取消移动')
              uni.showToast({ title: this.$t('fileTree.moveFailed'), icon: 'none' })
              this.draggedIndex = -1
              this.draggedFileId = null
              return
            }

            // If already in root (parentId is null or matches), we might still want to allow movement if subfolder -> root
            const moved = await moveFile(projectId, draggedItem.id, targetParentId, newSortOrder)
            await this.loadFiles()
            if (parentIdsEqual(moved && moved.parentId, targetParentId)) {
              uni.showToast({ title: this.$t('fileTree.moveToRootSuccess'), icon: 'success' })
            } else {
              uni.showToast({ title: this.$t('workbenchOps.fileMoveOccupied'), icon: 'none' })
            }
            this.draggedIndex = -1
            this.draggedFileId = null
          } catch (error) {
            console.error('移动到根目录失败:', error)
            uni.showToast({ title: errorText(error, this.$t('fileTree.moveFailed')), icon: 'none' })
          }
      }
      // Case 2: External Drag (e.g. from Staging Area)
      else {
          let droppedFileId = null
          if (e.dataTransfer) {
              try {
                  let rawData = e.dataTransfer.getData('application/x-checkba-file')
                  if (!rawData) rawData = e.dataTransfer.getData('text/checkba-file-json')
                  if (rawData) {
                      const data = JSON.parse(rawData)
                      if (data.projectId != null && String(data.projectId) !== String(projectId)) {
                          uni.showToast({ title: this.$t('fileTree.dropInvalidTarget'), icon: 'none' })
                          return
                      }
                      if (data.fileId) droppedFileId = data.fileId
                  }
              } catch (err) {}
          }
          if (!droppedFileId && typeof document !== 'undefined' && document.__checkbaDraggedFile) {
              if (document.__checkbaDraggedFile.projectId != null && String(document.__checkbaDraggedFile.projectId) !== String(projectId)) {
                  document.__checkbaDraggedFile = null
                  uni.showToast({ title: this.$t('fileTree.dropInvalidTarget'), icon: 'none' })
                  return
              }
              droppedFileId = document.__checkbaDraggedFile.fileId
              document.__checkbaDraggedFile = null
          }

          if (droppedFileId) {
             if (this.isAccidentalDrag(e)) return
             try {
                 const moved = await moveFile(projectId, droppedFileId, targetParentId, newSortOrder)
                 await this.loadFiles()
                 if (parentIdsEqual(moved && moved.parentId, targetParentId)) {
                   uni.showToast({ title: this.$t('fileTree.moveToRootSuccess'), icon: 'success' })
                 } else {
                   uni.showToast({ title: this.$t('workbenchOps.fileMoveOccupied'), icon: 'none' })
                 }
                 this.$emit('files-changed')
             } catch (error) {
                console.error('从外部移动到根目录失败:', error)
                uni.showToast({ title: errorText(error, this.$t('fileTree.moveFailed')), icon: 'none' })
             }
          } else {
             uni.showToast({ title: this.$t('fileTree.dropInvalidTarget'), icon: 'none' })
          }
      }
    },
    // ---- 外部文件拖入（dev-board#363）：容器级 dragenter/over/leave/drop ----
    // 节点上的 handleDragOver 已经负责 dragOverIndex 高亮；这里管的是「根投放区出现 / 容器点亮 /
    // 树空白区落根 / 拖出窗口复位」。四个事件都从原生事件上取 dataTransfer / relatedTarget。
    onTreeDragEnter(e) {
      if (this.viewMode === 'recycle') return
      const dt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(dt)) {
        const payload = readArchiveEntryDrag(dt)
        this.externalDragActive = !payload || String(payload.projectId) === String(this.projectId)
        return
      }
      if (isExternalFileDrag(dt)) this.externalDragActive = true
    },
    onTreeDragOver(e) {
      const dt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(dt)) {
        const payload = readArchiveEntryDrag(dt)
        if (this.viewMode === 'recycle' || (payload && String(payload.projectId) !== String(this.projectId))) return
        this.externalDragActive = true
        e.preventDefault?.()
        try { dt.dropEffect = 'copy' } catch (_) {}
        return
      }
      if (!isExternalFileDrag(dt)) {
        // 暂存区拖回来的文件（dev-board#974）：空白区也要 preventDefault，否则浏览器
        // 不派发 drop，只有临时出现的根投放区能接住，其余位置静默无效。回收站视图同样
        // 放行 drop，由 onTreeDrop 给提示。
        if (this.isStagingFileDrag()) {
          if (this.viewMode !== 'recycle') this.stagingDragOver = true
          if (e.preventDefault) e.preventDefault()
          try { dt.dropEffect = compatibleDropEffect(dt, 'move') } catch (err) { /* ignore */ }
        } else if (this.draggedIndex !== -1 && this.viewMode !== 'recycle') {
          // 树内拖拽经过空白区 = 放到项目根（dev-board#989，同 VS Code / Finder）。
          // 经过节点时节点自己的 dragOverIndex 在亮，容器不亮。
          if (this.isNodeDropTarget(e)) {
            this.stagingDragOver = false
            return
          }
          this.stagingDragOver = true
          this.dragOverIndex = -1
          if (e.preventDefault) e.preventDefault()
          try { dt.dropEffect = compatibleDropEffect(dt, 'move') } catch (err) { /* ignore */ }
        }
        return
      }
      if (this.viewMode === 'recycle') return
      this.externalDragActive = true
      if (e.preventDefault) e.preventDefault()
      try { dt.dropEffect = 'copy' } catch (err) { /* ignore */ }
    },
    onTreeDragLeave(e) {
      if (!this.externalDragActive && !this.stagingDragOver) return
      // dragleave 在每个子元素边界都会触发；只有 relatedTarget 不在容器里（或为 null =
      // 拖出了窗口）才算真正离开。取不到容器时只认 null 那一档，误判会在下一次 dragover 自愈。
      const native = (e && 'relatedTarget' in e) ? e : (typeof window !== 'undefined' ? window.event : null)
      const related = native ? native.relatedTarget : null
      if (related) {
        const container = this.$el && this.$el.querySelector ? this.$el.querySelector('.tree-content') : null
        if (!container || container.contains(related)) return
      }
      this.resetExternalDrag()
    },
    async onTreeDrop(e) {
      const dt = nativeDataTransfer(e)
      if (isArchiveEntryDrag(dt)) {
        if (this.isNodeDropTarget(e)) return
        await this.importArchiveDrop(e, dt, null)
        return
      }
      if (!isExternalFileDrag(dt) && this.isStagingFileDrag()) {
        this.resetExternalDrag()
        if (this.viewMode === 'recycle') {
          if (typeof document !== 'undefined') document.__checkbaDraggedFile = null
          uni.showToast({ title: this.$t('fileTree.dropInRecycleBin'), icon: 'none' })
          return
        }
        // 落在文件/文件夹节点或根投放区上：那一层自己的 drop 已处理（文件夹 = 移入），
        // 这里是冒泡上来的同一次 drop，不再重复处理
        if (this.isNodeDropTarget(e)) return
        // 位移不足阈值 = 误拖，不动也不提示（全局兜底留给源的 dragend 清）
        if (this.isAccidentalDrag(e)) return
        // 树空白区 = 项目根（与根投放区同一条路径）
        await this.onRootDrop(e)
        return
      }
      // 树内拖拽落到空白区 = 移到项目根（dev-board#989）
      if (!isExternalFileDrag(dt) && this.draggedIndex !== -1 && this.viewMode !== 'recycle') {
        this.resetExternalDrag()
        if (this.isNodeDropTarget(e)) return
        if (e.preventDefault) e.preventDefault()
        if (this.isAccidentalDrag(e)) return
        // 已在根目录：原地不动，不发请求也不提示
        const draggedItem = this.displayFiles.find(f => f.id === this.draggedFileId)
        // （parentId 的 0 与 null 都是根，同 utils/fileTreeBuild.js 的 normalizeParentId）
        if (this.draggedFileIds.length <= 1 && draggedItem && (Number(draggedItem.parentId) === 0 || parentIdsEqual(draggedItem.parentId, null))) return
        await this.onRootDrop(e)
        return
      }
      if (this.viewMode === 'recycle' || !isExternalFileDrag(dt)) {
        this.resetExternalDrag()
        return
      }
      if (e.preventDefault) e.preventDefault()
      // 树空白区 = 项目根（与 onRootDrop 同口径）
      await this.importExternalDrop(dt, null)
    },
    async importArchiveDrop(event, dt, targetParentId) {
      const payload = readArchiveEntryDrag(dt)
      event.preventDefault?.()
      event.stopPropagation?.()
      this.resetExternalDrag()
      if (!claimExternalDrop(nativeEvent(event))) return
      if (this.viewMode === 'recycle' || !payload || String(payload.projectId) !== String(this.projectId)) return
      const projectId = this.projectId
      try {
        await importArchiveEntry(projectId, payload.fileId, payload.path, targetParentId)
        if (String(this.projectId) === String(projectId)) await this.loadFiles()
      } catch (error) {
        uni.showToast({ title: errorText(error, this.$t('fileTree.moveFailed')), icon: 'none' })
      }
    },
    // 应用内、且不是本树自己发起的文件拖拽（暂存区 → 树）。判据是 uni 的 file-drag-start
    // （暂存区 onDragStart 会发，dragend 发 file-drag-end 复位）：暂存区条目是 <view>，
    // dragstart 拿不到 dataTransfer，types 里常常什么都没有，只能靠这个信号；也不能只看
    // document.__checkbaDraggedFile——落在不消费它的地方时可能是上一次的残留。
    // 本树内的拖拽有 draggedIndex，走各节点与根投放区的原有逻辑。
    isStagingFileDrag() {
      return this.draggedIndex === -1 && this.isAnyDragging
    },
    // 取拖拽事件的视口坐标：回调自带优先，否则从正在派发的原生事件取（uni 重建的 <view>
    // drag 事件没有 clientX/clientY）。取不到返回 null。
    dragPointOf(e) {
      const pick = (ev) => (ev && typeof ev.clientX === 'number' && typeof ev.clientY === 'number')
        ? { x: ev.clientX, y: ev.clientY } : null
      return pick(e) || pick(typeof window !== 'undefined' ? window.event : null)
    },
    recordDragStartPoint(e) {
      this.dragStartPoint = this.dragPointOf(e)
    },
    // 落点移动前的误拖判定（dev-board#916/#989）：起点到落点位移 < 8px 视为误拖。
    // 任一端取不到坐标时不判误拖、按原行为放行——节点 drop / 根投放区原本就能用，
    // 把它们变成静默失效比偶发误移更糟。
    isAccidentalDrag(e) {
      const start = this.dragStartPoint
      const end = this.dragPointOf(e)
      if (!start || !end) return false
      return Math.hypot(end.x - start.x, end.y - start.y) < DRAG_MOVE_THRESHOLD_PX
    },
    // 原生 drop 的 target 是否落在有自己 drop 处理器的节点上（uni 重建的事件 target 不是 DOM，
    // 从 window.event 取）。「加载更多」行也是 .tree-item 但没有 drop 处理器，算空白区。
    isNodeDropTarget(e) {
      const native = typeof window !== 'undefined' ? window.event : null
      const t = (native && native.target) || (e && e.target)
      if (!t || typeof t.closest !== 'function') return false
      return !!t.closest('.tree-item:not(.tree-item-load-more), .root-drop-zone, .root-drop-zone-empty')
    },
    resetExternalDrag() {
      this.externalDragActive = false
      this.stagingDragOver = false
      this.rootDropActive = false
      this.dragOverIndex = -1
    },
    // 落点确定后统一 import-local（#513/#1182）。稳定路径直接由后端复制；
    // 无路径 File 同步启动字节快照，再由桌面暂存，复制完成后释放临时 token。
    // 不恢复 createFile + HTTP 上传旧链，避免临时源失效后遗留空白模板（#409）。
    async importExternalDrop(dt, targetParentId) {
      const native = typeof window !== 'undefined' ? window.event : null
      if (!claimExternalDrop(native)) return
      this.resetExternalDrag()
      // files/items 与无路径 File 的字节读取必须在 drop 同步阶段开始。
      const fileList = captureDroppedFiles(dt, host.fs)
      if (!fileList.length) {
        uni.showToast({ title: this.$t('fileTree.importDropUnreadable'), icon: 'none' })
        return
      }
      if (targetParentId != null && this.showTree) this.expandedFolders.add(targetParentId)
      await this.importDroppedLocalFiles(fileList, targetParentId)
    },
    // 顶层条目逐个调 import-local。暂存区（stagingArea.js#onStagingDropFiles）也直接调它。
    // 不做乐观插行：这条路径没有「传输中」这个阶段，后端返回时字节已经在项目目录里，
    // loadFiles 一刷就是最终形态。
    async importDroppedLocalFiles(fileList, targetParentId) {
      const items = Array.from(fileList || [])
      if (!items.length) return
      const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
      // Start all transient byte reads before the first import request.
      captureDroppedFiles({ files: items }, host.fs)
      let successCount = 0
      let failCount = 0
      let lastError = ''
      let sourceFailCount = 0
      const savedAs = []
      for (const file of items) {
        try {
          const result = await importDroppedFile(file, host.fs, path => importLocalFile(projectId, path, targetParentId))
          successCount++
          if (savedUnderAnotherName(file.name, result?.data?.name)) savedAs.push(result.data.name)
        } catch (e) {
          failCount++
          if (e && e.dropCode) sourceFailCount++
          lastError = e && e.dropCode ? this.$t('fileTree.' + e.dropCode) : ((e && e.message) || '')
        }
      }
      if (sourceFailCount === items.length) {
        uni.showToast({ title: lastError, icon: 'none' })
        return
      }
      await this.loadFiles()
      if (savedAs.length) {
        // 与现有文件只差大小写时后端加序号另存：说清实际文件名
        const summary = failCount
          ? [this.$t('fileTree.importPartialResult', { success: successCount, fail: failCount })]
          : items.length > 1 ? [this.$t('fileTree.importSuccessCount', { count: successCount })] : []
        uni.showToast({ title: [...summary, this.$t('editor.copySavedPlain', { name: savedAs.join(', ') })].join('\n'), icon: 'none', duration: 4000 })
      } else if (failCount === 0) {
        uni.showToast({ title: this.$t('fileTree.importSuccessCount', { count: successCount }), icon: 'success', duration: 2000 })
      } else if (successCount === 0) {
        this.showErrorModal(lastError || this.$t('fileTree.importFileFailedRetry'), this.$t('fileTree.importFailed'))
      } else {
        uni.showToast({ title: this.$t('fileTree.importPartialResult', { success: successCount, fail: failCount }), icon: 'none', duration: 2500 })
      }
    },
    // 非H5端触摸拖拽方法
    handleTouchStart(e, index) {
      this.draggingIndex = index
      this.dragStartY = e.touches[0].clientY
      this.isDragging = false
    },
    handleTouchMove(e, index) {
      if (this.draggingIndex === -1) return
      this.dragCurrentY = e.touches[0].clientY
      const deltaY = this.dragCurrentY - this.dragStartY
      if (Math.abs(deltaY) > 10) {
        this.isDragging = true
      }
    },
    async handleTouchEnd(e, index) {
      if (!this.isDragging || this.draggingIndex === -1) {
        this.draggingIndex = -1
        return
      }

      const endY = e.changedTouches[0].clientY
      const deltaY = endY - this.dragStartY
      const itemHeight = 60 // 估算每个项目高度（rpx转px约30px）
      const targetIndex = Math.round(deltaY / itemHeight) + index

      // BUGFIX: 用 windowedDisplayFiles 而不是 displayFiles——模板 v-for 挂的是
      // windowedDisplayFiles（窗口化渲染，dev-board#107 单元 F3），index 是那个数组里的下标。
      if (targetIndex !== index && targetIndex >= 0 && targetIndex < this.windowedDisplayFiles.length) {
        try {
          const projectId = typeof this.projectId === 'string' ? Number(this.projectId) : this.projectId
          const draggedItem = this.windowedDisplayFiles[index]
          const targetItem = this.windowedDisplayFiles[targetIndex]
          if (!draggedItem || draggedItem.__loadMore || !targetItem || targetItem.__loadMore) return

          let targetParentId
          let newSortOrder = targetItem.sortOrder

          if (targetItem.isFolder && draggedItem.parentId !== targetItem.id) {
             targetParentId = targetItem.id
             newSortOrder = 0
          } else {
             targetParentId = this.showTree ? targetItem.parentId : this.parentId
          }

          const moved = await moveFile(projectId, draggedItem.id, targetParentId, newSortOrder)
          await this.loadFiles()
          if (parentIdsEqual(moved && moved.parentId, targetParentId)) {
            uni.showToast({
              title: this.$t('fileTree.moveSuccess'),
              icon: 'success'
            })
          } else {
            uni.showToast({
              title: this.$t('workbenchOps.fileMoveOccupied'),
              icon: 'none'
            })
          }
        } catch (error) {
          console.error('移动文件失败:', error)
          uni.showToast({
            title: errorText(error, this.$t('fileTree.moveFailed')),
            icon: 'none'
          })
        }
      }

      this.draggingIndex = -1
      this.isDragging = false
    },
    selectTempParent(parentId) {
      this.tempSelectedParent = parentId
    },
    confirmFolderSelection() {
      this.batchTargetParentId = this.tempSelectedParent
      this.showFolderSelector = false
      this.executeBatchAction()
    },

    // 这份文件的未完成事项数（右键「查看事项 (N)」）
    // 移入回收站前提醒：有未完成事项挂着这些文件（文件夹连子孙算）时，事项里的文件链接会失效，
    // 直到从回收站还原（巡检 1205-0630）。按事项去重计数
    linkedTasksNote(ids) {
      const entry = taskStore.byProject[String(this.projectId)]
      const list = (entry && entry.list) || []
      if (!list.length || !ids || !ids.length) return ''
      const files = new Set(collectSubtreeIds(ids, this.allFiles).map(String))
      const count = list.filter(t => t && !isDone(t) && taskFileIds(t).some(id => files.has(String(id)))).length
      return count ? this.$t('fileTree.linkedTasksNote', { count }) : ''
    },
    openTaskCount(fileId) {
      const hit = this.fileDueIndex[fileId]
      return hit ? hit.count : 0
    },

    // Tag Methods
    setTagView(value) {
      const previous = this.isTagView
      const container = this.$el?.querySelector?.('.tree-content')
      const projectId = this.projectId
      if (value && !previous) this.tagFolderScrollTop = container?.scrollTop || 0
      this.tagView = value
      if (!value) this.selectedTagIds = []
      this.resetTagSelection()
      if (value && !previous) this.refreshProjectTags()
      if (container && (value || previous)) this.$nextTick(() => {
        if (this.projectId === projectId && this.isTagView === value) {
          container.scrollTop = value ? 0 : this.tagFolderScrollTop
        }
      })
    },
    setTagFilter(ids) {
      this.selectedTagIds = ids
      this.setTagView(ids.length > 0)
    },
    showAllTaggedFiles() {
      this.selectedTagIds = []
      this.setTagView(true)
    },
    resetTagSelection() {
      // A hidden selection must never leak into a later batch delete/move.
      this.clearChecked()
      this.multiSelectedIds = []
      this.selectedFileId = null
      this.activeFolderId = null
      this.closeContextMenu()
      this.$emit('multi-select-change', [])
      this.scheduleRefCountsFetch()
    },
    tagFileLocation(file) {
      const names = []
      const seen = new Set()
      let parentId = file.parentId
      while (parentId != null && !seen.has(String(parentId))) {
        seen.add(String(parentId))
        const parent = this.allFilesById.get(parentId) || this.allFilesById.get(Number(parentId))
        if (!parent) break
        names.unshift(parent.name)
        parentId = parent.parentId
      }
      return names.join(' / ') || this.$t('files.tagViewRoot')
    },
    async refreshProjectTags() {
      if (!this.projectId) return
      const projectId = this.projectId
      const request = ++this.tagsRequest
      this.tagsLoading = true
      this.tagsError = ''
      try {
        const res = await getProjectTags(projectId)
        if (request !== this.tagsRequest || String(projectId) !== String(this.projectId)) return
        this.projectTags = res.data || res || []
        const selected = this.selectedTagIds.filter(id => this.projectTags.some(tag => String(tag.id) === String(id)))
        if (selected.length !== this.selectedTagIds.length) this.setTagFilter(selected)
      } catch (e) {
        if (request === this.tagsRequest) this.tagsError = this.$t('files.loadFailed')
      } finally {
        if (request === this.tagsRequest) this.tagsLoading = false
      }
    },
    applyFileTags(file, tags) {
      for (const item of [...this.allFiles, ...this.files, file]) {
        if (String(item.id) === String(file.id)) item.tags = tags
      }
      this.saveSnapshotToCache()
      uni.$emit('awd:files-changed', { projectId: this.projectId })
    },
    // Esc 关标签弹窗，逐层退：标签管理（上层）→ 新建标签子表单（等于点取消）→ 管理标签。
    // 输入框里有字也照关（等于取消）；AwdDialog（删除标签的确认框）开着时让它先处理，
    // 否则两个监听都在 window 捕获段，一次 Esc 会把确认框和底下的弹窗一起关掉。
    onTagDialogKeydown(e) {
      if (!e || e.key !== 'Escape' || e.defaultPrevented || e.isComposing) return
      // 复制到…/移动到… 选目标文件夹的弹窗同为 awd-dialog-mask，原先只认鼠标（RC1 Explorer 巡检）
      if (this.showFolderSelector) {
        // 弹窗内正在给新文件夹起名时，Esc 先归输入框（取消命名），不连弹窗一起关
        if (this.renamingId != null) return
        if (typeof document !== 'undefined' && document.querySelector('.awd-dlg-mask')) return
        e.preventDefault()
        e.stopPropagation()
        this.showFolderSelector = false
        return
      }
      if (!this.showTagManager && !this.showTagEditDialog) return
      if (typeof document !== 'undefined' && document.querySelector('.awd-dlg-mask')) return
      e.preventDefault()
      e.stopPropagation()
      if (this.showTagManager) {
        this.showTagManager = false
        return
      }
      const selector = this.$refs && this.$refs.tagSelector
      if (selector && selector.isCreatingTag) {
        selector.cancelCreate()
        return
      }
      this.showTagEditDialog = false
    },
    openTagEditDialog(file) {
       this.targetFileForTags = file
       this.showTagEditDialog = true
       this.refreshProjectTags()
    },
    async handleAddTag(tag) {
       if (!this.targetFileForTags) return
       try {
         const file = this.targetFileForTags
         const projectId = this.projectId
         await addTagToFile(projectId, file.id, tag.id)
         if (String(projectId) !== String(this.projectId)) return
         const currentFile = this.allFiles.find(item => String(item.id) === String(file.id)) || file
         this.applyFileTags(file, [...(currentFile.tags || []).filter(t => String(t.id) !== String(tag.id)), tag])
       } catch (e) {
         uni.showToast({ title: 'Failed to add tag', icon: 'none' })
       }
    },
    // patrol 20261202-0150: Done applies a typed-but-unconfirmed tag instead of discarding it
    finishTagEdit() {
      this.$refs.tagSelector?.commitPending?.()
      this.showTagEditDialog = false
    },
    async handleCreateNewTag(payload) {
       // payload can be string (legacy) or { name, color, type } object
       const tagName = typeof payload === 'string' ? payload : payload?.name
       const tagColor = typeof payload === 'object' ? payload?.color : '#89A8A0'
       const tagType = typeof payload === 'object' ? payload?.type : undefined

       if (!this.targetFileForTags || !tagName) return
       try {
         // 1. Create Tag
         const projectId = this.projectId
         const fileId = this.targetFileForTags.id
         const res = await createTag(projectId, { name: tagName, color: tagColor, type: tagType })
         const newTag = res.data || res
         if (String(projectId) !== String(this.projectId)) return

         // 2. Refresh available tags
         await this.refreshProjectTags()

         // 3. Add only to the file for which creation started.
         if (String(projectId) !== String(this.projectId) || String(fileId) !== String(this.targetFileForTags?.id)) return
         await this.handleAddTag(newTag)

       } catch (e) {
         console.error(e)
         uni.showToast({ title: 'Failed to create tag', icon: 'none' })
       }
    },
    async handleRemoveTag(tag) {
       if (!this.targetFileForTags) return
       try {
         const file = this.targetFileForTags
         const projectId = this.projectId
         await removeTagFromFile(projectId, file.id, tag.id)
         if (String(projectId) !== String(this.projectId)) return
         const currentFile = this.allFiles.find(item => String(item.id) === String(file.id)) || file
         this.applyFileTags(file, (currentFile.tags || []).filter(t => String(t.id) !== String(tag.id)))

       } catch (e) {
         uni.showToast({ title: 'Failed to remove tag', icon: 'none' })
       }
    },

    // ====== Tag Strip Styling ======
    /**
     * Generates inline style for the vertical tag strip.
     * Sorts tags by color spectrum (hue) and creates a gradient if multiple tags.
     */
    getTagStripStyle(tags) {
      if (!tags || tags.length === 0) {
        return { display: 'none' }
      }

      // Sort tags by spectral position (hue)
      const sortedTags = this.sortTagsBySpectrum(tags)
      const colors = sortedTags.map(t => t.color || '#89A8A0')

      if (colors.length === 1) {
        return { background: colors[0] }
      }

      // Generate equal segments for gradient
      const segments = colors.map((color, i) => {
        const start = (i / colors.length) * 100
        const end = ((i + 1) / colors.length) * 100
        return `${color} ${start}%, ${color} ${end}%`
      }).join(', ')

      return { background: `linear-gradient(to bottom, ${segments})` }
    },

    /**
     * Sorts tags by their color's hue value (spectral order).
     * Red -> Orange -> Yellow -> Green -> Cyan -> Blue -> Purple
     */
    sortTagsBySpectrum(tags) {
      if (!tags || tags.length <= 1) return tags

      const getHue = (hexColor) => {
        if (!hexColor) return 180 // Default to cyan
        const hex = hexColor.replace('#', '')
        const r = parseInt(hex.substring(0, 2), 16) / 255
        const g = parseInt(hex.substring(2, 4), 16) / 255
        const b = parseInt(hex.substring(4, 6), 16) / 255

        const max = Math.max(r, g, b)
        const min = Math.min(r, g, b)
        let h = 0

        if (max === min) {
          h = 0
        } else if (max === r) {
          h = 60 * (((g - b) / (max - min)) % 6)
        } else if (max === g) {
          h = 60 * (((b - r) / (max - min)) + 2)
        } else {
          h = 60 * (((r - g) / (max - min)) + 4)
        }

        if (h < 0) h += 360
        return h
      }

      return [...tags].sort((a, b) => getHue(a.color) - getHue(b.color))
    },

    toggleFolderExpand(folderId) {
      if (this.expandedFolderIds.has(folderId)) {
        this.expandedFolderIds.delete(folderId)
      } else {
        this.expandedFolderIds.add(folderId)
      }
      // 触发响应式更新
      this.$forceUpdate()
    },
    getFolderPath(folderId) {
      // 如果传入的是ID，查找对应的文件夹
      if (typeof folderId === 'number' || typeof folderId === 'string') {
        const folder = this.allFiles.find(f => f.id === folderId)
        if (folder) {
          return this.buildFolderPath(folder)
        }
        return this.$t('fileTree.unknownFolder')
      }
      // 如果传入的是文件夹对象
      if (folderId && folderId.name) {
        return this.buildFolderPath(folderId)
      }
      return this.$t('fileTree.rootDirectory')
    },
    // 构建文件夹完整路径
    buildFolderPath(folder) {
      if (!folder) return ''
      const path = [folder.name]
      let current = folder
      // 向上查找父文件夹，构建完整路径
      while (current && current.parentId !== null) {
        const parent = this.allFiles.find(f => f.id === current.parentId)
        if (parent) {
          path.unshift(parent.name)
          current = parent
        } else {
          break
        }
      }
      return path.join(' / ')
    },
    // 统一的错误提示函数
    showErrorModal(message, title = this.$t('fileTree.opFailed')) {
      // 使用 Toast 替代 Modal，无需手动确认
      uni.showToast({
        title: message,
        icon: 'none',
        duration: 3000
      })
    },
    getFileTypeFromName(fileName) {
      const ext = fileName.split('.').pop()?.toLowerCase()
      const typeMap = {
        'doc': 'doc',
        'docx': 'docx',
        'pdf': 'pdf',
        'xls': 'xls',
        'xlsx': 'xlsx',
        'ppt': 'ppt',
        'pptx': 'pptx'
      }
      return typeMap[ext] || ext || 'file'
    }
  }
}
</script>

<style lang="scss" scoped>
.tree-load-error { margin: 12px; }
.file-tag-sidebar { margin-top: var(--awd-panel-gap-lg); }
.tree-content.has-tag-sidebar > .tree-list { height: auto; }
.tag-view-summary {
  display: flex; align-items: center; justify-content: space-between; gap: var(--awd-space-1);
  padding: var(--awd-space-1) var(--awd-panel-pad-x); font-size: var(--awd-panel-fs-meta); color: var(--awd-text-2);
}
.tag-view-back {
  display: flex; align-items: center; gap: var(--awd-space-1); margin: 0; padding: 0 var(--awd-space-1);
  min-height: var(--awd-panel-sec-h); border: 0; border-radius: var(--awd-panel-radius);
  background: transparent; color: var(--awd-panel-text); font: inherit; cursor: pointer;
  &::after { border: 0; }
  &:hover { background: var(--awd-panel-hover); }
  &:focus-visible { outline: var(--awd-focus-width) solid var(--awd-accent-text); outline-offset: var(--awd-focus-offset); }
}
.view-mode-tags .tree-item-content { height: auto; min-height: 48px; flex-wrap: wrap; gap: 0 var(--awd-space-1); padding-block: var(--awd-space-1); }
.tag-file-location { flex-basis: 100%; padding-left: 32px; box-sizing: border-box; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: var(--awd-panel-fs-meta); color: var(--awd-text-3); }

.file-tree {
  height: 100%;
  display: flex;
  flex-direction: column;
}

.file-tree,
.tree-content,
.tree-list,
.tree-item,
.tree-item-name {
  font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", system-ui, sans-serif;
}

.tree-toolbar {
  padding: 12rpx 16rpx;
  border-bottom: 1rpx solid var(--awd-border);
  display: flex;
  gap: 8rpx;
  background-color: var(--awd-surface);
}

.btn-new-folder,
.btn-new-word {
  flex: 1 1 0;
  width: auto;
  max-width: none;
  min-width: 0;
  height: 56rpx;
  font-size: 24rpx;
  padding: 0;
  line-height: 56rpx;
  border-radius: 10rpx;
  border: 1px solid transparent;
  transition: all 0.2s;
  box-sizing: border-box;
}

/* uni-app button 默认会带 ::after 边框，这里统一去掉，避免窄屏/不同端显示“发虚/变丑” */
.btn-new-folder::after,
.btn-new-word::after,
.batch-btn::after,
.dialog-btn::after {
  border: none;
}

.btn-new-folder {
  background-color: var(--awd-surface);
  border-color: var(--awd-accent);
  color: var(--awd-accent-text);
}

.btn-new-folder:active {
  background-color: var(--awd-accent-wash);
}

.btn-new-word {
  background-color: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.btn-new-word:active {
  background-color: var(--awd-accent-hover);
}

.tree-content {
  flex: 1;
  min-height: 0;
  overflow-y: auto;

  /* Custom Scrollbar */
  &::-webkit-scrollbar {
    width: 6px;
    background-color: transparent;
  }

  &::-webkit-scrollbar-thumb {
    background-color: transparent;
    border-radius: calc(var(--awd-space-1) / 2);
    transition: background-color 0.2s;
  }

  &:hover::-webkit-scrollbar-thumb {
    background-color: var(--awd-surface-3);
  }

  &::-webkit-scrollbar-thumb:hover {
    background-color: var(--awd-surface-3);
  }
}

.file-tree {
  outline: none;
}


.tree-list {
  flex: 1;
  position: relative;
  min-height: 100rpx;
  display: flex;
  flex-direction: column;
  height: 100%;
}

.root-drop-zone,
.root-drop-zone-empty {
  margin: 12rpx 16rpx;
  padding: 24rpx;
  border: 1rpx dashed var(--awd-border);
  border-radius: 8rpx;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--awd-text-3);
  font-size: 22rpx;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  background-color: var(--awd-surface);
  opacity: 0.8;
  animation: fadeIn 0.3s ease-out;

  text {
    pointer-events: none;
  }

  &.drop-active {
    background-color: var(--awd-info-soft);
    border-color: var(--awd-info);
    color: var(--awd-info-text);
    border-style: solid;
    transform: scale(1.005);
    opacity: 1;
    box-shadow: var(--awd-shadow-md);
  }
}

@keyframes fadeIn {
  from { opacity: 0; transform: translateY(4rpx); }
  to { opacity: 0.8; transform: translateY(0); }
}

.root-drop-zone {
  min-height: 60rpx;
}

.root-drop-zone-empty {
  min-height: 160rpx;
  margin-top: 40rpx;
}

.tree-empty {
  display: flex;
  flex-direction: column;
  padding: 40rpx 0;
  flex: 1;

  .empty-content {
     display: flex;
     justify-content: center;
     padding: 40rpx 0;
     color: var(--awd-text-3);
     font-size: 28rpx;
  }
}

.marquee {
  position: fixed;
  z-index: 999;
  border: 1px solid var(--awd-info);
  background: var(--awd-info-soft);
  pointer-events: none;
  border-radius: var(--awd-radius-md);
}

/* 右键上下文菜单样式 */
.context-menu-mask {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 9999;
  background: transparent;
}

.context-menu {
  position: fixed;
  min-width: 208px;
  max-width: calc(100vw - 16px);
  max-height: calc(100vh - 16px);
  overflow-y: auto;
  box-sizing: border-box;
  padding: 4px;
  background: var(--awd-surface);
  color: var(--awd-text);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-dialog);
  box-shadow: var(--awd-shadow-lg);
  z-index: 10000;
}

.context-menu-flyout {
  min-width: 168px;
  z-index: 10001;
}

.context-menu-header {
  padding: 4px 10px 6px;
  border-bottom: 1px solid var(--awd-border);
  margin-bottom: 4px;
}

.context-menu-header-text {
  font-size: var(--awd-panel-fs-meta);
  font-weight: 600;
  color: var(--awd-text-2);
}

/* 分组：空组（子项全被 v-if 掉，只剩注释节点）不占位；非空组之间画一条分隔线 */
.context-menu-group:empty {
  display: none;
}
.context-menu-group:not(:empty) ~ .context-menu-group:not(:empty) {
  border-top: 1px solid var(--awd-border);
  margin-top: 4px;
  padding-top: 4px;
}

.context-menu-item {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 32px;
  box-sizing: border-box;
  padding: 6px 10px;
  border-radius: var(--awd-radius-sm);
  color: var(--awd-text);
  cursor: pointer;
  white-space: nowrap;
}

.context-menu-item:hover,
.context-menu-item.is-open {
  background: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

.context-menu-item-danger {
  color: var(--awd-danger-text);
}
.context-menu-item-danger:hover {
  background: var(--awd-danger-soft);
  color: var(--awd-danger-text);
}

.context-menu-icon {
  flex: none;
  width: 16px;
  color: var(--awd-text-2);
}
.context-menu-item:hover .context-menu-icon,
.context-menu-item.is-open .context-menu-icon,
.context-menu-item-danger .context-menu-icon {
  color: inherit;
}

.context-menu-text {
  font-size: var(--awd-font-size-body);
  line-height: 20px;
  color: inherit;
}

.context-menu-submenu-arrow {
  margin-inline-start: auto;
  padding-inline-start: 16px;
  font-size: var(--awd-font-size-title);
  line-height: 1;
  color: inherit;
  opacity: 0.7;
}
[dir="rtl"] .context-menu-submenu-arrow {
  transform: scaleX(-1);
}

/* 文档对比按钮栏 */
.compare-bar {
  padding: 8px 12px;
  background: linear-gradient(135deg, var(--awd-info-soft) 0%, var(--awd-info-soft) 100%);
  border-top: 1px solid var(--awd-info);
  border-bottom: 1px solid var(--awd-info);
}

.compare-bar-content {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.compare-bar-text {
  font-size: var(--awd-panel-fs);
  color: var(--awd-info-text);
  font-weight: 500;
}

.btn-compare {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 14px;
  background: linear-gradient(135deg, var(--awd-info) 0%, var(--awd-info) 100%);
  color: var(--awd-text-on-accent);
  border: none;
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-panel-fs);
  font-weight: 500;
  cursor: pointer;
  transition: all 0.2s;
  box-shadow: var(--awd-shadow-sm);
}

.btn-compare:hover {
  background: linear-gradient(135deg, var(--awd-info) 0%, var(--awd-info) 100%);
  transform: translateY(-1px);
  box-shadow: var(--awd-shadow-sm);
}

.btn-compare:active {
  transform: translateY(0);
}

.compare-icon {

  width: 14px;
  height: 14px;
  flex-shrink: 0;
}

.tree-checkbox {
  width: 30rpx;
  display: flex;
  align-items: center;
  justify-content: center;
}

.checkbox-box {
  width: 14px;
  height: 14px;
  border-radius: var(--awd-radius-sm);
  border: 1px solid var(--awd-info);
  background: var(--awd-surface);
  box-sizing: border-box;
}

.checkbox-box.checked {
  border-color: var(--awd-accent);
  background: var(--awd-accent);
  position: relative;
}

.checkbox-box.checked::after {
  content: '';
  position: absolute;
  left: 4px;
  top: 1px;
  width: 4px;
  height: 8px;
  border: solid var(--awd-surface);
  border-width: 0 2px 2px 0;
  transform: rotate(45deg);
}

.checkbox-box.indeterminate {
  border-color: var(--awd-accent);
  background: var(--awd-accent-soft);
  position: relative;
}

.checkbox-box.indeterminate::after {
  content: '';
  position: absolute;
  left: 3px;
  top: 6px;
  width: 8px;
  height: 2px;
  background: var(--awd-accent);
  border-radius: calc(var(--awd-space-1) / 2);
}

.batch-bar {
  padding: 10rpx 12rpx;
  border-top: 1rpx solid var(--awd-border);
  background-color: var(--awd-surface);
  display: flex;
  flex-direction: column;
  gap: 8rpx;
}

.batch-info {
  font-size: 22rpx;
  color: var(--awd-text-2);
}

.batch-actions {
  display: flex;
  gap: 8rpx;
  justify-content: center;
  flex-wrap: wrap;
}

.batch-btn {
  height: 52rpx;
  line-height: 52rpx;
  padding: 0 14rpx;
  font-size: 24rpx;
  border-radius: 10rpx;
  border: 1px solid var(--awd-border);
  background: var(--awd-surface);
  color: var(--awd-text);
}

.batch-btn:active {
  background: var(--awd-bg);
}

.batch-btn-danger {
  border-color: var(--awd-danger);
  color: var(--awd-danger-text);
}

.batch-btn-danger:active {
  background: var(--awd-danger-soft);
}

.batch-btn-ghost {
  border-color: transparent;
  color: var(--awd-text-2);
}

.tree-footer {
  padding: 10rpx 12rpx;
  border-top: 1rpx solid var(--awd-border);
  background-color: var(--awd-surface);
  display: flex;
  flex-direction: column;
  gap: 8rpx;
}

.footer-row {
  display: flex;
  gap: 8rpx;
  justify-content: center;
  flex-wrap: wrap;
}

.btn-recycle-bin {
  flex: 0 0 56rpx;
  width: 56rpx;
  height: 56rpx;
  display: flex;
  align-items: center;
  justify-content: center;
  background-color: var(--awd-surface-2);
  border-radius: 10rpx;
  cursor: pointer;
  font-size: 28rpx;
  transition: all 0.2s;
}

.btn-recycle-bin:hover {
  background-color: var(--awd-surface-3);
}

@media (max-width: 420px) {
  .btn-new-folder,
  .btn-new-word {
    min-width: 46%;
  }
}

/* 桌面端窄屏：避免 rpx 随视口缩放导致按钮“忽大忽小/比例失衡” */
@media (max-width: 900px) {
  .btn-new-folder,
  .btn-new-word {
    height: 28px;
    line-height: 28px;
    font-size: var(--awd-panel-fs);
    border-radius: var(--awd-radius-dialog);
  }
  .tree-footer {
    padding: 8px 10px;
  }
  .tree-item-name {
    font-size: var(--awd-panel-fs);
  }

  .tree-expand-icon,
  .tree-expand-placeholder {
    width: 20px;
  }
  .tree-item-content {
    height: 32px;
    gap: 6px;
  }
  .view-mode-recycle .tree-item-content {
    padding-right: 68px;
  }
}

/* < 960px：直接压平缩进，避免层级 padding 把内容挤到“啥都看不见” */
@media (max-width: 960px) {
  .tree-item-content {
    padding-left: 10px !important;
  }
}

.folder-list {
  flex: 1;
  overflow-y: auto;
  padding: 16px;
  background-color: var(--awd-bg);
}

.folder-body {
  padding: 24rpx 40rpx;
  max-height: 520rpx;
  overflow-y: auto;
  background-color: var(--awd-surface);
}

.folder-item {
  display: flex;
  align-items: center;
  padding: 10px 12px;
  margin-bottom: 4px;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
  transition: all 0.2s;
  background-color: transparent;
}

.folder-item:hover {
  background-color: var(--awd-surface-3);
}

.folder-item.active {
  background-color: var(--awd-info-soft);
  color: var(--awd-info-text);
  font-weight: 500;
}

.folder-item.root-folder {
  border-bottom: 1px solid var(--awd-border);
  margin-bottom: 8px;
  font-weight: bold;
}

.folder-icon {
  margin-right: 8px;
  font-size: 18px;
}

.folder-indent {
  flex-shrink: 0;
}

.folder-arrow {
  width: 32rpx;
  text-align: center;
  margin-right: 8rpx;
  color: var(--awd-text-2);
}

.folder-arrow-placeholder {
  width: 32rpx;
  margin-right: 8rpx;
}

.tree-line {
  color: var(--awd-text-3);
  margin-right: 6px;
  font-family: monospace;
}

.empty-tip {
  text-align: center;
  color: var(--awd-text-3);
  padding: 20px;
  font-size: var(--awd-font-size-body);
}

.folder-item:active {
  background-color: var(--awd-surface-3);
}

.folder-item.active {
  background-color: var(--awd-info-soft);
  border: 1px solid var(--awd-info);
}

.folder-item.root-folder {
  font-weight: 600;
  background-color: var(--awd-surface);
  border: 1px solid var(--awd-info);
}

.folder-icon {
  font-size: 32rpx;
  margin-right: 12rpx;
  flex-shrink: 0;
}

.folder-name {
  flex: 1;
  font-size: 28rpx;
  color: var(--awd-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.folder-expand {
  font-size: 24rpx;
  color: var(--awd-text-2);
  margin-left: 8rpx;
  width: 32rpx;
  text-align: center;
  flex-shrink: 0;
}

.folder-level-1 {
  background-color: var(--awd-bg);
}

.folder-level-2 {
  background-color: var(--awd-surface-2);
}

.folder-level-3 {
  background-color: var(--awd-bg);
}

.tree-loading,
.tree-empty {
  padding: 40rpx;
  text-align: center;
  color: var(--awd-text-3);
}

.tree-list {
  padding: 6rpx;
}

.tree-item {
  position: relative;
  padding: 4rpx 6rpx;
  border-radius: 8rpx;
  margin-bottom: 0;
  transition: background-color 0.18s ease, box-shadow 0.18s ease;
}

/* Tag Strip - Vertical color bar on left side of file items */
.tag-strip {
  position: absolute;
  left: 0;
  top: 4rpx;
  bottom: 4rpx;
  width: 4rpx;
  border-radius: 2rpx;
  z-index: 1;
}

/* D19：不做奇偶行底色——灰白相间读起来像「选中了好几行」。行只有悬停与选中两种底色。 */
.tree-item:hover {
  background-color: var(--awd-panel-hover);
}

.tree-item:active {
  background-color: var(--awd-accent-soft);
}

/* Selection stays distinct from hover. */
.tree-list .tree-item.tree-item-selected {
  background-color: var(--awd-mint) !important; /* Forest Green Lighter Tint - darkened for visibility */
  box-shadow: var(--awd-shadow-card);
}

/* Cmd/Ctrl 多选样式 */
.tree-list .tree-item.tree-item-multi-selected {
  background-color: var(--awd-mint) !important;
  box-shadow: var(--awd-shadow-card);
}

/* 浅色主题的选中底是 mint，行内文字（文件名、引用次数）钉配对的深墨色 */
.tree-list .tree-item.tree-item-selected .tree-item-name,
.tree-list .tree-item.tree-item-selected .tree-item-ref-count,
.tree-list .tree-item.tree-item-multi-selected .tree-item-ref-count,
.tree-list .tree-item.tree-item-multi-selected .tree-item-name {
  color: var(--awd-text-on-mint);
}

/* 深色主题：压暗的松绿底 + 浅字，文件类型图标也看得清（dev-board#2292） */
html[data-theme='dark'] .tree-list .tree-item.tree-item-selected,
html[data-theme='dark'] .tree-list .tree-item.tree-item-multi-selected {
  background-color: color-mix(in srgb, var(--awd-accent) 45%, var(--awd-surface)) !important;
}
html[data-theme='dark'] .tree-list .tree-item.tree-item-selected .tree-item-name,
html[data-theme='dark'] .tree-list .tree-item.tree-item-selected .tree-item-ref-count,
html[data-theme='dark'] .tree-list .tree-item.tree-item-multi-selected .tree-item-ref-count,
html[data-theme='dark'] .tree-list .tree-item.tree-item-multi-selected .tree-item-name {
  color: var(--awd-text);
}

/* Removed vertical bar indicators to avoid conflict with Tag Strip */
.tree-item-multi-selected .tree-item-actions {
  opacity: 1;
  background: linear-gradient(to right, transparent 0%, var(--awd-accent-soft) 30%, var(--awd-accent-soft) 100%);
}

.tree-item-dragging {
  opacity: 0.5;
  transform: scale(0.95);
}

/* H5拖拽样式 */
/* .tree-item[draggable="true"] {
  cursor: move;
} */

/* 拖拽目标高亮 */
.tree-item-drop-target {
  outline: 2rpx dashed var(--awd-info);
  background-color: var(--awd-info-soft);
}

/* 外部文件正拖在树上：整个容器描一圈，提示「松手即导入」（dev-board#363） */
.tree-content.external-drag-over {
  box-shadow: var(--awd-shadow-sm);
}

.tree-item[draggable="true"]:hover {
  background-color: var(--awd-accent-soft);
}

.tree-item-content {
  position: relative; /* 确保内容在进度条之上 */
  z-index: 1;
  display: flex;
  align-items: center;
  gap: 10rpx;
  height: 52rpx; /* 紧凑行高，接近 Finder */
}

.view-mode-recycle .tree-item-content {
  padding-right: 84rpx; /* 预留右侧还原/彻底删除按钮空间，避免把文件名挤没 */
}

/* 树引导线 - 竖线 */
.tree-guide-line {
  position: absolute;
  top: 0;
  bottom: 0;
  width: 1px;
  background-color: transparent;
  border-left: 1px solid var(--awd-border-subtle);
  pointer-events: none;
}

.tree-expand-icon-wrapper {
  width: 32rpx;
  height: 32rpx;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}

.tree-expand-icon-img {
  width: 16rpx;
  height: 16rpx;
}

.tree-expand-placeholder {
  width: 32rpx;
  height: 32rpx;
}

.tree-item-icon-img {
  width: 32rpx;
  height: 32rpx;
  margin-right: 8rpx;
  transition: transform 0.2s;
}

.tree-item-icon-img.is-opened {
  transform: scale(1.2);
}

.tree-template-folder-icon {
  width: 32rpx;
  height: 32rpx;
  margin-right: 8rpx;
  cursor: help;
}

.tree-template-folder-icon svg {
  width: 100%;
  height: 100%;
  display: block;
}

.tree-item-name {
  flex: 1;
  font-size: 26rpx;
  color: var(--awd-text);
  letter-spacing: 0.2px;
  display: block;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 最近到期徽标（dev-board#900），kind 色同 TaskRow 的 .tr-due：逾期红 / 今天绿 / 7 天内琥珀 / 更远灰。
   让位规则：空间不够时先让文件名出省略号（名字基数大，按比例收缩主要落在名字上），
   名字收到 36px 下限后才轮到徽标被裁——不能把文件名挤没。 */
.tree-item-name:has(+ .tree-item-due) {
  min-width: 36px;
}

.tree-item-due {
  flex: 0 1 auto;
  min-width: 0;
  max-width: 96px;
  overflow: hidden;
  text-overflow: clip;
  white-space: nowrap;
  font-size: var(--awd-panel-fs-meta);
  line-height: 15px;
  padding: 0 5px;
  margin-right: 6px;
  border-radius: var(--awd-radius-sm);
  color: var(--awd-text-2);
  background: var(--awd-surface-2);

  &.is-overdue {
    color: var(--awd-danger-text);
    background: var(--awd-danger-soft);
  }

  &.is-today {
    color: var(--awd-accent-text);
    background: var(--awd-accent-soft);
  }

  &.is-soon {
    color: var(--awd-warning-text);
    background: var(--awd-warning-soft);
  }
}

/* 「被引用 N 次」角标（dev-board#107 单元 F3） */
.tree-item-ref-count {
  font-size: 20rpx;
  color: var(--awd-text-3);
  margin-left: 12rpx;
}

/* 窗口化「展开更多」占位行（dev-board#107 单元 F3） */
.tree-item-load-more {
  cursor: pointer;
}

.tree-item-load-more-text {
  flex: 1;
  font-size: 24rpx;
  color: var(--awd-accent-text);
}

.rename-input-wrapper {
  flex: 1;
  margin-right: 8rpx;
}

.rename-input {
  width: 100%;
  height: 44rpx;
  font-size: 26rpx;
  padding: 0 8rpx;
  background: var(--awd-surface);
  border: 1px solid var(--awd-info);
  border-radius: 4rpx;
}

.tree-item-actions {
  position: absolute;
  right: 0;
  top: 0;
  bottom: 0;
  display: flex;
  align-items: center;
  gap: 8rpx;
  padding-left: 48rpx; /* Width of gradient fade area */
  padding-right: 12rpx; /* Spacing from right edge */
  opacity: 0;
  transition: opacity 0.2s;

  /* Prevent pointer events on the gradient part so clicks go through if empty,
     but here we want it to block text interaction, so auto is fine.
     The mask ensures actions are clickable. */
}

.tree-item:hover .tree-item-actions {
  opacity: 1;
  /* Hover Background: matches rgba(18, 52, 77, 0.05) on white -> #F5F7FA */
  background: linear-gradient(to right, transparent 0%, var(--awd-surface-2) 30%, var(--awd-surface-2) 100%);
}

.tree-item-selected .tree-item-actions {
  opacity: 1;
  /* Selected Background: matches rgba(18, 52, 77, 0.08) on white -> #EFF4F8 */
  background: linear-gradient(to right, transparent 0%, var(--awd-info-soft) 30%, var(--awd-info-soft) 100%);
}

.action-btn {
  font-size: 22rpx;
  color: var(--awd-text-2);
  padding: 0 4rpx;
}

.recycle-back-btn {
  color: var(--awd-info-text) !important;
  font-size: var(--awd-panel-fs);
  cursor: pointer;
  padding: 0 12rpx;
  transition: all 0.2s;
  font-weight: 500;
}

.recycle-back-btn:hover {
  color: var(--awd-info-text) !important;
  text-decoration: underline;
}

.action-btn:active {
  opacity: 0.7;
}

.action-btn.icon-btn {
  width: 28rpx;
  height: 28rpx;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 4rpx;
  background: transparent;
  border: none;
  transition: color 0.2s;
}

.action-btn.icon-btn:hover {
  background-color: transparent;
  color: var(--awd-text);
  opacity: 0.8;
}

.action-icon {
  width: 24rpx;
  height: 24rpx;
  display: block;
}

/* 回收站对话框样式 */
.form-dialog-mask {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background-color: var(--awd-overlay);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1000;
}

.form-dialog-modal {
  width: 640rpx;
  max-width: 92vw;
  background-color: var(--awd-surface);
  border-radius: 16rpx;
  box-shadow: var(--awd-shadow-md);
  display: flex;
  flex-direction: column;
}

.folder-modal {
  width: 580rpx;
  max-width: 88vw;
  background-color: var(--awd-surface);
  border-radius: 16rpx;
  box-shadow: var(--awd-shadow-md);
  display: flex;
  flex-direction: column;
}

.form-dialog-header {
  padding: 32rpx 40rpx 16rpx;
  border-bottom: 1rpx solid var(--awd-border);
}

.form-dialog-title {
  font-size: 32rpx;
  font-weight: 600;
  color: var(--awd-text);
}

.form-dialog-subtitle {
  margin-top: 8rpx;
  font-size: 24rpx;
  color: var(--awd-text-2);
}

.form-dialog-body {
  padding: 24rpx 40rpx 8rpx;
  display: flex;
  flex-direction: column;
  gap: 24rpx;
}

.dialog-overlay {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background-color: var(--awd-overlay);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1000;
}

.dialog-content {
  background-color: var(--awd-surface);
  border-radius: 16rpx;
  overflow: hidden;
}

.dialog-header {
  padding: 32rpx;
  border-bottom: 1rpx solid var(--awd-border);
}

.dialog-title {
  font-size: 32rpx;
  font-weight: 500;
  color: var(--awd-text);
}

.dialog-body {
  padding: 32rpx;
}

.dialog-input {
  width: 100%;
  height: 80rpx;
  padding: 0 16rpx;
  border: 1rpx solid var(--awd-border);
  border-radius: 8rpx;
  font-size: 28rpx;
}

.dialog-footer {
  display: flex;
  border-top: 1rpx solid var(--awd-border);
}

.dialog-btn {
  flex: 1;
  height: 88rpx;
  border-radius: 0;
  font-size: 28rpx;
}

.dialog-btn-default {
  background-color: var(--awd-surface);
  color: var(--awd-text);
}

.dialog-btn-primary {
  background-color: var(--awd-info); /* 品牌深墨蓝 */
  color: var(--awd-text-on-accent);
}

.dialog-btn-primary[disabled] {
  opacity: 0.5;
}

.dialog-btn:first-child {
  border-right: 1rpx solid var(--awd-border);
}

/* Sort Menu Styles */
.sort-menu-mask {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 99;
}
.sort-menu {
  position: absolute;
  top: 8px;
  right: 8px;
  width: 120px;
  background: var(--awd-surface);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  box-shadow: var(--awd-shadow-md);
  padding: 4px 0;
  z-index: 100;
}
.sort-item {
  padding: 8px 12px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  display: flex;
  justify-content: space-between;
  cursor: pointer;
}
.sort-item:hover {
  background-color: var(--awd-surface-2);
}
.sort-item.active {
  color: var(--awd-info-text);
  font-weight: 500;
}

.header-row {
  display: flex;
  align-items: center;
  width: 100%;
}
/* patrol 20261202-0150: Manage Tags title and file name ran together on one line */
.header-row.is-stacked {
  flex-direction: column;
  align-items: flex-start;
}

.new-folder-btn {
  display: flex;
  align-items: center;
  padding: 4px 12px;
  background-color: var(--awd-surface-2);
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  cursor: pointer;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text);
  transition: all 0.2s;
  margin-left: auto;
}
.new-folder-btn:hover {
  background-color: var(--awd-surface-3);
  color: var(--awd-text);
}
.new-folder-btn .btn-plus {
  font-size: 18px;
  margin-right: 4px;
  font-weight: 300;
  line-height: 1;
}

/* Dialog styles */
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
  /* dev-board#884：内嵌的「创建新标签」表单（TagSelector.vue 的下拉，position:absolute）
     不参与本盒子的正常流布局，所以本盒子的高度只按标题/当前标签/输入框这些正常流内容
     撑出来——表单展开后经常比这份"自然高度"还高，又撞上下面的 overflow: hidden，
     结果是创建/取消按钮被裁在盒子外，且没有任何容器能滚（真机走查：两个区域滚动
     都没有位移）。给盒子一个视口相对的高度上限，逼 .awd-dialog-body 在超高时改用
     滚动而不是让盒子无限长高。 */
  max-height: 85vh;
  background-color: var(--awd-surface);
  border: 1px solid var(--awd-border);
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
}

.awd-dialog-title {
  font-family: var(--awd-font-sans); /* D16 */
  font-size: var(--awd-font-size-title);
  font-weight: 600;
  color: var(--awd-accent-text); /* Forest Green */
  line-height: 1.4;
  display: block;
}

.awd-dialog-subtitle {
  margin-top: 6px;
  font-size: var(--awd-font-size-body);
  color: var(--awd-text-2); /* Gray Medium */
  line-height: 1.5;
  display: block;
}

.awd-dialog-body {
  padding: 0 24px 24px;
  flex: 1;
  min-height: 0; /* Allow scrolling */
  overflow-y: auto; /* dev-board#884：min-height:0 只是让 flex 允许收缩，真正要滚起来还得靠这一行 */
}

.scrollable-body {
  max-height: 400px; /* Taller */
  overflow-y: auto;
}

.awd-dialog-text {
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text);
  line-height: 1.6;
}

.awd-input {
  width: 100%;
  height: 48px;
  padding: 0 16px;
  border: 1px solid var(--awd-border);
  border-radius: var(--awd-radius-md);
  font-size: var(--awd-font-size-reading);
  color: var(--awd-text);
  transition: all 0.2s;
}

.awd-input:focus {
  border-color: var(--awd-mint); /* Mint Green */
  box-shadow: var(--awd-shadow-md);
}

.awd-dialog-footer {
  display: flex;
  align-items: center;
  justify-content: center; /* Centered as requested */
  gap: 16px;
  padding: 24px;
  background-color: transparent;
  flex-shrink: 0;
}

/* Buttons */
.awd-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 44px; /* Slightly taller */
  padding: 0 32px; /* Wider padding */
  font-size: var(--awd-font-size-reading);
  font-weight: 500;
  border-radius: var(--awd-radius-md);
  cursor: pointer;
  transition: all 0.2s;
  min-width: 100px;
}

.awd-btn:active {
  transform: translateY(1px);
}

/* Primary uses the accent colour */
.awd-btn-primary {
  background-color: var(--awd-accent); /* Forest Green */
  color: var(--awd-text-on-accent);
  border: 1px solid transparent;
}
.awd-btn-primary:active {
  background-color: var(--awd-accent-hover);
}

/* Forest variant (redundant now but kept for compatibility) */
.awd-btn-forest {
  background-color: var(--awd-accent);
  color: var(--awd-text-on-accent);
}

/* New Danger Button for Delete */
.awd-btn-danger {
  background-color: var(--awd-danger);
  color: var(--awd-text-on-accent);
  border: 1px solid transparent;
}
.awd-btn-danger:active {
  background-color: var(--awd-danger);
}

.awd-btn-secondary {
  background-color: var(--awd-surface);
  color: var(--awd-text);
  border: 1px solid var(--awd-border);
}
.awd-btn-secondary:active, .awd-btn-secondary:hover {
  background-color: var(--awd-bg);
  border-color: var(--awd-border);
}

.awd-btn.disabled {
  opacity: 0.5;
  pointer-events: none;
}

/* Form & Fields */
.form-group {
  margin-bottom: 20px;
}
.form-group:last-child {
  margin-bottom: 0;
}

.form-label {
  display: block;
  font-size: var(--awd-font-size-body);
  font-weight: 500;
  color: var(--awd-text);
  margin-bottom: 8px;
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
.awd-dialog .tree-expand-icon-wrapper {
  width: 24px;
  height: 24px;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
}
.awd-dialog .tree-expand-icon-img,
.awd-dialog .tree-expand-svg {
  width: 11px;
  height: 11px;
  color: var(--awd-text-3);
  transition: transform 0.15s ease;
}
.awd-dialog .tree-expand-svg.is-open {
  transform: rotate(90deg);
}
.awd-dialog .tree-expand-placeholder {
  width: 24px;
}
.folder-icon-img,
.folder-icon-svg-wrap {
  width: 18px;
  height: 18px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--awd-accent-text);
  transition: transform 0.2s;
}
.folder-icon-svg-wrap svg {
  width: 16px;
  height: 16px;
}
.folder-icon-img.is-opened,
.folder-icon-svg-wrap.is-opened {
  transform: scale(1.08);
}
.folder-name {
  margin-left: 8px;
  font-size: var(--awd-font-size-body);
}

.rename-input-wrapper.dialog-rename {
  margin-left: 8px;
  flex: 1;
}

.rename-input-wrapper.dialog-rename .rename-input {
  width: 100%;
  height: 28px;
  padding: 0 8px;
  border: 1px solid var(--awd-mint);
  border-radius: var(--awd-radius-sm);
  background-color: var(--awd-surface);
  font-size: var(--awd-font-size-body);
}
.empty-tip {
  padding: 16px;
  text-align: center;
  color: var(--awd-text-3);
  font-size: var(--awd-font-size-body);
}



.recycle-glyph {
  width: 13px;
  height: 13px;
  flex-shrink: 0;
  color: var(--awd-accent-text);
}
</style>

