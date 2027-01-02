<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="libre-editor-wrapper" :class="{ 'evidence-drop-armed': evidenceDropArmed, presenting, 'format-readonly': formatReadOnly }">
    <!-- 文件保存状态保持固定位置；加载与其它错误仍走原有浮层。 -->
    <!-- 加载进度面板：引擎启动 + 文档下载/打开是感知最慢的一段（尤其大文档），
         把过程阶段化展示出来（用户反馈：不能更快，也要看得见进展）。 -->
    <view v-if="loadingOverlayVisible" class="libre-loading">
      <!-- 只读预览接力：文档字节一到就先用 docx-preview 本地渲出可读内容，
           引擎继续后台 boot；就绪后 overlay 整体消失、无缝换入可编辑视图。
           渲染失败/非 Word/空文档保持原进度卡片。 -->
      <view v-show="previewReady" class="libre-preview-strip" :class="{ 'libre-strip-no-webgl': noWebGL }">
        <!-- 没有 WebGL（dev-board#2491）：引擎不会启动，只留一行说明，没有进度条 -->
        <text v-if="noWebGL" class="libre-strip-text" role="status">{{ $t('editor.status.noWebGLFailed') }}</text>
        <template v-else>
          <view class="libre-strip-track"><view class="libre-strip-fill" :style="{ width: bootPct + '%' }"></view></view>
          <text v-if="openFailed" class="libre-strip-text libre-strip-error">{{ $t('editor.openFailed.previewNotice', { code: openFailCode }) }}</text>
          <text v-else-if="bootFailReason" class="libre-strip-text libre-strip-error" role="alert">{{ bootFailText }}</text>
          <text v-else-if="stuck" class="libre-strip-text" role="status">{{ $t('editor.loadStalled') }}</text>
          <text v-else class="libre-strip-text">{{ bootStageText }} {{ Math.round(bootPct) }}% — {{ $t('editor.previewReadableHint') }}</text>
          <!-- 引擎中途停掉、又没能重新打开（dev-board#3196）：磁盘上是几点的内容、哪些字可能没存进去 -->
          <text v-if="engineLossText" class="libre-strip-text libre-strip-error" role="alert">{{ engineLossText }}</text>
          <!-- 预览显示时加载卡片是藏着的：装载卡住或判定打不开时，出路放在这一行上（dev-board#2545） -->
          <view v-if="stripReloadVisible" class="libre-loading-retry libre-strip-reload" @click="retryLoad">
            <text>{{ openFailed ? $t('editor.openFailed.retry') : $t('editor.reloadEditor') }}</text>
          </view>
        </template>
      </view>
      <view v-show="previewReady" ref="docxPreviewHost" class="libre-preview-host"></view>
      <!-- 「文档无法打开」终态（dev-board#1018）：引擎拒收损坏文件，或重启重装后仍无响应。
           说清楚、给诊断码、给出路（只读预览 / 下载原文件 / 重启再试），不再对着 95% 干等。 -->
      <view v-if="!previewReady && openFailed" class="libre-loading-card libre-open-failed">
        <text class="libre-loading-name">{{ loadingTitle }}</text>
        <!-- 设了打开密码（O14）：在这里输密码，宿主解密后交给引擎；不支持的加密方式退回原说明 -->
        <view v-if="passwordPromptVisible" class="libre-password">
          <text class="libre-loading-error">{{ $t('editor.openFailed.passwordPrompt') }}</text>
          <input :key="'pw' + passwordAttempts" v-model="passwordInput" class="libre-password-input" type="password" password focus
            :placeholder="$t('editor.openFailed.passwordPlaceholder')" :disabled="passwordState === 'checking'" @confirm="submitPassword($event)" />
          <text v-if="passwordState === 'wrong' || passwordState === 'error'" class="libre-password-error">
            {{ passwordState === 'wrong' ? $t('editor.openFailed.passwordWrong') : $t('editor.openFailed.passwordError') }}
          </text>
          <view class="libre-loading-retry libre-password-submit" :class="{ busy: passwordState === 'checking' }" @click="submitPassword()">
            <text>{{ passwordState === 'checking' ? $t('editor.openFailed.passwordChecking') : $t('editor.openFailed.passwordOpen') }}</text>
          </view>
          <text class="libre-loading-dl">{{ $t('editor.openFailed.passwordNote') }}</text>
        </view>
        <text v-if="!passwordPromptVisible" class="libre-loading-error">{{ openFailCode === 'DOC_ENCRYPTED' ? $t('editor.openFailed.encryptedTitle') : (openFailLegacy && openFailCode === 'DOC_REJECTED' ? $t('editor.openFailed.legacyTitle') : $t('editor.openFailed.title')) }}</text>
        <text v-if="!passwordPromptVisible" class="libre-loading-dl">{{ $t('editor.openFailed.code', { code: openFailCode }) }}</text>
        <text v-if="engineLossText" class="libre-loading-error" role="alert">{{ engineLossText }}</text>
        <view v-if="canReadOnlyPreview && openFailCode !== 'DOC_ENCRYPTED'" class="libre-loading-retry" @click="openReadOnlyPreview">
          <text>{{ $t('editor.openFailed.readOnlyPreview') }}</text>
        </view>
        <view class="libre-loading-retry" @click="downloadOriginal">
          <text>{{ $t('editor.openFailed.download') }}</text>
        </view>
        <view v-if="openFailCode !== 'DOC_ENCRYPTED'" class="libre-loading-retry" @click="retryLoad">
          <text>{{ $t('editor.openFailed.retry') }}</text>
        </view>
      </view>
      <!-- 没有 WebGL 又没有可显示的只读预览（PPT 无缓存、表格第一屏有对象、下载失败…）：文件名 + 同一行说明 -->
      <view v-if="noWebGLCardVisible" class="libre-loading-card libre-open-failed">
        <text class="libre-loading-name">{{ loadingTitle }}</text>
        <text class="libre-no-webgl-text" role="status">{{ $t('editor.status.noWebGLFailed') }}</text>
      </view>
      <view v-if="readFailed && !openFailed" class="libre-loading-card libre-open-failed" role="alert">
        <text class="libre-loading-name">{{ loadingTitle }}</text>
        <text class="libre-loading-error">{{ $t('editor.status.' + statusKey) }}</text>
        <text v-if="readRetryable" class="libre-loading-dl">{{ $t('editor.readFailed.autoRetry') }}</text>
        <text v-if="engineLossText" class="libre-loading-error">{{ engineLossText }}</text>
        <view v-if="readRetryable" class="libre-loading-retry" @click="retryLoad">
          <text>{{ $t('editor.readFailed.retry') }}</text>
        </view>
      </view>
      <view v-if="(!previewReady || chromeInitFailed) && !openFailed && !readFailed && !noWebGLCardVisible" class="libre-loading-card">
        <view class="libre-doc-icon">
          <view class="doc-fold"></view>
          <view class="doc-line l1"></view>
          <view class="doc-line l2"></view>
          <view class="doc-line l3"></view>
        </view>
        <text class="libre-loading-name">{{ loadingTitle }}</text>
        <view class="libre-progress-track">
          <view class="libre-progress-fill" :style="{ width: bootPct + '%' }">
            <view class="libre-progress-shimmer"></view>
          </view>
        </view>
        <view class="libre-loading-meta">
          <text class="libre-loading-stage">{{ bootStageText }}</text>
          <text class="libre-loading-pct">{{ Math.round(bootPct) }}%</text>
        </view>
        <text v-if="dlText" class="libre-loading-dl">{{ dlText }}</text>
        <text v-if="!stuck" class="libre-loading-hint">{{ $t('editor.firstOpenHint') }}</text>
        <text v-else class="libre-loading-hint" role="status">{{ $t('editor.loadStalled') }}</text>
        <!-- 引擎 boot 失败：说清楚原因，否则用户只看得到一根不动的进度条。 -->
        <text v-if="bootFailReason" class="libre-loading-error">{{ bootFailText }}</text>
        <text v-if="chromeInitFailed" class="libre-loading-error">{{ $t('editor.toolbar.viewPrefsFailed') }}</text>
        <text v-if="engineLossText" class="libre-loading-error" role="alert">{{ engineLossText }}</text>
        <!-- 同一阶段长时间无进展（大概率是下载/装载卡住）：给出可点的出路，
             而不是让用户对着一根不动的进度条干等。 -->
        <view v-if="stuck || chromeInitFailed" class="libre-loading-retry" @click="retryLoad">
          <text>{{ $t('editor.retryLoad') }}</text>
        </view>
      </view>
    </view>
    <!-- The Electron <webview> is created imperatively (uni-app's template
         compiler does not know the <webview> tag); it mounts into this host.
         审阅面板与画布并排（挤宽而非浮层）——webview 是独立合成层，浮层压在
         上面的行为不可靠。 -->
    <!-- 原生外壳先隐藏并核验，再显示正文和自建工具栏。设置中的原生菜单开关仍保留。 -->
    <!-- file 判空不能省：预热备胎（file=null）也会走到 ready，工具栏挂上去就会
         对着一个隐藏的空白实例白跑 get_ui_state/list_styles/list_fonts。 -->
    <EditorToolbar
      v-if="ready && file && !loadingOverlayVisible && (docKind === 'writer' || docKind === 'calc' || docKind === 'impress')"
      ref="toolbar"
      :doc-kind="docKind"
      :executor="executor"
      :initial-state="initialToolbarState"
      :refresh-key="uiRefreshKey"
      :review-open="reviewOpen"
      :semantic-writing-on="semanticWritingOpen"
      :semantic-writing-available="semanticWritingAvailable"
      :writing-assistance-on="writingAssistanceOpen"
      :writing-assistance-available="writingAssistanceAvailable"
      @toggle-review="reviewOpen = !reviewOpen"
      @visual-review="runVisualReview"
      @toggle-semantic-writing="toggleSemanticWriting"
      @toggle-writing-assistance="toggleWritingAssistance"
      @changed="inputError = ''; onDocModified()"
      @not-applied="showEditNotApplied"
      @ui-state="onToolbarState"
      @focus-editor="focusEditor"
      @return-focus="returnFocusFromToolbar"
      @ai-format="onToolbarAiFormat"
      @slideshow="onSlideshow"
    />
    <!-- 加载遮罩覆盖期间预留与 .etb 等高的占位条，揭开遮罩切换至工具栏时零高度差，避免 webview 重排黑帧（Round-7 P1-1） -->
    <view
      v-else-if="file && loadingOverlayVisible && (docKind === 'writer' || docKind === 'impress')"
      class="libre-toolbar-reserve"
      aria-hidden="true"
    ></view>
    <!-- EditorNoticeRow（main.js 全局注册）：高度固定的一行。往编辑器上方加新的提示条，都放进它里面，不许另占高度，
         否则提示条一出现或消失就会把文档推动，单击变成拖选。 -->
    <EditorNoticeRow ref="noticeRow" class="libre-notice-row" @return-focus="returnFocusFromToolbar">
    <!-- 文件保存状态只反映当前编辑内容是否落盘；版本提交与同步在全局面板管理。 -->
    <view v-if="authorPromptVisible" class="libre-author-prompt" role="region" :aria-label="$t('editor.authorPrompt.text')">
      <text class="libre-author-prompt-text">{{ $t('editor.authorPrompt.text') }}</text>
      <input v-model="authorPromptInput" class="libre-author-prompt-input" :maxlength="24" :placeholder="$t('editor.authorPrompt.placeholder')" @confirm="saveAuthorPrompt" />
      <view class="libre-author-prompt-btn primary" role="button" @tap="saveAuthorPrompt()"><text>{{ $t('editor.authorPrompt.save') }}</text></view>
      <view class="libre-author-prompt-btn" role="button" @tap="dismissAuthorPrompt"><text>{{ $t('editor.authorPrompt.later') }}</text></view>
      <text v-if="authorPromptError" class="libre-author-prompt-error">{{ authorPromptError }}</text>
    </view>
    <template #state>
    <view v-if="saveStateText" class="libre-save-bar" :class="{ 'is-quiet': saveBarQuiet }">
      <view v-if="saveStateText" class="libre-save-state" :class="{ error: isError && !saving }" role="status">
        <text class="libre-save-label" :title="saveStateText">{{ saveStateText }}</text>
        <text v-if="(statusKey === 'saveFailed' || statusKey === 'movedSaveFailed') && !saving" class="libre-save-retry" @tap="retrySave({ commitCell: true, keepTyping: true })">{{ $t('editor.retrySave') }}</text>
        <text v-if="statusKey === 'movedSaveFailed' && !saving" class="libre-save-retry" @tap="saveCopyAs">{{ $t('editor.saveCopyAs') }}</text>
        <text v-if="diskConflictNotKept && statusKey !== 'movedSaveFailed' && !saving" class="libre-save-retry" @tap="saveCopyAs">{{ $t('editor.saveCopyAs') }}</text>
        <text v-if="invalidDocxCopied && localSaveReason === 'DOCX_INVALID_XML' && !saving" class="libre-save-retry" @tap="saveInvalidDocxCopy()">{{ $t('editor.officeRecovery.saveCopy') }}</text>
        <text v-if="statusKey === 'binnedSaveFailed' && !saving" class="libre-save-retry" :class="{ busy: binRestoreBusy }" @tap="restoreFromBin">{{ $t('editor.restoreFromBin') }}</text>
        <text v-if="statusKey === 'binnedSaveFailed' && !saving" class="libre-save-retry" @tap="closeBinnedTab">{{ $t('editor.closeBinnedTab') }}</text>
        <text v-if="legacyProtected" class="libre-save-retry libre-legacy-copy" :class="{ busy: legacyCopyBusy }" @tap="saveProtectedCopy">{{ legacyCopyBusy ? $t('editor.legacyProtected.copying') : $t(legacyImport ? 'editor.legacyProtected.saveCopyPlain' : 'editor.legacyProtected.saveCopy', { ext: legacyProtected }) }}</text>
      </view>
    </view>
    </template>
    <view v-if="officeLossWaiting && officeLossFindings.length" class="libre-office-loss" role="region" :aria-label="officeLossDescription">
      <text>{{ officeLossDescription }}</text>
      <text class="libre-loss-detail">{{ $t(officeDraftRetained ? 'editor.officeRecovery.waiting' : 'editor.officeRecovery.waitingUnretained') }}</text>
      <button v-if="officeLossFindings.some(item => item.kind === 'originalStoreFull')" type="button" @click="$refs.officeRecoveryBar?.openManager()">{{ $t('editor.officeRecovery.manageKept') }}</button>
      <button type="button" @click="resolveOfficeLoss('copy')">{{ $t('editor.officeRecovery.saveCopy') }}</button>
      <button type="button" @click="resolveOfficeLoss('overwrite')">{{ $t(officeLossFindings.some(item => ['originalStoreFull', 'originalUnavailable', 'originalDamaged'].includes(item.kind)) ? 'editor.officeRecovery.saveWithoutOriginal' : 'editor.officeRecovery.saveAnyway') }}</button>
    </view>
    <!-- 外部 Agent（MCP propose_revision）的待审修订：仅激活的已打开文件显示，接受后以修订痕迹落入文档 -->
    <!-- PendingRevisionBar 在 main.js 全局注册：不进本组件的 script，免得抽取源码构建组件的测试夹具逐个补桩 -->
    <OfficeRecoveryBar v-if="file && file.id && active && canWrite" ref="officeRecoveryBar" :input-session="inputRecoverySession" :refresh-signal="backendHealthRecoverySeq || 0" :project-id="projectId" :file="file" :active="active" :can-write="canWrite && !formatReadOnly"
      @restore="$emit('restore-original', $event)" @resume="resumeOfficeRecovery" @copy="saveOfficeRecoveryCopy" />
    <PendingRevisionBar v-if="file && file.id && active" :project-id="projectId" :file-id="file.id" :executor="pendingRevisionExecutor" />
    <!-- AssignmentDraftBar 在 main.js 全局注册：交办待处理草稿的紧凑单行接受/忽略条，普通文件零占位（Round-5 P1 #4c / Round-7 P1-1）。
         在遮罩覆盖期间即挂载并预取待处理记录，避免揭开遮罩后晚到的 35px 插入挤压画布引发黑帧。 -->
    <AssignmentDraftBar
      v-if="file && file.id && active && !docLoadFailed && docKind === 'writer'"
      ref="assignmentDraftBar"
      :project-id="projectId"
      :file-id="file.id"
      @draft-state="onAssignmentDraftState"
    />
    <view v-if="engineSilent" class="libre-input-error libre-engine-notice libre-engine-silent" role="alert">
      <text user-select>{{ engineSilentText }}</text>
      <button v-if="engineWordsMissing" :title="$t('common.close')" type="button" :aria-label="$t('common.close')" @click="engineSilent = engineSilentLong = engineWordsMissing = false">×</button>
    </view>
    <!-- One notice per opened file (dev-board#2775 B10): what the open-time check found, merged with #3136's -->
    <view v-if="openNoticeLines.length" class="libre-input-error libre-engine-notice libre-open-notice" role="alert">
      <view class="libre-open-notice-text">
        <text v-for="(line, i) in openNoticeLines" :key="i" user-select>{{ line }}</text>
      </view>
      <button :title="$t('common.close')" type="button" :aria-label="$t('common.close')" @click="closeOpenNotice">×</button>
    </view>
    <!-- 修改未生效（V01） -->
    <view v-if="inputError" class="libre-not-applied" role="alert">
      <view class="libre-not-applied-text">
        <text class="libre-not-applied-title">{{ inputErrorTitle || $t('editor.notApplied.title') }}</text>
        <text class="libre-not-applied-reason" user-select>{{ inputError }}</text>
      </view>
      <button :title="$t('common.close')" type="button" :aria-label="$t('common.close')" @click="closeInputError">×</button>
    </view>
    <!-- dev-board#2775: the file was changed outside the editor; the save went to a copy and the editor reloaded -->
    <view v-if="diskConflictCopyName" class="libre-not-applied libre-disk-conflict" role="alert">
      <view class="libre-not-applied-text">
        <text class="libre-not-applied-title">{{ $t('editor.diskConflict.title') }}</text>
        <text class="libre-not-applied-reason" user-select>{{ $t('editor.diskConflict.copySaved', { name: diskConflictCopyName }) }}</text>
      </view>
      <button :title="$t('common.close')" type="button" :aria-label="$t('common.close')" @click="diskConflictCopyName = ''">×</button>
    </view>
    <!-- dev-board#2775: the save would have changed text nobody edited; it went to a copy, the file is unchanged -->
    <view v-if="textLossCopyName && !openNoticeHoldsCopy" class="libre-not-applied libre-text-loss" role="alert">
      <view class="libre-not-applied-text">
        <text class="libre-not-applied-title">{{ $t('editor.textLoss.title') }}</text>
        <text class="libre-not-applied-reason" user-select>{{ textLossMessage() }}</text>
        <text v-for="(line, i) in textLossLines()" :key="i" class="libre-not-applied-reason libre-text-loss-line" user-select>{{ line }}</text>
        <text v-if="copyMayNotOpenText()" class="libre-not-applied-reason" user-select>{{ copyMayNotOpenText() }}</text>
        <text v-if="textLossPreviousName" class="libre-not-applied-reason" user-select>{{ $t('editor.textLoss.previousLeft', { previous: textLossPreviousName }) }}</text>
      </view>
      <button :title="$t('common.close')" type="button" :aria-label="$t('common.close')" @click="textLossCopyName = ''">×</button>
    </view>
    <!-- After the engine was replaced. First in the row only while it names characters that were not written, or asks for a click -->
    <view v-if="engineNoticeText" class="libre-not-applied libre-engine-notice" :class="{ 'is-info': !engineDroppedText && !clickToType }" role="alert">
      <view class="libre-not-applied-text"><text class="libre-not-applied-reason" user-select>{{ engineNoticeText }}</text></view>
      <button v-if="engineNotice || engineDroppedText" :title="$t('common.close')" type="button" :aria-label="$t('common.close')" @click="closeEngineNotice">×</button>
    </view>
    <!-- 改字 stale 提示条：非阻塞，不依赖审阅面板开着 -->
    <EvidenceStaleBar
      :items="staleItems"
      @keep="onStaleKeep"
      @locate="onEvidenceLocate"
      @ignore="onStaleIgnore"
    />
    </EditorNoticeRow>
    <!-- review-overview-open：审阅概览现在浮在画布右侧（不挤宽画布），画布上的
         宿主浮层据此让出面板宽度，见样式 .libre-review-overview 之后那一段。 -->
    <view class="libre-body" :class="{ 'review-overview-open': reviewOverviewShown, 'review-en': reviewPanelEn }">
      <!-- 浮层必须钉在**画布**上而不是整个编辑器上：审阅面板是并排挤宽的，钉在
           外层右上角会正好压住面板的「修订/批注」标题行（真机截图实证）。 -->
      <OfficeNavigation
        v-if="ready && file && !loadingOverlayVisible && docKind === 'impress'"
        :key="'slides-' + file.id" :executor="executor" kind="impress"
        :refresh-key="uiRefreshKey" :content-key="navigationContentKey" :active="active"
        :current-item="navigationCurrentItem" :structure-key="navigationStructureKey" :can-background-work="canRunNavigationWork"
        @navigate="onOfficeNavigate"
      />
      <view class="libre-canvas-wrap">
        <view :id="hostId" class="libre-host" :class="{ 'libre-host-loading': loadingOverlayVisible }"></view>
        <!-- 证据关联投放层（EvidenceLink）：画布是 webview/iframe，HTML5 拖放事件落在它
             的文档里而不是宿主，外层容器直接绑 @drop 收不到。所以文件树/暂存区一开始
             拖（uni 事件 file-drag-start）就在画布上铺一层透明接收层，drop 落在这层上。
             选区在拖之前已经选好，接收层挡住画布不影响建链。 -->
        <view
          v-if="evidenceDropArmed && ready && file"
          class="libre-evidence-drop"
          :class="{ over: evidenceDropOver }"
          @dragenter.prevent="onEvidenceDragOver"
          @dragover.prevent="onEvidenceDragOver"
          @dragleave="onEvidenceDragLeave"
          @drop.prevent="onEvidenceDrop"
        >
          <text class="libre-evidence-hint">{{ $t('workbench.evidence.dropHint') }}</text>
        </view>
        <!-- 硬上限换引擎（dev-board#2174）：盖住画布接住键盘，打的字先显示在这里，换好后放回文档 -->
        <view v-if="memoryRenewing" class="libre-memory-renew" role="status" @tap="focusRenewInput">
          <view class="libre-memory-renew-card">
            <text class="libre-memory-renew-title">{{ $t('editor.engineOptimizing') }}</text>
            <textarea ref="renewInput" v-model="renewTyped" class="libre-memory-renew-input" :maxlength="-1"
                      :placeholder="$t('editor.engineOptimizingHint')" />
          </view>
        </view>
        <view class="libre-float">
          <view v-if="displayStatus && !loadingOverlayVisible" class="libre-pill" :class="{ error: isError }">
            <view v-if="!isError && !ready" class="libre-spin"></view>
            <text>{{ displayStatus }}</text>
          </view>
          <!-- 审阅面板开关：页边小字读不到作者/时间，面板才是修订的权威视图。
               Calc/Impress 都没有修订（redline）机制，按 docKind 隐藏——不能只是点了没反应。
               Writer 上这个开关已经在自建工具栏里，浮层不再重复一个。 -->
          <text v-if="ready && !loadingOverlayVisible && showsReview && docKind !== 'writer'"
                class="libre-review-btn" :class="{ on: reviewOpen }"
                @tap="reviewOpen = !reviewOpen">{{ $t('editor.reviewBtn') }}</text>
        </view>
      </view>
      <ReviewPanel
        class="libre-review-overview"
        v-if="reviewOverviewShown"
        ref="review"
        :executor="executor"
        :refresh-key="reviewRefreshKey"
        :document-location="reviewLocation"
        :project-id="projectId"
        :doc-file-id="file && file.id"
        :self-author="selfAuthor"
        :provenance="provenanceForPanel"
        :inline-review="inlineReviewState"
        :autocomplete="writingAssistanceState"
        @open-history="openProvenanceHistory"
        @close="reviewOpen = false"
        @changed="onReviewChanged"
        @locate="onEvidenceLocate"
        @inline-review="onInlineReviewAction"
      />
    </view>
    <OfficeNavigation
      v-if="ready && file && !loadingOverlayVisible && docKind === 'calc'"
      :key="'sheets-' + file.id" :executor="executor" kind="calc"
      :refresh-key="uiRefreshKey" :content-key="navigationContentKey" :active="active"
        :current-item="navigationCurrentItem" :structure-key="navigationStructureKey" :can-background-work="canRunNavigationWork" :writable="canWrite && !formatReadOnly"
      @navigate="onOfficeNavigate" @add-sheet="$refs.toolbar && $refs.toolbar.addCalcSheet()"
      @rename-sheet="(name, newName) => $refs.toolbar && $refs.toolbar.renameCalcSheet(name, newName)"
      @delete-sheet="name => $refs.toolbar && $refs.toolbar.deleteCalcSheet(name)"
    />
  </view>
</template>

<script>
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { OfficeLossDecision, confirmOfficeDraft } from '@/utils/officeLossDecision.js'
import { showDialog } from '@/utils/dialog.js'
import { isOfficeSaveSupported } from '@/utils/officeSaveFormat.js'
import { errorText } from '@/utils/errorToast.js'
import { announceAiChangesWithdrawn } from '@/utils/aiChangesWithdrawn.js'
// LibreOfficeEditor.vue — HOST-side embed of the LibreOffice editor as an
// Electron <webview partition="persist:zetaoffice"> inside the MAIN renderer.
// Epic #43.
//
// The webview loads dist/zetaoffice/editor.html over the shared same-origin
// server, gets COOP/COEP isolation from desktop/main/zetaoffice-session.js (so
// LOWA's SharedArrayBuffer works), and is wrapped by createWebviewEditorExecutor
// (#52) into the standard executeCommand(action, params) contract. Mounted only
// by the project-overview keep-alive pool as the product inline document editor
// （原 ⌘⇧O 实验覆盖层与探针工具栏已移除）.

import { beginDocumentSave, checkpointSaveBarrier, documentCheckpointGeneration, reconcileCheckpointSaveBarrier } from '@/utils/checkpointSaveBarrier.js'
import { webviewTransport, iframeTransport } from '@/composables/useZetaOfficeWebview.js'
import { createRelayExecutor, PROBE_ACTION, PROBE_BUDGET_MS } from '@/composables/zetaOfficeRelay.js'
import { EDITOR_NO_WEBGL } from '@/composables/zetaOfficeWebGL.js'
import { classifyLoadFailure, shouldSelfHealLoadFailure, loadBudgetMs, reopenBudgetMs, openFailureOf, STATUS_OPEN_FAILED, DIAG_DOC_REJECTED, DIAG_DOC_ENCRYPTED, isEncryptedOoxml, isReadFailure, shouldRetryReadOnRecovery } from '@/utils/editorLoadFailure.js'
import ReviewPanel from '@/components/ReviewPanel.vue'
import OfficeNavigation from '@/components/OfficeNavigation.vue'
import EditorToolbar from '@/components/EditorToolbar.vue'
import EvidenceStaleBar from '@/components/EvidenceStaleBar.vue'
import { createFile, getCloudWriteHeaders, getCheckpointRestoreWriteState, getFileBytesUrl, getFileWriteUrl, listEvidenceLinks, reportEvidenceAnchors, keepEvidenceAnchor, getCurrentUser as fetchAuthUser, getFileLocalPath, labelExportedPdf, getAiConfig, getFileDetail, restoreFile } from '@/services/api.js'
import { createInputRecorder } from '@/utils/officeInputRecovery.js'
import { officeInputStore } from '@/services/officeInputRecovery.js'
import { getAuthHeaders, getCurrentUser } from '@/utils/auth.js'
import { findRevisionsNotShown } from '@/utils/docxRevisionCheck.js'
import { draftLoadOptions, resolveCurrentUserId } from '@/utils/ownBlankDraft.js'
import { createAuthorNameResolver, REDLINE_AUTHOR_KEY, MAX_REDLINE_AUTHOR_CHARS, needsAuthorPrompt, personalName } from '@/utils/editorAuthor.js'
import { host, isDesktopHost } from '@/services/host.js'
import { watchDownloadDone, displayName } from '@/utils/downloadDone.js'
import { anchorHash } from '@/utils/anchorHash.js'
import { StaleQueue } from '@/utils/evidenceStaleQueue.js'
import { createAnchorChecker, resolveKeepText } from '@/composables/useEvidenceAnchors.js'
import { EVIDENCE_CHANGED_EVENT } from '@/utils/evidenceEvents.js'
import { DOC_MUTATED_EVENT, DOC_EDIT_FAILED_EVENT } from '@/utils/docEvents.js'
import { editNotAppliedNotice } from '@/utils/editNotApplied.js'
import { nextInputSwitchEpoch, nowWallMs, isInteractiveFocusOutsideEditor as isExternalInteractiveFocus, createTabInputHandoff } from '@/utils/editorInputHandoff.js'
import { buildAiFormatPrompt, buildAiSelectionRevisePrompt, AI_PROMPT_EVENT } from '@/utils/paragraphFormat.js'
import { getResolvedTheme, activeSkinTokens, APP_THEME_EVENT } from '@/utils/appTheme.js'
import { getWriterViewOptions } from '@/utils/editorViewPrefs.js'
// 懒建：只有 PPT 路径会用到（组件脚本在多个测试桩里求值，模块顶层不调导入）
let slidePreviewCacheInstance = null
const slidePreviewCache = () => slidePreviewCacheInstance || (slidePreviewCacheInstance = createSlidePreviewCache())
import { isEnglish, getAppLanguage } from '@/utils/appLanguage.js'
import { stampApplication } from '@/utils/docxAppProps.js'
import { exportHasLatestInput } from '@/utils/savedInputCheck.js'
import { documentStampApplication } from '@/utils/documentGeneratorSetting.js'
import { createInlineReviewHost } from '@/composables/inlineReviewHost.js'
import { topUpClosed } from '@/utils/siteLinks.js'
import { requireAccount, requireRecharge } from '@/utils/requireAccount.js'
import { createWritingAssistanceHost } from '@/composables/writingAssistanceHost.js'
import { loadWritingReviewModels, writingReviewersText } from '@/utils/writingReviewModels.js'
import { createSemanticWritingHost } from '@/composables/semanticWritingHost.js'
import { createSlidePreviewCache, fingerprint as previewFingerprint, renderSlideCards } from '@/composables/slidePreviewCache.js'
import { getSemanticWritingSettings, saveSemanticWritingSettings, createSemanticWritingSuggestion, getSemanticWritingSuggestion, cancelSemanticWritingSuggestion, acceptSemanticWritingSuggestion } from '@/services/api.js'
import { getProvenance, reviewDocInsight, listWritingCompletions, learnWritingCompletions, deleteWritingCompletion, clearWritingCompletions, lookupWritingSelection, getDocInsightEntity, getWritingCompletionDetail } from '@/services/api.js'
import { tellPrice } from '@/utils/priceNoticeGate.js'
import { guestPointToHost } from '@/utils/insightPopup.js'
import { alignProvenance, provenanceSummary } from '@/utils/provenanceAlign.js'
import { localContentUrl, localContentCapability, observeLocalContentBackend, downloadLocalContent, createLocalContentSave, saveLocalContent, cancelLocalContent } from '@/utils/localContentProtocol.js'
import { resolveDocumentSaveOperation } from '@/utils/checkpointSaveBarrier.js'
import { runCommandById } from '@/utils/appMenuBridge.js'
import { charactersOf, createTypingLedger, keyMayChangeText } from '@/utils/unsavedTyping.js'
import { createHostPressWatch, eventWall, keyAtControl, onNotice } from '@/utils/hostKeyOwner.js'
import { addDocument, documentPressed, documentUncovered, pressMissedDocument } from '@/utils/outsidePress.js'
import { createEditorKeyCounts, keyCountsOn } from '@/utils/editorKeyCounts.js'
import { createEngineWatch, commandAllowanceMs, isWholeRead, WATCH_TICK_MS, STALL_ASK_MS, STALL_DOUBT_MS, STALL_TELL_MS, STALL_TELL_FACTOR, STALL_CLOSE_MS, STALL_MIN_MS, REOPEN_MIN_MS, STALL_WORK_FACTOR, CLOSE_MIN_MS } from '@/utils/engineWatch.js'

let seq = 0

// 当前用户的展示名。两个地方要用同一个串：随 load_document 传给引擎（用户本人的
// 修订以此署名）与审阅面板的「我」这一桶（dev-board#377）。抽成一处，免得哪天
// 一边加了兜底另一边没加，用户自己的修订被归成「其他人」。
// 取数与判定在 utils/editorAuthor.js（那边没有 import，跑得了 node --test）：
// 本地缓存（登录页写的）里没有名字时要问一次 /api/auth/me——桌面 local-mode 免登
// 从不写那个缓存键，读空串的后果是引擎按自己的兜底署「未知作者」。
// **不许回落 username**（Spec §6）：手机号注册的用户名是 `u`+随机串，落进批注与修订
// 就是永久的——历史条目不回填。
let authorResolver = null
function authorNames() {
  if (!authorResolver) {
    authorResolver = createAuthorNameResolver({
      readCached: () => getCurrentUser() || null,
      fetchRemote: () => fetchAuthUser().then((r) => (r && r.data) || null),
      readOverride: () => { try { return uni.getStorageSync(REDLINE_AUTHOR_KEY) || '' } catch (e) { return '' } },
    })
  }
  return authorResolver
}
function currentAuthorName() { return authorNames().current() }
// 当前用户 id（判「自己新建的空白稿」用，dev-board#1910）：拿到一次就记住，身份切换时清掉。
let currentUserIdCache = null
async function currentUserIdForDraft() {
  if (currentUserIdCache != null) return currentUserIdCache
  currentUserIdCache = await resolveCurrentUserId({
    readCached: () => getCurrentUser() || null,
    fetchRemote: () => fetchAuthUser().then((r) => (r && r.data) || null),
  })
  return currentUserIdCache
}
// D8：「以后再说」只管本次启动，所有编辑器实例共用（不在每份文档上重复问）。
let authorPromptDismissed = false
function readAuthorOverride() { try { return uni.getStorageSync(REDLINE_AUTHOR_KEY) || '' } catch (e) { return '' } }
// 保存失败后的有界退避（B7）：第 n 次连续失败等 SAVE_RETRY_DELAYS_MS[n]，封顶 60 秒。
const SAVE_RETRY_DELAYS_MS = [5000, 15000, 30000, 60000]
// 自动保存所需的空闲时长：上次导出耗时的 2 倍，夹在 1.5–8 秒（office-tier1 O8）
function autoSaveIdleMs(lastExportMs) {
  return Math.max(1500, Math.min(8000, 2 * (Number(lastExportMs) || 0)))
}
// 脏数据存活超过该时长即不再为「命令繁忙 / 刚输入」让路，强制导出保存（崩溃丢失上限）。
const FORCE_SAVE_DIRTY_AGE_MS = 10000
// dev-board#2775: the open-time text check. The backend compares the engine's export of the file just opened (nothing
// edited yet) with the file on disk and answers what a save would lose. A save waits for that answer; anything other
// than a definite answer is 'none' (the backend then checks the save itself), never 'clean'.
const OPEN_LOSS_KINDS = ['text', 'revision', 'comment', 'link', 'picture', 'toc', 'mailMerge', 'date', 'control', 'chart', 'frame', 'wordArt', 'commentRef']
// Kinds shown under another one's name.
const OPEN_LOSS_NAMES = { commentRef: 'comment' }
// Why a save went to a copy that Word may not open: kinds of the text check, and reasons of a refused save
// (docxSaveGuard.js). Word opens a copy kept for any other reason, with less in it.
const WORD_MAY_NOT_OPEN = ['control', 'chart', 'date', 'commentRef', 'hugeDrawing', 'emptyPicture']
const BASELINE_TIMEOUT_MS = 60000
const BASELINE_GATE_MS = 65000 // the save never waits longer than this, whatever the check does
// Files the engine hung on, died on or broke on in the open-time check (its export runs out of stack on some files, e.g.
// a line shape in the text with a floating picture in the header). File id -> SHA-256 of those bytes, for this
// window: the same bytes then open without the check ('unchecked': saved as before the check existed), so the file can
// be read and nothing loops. Every other file, and this one once its bytes change, is checked as usual.
const baselineBrokeEngine = new Map()
const BASELINE_ABANDONED_MS = 10000 // closed or retried after waiting this long counts as a hang; sooner is just a quick close
// dev-board#3186: such a file is checked again in a second, hidden engine (the user's engine keeps the file open and
// editable meanwhile). Borrowing waits at most RECHECK_BORROW_MS for an engine, the check itself gets the largest load
// budget. Machines that keep one or two engines (useConservativeLibrePool) lend none: the file is 'unchecked'. File id ->
// SHA-256 of bytes the second engine could not check either, so the same bytes are not tried a third time.
const RECHECK_BORROW_MS = 90000
const RECHECK_LOAD_MS = 180000
const recheckFailed = new Map()
const ENGINE_BROKEN = /call stack|too much recursion|out of bounds|unreachable|signature mismatch|\baborted\b/i // a wasm trap, not a file the engine refuses to export
function engineBytes(raw) {
  if (raw instanceof Uint8Array) return raw
  if (raw instanceof ArrayBuffer) return new Uint8Array(raw)
  if (raw && raw.buffer instanceof ArrayBuffer) return new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength)
  if (Array.isArray(raw)) return new Uint8Array(raw)
  return null
}
// AI 命令在飞（修订风暴）时仍按旧的 60s 上限：每 10s 硬塞一次全文导出会把风暴中的
// 滚动重新冻住（见 autoSave 注释）；用户自己打字停顿时才用 10s。
const FORCE_SAVE_DIRTY_AGE_BUSY_MS = 60000
// 引擎堆硬上限（dev-board#2174）：一直在打字或撤销时 8 秒安静门永远不开，堆会一路涨到 1 GB 中止、
// 丢掉上次保存之后的输入。越过 recycleAt 后改为每 3 秒量一次；到 hardAt 不再等安静：先把键盘从引擎
// 挪到宿主（字先记在宿主）→ 确认保存成功 → 换引擎 → 把记下的字放回原处。
const ENGINE_HEAP_HARD_AT = 0.85
const ENGINE_HEAP_WATCH_MS = 3000
// 低于 recycleAt 时按最快增长（约 16 MB/s：Final 视图连续撤销每次 +8–17 MB）推算多久会到 recycleAt，
// 到点前再量一次（3–60 秒）。量一次要从 1 GB 顶往下扫零：堆小时约 80 ms，所以低堆时不常量。
const ENGINE_HEAP_FAST_GROWTH_BYTES_PER_MS = 16 * 1048576 / 1000
// 保存失败等原因放弃这一次时，30 秒内不再挡键盘重试（免得每 3 秒挡一下）。
const ENGINE_CEILING_RETRY_MS = 30000
async function waitFor(cond, timeoutMs) {
  const until = Date.now() + timeoutMs
  while (!cond() && Date.now() < until) await new Promise((r) => setTimeout(r, 50))
  return cond()
}
// Slow exports (dev-board#2169): an export that blocks the office thread for 250 ms or more
// must not start while the user is typing or within 3.5 s of the last key (a key 0-3 s after
// a pause must land at once). While the user never pauses, the export is forced after 40 times its own length (10 s to
// 60 s, 4x export beyond that): a file that is only slow because the machine is busy is not left unsaved for a minute
// (dev-board#3178), and the typing stops for at most 1/40 of the time, as it did for a 1.5 s export every 60 s.
// Small documents (export < 250 ms) keep the 1.5 s idle gate and the 10 s ceiling.
const SLOW_EXPORT_MS = 250
const SLOW_EXPORT_IDLE_MS = 3500
const SLOW_EXPORT_FORCE_FACTOR = 40
function autoSaveGate(lastExportMs, cmdBusy) {
  const exportMs = Number(lastExportMs) || 0
  const slow = exportMs >= SLOW_EXPORT_MS
  const idleMs = slow ? Math.max(SLOW_EXPORT_IDLE_MS, autoSaveIdleMs(exportMs)) : autoSaveIdleMs(exportMs)
  const base = cmdBusy ? FORCE_SAVE_DIRTY_AGE_BUSY_MS
    : Math.max(FORCE_SAVE_DIRTY_AGE_MS, Math.min(FORCE_SAVE_DIRTY_AGE_BUSY_MS, SLOW_EXPORT_FORCE_FACTOR * exportMs))
  return { idleMs, forceAfterMs: Math.max(base, 4 * exportMs) }
}

// dev-board#2196: Writer drops mouse moves while an export runs, so a drag that overlaps an autosave
// export loses its selection (Format Painter then paints the paragraph only). Autosave never starts
// while a mouse button is down or within 300 ms of a press; a press with no release is ignored after 30 s.
const POINTER_SAVE_HOLD_MS = 300
const POINTER_STUCK_MS = 30000
// #2657 finding 7: a composition with no IME event (start, update) for this long is taken as ended: its compositionend
// was lost (the guest reloaded, the box lost focus mid-composition), and it must not block settle and save for good.
// A phrase committed later still reports a change and saves.
const IME_LOST_END_MS = 15000
// dev-board#2825 r3: a composition that ended this recently before a save never lets that save commit an Excel cell.
// Clicking the tab close (or anything outside the editor) blurs the box first: the composition ends with the pinyin not
// picked, the overlay forwards it as plain text, and that end reaches the host before the click. The host cannot tell
// such an end from a phrase the user picked, so any end this close to the save is taken as not picked: the save answers
// "cell still being edited, press Enter" and keeps the tab. A save a moment later commits as usual.
const IME_END_COMMIT_GUARD_MS = 1500
// Tab switch: how long typed keys wait for an editor that does not answer before they are reported as not written (dev-board#3089)
const HANDOFF_WAIT_MS = 5000
function pointerHoldsSave(downAt, upAt, now) {
  if (!downAt) return false
  if ((upAt || 0) < downAt) return now - downAt < POINTER_STUCK_MS
  return now - downAt < POINTER_SAVE_HOLD_MS
}

export default {
  name: 'LibreOfficeEditor',
  components: { OfficeNavigation, ReviewPanel, EditorToolbar, EvidenceStaleBar },
  // command-progress：批量命令（find_replace >50 命中 / apply_house_style）的
  // 「第 x/y 处」进度，{reqId, done, total}；reqId 可用 executeCommand('cancel', {reqId}) 喊停。
  // cursor-context：画布点击/光标移动时客体页回传的光标邻域（仅在 insightSubscribed
  //   为真时才产生——不订阅时客体页一条都不发，常态零开销）。
  emits: ['close', 'ready', 'engine-failed', 'open-url', 'menu-state', 'evidence-drop', 'locator-consumed', 'open-evidence-target', 'command-progress', 'cursor-context', 'open-history', 'restore-original'],
  // 写作辅助卡片遇到配置类检索失败时要指一条真路（dev-board#688 D3）。设置在工作台里是
  // 一个标签（dev-board#582），组件拿不到页面实例，只能靠宿主注入——与 MarketDetailPane 同口径。
  inject: { openSettingsTab: { default: null }, openLegalReferenceTab: { default: null },
    // dev-board#3186: the workbench lends a hidden engine for a second open-time check (null where it has none to spare)
    borrowHiddenEngine: { default: null }, returnHiddenEngine: { default: null } },
  props: {
    // Track D: the Office file to load into the editor ({ id, name, fileType,
    // wpsFileId }). When set, the editor fetches its bytes (authed) and loads the
    // REAL document once the office endpoint is ready.
    // （原 'experimental' ⌘⇧O 探针工具栏变体已移除：产品只有内联编辑器一种形态。）
    file: { type: Object, default: null },
    // EvidenceLink（底稿页 / 改字 stale 核对）要按项目查询；宿主工作台传入。
    projectId: { type: [Number, String], default: null },
    // 当前用户对该项目有没有写权限（只读成员 / 客户 = false）。adopt_legacy_links 会改文档并触发
    // 自动保存，只读成员不该跑；核对回写（/anchors/report）只需读权限，不受此影响。
    canWrite: { type: Boolean, default: true },
    // 「依据」窗格此刻是不是绑在这份文档上（dev-board#182）。这个开关会往客体页
    // 下发订阅——**不订阅时客体页一次 get_cursor_context 都不打**，常态零开销。
    // （原来还有一个 insightOpen 只管工具栏按钮的按下态；那个按钮早已不在工具栏上，
    //   dev-board#723 顺手把这条死链从工具栏、本组件与工作台三处一起摘掉。）
    insightSubscribed: { type: Boolean, default: false },
    // 这个实例此刻是不是用户正在看的那一个（保活池里后台标签为 false）。
    // 即时审校只给激活实例跑——后台标签既不发 worker 命令也不发 HTTP（dev-board#724）。
    active: { type: Boolean, default: true },
    // 分屏同时可见两个编辑器时，只有当前聚焦窗格才接管宿主级切标签自动聚焦与按键暂存（dev-board#3089）。
    paneFocused: { type: Boolean, default: true },
  },
  data() {
    return {
      hostId: 'libre-host-' + (++seq),
      ready: false,
      // 本次打开后真存过一笔（导出并确认落盘）。保存栏只在这之后才说「已保存」——打开、定位、只看
      // 不改的原件不能让人以为被写过（表格审阅 film round 2 #11）。响应式，与 _savedOnce 同时置位。
      savedThisSession: false,
      // #2657: the last save could not be shown to hold the latest input (the engine did not confirm it applied the
      // input, or a composition did not commit). Shown instead of "saved" until a save or a settled retry succeeds.
      latestUnsaved: false,
      // #2657 block 2: the last save could not be read back (the bytes could not be compared): never shown as saved.
      saveUnconfirmed: false,
      // #2657 second block, failure 2: the last settle found a Calc cell still being typed into (Calc reports no change
      // while a cell is typed into, so a clean sheet would look saved): "press Enter, then save again". Not a save
      // failure (nothing was exported); cleared by the engine's next change, a settled flush or a successful save.
      calcCellEditing: false,
      // Round-9 #7b: 记录本次打开后是否已有用户/AI 编辑（autosave 会清 dirty，不能仅靠 !dirty 抑制内联审校浮球）
      editedThisSession: false,
      chromeInitialized: false,
      chromeInitFailed: false,
      // EvidenceLink 拖放：armed = 项目内有文件正在被拖（uni file-drag-start/end），
      // over = 指针正悬在本画布的接收层上（描边高亮）。
      evidenceDropArmed: false,
      evidenceDropOver: false,
      // 当前文档内核类型（writer/calc/impress/unknown），worker load_document 返回值
      // 里带回；boot 出来的空白文档恒为 writer，装真文档前保持这个默认值不算错。
      // 审阅按钮/ReviewPanel 按它隐藏——Calc/Impress 都没有修订机制。
      docKind: 'writer',
      // 审阅面板（修订/批注）开关与刷新信号
      reviewOpen: false,
      reviewLocation: {},
      reviewRefreshKey: 0,
      // AI 审校（dev-board#723/#724/#749）：宿主这边只存一份 host publish 出来的快照，
      // 下传给审阅面板的「AI 审校」标签。null = 这份文档没有审校（非 Writer/没项目/没就绪）。
      inlineReviewState: null,
      // Round-8 P1 #4a：来自交办的新鲜 AI 草稿在未主动编辑前抑制右下角「审 N ▾」浮球
      assignmentDraftActive: false,
      // 引擎意外停止后已自动恢复：告诉用户恢复到了哪一刻、哪些改动没保存上（R-086）
      engineNotice: '',
      typingUnsure: false, // keys reached the page and the engine has not said what became of them
      engineDroppedText: '', // typed while the engine was being replaced, not written
      clickToType: false, // the caret could not be put back: the worker refuses typing until a click
      engineWaiting: false, // the engine was given something and has not answered for STALL_DOUBT_MS (tellEngineSilence)
      engineSilent: false, // told that it does not answer; stays until what was typed is in the file
      engineSilentLong: false, // for a minute by now: closing the file and opening it again is named too
      engineWordsMissing: false, // it answers again, and keys typed meanwhile changed nothing
      noticeWordsGone: false, // engineNotice is about words that are certainly not in the file
      noticeWordsLost: false, // that notice says words may be missing
      // 引擎停掉、文件还没重新打开（dev-board#3196）：{ at 盘上内容的时间, unsaved 有改动没存上, unsure 可能少了最后几个字 }
      engineLoss: null,
      // 原文件里有修订、打开后的文档里没有（dev-board#3136）：屏幕上的部分文字可能是已删除的内容
      revisionsNotShown: false,
      // dev-board#2775: what the open-time text check found ({ kinds, copyName }; null = nothing to say), and whether
      // the user closed the one notice for this load. waitingVerdict: a save is waiting for that check.
      openNotice: null,
      openNoticeClosed: false,
      waitingVerdict: false,
      // 硬上限换引擎期间（dev-board#2174）：键盘在宿主的输入框里，记下的字换好后放回文档
      memoryRenewing: false,
      renewTyped: '',
      // 有据续写（dev-board#748）：面板长在客体页里，宿主只持有它上报的两个位——
      // 这份文档有没有这项能力（非 Writer / 只读 / 未就绪时为假）、面板此刻开着没有。
      // 不在本地乐观翻：客体里的「关闭」与 Esc 也走同一条回报，两边才不会漂。
      semanticWritingAvailable: false,
      semanticWritingOpen: false,
      writingAssistanceState: null,
      writingAssistanceAvailable: false,
      writingAssistanceOpen: false,
      // 当前登录用户名。审阅面板的「我」这一桶按它归类作者（dev-board#377），
      // 与下面 load_document 传给引擎的 authorName 同源（currentAuthorName），
      // 两处必须是同一个字符串——否则用户自己的修订会被归成「其他人」。
      selfAuthor: currentAuthorName(),
      // D8：修订署名还是免登占位名（「Local user」）时，在正文上方请用户填一次
      authorPromptNeeded: false,
      authorPromptInput: '',
      authorPromptError: '',
      // 自建工具栏的激活态刷新信号。由「选区/光标动了」和「文档改了」驱动——
      // 没有轮询：编辑器页把 worker 的选区监听与 IME 覆盖层的光标移动合流成
      // 一个 selection 事件送过来，覆盖了用户能让光标动起来的所有途径。
      uiRefreshKey: 0,
      navigationCurrentItem: null,
      presenting: false,
      navigationStructureKey: 0,
      inputError: '', // 修改未生效的原因；空 = 不显示
      // dev-board#2775: the file changed on disk, the refused save went to this copy; '' = hidden
      diskConflictCopyName: '',
      textLossCopyName: '', // dev-board#2775: this session's saves go to this copy (text check)
      textLossDifferences: [], // where the copy differs from the file (the server lists at most 3)
      textLossPreviousName: '', // the earlier copy, left alone because it was changed or is open elsewhere
      // dev-board#2775: this copy holds everything now in the editor; '' = it does not. The document stays dirty (its
      // own file was not written), so closing, switching and quitting still ask.
      savedCopyName: '',
      diskConflictNotKept: false, // refused and no copy could be made: the edits are only in the editor
      inputErrorTitle: '',
      navigationContentKey: 0,
      // 状态用 key 存（editor.status.* 命名空间），显示时经 $t 取文案；
      // isError/displayStatus 与「安静保存」的自比较全部按 key 判断，
      // zh 渲染结果与判定行为都与迁移前逐字节一致。
      officeLossWaiting: false,
      officeRecoveryError: '',
      inputRecoverySession: '',
      officeLossFindings: [],
      officeDraftRetained: true,
      statusKey: 'booting',
      log: '',
      webviewEl: null,
      executor: null,
      saving: false,
      backendHealthState: null,
      backendHealthRecoverySeq: 0,
      backendFailedUpload: null,
      versionSaveBusy: false,
      // >0：保存失败且已排上自动重试（秒数只用于状态文案）；0：只能手动重试。
      saveRetryDelaySec: 0,
      localSaveReason: null,
      invalidDocxCopied: false, // the refused save left a copy that opens
      invalidDocxReason: '', // why, when the save check gave a reason (WORD_MAY_NOT_OPEN)
      invalidDocxLink: null, // which link stops the save, when undoing would not help
      // Autosave: set by the worker's modify signal, cleared when a save starts;
      // read by the host (closeFile / evict) to know if a flush is needed.
      dirty: false,
      // 数据安全闸：load_document 失败（或非空文件下载到 0 字节）后置位。此时
      // worker 里还是空白 boot 文档，任何保存都会用空文档覆盖后端真文件——
      // autosave/flushSave 一律拒绝。不能复用 isError（'保存失败' 也含'失败'，
      // 会误杀保存重试）。
      docLoadFailed: false,
      // 浏览器没有 WebGL（dev-board#2491）：客体页没启动引擎、报了 EDITOR_NO_WEBGL。终态：
      // 只读预览 + 一行说明，docLoadFailed 保存闸同时落下。noWebGLPreviewDone = 预览已试过
      // （成功与否），之后还没有预览才显示说明卡片，免得在字节下载期间闪一下卡片再换成预览。
      noWebGL: false,
      noWebGLPreviewDone: false,
      // 加载进度面板状态：bootPct 按里程碑推进（其间缓慢滴答，避免看起来卡死），
      // bootCap 是当前阶段允许滴到的上限；dl* 是文档字节下载进度。
      bootPct: 3,
      bootCap: 12,
      bootStageKey: 'engineStarting',
      dlLoaded: 0,
      dlTotal: 0,
      // 加载中：先完成首屏原生外壳隐藏与初始页宽适配，再揭开遮罩
      initialToolbarState: null,
      // 只读预览接力：字节预取完成后 docx-preview 渲染成功置 previewReady，
      // overlay 从进度卡片切换为可滚动阅读的文档 + 顶部细进度条。
      previewReady: false,
      previewFailed: false,
      // 同一 bootStageKey 停留超过约 30s（下载挂起等场景）时置位，露出重试按钮。
      stuck: false,
      // 「文档无法打开」终态的诊断码（DOC_REJECTED / EDITOR_LOAD_TIMEOUT，见 editorLoadFailure.js）
      openFailCode: '',
      // 引擎拒收的是一份结构完整的老 Office 文件（.doc/.xls/.ppt）：说「格式过旧」而不是「损坏」
      openFailLegacy: false,
      // 打开密码框（O14）：输入值只在提交前存在；state '' | checking | wrong | error | unsupported
      passwordInput: '',
      passwordState: '',
      passwordAttempts: 0,
      // 带密码的旧格式已打开（只读）：另存副本的目标扩展名 docx/xlsx/pptx，否则 ''
      embeddedReadOnly: false,
      legacyProtected: '',
      binRestoreBusy: false,
      // Office 97 之前的格式（Word 2/6/95、Excel 5/95，台账 B10）：只读打开，修改另存为副本，原件不写
      legacyImport: false,
      legacyCopyBusy: false,
      // 客体页 boot 失败时的原因串（lo-relay 'boot-failed'），显示在加载面板上。
      bootFailReason: '',
      bootFailResource: false, // an engine file did not arrive; only then the network may be to blame
      // 改字 stale 提示条当前展示的条目 [{linkKey, text, link}]（合并规则见 StaleQueue）
      staleItems: [],
      // 逐段溯源（dev-board#632）。provUnits 是后端按历史算好的「每个单元最后是哪一版
      // 改的」，provRows 是它对到画布此刻段序之后的结果（对齐在 utils/provenanceAlign.js）。
      // 这两样只喂侧栏「溯源」标签，不参与文件保存状态。
      // 没开版本记录 / 老服务端 / 拉失败时 provLoaded 恒为 false，侧栏标签整个不出现——
      // 溯源是锦上添花，不该在编辑器里弹错。
      provLoaded: false,
      provLoading: false,
      provUnits: [],
      provTruncated: false,
      provRows: [],
    }
  },
  computed: {
    // One notice after the engine was replaced: what came back, what was typed meanwhile, whether a click is needed.
    engineNoticeText() {
      // What was not written comes first: a narrow window cuts the end off
      const first = this.engineDroppedText ? this.$t('editor.notApplied.inputNotTaken', { text: this.engineDroppedText.trim() || '␣' })
        : this.clickToType ? this.$t('editor.engineClickToType') : ''
      return [first, this.engineNotice].filter(Boolean).reduce((all, part) => all + (!all || /[。！？]$/.test(all) ? '' : ' ') + part, '')
    },
    formatReadOnly() {
      return this.embeddedReadOnly || (!!this.file && !isOfficeSaveSupported(this.file.name || this.file.fileName, this.file.fileType))
    },
    formatReadOnlyText() {
      if (this.embeddedReadOnly) return this.$t('editor.formatReadOnly.embedded')
      const name = this.file?.name || this.file?.fileName || ''
      return this.$t(/\.(docm|dotm|xlsm|xltm|pptm|potm|ppsm)$/i.test(name)
        ? 'editor.formatReadOnly.macros' : 'editor.formatReadOnly.other')
    },
    /** 待审修订接受用：文档就绪且可写时才给执行器，经同一条 executeCommand（EDITOR_ACTIONS 闸）落修订。 */
    pendingRevisionExecutor() {
      return this.ready && this.canWrite && !this.formatReadOnly && this.executor ? (a, p) => this.executor.executeCommand(a, p) : null
    },
    localContentSaveText() {
      if (!this.statusKey.endsWith('Failed')) return ''
      if (this.localSaveReason === 'DOCX_INVALID_XML') {
        const reason = this.invalidDocxLink ? this.$t('editor.invalidDocxLink', this.invalidDocxLink) : this.$t('editor.invalidDocxSave')
        if (this.invalidDocxCopied) {
          return this.$t('editor.invalidDocxCopied', { reason, action: this.$t('editor.officeRecovery.saveCopy') })
            + (WORD_MAY_NOT_OPEN.includes(this.invalidDocxReason) ? ' ' + this.$t('editor.openLoss.copyMayNotOpen') : '')
        }
        return this.$t('editor.invalidDocxNoCopy', { reason })
      }
      if (this.localSaveReason === 'TEXT_LOSS_NOT_KEPT') return this.$t('editor.textLoss.notKept')
      if (this.localSaveReason === 'OPERATION_CANCELLED') return this.$t('editor.status.contentSaveReloadRequired')
      if (this.localSaveReason === 'CONTENT_CONFLICT') return this.$t('editor.status.contentSaveConflict')
      if (this.localSaveReason === 'VERSION_BUSY') return this.$t('editor.status.localVersionSaveBusy')
      return ''
    },
    isError() {
      return this.statusKey.endsWith('Failed')
    },
    // e2e 契约：tests/desktop-e2e/run.mjs 从组件实例读 ed.statusText 并按中文
    // 状态串（就绪/加载文档中/失败）判定——statusKey 化后保留这个只读
    // 别名，zh 语言下取值与迁移前逐字节一致。改名/删除前先改该套件。
    statusText() {
      if (this.localContentSaveText) return this.localContentSaveText
      if (this.statusKey === 'saveFailed' && this.versionSaveBusy) return this.$t('editor.status.versionSaveBusy')
      return this.$t('editor.status.' + this.statusKey)
    },
    // Calc/Impress 都没有修订（redline）机制——审阅面板对它们没有数据可展示。
    showsReview() {
      return this.docKind !== 'calc' && this.docKind !== 'impress'
    },
    // 审阅概览此刻是否渲染。v-if 与 .libre-body 的让位 class 共用这一个判据，
    // 两处不许各写一份——面板不在时浮层白白让出 320px，面板在时又压住浮层。
    reviewOverviewShown() {
      return this.reviewOpen && this.ready && this.showsReview
    },
    // 英文界面下审阅面板是 432px 而不是 320px（dev-board#874，见 ReviewPanel 的 .rp-en）。
    reviewPanelEn() { return isEnglish() },
    // 「AI 审校」此刻开着没有（dev-board#749：开关在正文浮球与审阅面板上，
    // 工具栏不再有按钮）。host 还没建起来时按默认（开启但安静）显示。
    aiReviewEnabled() {
      return !this.inlineReviewState || this.inlineReviewState.ai !== false
    },
    // 不用浮动胶囊提示保存，固定细栏在防抖等待期间也明确显示未落盘状态。
    officeLossDescription() {
      return this.officeSaveQuestion(this.officeLossFindings)
    },
    engineSilentText() {
      if (this.engineWordsMissing) return this.$t('editor.engineWordsCheck')
      const told = this.$t('editor.engineSilent')
      return this.engineSilentLong ? told + (/[。！？]$/.test(told) ? '' : ' ') + this.$t('editor.engineSilentClose') : told
    },
    saveStateText() {
      if (this.officeRecoveryError) return this.$t('editor.officeRecovery.' + this.officeRecoveryError)
      if (this.engineSilent && this.engineWaiting) return this.$t('editor.status.notResponding')
      if (this.officeLossWaiting) return this.$t(this.officeDraftRetained ? 'editor.officeRecovery.waiting' : 'editor.officeRecovery.waitingUnretained')
      if (this.formatReadOnly && this.ready && this.file && !this.loadingOverlayVisible && !this.docLoadFailed) return this.formatReadOnlyText
      if (!this.ready || !this.file || this.loadingOverlayVisible || this.docLoadFailed) return ''
      if (!this.saving && this.localSaveReason === 'TEXT_LOSS_NOT_KEPT' && this.localContentSaveText && this.saveRetryDelaySec > 0) {
        return this.localContentSaveText + ' ' + this.$t('editor.status.saveRetryScheduled', { seconds: this.saveRetryDelaySec })
      }
      if (!this.saving && (this.localSaveReason === 'DOCX_INVALID_XML' || this.localSaveReason === 'TEXT_LOSS_NOT_KEPT')) return this.localContentSaveText
      if (this.legacyProtected) return this.$t(this.dirty ? 'editor.legacyProtected.edited' : (this.legacyImport ? 'editor.legacyProtected.readOnlyOldFormat' : 'editor.legacyProtected.readOnly'), { ext: this.legacyProtected })
      if (this.waitingVerdict) return this.$t('editor.status.checkingFile')
      if (this.saving) return this.$t('editor.status.saving')
      if (this.localContentSaveText) return this.localContentSaveText
      if (this.statusKey === 'saveFailed' && this.saveRetryDelaySec > 0) return this.$t('editor.status.saveRetryScheduled', { seconds: this.saveRetryDelaySec })
      // 版本操作忙、服务已恢复这两句说的是「为什么没存、该做什么」，要排在
      // 「刚改的内容还没有保存」之前，否则被它盖住（dev-board#2657 复核发现 5）
      if (this.statusKey === 'saveFailed' && this.versionSaveBusy) return this.$t('editor.status.versionSaveBusy')
      if (this.statusKey === 'saveFailed' && this.backendSaveRetryReady()) return this.$t('workbench.backendHealth.saveRetryReady')
      if (this.calcCellEditing && (this.statusKey === 'ready' || this.statusKey === 'saveFailed')) return this.$t('editor.status.calcCellEditing')
      if (this.statusKey === 'saveFailed' && this.latestUnsaved) return this.$t('editor.status.latestUnsaved')
      if (this.statusKey === 'saveFailed' && this.saveUnconfirmed) return this.$t('editor.status.saveUnconfirmed')
      if (this.statusKey === 'saveFailed' || this.statusKey === 'movedSaveFailed' || this.statusKey === 'binnedSaveFailed') return this.$t('editor.status.' + this.statusKey)
      if (this.statusKey !== 'ready') return ''
      if (this.dirty && this.savedCopyName && !this.engineWaiting && !this.engineSilent) return this.$t('editor.status.savedToCopy', { name: this.savedCopyName })
      if (this.dirty) return this.$t('editor.status.pendingSave')
      // Not "saved" while the engine has something in hand, or while words typed meanwhile may not be in the file (dev-board#3178)
      if (this.engineWordsMissing || (this.engineNotice && this.noticeWordsGone) || this.engineLoss?.unsaved || this.engineLoss?.wordsGone) return this.$t('editor.status.wordsNotSaved')
      if (this.engineWaiting || this.engineSilent || this.engineLoss) return this.$t('editor.status.processing')
      // beside the notice that words may be missing, "saved" would read as those words (dev-board#3196)
      if (((this.engineNotice && this.noticeWordsLost) || this.engineDroppedText) && !this.inputError) return this.$t('editor.status.noPendingChanges')
      // 提示「修改未生效」时，这里说的是之前的内容，不能让人读成刚才那处改动已保存（V01）
      if (this.inputError || this.typingUnsure) return this.$t('editor.notApplied.earlierSaved')
      return this.$t('editor.status.' + (this.savedThisSession ? 'saved' : 'noPendingChanges'))
    },
    // 未编辑过的新开文档保持安静，隐藏冗余的「无待保存更改」条；一旦发生编辑/保存/异常或受保护只读则立刻显示
    // 引擎没有回应、或重开后少了字，也算有话要说（dev-board#3178）
    saveBarQuiet() {
      return this.ready && !!this.file && !this.loadingOverlayVisible && !this.docLoadFailed
        && !this.formatReadOnly && !this.legacyProtected && !this.saving && !this.localContentSaveText
        && this.statusKey === 'ready' && !this.dirty && !this.savedThisSession
        && !this.calcCellEditing && !this.engineWaiting && !this.engineSilent && !this.engineLoss && !this.noticeWordsLost
    },
    // dev-board#2775 B10: the lines of the one open notice, each only when it applies. #3136 alone (the text check found
    // nothing to lose, or could not check) keeps its own sentence.
    openNoticeLines() {
      if (this.openNoticeClosed || !this.ready || this.loadingOverlayVisible || this.docLoadFailed) return []
      const kinds = (this.openNotice?.kinds || []).filter(k => OPEN_LOSS_KINDS.includes(k))
      // dev-board#3186: a Word file the check could not judge says so (with any #3136 line); a save writes the file
      // and keeps it as opened, which "恢复原件" brings back
      if (!kinds.length && this.openNotice?.unverified) {
        return [this.$t('editor.openLoss.unverified'), this.$t('editor.openLoss.unverifiedKept'),
          ...(this.revisionsNotShown ? [this.$t('editor.revisionsNotShown')] : [])]
      }
      if (!kinds.length && !this.openNotice) return this.revisionsNotShown ? [this.$t('editor.revisionsNotShown')] : []
      // a loss with no name here (sections, dev-board#2775) is told all the same
      const lines = [kinds.length ? this.$t('editor.openLoss.kinds', { kinds: this.openLossNames(kinds) }) : this.$t('editor.openLoss.unverified')]
      if (this.revisionsNotShown || kinds.includes('revision')) lines.push(this.$t('editor.openLoss.deletedMayShow'))
      // the answer came after a save had already written the file: say so and where the file as opened is
      lines.push(this.$t(this.openNotice.savedBefore ? 'editor.openLoss.savedBeforeCheck' : 'editor.openLoss.originalKept'))
      if (this.openNoticeHoldsCopy) {
        // first: the single line of the notice row shows one sentence, and where the edits went is the newest
        lines.unshift(this.$t('editor.openLoss.copy', { name: this.textLossCopyName }),
          ...(this.textLossPreviousName ? [this.$t('editor.textLoss.previousLeft', { previous: this.textLossPreviousName })] : []))
        const warning = this.copyMayNotOpenText()
        if (warning) lines.push(warning)
      }
      return lines
    },
    // the save-to-copy message goes into the open notice while that one is showing (never two notices for one file)
    openNoticeHoldsCopy() {
      return !!this.textLossCopyName && !this.openNoticeClosed && !!this.openNotice && !this.openNotice.unverified
    },
    displayStatus() {
      if (this.saveStateText) return ''
      if (this.localContentSaveText) return this.localContentSaveText
      if (this.statusKey === 'saveFailed' && this.versionSaveBusy) return this.$t('editor.status.versionSaveBusy')
      return this.statusKey === 'ready' ? '' : this.$t('editor.status.' + this.statusKey)
    },
    bootStageText() {
      return this.$t('editor.boot.' + this.bootStageKey)
    },
    // 侧栏「溯源」标签的数据。null = 这份文件没有溯源可看，标签整个不出现。
    provenanceForPanel() {
      if (!this.provLoaded) return null
      return {
        rows: this.provRows,
        summary: provenanceSummary((k, p) => this.$t(k, p), this.provRows),
        truncated: this.provTruncated,
        loading: this.provLoading,
      }
    },
    openFailed() {
      return this.statusKey === STATUS_OPEN_FAILED
    },
    // 只读预览在上、加载卡片藏着时，卡住（同一阶段 30s 无进展）或判定打不开都要在预览条上给出路
    stripReloadVisible() {
      if (!this.previewReady || this.noWebGL || this.chromeInitFailed) return false
      return this.openFailed ? this.openFailCode !== 'DOC_ENCRYPTED' : this.stuck
    },
    // 重新打开失败时说清楚：磁盘上是几点的内容、之后打的字可能没存进去、文件能关掉再打开（dev-board#3196）
    engineLossText() {
      const loss = this.engineLoss
      if (!loss || !(loss.slow || this.stuck || this.openFailed || this.readFailed)) return ''
      return this.lossSentences(loss, this.$t('editor.engineReopenClose'))
    },
    // What tells the user that words may be missing, while it is on screen in the tab in front (dev-board#3178)
    lossOnScreen() {
      if (this.active === false || !this.file) return ''
      if (this.loadingOverlayVisible) return this.engineLossText
      return this.noticeWordsLost ? this.engineNotice : ''
    },
    bootFailText() {
      return this.bootFailResource ? this.$t('editor.bootFailedHint', { reason: this.bootFailReason }) : this.$t('editor.status.bootFailed')
    },
    // 读取失败（D2）：盖住空白原型画布，说清原因并给重试；本机服务恢复后自动重读。
    readFailed() {
      return isReadFailure(this.docLoadFailed, this.statusKey)
    },
    readRetryable() {
      return shouldRetryReadOnRecovery(this.docLoadFailed, this.statusKey)
    },
    authorPromptVisible() {
      return this.authorPromptNeeded && this.ready && !!this.file && this.docKind === 'writer' && this.canWrite && !this.loadingOverlayVisible
    },
    // 设了打开密码且加密方式受支持（O14）：加载面板显示密码框，不显示「无法打开」
    passwordPromptVisible() {
      return this.openFailCode === DIAG_DOC_ENCRYPTED && this.passwordState !== 'unsupported'
    },
    // 「打不开时的只读预览」按钮只对 Word 生效（docx-preview）；PPT 冷启动只显示缓存的引擎渲染页
    // （见 tryDocxPreview / slidePreviewCache，没有缓存就不显示），表格冷启动只显示第一屏
    // （xlsxQuickPreview），打不开时只给下载出口——前 60 行不能冒充整份文件。
    canReadOnlyPreview() {
      const t = String((this.file && this.file.fileType) || '').toLowerCase()
      return t === 'docx' || t === 'doc'
    },
    noWebGLCardVisible() {
      return this.noWebGL && !this.previewReady && (this.noWebGLPreviewDone || !this.file)
    },
    loadingOverlayVisible() {
      if (this.noWebGL) return true
      // Model readiness precedes native menu hiding. Keep the guest covered
      // until its own layout receipt confirms the initial chrome is hidden.
      if (this.ready && !this.chromeInitialized && !this.docLoadFailed) return true
      // 「文档无法打开」是终态，但原因与出路（只读预览 / 下载 / 重试）只有这块地方能放；
      // 画布上是 boot 出来的空白原型，露出来只会让人以为文档是空的。
      if (this.statusKey === STATUS_OPEN_FAILED) return true
      if (this.readFailed) return true
      // 「仅桌面版可用」是终态（h5 预览等场景），不是加载中——不展示进度面板。
      // boot 失败是唯一保留面板的失败态：原因与重试按钮都只有这块地方能放。
      if (this.statusKey === 'bootFailed' || (this.statusKey === 'initFailed' && this.engineLoss)) return !this.ready
      return !this.ready && !this.isError && this.statusKey !== 'desktopOnly'
    },
    loadingTitle() {
      return (this.file && this.file.name) ? this.file.name : this.$t('editor.preparingEditor')
    },
    dlText() {
      if (!this.dlLoaded) return ''
      const fmt = (n) => n > 1024 * 1024 ? (n / 1024 / 1024).toFixed(1) + ' MB' : Math.max(1, Math.round(n / 1024)) + ' KB'
      return this.dlTotal > 0
        ? this.$t('editor.dlProgress', { loaded: fmt(this.dlLoaded), total: fmt(this.dlTotal) })
        : this.$t('editor.dlLoadedOnly', { size: fmt(this.dlLoaded) })
    },
  },
  watch: {
    lossOnScreen(text) { if (text) this.lossTold() },
    // 预热备胎过继（librePool.js）：宿主把 file 从 null 换成真实文档。引擎
    // 可能已空白就绪（_endpointUp），也可能仍在 boot——后者只预取字节，
    // onEndpointReady 会照常装载。file→file 换文档不支持（池按实例=文档）。
    loadingOverlayVisible(visible, prev) {
      this.syncFrameInert?.()
      const activeForInput = typeof this.isEditorInputActive === 'function' ? this.isEditorInputActive() : (this.active !== false && this.file !== null)
      const openFailed = typeof this.isEditorOpenFailed === 'function' ? this.isEditorOpenFailed() : (this.docLoadFailed || this.noWebGL || this.statusKey === STATUS_OPEN_FAILED)
      if (prev && !visible && activeForInput && this.ready && !openFailed) {
        this.$nextTick(() => this.completeActivationHandoff(this._activeEpoch))
      } else if (visible && openFailed) {
        this.onEditorOpenFailure?.()
      } else if (!prev && visible && activeForInput && this.paneFocused !== false) {
        this.abandonHandoffForReload?.()
        // Same-tab reload / checkpoint restore / engine renew re-covers the canvas and blurs the iframe;
        // reset handoff completion & re-arm buffering so keys during reload are preserved and focus returns on reveal.
        this.stopFocusRetry?.()
        this._handoffCompletedEpoch = 0
        this._focusRetryCount = 0
        this._focusRetryExhaustedEpoch = 0
        const activeEl = typeof document !== 'undefined' ? document.activeElement : null
        if (typeof this.isInteractiveFocusOutsideEditor !== 'function' || !this.isInteractiveFocusOutsideEditor(activeEl, { respectSiblingFrame: true })) {
          this._inputHandoff?.arm?.()
        }
      }
    },
    docLoadFailed(v) {
      if (v) this.onEditorOpenFailure?.()
    },
    noWebGL(v) {
      if (v) this.onEditorOpenFailure?.()
    },
    statusKey() {
      if (typeof this.isEditorOpenFailed === 'function' && this.isEditorOpenFailed()) {
        this.onEditorOpenFailure?.()
      }
    },
    file(newFile, oldFile) {
      if (newFile?.id !== oldFile?.id) {
        this.invalidateBackendSaveHint()
        this.assignmentDraftActive = false
        this.editedThisSession = false
        this.revisionsNotShown = false
        this.openNotice = null
        this.openNoticeClosed = false
        this.dropBaselineVerdict()
        this.forgetTextLossCopy()
        this._inlineReviewHost?.setBallSuppressed?.(this.shouldSuppressInlineReviewBall())
      }
      if (!newFile || oldFile) return
      this._adoptedSpare = true
      if (typeof this.isEditorInputActive === 'function' && this.isEditorInputActive() && !this._activeEpoch) {
        this.onActiveStateChanged?.(true)
      }
      this._perfOpenAt = Date.now()
      this.prefetchBytes()
      // 备胎当初就因为没有 WebGL 没起来：过继来的文档同样只给只读预览（dev-board#2491）
      if (this.noWebGL) { this.showNoWebGLPreview(); return }
      if (!this._endpointUp) return
      this.ready = false
      this.docLoadFailed = false
      this.statusKey = 'loadingDoc'
      this.bootPct = 75
      this.bootCap = 95
      this.bootStageKey = 'openingDoc'
      this._stageChangedAt = Date.now()
      this.stuck = false
      this.startBootTrickle()
      this.adoptAndLoad()
    },
    // 菜单栏读勾选/置灰的三个信号。合并在这个 watch 里而不是另起一块——
    // 选项对象里两个同名 key，后写的会把先写的整个覆盖掉。
    reviewOpen(v) {
      this.$emit('menu-state')
      if (v && this._provRowsPending && this.provLoaded) {
        this._provRowsPending = false
        this.alignProvenanceRows(this._provSeq)
      }
    },
    ready(v) { this.$emit('menu-state'); if (v) { this.consumeLocator(); this.pushInsightSub(); this.pushTheme(); this.pushCoverRight(); this.loadProvenance() } },
    reviewOverviewShown() { this.pushCoverRight() },
    reviewPanelEn() { this.pushCoverRight() },
    // 「依据」窗格开合 → 客体页的光标上报订阅（dev-board#182）
    insightSubscribed() { this.pushInsightSub() },
    // 退到后台的实例停掉即时审校；切回来若正文已变就补一轮（dev-board#724）。
    // 同时立即同步键盘激活态、inert/blur 与切标签按键暂存交接（dev-board#3089）。
    active(v) {
      this._inlineReviewHost?.setActive(!!v)
      this._writingHost?.setActive(!!v)
      this.onActiveStateChanged(!!v)
    },
    paneFocused(v) {
      if (this.isEditorInputActive()) this.onActiveStateChanged(true, { paneFocusedChanged: true, focused: !!v })
    },
    docKind() { this.$emit('menu-state'); this.initWritingAssistance() },
    canWrite() { this.syncNativeWritePermission(); this.initWritingAssistance() },
    // 宿主 openFile(file, {locator}) 把定位符挂在 tab 对象上；已打开的标签再次被
    // 链接点中时是原地换对象，靠这个路径 watch 触发。
    'file.pendingLocator'(loc) { if (loc) this.consumeLocator() },
    // 外部改名被对账认领后（BUG-14），工作台按 id 把新名同步进这个 file 对象——
    // 这时后端那一行已改指到新路径，卡在「已被移动或改名」的那笔改动自动重试即可落到新文件。
    'file.name'(n, o) {
      if (n && o && n !== o && this.statusKey === 'movedSaveFailed' && !this.saving) this.retrySave({ allowQuestion: false })
    },
  },
  async mounted() {
    // 性能埋点（0.81「秒开秒存」）：从挂载 / 备胎过继起算到 ready，一行 [perf] 日志，
    // 真机基准脚本按这一行取数；不上报、不进遥测。
    this._perfOpenAt = Date.now()
    // 改了昵称或「修订与批注署名」：已打开的文档立刻换署名（只影响之后新增的修订与批注）。
    this._onIdentityUpdated = () => { authorNames().refresh(); currentUserIdCache = null; this.resolveRedlineAuthor() }
    uni.$on('awd:identity-updated', this._onIdentityUpdated)
    this._engineWatchTimer = setInterval(() => this.watchEngine(), WATCH_TICK_MS)
    this._editorKeyUnsubscribe = host.zetaoffice?.onEditorKey?.(id => this.onEditorKey(id))
    this.watchBackendHealth()
    this._onEvidenceDragStart = () => {
      this.evidenceDropArmed = true
      this._draggedFileSnapshot = (typeof document !== 'undefined' && document.__checkbaDraggedFile)
        ? { ...document.__checkbaDraggedFile }
        : null
    }
    // _dragEndedAt：客体代收的 drop 经 IPC 转发到达时，dragend 往往已经先一步把
    // armed 翻回 false（drop 与 dragend 之间只差几百毫秒，IPC 又要过一跳）。
    // 记下拖拽结束时刻，给转发的 drop 留一个宽限窗（见 onGuestEvidenceDrop）。
    this._onEvidenceDragEnd = () => { this.evidenceDropArmed = false; this.evidenceDropOver = false; this._dragEndedAt = Date.now() }
    uni.$on('file-drag-start', this._onEvidenceDragStart)
    uni.$on('file-drag-end', this._onEvidenceDragEnd)
    // 页面隐藏 / 关闭时尽力 flush 一次（导出需要存活的 webview，不保证完成）。
    // 只对正常可存的实例补存：手动重试态（_savePaused）、未就绪、装载失败、重载中都不碰，
    // 否则每次切走窗口都把已知失败的上传再撞一遍（池里每个脏实例同时撞）。
    this._onPageHide = () => {
      if (this.dirty && !this._saveDiscarded && !this._savePaused && this.ready && !this.docLoadFailed && !this._reloading) this.flushSave().catch(() => {})
    }
    this._onVisibilityChange = () => { if (typeof document !== 'undefined' && document.visibilityState === 'hidden') this._onPageHide() }
    if (keyCountsOn() && host.editorKeys) this._keyCounts = createEditorKeyCounts({
      write: (data) => host.editorKeys.log(data),
      ask: async () => (await this.executor?.executeCommand('get_doc_kind', { keys: true }, { background: true, timeoutMs: 5000 }))?.keys,
    })
    this._onHostPageKeyDown = (event) => this.handleHostPageKeyDown(event)
    this._onHostPagePointerDown = (event) => this.handleHostPagePointerDown(event)
    this._documentGeneration = null
    this._activeEpoch = 0
    this._inputHandoff = createTabInputHandoff({
      onDropped: (info) => this.notifyDroppedHandoffInput(info),
    })
    if (this.isEditorInputActive() && this.paneFocused !== false) {
      const epoch = nextInputSwitchEpoch()
      this._activeEpoch = epoch
      const external = this.isInteractiveFocusOutsideEditor(typeof document !== 'undefined' ? document.activeElement : null)
      this._inputHandoff.activate({ fileId: this.file.id, epoch, armed: !external })
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('pagehide', this._onPageHide)
      window.addEventListener('keydown', this._onHostPageKeyDown, true)
      window.addEventListener('pointerdown', this._onHostPagePointerDown, true)
      this._hostPressWatch = createHostPressWatch(window, el => !!el && el === this.webviewEl, el => this.ownNotice(el))
      this._onDocumentPage = {
        frame: () => this.webviewEl,
        protect: () => {
          const executor = this.executor, epoch = this._activeEpoch
          const generation = this.inputDocumentGeneration()
          if (!executor || !generation || !this.canWrite || this.formatReadOnly) return null
          const current = () => epoch === this._activeEpoch && executor === this.executor && generation === this.inputDocumentGeneration() && this.isEditorInputActive()
          return {
            generation, current,
            attached: () => executor === this.executor,
            generationNow: () => executor === this.executor ? this.inputDocumentGeneration() : null,
            failed: () => { if (current()) this.notifyClickLost() },
            restore: released => {
              if (!current()) return
              const owner = this._returnToDocument = { generation, released }
              released.then(ok => {
                if (this._returnToDocument !== owner) return
                if (ok) owner.released = null
                if (ok && current() && document.activeElement === document.body) this.focusEditorIfSafe()
              })
            },
            send: request => executor.executeCommand('editor_mask', request, { timeoutMs: 1500 }),
          }
        },
        root: () => this.$el,
        usable: () => this.isEditorInputActive() && this.ready && !this.loadingOverlayVisible && !this.isEditorOpenFailed() && !this.presenting && !this._nativeSurface && !!this.webviewEl && !this.webviewEl.inert,
        focus: () => this.focusEditor(),
      }
      this._leaveDocumentPage = addDocument(this._onDocumentPage)
    }
    if (typeof document !== 'undefined') document.addEventListener('visibilitychange', this._onVisibilityChange)
    this._onThemeChanged = () => this.pushTheme()
    uni.$on(APP_THEME_EVENT, this._onThemeChanged)
    // AI 写完一笔的无损通知（dev-board#460）：引擎的 modified 边沿是有损的
    // （500ms 前沿节流、无尾随），一批写入的最后一次常被丢弃，面板就端着写入
    // 之前的清单。宿主在命令返回时补这一发，面板不必再依赖那条边沿。
    this._onDocMutated = (p) => this.onDocMutatedEvent(p)
    uni.$on(DOC_MUTATED_EVENT, this._onDocMutated)
    uni.$on(DOC_EDIT_FAILED_EVENT, this.onDocEditFailed)
    this._onFilesChanged = (p) => {
      if (p && p.projectId != null && String(p.projectId) !== String(this.projectId)) return
      if (typeof isDesktopHost === 'function' && isDesktopHost()) this.checkDiskChanged()
    }
    uni.$on('awd:files-changed', this._onFilesChanged)
    // 修订署名：本地缓存里没有展示名时问一次后端，拿到就补给引擎——空名字会让
    // 引擎按自己的兜底把用户本人的修订全署成「未知作者」。不 await：解析慢了也
    // 不该拖住 boot，loadDocument 到点会用那一刻已知的名字。
    this.resolveRedlineAuthor()
    try {
      const api = host.zetaoffice
      if (!api || typeof api.getEditor !== 'function') {
        this.statusKey = 'unsupported'
        return
      }
      // Prefetch the document bytes IN PARALLEL with the LOWA boot — the fetch
      // (backend download) and the engine boot are independent, so serializing
      // them (the old flow: boot → endpoint ready → fetch → load) just added the
      // whole download to the perceived open time.
      if (this.file) this.prefetchBytes()
      this.startBootTrickle()
      // { kind:'webview', url, preload, partition } | { kind:'iframe', url }
      const info = await api.getEditor({ name: this.file?.name || this.file?.fileName, size: this.file?.fileSize, readOnly: !this.canWrite, empty: !this.file?.fileSize })
      await this.mountEditor(info)
    } catch (e) {
      this.statusKey = 'initFailed'
      this.appendLog('init failed: ' + (e && e.message ? e.message : e))
    }
  },
  beforeUnmount() {
    if (this._onFullscreenChange) document.removeEventListener('fullscreenchange', this._onFullscreenChange)
    if (this.presenting && typeof document !== 'undefined' && document.fullscreenElement === this.$el) Promise.resolve(document.exitFullscreen()).catch(() => {})
    clearTimeout(this._slidePreviewTimer)
    this.revokeSlidePreviewUrls()
    if (this._onIdentityUpdated) uni.$off('awd:identity-updated', this._onIdentityUpdated)
    this._nativeSurface?.dispose()?.catch(error => this.appendLog('native close failed: ' + error.message))
    this._nativeSurface = null
    this._backendHealthDisposed = true
    this._backendHealthUnsubscribe?.()
    this._backendHealthUnsubscribe = null
    this.invalidateBackendSaveHint()
    this.dropBaselineVerdict() // dev-board#3186: a second check still running hands its engine back now
    clearTimeout(this._provReloadTimer)
    clearTimeout(this._provRetryTimer)
    clearTimeout(this._renewTimer)
    clearTimeout(this._heapTimer)
    clearTimeout(this._heapWatchTimer)
    clearTimeout(this._viewNoteTimer)
    clearTimeout(this._ceilingGuardTimer)
    clearTimeout(this._typingProbeTimer)
    this._keyCounts?.end()
    this._hostPressWatch?.stop()
    this._leaveDocumentPage?.()
    clearInterval(this._engineWatchTimer)
    this._editorKeyUnsubscribe?.()
    this._provSeq = (this._provSeq || 0) + 1
    if (this._writingHost) { this._writingHost.destroy(); this._writingHost = null }
    if (this._inlineReviewHost) { this._inlineReviewHost.destroy(); this._inlineReviewHost = null }
    this.inlineReviewState = null
    uni.$off('file-drag-start', this._onEvidenceDragStart)
    uni.$off('file-drag-end', this._onEvidenceDragEnd)
    clearTimeout(this._activeAckTimer)
    clearTimeout(this._handoffWaitTimer)
    clearTimeout(this._focusRetryTimer)
    this._inputHandoff?.clearEditorFocused?.(this.webviewEl)
    this._inputHandoff?.deactivate('unmount')
    if (typeof window !== 'undefined') {
      window.removeEventListener('pagehide', this._onPageHide)
      if (this._onHostPageKeyDown) window.removeEventListener('keydown', this._onHostPageKeyDown, true)
      if (this._onHostPagePointerDown) window.removeEventListener('pointerdown', this._onHostPagePointerDown, true)
    }
    if (this._paintSyncResolvers) {
      for (const resolve of this._paintSyncResolvers.values()) { try { resolve(false) } catch (_) {} }
      this._paintSyncResolvers.clear()
    }
    if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', this._onVisibilityChange)
    if (this._onThemeChanged) { uni.$off(APP_THEME_EVENT, this._onThemeChanged); this._onThemeChanged = null }
    if (this._onDocMutated) { uni.$off(DOC_MUTATED_EVENT, this._onDocMutated); this._onDocMutated = null }
    uni.$off(DOC_EDIT_FAILED_EVENT, this.onDocEditFailed)
    if (this._onFilesChanged) { uni.$off('awd:files-changed', this._onFilesChanged); this._onFilesChanged = null }
    // Autosave timers die with the instance. Any still-dirty edits were flushed
    // by the closer (closeFile / evictLibreInstance await flushSave first) —
    // export needs the live webview, so saving from here is already too late.
    clearTimeout(this._saveTimer)
    clearTimeout(this._saveRetryTimer)
    clearTimeout(this._slowSaveTimer)
    clearTimeout(this._officeCountTimer)
    clearTimeout(this._reviewRefreshTimer)
    clearTimeout(this._fitWidthTimer)
    clearInterval(this._bootTimer)
    try { if (this._anchorChecker) this._anchorChecker.dispose() } catch (e) { /* ignore */ }
    this._anchorChecker = null
    try { if (this._evidenceUnsub) this._evidenceUnsub() } catch (e) { /* ignore */ }
    this._evidenceUnsub = null
    // Tell the host this editor (and its executor) is going away — so it can
    // stop routing AI commands to a disposed executor when the document tab is
    // closed or switched. The executor ref lets the host ignore stale closes.
    try { this.$emit('close', this.executor) } catch (e) { /* ignore */ }
    try { if (this.executor && typeof this.executor.dispose === 'function') this.executor.dispose() } catch (e) { /* ignore */ }
    // iframe 传输的订阅挂在 window 上，不随元素移除而消失——必须显式退订，
    // 否则关一个文档漏一个监听器，且已销毁实例的 onDocModified 还会被触发。
    try { if (this._eventUnsub) this._eventUnsub() } catch (e) { /* ignore */ }
    this._eventUnsub = null
    try { if (this.webviewEl && this.webviewEl.remove) this.webviewEl.remove() } catch (e) { /* ignore */ }
    this.webviewEl = null
    this.executor = null
  },
  methods: {
    activateDocumentGeneration(generation = null) {
      this._documentGeneration = generation || null
      this._returnToDocument = null
      this._missedPress = null
      this._inputWaiting = null
      return this._documentGeneration
    },
    inputDocumentGeneration() {
      return this._documentGeneration || null
    },
    // C52: typing in the editor never reaches the workbench window's key events; tell the page (at most once a
    // minute) that the lawyer is working, so its team check doesn't treat the window as unattended.
    announceDocActivity() {
      const now = Date.now()
      if (this._docActivityAnnouncedAt && now - this._docActivityAnnouncedAt < 60000) return
      this._docActivityAnnouncedAt = now
      uni.$emit('awd:doc-activity', { fileId: this.file && this.file.id })
    },
    async watchBackendHealth() {
      const api = host.backend
      if (typeof api?.getHealth !== 'function' || typeof api?.onHealthChanged !== 'function') return
      this._backendHealthDisposed = false
      this._backendHealthEvents = 0
      try {
        this._backendHealthUnsubscribe = api.onHealthChanged(snapshot => {
          this._backendHealthEvents++
          this.onBackendHealth(snapshot)
        })
        const events = this._backendHealthEvents
        const snapshot = await api.getHealth()
        if (!this._backendHealthDisposed && events === this._backendHealthEvents) this.onBackendHealth(snapshot)
      } catch (e) { /* 旧壳或状态暂不可取时保留原保存失败与手动重试。 */ }
    },
    onBackendHealth(snapshot) {
      if (this._backendHealthDisposed || !snapshot || typeof snapshot.state !== 'string') return
      if (this.backendHealthState?.updatedAt && snapshot.updatedAt < this.backendHealthState.updatedAt) return
      let recovered = false
      // 自动重启的序列是 degraded → restarting → starting → healthy：只看「上一条」会被中间那条
      // starting 挡住，恢复永远认不出来（D2）。记住「上次健康之后掉过线」，回到健康即算恢复。
      if (['degraded', 'restarting', 'failed'].includes(snapshot.state)) this._backendWasDown = true
      if (snapshot.state === 'healthy' && snapshot.ok === true && (this._backendWasDown || ['degraded', 'restarting', 'failed'].includes(this.backendHealthState?.state))) {
        this.backendHealthRecoverySeq = (this.backendHealthRecoverySeq || 0) + 1
        this._backendWasDown = false
        recovered = true
      }
      observeLocalContentBackend(snapshot)
      this.backendHealthState = snapshot
      // 服务恢复即补存（B7）：重存的是当前文档、带更大的保存序号；那笔结果不明的旧上传
      // 即使迟到，也会被后端 STALE_SAVE 围栏拒绝，不会盖掉这次补存。其余闸门照旧由
      // autoRetrySave 把关（放弃、检查点失效、重载、只能手动的失败类别都不补存）。
      if (recovered && this.backendSaveRetryReady()) this.autoRetrySave()
      // 读取失败的那份文档（D2）：服务回来了就自己重读，不让人对着错误卡片干等。
      if (recovered && this.readRetryable) {
        this.appendLog('本机服务恢复，自动重读 / backend recovered, retrying document read')
        this.retryLoad()
      }
    },
    // dev-board#3142: _officeModelBaseline is how many revisions and comments the model held when it last matched the
    // file on disk. Counting every revision of a long file takes seconds on the thread that also handles typing, so it is
    // done after opening or saving, in slices, for exactly that state (`at`). An edit before it finishes ends it, and the
    // baseline stays what it was: unknown after opening, never taken from the file itself.
    countOfficeBaseline(at) {
      clearTimeout(this._officeCountTimer)
      const seq = this._officeCountSeq = (this._officeCountSeq || 0) + 1, context = this._backendSaveContext || 0
      if (!at?.editSession || !Number.isSafeInteger(at.editGen)) return
      this._officeCountTimer = setTimeout(async () => {
        let res = null
        try {
          res = await this.executor?.executeCommand('get_office_features', { editSession: at.editSession, editGen: at.editGen }, { background: true, timeoutMs: 60000 })
        } catch (e) { /* the baseline stays as it was */ }
        if (res?.success && seq === this._officeCountSeq && context === (this._backendSaveContext || 0)) this._officeModelBaseline = res.officeFeatures || null
      }, 500)
    },
    // `settled`: the marks an export told of as gone with their change, which the model never held (paragraph ends before a
    // table, rows; utils/docxEngineShape.js). It is counted from the opened file, so what was so at the last save is not new.
    officeModelIntent(now, settled = 0) {
      const base = this._officeModelBaseline, intent = {}
      const fewer = kind => {
        const before = base?.[kind], left = now?.[kind]
        return Number.isSafeInteger(before) && Number.isSafeInteger(left) && before > left && left >= 0 ? before - left : 0
      }
      // Insertions and deletions apart, as the server compares them: words typed as a change replace no settled deletion.
      const revisions = (base?.ins === undefined || now?.ins === undefined ? fewer('revisions') : fewer('ins') + fewer('del')) +
        (base && now ? this.newlySettled(settled) : 0)
      if (fewer('comments')) intent.comments = fewer('comments')
      if (revisions) intent.revisions = revisions
      return intent
    },
    newlySettled(settled) {
      return Number.isSafeInteger(this._officeSettled) ? Math.max(0, (settled || 0) - this._officeSettled) : 0
    },
    // The server found fewer revisions or comments than the file had. Did the user remove them? Returns what the model
    // holds now and at which edit, when it holds fewer than the baseline or a mark went with its change; {} = kept being edited, let the next export
    // count; null = the model did not lose any, or cannot tell: ask the user.
    async officeCountsAfterLoss(draft, settled) {
      if (!draft.findings?.some(({ kind }) => ['comments', 'revisions'].includes(kind) &&
        (this._officeModelBaseline?.[kind] > 0 || kind === 'revisions' && this._officeModelBaseline && this.newlySettled(settled)))) return null
      try {
        const res = await this.executor.executeCommand('get_office_features', { waitMs: 15000 }, { background: true, timeoutMs: 60000 })
        if (res?.success) return Object.keys(this.officeModelIntent(res.officeFeatures, settled)).length ? res : null
        return res?.code === 'REVIEW_READ_SUPERSEDED' ? {} : null
      } catch (e) { return null }
    },
    invalidateBackendSaveHint() {
      this._officeModelBaseline = null
      this._officeSettled = null
      this._officeLossAsked = false
      this.countOfficeBaseline(null)
      this._inputRecorder?.close()
      this._inputRecorder = null
      this.inputRecoverySession = ''
      this._inputRecoveryContext = null
      this.activateDocumentGeneration?.(null)
      this._officeLossDecision?.open(null)
      this._officeLossDocument = null
      this._officeDraftCurrent = false
      this.officeLossWaiting = false
      this.officeRecoveryError = ''
      this.backendFailedUpload = null
      this.versionSaveBusy = false
      this.localSaveReason = null
      this._invalidDocxCopy = null
      this.invalidDocxCopied = false
      this._invalidDocxAsked = false
      this._backendSaveContext = (this._backendSaveContext || 0) + 1
    },
    backendSaveRetryReady() {
      const failure = this.backendFailedUpload
      return Boolean(failure && !this._backendHealthDisposed && !this._saveDiscarded && !this._reloading && !this._checkpointInvalidated &&
        this.backendHealthState?.state === 'healthy' && this.backendHealthState.ok === true &&
        failure.fileId === this.file?.id && failure.projectId === this.projectId &&
        this.backendHealthRecoverySeq > failure.recoverySeq)
    },
    // ---- 修订署名 ----
    // 展示名可能不在本地缓存里（桌面 local-mode 免登从不写那个键）：问一次后端，
    // 拿到就同时补给审阅面板的「我」这一桶与引擎的修订署名。拿不到就什么都不做，
    // 署名退回引擎兜底（今天的行为），编辑链路一律不受影响。
    async resolveRedlineAuthor() {
      let name = ''
      try { name = await authorNames().resolve() } catch (e) { name = '' }
      this.authorPromptNeeded = needsAuthorPrompt({ override: readAuthorOverride(), resolvedName: name, dismissed: authorPromptDismissed })
      if (!name || name === this.selfAuthor) return
      this.selfAuthor = name
      await this.pushRedlineAuthor(name)
    },
    saveAuthorPrompt(e) {
      const next = String((e && e.detail && e.detail.value) || this.authorPromptInput || '').trim()
      if (!next) { this.authorPromptError = this.$t('editor.authorPrompt.empty'); return }
      if (next.length > MAX_REDLINE_AUTHOR_CHARS) { this.authorPromptError = this.$t('account.nicknameTooLong'); return }
      // 邮箱、手机号、占位名不当署名（与个人设置同一条规则，dev-board#2054）
      if (!personalName(next)) { this.authorPromptError = this.$t('account.nicknameNotAName'); return }
      try { uni.setStorageSync(REDLINE_AUTHOR_KEY, next) } catch (err) { /* storage 不可用时只是不生效 */ }
      this.authorPromptError = ''
      this.authorPromptNeeded = false
      authorNames().refresh()
      // 与个人设置里改署名同一条广播：所有打开的编辑器都换成新名字
      uni.$emit('awd:identity-updated')
    },
    dismissAuthorPrompt() {
      authorPromptDismissed = true
      this.authorPromptNeeded = false
    },
    // 只补署名，不动文档：load_document **不带 bytes** 时 worker 只记下 authorName
    // 就返回（office_thread.js 的 load_document 头两行 + 空字节早退），这是既有契约
    // ——lowa-e2e 注入作者名走的就是它。引擎还没起来时不发：loadDocument 到点会
    // 用同一个名字，这里抢在 boot 前发只会撞在握手上。
    async pushRedlineAuthor(name) {
      if (!this.executor || !this._endpointUp) return
      try { await this.executor.executeCommand('load_document', { authorName: name }) }
      catch (e) { this.appendLog('修订署名下发失败 / redline author push failed: ' + (e && e.message ? e.message : e)) }
    },
    // ---- EvidenceLink：拖放接收层 ----
    onEvidenceDragOver(e) {
      this.evidenceDropOver = true
      try {
        if (e && e.dataTransfer) {
          e.dataTransfer.dropEffect = e.dataTransfer.effectAllowed === 'copy' ? 'copy' : 'link'
        }
      } catch (err) { /* ignore */ }
    },
    onEvidenceDragLeave() {
      this.evidenceDropOver = false
    },
    onEvidenceDrop(e) {
      const wasArmed = this.evidenceDropArmed || (Date.now() - (this._dragEndedAt || 0) < 2000)
      this.evidenceDropOver = false
      this.evidenceDropArmed = false
      let file = null
      try {
        const raw = e && e.dataTransfer ? e.dataTransfer.getData('application/x-checkba-file') : ''
        if (raw) file = JSON.parse(raw)
      } catch (err) { file = null }
      if (!file) {
        try {
          const raw2 = e && e.dataTransfer ? e.dataTransfer.getData('text/checkba-file-json') : ''
          if (raw2) file = JSON.parse(raw2)
        } catch (err) { file = null }
      }
      // webview 环境下 dataTransfer 可能被清空：退回 FileTree/暂存区留在 document 上的全局兜底
      if (!file && typeof document !== 'undefined' && document.__checkbaDraggedFile) {
        file = { ...document.__checkbaDraggedFile }
        document.__checkbaDraggedFile = null // 消费即清，免得下一次落空的 drop 捡到陈文件
      }
      // 桌面端启动 webContents.startDrag 后自定义 MIME 可能为空，且 dragend 可能先于客体 IPC
      // 清掉 document.__checkbaDraggedFile：在 2s 宽限窗内用 dragstart 时拍下的快照兜底（dev-board#1288）。
      if (!file && wasArmed && this._draggedFileSnapshot) {
        file = { ...this._draggedFileSnapshot }
      }
      this._draggedFileSnapshot = null
      if (!file || file.fileType === 'folder' || file.isFolder) return
      const id = file.id != null ? file.id : file.fileId
      if (!id) return
      this.$emit('evidence-drop', { file: { ...file, id } })
    },
    // 客体（webview/iframe 内页）代收的 drop 从 lo-relay 转发到这里（dev-board#171）：
    // Electron 的原生 DnD 命中测试把拖拽路由进 guest 的 WebContents，宿主 DOM 的
    // .libre-evidence-drop 对真实鼠标拖拽永远收不到 drop——那条 overlay 路径只有
    // 合成事件（单测/e2e dispatchEvent）能走到。两条入口共用 onEvidenceDrop 下游。
    onGuestEvidenceDrop(payload) {
      // 只认「产品内文件拖拽」：进行中（armed），或刚结束不到 2 秒（drop 的 IPC
      // 转发常晚于 dragend 到达）。其余一律忽略——用户从系统里拖文件进来不该
      // 借道全局兜底建出链接。
      const recentlyEnded = Date.now() - (this._dragEndedAt || 0) < 2000
      if (!this.evidenceDropArmed && !recentlyEnded) return
      const raw = payload ? String(payload) : ''
      this.onEvidenceDrop({ dataTransfer: { getData: (type) => (type === 'application/x-checkba-file' ? raw : '') } })
    },
    // ---- EvidenceLink：消费 pendingLocator（docx：书签优先，其次 quote 查找）----
    // 只看不写（dev-board#2506）：打开定位只许发只动视图光标的命令（goto_bookmark / find_navigate）。
    // 不许用 find_text_locations——它给每处匹配插 __ai_anchor_ 书签，文档变成已修改，
    // 自动保存把原件重新导出（插件「在原文中打开」、依据窗格、文件链接、AI 引用都走这里）。
    async consumeLocator() {
      const f = this.file
      const loc = f && f.pendingLocator
      if (!loc || !this.ready || !this.executor || this._consumingLocator) return
      this._consumingLocator = true
      this._locatorSelection = null
      const exec = (action, params) => this.executor.executeCommand(action, params)
      try {
        let done = false
        if (loc.bookmark) {
          try {
            const r = await exec('goto_bookmark', { name: String(loc.bookmark) })
            done = !!(r && r.success)
          } catch (e) { done = false }
        }
        if (!done && loc.quote) {
          // 截短只截在词边界（dev-board#2513）：英文按字数截会停在词中间（「…prior written con」）；
          // 中日文、泰文等不用空格分词，逐字截就是合法边界
          const spaced = (ch) => /[\p{L}\p{N}]/u.test(ch || '') && !/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}]/u.test(ch)
          const cut = (s, max) => {
            const cps = Array.from(s)
            if (cps.length <= max) return s
            let end = max
            if (spaced(cps[max - 1]) && spaced(cps[max])) {
              let i = max - 1
              while (i > 0 && spaced(cps[i - 1])) i--
              if (i > 0) end = i // 一整段没有空格的长词（URL 之类）就照字数截
            }
            return cps.slice(0, end).join('').trim()
          }
          // 先查整句引文（至多 500 字）；查不到再退：前 200 字 → 第一段非空文字 → 第一句（至多 40 字）。
          // 引文跨段时编辑器的查找匹配不上，插件 ui.openFile 的引文换行已被压成空格（sanitizePluginLocator），
          // 跨段引文只能靠第一句
          const quote = String(loc.quote).trim()
          const keys = [cut(quote, 500)]
          const prefix = cut(quote, 200)
          if (!keys.includes(prefix)) keys.push(prefix)
          const firstLine = quote.split(/\s*\n\s*/).find(Boolean)
          if (firstLine && firstLine !== quote) {
            const line = cut(firstLine, 500)
            if (!keys.includes(line)) keys.push(line)
          }
          const sentence = (firstLine || quote).match(/^[\s\S]*?(?:[。！？；!?;]|\.(?=\s|$))/)
          const head = cut((sentence ? sentence[0] : (firstLine || quote)).trim(), 40)
          if (head && !keys.includes(head)) keys.push(head)
          const occurrence = Number(loc.occurrence) >= 1 ? Math.floor(Number(loc.occurrence)) : undefined
          for (const keyword of keys) {
            // extendToWordEnd：上游已截在词中间的引文（表格审阅的定位句 ≤120 字）补选到词尾；
            // contextAbove：引文上方留几行，条款标题不被滚出视口（只对 Word 生效）
            const r = await exec('find_navigate', { keyword, direction: 'next', fromStart: true, occurrence, extendToWordEnd: true, contextAbove: true })
            if (r && r.found) {
              // 定位造的选区不是用户选的：不进 AI 对话框的「已选中」胶囊（isLocatorSelection）
              if (r.text) this._locatorSelection = String(r.text).replace(/\s+/g, ' ').trim()
              break
            }
          }
        }
      } catch (e) {
        this.appendLog('locator failed: ' + (e && e.message ? e.message : e))
      } finally {
        this._consumingLocator = false
        this.$emit('locator-consumed', f.id)
      }
    },
    // 宿主读选区（activeSelectionContext）时问一声：这段是不是打开定位刚选上的（dev-board#2513）。
    // 是就不当用户选区；读到别的选区（用户点了别处、选了别的、打字）就作废记录，之后再选回同一段也算用户的。
    isLocatorSelection(text) {
      const mark = this._locatorSelection
      if (!mark) return false
      if (String(text || '').replace(/\s+/g, ' ').trim() === mark) return true
      this._locatorSelection = null
      return false
    },
    // ---- 菜单栏命令入口 ----------------------------------------------------
    // 「文档」菜单经 appMenuBridge → project-overview 的活跃编辑器 → 这里。
    // 一律薄转发到工具栏/审阅面板已有的方法，不在这层复制业务逻辑——
    // 菜单和工具栏点同一个按钮必须是同一条代码路径，否则两边会各自漂。

    /** 这个实例现在能接命令吗（引擎起来了、装着真文档、是 Writer/Calc/Impress）。 */
    menuReady() {
      return !!(this.ready && this.file && (this.docKind === 'writer' || this.docKind === 'calc' || this.docKind === 'impress'))
    },
    /** 供菜单读勾选态。工具栏没挂（非 Writer / 未就绪）时全 false。 */
    menuState() {
      const tb = this.$refs.toolbar
      const rec = tb && tb.state && tb.state.view ? tb.state.view.recordChanges : false
      return { trackChanges: !!rec, reviewOpen: !!this.reviewOpen, aiReview: this.aiReviewEnabled }
    },
    menuToggleTrackChanges() {
      const tb = this.$refs.toolbar
      return tb ? tb.toggleTrack() : null
    },
    menuToggleReviewPanel() {
      this.reviewOpen = !this.reviewOpen
    },
    menuToggleAiReview() {
      this.toggleAiReview()
    },
    // ---- AI 审校（dev-board#723/#724，形态改造 #749）-----------------------
    /**
     * 「AI 审校」开关。偏好是用户级的（跨标签共享），不按文件分。
     * 关掉之后规则检查照常跑——它不花钱，也不调模型；这个开关只管 AI 那一层。
     */
    toggleAiReview() {
      if (!this._inlineReviewHost) return
      this._inlineReviewHost.setAiEnabled(!this.aiReviewEnabled)
      this.$emit('menu-state')
    },
    /**
     * 工具栏的「有据续写」开关（dev-board#748）。面板本体在客体页里（要跟着光标
     * 与选区走），宿主只把意图送过去；按下态等客体的 semantic-writing-state 回报。
     */
    toggleSemanticWriting() {
      if (!this._transportSend) return
      try {
        this._transportSend({ __lo: 'lo-relay', type: 'semantic-writing-panel', open: !this.semanticWritingOpen })
      } catch (e) { /* 通道没起来：客体就绪后会重新上报可用态 */ }
    },
    /**
     * 工具栏的「自动补全」开关（dev-board#755）。开的是客体页里的设置面板
     * （自动弹出候选 / 学习我输入的常用内容 / 相关资料提示 / 已学词库），
     * 画布右下角那颗常驻按钮已经撤掉。按下态同样等客体的
     * writing-assistance-state 回报，宿主不本地乐观翻。
     */
    toggleWritingAssistance() {
      if (!this._transportSend) return
      try {
        this._transportSend({ __lo: 'lo-relay', type: 'writing-assistance-panel', open: !this.writingAssistanceOpen })
      } catch (e) { /* 通道没起来：客体就绪后会重新上报可用态 */ }
    },
    setAutocompleteEnabled(value, session) {
      if (!this._writingHost || session !== this._writingHost.session) return false
      return this._writingHost.setEnabled(!!value)
    },
    onAutocompleteState(state) {
      this.writingAssistanceState = state
      this._transportSend?.({ __lo: 'lo-relay', type: 'writing-assistance-preferences-state', ...state })
    },
    /** 正文浮球 → 打开右栏审阅面板并落在「AI 审校」页。 */
    openInlineReviewPanel() {
      this.reviewOpen = true
      this.$nextTick(() => { this.$refs.review?.openTab('chk') })
    },
    /** 面板上的开关/重查/立即 AI 审校（清单里的定位与采用由面板直接走 executor）。 */
    onInlineReviewAction(payload) {
      if (payload?.action === 'autocomplete') {
        this.setAutocompleteEnabled(payload.value, payload.session)
        return
      }
      const host = this._inlineReviewHost
      if (!host || !payload) return
      if (payload.action === 'refresh') host.refresh()
      else if (payload.action === 'deep') host.runDeep()
      else if (payload.action === 'ai') { host.setAiEnabled(payload.value); this.$emit('menu-state') }
      else if (payload.action === 'hidden') host.setBallHidden(payload.value)
    },
    /**
     * 把「依据」窗格的订阅开关下发给客体页。不订阅时客体页一条 cursor-context 都不发，
     * 也就一次 get_cursor_context 都不打——没开窗格的用户完全不受影响。
     * ready 时补发一次：webview 重建/换文档后客体页的状态是全新的。
     */
    /**
     * 客体页的点击坐标（客体视口）换算成宿主页面坐标，供「依据」浮窗贴着点击点弹出
     * （dev-board#541）。rect **每次现取**：分屏拖动/左栏收放/底栏开合都会挪动画布，
     * 缓存下来的 rect 会让浮窗弹到上一次的位置。拿不到坐标时不写 hostX/hostY，
     * 宿主据此退回「不弹浮窗」而不是弹到屏幕角落。
     */
    withHostPoint(meta) {
      const m = meta && typeof meta === 'object' ? meta : {}
      let rect = null
      try { rect = this.webviewEl ? this.webviewEl.getBoundingClientRect() : null } catch (e) { rect = null }
      const pt = guestPointToHost(rect, m.clientX, m.clientY)
      return pt ? Object.assign({}, m, { hostX: pt.x, hostY: pt.y }) : m
    },
    pushInsightSub() {
      if (!this._transportSend) return
      try {
        this._transportSend({ __lo: 'lo-relay', type: 'insight-sub', enabled: !!this.insightSubscribed })
      } catch (e) { /* 通道没起来：ready 时还会补发一次 */ }
    },
    /**
     * 深浅主题下发（dev-board#273）：客体页收到后切页面底色并调引擎的
     * AppBackground。ready 时补发一次覆盖保活池过继（预热实例的 URL 参数
     * 可能是旧主题）。
     */
    /**
     * 审阅面板浮在画布右侧（dev-board#2533）：告诉客体页右侧被盖住多宽（面板关着为 0），
     * 画布让出这一条，Writer 的右键菜单就不会画到面板底下。宽度取面板实际渲染宽度，
     * 量不到时按 ReviewPanel 的 .rp（320）/ .rp-en（432）。不跟着改缩放：开合时自动适配页宽会和面板
     * 自己的 list_revisions 抢先后（适配可能按旧宽度算），还会把用户自己定的缩放改掉。
     */
    pushCoverRight() {
      if (!this._transportSend) return
      this.$nextTick(() => {
        let px = 0
        if (this.reviewOverviewShown) {
          const el = this.$refs.review && this.$refs.review.$el
          px = (el && el.offsetWidth) || (this.reviewPanelEn ? 432 : 320)
        }
        if (px === this._coverRightSent) return
        this._coverRightSent = px
        try { this._transportSend({ __lo: 'lo-relay', type: 'cover-right', px }) } catch (e) { /* 通道没起来：ready 时还会补发 */ }
      })
    },
    pushTheme() {
      if (!this._transportSend) return
      try {
        const theme = getResolvedTheme()
        // tokens: the theme skin's colours (patrol 1205-1610); {} = default skin, the page's own table.
        this._transportSend({ __lo: 'lo-relay', type: 'set-theme', theme, tokens: activeSkinTokens(theme) })
      } catch (e) { /* 通道没起来：ready 时还会补发一次 */ }
    },
    // Round-4 Bug #5 & Round-5 P1 #1/#2 & Round-7 P1-1: 首屏打开 .docx 时在揭开遮罩（ready = true）之前：
    // 1) 按视图偏好落定标尺/格式标记（默认隐藏标尺，避开 LOWA Qt5 WASM 滚屏正文与标尺 ┴ 制表位碰撞），并等待 AssignmentDraftBar 预取落定；
    // 2) 做一次有界限的页宽适配（set_zoom fit:'width'）；
    // 3) 预取初始工具栏状态（get_ui_state）塞给 EditorToolbar，消除首帧「段落样式 | 字体 | 100%」占位闪烁；
    // 4) 在浏览器/桌面环境留出有界限的 Qt5 WASM 重绘稳态窗（~160ms）再等 2 帧 rAF，确保无标尺、页宽适配后的画布帧已进入合成器后再揭开遮罩。
    async fitInitialPaneWidth(seq, timeoutMs = 2000) {
      if (this.docLoadFailed || !this.executor || this.docKind !== 'writer') return false
      const executor = this.executor
      const deadline = Date.now() + timeoutMs
      const remaining = () => Math.max(0, deadline - Date.now())
      const timers = new Set()
      const sleepMs = (ms) => new Promise(resolve => {
        const id = setTimeout(() => { timers.delete(id); resolve() }, ms)
        timers.add(id)
      })
      const bounded = (promise, capMs = remaining()) => {
        const ms = Math.max(1, Math.min(capMs, remaining()))
        let id = null
        return Promise.race([
          promise,
          new Promise(resolve => { id = setTimeout(() => { timers.delete(id); resolve(null) }, ms); timers.add(id) }),
        ]).finally(() => { if (id != null) { clearTimeout(id); timers.delete(id) } })
      }
      try {
        const viewOpts = (typeof getWriterViewOptions === 'function' && getWriterViewOptions())
          || { formattingMarks: false, ruler: false, paragraphMarks: true, lineBreaks: true, spaces: true, tabs: true, textBoundaries: false, bookmarks: false }
        const draftBar = this.$refs && this.$refs.assignmentDraftBar
        const draftReady = draftBar && typeof draftBar.whenSettled === 'function'
          ? bounded(Promise.resolve(draftBar.whenSettled()).catch(() => null), 250)
          : null
        try {
          await bounded(executor.executeCommand('set_view_options', viewOpts), 350)
        } catch (e) { /* 视图选项失败不阻断打开 */ }
        if (draftReady) {
          await draftReady
          if (typeof this.$nextTick === 'function') await this.$nextTick()
        }
        if (seq !== this._docLoadSeq || executor !== this.executor) return false
        // 等一拍让 set_chrome / set_view_options / AssignmentDraftBar 隐藏原生外壳、标尺并落定高度后再算页宽
        await sleepMs(Math.min(60, Math.max(1, remaining())))
        if (seq !== this._docLoadSeq || executor !== this.executor) return false
        const res = await bounded(executor.executeCommand('set_zoom', { fit: 'width' }), Math.max(200, remaining()))
        if (seq !== this._docLoadSeq || executor !== this.executor) return false
        if (res && res.success) {
          // Round-9 P0 #1: 先留出有界 Qt5 WASM 重绘稳态窗，再走一次 get_ui_state 作为 worker 栅栏
          // 确认新缩放与无标尺的 VCL/Qt5 主循环重绘已完成，随后由客体 paint-sync（含短稳态窗 + 3 帧 rAF）
          // 与宿主 2 帧 rAF 确认合成器已切换新帧后再揭开遮罩，彻底消除最后 1 帧（33ms）100%/标尺闪现。
          const hasRaf = typeof requestAnimationFrame === 'function'
          if (hasRaf && remaining() > 32) {
            const reserve = this._transportSend ? 180 : 80
            const settleMs = Math.min(160, Math.max(0, remaining() - reserve))
            if (settleMs > 0) await sleepMs(settleMs)
            if (seq !== this._docLoadSeq || executor !== this.executor) return false
          }
          try {
            const ui = await bounded(executor.executeCommand('get_ui_state', {}), Math.min(400, Math.max(50, remaining())))
            if (seq !== this._docLoadSeq || executor !== this.executor) return false
            if (ui && ui.success) {
              const seeded = { ...ui, view: { ...(ui.view || {}) } }
              if (res.zoom != null && seeded.view.zoom == null) seeded.view.zoom = res.zoom
              this.initialToolbarState = seeded
            }
          } catch (e) { /* 预取工具栏状态失败时由 EditorToolbar.bootstrap 补齐 */ }
          if (hasRaf && remaining() > 16) {
            if (typeof this.waitForGuestPaintSync === 'function' && this._transportSend && remaining() > 48) {
              const guestSettle = Math.min(100, Math.max(60, remaining() - 160))
              await this.waitForGuestPaintSync(Math.min(260, remaining() - 32), { settleMs: guestSettle })
              if (seq !== this._docLoadSeq || executor !== this.executor) return false
            }
            if (remaining() > 16) {
              await new Promise(resolve => {
                let done = false
                let id = null
                const finish = () => { if (done) return; done = true; if (id != null) { clearTimeout(id); timers.delete(id) } resolve() }
                id = setTimeout(finish, Math.min(80, remaining()))
                timers.add(id)
                requestAnimationFrame(() => requestAnimationFrame(finish))
              })
              if (seq !== this._docLoadSeq || executor !== this.executor) return false
            }
          }
          this.uiRefreshKey++
          return true
        }
      } catch (e) { /* 适配失败不阻断文档显示 */ }
      finally { for (const id of timers) clearTimeout(id); timers.clear() }
      return false
    },
    waitForGuestPaintSync(timeoutMs = 260, { settleMs = 0 } = {}) {
      if (!this._transportSend) return Promise.resolve(false)
      if (!this._paintSyncResolvers) this._paintSyncResolvers = new Map()
      const id = (this._paintSyncSeq = (this._paintSyncSeq || 0) + 1)
      return new Promise((resolve) => {
        let settled = false
        const finish = (acked) => {
          if (settled) return
          settled = true
          clearTimeout(timer)
          this._paintSyncResolvers?.delete(id)
          resolve(acked)
        }
        const timer = setTimeout(() => finish(false), Math.max(16, timeoutMs))
        this._paintSyncResolvers.set(id, () => finish(true))
        try {
          this._transportSend({ __lo: 'lo-relay', type: 'paint-sync', id, settleMs })
        } catch (e) {
          finish(false)
        }
      })
    },
    // 分屏开合后窗格宽度变了：把页面按新宽度收进来（只缩不放，上限是用户自己定的
    // 缩放，见 office_thread set_zoom{fit}）。webview 里的 Qt 画布要晚一拍才跟上
    // 新尺寸，等布局停稳再算；连着开合只算最后一次。宿主在 splitMode 切换时调用。
    fitPaneWidth(delayMs = 400) {
      clearTimeout(this._fitWidthTimer)
      this._fitWidthTimer = setTimeout(async () => {
        if (!this.ready || !this.executor || this.docKind !== 'writer') return
        try {
          const r = await this.executor.executeCommand('set_zoom', { fit: 'width' })
          if (r && r.success) this.uiRefreshKey++   // 工具栏上的缩放百分比跟着刷新
        } catch (e) { /* 适配失败就保持原缩放 */ }
      }, delayMs)
    },
    isEditorInputActive() {
      return this.active !== false && this.file !== null
    },
    isEditorOpenFailed() {
      if (this.docLoadFailed || this.noWebGL) return true
      const s = String(this.statusKey || '')
      return s === STATUS_OPEN_FAILED || s === 'bootFailed' || s === 'loadFailed'
        || s === 'initFailed' || s === 'unsupported' || s === 'notFoundFailed'
        || s === 'networkFailed' || s === 'timeoutFailed'
    },
    onEditorOpenFailure() {
      this.stopFocusRetry?.()
      clearTimeout(this._activeAckTimer)
      this._activeAckTimer = null
      this._awaitingActiveAck = false
      this.stopHandoffWait?.()
      this._inputHandoff?.failAndDrop('unavailable')
    },
    syncFrameInert() {
      const el = this.webviewEl
      if (!el) return
      const inactive = !this.isEditorInputActive()
      const replaying = !!(this._inputHandoff && this._inputHandoff.isReplaying())
      const shouldInert = inactive || this.loadingOverlayVisible || replaying
      try { el.inert = shouldInert } catch (_) {}
      if (shouldInert) {
        try { if (typeof el.setAttribute === 'function') el.setAttribute('tabindex', '-1') } catch (_) {}
        try {
          if (typeof document !== 'undefined' && document.activeElement === el
            && (typeof this.isInteractiveFocusOutsideEditor !== 'function'
              || !this.isInteractiveFocusOutsideEditor(null, { respectSiblingFrame: true, checkModal: false }))
            && typeof el.blur === 'function') {
            el.blur()
          }
        } catch (_) {}
      } else {
        try { if (typeof el.removeAttribute === 'function') el.removeAttribute('tabindex') } catch (_) {}
      }
    },
    pushGuestActive(active, opts = {}) {
      const next = !!active
      if (this._nativeSurface) {
        try { this._nativeSurface.setActive?.(next) } catch (_) {}
      }
      if (!this._transportSend) return
      const payload = {
        __lo: 'lo-relay',
        type: 'set-active',
        active: next,
        epoch: opts.epoch != null ? opts.epoch : (this._activeEpoch || 0),
        focus: opts.focus !== false,
      }
      if (Number.isFinite(opts.activatedAtWallMs)) payload.activatedAtWallMs = opts.activatedAtWallMs
      if (Number.isFinite(opts.deactivatedAtWallMs)) payload.deactivatedAtWallMs = opts.deactivatedAtWallMs
      try { this._transportSend(payload) } catch (_) {}
    },
    onActiveStateChanged(nextActive, opts = {}) {
      clearTimeout(this._activeAckTimer)
      this._activeAckTimer = null
      this._awaitingActiveAck = false
      this.stopHandoffWait()
      this.stopFocusRetry()
      this._focusRetryCount = 0
      this._focusRetryExhaustedEpoch = 0
      this._guestActiveAckedEpoch = 0
      this._guestActiveSentCount = 0
      this._handoffCompletedEpoch = 0
      const switchedAtWallMs = nowWallMs()
      this._returnToDocument = null
      if (!nextActive || !this.file) {
        this._activeEpoch = 0
        this._inputHandoff?.clearEditorFocused?.(this.webviewEl)
        this._inputHandoff?.deactivate('switched')
        this.syncFrameInert?.()
        this.pushGuestActive?.(false, { epoch: 0, focus: false, deactivatedAtWallMs: switchedAtWallMs })
        return
      }
      const focusedPane = opts.paneFocusedChanged ? !!opts.focused : (this.paneFocused !== false)
      if (!focusedPane) {
        // Dual-visible split pane that is visible but not currently focused: stay unlocked
        // for direct mouse clicks without arming host window buffering or stealing focus.
        this._inputHandoff?.deactivate('switched')
        this.syncFrameInert?.()
        this.pushGuestActive?.(true, { epoch: this._activeEpoch || 0, focus: false })
        return
      }
      const epoch = nextInputSwitchEpoch()
      this._activeEpoch = epoch
      const activeEl = typeof document !== 'undefined' ? document.activeElement : null
      const external = this.isInteractiveFocusOutsideEditor(activeEl, { respectSiblingFrame: true })
      this._inputHandoff?.activate({
        fileId: this.file.id,
        epoch,
        armed: !external,
        activatedAtWallMs: switchedAtWallMs,
      })
      this.syncFrameInert?.()
      if (this.isEditorOpenFailed()) {
        this.onEditorOpenFailure()
        return
      }
      if (this.ready && !this.loadingOverlayVisible) {
        // Wait for Vue DOM patch ($nextTick) so `.libre-standby` (`visibility: hidden`) is
        // removed before webview/iframe focus is requested (focus() on visibility:hidden no-ops).
        // Keep _awaitingActiveAck true until active-ack so typed keys stay buffered here instead of
        // focusing a guest whose set-active(true) is still in flight.
        this._awaitingActiveAck = true
        const startHandoff = () => {
          if (this._backendHealthDisposed || this._activeEpoch !== epoch || !this.isEditorInputActive() || !this.ready || this.loadingOverlayVisible) {
            if (this._activeEpoch === epoch) this._awaitingActiveAck = false
            return
          }
          this.syncFrameInert?.()
          this.requestGuestActive(epoch)
        }
        if (typeof this.$nextTick === 'function') this.$nextTick(startHandoff)
        else startHandoff()
      }
    },
    // The native surface shares this page and never sends active-ack.
    needsGuestActiveAck(epoch) {
      return !!(epoch && this._transportSend && !this._nativeSurface && this._guestActiveAckedEpoch !== epoch)
    },
    // Ask the guest to accept keys, and ask again until it answers (a lost message must not lock the editor).
    // A stalled guest is still inactive when it recovers, and it runs queued keys before queued messages:
    // giving it the keyboard before active-ack loses those keys silently (dev-board#3089).
    requestGuestActive(epoch) {
      clearTimeout(this._activeAckTimer)
      this._activeAckTimer = null
      if (this._backendHealthDisposed || !epoch || this._activeEpoch !== epoch) return
      if (!this.isEditorInputActive() || this.paneFocused === false || !this.ready || this.loadingOverlayVisible || this.docLoadFailed) {
        this._awaitingActiveAck = false
        return
      }
      this._awaitingActiveAck = true
      const sent = this._guestActiveSentCount || 0
      this._guestActiveSentCount = sent + 1
      this.pushGuestActive(true, { epoch, focus: false, activatedAtWallMs: this._inputHandoff?.getState().activatedAtWallMs })
      this._activeAckTimer = setTimeout(() => {
        this._activeAckTimer = null
        if (this.needsGuestActiveAck(epoch)) {
          this.requestGuestActive(epoch)
          return
        }
        this._awaitingActiveAck = false
        this.completeActivationHandoff(epoch)
      }, [120, 400, 1000, 2000][sent] || 4000)
    },
    // Keys kept for a guest that has not answered: report them after HANDOFF_WAIT_MS, and from then on at once.
    // Reported keys are never replayed, so a late Backspace cannot delete older text.
    trackHandoffWait() {
      if (!this._awaitingActiveAck || !(this._inputHandoff?.pendingCount() > 0)) return
      if (this._guestUnresponsive) {
        this._inputHandoff.failAndDrop('unresponsive', { keepArmed: true })
        return
      }
      if (this._handoffWaitTimer) return
      this._handoffWaitTimer = setTimeout(() => {
        this._handoffWaitTimer = null
        if (this._backendHealthDisposed || !this._awaitingActiveAck || !this.ready || this.loadingOverlayVisible) return
        this._guestUnresponsive = true
        this.trackHandoffWait()
      }, HANDOFF_WAIT_MS)
    },
    stopHandoffWait() {
      clearTimeout(this._handoffWaitTimer)
      this._handoffWaitTimer = null
      this._guestUnresponsive = false
      this._unresponsiveDroppedText = ''
      this._unresponsiveNotified = false
    },
    // The document is about to be replaced: keys buffered for the old one are reported, never replayed into the
    // new one. The new epoch keeps an active-ack from before the reload from starting a replay.
    abandonHandoffForReload() {
      const handoff = this._inputHandoff
      if (!handoff || !this._activeEpoch) return
      if (!this._awaitingActiveAck && !handoff.pendingCount() && !handoff.isReplaying()) return
      clearTimeout(this._activeAckTimer)
      this._activeAckTimer = null
      this._awaitingActiveAck = false
      this.stopHandoffWait()
      this.stopFocusRetry()
      handoff.failAndDrop('unavailable', { keepArmed: true })
      this._activeEpoch = nextInputSwitchEpoch()
      this._guestActiveAckedEpoch = 0
      this._guestActiveSentCount = 0
      this._handoffCompletedEpoch = 0
      handoff.activate({ fileId: this.file?.id, epoch: this._activeEpoch, armed: handoff.getState().armed })
      this.syncFrameInert()
    },
    // The engine is replaced before the document was ever shown (the open-time check broke it, or it stopped while
    // loading): still an ordinary open, so the keys typed meanwhile stay and are written once the document is there.
    // Only the old page's answer to "take the keys" no longer counts.
    keepHandoffForFirstOpen() {
      clearTimeout(this._activeAckTimer)
      this._activeAckTimer = null
      this._awaitingActiveAck = false
      this.stopHandoffWait()
      this.stopFocusRetry()
      this._guestActiveAckedEpoch = 0
      this._guestActiveSentCount = 0
    },
    // In-place reload over (or refused). Keys typed meanwhile were aimed at the old text and caret: report them too.
    resumeHandoffAfterReload() {
      if (!this._activeEpoch || this._reloading || this._pendingReload) return
      if (this._inputHandoff?.pendingCount() > 0) this._inputHandoff.failAndDrop('unavailable', { keepArmed: true })
      this.completeActivationHandoff(this._activeEpoch)
    },
    async completeActivationHandoff(epoch) {
      if (this._backendHealthDisposed || this._reloading || this._pendingReload) return
      if (!this.isEditorInputActive() || !this.ready || this.loadingOverlayVisible || this.docLoadFailed) return
      if (epoch && this._activeEpoch && epoch !== this._activeEpoch) return
      if (this.paneFocused === false) {
        this.syncFrameInert()
        return
      }
      const activeEpoch = this._activeEpoch || 0
      if (this.needsGuestActiveAck?.(activeEpoch)) {
        this.syncFrameInert()
        if (!this._activeAckTimer) this.requestGuestActive(activeEpoch)
        this.trackHandoffWait()
        return
      }
      // One ack arrives per repeated set-active. The replay in progress takes later keys too and hands focus over
      // when it ends; a second handoff meanwhile would focus an inert frame and send the keyboard back here.
      if (this._inputHandoff?.isReplaying()) return
      const hasPending = !!(this._inputHandoff && this._inputHandoff.pendingCount() > 0)
      const alreadyCompleted = activeEpoch > 0 && this._handoffCompletedEpoch === activeEpoch
      if (alreadyCompleted && !hasPending) {
        this.syncFrameInert()
        return
      }
      if (hasPending) {
        if (this._focusRetryExhaustedEpoch && this._focusRetryExhaustedEpoch === activeEpoch) {
          this._focusRetryCount = 0
          this._focusRetryExhaustedEpoch = 0
        }
        if (!this.canWrite || this.formatReadOnly) {
          this._inputHandoff.failAndDrop('unavailable')
        } else if (this._engineLostKeys) {
          // Typed while a crashed engine was being replaced: aimed at a document and a caret that are gone. An
          // ordinary open or switch replays them (below); here they would land wherever the new caret is.
          this._inputHandoff.failAndDrop('engineLost', { keepArmed: !this.isHostFrameFocused() })
        } else if (this.docKind !== 'writer') {
          // Word replays buffered keys via direct UNO cursor commands; Calc/Impress alert clearly
          // if keys arrived before editor focus rather than risking silent loss in native key dispatch.
          this._inputHandoff.failAndDrop('needsFocus', { keepArmed: !this.isHostFrameFocused() })
        } else {
          let replay = null
          try {
            replay = this._inputHandoff.drainTo(this.executor, {
              isStillValid: (fid, ep) => !this._backendHealthDisposed
                && this.isEditorInputActive()
                && this.paneFocused !== false
                && String(this.file?.id) === String(fid)
                && ep === this._activeEpoch
                && this.ready
                && !this._reloading
                && !this._pendingReload
                && !this.docLoadFailed,
              onApplied: () => {
                const lostNotice = this.recentLostInputNotice()
                if (this.inputError && this._activeEpoch === activeEpoch) this.inputError = ''
                if (lostNotice) this.inputError = lostNotice
              },
            })
            this._handoffReplayPromise = replay
            this.syncFrameInert() // after drainTo has started: the frame is inert only while isReplaying()
            await replay
          } finally {
            if (this._handoffReplayPromise === replay) this._handoffReplayPromise = null
            if (!this._backendHealthDisposed) this.syncFrameInert()
          }
          if (this._backendHealthDisposed || !this.isEditorInputActive() || activeEpoch !== (this._activeEpoch || 0)) return
        }
      }
      this.syncFrameInert()
      this._engineLostKeys = false
      if (activeEpoch) this._handoffCompletedEpoch = activeEpoch
      if (!alreadyCompleted || (hasPending && this._inputHandoff && !this._inputHandoff.getState().guestFocused)) {
        this.focusEditorIfSafe()
      }
    },
    // An edit that lands clears an older "not applied" notice. One naming lost characters stays a while: typing on
    // would otherwise wipe it before it can be read. Returns that notice while it is showing, else ''.
    recentLostInputNotice() {
      const lost = this._lostInput
      return lost && lost.msg === this.inputError && Date.now() - lost.at < 10000 ? lost.msg : ''
    },
    closeEngineNotice() {
      this.engineNotice = ''
      this.engineDroppedText = '' // the request to click stays until the click
    },
    closeInputError() {
      this.inputError = ''
      this._lostInput = null // read and closed: later edits do not bring it back
    },
    notifyDroppedHandoffInput(info = {}) {
      if (info.reason === 'engineLost' || this.clickToType) {
        this.engineDroppedText += info.text || ''
        return
      }
      let reason = info.reason || 'failed'
      // Typed right after a toolbar button, not while switching files: say it that way.
      if (reason === 'needsFocus' && info.text && this._activeEpoch && this._handoffCompletedEpoch === this._activeEpoch) reason = 'notTaken'
      if (reason === 'unresponsive') this._unresponsiveDroppedText = (this._unresponsiveDroppedText || '') + (info.text || '')
      const lost = this._lostInput
      const continued = !!(lost && lost.msg === this.inputError && lost.reason === reason && lost.epoch === (this._activeEpoch || 0)
        && Date.now() - lost.at < 10000)
      const dropped = reason === 'unresponsive' ? this._unresponsiveDroppedText : (continued ? lost.text : '') + (info.text || '')
      const text = String(dropped || '').trim() || (reason === 'notTaken' && dropped ? '␣' : '')
      const fileName = (this.file && (this.file.name || this.file.fileName)) || ''
      const title = this.$t(reason === 'notTaken' ? 'editor.notApplied.title' : 'editor.notApplied.switchDroppedTitle')
      let msg = ''
      if (reason === 'switched' || reason === 'unmount') {
        msg = text
          ? this.$t('editor.notApplied.switchDroppedSwitched', { name: fileName, text })
          : this.$t('editor.notApplied.switchDroppedSwitchedNoText', { name: fileName })
      } else if (reason === 'stale') {
        msg = text
          ? this.$t('editor.notApplied.switchDroppedStaleText', { text })
          : this.$t('editor.notApplied.switchDroppedStale')
      } else if (reason === 'notTaken') {
        msg = this.$t('editor.notApplied.inputNotTaken', { text })
      } else if (reason === 'compositionAborted') {
        msg = this.$t('editor.notApplied.switchDroppedComposition', { name: fileName, text })
      } else {
        msg = text
          ? this.$t('editor.notApplied.switchDroppedFailed', { text })
          : this.$t('editor.notApplied.switchDroppedFailedNoText')
      }
      const early = continued && reason === 'notTaken' ? lost.early : ''
      if (early) msg = early + ' ' + msg
      this.inputErrorTitle = early ? this.$t('editor.notApplied.titleUnsure') : title
      this.inputError = msg
      this._lostInput = { msg, title: this.inputErrorTitle, reason, early, epoch: this._activeEpoch || 0, text: dropped, at: Date.now() }
      const firstUnresponsive = reason === 'unresponsive' && !this._unresponsiveNotified
      if (firstUnresponsive) this._unresponsiveNotified = true
      if ((firstUnresponsive || (reason === 'notTaken' && (!continued || !this.isEditorInputActive())) || reason === 'switched' || reason === 'unmount' || reason === 'stale' || reason === 'compositionAborted' || reason === 'needsFocus' || reason === 'unavailable' || (reason === 'failed' && (!this.isEditorInputActive() || this._flushFinal)))
        && typeof uni !== 'undefined' && typeof uni.showToast === 'function') {
        try { uni.showToast({ title: msg, icon: 'none', duration: 4000 }) } catch (_) {}
      }
    },
    // 宿主把键盘焦点交回编辑器（BUG-61，侧栏「插入」之后）。聚焦 webview/iframe 容器即可：
    // 客体窗口拿回焦点且页内无焦点时，IME 覆盖层会接住键盘（zetaOfficeImeOverlay onWindowFocus），
    // Cmd+Z 由覆盖层转成引擎的 undo。
    focusEditor() {
      if (typeof this.isEditorInputActive === 'function' && !this.isEditorInputActive()) return
      if (this._nativeSurface) { this._nativeSurface.setActive?.(true); this._nativeSurface.focus(); return }
      if (this._awaitingActiveAck || ((this._reloading || this._pendingReload) && this.needsGuestActiveAck?.(this._activeEpoch))) {
        // The guest cannot take keys yet: give the keyboard to the host buffer; focus follows active-ack.
        const el = typeof document !== 'undefined' ? document.activeElement : null
        if (el && el !== this.webviewEl) { try { el.blur?.() } catch (_) {} }
        this._inputHandoff?.arm?.()
        return
      }
      if (typeof this.syncFrameInert === 'function') this.syncFrameInert()
      try { if (this.webviewEl && this.webviewEl.focus) this.webviewEl.focus() } catch (e) { /* ignore */ }
      try {
        if (this._transportSend) {
          const msg = this._activeEpoch
            ? { __lo: 'lo-relay', type: 'focus-editor', epoch: this._activeEpoch }
            : { __lo: 'lo-relay', type: 'focus-editor' }
          this._transportSend(msg)
        }
      } catch (e) { /* ignore */ }
    },
    // A toolbar button did its work (dev-board#3109): typing goes on in the document. A text field keeps the keyboard.
    returnFocusFromToolbar() {
      this.blurToolbarButton()
      if (this._inputHandoff?.isReplaying()) return // the replay hands the keyboard over when it ends
      // Until the editor confirms it has the keyboard, keys may still arrive here.
      if (this.focusEditorIfSafe()) this.armAfterToolbar()
    },
    blurToolbarButton() {
      const el = typeof document !== 'undefined' ? document.activeElement : null
      if (el && typeof el.closest === 'function' && el.closest('.etb') && el.closest('button, [role="button"]')) { try { el.blur() } catch (_) {} }
    },
    armAfterToolbar() {
      if (!this.canWrite || this.formatReadOnly || this._nativeSurface) return
      this._toolbarReturnAt = Date.now()
      this._inputHandoff?.arm()
    },
    isInteractiveFocusOutsideEditor(el, opts = {}) {
      if (typeof isExternalInteractiveFocus === 'function') {
        const res = isExternalInteractiveFocus(el, this.webviewEl, opts)
        if (typeof res === 'boolean') return res
      }
      if (!el || typeof document === 'undefined' || el === document.body || el === document.documentElement) return false
      if (this.webviewEl && el === this.webviewEl) return false
      if (el.isConnected === false || el.hidden === true) return false
      if (typeof el.closest === 'function' && el.closest('[hidden], [aria-hidden="true"]')) return false
      const tag = String(el.tagName || '').toUpperCase()
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || tag === 'OPTION'
        || tag === 'UNI-INPUT' || tag === 'UNI-TEXTAREA' || el.isContentEditable) return true
      if (opts.includeButtons !== false) {
        if (tag === 'BUTTON' || tag === 'A' || tag === 'SUMMARY' || tag === 'UNI-BUTTON') return true
        if (typeof el.closest === 'function' && el.closest('[role="button"], [role="menuitem"], [role="menuitemcheckbox"], [role="menuitemradio"], [role="checkbox"], [role="radio"], [role="switch"], [role="tab"], [role="slider"], [role="toolbar"], .etb, .editor-toolbar')) return true
      }
      if (typeof el.closest === 'function' && el.closest('[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"], [role="combobox"], [role="tree"], [role="treeitem"], [aria-modal="true"], .file-tree, .libre-review-overview, .awd-mask, .modal-mask, .awd-dlg-mask, .awd-dialog-mask, .awd-dialog, .as-dialog-mask, .compare-dialog-mask, .compare-dialog, .cp-mask, .dlp-card, .awdfb-mask, .chat-input, .chat-input-rich, .chat-composer, .etb-find-layer, .etb-find-box, .etb-find, .file-rename-input, .rename-input')) return true
      return false
    },
    isHostWindowFocused() {
      if (typeof document === 'undefined') return true
      if (document.visibilityState === 'hidden') return false
      if (typeof document.hasFocus === 'function') {
        const hasOwnOverride = Object.prototype.hasOwnProperty.call(document, 'hasFocus')
        if (document.visibilityState !== 'prerender' || hasOwnOverride) {
          return !!document.hasFocus()
        }
      }
      return true
    },
    isHostFrameFocused() {
      if (typeof document === 'undefined' || !this.webviewEl) return true
      return document.activeElement === this.webviewEl
    },
    stopFocusRetry() {
      clearTimeout(this._focusRetryTimer)
      this._focusRetryTimer = null
    },
    scheduleFocusRetry(epoch) {
      if (this._backendHealthDisposed || !epoch || epoch !== this._activeEpoch) return
      if (this._focusRetryTimer) return
      // Not answered yet, or a replay is running: the handoff gives the keyboard over when it is done. Retrying
      // meanwhile cannot succeed, and on a busy computer the used-up budget dropped the keys still waiting (dev-board#3089).
      if (this._awaitingActiveAck || this._inputHandoff?.isReplaying?.()) return
      const activeEl = typeof document !== 'undefined' ? document.activeElement : null
      if (this.isInteractiveFocusOutsideEditor(activeEl, { respectSiblingFrame: true })) return
      if (!this.isHostWindowFocused()) return
      const count = this._focusRetryCount || 0
      if (count >= 3) {
        // Bounded retry budget exhausted: keep handoff armed so later keys on host BODY still trigger
        // delivery/recovery instead of dropping silently; alert only if queued keys remain undelivered.
        this._focusRetryExhaustedEpoch = epoch
        if (this._inputHandoff && this._inputHandoff.pendingCount() > 0) {
          this._inputHandoff.failAndDrop('needsFocus', { keepArmed: true })
        }
        return
      }
      const delays = [50, 120, 200]
      const delay = delays[count] || 200
      this._focusRetryCount = count + 1
      this._focusRetryTimer = setTimeout(() => {
        this._focusRetryTimer = null
        if (this._backendHealthDisposed || this._activeEpoch !== epoch) return
        if (!this.isEditorInputActive() || this.paneFocused === false || !this.ready || this.loadingOverlayVisible || this.docLoadFailed) return
        const curEl = typeof document !== 'undefined' ? document.activeElement : null
        if (this.isInteractiveFocusOutsideEditor(curEl, { respectSiblingFrame: true })) return
        if (!this.isHostWindowFocused()) return
        this.focusEditorIfSafe()
      }, delay)
    },
    focusEditorIfSafe() {
      if (this._inputHandoff?.isReplaying?.()) return false // the frame is inert; the replay hands the keyboard over when it ends
      if (!this.isEditorInputActive() || this.paneFocused === false || !this.ready || this.loadingOverlayVisible || this.docLoadFailed) return false
      const activeEl = typeof document !== 'undefined' ? document.activeElement : null
      if (this.isInteractiveFocusOutsideEditor(activeEl, { respectSiblingFrame: true })) {
        this.stopFocusRetry()
        return false
      }
      if (!this.isHostWindowFocused()) {
        this.stopFocusRetry()
        return false
      }
      this.focusEditor()
      if (this._activeEpoch && !this.isHostFrameFocused()) {
        this.scheduleFocusRetry(this._activeEpoch)
      }
      return true
    },
    handleHostPageKeyDown(event) {
      if (!event || event.defaultPrevented) return
      if (this.isEditorInputActive() && this.paneFocused !== false && this._inputHandoff && !this.isEditorOpenFailed()) {
        let target = event.target || (typeof document !== 'undefined' ? document.activeElement : null)
        // A button of the toolbar or of the notices was just clicked and the page has been too busy to give the keyboard back yet (dev-board#3109).
        const fromToolbar = !!(this.$refs?.toolbar?.isReturningFocus?.() || this.$refs?.noticeRow?.isReturningFocus?.())
        if (fromToolbar) {
          this.blurToolbarButton()
          target = document.activeElement
        }
        // Typed after a button of a notice was clicked: for the document. Space would press that button again.
        if (this._noticePressed && this.ownNotice(target) && event.key !== ' ' && Array.from(event.key || '').length === 1 && !event.ctrlKey && !event.metaKey && !event.altKey) {
          try { target.blur() } catch (_) {}
          target = document.activeElement
        }
        const external = this.isInteractiveFocusOutsideEditor(target, { respectSiblingFrame: true })
        if (this._keyCounts && !external && keyMayChangeText(event)) this._keyCounts.page()
        // Keys already waiting in the page keep arriving here after the editor has the keyboard: they never reached it.
        const queuedBefore = Date.now() - (this._toolbarReturnAt || 0) < 1000 && !!this.webviewEl && document.activeElement === this.webviewEl
        if ((fromToolbar || queuedBefore) && !external) this.armAfterToolbar()
        const editorReady = !!(this.ready && !this.loadingOverlayVisible && !this.docLoadFailed)
        // A dismissed dialog or notice hands back the same live document.
        // Let the guest order this key behind the press, even on slides where
        // activation replay would discard it for lack of a Writer bookmark.
        if (event.key === 'Tab') this._returnToDocument = null
        if (editorReady && !external && this._returnToDocument?.generation && !this._awaitingActiveAck &&
            this._returnToDocument.generation === this.inputDocumentGeneration() &&
            !this._inputHandoff.isReplaying() && this.strayCharacter(event, target)) {
          event.preventDefault()
          event.stopPropagation()
          const owner = this._returnToDocument
          if (owner.released) {
            owner.released.then(ok => {
              if (ok && this._returnToDocument === owner && owner.generation === this.inputDocumentGeneration()) this.passStrayKey(event)
              else this.notifyDroppedHandoffInput({ reason: 'notTaken', text: event.key })
            })
          } else {
            this.passStrayKey(event)
            this.focusEditorIfSafe()
          }
          return
        }
        const cap = this._inputHandoff.captureKeyEvent(event, { isExternalFocus: external, editorReady })
        if (cap.handled) {
          event.preventDefault()
          event.stopPropagation()
          this.$refs?.noticeRow?.documentInput?.({ type: 'user-input', edit: true }) // typed for the document, as if it had arrived there
          if (cap.queued && editorReady && !this._inputHandoff.isReplaying() && !this._awaitingActiveAck) {
            this.completeActivationHandoff(this._activeEpoch)
          } else if (cap.queued) {
            this.trackHandoffWait?.()
          }
          return
        }
        if (editorReady && !external && this.strayCharacter(event, target)) {
          // The keyboard was on the page around the document, with nothing there to type into (dev-board#3203).
          this.passStrayKey(event)
          this.focusEditorIfSafe()
          return
        }
      }
      this.askWhoseKey(event)
      if (event.isComposing || event.keyCode === 229) return
      if (event.key !== 'PageDown' && event.key !== 'PageUp') return
      if (event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return
      if (this.active === false || this.paneFocused === false || !this.ready || this.loadingOverlayVisible || this.docLoadFailed || !this.executor) return
      const target = event.target || (typeof document !== 'undefined' ? document.activeElement : null)
      if (this.isInteractiveFocusOutsideEditor(target, { respectSiblingFrame: true, includeButtons: false })) return
      // 不截走侧栏（文件树/对话/审阅面板/设置面板等）里的翻页键，仅接管落空在根文档或本编辑器容器内的 PageDown/PageUp
      if (target && typeof document !== 'undefined' && target !== document.body && target !== document.documentElement) {
        const root = this.$el
        const insideEditor = !!(root && typeof root.contains === 'function' && root.contains(target))
        if (!insideEditor) return
      }
      event.preventDefault()
      const name = event.key === 'PageUp' ? 'page_up' : 'page_down'
      this.focusEditor()
      Promise.resolve(this.executor.executeCommand('ui_command', { name })).catch(() => {})
    },
    // The document may have been clicked just before this key: the editor page knows, and puts the key behind that click
    // or answers input-error. Times are wall clock, the two pages have clocks of their own. After a notice was clicked
    // (no press given) it is the document's without a click on it.
    passStrayKey(event) {
      const text = Array.from(event.key).length === 1 ? event.key : ''
      if (text) this._strayAt = Date.now()
      this.handedOver(text)
      this.noteTyping(charactersOf(event), text)
      try { this._transportSend({ __lo: 'lo-relay', type: 'host-key', documentGeneration: this.inputDocumentGeneration(), key: event.key, text, at: eventWall(event), press: (this._returnToDocument || this._noticePressed) && !this._missedPress ? undefined : this._hostPressAt || 0 }) }
      catch (e) { this.notifyDroppedHandoffInput({ reason: 'notTaken', text }) }
    },
    // The key landed on something here that takes keys (the file list, a button, a box), perhaps because a click on the
    // document made before it has not been handled yet. Only the editor page knows of that click: it writes the key behind
    // it, or says that it was lost, or that it was meant for over here. The key itself is left alone; what is typed into
    // a box stays there and is never written into the document as well (dev-board#3203).
    askWhoseKey(event) {
      if (!this._hostPressWatch || !keyMayChangeText(event) || !this.isEditorInputActive() || this.isEditorOpenFailed()) return
      if (!this.ready || this.loadingOverlayVisible || this.docLoadFailed || !this.canWrite || this.formatReadOnly || this.presenting || this._nativeSurface) return
      const message = { __lo: 'lo-relay', type: 'host-key', documentGeneration: this.inputDocumentGeneration(), ask: this._askSeq = (this._askSeq || 0) + 1, at: eventWall(event), ...this._hostPressWatch.times() }
      const plain = !event.isComposing && event.keyCode !== 229 && !event.ctrlKey && !event.metaKey && !event.altKey
      const text = plain && Array.from(event.key).length === 1 ? event.key : ''
      const asked = this._askedKeys ||= new Map()
      asked.set(message.ask, { text, characters: charactersOf(event), box: false })
      if (event.key === 'Tab') { this._missedPress = null; this._noticePressed = false } // the keyboard goes where the user takes it
      const missed = this._missedPress
      setTimeout(() => { // by then it is known whether the control did something with it
        const mine = asked.get(message.ask)
        if (!mine) return
        const { box, secret, used } = keyAtControl(event)
        if (secret) mine.text = ''
        mine.box = message.box = box
        if (plain && !box && !used && (text || /^(Enter|Backspace|Delete)$/.test(event.key))) { Object.assign(message, { key: event.key, text }); mine.missed = !!missed && !missed.getClientRects().length }
        try { this._transportSend(message) } catch (e) { asked.delete(message.ask) }
      }, 0)
    },
    keysAskedAbout() { return !!this._askedKeys && [...this._askedKeys.values()].some(k => !k.box) },
    onKeyOwner({ ask, written, lost, near }) {
      const key = this._askedKeys?.get(ask)
      if (!key) return
      this._askedKeys.delete(ask)
      if (near) this._keyCounts?.beside()
      if (written) { this.handedOver(key.text); this.noteTyping(key.characters, key.text) }
      else if ((lost || key.missed) && key.text) this.notifyDroppedHandoffInput({ reason: 'notTaken', text: key.text })
      else if (lost || key.missed) this.notifyKeyNotTaken()
    },
    // not over a notice that asks for a click already, or that names characters
    notifyKeyNotTaken() {
      if (this.clickToType || this.recentLostInputNotice()) return
      this.showEditNotApplied({ success: false, code: 'INPUT_NOT_TAKEN' }, { sure: true })
      this._lostInput = { msg: this.inputError, title: this.inputErrorTitle, reason: 'notTaken', epoch: this._activeEpoch || 0, text: '', at: Date.now() }
    },
    // A letter that landed here went past the input method: a phrase begun right behind it is missing its first letter.
    handedOver(text) { if (/^[a-z]$/i.test(text || '')) this._handedOver = { text, at: Date.now() } },
    phraseBegins() {
      const first = this._handedOver
      this._handedOver = null
      if (!first || Date.now() - first.at > 1500) return
      this.inputErrorTitle = this.$t('editor.notApplied.titleUnsure')
      this.inputError = this.$t('editor.notApplied.letterBeforePhrase', { text: first.text })
      this._lostInput = { msg: this.inputError, title: this.inputErrorTitle, reason: 'letterBeforePhrase', epoch: this._activeEpoch || 0, text: '', at: Date.now() }
    },
    strayCharacter(event, target) {
      if (!this.canWrite || this.formatReadOnly) return false
      if (this.presenting || this._nativeSurface || event.isComposing || event.keyCode === 229 || event.ctrlKey || event.metaKey || event.altKey) return false
      // Enter and the like may be meant for something else here: only right behind a character
      if (Array.from(event.key || '').length !== 1 && !(/^(Enter|Backspace|Delete)$/.test(event.key) && Date.now() - (this._strayAt || 0) < 1000)) return false
      return !target || target === document.body || target === document.documentElement || target === this.webviewEl || !!this.$el?.contains?.(target)
    },
    // A press on the document that a dialog over it took (a click on its dark part closes it): the document never hears of
    // it, and the caret is not where the user thinks. Until the document or a control is pressed nothing typed is written
    // at the old place, and the user is told. Menus let the press through instead (outsidePress.js).
    noteMissedPress(event) {
      if (!this._onDocumentPage) return
      if (pressMissedDocument(event, this._onDocumentPage)) this._missedPress = event.target
      else if (this._missedPress && this.isControl(event.target)) this._missedPress = null
      else return
      try { this._transportSend?.({ __lo: 'lo-relay', type: 'press-missed', documentGeneration: this.inputDocumentGeneration(), at: this._missedPress ? this._hostPressAt : 0 }) } catch (e) { /* the frame is gone */ }
    },
    ownNotice(el) { return onNotice(el) && !!this.$el?.contains?.(el) },
    isControl(el) {
      return this.isInteractiveFocusOutsideEditor(el, { checkModal: false }) || getComputedStyle(el).cursor === 'pointer'
    },
    // The document's frame covers its box, so a press that lands on the box itself went past the document.
    handleHostPagePointerDown(event) {
      // Keep both letters on the guest input queue when dismissing the
      // message with the pointer. A keyboard-activated button still gets focus.
      const notice = event?.button === 0 && this.ownNotice(event.target)
      if (notice && this.webviewEl && document.activeElement === this.webviewEl &&
          event.target.closest?.('.libre-not-applied button, .libre-not-applied uni-button')) event.preventDefault()
      this._returnToDocument = notice ? { generation: this.inputDocumentGeneration() } : null
      if (event && event.button === 0 && !(this._noticePressed = notice)) { this._hostPressAt = eventWall(event); this.noteMissedPress(event) }
      if (!event || event.button !== 0 || this._nativeSurface || !this.isEditorInputActive()) return
      if (!this.ready || this.loadingOverlayVisible || this.docLoadFailed || !this.webviewEl) return
      const box = this.webviewEl.parentElement
      if (!box || (event.target !== box && event.target !== box.parentElement)) return
      this.syncFrameInert()
      this.notifyClickLost()
      setTimeout(() => this.focusEditorIfSafe(), 0)
    },
    notifyClickLost() {
      if (this.clickToType || this.recentLostInputNotice()) return // it already asks for a click
      this.inputErrorTitle = this.$t('editor.notApplied.clickLostTitle')
      this.inputError = this.$t('editor.notApplied.clickLost')
    },
    // Written before a click that was made first, and it could not be taken back.
    notifyTypedEarly(text) {
      this._typedText = ''
      // Keep the two outcomes distinct even when the rest of the word is refused immediately.
      const epoch = this._activeEpoch || 0
      const lost = this.recentLostInputNotice() && this._lostInput
      const dropped = lost && lost.epoch === epoch && lost.reason === 'notTaken' ? lost.text : ''
      const early = this.$t('editor.notApplied.typedEarly', { text: String(text || '').trim() || '…' })
      this.inputErrorTitle = this.$t('editor.notApplied.titleUnsure')
      this.inputError = dropped ? early + ' ' + this.$t('editor.notApplied.inputNotTaken', { text: dropped.trim() || '␣' }) : early
      this._lostInput = { msg: this.inputError, title: this.inputErrorTitle, reason: 'notTaken', early, epoch, text: dropped, at: Date.now() }
    },
    // The engine wrote part of what was typed and lost the rest (dev-board#3203).
    notifyTypedShort({ typed, missing, text }) {
      this._typedText = ''
      this.inputErrorTitle = this.$t('editor.notApplied.titleUnsure')
      this.inputError = this.$t('editor.notApplied.typedShort', { typed: Number(typed) || 0, missing: Number(missing) || 0, text: String(text || '').trim() || '…' })
      this._lostInput = { msg: this.inputError, title: this.inputErrorTitle, reason: 'typedShort', epoch: this._activeEpoch || 0, text: '', at: Date.now() }
    },
    isAssignmentDraftOrigin() {
      const raw = this.file && this.file.metaJson
      if (typeof raw !== 'string' || !raw.includes('assignment')) return false
      try {
        const parsed = JSON.parse(raw)
        return parsed && parsed.origin === 'assignment'
      } catch (e) {
        return false
      }
    },
    shouldSuppressInlineReviewBall() {
      return !!(this.assignmentDraftActive || (!this.editedThisSession && !this.dirty && this.isAssignmentDraftOrigin()))
    },
    onAssignmentDraftState(state) {
      const next = !!(state && state.active)
      if (this.assignmentDraftActive === next) return
      this.assignmentDraftActive = next
      this._inlineReviewHost?.setBallSuppressed?.(this.shouldSuppressInlineReviewBall())
    },
    // 段落面板「交给 AI 调整格式」：拼一句带文件名与需求的话，交给工作台发进 AI 对话
    // （project-overview 订阅 awd:ai-prompt → resolveChatInterface → sendExternalPrompt，
    // 与插件一键动作同一条路）。AI 用 doc_set_paragraph_format 等工具落地，改动走修订。
    onToolbarAiFormat(payload) {
      const prompt = buildAiFormatPrompt({
        fileName: this.file && this.file.name,
        requirement: payload && payload.requirement,
        scope: payload && payload.scope,
      }, (k, v) => this.$t(k, v))
      uni.$emit(AI_PROMPT_EVENT, { prompt, fileId: this.file && this.file.id })
    },
    // 右键菜单「AI 修订选中内容…」（dev-board#1430）：带上选区原文与修订意见发进 AI 对话。
    onWritingRevise(payload) {
      const selectedText = String((payload && payload.text) || '').trim()
      const instruction = String((payload && payload.instruction) || '').trim()
      if (!selectedText || !instruction) return
      const prompt = buildAiSelectionRevisePrompt({
        fileName: this.file && this.file.name,
        selectedText,
        instruction,
      }, (k, v) => this.$t(k, v))
      if (!prompt) return
      uni.$emit(AI_PROMPT_EVENT, {
        prompt,
        fileId: this.file && this.file.id,
        selectionText: selectedText,
      })
    },
    menuOpenFind() {
      const tb = this.$refs.toolbar
      if (tb && !tb.findOpen) return tb.toggleFind()
    },
    // BUG-30：菜单栏「编辑 > 撤销/重做」薄转发到工具栏已有的方法——跟工具栏
    // 撤销按钮点的是同一行代码（tb.run('undo')/tb.run('redo') → .uno:Undo/
    // Redo），不是另起一套。
    menuUndo() {
      if (this._inputHandoff && (this._inputHandoff.pendingCount() > 0 || this._inputHandoff.isReplaying())) {
        this._inputHandoff.enqueueCommand({ type: 'undo', label: '' })
        if (this.ready && !this.loadingOverlayVisible && !this.docLoadFailed && !this._inputHandoff.isReplaying()) {
          this.completeActivationHandoff(this._activeEpoch)
        }
        return null
      }
      const tb = this.$refs.toolbar
      return tb ? tb.run('undo') : null
    },
    menuRedo() {
      if (this._inputHandoff && (this._inputHandoff.pendingCount() > 0 || this._inputHandoff.isReplaying())) {
        this._inputHandoff.enqueueCommand({ type: 'redo', label: '' })
        if (this.ready && !this.loadingOverlayVisible && !this.docLoadFailed && !this._inputHandoff.isReplaying()) {
          this.completeActivationHandoff(this._activeEpoch)
        }
        return null
      }
      const tb = this.$refs.toolbar
      return tb ? tb.run('redo') : null
    },
    /**
     * 插入批注。批注表单长在工具栏「插入」下拉里，所以要先把下拉打开再进表单，
     * 否则 startComment() 只是改了个不可见的状态 = 点了没反应。
     * 没选中文字时引擎不接受批注，这里把原因回给调用方去提示，别静默吞掉。
     */
    menuInsertComment() {
      const tb = this.$refs.toolbar
      if (!tb) return { ok: false, reason: 'not-ready' }
      if (tb.noSelection) return { ok: false, reason: 'no-selection' }
      tb.capturePopPos('insert')
      tb.menu = 'insert'
      if (tb.insertMode !== 'comment') tb.startComment()
      this.$nextTick(() => {
        if (this.$refs.toolbar !== tb || tb.menu !== 'insert' || tb.insertMode !== 'comment') return
        const input = tb.$el && tb.$el.querySelector('.etb-form textarea')
        if (input) input.focus()
      })
      return { ok: true }
    },
    async runVisualReview() {
      if (this._visualReviewBusy || !this.ready || !this.executor || !this.file?.id || !this.canWrite) return
      this._visualReviewBusy = true
      const executor = this.executor, fileId = this.file.id
      try {
        const [{ runDocumentVisualReview }, { showDialog }, { reviewDocumentLayout }] = await Promise.all([
          import('@/composables/documentVisualReview.mjs'), import('@/utils/dialog.js'), import('@/services/api.js'),
        ])
        await runDocumentVisualReview({
          execute: (action, params) => executor.executeCommand(action, params),
          request: data => reviewDocumentLayout(this.projectId, data), dialog: showDialog,
          busy: on => on ? uni.showLoading({ title: this.$t('editor.visualReview.busy'), mask: false }) : uni.hideLoading(),
          current: () => this.ready && this.executor === executor && this.file?.id === fileId,
          t: (key, params) => this.$t('editor.visualReview.' + key, params), fileId,
        })
      } finally { this._visualReviewBusy = false }
    },
    // 原生「文件→导出为→直接导出 PDF / 导出为 PDF…」与原生工具栏 PDF 图标（dev-board#886）。
    // 引擎在 WASM 里起不来文件选择器，派发静默结束；worker 拦下这两条命令转成
    // export-pdf-request，这里取 PDF 字节走应用自己的下载链路（与脱敏复敏包同一条：
    // blob + a[download]，桌面主进程接管成「另存为」），成功失败都有提示。
    async exportPdf(options = {}) {
      const isCurrent = typeof options.isCurrent === 'function' ? options.isCurrent : () => true
      if (!isCurrent()) return false
      if (this._pdfExporting) return
      if (!this.executor || !this.ready) return
      this._pdfExporting = true
      const base = String((this.file && this.file.name) || 'document').replace(/\.[^.]+$/, '') || 'document'
      const name = base + '.pdf'
      // BUG-34：存盘对话框默认开在这份文档所在的目录，不是系统「上次用过的目录」。
      // 报的是**源文件绝对路径**，目录由主进程用平台 path.dirname 取（渲染层按 `/`
      // 截目录在 Windows 反斜杠路径上会截坏），一次性消费，见
      // desktop/main/export-download.js。浏览器态没有这座桥，跳过。
      if (host.fs && host.fs.setNextExportSource && this.file && this.file.id) {
        try {
          const r = await getFileLocalPath(this.file.id)
          const abs = r && r.data && r.data.path
          if (!isCurrent()) { this._pdfExporting = false; return false }
          if (abs) await host.fs.setNextExportSource(String(abs))
        } catch (e) { /* 拿不到就让它退回系统默认目录，不阻塞导出 */ }
      }
      if (!isCurrent()) { this._pdfExporting = false; return false }
      try { uni.showLoading({ title: this.$t('editor.pdfExporting'), mask: false }) } catch (e) { /* ignore */ }
      let res = null, reason = ''
      try { res = await this.executor.executeCommand('export_pdf', options.finalView ? { finalView: true } : {}) }
      catch (e) { reason = (e && e.message) || String(e) }
      try { uni.hideLoading() } catch (e) { /* ignore */ }
      this._pdfExporting = false
      if (!isCurrent()) return false
      // 字节经 relay 两跳结构化克隆后形态不定，同 saveDocument 的归一
      const raw = res && res.success ? res.bytes : null
      let bytes = null
      if (raw instanceof Uint8Array) bytes = raw
      else if (raw instanceof ArrayBuffer) bytes = new Uint8Array(raw)
      else if (raw && raw.buffer instanceof ArrayBuffer) bytes = new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength)
      else if (Array.isArray(raw)) bytes = new Uint8Array(raw)
      if (!bytes || !bytes.length) {
        reason = reason || (res && (res.message || res.error)) || 'empty'
        this.appendLog('PDF 导出失败 / export_pdf failed: ' + reason)
        uni.showToast({ title: this.$t('editor.pdfExportFailed', { reason }), icon: 'none' })
        return false
      }
      // 标识只在本机桌面端写；浏览器态不多传一遍
      if (host.fs && host.fs.setNextExportSource && this.file && this.file.id) {
        bytes = await labelExportedPdf(this.projectId, this.file.id, bytes)
        if (!isCurrent()) return false
      }
      const url = URL.createObjectURL(new Blob([bytes], { type: 'application/pdf' }))
      const link = document.createElement('a')
      link.href = url
      link.download = name
      // BUG-34：桌面端 click() 之后弹的是「另存为」，此刻说「已导出」太早——1.5 秒的
      // 提示在用户选目录时就没了，取消了也照样说成功。先订阅下载完成回报再 click，
      // 真存完才提示；浏览器态没有回报（null），照旧立刻提示。
      const done = watchDownloadDone(host.fs, name)
      document.body.appendChild(link); link.click(); link.remove()
      setTimeout(() => URL.revokeObjectURL(url), 60000)
      // dev-board#1967: say when pending tracked changes were laid out as the final version.
      const hidden = Number(res && res.revisionsHidden) || 0
      const covered = !!(res && res.headerPicturesUnwrapped) // dev-board#3164
      const doneTitle = (shown) => this.$t('editor.pdfExported', { name: shown }) + (hidden > 0 ? ' ' + this.$t('fileTree.pdfFinalViewNote', { n: hidden }) : '')
        + (covered ? ' ' + this.$t('editor.pdfHeaderPicturesNote') : '')
      if (!done) {
        uni.showToast({ title: doneTitle(name), icon: 'none', duration: hidden > 0 || covered ? 5000 : 1500 })
        return true
      }
      done.then((r) => {
        if (!r) return
        if (r.state === 'completed') {
          uni.showToast({ title: doneTitle(displayName(r.savePath, name)), icon: 'none', duration: hidden > 0 || covered ? 5000 : 3000 })
        } else if (r.state === 'interrupted') {
          this.appendLog('PDF 存盘中断 / download interrupted: ' + name)
          uni.showToast({ title: this.$t('editor.pdfExportFailed', { reason: r.state }), icon: 'none' })
        }
        // cancelled：用户自己关了对话框，什么都不说
      })
      return true
    },
    async onCommentRequest(msg = {}) {
      const tb = this.$refs.toolbar, executor = this.executor
      if (!this.ready || !tb || !executor || this._commentRequestPending) return
      const fileId = this.file && this.file.id, loadGen = this._loadGen
      const request = {}
      this._commentRequestPending = request
      const isCurrent = () => this.ready && this.executor === executor && this.$refs.toolbar === tb
        && (this.file && this.file.id) === fileId && this._loadGen === loadGen
      try {
        // Selection notifications are throttled; the shortcut needs the live state.
        const state = await executor.executeCommand('get_ui_state', {})
        if (!isCurrent()) return
        if (!state || state.success !== true) throw new Error('comment selection unavailable')
        if (msg.documentSeq != null && state.documentSeq !== msg.documentSeq) return
        tb.state = state
        const result = this.menuInsertComment()
        if (result.reason === 'no-selection') {
          uni.showToast({ title: this.$t('workbench.menuSelectTextFirst'), icon: 'none' })
        }
      } catch (e) {
        if (isCurrent()) uni.showToast({ title: this.$t('editor.toolbar.opFailed'), icon: 'none' })
      } finally {
        if (this._commentRequestPending === request) this._commentRequestPending = null
      }
    },
    menuClearFormatting() {
      const tb = this.$refs.toolbar
      return tb ? tb.ui('clear_formatting') : null
    },
    /**
     * 接受/拒绝全部修订。ReviewPanel 是 v-if 挂载的（面板关着就不存在），
     * 所以先把面板打开再调——顺带让用户看见改动落在哪，比默默改完更好。
     */
    async menuResolveAllRevisions(action) {
      if (!this.showsReview) return null
      if (!this.reviewOpen) {
        this.reviewOpen = true
        await this.$nextTick()
      }
      const rp = this.$refs.review
      return rp ? rp.resolveAll(action) : null
    },

    // ---- 加载进度面板 ----
    // 里程碑之间用慢速滴答填充（封顶 bootCap），避免长阶段（WASM 编译/大文档
    // 排版）看起来像卡死；真正的阶段跳变由 boot-log 里程碑驱动。
    startBootTrickle() {
      clearInterval(this._bootTimer)
      if (!this._stageChangedAt) this._stageChangedAt = Date.now()
      this._bootTimer = setInterval(() => {
        if (this.ready || this.isError) { clearInterval(this._bootTimer); return }
        if (this.bootPct < this.bootCap) this.bootPct = Math.min(this.bootCap, this.bootPct + 0.6)
        // Opening again can move from step to step (a load that timed out starts the engine once more) without any one
        // step stalling: after 30 s in all, say what is on disk and which words may be missing (dev-board#3196).
        if (this.engineLoss && !this.engineLoss.slow && Date.now() - this.engineLoss.since > 30000) this.engineLoss.slow = true
        // 同一阶段停了太久（典型是文档下载挂起）：亮出重试按钮，别让用户对着
        // 一根不动的进度条干等——超时/下载失败已有 fetchArrayBuffer 的 reject
        // 路径兜底，这里是给"没有报错、就是卡住"的情形一个出路。
        if (!this.stuck && Date.now() - this._stageChangedAt > 30000) {
          this.stuck = true
          this.logLoadEvent('doc-load-stalled')
        }
      }, 400)
    },
    bootMilestone(base, cap, stageKey) {
      if (this.ready) return
      this.bootPct = Math.max(this.bootPct, base)
      this.bootCap = Math.max(this.bootCap, cap)
      if (stageKey && stageKey !== this.bootStageKey) {
        this.bootStageKey = stageKey
        this._stageChangedAt = Date.now()
        this.stuck = false
      }
    },
    // 手动重试：引擎已就绪的话就是文档下载/装载卡住了，重新走一次装载路径
    // （与备胎过继 watch:file 那条路同形制）；引擎自己还没起来则没有可重放的
    // 下载动作，只重置计时器继续等待，30s 后按钮会再次出现。
    // 例外是 boot 已经明确失败（'boot-failed'）：等下去不会有结果，整个承载
    // 引擎的元素重建一次才是真的重试。
    //
    // dev-board#1018：load_document **已经发给引擎、结果未回**时，再追加一条只会排在挂住
    // 的那条后面（office 线程单事件循环），越点越卡——这时唯一有意义的重试是重建引擎。
    // 用户点的这一次就算作本轮的自愈：重建后若仍超时，直接落「文档无法打开」终态，
    // 不再自动重启第二次。「文档无法打开」终态上的重试同理（引擎拒收的文件重建引擎
    // 通常也没用，但那是用户明确要的，且能排除引擎自身被卡死的可能）。
    retryLoad() {
      // The model is already loaded: retry only the failed display setup,
      // never reload its bytes or alter its saving/dirty state.
      if (this.chromeInitFailed) { this.prepareInitialChrome(); return }
      this.stuck = false
      this._stageChangedAt = Date.now()
      if (!this._endpointUp && (this.statusKey === 'bootFailed' || this.engineLoss)) {
        this.remountEditor()
        return
      }
      if (this._loadInFlight || this.statusKey === STATUS_OPEN_FAILED) {
        this.logLoadEvent('doc-load-reload')
        this.appendLog('用户点击重试：装载在途/已判定无法打开 → 重建引擎 / retry: load in flight or open failed, remounting engine')
        this._loadSelfHealed = true
        this.openFailCode = ''
        this.docLoadFailed = false
        this.remountEditor()
        return
      }
      if (this._endpointUp) {
        this.appendLog('用户点击重试 / retry requested')
        this._bytesPromise = null
        this.dlLoaded = 0
        this.dlTotal = 0
        this.statusKey = this.file ? 'loadingDoc' : 'booting'
        this.bootStageKey = this.file ? 'openingDoc' : 'almostReady'
        this.bootCap = Math.max(this.bootCap, 95)
        this.startBootTrickle()
        this.finishDocLoad()
      } else {
        this.startBootTrickle()
      }
    },
    // 引擎重启：拆掉 boot 失败的那个 webview/iframe，重新走一遍 mounted 里的
    // 建元素流程。文档字节的预取结果仍然有效（失败的是引擎不是下载），留着。
    async remountEditor() {
      if (this._documentOpened) this.abandonHandoffForReload?.()
      else this.keepHandoffForFirstOpen?.()
      const native = this._nativeSurface
      this._nativeSurface = null
      const nativeClosed = native?.dispose()
      if (this._writingHost) { this._writingHost.destroy(); this._writingHost = null }
      if (this._inlineReviewHost) { this._inlineReviewHost.destroy(); this._inlineReviewHost = null }
      this.inlineReviewState = null
      this.appendLog('用户点击重试（重启引擎）/ retry requested (engine remount)')
      // 让在途的装载链路作废（dev-board#1018）：旧 executor 被 dispose 后，它那条
      // load_document 会立即以已释放结果结束——若世代号还对得上，它会在新引擎
      // boot 期间把状态落成失败、把 ready 连同一个已经不存在的 executor 发出去。
      // 新引擎就绪后 onEndpointReady → finishDocLoad 起新世代，自愈判定归新链路。
      this._docLoadSeq = (this._docLoadSeq || 0) + 1
      this._loadInFlight = null
      this.activateDocumentGeneration?.(null)
      try { if (this._eventUnsub) this._eventUnsub() } catch (e) { /* ignore */ }
      this._eventUnsub = null
      this._transportSend = null
      this._coverRightSent = undefined
      try { if (this.executor && typeof this.executor.dispose === 'function') this.executor.dispose() } catch (e) { /* ignore */ }
      this.executor = null
      try { if (this.webviewEl && this.webviewEl.remove) this.webviewEl.remove() } catch (e) { /* ignore */ }
      this.webviewEl = null
      this.bootFailReason = ''
      // 承载引擎的元素刚被拆掉：endpoint 与 ready 都不再成立。旧的唯一调用方
      // （boot 失败后的重试）本来这两位就是 false，写在这里对它是恒等操作；
      // 崩溃自愈与 relay 超时自愈则必须靠它把加载面板重新亮出来。
      this._endpointUp = false
      this._imeComposing = false // the guest that was composing is gone; its compositionend never comes (finding 7)
      // dev-board#2825: so is the cell it was editing; the new worker counts documents from 0 again
      this.calcCellEditing = false
      this._calcCellEditLive = false
      this._calcDocSeq = null
      this.ready = false
      this.chromeInitialized = false
      this.chromeInitFailed = false
      this.statusKey = 'booting'
      this.bootPct = 3
      this.bootCap = 12
      this.bootStageKey = 'engineStarting'
      this._stageChangedAt = Date.now()
      this.startBootTrickle()
      try {
        await nativeClosed
        const info = await host.zetaoffice.getEditor({ name: this.file?.name || this.file?.fileName, size: this.file?.fileSize, readOnly: !this.canWrite, empty: !this.file?.fileSize })
        await this.mountEditor(info)
      } catch (e) {
        if (this.reopenOnceMore('init failed')) return
        this.statusKey = 'initFailed'
        if (this.engineLoss) this.stuck = true // say what is on disk and offer the retry
        this.appendLog('init failed: ' + (e && e.message ? e.message : e))
      }
    },
    // 注意：这里匹配的是引擎 boot-log 的原始消息（含中文），是引擎侧判据，
    // 不随界面语言变化——匹配串一个字都不能动。
    onBootLog(m) {
      if (!m) return
      if (m.indexOf('CJK font fetched') !== -1) this.bootMilestone(15, 30, 'cjkFonts')
      else if (m.indexOf('soffice.js loaded') !== -1) this.bootMilestone(32, 55, 'layoutEngine')
      else if (m.indexOf('thread port ready') !== -1) this.bootMilestone(58, 70, 'docService')
      else if (m.indexOf('空白文档就绪') !== -1 || m.indexOf('UI ready') !== -1) {
        this.bootMilestone(72, 85, this.file ? 'openingDoc' : 'almostReady')
      } else if (m.indexOf('load_document: 已加载真实文档') !== -1) {
        this.bootMilestone(96, 99, 'rendering')
      }
    },
    // 客体页 boot 失败（引擎/字体拉不下来、跨源隔离缺失…）。没有这条信号时
    // 'ready' 永远不来，进度条会一直空转——这里落成一个明确的失败态。
    // 引擎已经就绪之后到达的（.catch 也兜 then 体里的异常）一概不理会：
    // 已经能编辑的实例不该被推回失败态。
    onBootFailed(reason, resource = false) {
      if (this._endpointUp || this.ready) return
      if (this.reopenOnceMore('boot failed: ' + reason)) return
      this.bootFailReason = reason
      this.bootFailResource = resource
      this.statusKey = 'bootFailed'
      clearInterval(this._bootTimer)
      // 失败态下重试按钮就是唯一出路，不必再等 30s 的 stuck 判据
      this.stuck = true
      this.appendLog('boot failed: ' + reason)
    },
    // 浏览器没有 WebGL（dev-board#2491）：客体页没有启动引擎（引擎只经 WebGL 画画，没有它
    // Word 是空白画布、PPT 一编辑就崩）。重试没有意义（要用户去开硬件加速），所以是终态：
    // 有只读预览就显示预览，顶上一行说明；保存闸落下，任何路径都不许写回用户的文件。
    onNoWebGL() {
      if (this._endpointUp || this.ready) return
      this.noWebGL = true
      this.docLoadFailed = true
      this.statusKey = 'noWebGLFailed'
      clearInterval(this._bootTimer)
      this.stuck = false
      this.bootFailReason = ''
      this.appendLog('no WebGL: engine not started (' + EDITOR_NO_WEBGL + ')')
      this.showNoWebGLPreview()
    },
    async showNoWebGLPreview() {
      if (!this.file) return
      const fileId = this.file.id
      try {
        const buf = this._bytesPromise ? await this._bytesPromise : null
        if (buf && buf.byteLength && fileId === this.file?.id) await this.tryDocxPreview(buf, true)
      } catch (e) { /* 预览渲染失败：显示说明卡片 */ }
      if (fileId === this.file?.id) this.noWebGLPreviewDone = true
    },
    appendLog(m) {
      // Mirror to devtools so the product variant (overlay hidden) stays diagnosable.
      console.log('[libre-editor]', m)
      this.log = (this.log + m + '\n').split('\n').slice(-200).join('\n')
    },
    async syncNativeWritePermission() {
      const surface = this._nativeSurface
      if (!surface) return
      const request = this._nativePermissionSync = (this._nativePermissionSync || 0) + 1
      try {
        // setReadOnly closes its input latch synchronously, even while the
        // native model is still loading; a grant waits for a fresh view receipt.
        await surface.setReadOnly(this.canWrite !== true)
      } catch (error) {
        if (surface === this._nativeSurface && request === this._nativePermissionSync) {
          this.appendLog('native permission update failed: ' + (error.message || String(error)))
        }
      }
    },
    // 按宿主给出的容器类型挂编辑器：桌面壳是 Electron <webview>（隔离分区 +
    // preload），Web 服务器版是同源 <iframe>。两者之外的一切——relay 协议、
    // executor 契约、worker、自动保存链路——完全共用。
    async mountEditor(info) {
      const mountEl = document.getElementById(this.hostId)
      this._initialDocument = this.file?.fileSize > 0
      if (info.kind === 'native' && (!mountEl || this._backendHealthDisposed)) {
        await host.zetaoffice.nativeClose(info.sessionId)
        return
      }
      if (!mountEl) { this.appendLog('host element missing'); return }
      if (info.kind === 'native') {
        let createNativeOfficeSurface
        try { ({ createNativeOfficeSurface } = await import('@/composables/nativeOfficeSurface.js')) }
        catch (error) { await host.zetaoffice.nativeClose(info.sessionId); throw error }
        if (this._backendHealthDisposed) { await host.zetaoffice.nativeClose(info.sessionId); return }
        const surface = createNativeOfficeSurface({ api: host.zetaoffice, info,
          reviewBall: this.$i18n.getLocaleMessage(this.$i18n.locale)?.editor?.reviewBall })
        this._nativeSurface = surface
        this.syncNativeWritePermission()
        surface.element.style.width = '100%'
        surface.element.style.height = '100%'
        mountEl.appendChild(surface.element)
        this.webviewEl = surface.element
        this.syncFrameInert?.()
        surface.setActive?.(typeof this.isEditorInputActive === 'function' ? this.isEditorInputActive() : (this.active !== false && this.file !== null))
        this.subscribeHostEvents(surface.transport)
        this.wireExecutor(surface.transport, 'native editor mounted')
        surface.start()
        return
      }
      // 深浅主题初值随 URL 进客体页（editor.html 据此防白闪）；后续切换走
      // pushTheme 的 lo-relay 推送
      try {
        if (info && info.url) {
          const initialActive = typeof this.isEditorInputActive === 'function' ? this.isEditorInputActive() : (this.active !== false && this.file !== null)
          info = Object.assign({}, info, {
            url: info.url + (info.url.indexOf('?') >= 0 ? '&' : '?') + 'theme=' + getResolvedTheme()
              // A cold nonempty file can be the first model; spares and new files still boot blank.
              + (this._initialDocument ? '&initialDocument=1' : '')
              + '&active=' + (initialActive ? '1' : '0')
          })
        }
      } catch (e) { /* ignore */ }
      const el = info.kind === 'iframe' ? this.createIframe(info) : this.createWebview(info)
      el.style.width = '100%'
      el.style.height = '100%'
      el.style.border = '0'
      el.style.background = 'var(--awd-canvas)'
      mountEl.appendChild(el)
      this.webviewEl = el
      this.syncFrameInert?.()
    },
    createWebview(info) {
      const wv = document.createElement('webview')
      wv.setAttribute('partition', info.partition)
      if (info.preload) wv.setAttribute('preload', info.preload)
      // contextIsolation ON (the preload uses contextBridge), nodeIntegration OFF.
      // backgroundThrottling=no（dev-board#539）：guest 一旦被 Chromium 判为
      // 不可见/失焦，定时器降到 1/min、rAF 停摆，LOWA 的 Emscripten/Qt 事件
      // 循环跟着冻住——久置回来打开文档就撞 relay 的 180s 墙钟预算，画布上留
      // 一个 boot 出来的空白原型 + 红胶囊「文档加载失败」。这里的引擎是**计算
      // 进程**不是页面，节流对它只有害处。
      wv.setAttribute('webpreferences', 'contextIsolation=yes,nodeIntegration=no,backgroundThrottling=no')
      const transport = webviewTransport(wv)
      // 事件订阅必须在建元素时就挂上，绝不能推迟到 dom-ready：boot-log 里程碑
      // 从引擎启动第一刻就在发，modified 是自动保存的唯一触发信号——晚挂一步
      // 就会丢掉开头那些消息（丢 modified = 用户的编辑不落盘）。
      this.subscribeHostEvents(transport)
      // dom-ready 只说明 webview 渲染进程起来了；命令通道在此接（此前 send 无处可去）。
      wv.addEventListener('dom-ready', () => {
        if (this.executor) return // dom-ready 可能因页内导航重复触发
        this.wireExecutor(transport, 'webview dom-ready')
      })
      wv.addEventListener('did-fail-load', (e) => this.appendLog('did-fail-load: ' + (e.errorDescription || e.errorCode)))
      // 渲染进程没了（久置被系统回收 / OOM / 崩溃）：此前全仓没有任何处理，
      // 表现就是「界面还在，命令全部石沉大海」——下一次装载撞 180s 超时，
      // 用户看到空白页。这里立刻重启引擎并重装当前文档。
      wv.addEventListener('render-process-gone', (e) => {
        if (this.webviewEl !== wv) return // a late signal from the one already replaced
        const d = (e && e.details) || {}
        this.onGuestProcessGone(String(d.reason || (e && e.reason) || 'unknown'))
      })
      // 卡住但没死：只记日志——引擎在跑大文档排版时本来就会长时间不响应，
      // 一律重启会把正常的重活当成故障杀掉。
      wv.addEventListener('unresponsive', () => this.appendLog('webview unresponsive（引擎线程忙或卡住，未做处置）'))
      wv.addEventListener('console-message', (e) => { if (e.level >= 2) this.appendLog('[webview] ' + e.message) })
      wv.setAttribute('src', info.url)
      return wv
    },
    createIframe(info) {
      const fr = document.createElement('iframe')
      // 同源 iframe：LOWA 要 SharedArrayBuffer，跨源隔离由站点级 COOP/COEP 提供
      // （deploy/web/nginx.conf.example），不是靠 iframe 属性。这里不能加 sandbox
      // ——沙箱会掐掉 SharedArrayBuffer 与 Worker，引擎起不来。
      fr.setAttribute('allow', 'clipboard-read; clipboard-write')
      // <iframe> 没有 dom-ready；订阅的是 window 的 message 事件，建元素时就能
      // 全部挂上（比 webview 更早更稳），命令通道也不必等。
      const transport = iframeTransport(fr)
      this.subscribeHostEvents(transport)
      this.wireExecutor(transport, 'iframe mounted')
      fr.addEventListener('error', () => this.appendLog('iframe load error: ' + info.url))
      fr.src = info.url
      return fr
    },
    // 事件通道：与命令共用同一个传输，另挂一个订阅者。
    // (#79) 文档超链接点击由页面侧转成 {type:'open-url'}；modified 驱动自动保存；
    // boot-log 推进加载进度面板。
    subscribeHostEvents(transport) {
      this._eventUnsub = transport.subscribe((msg) => {
        if (!msg || msg.__lo !== 'lo-relay') return
        this.$refs?.noticeRow?.documentInput(msg)
        const lostNotice = this.recentLostInputNotice()
        if (msg.type === 'inline-review-request') {
          if (msg.action === 'autocomplete') {
            if (msg.session === this._inlineReviewHost?.session && typeof msg.data?.enabled === 'boolean') {
              this.setAutocompleteEnabled(msg.data.enabled, msg.data.writingSession)
            }
          } else if (this._inlineReviewHost) this._inlineReviewHost.handle(msg)
        } else if (msg.type === 'semantic-writing-state') {
          // 有据续写面板的可用/开合回报（dev-board#748）。工具栏按钮的显隐与按下态只认它。
          this.semanticWritingAvailable = !!msg.available
          this.semanticWritingOpen = !!msg.open
        } else if (msg.type === 'writing-assistance-state') {
          // 自动补全设置面板的可用/开合回报（dev-board#755）。
          this.writingAssistanceAvailable = !!msg.available
          this.writingAssistanceOpen = !!msg.open
        } else if (msg.type === 'writing-request') {
          if (this._writingHost) this._writingHost.handle(msg)
        } else if (msg.type === 'open-url' && msg.url) {
          this.$emit('open-url', { url: String(msg.url), target: msg.target || null,
            fileId: this.file && this.file.id, meta: this.withHostPoint(msg.meta) })
        } else if (msg.type === 'input-recovery') {
          this.recordOfficeInput(msg.event)
        } else if (msg.type === 'save-request') {
          // Cmd/Ctrl+S（WASM 覆盖层与原生输入同一条）：与「重试保存」同一路径，退避等待或暂停中也立即保存。
          // An explicit save commits an Excel cell still being typed into, the way Enter does (dev-board#2825).
          this.retrySave({ commitCell: true })
        } else if (msg.type === 'tab-cycle') {
          // Ctrl+Alt+←/→ (Cmd+Option on mac) typed in the document body: the same command as the Go menu item
          // (dev-board#3089); only the shown document's editor may switch tabs
          if (this.active !== false) {
            Promise.resolve(runCommandById(Number(msg.step) < 0 ? 'go.prevTab' : 'go.nextTab')).catch(() => {})
          }
        } else if (msg.type === 'cell-edit') {
          // dev-board#2825: a Calc cell holds typed input the model does not have yet (Calc reports no change then, so
          // an autosave has nothing to save): never "saved" while it does
          // A report from a document this editor has since replaced is dropped (seqs only grow within one worker; a
          // report without a seq, or one from a newer load still in flight, is taken)
          const staleDoc = typeof msg.documentSeq === 'number' && typeof this._calcDocSeq === 'number' && msg.documentSeq < this._calcDocSeq
          if (this.docKind === 'calc' && this.ready && !staleDoc) {
            this._calcCellEditLive = msg.editing === true
            this.calcCellEditing = this._calcCellEditLive
            if (msg.editing) this._typedText = ''
          }
        } else if (msg.type === 'review-changed' && this._nativeSurface) {
          const owner = this._nativeSurface
          clearTimeout(this._reviewRefreshTimer)
          this._reviewRefreshTimer = setTimeout(() => {
            if (this._nativeSurface === owner && this.reviewOpen) this.reviewRefreshKey++
          }, 1000)
        } else if (msg.type === 'active-ack') {
          if (msg.active && msg.epoch === this._activeEpoch && this.isEditorInputActive()) {
            this._guestActiveAckedEpoch = msg.epoch
            this._awaitingActiveAck = false
            this.stopHandoffWait()
            clearTimeout(this._activeAckTimer)
            this._activeAckTimer = null
            if (this.ready && !this.loadingOverlayVisible && !this.docLoadFailed) {
              const hasPending = !!(this._inputHandoff && this._inputHandoff.pendingCount() > 0)
              if (this._handoffCompletedEpoch !== msg.epoch || hasPending) {
                this.completeActivationHandoff(msg.epoch)
              }
            }
          }
        } else if (msg.type === 'focus-ack') {
          if (msg.active && msg.epoch === this._activeEpoch) {
            if (msg.subControlFocused) {
              this.stopFocusRetry()
              this._inputHandoff?.markGuestFocused(msg.epoch)
              return
            }
            const activeEl = typeof document !== 'undefined' ? document.activeElement : null
            if (this.isInteractiveFocusOutsideEditor(activeEl, { respectSiblingFrame: true })) {
              this.stopFocusRetry()
              return
            }
            if (msg.focused && this.isHostFrameFocused()) {
              this.stopFocusRetry()
              this._inputHandoff?.noteEditorFocused?.(this.webviewEl, () => this.isEditorInputActive())
              this._inputHandoff?.markGuestFocused(msg.epoch)
              return
            }
            if (!this.isHostWindowFocused()) {
              this.stopFocusRetry()
              return
            }
            if (this.isEditorInputActive() && this.paneFocused !== false && this.ready && !this.loadingOverlayVisible) {
              // Either guest did not obtain focus (document.hasFocus() / overlay activeElement) or host
              // webview.focus() did not take effect yet: keep handoff armed and retry with bounded budget.
              this.scheduleFocusRetry(msg.epoch)
            }
          }
        } else if (msg.type === 'guest-focused') {
          if (this.isEditorInputActive() && this.webviewEl) {
            this._inputHandoff?.noteEditorFocused?.(this.webviewEl, () => this.isEditorInputActive())
            if (typeof document !== 'undefined' && document.activeElement && document.activeElement !== this.webviewEl) {
              const tag = String(document.activeElement.tagName || '').toUpperCase()
              if (tag === 'IFRAME') {
                try {
                  if (this.webviewEl.contentDocument?.hasFocus?.()) this.webviewEl.focus?.()
                } catch (_) {}
              }
            }
          }
        } else if (msg.type === 'active-recovered') {
          if (this.isEditorInputActive()) {
            this._inputHandoff?.noteEditorFocused?.(this.webviewEl, () => this.isEditorInputActive())
            // The user clicked into a guest that had not answered yet: the caret moved, so keys typed before
            // the click must not land there. Report them.
            if (this._awaitingActiveAck && !this._inputHandoff?.isReplaying()) this._inputHandoff?.failAndDrop('failed')
            // The guest takes keys now: stop waiting, or 5 s later it would be reported as unresponsive.
            this._awaitingActiveAck = false
            this.stopHandoffWait()
            clearTimeout(this._activeAckTimer)
            this._activeAckTimer = null
            this._guestActiveAckedEpoch = this._activeEpoch
            this._inputHandoff?.markGuestFocused(this._activeEpoch)
          }
        } else if (msg.type === 'stale-input') {
          if (msg.documentGeneration && msg.documentGeneration !== this._documentGeneration) return
          this._typedText = ''
          this.notifyDroppedHandoffInput({ reason: msg.late ? 'notTaken' : 'stale', text: msg.text || '' })
        } else if (msg.type === 'composition-aborted') {
          if (msg.documentGeneration && msg.documentGeneration !== this._documentGeneration) return
          this.notifyDroppedHandoffInput({ reason: 'compositionAborted', text: msg.text || '' })
        } else if (msg.type === 'user-input') {
          this._keysUnseen = false
          if (msg.edit) { this.noteTyping(msg.characters, msg.text); this._keyCounts?.editor() }
          this._engineWatch?.gave()
          if (!this.isEditorInputActive()) return
          this._userInputSeq = (this._userInputSeq || 0) + 1 // every real input, including those inside the activity throttle
          if (msg.moved) this.viewPositionMoved()
          if (this._inputHandoff && this._inputHandoff.pendingCount() === 0 && !this._inputHandoff.isReplaying()) {
            this._inputHandoff.markGuestFocused(this._activeEpoch)
          }
        } else if (msg.type === 'interaction') {
          this._lastInteractionAt = Date.now()
          this.announceDocActivity()
          // C5：律师第一次点进这份文档（通常紧接着就要改字）——让工作台趁这一刻联网核对一次
          // 团队案件库，别让他在过时的稿子上动手。每次打开一份文件只发一次。
          if (!this._interactionAnnounced) {
            this._interactionAnnounced = true
            uni.$emit('awd:doc-interaction', { fileId: this.file && this.file.id })
          }
        } else if (msg.type === 'pointer') {
          if (msg.down) { this._returnToDocument = null; this._pointerDownAt = Date.now(); this._missedPress = null; documentPressed(this._onDocumentPage) }
          else this._pointerUpAt = Date.now()
        } else if (msg.type === 'input-held') {
          this.clickToType = msg.held === true
        } else if (msg.type === 'check-press') {
          // Announce the pre-armed mask protocol, never attest to an unseen pointer event.
          const generation = this.inputDocumentGeneration()
          if (generation && msg.documentGeneration === generation && this._onDocumentPage?.protect && documentUncovered(this._onDocumentPage))
            this._transportSend({ __lo: 'lo-relay', type: 'mask-managed', documentGeneration: generation, ask: msg.ask, keyAt: msg.keyAt })
        } else if (msg.type === 'host-key-owner') {
          this.onKeyOwner(msg)
        } else if (msg.type === 'input-waiting') {
          if (msg.documentGeneration && msg.documentGeneration !== this._documentGeneration) return
          this._inputWaiting = msg
        } else if (msg.type === 'click-lost') {
          this.notifyClickLost()
        } else if (msg.type === 'typed-early') {
          this.notifyTypedEarly(msg.text)
        } else if (msg.type === 'typed-short') {
          this.notifyTypedShort(msg)
        } else if (msg.type === 'input-error') {
          if (msg.documentGeneration && msg.documentGeneration !== this._documentGeneration) return
          this._typedText = ''
          if (msg.code === 'INPUT_NOT_TAKEN' && !msg.text && this.clickToType) return // the notice already asks for a click
          if (msg.code === 'INPUT_NOT_TAKEN' && msg.text) this.notifyDroppedHandoffInput({ reason: 'notTaken', text: msg.text })
          else if (msg.code !== 'INPUT_NOT_TAKEN' || !this.recentLostInputNotice()) { // not over the one naming characters
            this.showEditNotApplied(msg, { sure: msg.refused === true })
            if (msg.code === 'INPUT_NOT_TAKEN') this._lostInput = { msg: this.inputError, title: this.inputErrorTitle, reason: 'notTaken', epoch: this._activeEpoch || 0, text: '', at: Date.now() }
          }
        } else if (msg.type === 'modified' || msg.type === 'input-committed') {
          // 之前某个键「等待编辑器结果超时」，但引擎又报改动落地了：那条提示已经过时（R3）
          // input-committed：输入法上屏成功（不节流）。PPT 的上屏走原生按键，引擎不报 modified，
          // 而 modified 的中继有 500ms 前沿节流，这里不能只等它（0.98.1）。
          if (this.inputError) this.inputError = ''
          this._typedText = ''
          this.typingUnsure = false
          if (lostNotice) this.inputError = lostNotice
          // the cell being typed into was committed (Enter, another cell): the hint no longer applies, unless the engine
          // still reports a cell being typed into (dev-board#2825); an IME text commit alone does not commit the cell
          if (msg.type === 'modified' && this.calcCellEditing && !this._calcCellEditLive) this.calcCellEditing = false
          this._engineWatch?.heard()
          this.announceDocActivity()
          this.onDocModified()
        } else if (msg.type === 'changes-withdrawn') {
          announceAiChangesWithdrawn()
        } else if (msg.type === 'undo-refused') {
          uni.showToast({ title: this.$t('editor.undoRefused'), icon: 'none', duration: 4000 })
        } else if (msg.type === 'structure-changed') {
          if (this.ready && this.docKind === 'impress' && msg.documentSeq != null
              && msg.documentSeq === this.$refs.toolbar?.state?.documentSeq) this.navigationStructureKey++
        } else if (msg.type === 'save-snapshot') {
          this.onSaveSnapshot(msg)
        } else if (msg.type === 'comment-request') {
          this.onCommentRequest(msg)
        } else if (msg.type === 'export-pdf-request') {
          this.exportPdf()
        } else if (msg.type === 'review-overview') {
          this.reviewOpen = true
        } else if (msg.type === 'review-focus') {
          this.reviewLocation = msg.payload || {}
        } else if (msg.type === 'selection') {
          // 光标/选区动了：工具栏重读激活态。不标脏——移动光标不是修改文档。
          // Not a sign of life for _engineWatch: the page sends it after a caret question that ran out of time, too.
          if (this.ready) {
            this.uiRefreshKey++
            // 插件事件通道（规范 v2.7）：PluginPane 按订阅转发 selection.changed（自带节流）。
            // payload 只给 fileId——选区内容由插件经 doc.exec get_selection 按 editor 权限拉取
            uni.$emit('awd:selection-changed', { fileId: this.file && this.file.id })
          }
        } else if (msg.type === 'evidence-drop') {
          this.onGuestEvidenceDrop(msg.payload)
        } else if (msg.type === 'cursor-context') {
          // 「依据」窗格的正文联动（dev-board#182）：客体页只在被订阅时才发这条。
          // 纯只读（get_cursor_context），不标脏、不刷工具栏。
          const ctx = Object.assign({ fileId: this.file && this.file.id }, msg.payload || {})
          ctx.meta = this.withHostPoint(ctx.meta)
          this.$emit('cursor-context', ctx)
        } else if (msg.type === 'paint-sync-ack') {
          const resolve = this._paintSyncResolvers?.get(msg.id)
          if (resolve) resolve(true)
        } else if (msg.type === 'boot-log') {
          this.onBootLog(String(msg.msg || ''))
        } else if (msg.type === 'ime-composing') {
          const wasComposing = this._imeComposing
          this._imeComposing = !!msg.composing
          if (!wasComposing && this._imeComposing) this.phraseBegins()
          this._lastInteractionAt = Date.now()
          this._userInputSeq = (this._userInputSeq || 0) + 1
          if (wasComposing && !this._imeComposing) {
            this._imeEndedAt = this._lastInteractionAt // IME_END_COMMIT_GUARD_MS
            this.noteTyping()
          }
          if (this._imeComposing) {
            this._imeComposingAt = this._lastInteractionAt
            this._imeCompositionSeq = (this._imeCompositionSeq || 0) + 1 // a save started before it never commits the cell
          }
        } else if (msg.type === 'engine-failed') {
          this.$emit('engine-failed')
          // 已装着文档的实例：引擎中止后画布还停在最后一帧，看着能编辑其实已经死了（R-086）。
          // 立刻换引擎重装，别留一个假的可编辑标签。备胎（无文件）由工作台回收。
          // 还在启动时就中止：客体页只发这一条，自己的 boot-failed 不再发。不管它，进度条会空转，「重新加载」也不会换引擎。
          // 不按崩溃处理：启动超过 10 秒的机器会没完没了地重启；重开途中少了什么，engineLoss 里已经记着（dev-board#3196）。
          if (this.file && this._endpointUp) this.onGuestProcessGone('engine aborted')
          else this.onBootFailed('LibreOffice engine stopped', msg.resource === true)
        } else if (msg.type === 'boot-failed') {
          this.$emit('engine-failed')
          if (msg.code === EDITOR_NO_WEBGL) this.onNoWebGL()
          else this.onBootFailed(String(msg.message || ''), msg.resource === true)
        }
      })
      // 下行通道：relay executor 只发命令，订阅开关这类「非命令」消息要自己送。
      this._transportSend = transport.send
      this._coverRightSent = undefined
    },
    // 命令通道：把 {send, subscribe} 传输接成 executor。两种容器共用。
    wireExecutor(transport, whence) {
      try {
        // onReady 握手到达前不推 load_document，否则会被丢（页面侧 serveExecutor
        // 还没订阅、office 也没 boot）。
        const watch = this._engineWatch = createEngineWatch()
        this._engineAsked = false
        this.executor = createRelayExecutor({
          send: transport.send,
          subscribe: transport.subscribe,
          onReady: () => this.onEndpointReady(),
          // the page's own "timed out" also comes in late, and says nothing about the engine
          onLateResult: (action, result) => { if (!result?.outcomeUnknown) watch.heard(); this.onLateLoadResult(action, result) },
          onProgress: (reqId, p) => { watch.heard(); this.$emit('command-progress', { reqId, done: p.done, total: p.total }) },
        })
        // 命令繁忙跟踪：AI 命令与用户输入都走这同一个 executor。autoSave 据此
        // 避开活跃期（export_document 会冻结 office 线程上的 Qt 事件循环）。
        this._cmdBusy = 0
        this._lastCmdAt = 0
        const sendExec = this.executor.executeCommand.bind(this.executor)
        // Every command is timed until the engine itself answers (dev-board#3178). "Timed out" and "closed" are the
        // page or the relay speaking, not the engine.
        const relayExec = async (action, params, callOpts) => {
          const n = watch.asked(commandAllowanceMs(action, { fileMs: this._fileWorkMs, tookMs: this._readMs?.[action], waitForCompletion: callOpts?.waitForCompletion }))
          const sentAt = Date.now()
          const result = await sendExec(action, params, callOpts)
          if (!result?.outcomeUnknown && !['EDITOR_DISPOSED', 'EDITOR_ENGINE_FAILED'].includes(result?.code)) watch.answered(n)
          else watch.unanswered(n)
          // how long this file keeps the engine busy: only from answers, a wait that ran out says nothing about it
          if (result?.success && ['load_document', 'export_document'].includes(action)) this._fileWorkMs = Math.max(this._fileWorkMs || 0, Date.now() - sentAt)
          if (result?.success && isWholeRead(action)) this._readMs = { ...this._readMs, [action]: Math.max(1, this._readMs?.[action] || 0, Date.now() - sentAt) }
          return result
        }
        const innerExec = async (...args) => {
          if (args[0] === 'export_document' && this.file) args[1] = { ...args[1], fileType: args[1]?.fileType || this.file.fileType }
          const result = await relayExec(...args)
          if (['FORMAT_READ_ONLY', 'UNSUPPORTED_EXPORT_FORMAT'].includes(result?.code)) {
            return { ...result, message: result.readOnlyReason === 'embedded' ? this.$t('editor.formatReadOnly.embedded') : this.formatReadOnlyText }
          }
          return result
        }
        this.executor.executeCommand = async (action, params, callOpts) => {
          if ((action === 'slide_show_control' && params?.operation === 'state') || action === 'export_document' || ['get_ui_state', 'office_get_navigation', 'slide_get_thumbnail', 'list_fonts', 'list_styles'].includes(action) || (callOpts && callOpts.background)) return innerExec(action, params, callOpts) // 保存自身与后台只读溯源不算「活跃编辑」
          this._cmdBusy++
          this._lastCmdAt = Date.now()
          if (!params?.__agent && !/^(get_|list_)/.test(action)) this.viewPositionMoved()
          try { return await innerExec(action, params, callOpts) }
          finally { this._cmdBusy--; this._lastCmdAt = Date.now() }
        }
        this.statusKey = this.file ? 'loadingDoc' : 'booting'
        this.appendLog(whence + ' — executor wired, awaiting office endpoint')
      } catch (e) {
        this.appendLog('executor wiring failed: ' + (e && e.message ? e.message : e))
      }
    },
    // The office endpoint inside the webview is booted and serving. Load the real
    // document (Track D) if we have one, then publish readiness so the host
    // starts routing AI commands to the (now correctly-targeted) editor.
    async onEndpointReady() {
      if (!this.executor) return // unmounted during boot
      this._endpointUp = true
      this.stopFocusRetry?.()
      this._guestActiveAckedEpoch = 0
      this._guestActiveSentCount = 0
      this._handoffCompletedEpoch = 0
      this.stopHandoffWait?.()
      this._focusRetryCount = 0
      this._focusRetryExhaustedEpoch = 0
      const activeForInput = typeof this.isEditorInputActive === 'function' ? this.isEditorInputActive() : (this.active !== false && this.file !== null)
      if (activeForInput && this._activeEpoch) this._guestActiveSentCount = 1
      this.pushGuestActive?.(activeForInput, { epoch: this._activeEpoch || 0, focus: false })
      this.syncFrameInert?.()
      await this.finishDocLoad()
    },
    // 迟到结果：load_document 的 180s relay 超时只是「host 端不再等」，worker 里
    // 的 loadComponentFromURL 打不断，常常在超时之后仍然真的装载成功。旧行为
    // 是静默丢弃这条迟到的成功消息——用户看到「文档加载失败」的红胶囊，画布上
    // 其实已经换成了真文档；更严重的是 docLoadFailed 同时是自动保存闸，误判
    // 期间的编辑会静默不落盘。
    // 只在「当前仍显示着这次失败」且「没有更晚的装载尝试发生过」（世代号相符）
    // 时才撤回失败态——世代号不符说明文档已切换/已重试/组件已卸载后订阅已断开
    // （dispose() 会取消订阅，届时这个回调根本不会再被触发），这些情形一律
    // 按兵不动，不能让一个作废的迟到结果去污染当前状态。
    async prepareInitialChrome() {
      const executor = this.executor, seq = this._docLoadSeq
      if (!executor || this.chromeInitialized) return
      if (!['writer', 'calc', 'impress'].includes(this.docKind)) {
        this.chromeInitialized = true
        return
      }
      try {
        const res = await executor.executeCommand('set_chrome', {
          menubar: false, statusbar: false, toolbars: false,
          ...(this.docKind === 'calc' ? { sheetTabs: false } : {}),
        })
        if (executor !== this.executor || seq !== this._docLoadSeq) return
        const applied = res?.applied
        const hidden = res?.success && applied?.menubar === false && applied?.statusbar === false
          && applied.toolbars && Object.values(applied.toolbars).every(value => value === false)
          && (this.docKind !== 'calc' || applied.sheetTabs === false)
        this.chromeInitialized = !!hidden
        this.chromeInitFailed = !hidden
      } catch (e) {
        if (executor !== this.executor || seq !== this._docLoadSeq) return
        this.chromeInitFailed = true
        this.appendLog('initial chrome setup failed: ' + e)
      }
    },
    // After load_document retarget, LO LayoutManager resurrects native chrome.
    // Toolbar bootstrap only runs when executor identity changes — same-executor
    // loads (retry / late success) must re-hide here. Missing toolbar = no-op.
    async rehideChromeAfterRetarget() {
      const toolbar = this.$refs && this.$refs.toolbar
      if (!toolbar || typeof toolbar.reapplyChrome !== 'function') return
      try {
        await toolbar.reapplyChrome()
      } catch (e) {
        this.appendLog('reapply chrome failed: ' + e)
      }
    },
    onLateLoadResult(action, result) {
      if (action !== 'load_document') return
      if (!this.docLoadFailed) return
      if (this._loadGen !== this._loadGenAtFailure) return
      if (result && result.success) {
        this.activateDocumentGeneration?.(result.documentGeneration || this._inputRecoveryContext || null)
        this.embeddedReadOnly = result.readOnlyReason === 'embedded'
        this.docLoadFailed = false
        this.openFailCode = ''
        this.statusKey = 'ready'
        this.prepareInitialChrome()
        this.initWritingAssistance()
        this.appendLog('迟到的 load_document 结果实际成功，撤回失败态 / late load_document result arrived successful, reverting loadFailed')
        this.$nextTick(() => { this.rehideChromeAfterRetarget?.() })
      }
    },
    // 预热备胎过继（dev-board#539）：备胎可能已经在后台空转好几个小时，其间
    // guest 被系统回收 / 渲染进程崩掉 / 被冻死都不会有任何信号——_endpointUp
    // 只是一个「历史上握过手」的布尔，不代表现在还活着。拿它直接 finishDocLoad
    // 就是撞 180s 超时的那条路。先花几毫秒探一声活，死了就丢掉备胎走冷启动。
    async adoptAndLoad() {
      if (await this.probeGuestAlive()) { this.finishDocLoad(); return }
      this.appendLog('备胎探活失败 → 丢弃并冷启动 / spare probe failed, cold boot instead')
      const retryPreview = this._previewSkippedForWarmEngine
      this._previewSkippedForWarmEngine = false
      const remount = this.remountEditor() // 同步清掉 _endpointUp；就绪后会装载当前文档
      // 字节若早于探活结果到达，预览曾被热引擎跳过。复用它补回冷启动预览；
      // 尚在下载的原回调会自行预览，不在这里重复排队。
      const bytes = this._bytesPromise, seq = this._docLoadSeq, fileId = this.file?.id
      const generation = this._checkpointGeneration
      if (retryPreview && bytes) bytes.then(buf => {
        if (this._backendHealthDisposed || seq !== this._docLoadSeq || bytes !== this._bytesPromise
          || fileId !== this.file?.id || generation !== documentCheckpointGeneration(this.projectId, fileId)) return
        this.tryDocxPreview(buf)
      })
      await remount
    },
    // 最便宜的只读探活：命中就是 6ms 级；guest 死了/冻住就在 3s 预算上失败，
    // 不拖着用户等 relay 的默认预算。
    async probeGuestAlive() {
      if (!this.executor) return false
      try {
        const r = await this.executor.executeCommand(PROBE_ACTION, {}, { timeoutMs: PROBE_BUDGET_MS })
        return !!(r && r.success)
      } catch (e) {
        return false
      }
    },
    // ---- 引擎换新（R-086 浸泡）---------------------------------------------
    // 引擎堆固定 1 GB，LibreOffice 原生侧有收不回的小泄漏（长文档逐段读约 0.9 KB/段、每次装载约
    // 22 MB），只有换一台新引擎才收得回。保存成功后量一下堆的高水位（不分配内存的扫描），过阈值就在
    // 安静、已全部保存、不在输入法组字中的时刻换新引擎、重装刚保存的内容、恢复阅读位置。
    // 阈值与量的间隔可以不发版调整：localStorage「awd.engineHeap」= {"recycleAt":0.7,"checkEveryMs":60000,"hardAt":0.85}。
    engineHeapPolicy() {
      let o = null
      try { o = JSON.parse(globalThis.localStorage?.getItem('awd.engineHeap') || 'null') } catch (e) { o = null }
      o = o || {} // 没设置时 Number(null) 是 0，会把 checkEveryMs 的默认 60 s 变成 0（每次保存后都量）
      const at = Number(o.recycleAt), every = Number(o.checkEveryMs), hard = Number(o.hardAt)
      return { recycleAt: at > 0 && at <= 1 ? at : 0.7, checkEveryMs: Number.isFinite(every) && every >= 0 ? every : 60000,
        hardAt: hard > 0 && hard <= 1 ? hard : ENGINE_HEAP_HARD_AT }
    },
    // 保存流程之外再量：留出 2 s，期间又在存就不量。高水位只增不减，有未保存的改动时照样量——
    // 一直在打字的人文档几乎总是脏的，只在干净时量就等于永远不量（dev-board#2174）。
    scheduleEngineHeapCheck() {
      clearTimeout(this._heapTimer)
      this._heapTimer = setTimeout(() => {
        this._heapTimer = null
        if (this.saving || this._backendHealthDisposed) return
        if (Date.now() - (this._heapCheckedAt || 0) >= this.engineHeapPolicy().checkEveryMs) this.checkEngineHeap()
      }, 2000)
    },
    // 量一次，并按结果排下一次（watchEngineHeap）：过 recycleAt 每 3 秒；低于它按最快增长推算的时间。
    async checkEngineHeap() {
      const policy = this.engineHeapPolicy()
      const executor = this.executor
      if (!executor || !this.file || this.memoryRenewing) return
      this._heapCheckedAt = Date.now()
      let r = null
      try { r = await executor.executeCommand('get_engine_heap', {}, { background: true }) } catch (e) { return }
      if (executor !== this.executor || !r || !r.success || !(r.limitBytes > 0)) return
      this.appendLog('[heap] engine ' + Math.round(r.usedBytes / 1048576) + ' / ' + Math.round(r.limitBytes / 1048576) + ' MB')
      const ratio = r.usedBytes / r.limitBytes
      if (ratio < policy.recycleAt && !this.dirty) this.noteViewPosition() // 崩溃重装的是最后一次保存，脏稿上的位置可能偏几段；过线后的换新流程自己取位置
      this.watchEngineHeap(ratio >= policy.recycleAt ? ENGINE_HEAP_WATCH_MS : Math.max(ENGINE_HEAP_WATCH_MS,
        Math.min(policy.checkEveryMs, (policy.recycleAt * r.limitBytes - r.usedBytes) / ENGINE_HEAP_FAST_GROWTH_BYTES_PER_MS)))
      if (ratio >= policy.hardAt && Date.now() >= (this._ceilingRetryAt || 0)) { this.renewAtCeiling(); return }
      if (ratio < policy.recycleAt || this._engineRenewDue) return
      this._engineRenewDue = true
      this.tryRenewEngine()
    },
    // 到点再量；上次量之后没有输入、修改或命令就不量（堆不会自己涨），保存中、组字中、换引擎中顺延。
    watchEngineHeap(delayMs) {
      clearTimeout(this._heapWatchTimer)
      this._heapWatchTimer = setTimeout(() => {
        this._heapWatchTimer = null
        if (this._backendHealthDisposed) return
        const quiet = Math.max(this._lastInteractionAt || 0, this._lastCmdAt || 0) <= (this._heapCheckedAt || 0)
        if (quiet || this.saving || this._imeComposing || this.memoryRenewing) this.watchEngineHeap(delayMs)
        else this.checkEngineHeap()
      }, delayMs)
    },
    // dev-board#2193：引擎崩溃后已经问不到光标在哪，所以平时（每次保存成功、每次量堆）顺手记一笔，
    // 崩溃重装后放回去。worker 只在段落索引现成时才答（ifIndexed），不会为记位置重建索引。
    // The caret went somewhere else: a crash before it is noted again must not put it back at the old place.
    viewPositionMoved() {
      this._viewMoves = (this._viewMoves || 0) + 1
      this._lastViewPosition = null
      clearTimeout(this._viewNoteTimer)
      this._viewNoteTimer = setTimeout(() => { if (!this._backendHealthDisposed && this.ready) this.noteViewPosition() }, 350)
    },
    async noteViewPosition() {
      const executor = this.executor, fileId = this.file && this.file.id, moves = this._viewMoves
      if (!executor || fileId == null || this.memoryRenewing || this._engineRenewal) return
      let r = null
      try { r = await executor.executeCommand('get_view_position', { ifIndexed: true }, { background: true }) } catch (e) { return }
      if (executor !== this.executor || !this.file || this.file.id !== fileId || !r || !r.success || (r.indexed === false && !r.place)) return
      if (moves !== this._viewMoves) return // moved on while the engine was answering
      this._lastViewPosition = { fileId, position: r }
    },
    // 硬上限（dev-board#2174）：不等 8 秒安静。顺序决定不丢字——
    // 1) 键盘从引擎挪到宿主输入框（组字中先等它上屏）；2) 已发进引擎的按键跑完、AI 命令结束；
    // 3) 保存并确认成功（失败就不换，把记下的字还给当前引擎，30 秒后再试）；4) 换引擎；
    // 5) afterEngineRenewed 恢复光标后把记下的字放回去（finishCeilingRenew）。
    async renewAtCeiling() {
      if (this.memoryRenewing || !this.ready || this.docLoadFailed || this._reloading || this._pendingReload ||
        this._saveDiscarded || this._checkpointInvalidated || this._backendHealthDisposed) return
      const executor = this.executor
      // 每一轮一个编号：守卫交还后又进来的新一轮不能让卡住的旧一轮「活过来」（lane E v9 审查）
      const run = this._ceilingRun = (this._ceilingRun || 0) + 1
      this.memoryRenewing = true
      this.renewTyped = ''
      this.appendLog('engine renew: heap over hard ceiling → input held in the host, save, then fresh engine')
      await waitFor(() => !this._imeComposing, 3000)
      this.focusRenewInput()
      // 换不成也不能把键盘永远扣着：2 分钟后无论如何交还，记下的字放进提示里。
      // 守卫交还之后本流程必须作废（每个 await 之后查 memoryRenewing）：否则之后的保存成功仍会换引擎，
      // 把交还键盘后新打的字连同旧引擎一起丢掉（lane E 审查）。
      clearTimeout(this._ceilingGuardTimer)
      // 交还时堆还在上限之上：30 秒内不再抢键盘，否则下一次探针马上又把键盘扣走
      this._ceilingGuardTimer = setTimeout(() => {
        if (!this.memoryRenewing || run !== this._ceilingRun) return
        this._ceilingRetryAt = Date.now() + ENGINE_CEILING_RETRY_MS
        return this.finishCeilingRenew(false)
      }, 120000)
      const live = () => this.memoryRenewing && run === this._ceilingRun && executor === this.executor
      let position = null, saved = false
      for (let i = 0; i < 3 && !saved && live(); i++) {
        await waitFor(() => !this._cmdBusy || !live(), 20000)
        // office 线程串行：探针回来 = 之前发进引擎的按键都执行完了；再留 200 ms 让 modified 回到宿主
        try { await executor.executeCommand('get_doc_kind', {}, { background: true }) } catch (e) { /* 下面按保存结果判断 */ }
        await new Promise((r) => setTimeout(r, 200))
        if (!live() || this._cmdBusy) continue
        if (!((await this.flushSave()) === true) || !live()) continue
        position = null
        try { position = await executor.executeCommand('get_view_position', {}, { background: true }) } catch (e) { position = null }
        // 取位置这一下里又有命令（工具栏、doc_*）开始或又改了：再存一轮，不能把它连旧引擎丢掉
        saved = live() && !this.dirty && !this._cmdBusy
      }
      if (!this.memoryRenewing || run !== this._ceilingRun) return // 守卫已经交还键盘并处理了记下的字（或已有新一轮）
      if (!saved || executor !== this.executor || !this.ready) {
        this._ceilingRetryAt = Date.now() + ENGINE_CEILING_RETRY_MS
        this.appendLog('engine renew at ceiling: save not confirmed, engine kept; retry in 30 s')
        if (executor === this.executor && this.ready) await this.finishCeilingRenew(this.docKind === 'writer')
        return
      }
      clearTimeout(this._renewTimer)
      this._renewTimer = null
      this._engineRenewDue = false
      this._engineRenewal = { kind: 'renew', ceiling: true, position: position && position.success ? position : null, revisionView: this.currentRevisionView() }
      this._bytesPromise = null
      this.dlLoaded = 0
      this.dlTotal = 0
      this._loadSelfHealed = false
      await this.remountEditor()
    },
    // 工具栏读到的修订视图（all / balloons / final）；引擎没了也还在宿主这边
    currentRevisionView() {
      return (this.docKind === 'writer' && this.$refs.toolbar?.state?.view?.revisionView) || null
    },
    focusRenewInput() {
      try { if (this.webviewEl && this.webviewEl.blur) this.webviewEl.blur() } catch (e) { /* ignore */ }
      this.$nextTick(() => {
        const ref = this.$refs.renewInput
        const el = ref && (ref.$el || ref)
        const ta = el && (el.tagName === 'TEXTAREA' ? el : el.querySelector && el.querySelector('textarea'))
        if (ta) ta.focus()
      })
    },
    // 把换引擎期间记下的字放回文档：Writer 且光标已恢复 → 插在光标处；否则放进提示，用户自己复制。
    // 放回去的过程中用户可能还在打：每轮只放新打的尾巴，直到没有新字，再同步交还键盘（中间没有可插进来
    // 的按键事件）。不能边放边清空输入框：uni 的 textarea 自己留着一份值，清空后会把旧值再 v-model 回来，
    // 同一段字就被放进去两三遍（真机实测）。输入框随 memoryRenewing 关掉之后才清。
    // 已知边角（lane E v9）：放回过程中在输入框里退格删掉已放进去的字，文档里那部分不会跟着删。
    async finishCeilingRenew(insertable) {
      clearTimeout(this._ceilingGuardTimer)
      let done = 0, notInserted = ''
      while (this.renewTyped.length > done) {
        const text = this.renewTyped.slice(done)
        done = this.renewTyped.length
        let r = null
        if (insertable && !notInserted && this.executor) {
          try { r = await this.executor.executeCommand('insert_at_cursor', { text }) } catch (e) { r = null }
        }
        if (!(r && r.success)) notInserted += text
      }
      this.memoryRenewing = false
      this.renewTyped = ''
      this.focusEditor()
      if (notInserted) this.engineNotice = [this.engineNotice, this.$t('editor.engineTypedNotInserted', { text: notInserted })].filter(Boolean).join(' ')
    },
    engineRenewBlocked() {
      return !this.ready || !this.executor || !this.file || this.docLoadFailed || this.dirty || this.saving || this.memoryRenewing ||
        this._imeComposing || this._cmdBusy > 0 || this._reloading || this._pendingReload || this._saveDiscarded ||
        this._checkpointInvalidated || this.statusKey !== 'ready' ||
        Date.now() - Math.max(this._lastInteractionAt || 0, this._lastCmdAt || 0) < 8000
    },
    tryRenewEngine() {
      clearTimeout(this._renewTimer)
      this._renewTimer = null
      if (!this._engineRenewDue || this._backendHealthDisposed) return
      if (this.engineRenewBlocked()) { this._renewTimer = setTimeout(() => this.tryRenewEngine(), 3000); return }
      this.renewEngine()
    },
    async renewEngine() {
      const executor = this.executor
      let position = null
      try { position = await executor.executeCommand('get_view_position', {}, { background: true }) } catch (e) { position = null }
      // 取位置的这一下里用户可能又动了：重新排队，绝不在有未保存改动时换。
      if (executor !== this.executor || this.engineRenewBlocked()) { this._renewTimer = setTimeout(() => this.tryRenewEngine(), 3000); return }
      this._engineRenewDue = false
      this._engineRenewal = { kind: 'renew', position: position && position.success ? position : null, revisionView: this.currentRevisionView() }
      this.appendLog('engine renew: heap over threshold → fresh engine with the saved document')
      this._bytesPromise = null // 重装刚保存到后端的内容，不是打开时预取的字节
      this.dlLoaded = 0
      this.dlTotal = 0
      this._loadSelfHealed = false
      await this.remountEditor()
    },
    // Same revision view and caret as before the engine was replaced. When the caret cannot be put back the worker
    // refuses typing until a click in the document ('input-held'): its caret is at the start, in front of the title.
    async putCaretBack(renewal) {
      const opts = { background: true, timeoutMs: 10000 }
      // 换新/恢复后回到用户原来的修订视图（最终稿不能变回所有标记，R2）；先切视图再恢复光标
      if (renewal.revisionView && this.docKind === 'writer') {
        let v = null
        try { v = await this.executor.executeCommand('set_revision_view', { mode: renewal.revisionView }, opts) } catch (e) { v = null }
        this.appendLog('  revision view restored: ' + renewal.revisionView + ' ' + !!(v && v.success))
        this.uiRefreshKey++
      }
      // 换新与崩溃恢复都把光标放回原处，视图随光标滚过去（dev-board#2193；崩溃时用最近一次记下的位置）
      let r = null
      try {
        r = await this.executor.executeCommand('restore_view_position', { ...renewal.position,
          crashed: renewal.kind === 'crashed', hold: !!this.canWrite && !this.formatReadOnly && !renewal.firstOpen }, opts)
      } catch (e) { /* 位置恢复失败不影响编辑 */ }
      this.appendLog('  view position restored: ' + !!(r && r.restored))
      renewal.placed = r && r.restored ? 'restored' : 'lost'
    },
    async afterEngineRenewed() {
      const renewal = this._engineRenewal
      this._engineRenewal = null
      this.appendLog('engine renewed (' + renewal.kind + ')')
      // 旧引擎上超时的输入提示不再成立（R3）
      this.inputError = ''
      if (!renewal.placed) await this.putCaretBack(renewal)
      const restored = renewal.placed === 'restored'
      if (!this.isEditorInputActive()) this._engineLostKeys = false // recovered in the background: nothing typed meant this file
      if (renewal.kind === 'renew') {
        if (renewal.ceiling) await this.finishCeilingRenew(restored && this.docKind === 'writer')
        uni.showToast({ title: this.$t('editor.engineRenewed'), icon: 'none', duration: 4000 })
        return
      }
      const parts = [renewal.lastSavedAt
        ? this.$t('editor.engineRecoveredAt', { time: new Date(renewal.lastSavedAt).toLocaleTimeString() })
        : this.$t('editor.engineRecoveredDisk')]
      // the original was opened again; edits saved to a copy are in that copy, not on screen
      if (renewal.copyName) parts.push(this.$t('editor.engineCopyKept', { name: renewal.copyName }))
      if (renewal.unsaved || renewal.unsure) {
        const lost = this.lostWordsSentences(renewal)
        if (renewal.wordsGone) parts.unshift(...lost) // first: the row above the document shows the start of it
        else parts.push(...lost)
      }
      this.noticeWordsGone = !!(renewal.unsaved || renewal.wordsGone)
      this._noticeLoss = { unsaved: !!renewal.unsaved, unsure: !!renewal.unsure, wordsGone: renewal.wordsGone || 0, copyName: renewal.copyName || '' }
      this.noticeWordsLost = !!(renewal.unsaved || renewal.unsure)
      this.engineLoss = null
      // 中日文句号后不加空格
      this.engineNotice = parts.join(/[。！？]$/.test(parts[0]) ? '' : ' ')
      // 硬上限换引擎途中引擎没了：记下的字接在提示后面，不丢
      if (this.memoryRenewing) await this.finishCeilingRenew(false)
    },
    // dev-board#3196: a key that may change the text reached the page. It counts as "may be missing" until a save that
    // was exported after it lands, or the engine says it changed nothing (Backspace at the start of the document).
    noteTyping(characters = null, text = '') {
      if (!this.ready || !this.file || this.docLoadFailed || this.canWrite === false || this.formatReadOnly) return
      if (!this._typing) { this._typing = createTypingLedger(); this._typedText = '' }
      this._typing.typed(characters)
      if (text) this._typedText = (this._typedText || '') + text
      clearTimeout(this._typingProbeTimer)
      this._typingProbeTimer = setTimeout(() => this.probeTyping(), 1000)
    },
    // dev-board#3178: the desktop shell saw a key go to an editor page. A page that runs reports the key itself and
    // knows what it was; a page whose process has stopped reports nothing, and this is all there is to go by.
    onEditorKey(id) {
      let own = null
      try { own = this.webviewEl?.getWebContentsId?.() } catch (e) { /* not attached yet */ }
      if (own == null || id !== own) return
      this._keysUnseen = true
      this._engineWatch?.gave()
    },
    // Only asks; it never marks the document unsaved. A change that is there is reported by the engine as before.
    async probeTyping() {
      const typing = this._typing, executor = this.executor
      if (!typing?.unsure() || !executor || this._typingProbed === executor || this.dirty || this.saving || this._imeComposing || this._calcCellEditLive) return
      const again = () => {
        if (this._typing !== typing || this.executor !== executor || !typing.unsure()) return
        this.typingUnsure = true // nothing says "saved" over them
        clearTimeout(this._typingProbeTimer)
        this._typingProbeTimer = setTimeout(() => this.probeTyping(), 2000)
      }
      if (this._inputWaiting?.keys || this.keysAskedAbout()) return again() // the page still holds them behind a click: the engine cannot know
      const seq = typing.seq()
      this._typingProbed = executor // one at a time
      let r = null
      try { r = await executor.executeCommand('get_doc_kind', { settle: true, endTextEdit: false }, { background: true, timeoutMs: 5000 }) } catch (e) { /* stays unsure */ }
      if (this._typingProbed === executor) this._typingProbed = null
      if (this._typing !== typing || this.executor !== executor || this.dirty || this.saving) return
      if (!(r?.success === true && r.settled === true)) return again()
      if (r.changed !== false) return
      if (typing.seq() !== seq || this._inputWaiting?.keys) { // typed on meanwhile: ask again about those
        clearTimeout(this._typingProbeTimer)
        this._typingProbeTimer = setTimeout(() => this.probeTyping(), 1000)
        return
      }
      typing.confirm(seq)
      this.typingUnsure = false
      // Characters reached the page, the engine has done all it was given and the document is as it was: they are gone.
      const text = this._typedText
      this._typedText = ''
      if (text) this.notifyDroppedHandoffInput({ reason: 'notTaken', text })
      else if (this.engineSilent && !this._changedSinceTold) this.engineWordsMissing = true // typed while it did not answer, and the text is as before
    },
    // webview 的渲染进程没了（被系统回收 / OOM / 崩溃）。引擎连同文档一起消失，
    // 界面上却什么都看不出来——不重启的话下一条命令要等到 relay 超时才报错。
    // 重启引擎并重装当前文件（未保存的编辑随进程一起没了，重装拿到的是后端
    // 最后一次落盘的内容，这已是能做到的最好结果）。
    async onGuestProcessGone(reason, { silent = false } = {}) {
      if (this._loadInFlight) this._loadInFlight.crashed = true
      // Even a second crash must settle pending commands before restart throttling.
      if (this.executor && typeof this.executor.dispose === 'function') this.executor.dispose()
      // 重装后告诉用户恢复到了哪一刻、有没有没保存上的改动（不能静默丢改动）。
      // 说不准最后打的字是否都在文件里，就按可能少了说；上一次停掉时少的字，还没让用户看过的也要接着说（dev-board#3196）。
      const last = this._lastViewPosition
      const prev = this._engineRenewal?.kind === 'crashed' ? this._engineRenewal : this.engineNotice ? this._noticeLoss : null
      const firstOpen = !this._documentOpened // nothing was on screen yet: no caret to put back, and typing is kept as in any open
      // A save that was still waiting for the export had sent nothing yet: what it was for is certainly not in the file.
      const exporting = this.saving ? this._exporting : null
      const unsaved = (!!this.dirty && !this.savedCopyName) || !!exporting?.changes || !!prev?.unsaved
      const copyName = this._textLossShownName || prev?.copyName || '' // edits kept in a copy are not lost: the notice names it (dev-board#2775)
      const unsure = !unsaved && !!(this.saving || this._typing?.unsure() || this._keysUnseen || this.latestUnsaved || this.saveUnconfirmed || this._imeComposing || this.keysAskedAbout() ||
        this.calcCellEditing || this._calcCellEditLive || (!firstOpen && this._inputHandoff?.pendingCount?.() > 0) || this._inputHandoff?.isReplaying?.() || prev?.unsure)
      // Typed on an engine that did not answer: not in the file, and that is certain unless a save was on its way.
      // How many, when each key was a character.
      const counted = silent && (!this.saving || exporting) && !this.saveUnconfirmed ? this._typing?.missingAfter(0) || 0 : 0
      const gone = counted && this._keysUnseen ? -1 : counted // more keys than the page could report
      const wordsGone = prev?.wordsGone ? (gone ? -1 : prev.wordsGone) : gone
      this.engineWaiting = this.engineSilent = this.engineSilentLong = this.engineWordsMissing = false
      this._engineRenewal = { kind: 'crashed', firstOpen, unsaved, unsure, wordsGone, copyName, lastSavedAt: this._savedContentAt || this._lastSavedAt || 0, revisionView: this.currentRevisionView(),
        position: last && this.file && last.fileId === this.file.id && !this._inputWaiting?.click ? last.position : null } // a click that never took effect: ask for it again
      this._inputWaiting = null
      this._askedKeys = null
      this.engineLoss = { unsaved, unsure, wordsGone, copyName, at: this._engineRenewal.lastSavedAt, since: Date.now(), slow: false }
      if (unsaved || unsure) this._lossToTell = true
      if (unsaved || unsure) this.savedThisSession = false // nothing says "saved" over words that may be missing
      this._typing = null
      this._keysUnseen = false
      this.typingUnsure = false
      if (!firstOpen) this._engineLostKeys = true // what is typed from here on is not written into the reloaded document
      this.clickToType = false
      // 崩溃风暴防抖：起不来的引擎会连着 gone 好几次，别陷进重启循环。停在可重试的面板上，不留一块不会动的画面。
      if (this._guestGoneAt && Date.now() - this._guestGoneAt < 10000) {
        this.appendLog('render-process-gone 再次发生（10s 内），不再重启：' + reason)
        this.dirty = false
        this.forgetTextLossCopy?.()
        this.dropSaveStateOfLostEngine?.()
        this._docLoadSeq = (this._docLoadSeq || 0) + 1
        this._loadInFlight = null
        clearInterval(this._bootTimer)
        this._endpointUp = false
        this.ready = false
        this.chromeInitialized = false
        this.docLoadFailed = false
        this.statusKey = 'bootFailed'
        this.stuck = true
        return
      }
      this._guestGoneAt = Date.now()
      this.appendLog('render-process-gone（' + reason + '）→ 重启引擎并重装当前文档')
      // 进程里的文档已经没了：脏标记与预取字节都作废，保存闸等重装结果说话。
      this.dirty = false
      this.forgetTextLossCopy?.()
      this.dropSaveStateOfLostEngine?.()
      this.docLoadFailed = false
      this._bytesPromise = null
      this.dlLoaded = 0
      this.dlTotal = 0
      this._loadSelfHealed = false
      this._lossRetried = false
      await this.remountEditor()
    },
    // dev-board#3178: an engine that stops answering without a crash signal is found here and recovered like a crash.
    // Every second; only counts while the engine owes an answer for something it was given (utils/engineWatch.js).
    watchEngine() {
      const watch = this._engineWatch
      watch?.tick()
      if (this.engineLoss && !this.ready) { this.watchReopening(); return }
      this.tellEngineSilence(watch)
      if (!watch?.owes() || !this.ready || !this.file || this.docLoadFailed || this._nativeSurface || !this.executor) return
      // the page's own reads are not seen here, only how long a question waited until the engine answered again
      this._fileWorkMs = Math.max(this._fileWorkMs || 0, watch.longestMs())
      const silent = watch.silentMs()
      if (silent >= Math.max(STALL_MIN_MS, STALL_WORK_FACTOR * (this._fileWorkMs || 0), watch.allowMs())) {
        this.onGuestProcessGone('engine not responding for ' + Math.round(silent / 1000) + 's', { silent: true })
        return
      }
      // A key has no answer of its own: ask one small question, never a second while the first is on its way.
      if (silent < STALL_ASK_MS || this._engineAsked) return
      this._engineAsked = true
      // three seconds are three seconds, not the next tick after them
      if (silent < STALL_DOUBT_MS) setTimeout(() => { if (this._engineWatch === watch) { watch.tick(); this.tellEngineSilence(watch) } }, STALL_DOUBT_MS - silent)
      const executor = this.executor
      const done = () => { if (this.executor === executor) this._engineAsked = false }
      executor.executeCommand('get_ui_state', {}, { background: true }).then(done, done)
    },
    // What the screen says about it (dev-board#3178). Three seconds without an answer: "saved" is not said any more. Ten,
    // or what this file and the command in hand are known to take: told not to go on. That stays until the engine answers
    // and everything typed is in the file; keys that turn out to have changed nothing are named as missing.
    tellEngineSilence(watch) {
      if (!watch || !this.ready || !this.file || this.docLoadFailed || this._nativeSurface || !this.executor
        || this.canWrite === false || this.formatReadOnly || this.legacyProtected) {
        this.engineWaiting = this.engineSilent = this.engineSilentLong = this.engineWordsMissing = false
        return
      }
      const silent = watch.silentMs()
      this.engineWaiting = silent >= STALL_DOUBT_MS
      if (this.engineWaiting) {
        if (silent >= Math.max(STALL_TELL_MS, Math.min(STALL_CLOSE_MS, STALL_TELL_FACTOR * (this._fileWorkMs || 0)), watch.inHandMs()) && watch.waitedMs() >= STALL_DOUBT_MS) {
          this.engineSilent = true
          this._unseenLooks = 0
          if (silent >= STALL_CLOSE_MS) this.engineSilentLong = true
          this.engineWordsMissing = this._changedSinceTold = false
        }
        return
      }
      if (this.dirty || this.saving) this._changedSinceTold = true
      if (!this.engineSilent && !watch.owes()) this._keysUnseen = false // the page runs and had nothing to report
      if (!this.engineSilent || this.engineWordsMissing || watch.owes() || this.dirty || this.saving || this._imeComposing) return
      if (this._typing?.unsure()) this.probeTyping()
      // it answers, but the keys never came out of the page: a moment for them to arrive, then they are missing
      else if (this._keysUnseen) { if (++this._unseenLooks > 2) { this._keysUnseen = false; this.engineWordsMissing = true } }
      else this.engineSilent = this.engineSilentLong = false
    },
    /** Closing and quitting ask the user sooner than the engine is given up. */
    engineSilentForClose() {
      const watch = this._engineWatch
      return !!watch && watch.silentMs() >= Math.max(CLOSE_MIN_MS, STALL_WORK_FACTOR * (this._fileWorkMs || 0), watch.allowMs())
    },
    /** wordsGone: that many characters are certainly missing; -1: some are, not countable; 0: cannot be told. */
    lostWordsSentences({ unsaved, wordsGone }) {
      const typed = wordsGone > 0 ? this.$t('editor.engineWordsLostCount', { count: wordsGone }, wordsGone) : wordsGone ? this.$t('editor.engineWordsLost') : ''
      const other = unsaved ? this.$t('editor.engineUnsavedLost') : typed ? '' : this.$t('editor.engineWordsUnsure')
      return [typed, other].filter(Boolean)
    },
    lossSentences(loss, last) {
      const parts = [loss.at ? this.$t('editor.engineReopenAt', { time: new Date(loss.at).toLocaleTimeString() }) : this.$t('editor.engineReopenDisk')]
      if (loss.unsaved || loss.unsure) parts.push(...this.lostWordsSentences(loss))
      if (loss.copyName) parts.push(this.$t('editor.engineCopyKept', { name: loss.copyName }))
      if (last) parts.push(last)
      return parts.join(/[。！？]$/.test(parts[0]) ? '' : ' ')
    },
    /** Words may be missing and that was not on screen in front of the user yet: what to say before this editor goes. */
    untoldLoss() {
      if (!this._lossToTell) return ''
      return this.engineLoss ? this.lossSentences(this.engineLoss) : this.engineNotice
    },
    lossTold() { this._lossToTell = false },
    /** For the question before closing or quitting without a save: what is on disk, and that the last words may be missing. */
    unsavedCloseDetail() {
      const at = this.engineLoss?.at || this._savedContentAt
      const parts = [at ? this.$t('editor.engineReopenAt', { time: new Date(at).toLocaleTimeString() }) : this.$t('editor.engineReopenDisk')]
      if (!this.dirty) parts.push(this.$t('editor.engineWordsUnsure'))
      return parts.join(/[。！？]$/.test(parts[0]) ? '' : ' ')
    },
    // Opening again after the engine stopped, and nothing moves: once more by itself. A load on its way has its own limit.
    watchReopening() {
      if (this._loadInFlight || this.isError) return
      const seen = this.dlLoaded + ':' + this._stageChangedAt
      if (this._reopenSeen !== seen) { this._reopenSeen = seen; this._reopenMovedAt = Date.now(); return }
      if (Date.now() - this._reopenMovedAt >= Math.max(REOPEN_MIN_MS, STALL_WORK_FACTOR * (this._fileWorkMs || 0))) this.reopenOnceMore('no progress')
    },
    /** True when it was started again: once per stop, then the panel with what is on disk and the retry. */
    reopenOnceMore(why) {
      if (!this.engineLoss || this._lossRetried) return false
      this._lossRetried = true
      this.appendLog('reopening after the engine stopped: ' + why + ' → once more')
      this._bytesPromise = null
      this.dlLoaded = 0
      this.dlTotal = 0
      this.remountEditor()
      return true
    },
    // The engine is gone and the file is opened again (dev-board#2775): a failed save, its paused autosave and its
    // retries were about the lost document. Kept, autosave would stay off for what is typed next, with nothing said.
    // A save still on its way sees _crashSeq change and leaves the reopened document's state alone.
    dropSaveStateOfLostEngine() {
      this._crashSeq = (this._crashSeq || 0) + 1
      clearTimeout(this._saveTimer)
      clearTimeout(this._saveRetryTimer)
      clearTimeout(this._slowSaveTimer)
      this._saveTimer = null
      this._saveRetryTimer = null
      this.saveRetryDelaySec = 0
      this._saveRetryKind = null
      this._saveRetryAttempt = 0
      this._savePaused = !!this._saveDiscarded
      this._savePending = false
      this._dirtySince = 0
      this._exportUnsettled = false
      this._latestMismatch = false
      this.latestUnsaved = false
      this.saveUnconfirmed = false
      this.diskConflictNotKept = false
      this.localSaveReason = null
      this.backendFailedUpload = null
      this.versionSaveBusy = false
      this._localContentPending = null
      this._saveSessionId = null // the next save is a new session: it never writes into the lost document's copy
      this.activateDocumentGeneration?.(null)
      this.dropBaselineVerdict() // dev-board#3186: the second check was for the lost engine's load
    },
    // A save that was on its way when the engine stopped did go to a copy: the recovery notice names it.
    noteLateCopy(name) {
      if (!name) return
      this.appendLog('  ← the save from before the crash is in ' + name)
      if (this.engineLoss) this.engineLoss.copyName = name
      if (this._engineRenewal) { this._engineRenewal.copyName = name; return }
      const line = this.$t('editor.engineCopyKept', { name })
      if (!this.engineNotice.includes(line)) this.engineNotice = [this.engineNotice, line].filter(Boolean).join(' ')
    },
    // 诊断落盘（dev-board#539 要求 7）：桌面壳目前**没有**渲染层→主进程的日志
    // 通道（数据目录/logs 只有主进程自己在写，checkba:reveal-logs 只负责
    // 揭示目录），所以这里只往 devtools 打一行结构化记录，不新增任何出站请求。
    // 有了日志 IPC 之后把这一行改成经它落盘即可，字段已经齐了。
    // 装载卡住 / 用户点「重新加载」各打一行（同 logLoadFailure，只进 devtools，不新增出站请求）
    logLoadEvent(event) {
      const f = this.file || {}
      try {
        console.log('[libre-editor] ' + event, JSON.stringify({
          fileId: f.id != null ? f.id : null,
          fileType: f.fileType || null,
          fileSize: f.fileSize != null ? f.fileSize : null,
          stage: this.bootStageKey || null,
          loadInFlight: !!this._loadInFlight,
          elapsedMs: this._loadStartedAt ? Date.now() - this._loadStartedAt : null,
        }))
      } catch (e) { /* 诊断不许拖垮装载路径 */ }
    },
    logLoadFailure(msg, seq) {
      const f = this.file || {}
      try {
        console.log('[libre-editor] doc-load-failed', JSON.stringify({
          fileId: f.id != null ? f.id : null,
          fileType: f.fileType || null,
          fileSize: f.fileSize != null ? f.fileSize : null,
          reason: classifyLoadFailure(msg),
          message: String(msg).slice(0, 300),
          elapsedMs: this._loadStartedAt ? Date.now() - this._loadStartedAt : null,
          retried: !!this._loadSelfHealed,
          adopted: !!this._adoptedSpare,
          attempt: seq,
        }))
      } catch (e) { /* 诊断不许拖垮装载路径 */ }
    },
    // 装载 + 发布就绪。两个入口：onEndpointReady（常规：mount 时就有 file，或
    // 备胎空白 boot 完成），以及 file watcher（备胎在引擎就绪后被过继）。
    async finishDocLoad() {
      const hadToolbar = !!this.$refs?.toolbar
      if (!hadToolbar) {
        this.chromeInitialized = false
        this.chromeInitFailed = false
        this.initialToolbarState = null
      }
      if (this._writingHost) { this._writingHost.destroy(); this._writingHost = null }
      if (this._inlineReviewHost) { this._inlineReviewHost.destroy(); this._inlineReviewHost = null }
      this.inlineReviewState = null
      // 重入闸：卡住 30s 露出的「重试」按钮会在原来那次装载**仍在途**时（弱网/挂起
      // 代理下 XHR 的 60s 超时还没到）再起一条链路，两条各自 dispatch 一次
      // load_document，且后完成的那条按最后写者赢覆盖 ready/statusKey/docKind——
      // 迟到的失败能把重试的成功盖成 loadFailed（连带关掉保存闸），迟到的成功能把
      // 重试装好的文档连同其间的编辑整个换掉。世代号让被取代的那条在每个 await
      // 之后自行退场：只有最新一次尝试有权推命令、改状态、发 ready。
      const seq = this._docLoadSeq = (this._docLoadSeq || 0) + 1
      this.clickToType = false
      this._loadStartedAt = Date.now()
      if (this.file) {
        try {
          await this.loadDocument()
          if (seq !== this._docLoadSeq) return
          // 装载成功 = 画布上是后端真文档：撤回上一次失败留下的保存闸，
          // 否则重试/自愈装好了，autosave 却永久拒绝（用户的编辑不落盘）。
          this.docLoadFailed = false
          this._loadSelfHealed = false
          this.openFailCode = ''
        } catch (e) {
          if (seq !== this._docLoadSeq) return
          const msg = (e && e.message) ? e.message : String(e)
          this.logLoadFailure(msg, seq)
          // relay 超时自愈（dev-board#539）：worker 侧事件循环冻住/失联时
          // load_document 撞 180s 墙钟预算，画布上留的是 boot 出来的空白原型
          // ——正是用户看到的空白页。重启引擎重装一次，只自愈一次。
          // 与 onLateLoadResult 不冲突：这条路径不置 docLoadFailed（那个回调
          // 第一件事就是判它），且 remountEditor 会 dispose 掉旧 executor、
          // 连同 relay 的订阅一起断开，旧的迟到结果根本不会再回调进来。
          // reopenUnchecked can happen once per file content: the next load of it skips the check.
          if (e?.reopenUnchecked || shouldSelfHealLoadFailure(e, this._loadSelfHealed)) {
            this._loadSelfHealed = true
            this.appendLog('relay 超时 → 重启引擎重装一次 / relay timeout, remounting engine once')
            this.dirty = false
            this._bytesPromise = null
            this.dlLoaded = 0
            this.dlTotal = 0
            await this.remountEditor()
            return // onEndpointReady 会接着重走 finishDocLoad；此处不落失败态也不发 ready
          }
          // Load failed → the seeded prototype is still showing. Surface it; the
          // editor stays usable (AI/IME act on whatever is shown) but the content
          // is wrong, so this is loud, not silent. docLoadFailed 关保存闸——
          // 空白画布上的任何编辑都不得回传覆盖后端真文件。
          this.docLoadFailed = true
          // 「文档无法打开」终态（dev-board#1018）：引擎明确拒收（DOC_REJECTED），或
          // 重启重装后仍超时（EDITOR_LOAD_TIMEOUT）。带诊断码，加载面板给出路。
          const open = openFailureOf(e, this._loadSelfHealed)
          // 失败原因分流（dev-board#539）：404 = 文件已不在磁盘上（重试无意义）、
          // 下载超时/网络错 = 请检查网络、其余（含引擎装载失败与 relay 超时）
          // 沿用 loadFailed。几个 key 都以 'Failed' 结尾，既有判据不必改。
          if (open) this.openFailCode = open.code
          this.openFailLegacy = false
          if (open && open.code === DIAG_DOC_REJECTED && this._legacyProbe) {
            try {
              const { detectLegacyFormat } = await import('@/utils/legacyOfficeDecrypt.js')
              this.openFailLegacy = !!detectLegacyFormat(this._legacyProbe.bytes, this._legacyProbe.name)
            } catch (err) { /* 判不出就按原来的泛化文案 */ }
          }
          this._legacyProbe = null
          this.statusKey = open ? open.statusKey : classifyLoadFailure(e)
          // 记下这次失败时的世代号——迟到的 load_document 结果（见
          // onLateLoadResult）只在世代仍相符（没有更晚的装载尝试发生过）时
          // 才允许撤回这个失败态，防止串到后来的重试/换文档头上。
          this._loadGenAtFailure = this._loadGen
          this.appendLog('load_document failed: ' + msg)
        }
      }
      if (!this.docLoadFailed) await this.prepareInitialChrome()
      // D12 / Round-4 Bug #5：首开（含备胎过继）揭开画布前先适配页宽；热重载保留现有缩放与菜单
      const initialFitted = (!this.docLoadFailed && this.file && !hadToolbar && typeof this.fitInitialPaneWidth === 'function')
        ? await this.fitInitialPaneWidth(seq) : false
      // before anything can be typed: until then the caret of the new engine is at the start of the document
      if (this._engineRenewal && this.file && !this.docLoadFailed) await this.putCaretBack(this._engineRenewal)
      if (seq !== this._docLoadSeq) return
      if (!initialFitted && !this.docLoadFailed && this.file && !hadToolbar && typeof this.fitPaneWidth === 'function') this.fitPaneWidth(300)
      this.bootPct = 100
      clearInterval(this._bootTimer)
      this.ready = true
      if (this.file && !this.docLoadFailed) this._documentOpened = true // from here on a lost engine takes a document and a caret with it
      if (!this.statusKey.endsWith('Failed')) this.statusKey = 'ready'
      if (this._perfOpenAt && this._perfLoad) {
        this.appendLog('[perf] open kind=' + (this.docKind || '?') + ' bytes=' + this._perfLoad.bytes +
          ' path=' + (this._adoptedSpare ? 'spare' : 'cold') + ' load=' + this._perfLoad.ms + 'ms ready=' + (Date.now() - this._perfOpenAt) + 'ms')
        this._perfOpenAt = 0
      }
      this.$emit('ready', this.executor)
      if (this.file && !this.docLoadFailed) this.countOfficeBaseline(this._officeCountAt)
      if (this._engineRenewal && this.file && !this.docLoadFailed) this.afterEngineRenewed()
      // 备胎不再做 warm_engine 预热（dev-board#1939）：r11 上它只让首开快约 75 ms（docx/pptx/xlsx
      // 同），却多占约 90 MiB 常驻内存、后台跑约 1.3 s；见 desktop/scripts/bench-lowa.js 与 PR 记录。
      if (this.file && this._bytesPromise) this._bytesPromise.then(b => this.scheduleSlidePreviewCapture(b)).catch(() => {})
      // EvidenceLink 首轮：拉缓存 → 旧式链接收编书签（仅 writer）→ 核对锚点。
      // 不 await：核对是后台事，不能拖住 ready 之后的任何链路。
      this.initEvidence()
      this.initWritingAssistance()
      // 装载期间后端把这份文件改掉了（版本退回 / 检查点恢复），刚装进来的是
      // 预取到的旧字节——不 await，让宿主先拿到 ready 再补一次真重载。
      if (this._reloadPending) {
        this._reloadPending = false
        this.reloadFromBackend()
      }
    },
    initWritingAssistance() {
      if (this._writingHost) { this._writingHost.destroy(); this._writingHost = null }
      if (this._inlineReviewHost) { this._inlineReviewHost.destroy(); this._inlineReviewHost = null }
      this.inlineReviewState = null
      // 换文档/重载先把入口收回去：客体重建会重新上报，在那之前宁可没有按钮，
      // 也不能端着上一份文档的可用态（可能根本不是 Writer）。
      this.semanticWritingAvailable = false
      this.semanticWritingOpen = false
      this.writingAssistanceState = null
      this.writingAssistanceAvailable = false
      this.writingAssistanceOpen = false
      if (!this.ready || this._reloading || this.docLoadFailed || this.docKind !== 'writer' || !this.file?.id || !this.projectId || !this._transportSend) return
      loadWritingReviewModels(getAiConfig)
      this._writingHost = createWritingAssistanceHost({
        projectId: Number(this.projectId), fileId: this.file.id, userId: (getCurrentUser() || {}).id || 'local',
        execute: (action, params) => this.executor.executeCommand(action, params), send: this._transportSend,
        writable: this.canWrite && !this.formatReadOnly, active: this.active !== false,
        onState: (state) => this.onAutocompleteState(state),
        semantic: createSemanticWritingHost({
          projectId: Number(this.projectId), fileId: this.file.id, title: this.file.name || this.file.fileName || '', writable: this.canWrite && !this.formatReadOnly,
          execute: (action, params) => this.executor.executeCommand(action, params), send: this._transportSend,
          api: { settings: getSemanticWritingSettings, saveSettings: saveSemanticWritingSettings, suggest: createSemanticWritingSuggestion,
            get: getSemanticWritingSuggestion, cancel: cancelSemanticWritingSuggestion, accept: acceptSemanticWritingSuggestion },
        }),
        storage: { get: (key) => uni.getStorageSync(key), set: (key, value) => uni.setStorageSync(key, value) },
        api: { list: listWritingCompletions, learn: learnWritingCompletions, remove: deleteWritingCompletion,
          clear: clearWritingCompletions, lookup: lookupWritingSelection, detail: getDocInsightEntity, learnedDetail: getWritingCompletionDetail },
        openSettings: (opts) => { if (this.openSettingsTab) this.openSettingsTab(opts || {}) },
        openLegalReference: this.openLegalReferenceTab ? (reference) => this.openLegalReferenceTab(reference) : null,
        translate: (key, params) => this.$t(key, { reviewers: writingReviewersText(getAppLanguage()), ...params }),
        language: getAppLanguage(),
        openAccount: () => requireAccount({ reason: 'gateway', force: true }),
        openRecharge: () => requireRecharge(),
        canTopUp: () => !topUpClosed(),
        tellPrice,
        onRevise: (payload) => this.onWritingRevise(payload),
      })
      this._writingHost.start()
      this._inlineReviewHost = createInlineReviewHost({
        projectId: Number(this.projectId), fileId: this.file.id, userId: (getCurrentUser() || {}).id || 'local',
        execute: (action, params) => this.executor.executeCommand(action, params), send: this._transportSend,
        writable: this.canWrite && !this.formatReadOnly, review: (pid, data, meta) => reviewDocInsight(pid, data, meta && meta.auto ? { accountPrompt: false } : {}), active: this.active !== false,
        ballSuppressed: this.shouldSuppressInlineReviewBall(),
        storage: { get: (key) => uni.getStorageSync(key), set: (key, value) => uni.setStorageSync(key, value) },
        // 正文浮球只是入口：清单在右栏审阅面板的「AI 审校」标签里。
        openPanel: () => this.openInlineReviewPanel(),
        onState: (state) => { this.inlineReviewState = state },
      })
      this._inlineReviewHost.start()
    },
    // Kick off the (authed) document download without waiting for the engine.
    // loadDocument() awaits this promise; on failure it falls back to a fresh
    // fetch there so a transient prefetch error can't kill the load path.
    prefetchBytes() {
      const f = this.file
      const fileId = f && f.id // 数字主键（dev-board#1035）
      if (!fileId) return
      this._previewSkippedForWarmEngine = false
      const t0 = Date.now()
      this._checkpointGeneration = documentCheckpointGeneration(this.projectId, fileId)
      this._bytesPromise = this.fetchDocumentBytes(getFileBytesUrl(fileId), (loaded, total) => {
        this.dlLoaded = loaded
        this.dlTotal = total
      })
        .then((buf) => { this.appendLog('文档字节预取完成 / prefetched ' + (buf ? buf.byteLength : 0) + ' bytes in ' + (Date.now() - t0) + 'ms'); return buf })
        .catch((e) => { this.appendLog('预取失败（加载时重试）/ prefetch failed: ' + (e && e.message ? e.message : e)); return null })
      // 只读预览接力：不影响 _bytesPromise 本身（loadDocument 仍 await 它）
      this._bytesPromise.then((buf) => this.tryDocxPreview(buf))
    },
    // 引擎 boot 期间先把预取到的 docx 渲成只读预览（docx-preview 本地解析，
    // 同 FilePreview.renderDocx 的配置）。失败静默回落进度卡片。
    // 缓存的引擎渲染页做成卡片：画布底色上居中、圆角阴影、页码；宽度随窗格，最大 960。
    renderCachedSlides(container, cached) {
      this.revokeSlidePreviewUrls()
      const more = (cached.total || 0) > cached.slides.length ? this.$t('editor.slidePreviewMore', { count: cached.total - cached.slides.length }) : ''
      this._slidePreviewUrls = renderSlideCards(container, cached, more)
    },
    revokeSlidePreviewUrls() {
      for (const url of this._slidePreviewUrls || []) URL.revokeObjectURL(url)
      this._slidePreviewUrls = []
    },
    // 引擎就绪 / 保存成功后，空闲时把前几页渲染进缓存，供下次冷启动显示（只 PPT；后台只读命令）。
    scheduleSlidePreviewCapture(bytes) {
      const t = String((this.file && this.file.fileType) || '').toLowerCase()
      if (t !== 'pptx' || !bytes || !this.executor) return
      // 有密码的演示文稿不把渲染页写进本机缓存（IndexedDB 不加密，等于把受保护内容落盘）
      if (this._docCrypto || isEncryptedOoxml(bytes, '.' + t)) return
      clearTimeout(this._slidePreviewTimer)
      const seq = this._docLoadSeq, fileId = this.file?.id
      const isCurrent = () => !this._backendHealthDisposed && seq === this._docLoadSeq && fileId === this.file?.id
      const attempt = async (tries) => {
        if (!isCurrent()) return
        if (!this.canRunNavigationWork) { if (tries < 20) this._slidePreviewTimer = setTimeout(() => attempt(tries + 1), 3000); return }
        try {
          const key = await previewFingerprint(bytes)
          const nav = await this.executor.executeCommand('office_get_navigation', {}, { background: true })
          const total = Array.isArray(nav?.items) ? nav.items.length : 0
          await slidePreviewCache().capture((a, p, o) => this.executor.executeCommand(a, p, o),
            { key, total, documentSeq: nav?.documentSeq, isCurrent: () => isCurrent() && this.canRunNavigationWork })
        } catch (e) { /* 缓存失败不影响编辑 */ }
      }
      this._slidePreviewTimer = setTimeout(() => attempt(0), 4000)
    },
    async tryDocxPreview(buf, force = false) {
      if (!buf || buf.byteLength === 0 || this.previewReady) return
      // 热备胎已能直接装载，不再同时用 docx-preview 解包并布局同一份文档。
      // 冷启动继续提供预览；失败后的显式只读预览不受此条件限制。
      if (!force && this._endpointUp) { this._previewSkippedForWarmEngine = true; return }
      if (!force && (this.ready || this.previewFailed)) return
      const t = String((this.file && this.file.fileType) || '').toLowerCase()
      if (t !== 'docx' && t !== 'doc' && t !== 'pptx' && t !== 'xlsx') return
      if (isEncryptedOoxml(buf, '.' + t)) return // 有密码：等用户输入后由引擎显示
      // PPT：只显示「上次打开时引擎自己渲染、按文件字节命中」的前几页（slidePreviewCache）；
      // 没有缓存就保持进度卡片——前端解析 pptx 的画面在真实课件上错位裁切，不如不显示。
      let cached = null
      if (t === 'pptx') {
        cached = await slidePreviewCache().load(await previewFingerprint(buf)).catch(() => null)
        if (!cached) return
      }
      // 表格：直接从文件读打开后的第一屏（xlsxQuickPreview），首次打开就有；第一屏有图片/按钮等对象时不显示
      let sheetScreen = null
      if (t === 'xlsx') {
        const { readXlsxFirstScreen } = await import('@/composables/xlsxQuickPreview.js')
        sheetScreen = await readXlsxFirstScreen(buf).catch(() => null)
        if (!sheetScreen) return
      }
      const seq = this._docLoadSeq, fileId = this.file?.id
      const generation = documentCheckpointGeneration(this.projectId, fileId)
      const current = () => !this._backendHealthDisposed && seq === this._docLoadSeq && fileId === this.file?.id
        && generation === documentCheckpointGeneration(this.projectId, fileId)
      try {
        const renderer = t === 'pptx' || t === 'xlsx' ? null : await import('docx-preview')
        await this.$nextTick() // 过继路径上 overlay 可能刚重新显示，等 ref 挂上
        const ref = this.$refs.docxPreviewHost
        const container = ref && (ref.$el || ref)
        if (!container || !current() || (!force && (this._endpointUp || this.ready))) return
        container.innerHTML = ''
        if (t === 'pptx') {
          this.renderCachedSlides(container, cached)
        } else if (t === 'xlsx') {
          const { renderSheetPreview } = await import('@/composables/xlsxQuickPreview.js')
          renderSheetPreview(container, sheetScreen)
        } else {
        await renderer.renderAsync(buf, container, null, {
          className: 'docx',
          inWrapper: true,
          ignoreWidth: false,
          ignoreHeight: false,
          breakPages: true,
          experimental: true,
        })
        }
        if (!current() || (!force && this.ready)) return
        this.previewReady = true
        this.appendLog('只读预览就绪（引擎继续后台启动）')
        return true
      } catch (e) {
        if (!current()) return
        this.previewFailed = true
        this.appendLog('只读预览渲染失败（保留进度面板）: ' + (e && e.message ? e.message : e))
        if (force) throw e
      }
    },
    // 宿主等这份编辑器就绪最多该等多久（dev-board#1018，librePool.libreBootingInstances
    // 读它）：引擎还没空白就绪就再算一段冷启动（~90s，与 doc_open_file_sync 的轮询同档），
    // 加上本文档按字节数分级的装载预算。
    loadWaitBudgetMs() {
      const f = this.file || {}
      return (this._endpointUp ? 0 : 90000) + loadBudgetMs(f.fileSize)
    },
    // 「文档无法打开」终态的两个出口（dev-board#1018）。原文件字节优先用预取结果，
    // 自愈重装时它被清掉了就重新下载一次。
    async originalBytes() {
      let buf = this._bytesPromise ? await this._bytesPromise : null
      if (!buf) {
        const f = this.file || {}
        buf = await this.fetchArrayBuffer(getFileBytesUrl(f.id))
      }
      return buf
    },
    async openReadOnlyPreview() {
      try {
        const buf = await this.originalBytes()
        if (!buf || !buf.byteLength) throw new Error('empty')
        await this.tryDocxPreview(buf, true)
      } catch (e) {
        const reason = (e && e.message) || String(e)
        uni.showToast({ title: this.$t('editor.openFailed.previewFailed', { reason }), icon: 'none' })
      }
    },
    async downloadOriginal() {
      const f = this.file || {}
      const name = f.name || ('document.' + String(f.fileType || 'docx'))
      try {
        const buf = await this.originalBytes()
        if (!buf || !buf.byteLength) throw new Error('empty')
        const url = URL.createObjectURL(new Blob([buf], { type: 'application/octet-stream' }))
        const link = document.createElement('a')
        link.href = url
        link.download = name
        document.body.appendChild(link); link.click(); link.remove()
        setTimeout(() => URL.revokeObjectURL(url), 60000)
      } catch (e) {
        const reason = (e && e.message) || String(e)
        uni.showToast({ title: this.$t('editor.openFailed.downloadFailedToast', { reason }), icon: 'none' })
      }
    },
    // 返回 true 表示 worker 里的文档已被换成后端字节；false 表示后端是空内容
    // （新建/未保存文件），保留 boot 出来的空白文档。reloadFromBackend 靠这个
    // 区分「换成功了」和「什么都没换」——后者在重载语境下必须当失败处理。
    async loadDocument() {
      this._keyCounts?.end()
      this._interactionAnnounced = false
      const f = this.file
      const fileId = f.id // 数字主键（dev-board#1035）
      if (!fileId) throw new Error('file has no id')
      const seq = this._docLoadSeq || 0 // capture before reconciliation can await
      const priorBarrier = checkpointSaveBarrier(this.projectId, fileId)
      if (priorBarrier && this._checkpointRestoreId !== priorBarrier.restoreId) {
        this._checkpointInvalidated = true
        if (!await reconcileCheckpointSaveBarrier(this.projectId, fileId, getCheckpointRestoreWriteState, this)) {
          this._checkpointInvalidated = true
          throw new Error('检查点仍在恢复，请稍后重新加载文档')
        }
        if (seq !== (this._docLoadSeq || 0)) throw new Error('装载已被更晚的一次尝试取代 / load superseded')
        this._bytesPromise = null // reconciliation requires fresh authoritative bytes
      }
      const generation = documentCheckpointGeneration(this.projectId, fileId)
      const barrier = checkpointSaveBarrier(this.projectId, fileId)
      if ((barrier && this._checkpointRestoreId !== barrier.restoreId) ||
          (this._bytesPromise && this._checkpointGeneration != null && this._checkpointGeneration !== generation)) {
        this._checkpointInvalidated = true
        throw new Error('文档在检查点恢复期间已变化，请重新加载')
      }
      const assertCurrentGeneration = () => {
        if (seq !== (this._docLoadSeq || 0)) throw new Error('装载已被更晚的一次尝试取代 / load superseded')
        if (documentCheckpointGeneration(this.projectId, fileId) !== generation) {
          this._checkpointInvalidated = true
          throw new Error('文档在检查点恢复期间已变化，请重新加载')
        }
      }
      // 每次真正尝试装载都记一个新世代号——onLateLoadResult 靠它辨认一个迟到的
      // load_document 结果是否还对着「当前显示着的那次失败」，而不是被后来的
      // 重试/换文档盖过之后依然生效。
      this._loadGen = (this._loadGen || 0) + 1
      // 本次装载所属的 finishDocLoad 世代（见那里的重入闸）；下载回来后若已被
      // 更晚的一次尝试取代，就不能再把命令推给 worker。
      const url = getFileBytesUrl(fileId)
      let buf = this._bytesPromise ? await this._bytesPromise : null
      if (!buf) {
        try {
          buf = await this.fetchDocumentBytes(url)
        } catch (e) {
          // 下载失败自动重试一次（弱网/瞬时超时很常见），仍失败就让异常照常
          // 抛出——finishDocLoad 的 catch 会置 docLoadFailed + statusKey='loadFailed'，
          // 走既有的失败可见路径，不静默卡住。
          this.appendLog('下载失败，重试一次 / download failed, retrying once: ' + (e && e.message ? e.message : e))
          buf = await this.fetchDocumentBytes(url)
        }
      }
      assertCurrentGeneration()
      // dev-board#2775: hash of the bytes on disk (before decryption or a recovery draft), sent as baseSha256 on save.
      // Started here (WebCrypto copies the input at call time) and not awaited, so loading takes no extra step.
      let diskShaP = Promise.resolve(null)
      try {
        diskShaP = globalThis.crypto.subtle.digest('SHA-256', buf || new ArrayBuffer(0))
          .then(d => Array.from(new Uint8Array(d), b => b.toString(16).padStart(2, '0')).join(''), () => null)
      } catch { /* no WebCrypto: saves go without a base, as before */ }
      const setDiskBase = () => {
        this._diskBase = null
        diskShaP.then(sha => {
          // A save that finished meanwhile already set the newer base; a later load owns the field.
          if (sha && this._diskBase === null && seq === (this._docLoadSeq || 0) && this.file?.id === fileId)
            this._diskBase = { fileId, sha }
        })
      }
      let bytes = new Uint8Array(buf || new ArrayBuffer(0))
      const recovery = this._pendingOfficeRecovery
      if (recovery) {
        const digest = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)), b => b.toString(16).padStart(2, '0')).join('')
        assertCurrentGeneration()
        if (recovery.projectId !== this.projectId || recovery.fileId !== fileId || digest !== recovery.draft.sourceSha256)
          throw new Error('OFFICE_RECOVERY_SOURCE_CHANGED')
        bytes = recovery.bytes.slice()
      }
      const name = f.name || (String(fileId) + '.' + String(f.fileType || 'docx'))
      // 用户自己从空白新建的 Word：作者本人打字不记修订（dev-board#1910）；别的文档不传，worker 默认开修订
      const draftOptions = draftLoadOptions(f, await currentUserIdForDraft())
      assertCurrentGeneration()
      // Empty body = a brand-new / unsaved document — the backend streams HTTP
      // 200 with 0 bytes for it. That's NOT a load failure: keep the clean blank
      // editor the worker booted (the user edits + saves into it). Only a real
      // fetch error (non-200, handled in fetchArrayBuffer) surfaces as failed.
      if (bytes.length === 0) {
        // 元数据说文件非空却下载到 0 字节 = 后端/存储瞬时异常，绝不能当
        // "新建空白文档"——那会让后续编辑以空文档覆盖真文件。按加载失败走。
        if (f.fileSize > 0) throw new Error('文件非空（' + f.fileSize + ' bytes）但下载到 0 字节，拒绝按空白文档打开')
        this.appendLog('文档为空（新建/未保存）→ 显示空白文档 / empty doc → blank editor: ' + name)
        // 署名仍然要下发（dev-board#881）：worker 的修订作者只由 load_document 设置，
        // 这条分支不发 load_document，引擎就一直端着 boot 时的空作者，用户在新建文档里
        // 打的每一个字都署引擎兜底「未知作者」，审阅面板「我」这一桶恒为 0。
        // 此处明确传空 bytes；其他只补署名的调用仍不带 bytes、不动文档。
        if (seq !== (this._docLoadSeq || 0)) throw new Error('装载已被更晚的一次尝试取代 / load superseded')
        // Explicit empty bytes also initialize a blank model if this cold instance
        // originally expected content. Author-only updates never create a model.
        this.activateDocumentGeneration?.(null)
        const docGeneration = globalThis.crypto.randomUUID()
        this._inputRecoveryContext = docGeneration
        let blank = null
        try {
          blank = await this.executor.executeCommand('load_document', { bytes, name, authorName: currentAuthorName(), ...draftOptions, documentGeneration: docGeneration, inputRecoveryContext: docGeneration })
          if (!blank?.success && this._initialDocument) throw new Error(blank?.message || 'Blank document initialization failed')
        } catch (e) {
          if (this._initialDocument) throw e // This instance has no booted blank model to keep.
          this.appendLog('修订署名下发失败 / redline author push failed: ' + (e && e.message ? e.message : e))
        }
        assertCurrentGeneration()
        this.activateDocumentGeneration?.(blank?.documentGeneration || docGeneration)
        this._docCrypto = null
        this.legacyProtected = ''
        this.legacyImport = false
        this.embeddedReadOnly = false
        this._localContentMetadata = this._contentSnapshots?.get(buf) || null
        setDiskBase()
        this.startBaselineVerdict(null, { fileId })
        this._checkpointGeneration = generation
        this._checkpointInvalidated = false
        return false
      }
      // 设了打开密码的 Word/Excel/PPT（O14）：引擎带密码也打不开，由宿主解密后交明文。
      // 已用密码解开过（_pendingCrypto）或本文件重载（保存后/引擎重启，_docCrypto）用内存里的文件密钥；
      // 没有就落 DOC_ENCRYPTED，加载面板请用户输入密码（submitPassword）。
      let crypt = null
      if (isEncryptedOoxml(bytes, name)) {
        const { decryptWithSession, takeHandedOffSession } = await import('@/utils/officeEncryption.js')
        // 「另存为加密副本」刚建出来的文件：会话由原编辑器交过来，不再问一次密码
        const handed = takeHandedOffSession(fileId)
        if (handed) this._pendingCrypto = { fileId, session: handed }
        const held = [this._pendingCrypto, this._docCrypto].find(c => c && c.fileId === fileId && c.session) || null
        const plain = held ? await decryptWithSession(bytes, held.session) : null
        assertCurrentGeneration()
        if (!plain) throw Object.assign(new Error('document is password protected'), { code: DIAG_DOC_ENCRYPTED })
        crypt = held
        bytes = plain
      } else if (/\.(doc|xls|ppt)$/i.test(name) && bytes[0] === 0xd0 && bytes[1] === 0xcf) {
        // 带密码的旧格式（.doc/.xls/.ppt，O14b）：引擎打不开（.xls/.ppt 带密码也不行），宿主解成明文旧格式交给引擎，
        // 只读——旧格式写不回加密，修改要另存为同密码的 .docx/.xlsx/.pptx 副本（saveProtectedCopy）。
        const { detectLegacyEncryption, decryptLegacyOffice } = await import('@/utils/legacyOfficeDecrypt.js')
        if (detectLegacyEncryption(bytes, name)) {
          const held = [this._pendingCrypto, this._docCrypto].find(c => c && c.fileId === fileId && c.legacy) || null
          let plain = null
          if (held) { try { plain = await decryptLegacyOffice(bytes, name, held.password) } catch (e) { plain = null } }
          assertCurrentGeneration()
          if (!plain) throw Object.assign(new Error('document is password protected'), { code: DIAG_DOC_ENCRYPTED })
          crypt = held
          bytes = plain
        }
      }
      // Office 97 之前的格式（Word 2/6/95、Excel 5/95，台账 B10）：读得进、写不回原格式，按只读打开
      let pre97 = null
      if (!crypt && /\.(doc|xls)$/i.test(name) && bytes[0] === 0xd0 && bytes[1] === 0xcf) {
        const { detectPre97Format } = await import('@/utils/legacyOfficeDecrypt.js')
        pre97 = detectPre97Format(bytes, name)
        assertCurrentGeneration()
      }
      // 引擎拒收时用来区分「格式过旧」与「损坏」：只留旧格式文件的字节引用，失败分支用完即清
      this._legacyProbe = /\.(doc|xls|ppt)$/i.test(name) && bytes[0] === 0xd0 && bytes[1] === 0xcf ? { bytes, name } : null
      // dev-board#2775: a writable Word file gets the open-time text check; a password-protected one cannot be read by
      // the backend, and one that broke the engine in its check is not tried again: both are 'unchecked'.
      const docx = String(this.file?.fileType || name.split('.').pop() || '').toLowerCase() === 'docx'
      const checkable = docx && !crypt && !pre97 && this.canWrite !== false
      const contentKey = () => diskShaP.then(sha => sha || bytes.length)
      // only a file that already broke the engine waits for its hash here
      const brokeKey = checkable && baselineBrokeEngine.has(fileId) ? await contentKey() : null
      const skipCheck = brokeKey !== null && baselineBrokeEngine.get(fileId) === brokeKey
      // dev-board#3186: its check runs again in a second engine, on these bytes as they are now (the load may hand them on)
      const recheck = skipCheck ? { bytes: bytes.slice(), key: brokeKey } : null
      const baseline = checkable && !skipCheck
      if (skipCheck) assertCurrentGeneration()
      // office 是单线程消息循环，两条 load_document 会按到达顺序依次执行，后到的
      // 那条把先装好的文档整个换掉——被取代的这次到此为止，不再发命令。
      if (seq !== (this._docLoadSeq || 0)) throw new Error('装载已被更晚的一次尝试取代 / load superseded')
      this.appendLog('▶ load_document「' + name + '」(' + bytes.length + ' bytes) …')
      this.bootMilestone(86, 95, 'openingDoc')
      // 「一直卡着」的 30s 计时从命令真正发出这一刻算（dev-board#1018）：openingDoc 阶段
      // 往往在引擎空白就绪时就已经进入，那时起算会在装载刚开始几秒就亮出重试。
      this._stageChangedAt = Date.now()
      this.stuck = false
      // 当前登录用户名随文档传给 worker：用户本人编辑的修订以用户名署名，
      // AI 命令产生的修订署产品名（AI_AUTHOR）（worker execCommand 按 __agent 切换）。
      const authorName = currentAuthorName()
      const t0 = Date.now()
      // 按字节数分级的预算（≤1MB 30s / ≤10MB 90s / 更大 180s，见 editorLoadFailure.js）；
      // _loadInFlight 让 retryLoad 知道此刻追加命令无济于事、只能重建引擎。
      const inflight = { seq }
      this._loadInFlight = inflight
      const initialViewOptions = typeof getWriterViewOptions === 'function' ? getWriterViewOptions() : null
      this.activateDocumentGeneration?.(null)
      const docGeneration = globalThis.crypto.randomUUID()
      this._inputRecoveryContext = docGeneration
      let res
      try {
        res = await this.executor.executeCommand('load_document', { bytes, name, authorName, documentGeneration: docGeneration, inputRecoveryContext: docGeneration, fileType: this.file?.fileType, ...draftOptions, ...(initialViewOptions ? { initialViewOptions } : {}), ...(baseline ? { baseline: true } : {}) }, { timeoutMs: this.engineLoss ? reopenBudgetMs(bytes.length, this._fileWorkMs, this._loadSelfHealed) : loadBudgetMs(bytes.length) })
      } finally {
        if (this._loadInFlight === inflight) this._loadInFlight = null
      }
      if (baseline) {
        // hung: no answer in time; broken: the document came back but the engine trapped in the export and is unusable
        const hung = res?.code === 'EDITOR_RESULT_TIMEOUT', broken = !!res?.success && ENGINE_BROKEN.test(res.baselineError || '')
        if (hung || broken || inflight.crashed || res?.code === 'EDITOR_ENGINE_FAILED' ||
          (res?.code === 'EDITOR_DISPOSED' && Date.now() - t0 >= BASELINE_ABANDONED_MS)) {
          baselineBrokeEngine.set(fileId, await contentKey())
          this.appendLog('text baseline: the engine did not survive it (' + (res?.baselineError || res?.code || 'gone') + '), opening this file without it from now on')
        }
        if (hung || broken) throw Object.assign(new Error('open-time check: ' + (hung ? res.message : res.baselineError)), { code: res.code, reopenUnchecked: true })
      }
      this._perfLoad = { ms: Date.now() - t0, bytes: bytes.length }
      this.appendLog('  ← ' + (Date.now() - t0) + 'ms ' + JSON.stringify(res, (k, v) => k === 'baselineBytes' ? '[' + (v?.length ?? v?.byteLength ?? 0) + ' bytes]' : v))
      if (!res || !res.success) throw Object.assign(new Error((res && res.message) || 'load_document returned no success'), { code: res?.code })
      assertCurrentGeneration()
      this.activateDocumentGeneration?.(res.documentGeneration || docGeneration)
      this._localContentMetadata = this._contentSnapshots?.get(buf) || null
      setDiskBase()
      this.startBaselineVerdict(docx ? (crypt ? 'unchecked' : recheck ? { recheck } : res) : null, { fileId, name, diskShaP, seq })
      this._checkpointGeneration = generation
      this._checkpointInvalidated = false
      this.embeddedReadOnly = res.readOnlyReason === 'embedded'
      this._officeModelBaseline = res.officeFeatures || null
      this._officeSettled = 0
      this._officeLossAsked = false
      this._officeCountAt = res.officeFeatures === undefined ? { editSession: res.editSession, editGen: res.editGen } : null
      if (res.kind) this.docKind = res.kind
      this.calcCellEditing = false // belonged to the document this one replaces
      this._calcCellEditLive = false
      this._calcDocSeq = typeof res.documentSeq === 'number' ? res.documentSeq : null
      // 之后每一笔保存都按它重新加密（sealForStorage）；明文文件清空。旧格式进只读（legacyProtected）
      this._docCrypto = crypt
      this._pendingCrypto = null
      this.legacyImport = !!pre97
      this.legacyProtected = (crypt && crypt.legacy) || pre97 ? ({ doc: 'docx', xls: 'xlsx', ppt: 'pptx' })[String(name).split('.').pop().toLowerCase()] || '' : ''
      // 换文档后工具栏必须重读一次激活态：worker 的 retarget 会把修订显示方式
      // 复位到默认（上一份文档设过「最终稿」就在这一步被打回来），工具栏若还
      // 端着上一份的读数，显示的态就跟画布对不上。
      this.uiRefreshKey++
      // 审阅面板同理（dev-board#460）：版本退回 / 检查点恢复 / AI 直改文件都经
      // reloadFromBackend → loadDocument 换文档，面板不刷就端着上一份的修订清单。
      if (this.reviewOpen) this.reviewRefreshKey++
      await this.rehideChromeAfterRetarget?.()
      this.checkRevisionsShown?.(bytes)
      return true
    },
    // 打开后在后台比一次：原文件里的修订，编辑器是否都认到了（dev-board#3136）。不 await：不拖打开速度，
    // 读不到、比不了一律不出声。同一份文件换引擎（_engineRenewal）不再比，已有的提示照留。
    checkRevisionsShown(bytes) {
      if (this._engineRenewal) return
      this.revisionsNotShown = false
      if (this.docKind !== 'writer' || bytes[0] !== 0x50 || bytes[1] !== 0x4b) return
      const gen = this._loadGen, fileId = this.file?.id, executor = this.executor, content = this.navigationContentKey
      const isCurrent = () => !this._backendHealthDisposed && gen === this._loadGen && fileId === this.file?.id && executor === this.executor
      const start = async (tries) => {
        if (!isCurrent() || tries > 60) return
        if (!this.ready || this._reloading) { setTimeout(() => start(tries + 1), 500); return }
        const lost = await findRevisionsNotShown({
          bytes, isCurrent, isEdited: () => content !== this.navigationContentKey,
          execute: (action, params) => executor.executeCommand(action, params, { background: true }),
        })
        if (!lost || !isCurrent()) return
        this.appendLog('revisions not shown: ' + JSON.stringify(lost))
        this.revisionsNotShown = true
      }
      setTimeout(() => start(0), 500)
    },
    // 后端就地覆盖了本文件的内容（版本退回 / 检查点恢复 / AI 直接改文件），而
    // worker 里端着的还是改前的文档：律师继续编辑，autosave 就会把「旧内容 +
    // 新编辑」写回去，把后端的改动冲掉。这里就地换文档——不重挂载（不重启
    // WASM 引擎，也不动保活池状态机），更不经 closeFile（那会先 flushSave 把
    // 旧字节落盘，正是要防的事故本身）。
    //
    // 换文档前必须先停掉自动保存：取消定时器 + 清脏 + 等在途保存结束。否则旧
    // 内容的 export 还排在队里，换完文档照样把旧字节传上去。重载语义就是丢弃
    // 编辑器内的本地改动（后端内容是权威），所以清脏不需要征询。
    // Checkpoint restore pauses saves BEFORE the backend overwrites storage. Waiting
    // only after that overwrite cannot stop an already-uploading old document.
    async prepareCheckpointRestore(restoreId) {
      if (!this.file || !this.executor || !this.ready || this.docLoadFailed || this._reloading || this._pendingReload || this._loadInFlight) return false
      const fileId = this.file.id, executor = this.executor
      this._checkpointRestoreId = restoreId
      this._docLoadSeq = (this._docLoadSeq || 0) + 1
      this._reloading = true
      this.abandonHandoffForReload?.()
      clearTimeout(this._saveTimer)
      this._saveTimer = null
      this.dirty = false
      this._dirtySince = 0
      const deadline = Date.now() + 100000
      while (this.saving && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 100))
      if (this._checkpointRestoreId !== restoreId || this.saving) return false
      // A timed-out upload may still be writing server-side. Do not overwrite
      // storage on the strength of saving=false after an uncertain result.
      if (this.statusKey === 'saveFailed' || this.statusKey === 'movedSaveFailed' || this.statusKey === 'binnedSaveFailed') return false
      if (!this.ready || this.executor !== executor || !this.file || String(this.file.id) !== String(fileId)) {
        this._reloading = false
        return false
      }
      this.dirty = false
      this._dirtySince = 0
      this.forgetTextLossCopy()
      return true
    },
    failCheckpointRestore(restoreId) {
      if (restoreId && this._checkpointRestoreId && this._checkpointRestoreId !== restoreId) return
      this._checkpointRestoreId = null
      this._docLoadSeq = (this._docLoadSeq || 0) + 1
      // Storage may already hold the checkpoint. Never autosave this old model
      // over it after a failed/abandoned reload; the normal retry can reload it.
      this._checkpointInvalidated = true
      this.docLoadFailed = true
      this.statusKey = 'reloadFailed'
      this._loadGenAtFailure = this._loadGen
      this._reloading = false
      clearTimeout(this._saveTimer)
      this._saveTimer = null
      this.dirty = false
    },
    async reloadFromBackend(checkpointRestoreId) {
      const restoreOwner = checkpointRestoreId || null
      const ownsReload = () => (this._checkpointRestoreId || null) === restoreOwner
      if (!ownsReload()) return false
      if (!this.file || !this.executor || !this.ready) {
        // 引擎还在启动（含备胎刚过继、只读预览接力正显示着 docx-preview 的那段）：
        // worker 里根本还没有文档可换，但 _bytesPromise 里预取的正是退回前的旧字节，
        // finishDocLoad 到点就会把它装进引擎，随后 autosave 把旧内容写回后端——
        // 退回被悄悄撤销。所以挂个待办，装载完成后立刻真重载一次。
        // 只读预览本身无害（它没有保存路径），有害的是它背后那份陈字节。
        if (this.file && this.loadingOverlayVisible) {
          this._reloadPending = true
          this.appendLog('reload deferred: 引擎仍在启动，就绪后立即重载')
          return true
        }
        this.appendLog('reload skipped: 编辑器未就绪')
        return false
      }
      if (this._pendingReload) return false
      const pendingReload = this._pendingReload = {}
      this.abandonHandoffForReload?.()
      const fileId = this.file.id, projectId = this.projectId, executor = this.executor
      const current = () => this._pendingReload === pendingReload && ownsReload() &&
        this.file?.id === fileId && this.projectId === projectId && this.executor === executor && !this._backendHealthDisposed && !this._saveDiscarded
      clearTimeout(this._saveTimer)
      this._saveTimer = null
      try {
        // Keep the current model and dirty inputs until the server durably fences any old PUT.
        // This gate prevents new exports without suppressing modified events while cancellation waits.
        while (this.saving && current()) await new Promise(resolve => setTimeout(resolve, 100))
        if (!current()) return false
        const pending = this._localContentPending
        if (pending) {
          await cancelLocalContent(pending, { headers: getAuthHeaders() || {} })
          resolveDocumentSaveOperation(pending.projectId, pending.fileId, pending.operationId)
          if (this._localContentPending === pending) this._localContentPending = null
        }
        if (!current()) return false
      } catch (e) {
        if (current()) {
          this.dirty = true
          this._savePaused = true
          this.localSaveReason = e?.reason || null
          this.statusKey = 'saveFailed'
          this.appendLog('reload blocked: previous save is unconfirmed: ' + (e?.message || e))
          Promise.resolve().then(() => this.resumeHandoffAfterReload?.())
        }
        return false
      } finally {
        if (this._pendingReload === pendingReload) this._pendingReload = null
      }
      this.invalidateBackendSaveHint()
      // 清脏 + 等在途保存都拦不住「已经启动、正在 export/upload 路上」的那一笔：
      // 它读的是换文档之前的 worker 内容，等它 upload 完成就把退回结果覆盖回旧字节。
      // saving 标志只在 saveDocument 内部为真，await 它结束之后新的 modified 又能
      // 再排一次 autosave。所以整个重载窗口期立一个闸：置位期间 onDocModified 不标脏、
      // saveDocument 在 upload 前直接放弃。重载语义本来就是丢弃编辑器里的本地改动
      // （后端内容是权威），丢掉这一笔是语义本身，不是数据损失。
      this._reloading = true
      if (this._writingHost) { this._writingHost.destroy(); this._writingHost = null }
      if (this._inlineReviewHost) { this._inlineReviewHost.destroy(); this._inlineReviewHost = null }
      this.inlineReviewState = null
      const cancelAutoSave = () => {
        clearTimeout(this._saveTimer)
        this._saveTimer = null
        this.dirty = false
        this._dirtySince = 0
        this.forgetTextLossCopy()
      }
      cancelAutoSave()
      // 在途 export/upload 期间不能换文档（export 读的是 worker 当前文档）——
      // 等它结束，其间新来的 modify 同样丢弃。
      while (this.saving) await new Promise((r) => setTimeout(r, 100))
      if (!ownsReload()) return false
      cancelAutoSave()
      // 预取到的是改前的字节，必须重新下载。
      this._bytesPromise = null
      this.dlLoaded = 0
      this.dlTotal = 0
      const prevStatusKey = this.statusKey
      this.statusKey = 'reloading'
      try {
        const loaded = await this.loadDocument()
        if (!ownsReload()) return false
        if (!loaded) throw new Error('后端返回 0 字节，未替换编辑器内文档')
        // load_document 的 retarget 重装了 modify listener 并重置 RecordChanges，
        // 换完再清一次脏（retarget 里设 RecordChanges 会触发一次 modified）。
        this.docLoadFailed = false
        this._checkpointInvalidated = false
        this._savePaused = false
        cancelAutoSave()
        // 换进来的不是本编辑器存的那一份：之后再崩，不报旧的保存时刻，也不算换掉之前打的字（dev-board#3196）。
        this._savedContentAt = 0
        this._lastSavedAt = 0
        this._typing = null
        this.typingUnsure = false
        clearTimeout(this._typingProbeTimer)
        // 它还把 LO 原生那套 chrome（菜单栏 / 工具栏 / 状态栏 / 标尺）重新拉了出来，
        // 而自建工具栏的 bootstrap 只在 executor 变化时跑——正常打开那条路藏过一次，
        // 就地重载这条路没人藏，编辑区顶上就露出整条原生菜单栏和标尺（真机反馈 B5）。
        // loadDocument 已 rehide；此处再调一次保持 B5 显式语义（幂等）。
        await this.rehideChromeAfterRetarget?.()
        if (!ownsReload()) return false
        this.statusKey = prevStatusKey.endsWith('Failed') ? 'ready' : prevStatusKey
        this.countOfficeBaseline(this._officeCountAt)
        this.appendLog('reload: 已就地换成后端最新内容')
        return true
      } catch (e) {
        if (!ownsReload()) return false
        // 换文档失败 = 画布上仍是改前内容。保存闸必须落下，否则下一次 autosave
        // 会用旧内容覆盖后端刚改好的文件。
        this.docLoadFailed = true
        this.statusKey = 'reloadFailed'
        this._loadGenAtFailure = this._loadGen
        this.appendLog('reload failed: ' + (e && e.message ? e.message : e))
        return false
      } finally {
        // An old load may finish after abort + a newer prepare. It must not
        // clear the new save barrier or reactivate assistance against old text.
        if (ownsReload()) {
          this._checkpointRestoreId = null
          this._reloading = false
          this.resumeHandoffAfterReload?.()
          this.initWritingAssistance()
          // 换进来的是另一个版本的文档，锚点要重新结账
          this.scheduleAnchorCheck()
          // 溯源同理：画布上已经是另一版了，旧的段落归属一条都不作数
          this.loadProvenance()
        }
      }
    },
    // Authed binary fetch — same XHR auth pattern as FilePreview.fetchAuthedBlob,
    // but ArrayBuffer (the bytes we relay into the worker).
    async fetchDocumentBytes(url, onProgress) {
      const fileId = this.file?.id, projectId = this.projectId
      const protocolUrl = this.file?.fileSize > 0 ? localContentUrl(url, projectId, fileId) : null
      if (protocolUrl && await localContentCapability(protocolUrl, { headers: getAuthHeaders() || {} })) {
        const result = await downloadLocalContent({ url: protocolUrl, headers: getAuthHeaders() || {}, onProgress })
        // Prefetch can outlive the engine's load sequence. Keep the stamp with its exact bytes,
        // then bind both to the model only after that load succeeds.
        if (!this._contentSnapshots) this._contentSnapshots = new WeakMap()
        this._contentSnapshots.set(result.bytes, result.metadata)
        return result.bytes
      }
      return this.fetchArrayBuffer(url, onProgress)
    },
    fetchArrayBuffer(url, onProgress) {
      return new Promise((resolve, reject) => {
        const headers = getAuthHeaders() || {}
        const xhr = new XMLHttpRequest()
        xhr.open('GET', url, true)
        xhr.responseType = 'arraybuffer'
        // 无超时的话，请求挂起（代理/网络中间层吞掉响应，不触发 onerror）会让
        // loadDocument 里的 await 永远不返回——加载面板卡在某个百分比，既不报
        // 错也不重试。60s 覆盖正常大文档下载，挂起的连接会被主动打断。
        xhr.timeout = 60000
        Object.keys(headers).forEach((k) => xhr.setRequestHeader(k, headers[k]))
        if (onProgress) {
          xhr.onprogress = (ev) => {
            try { onProgress(ev.loaded || 0, ev.lengthComputable ? ev.total : 0) } catch (e) { /* ignore */ }
          }
        }
        xhr.onload = () => (xhr.status === 200 ? resolve(xhr.response) : reject(new Error('HTTP ' + xhr.status)))
        xhr.onerror = () => reject(new Error('网络错误 / network error'))
        xhr.ontimeout = () => reject(new Error('下载超时 / download timed out'))
        xhr.send()
      })
    },
    // Autosave: the worker's modify listener reports every document change
    // (typed / IME / AI command) — debounce-save on it so the user never has to
    // press anything. Idle window 2.5s; continuous typing still hits the backend
    // at least every 15s (max-wait), so a crash can't eat a long burst.
    // 面板处置了修订/批注：文档确实改了，走与打字同一条自动保存链路
    onReviewChanged() {
      this.onDocModified()
    },

    // ---- EvidenceLink：改字 stale 核对（spec §4.4，dev-board#105） --------------
    // 状态机在 composables/useEvidenceAnchors.js（判定 / 回写 / 调度 / 重入 defer），
    // 这里只接线：缓存 _evidenceCache、executor、REST、StaleQueue 与提示条。
    evidenceIds() {
      const pid = Number(this.projectId) || null
      const did = this.file && Number(this.file.id) || null
      return pid && did ? { pid, did } : null
    },
    ensureAnchorChecker() {
      if (this._anchorChecker) return this._anchorChecker
      if (!this._staleQueue) this._staleQueue = new StaleQueue()
      this._anchorChecker = createAnchorChecker({
        getCache: () => this._evidenceCache,
        exec: (action, params) => this.executor.executeCommand(action, params),
        report: (reports) => { const ids = this.evidenceIds(); return reportEvidenceAnchors(ids.pid, ids.did, reports) },
        hash: anchorHash,
        isBusy: () => this._cmdBusy > 0,
        canRun: () => !!(this.executor && this.ready && !this.docLoadFailed && !this._reloading && this.evidenceIds()),
        onStale: (hits) => this.onAnchorStale(hits),
        onChanged: () => { const ids = this.evidenceIds(); if (ids) { try { uni.$emit(EVIDENCE_CHANGED_EVENT, { docFileId: ids.did, source: 'editor' }) } catch (e) { /* ignore */ } } },
        log: (m) => this.appendLog(m),
      })
      return this._anchorChecker
    },
    async initEvidence() {
      const ids = this.evidenceIds()
      if (!ids) return
      this.ensureAnchorChecker()
      if (!this._evidenceUnsub) {
        const handler = (p) => {
          if (!p || p.source === 'editor') return
          const cur = this.evidenceIds()
          if (cur && (!p.docFileId || Number(p.docFileId) === cur.did)) this.loadEvidenceCache()
        }
        try { uni.$on(EVIDENCE_CHANGED_EVENT, handler) } catch (e) { /* ignore */ }
        this._evidenceUnsub = () => { try { uni.$off(EVIDENCE_CHANGED_EVENT, handler) } catch (e) { /* ignore */ } }
      }
      await this.loadEvidenceCache()
      if (!this._evidenceCache || !this._evidenceCache.length) return
      if (this.docKind === 'writer' && this.executor && !this.docLoadFailed && this.canWrite) {
        try {
          const r = await this.executor.executeCommand('adopt_legacy_links', {})
          if (r && r.success && Array.isArray(r.adopted) && r.adopted.length) {
            this.appendLog('adopt_legacy_links: ' + r.adopted.length + ' adopted, ' + (r.skipped || 0) + ' skipped')
            this.onDocModified() // 套了书签 = 文档改了，要落盘
          }
        } catch (e) { this.appendLog('adopt_legacy_links failed: ' + (e && e.message ? e.message : e)) }
      }
      await this._anchorChecker.run()
    },
    async loadEvidenceCache() {
      const ids = this.evidenceIds()
      if (!ids) { this._evidenceCache = []; return }
      try {
        const r = await listEvidenceLinks(ids.pid, { docFileId: ids.did })
        const list = Array.isArray(r) ? r : (r && Array.isArray(r.data) ? r.data : [])
        // 只有还是同一份文档时才采信（await 期间可能换了文件）
        const now = this.evidenceIds()
        if (now && now.did === ids.did) this._evidenceCache = list
      } catch (e) {
        this.appendLog('evidence cache load failed: ' + (e && e.message ? e.message : e))
      }
    },
    scheduleAnchorCheck() {
      if (this._anchorChecker) this._anchorChecker.schedule()
    },
    // 核对判出新的 stale：经 StaleQueue 合并（同 key 3s 一次、忽略过的不弹）后进提示条
    onAnchorStale(hits) {
      for (const s of hits) this._staleQueue.offer(s.linkKey, s.text)
      const flushed = this._staleQueue.flush()
      if (!flushed.length) return
      const byKey = new Map((this._evidenceCache || []).map((l) => [l.linkKey, l]))
      const merged = new Map(this.staleItems.map((x) => [x.linkKey, x]))
      for (const f of flushed) merged.set(f.linkKey, { linkKey: f.linkKey, text: f.text, link: byKey.get(f.linkKey) })
      this.staleItems = [...merged.values()]
    },
    // 提示条「保留关联」：先向 worker 要文档里现在的文字，要不到才用弹条时记下的（F2）
    async onStaleKeep(linkKeys) {
      const ids = this.evidenceIds()
      if (!ids) return
      const keys = Array.isArray(linkKeys) ? linkKeys : [linkKeys]
      let any = false
      for (const key of keys) {
        const item = this.staleItems.find((x) => x.linkKey === key)
        try {
          const cur = this.executor
            ? await resolveKeepText((a, p) => this.executor.executeCommand(a, p), key, item ? item.text : null)
            : { text: item ? item.text : null, gone: false }
          if (cur.gone) {
            // 文字已经没了：不能 keep 成 active，交给下一轮核对转 orphan，面板里再「重新指定」
            uni.showToast({ title: this.$t('evidence.keepGone'), icon: 'none' })
            this.staleItems = this.staleItems.filter((x) => x.linkKey !== key)
            this.scheduleAnchorCheck()
            continue
          }
          const updated = await keepEvidenceAnchor(ids.pid, key, cur.text)
          if (updated && this._evidenceCache) {
            this._evidenceCache = this._evidenceCache.map((l) => (l.linkKey === key ? updated : l))
          }
          any = true
        } catch (e) {
          this.appendLog('keep anchor failed: ' + (e && e.message ? e.message : e))
        }
        this.staleItems = this.staleItems.filter((x) => x.linkKey !== key)
      }
      if (any) { try { uni.$emit(EVIDENCE_CHANGED_EVENT, { docFileId: ids.did, source: 'editor' }) } catch (e) { /* ignore */ } }
    },
    // 提示条「忽略」：本会话不再为这些 linkKey 弹；状态仍是 stale，面板照常亮黄
    onStaleIgnore(linkKeys) {
      const keys = Array.isArray(linkKeys) ? linkKeys : [linkKeys]
      for (const key of keys) { if (this._staleQueue) this._staleQueue.ignore(key) }
      this.staleItems = this.staleItems.filter((x) => !keys.includes(x.linkKey))
    },
    // 底稿页 / 提示条「查看底稿」→ 宿主打开并定位 {fileId, locator, linkKey, targetId}
    onEvidenceLocate(payload) {
      if (!payload || !payload.fileId) return
      this.$emit('open-evidence-target', payload)
    },
    showEditNotApplied(result, opts) {
      // The persistent localized read-only line already explains this refusal.
      if (result?.code === 'FORMAT_READ_ONLY') { this.inputError = ''; this.inputErrorTitle = ''; return }
      if (result?.undone === 0 || result?.redone === 0) return // 没有可撤销 / 重做的步骤，不是修改失败
      const notice = editNotAppliedNotice(result, opts, { t: this.$t, te: this.$te, locale: this.$i18n.locale })
      this.inputErrorTitle = notice.title
      this.inputError = notice.reason
    },
    // 宿主广播「这份文档刚被 AI 写过一笔」（dev-board#460）。只刷自己这一份：
    // 保活池里同时挂着好几个编辑器实例，别的实例跟着重读纯属浪费 office 线程。
    // 面板是 v-if，没开就没有要刷的东西。
    onDocMutatedEvent(payload) {
      if (!this.file) return
      const fid = payload && payload.fileId
      if (fid != null && String(fid) !== String(this.file.id)) return
      this.inputError = ''
      this.navigationStructureKey++
      this.navigationContentKey++
      this.uiRefreshKey++
      // 这里只接 AI 写入完成通知，不接人工补全的 modified，避免关闭它自己的资料提示。
      if (this._transportSend) this._transportSend({ __lo: 'lo-relay', type: 'writing-invalidate' })
      if (this.reviewOpen) {
        // 此次即时刷新已覆盖此前 modified；避免停笔计时器再重读同一批修订。
        clearTimeout(this._reviewRefreshTimer)
        this.reviewRefreshKey++
      }
    },
    onDocEditFailed({ fileId, result, source } = {}) {
      if (this.file && String(fileId) === String(this.file.id)) this.showEditNotApplied(result, { source: source === 'user' ? 'user' : 'ai' })
    },
    // PPT Present (patrol 1202-2210): the show plays full screen — the editor (toolbar with the show
    // controls + canvas) fills the screen; the slide strip follows the show. Leaving full screen
    // (Esc, system gesture) ends the show; ending the show leaves full screen.
    onSlideshow({ phase, slideNumber, slideCount } = {}) {
      const el = this.$el
      if (phase === 'starting') {
        this.presenting = true
        if (typeof document !== 'undefined' && !document.fullscreenElement && el?.requestFullscreen) {
          if (!this._onFullscreenChange) {
            this._onFullscreenChange = () => {
              if (this.presenting && document.fullscreenElement !== this.$el) {
                this.presenting = false
                this.$refs.toolbar?.controlSlideshow('end')
              }
            }
            document.addEventListener('fullscreenchange', this._onFullscreenChange)
          }
          Promise.resolve(el.requestFullscreen()).catch(() => { /* denied: the show still plays in the pane */ })
        }
      } else if (phase === 'running') {
        if (slideNumber) this.navigationCurrentItem = { activeId: slideNumber, itemCount: slideCount }
      } else if (phase === 'ended') {
        this.presenting = false
        if (typeof document !== 'undefined' && document.fullscreenElement && document.fullscreenElement === el) {
          Promise.resolve(document.exitFullscreen()).catch(() => {})
        }
      }
    },
    onToolbarState(state) {
      if (state?.success && state.calc) this.navigationCurrentItem = { activeId: state.calc.sheetName, itemCount: state.calc.sheetCount }
      else if (state?.success && state.impress) this.navigationCurrentItem = { activeId: state.impress.slideNumber, itemCount: state.impress.slideCount }
      this.$emit('menu-state')
    },
    canRunNavigationWork() {
      return this.active && this.ready && !this.dirty && !this.saving && !this._reloading
        && !this._cmdBusy && Date.now() - (this._lastInteractionAt || 0) >= 700
    },
    onOfficeNavigate() {
      this.uiRefreshKey++
      this.$emit('menu-state')
    },
    onDocModified() {
      // docLoadFailed：画布上是空白 boot 文档，标脏会引发空文档覆盖真文件
      if (!this.ready || !this.file || this.docLoadFailed || this._checkpointInvalidated || this.formatReadOnly) return
      // 重载窗口期（版本退回 / 检查点恢复正在换文档）里的 modified 一律丢弃：
      // 它描述的是即将被替换掉的旧文档，标脏只会让 autosave 把旧内容传回去。
      if (this._reloading || this._saveDiscarded) return
      if (this.localSaveReason === 'DOCX_INVALID_XML' && this._savePaused) {
        this._savePaused = false
        this._dirtySince = Date.now()
      }
      // A toolbar command that lands clears the notice above the document, but not one naming characters just lost.
      if (!this.inputError && this._lostInput && Date.now() - this._lostInput.at < 10000) {
        this.inputErrorTitle = this._lostInput.title
        this.inputError = this._lostInput.msg
      }
      this._lastInteractionAt = Date.now()
      this.navigationContentKey++
      const wasEdited = this.editedThisSession
      this.editedThisSession = true
      this.dirty = true
      this._officeDraftCurrent = false
      this.savedCopyName = '' // the copy no longer holds everything
      if (!wasEdited) {
        this._inlineReviewHost?.setBallSuppressed?.(this.shouldSuppressInlineReviewBall())
      }
      this._writingHost?.modified()
      this._inlineReviewHost?.modified()
      if (!this._dirtySince) this._dirtySince = Date.now()
      this.scheduleAutoSave()
      this.scheduleAnchorCheck()
      // 文档变了（打字 / AI 改动）——面板开着就刷新，别让它显示过期清单。
      // 停笔后再刷：整份修订/批注清单要在 office 线程上逐条读，每敲一下就读会让
      // 下一个字（含中文确认）排在它后面才上屏。AI 写入另走 onDocMutatedEvent。
      if (this.reviewOpen) {
        clearTimeout(this._reviewRefreshTimer)
        this._reviewRefreshTimer = setTimeout(() => { if (this.reviewOpen) this.reviewRefreshKey++ }, 1000)
      }
      // 工具栏激活态也可能变了（AI 改了格式、用户敲了字）
      this.uiRefreshKey++
    },
    scheduleAutoSave() {
      // Past the 15 s limit the look already due stays due: keys closer together than its 200 ms would put it off for
      // as long as the typing lasts (dev-board#3178).
      const elapsed = Date.now() - this._dirtySince
      if (this._saveTimer && this._dirtySince && elapsed > 14800) return
      clearTimeout(this._saveTimer)
      this._saveTimer = undefined
      if (this._docCrypto?.legacy || this.legacyImport || this.formatReadOnly) return
      if (this.savedCopyName || this._savePaused || this._saveDiscarded || this._flushPromise || this._pendingReload) return
      const delay = Math.max(200, Math.min(2500, 15000 - elapsed))
      this._saveTimer = setTimeout(() => this.autoSave(), delay)
    },
    async autoSave() {
      this._saveTimer = undefined
      if (!this.dirty || this.savedCopyName || this._savePaused || this._saveDiscarded || this._flushPromise || this._pendingReload) return
      if (this.saving) { this.scheduleAutoSave(); return } // a save is in flight — retry after it
      if (pointerHoldsSave(this._pointerDownAt, this._pointerUpAt, Date.now())) {
        clearTimeout(this._saveTimer)
        this._saveTimer = setTimeout(() => this.autoSave(), 150)
        return
      }
      // 假死根因修复：export_document 是全文档同步序列化，跑在 office 线程上会把
      // Qt 事件循环（滚动/输入/重绘）整段冻住。AI 修订风暴期间 modify 不断，旧的
      // 15s max-wait 会把导出硬塞进风暴中间 → 用户「完全无法滚动的假死」。
      // 改为：命令在飞或刚结束（<1.5s）时让路、等空闲窗口再导出；只有脏数据
      // 超过上限才强制保存（崩溃丢失上限，数字见 autoSaveGate）：AI 命令在飞时 60s，
      // 用户输入时 10s，慢导出按上次导出耗时的 40 倍、夹在 10–60s（dev-board#3178）。
      const dirtyAge = this._dirtySince ? Date.now() - this._dirtySince : 0
      const sinceCmd = Date.now() - Math.max(this._lastCmdAt || 0, this._lastInteractionAt || 0)
      // 大文档整篇导出本身就要十几秒（150 页基准 12–17s），期间输入冻住；上限至少取
      // 上次导出耗时的 4 倍，冻住的时间不超过编辑时间的约五分之一。
      // 空闲门随导出耗时伸缩（office-tier1 O8）：14MB 演示文稿一次导出冻住 2.5–4s，固定 1.5s 空闲门让
      // 每次停笔都触发一次冻结（逐字慢打实测每键 ~3.4s 才上屏）。改为上次导出耗时的 2 倍、夹在 1.5–8s；
      // 小文件不变。崩溃丢失上限仍由 forceAfter 兜底。慢导出（≥250ms）另见 autoSaveGate（dev-board#2169）。
      const { idleMs: idleNeeded, forceAfterMs: forceAfter } = autoSaveGate(this._lastExportMs, this._cmdBusy > 0)
      if ((this._cmdBusy > 0 || sinceCmd < idleNeeded) && dirtyAge < forceAfter) {
        clearTimeout(this._saveTimer)
        this._saveTimer = setTimeout(() => this.autoSave(), 2000)
        return
      }
      const inputSeq = this._userInputSeq || 0
      const crashSeq = this._crashSeq || 0
      this.dirty = false
      this._dirtySince = 0
      const ok = await this.saveDocument({ trackSnapshot: true, allowQuestion: false })
      // The engine stopped meanwhile: the outcome is about the lost document, only edits made since are left to save.
      if ((this._crashSeq || 0) !== crashSeq) { if (this.dirty) this.scheduleAutoSave(); return }
      // user-input 也包括滚动和选格；序号变化时先复核，只有 cell-edit 才显示单元格编辑提示。
      if (ok && this.docKind === 'calc' && (this._userInputSeq || 0) !== inputSeq && !this._calcCellEditLive) {
        this.dirty = true
        this._dirtySince = Date.now()
      }
      if (!ok && !this._saveDiscarded && this._savePending) {
        // #2657: input still being typed in: stays dirty, saved again when the edit ends (that reports a change)
        this.dirty = true
        return
      }
      if (!ok && !this._saveDiscarded && this.officeLossWaiting) { this.dirty = true; return }
      if (!ok && this._keptInCopy) {
        // dev-board#2775: written to the copy. Autosave goes on, always to that copy.
        this.scheduleAutoSave()
        return
      }
      if (!ok && !this._saveDiscarded) {
        // 失败后停掉打字防抖的排程，改由 armSaveRetry 按退避重试（只对安全的失败类别）；
        // 引擎超时要先等在途导出结清，不能每 15 秒再堆一笔导出。
        this.dirty = true
        this._savePaused = true
        this.armSaveRetry()
      }
      if (this.dirty) this.scheduleAutoSave()
    },
    // commitCell: the user asked to save (Cmd+S, the retry link): an Excel cell still being typed into is committed
    // first (dev-board#2825). Automatic retries leave it alone.
    // An Excel commit asked for while an autosave export is running is not dropped: flushSave waits for that save and
    // then commits and saves (dev-board#2825 r2). Word and PPT return at once while saving, as before.
    // keepTyping (the retry link, which hands the keyboard back to the document): typing on continues that cell.
    async retrySave({ commitCell = false, keepTyping = false, allowQuestion = true } = {}) {
      const commit = !!commitCell && this.docKind === 'calc'
      if ((this.saving && !commit) || this._saveDiscarded) return false
      clearTimeout(this._saveRetryTimer)
      this._saveRetryTimer = null
      this._savePaused = false
      return this.flushSave({ commitCell, keepTyping, allowQuestion })
    },
    // B7：保存失败后的有界退避自动重试。只对两类失败开放——服务端明确未开始写入
    // （版本忙），或结果不明但有保存序号围栏兜底的上传（网络/超时/5xx：迟到的旧上传会被
    // 后端以 STALE_SAVE 拒绝）；以及引擎导出超时（先等在途导出结清）。被移动/404、权限、
    // 放弃、检查点失效/待重载、装载失败一律不排，只留手动「重试保存」。
    armSaveRetry() {
      clearTimeout(this._saveRetryTimer)
      this._saveRetryTimer = null
      this.saveRetryDelaySec = 0
      if (!this._saveRetryKind || !this.saveRetryAllowed()) return
      const attempt = this._saveRetryAttempt || 0
      const delay = SAVE_RETRY_DELAYS_MS[Math.min(attempt, SAVE_RETRY_DELAYS_MS.length - 1)]
      this._saveRetryAttempt = attempt + 1
      this.saveRetryDelaySec = delay / 1000
      this._saveRetryTimer = setTimeout(() => { this._saveRetryTimer = null; this.autoRetrySave() }, delay)
    },
    saveRetryAllowed() {
      return this.statusKey === 'saveFailed' && this._savePaused && !this._saveDiscarded && !this._checkpointInvalidated &&
        !this._pendingReload && !this._reloading && !this.docLoadFailed && !this._backendHealthDisposed
    },
    async autoRetrySave() {
      if (!this._saveRetryKind || !this.saveRetryAllowed() || this.saving || this._flushPromise) return false
      if (this._exportUnsettled) {
        // office 线程串行执行命令：探针有回应 = 超时的那笔导出已经结束，再导出不会叠加。
        let probe = null
        try { probe = await this.executor?.executeCommand('get_doc_kind', {}, { background: true }) } catch (e) { /* 仍未结清 */ }
        if (!probe?.success) { this.armSaveRetry(); return false }
        this._exportUnsettled = false
        if (!this.saveRetryAllowed() || this.saving || this._flushPromise) return false
      }
      return this.retrySave({ allowQuestion: false })
    },
    // 用户明确放弃后关闭上传闸；迟到的导出不能把已关闭的旧副本写回磁盘。
    discardPendingSave() {
      this.invalidateBackendSaveHint()
      this._saveDiscarded = true
      this._savePaused = true
      clearTimeout(this._saveTimer)
      this._saveTimer = undefined
      clearTimeout(this._saveRetryTimer)
      this.saveRetryDelaySec = 0
      if (this._saveXhr) this._saveXhr.abort()
    },
    // #2657: the engine reports a change one hop after it happens (worker → editor page → here). Cmd+S, closing the tab
    // or quitting right after a click that commits the typing (another Excel cell, outside a PPT text box) could find
    // the editor still clean, save nothing and report it saved. One round trip to the engine first: the engine applies
    // input it has not handled yet, and every 'modified' it sent before answering has been handled here (one channel,
    // in order) by the time the answer arrives.
    // Returns true only when the engine has answered that it settled (or there is nothing to ask: no engine yet, a
    // failed load, the native engine, which has no such request). A timeout, an error or an unknown outcome is false:
    // the caller keeps the editor (close and quit then stop or offer to discard) instead of taking clean as proven.
    // final (the tab closes, the app quits): a PPT text still being edited is ended first so its text is committed.
    // _settleCode keeps the engine's reason when it answered not settled (CELL_EDIT_NOT_ENDED, TEXT_EDIT_UNKNOWN, ...),
    // else null.
    // commitCell (an explicit save of an Excel sheet: Cmd+S, closing the tab, quitting, dev-board#2825): the engine
    // commits the cell still being typed into, the way Enter does, and the editor turns dirty so it is saved.
    // Never while an input method is composing: the phrase being composed is not in the cell yet, and committing the
    // cell under it would make the phrase start a new entry that replaces the cell when it commits. Composing in a
    // sheet is answered with the "cell still being edited, press Enter" hint and the save is not taken as holding it.
    // ime: the composition state when the flush started ({composing, seq}). A composition open then, or one that began
    // since, has put its phrase into the cell as a new entry (or will): the cell is never committed for that save, and
    // the engine's own answer reports the cell still being edited (dev-board#2825 r2).
    async settleEngineInput({ final = false, commitCell = false, keepTyping = false, ime = null } = {}) {
      this._settleCode = null
      const asked = Date.now()
      if (!this.executor || !this.ready || this.docLoadFailed || this._nativeSurface) return true
      // a composition that has not been committed yet would arrive after the answer
      if (!(await this.waitImeCommitted())) {
        if (this.docKind === 'calc') this._settleCode = 'CELL_EDIT_NOT_ENDED'
        return false
      }
      try {
        // a composition that ended just before the save (or since) may have left unpicked pinyin in the cell
        const endedJustBefore = !!this._imeEndedAt && (Date.now() - this._imeEndedAt < IME_END_COMMIT_GUARD_MS || (!!ime && ime.at - this._imeEndedAt < IME_END_COMMIT_GUARD_MS))
        // the user typed (or composed) since the save request (it waited for an autosave export or an earlier flush):
        // Enter now would land in the middle of that input, so this save does not commit (the next Cmd+S does). The
        // editor page reports every input separately from the 100 ms-throttled idle activity message
        const typedSince = !!ime && typeof ime.input === 'number' && (this._userInputSeq || 0) !== ime.input
        const composedSince = !!ime && (ime.composing || (this._imeCompositionSeq || 0) !== ime.seq || endedJustBefore || typedSince)
        const commit = !!commitCell && this.docKind === 'calc' && !composedSince
        const r = await this.executor.executeCommand('get_doc_kind', { settle: true, endTextEdit: !!final, ...(commit ? { commitCell: true } : {}), ...(commit && keepTyping ? { keepTyping: true } : {}) }, { background: true, timeoutMs: 5000 })
        if (r && r.success === true && r.settled === false && typeof r.code === 'string') this._settleCode = r.code
        // characters found lost while it settled: not done, so that a closing tab stays and the notice can be read
        const settled = !!(r && r.success === true && r.settled === true) && !(this._lostInput?.at >= asked)
        // changed: input reached the engine since its last export (PPT native keys report no modified). The host may
        // never have heard of it; mark the document unsaved so the caller's flush saves it (0.98.1).
        if (settled && r.changed === true) this.onDocModified()
        // the commit's own 'modified' may still be on its way (or fall in the relay's 500 ms throttle): dirty now, so
        // this flush saves it; runFlush saves at once, no autosave timer
        if (r && r.success === true && r.committedCell === true) {
          this.calcCellEditing = false
          this._calcCellEditLive = false
          this.onDocModified()
          clearTimeout(this._saveTimer)
          this._saveTimer = undefined
        }
        return settled
      } catch (e) { return false }
    },
    // The browser still composing (IME): its phrase is not in the document yet. Waits up to 1.5 s for it to commit.
    async waitImeCommitted() {
      if (!this.imeComposingNow()) return true
      const until = Date.now() + 1500
      while (this.imeComposingNow() && Date.now() < until) await new Promise((r) => setTimeout(r, 50))
      return !this.imeComposingNow()
    },
    // Composing, unless its end was lost: no IME event for IME_LOST_END_MS (finding 7) ends it here. Every save and
    // settle asks through waitImeCommitted, so the first one after the loss also unblocks the engine renew checks.
    imeComposingNow() {
      if (!this._imeComposing) return false
      if (!this._imeComposingAt) this._imeComposingAt = Date.now()
      if (Date.now() - this._imeComposingAt < IME_LOST_END_MS) return true
      this._imeComposing = false
      this.appendLog('IME: no composition event for ' + Math.round((Date.now() - this._imeComposingAt) / 1000) + ' s; its end was lost, taken as ended')
      return false
    },
    // #2657 R3: the latest input could not be confirmed saved (the engine did not answer the settle, or a composition
    // did not commit). Never left showing "saved": the bar says the latest
    // changes are not saved yet, with the retry link. No automatic retry (no export loop); the next edit saves again.
    markLatestUnsaved() {
      this.latestUnsaved = true
      if (this.statusKey === 'ready' || this.statusKey === 'saving') this.statusKey = 'saveFailed'
    },
    // #2657 block 2: the save could not be read back: "could not confirm it was saved", never "saved".
    markSaveUnconfirmed() {
      this.saveUnconfirmed = true
      if (this.statusKey === 'ready' || this.statusKey === 'saving') this.statusKey = 'saveFailed'
    },
    // Reads the latest input back from exported bytes: 'ok' | 'missing' | 'unknown' | 'pending' | 'none' (nothing to
    // check: no verify, e.g. nothing typed, or a Word document).
    async savedInputCheck(bytes, verify) {
      if (!verify) return 'none'
      if (verify.pending) return 'pending'
      const has = await exportHasLatestInput(bytes, verify)
      return has === true ? 'ok' : has === false ? 'missing' : 'unknown'
    },
    // Flush before unmount. 关闭方可给等待预算；超时返回 false，不自动丢文档。
    // final (closing the tab, quitting, leaving): the engine's input is settled and a PPT text edit ended even when the
    // editor is already dirty (#2657 R1), and a final caller never settles for an ordinary flush already running: its
    // own final flush runs after that one.
    // commitCell (Cmd+S, the retry link; final implies it): an Excel cell still being typed into is committed before the
    // save (dev-board#2825). Other ordinary flushes (page hidden, AI prep, eviction) leave the user's cell alone.
    async flushSave({ timeoutMs, final = false, commitCell = false, keepTyping = false, allowQuestion = final } = {}) {
      if (this._pendingReload) return false
      clearTimeout(this._saveTimer)
      this._saveTimer = undefined
      // the commit and the flush chaining it needs are for Excel only: Word and PPT flushes chain exactly as before
      const commit = this.docKind === 'calc' && !!(final || commitCell)
      if (!this._flushPromise || (final && !this._flushFinal) || (commit && !this._flushCommit) ||
          (allowQuestion && !this._flushQuestion)) {
        const prev = this._flushPromise
        // Queued only to be able to ask about lost content: a running flush that saved everything leaves nothing to ask,
        // so the explicit save rides on it (dev-board#2825 r2, #2891).
        const onlyToAsk = !!prev && !(final && !this._flushFinal) && !(commit && !this._flushCommit)
        const ime = { composing: this.imeComposingNow(), seq: this._imeCompositionSeq || 0, at: Date.now(), input: this._userInputSeq || 0 }
        const mine = (async () => {
          let saved = false
          if (prev) { try { saved = await prev } catch (e) { /* its own caller reports it */ } }
          if (onlyToAsk && saved && !this.dirty) return saved
          return this.runFlush(final, commit, ime, allowQuestion, keepTyping)
        })().finally(() => {
          if (this._flushPromise !== mine) return
          this._flushPromise = null
          this._flushFinal = false
          this._flushCommit = false
          this._flushQuestion = false
          // flush 等待期间的新输入曾被闸挡住排程；保留标签后必须补排。final 仍有未提交单元格时不反复导出旧字节；
          // 上传期间已按 Enter 提交的 dirty 单元格则恢复自动保存。
          if (this.dirty && !(final && this.docKind === 'calc' && this.latestUnsaved && this.calcCellEditing)) this.scheduleAutoSave()
        })
        this._flushPromise = mine
        this._flushFinal = !!final
        this._flushCommit = commit
        this._flushQuestion = !!allowQuestion
      }
      const pending = this._flushPromise
      if (!(timeoutMs > 0)) return pending
      let timer
      try {
        return await Promise.race([
          pending,
          new Promise((resolve) => { timer = setTimeout(() => { if (final) this.markLatestUnsaved(); resolve(false) }, timeoutMs) }),
        ])
      } finally { clearTimeout(timer) }
    },
    async runFlush(final, commitCell = false, ime = null, allowQuestion = final, keepTyping = false) {
      if (final && this._inputHandoff) {
        // Before eviction or close confirms the model is saved, settle buffered/replaying tab-switch keys:
        // inactive editors drop un-replayed keys with an explicit notice; any in-flight replay finishes or aborts
        // before settleEngineInput runs so keys either land and save here or report dropped — never lost silently.
        if (!this.isEditorInputActive()) this._inputHandoff.deactivate('switched')
        if (this._handoffReplayPromise) {
          let timer
          const done = await Promise.race([
            Promise.resolve(this._handoffReplayPromise).then(() => true, () => true),
            new Promise((r) => { timer = setTimeout(() => r(false), 5000) }),
          ])
          clearTimeout(timer)
          if (!done) { this.markLatestUnsaved(); return false }
        }
        if (this._inputHandoff.pendingCount() > 0) this._inputHandoff.failAndDrop('switched', { keepArmed: true })
      }
      while (this.saving && !this._saveDiscarded) await new Promise((r) => setTimeout(r, 100))
      if (this._saveDiscarded) return false
      if (this._anchorChecker) { try { await this._anchorChecker.flush() } catch (e) { /* 结账失败不拦保存 */ } }
      if (this._saveDiscarded) return false
      // a clean-looking editor asks the engine first (Cmd+S right after the click that committed the typing); a final
      // flush always does, dirty or not; a dirty ordinary flush still waits for a composition to commit
      const wasDirty = this.dirty
      let settled = true, settleCode = null
      // an explicit save of a dirty sheet settles too, so the cell still being typed into is committed into the save
      // (dev-board#2825); a dirty Word / PPT ordinary flush keeps the old path
      // keys that wait behind a click are not in an export yet
      const waiting = !!this._inputWaiting?.keys || this.keysAskedAbout()
      if (final || !this.dirty || waiting || this.savedCopyName || (commitCell && this.docKind === 'calc')) {
        settled = await this.settleEngineInput({ final, commitCell, keepTyping, ime }); settleCode = this._settleCode
      } else settled = await this.waitImeCommitted()
      if (this._saveDiscarded) return false
      // dev-board#2775: the copy already holds everything (the engine just confirmed nothing newer): no second write.
      // false, still dirty: the file itself was not saved, so the caller asks before it lets the editor go.
      if (this.dirty && this.savedCopyName && settled) return false
      if (this.dirty) {
        const crashSeq = this._crashSeq || 0
        this.dirty = false
        this._dirtySince = 0
        const ok = await this.saveDocument({ trackSnapshot: true, allowQuestion })
        if ((this._crashSeq || 0) !== crashSeq) return false // as in autoSave; the caller schedules edits made since
        if (!ok && !this._saveDiscarded && this._savePending) {
          this.dirty = true
          // 已落盘的其它改动保留；final 没等到的单元格输入仍按未保存处理，让关闭方弹出放弃确认。
          if (final && !settled && this.docKind === 'calc') {
            if (settleCode === 'CELL_EDIT_NOT_ENDED') this.calcCellEditing = !!this._calcCellEditLive
            this.markLatestUnsaved()
          }
          return false
        }
        if (!ok && this._keptInCopy) {
          // the latest input was not confirmed to be in the copy: not shown as saved there
          if (final && !settled) { this.savedCopyName = ''; this.markLatestUnsaved() }
          return false
        }
        if (!ok && !this._saveDiscarded) {
          this.dirty = true
          if (!this.officeLossWaiting) { this._savePaused = true; this.armSaveRetry() }
        }
        if (!ok || this.dirty) return false
      }
      // a clean editor's ordinary flush (Cmd+S, LRU eviction, insight prep) that could not confirm the engine's input
      // only reports false: a harmless timeout there must not turn the bar failed and block checkpoint restore (input
      // that does arrive later reports modified and saves as usual). Closing or a dirty editor stays protected.
      if (!settled) {
        // #2657 second block, failure 2: a Calc cell still being typed into (Calc sends no change while it is): its
        // input is not in the model, so nothing it holds is saved, even on a clean sheet. Not committed for the user
        // (Enter is theirs): the bar says so; closing or quitting keeps the editor (false) and is not silently lost.
        if (settleCode === 'CELL_EDIT_NOT_ENDED') this.calcCellEditing = true
        // the engine could not say whether a cell, text, or model is modified: never left showing saved
        if (final || wasDirty || settleCode === 'TEXT_EDIT_UNKNOWN' || settleCode === 'MODIFIED_UNKNOWN') this.markLatestUnsaved()
        return false
      }
      // 上传期间新开的单元格编辑可能尚未报 modified；60 ms 的 cell-edit 定时器之前则只有 user-input 的序号。
      // final 继续按序号保守留标签；普通 flush 只复核保存，滚动和选格不冒充单元格编辑。
      const typedSince = this.docKind === 'calc' && !!ime && typeof ime.input === 'number' && (this._userInputSeq || 0) !== ime.input
      if (this.docKind === 'calc' && (this._calcCellEditLive || (final && typedSince))) {
        this.calcCellEditing = true
        if (final) {
          this.markLatestUnsaved()
          return false
        }
      }
      if (this.calcCellEditing && !this._calcCellEditLive && (!final || !typedSince)) this.calcCellEditing = false
      if (!final && typedSince && !this._calcCellEditLive) {
        this.dirty = true
        this._dirtySince = Date.now()
      }
      if (this._saveDiscarded) return false
      // #2657 F5: a settled flush with nothing left unsaved clears an earlier "latest not saved" (a Cmd+S whose settle
      // timed out); otherwise the bar stays failed and checkpoint restore stays blocked though everything is saved
      if (this.latestUnsaved && !this._latestMismatch && !this.dirty && !this.saving) {
        this.latestUnsaved = false
        if (this.statusKey === 'saveFailed') this.statusKey = 'ready'
      }
      return true
    },
    // ================= 逐段溯源（dev-board#632） =================
    // 数据流：后端按历史算好「每个单元最后是哪一版改的」→ 这里对到画布此刻的段序
    // → 侧栏「溯源」标签。对齐必须做：后端的段序是**落版那一刻**的，律师
    // 手上还没保存的插入/删除会把它推着漂，按 key 硬对会把名字贴到邻段头上。

    /** 只读命令的薄封装：溯源整条是锦上添花，任何失败都只让它静默，不打扰编辑。 */
    async provRun(action, params) {
      if (!this.executor) return null
      try {
        const r = await this.executor.executeCommand(action, params || {}, { background: true })
        return (r && r.success === false) ? null : r
      } catch (e) { return null }
    },
    async loadProvenance() {
      const f = this.file
      if (!this.ready || !f || !f.id || !this.projectId || this.docLoadFailed) return
      this._provSeq = (this._provSeq || 0) + 1
      const seq = this._provSeq
      this.provLoading = true
      try {
        const res = await getProvenance(this.projectId, f.id)
        if (seq !== this._provSeq) return
        const d = (res && res.data) || {}
        // 后端还在算逐段归属（首次对着老文件回溯几百版）：3 秒后再问一次。
        if (d.computing) {
          clearTimeout(this._provRetryTimer)
          this._provRetryTimer = setTimeout(() => { if (seq === this._provSeq) this.loadProvenance() }, 3000)
          return
        }
        this.provUnits = Array.isArray(d.units) ? d.units : []
        this.provTruncated = !!d.truncated
        this.provLoaded = true
        if (this.reviewOpen === false) {
          this._provRowsPending = true
          return
        }
        this._provRowsPending = false
        await this.alignProvenanceRows(seq)
      } catch (e) {
        if (seq !== this._provSeq) return
        // 没开版本记录 / 老服务端 / 这份文件还没进过版本：整条静默收起，不弹错。
        this.provLoaded = false
        this.provUnits = []
        this.provRows = []
      } finally {
        if (seq === this._provSeq) this.provLoading = false
      }
    },
    /** 落版之后重拉（保存成功 / 宿主重载）。防抖：连着敲字会连着保存好几笔。 */
    scheduleProvenanceReload() {
      if (!this.projectId) return
      clearTimeout(this._provReloadTimer)
      this._provReloadTimer = setTimeout(() => this.loadProvenance(), 5000)
    },
    /** 引擎那一侧的全量正文段落（get_document_text 有 500 段 / 15000 字两道预算，要翻页）。 */
    async fetchAllParagraphs() {
      const out = []
      let start = 0
      for (let guard = 0; guard < 40; guard++) {
        const r = await this.provRun('get_document_text', { startParagraph: start, maxParagraphs: 500 })
        if (!r) break
        for (const para of r.paragraphs || []) out.push({ index: para.index, text: para.text })
        const next = Number(r.nextStartParagraph)
        if (!r.truncated || !Number.isFinite(next) || next <= start) break
        start = next
      }
      return out
    },
    async alignProvenanceRows(seq) {
      if (this.docKind !== 'writer') { this.provRows = []; return }
      const paragraphs = await this.fetchAllParagraphs()
      if (seq != null && seq !== this._provSeq) return
      const map = alignProvenance(this.provUnits, paragraphs)
      this.provRows = paragraphs.map((para) => ({
        index: para.index, text: para.text, unit: map.get(para.index) || null,
      }))
    },
    /** 点侧栏里的某一版 → 提交历史标签页定位到那一行。 */
    openProvenanceHistory(payload) {
      const sha = payload && payload.sha
      if (!sha) return
      this.$emit('open-history', { sha, fileId: this.file && this.file.id })
    },

    // Track E: save — export the edited document from the worker (storeToURL →
    // bytes) and persist via the backend upload endpoint (same fileId contract
    // as the download the document was loaded from). Autosave calls this;
    // returns true on success so autoSave can schedule failure retries.
    recordOfficeInput(event) {
      if (!event?.context || event.context !== this._inputRecoveryContext || !this.canWrite || this.formatReadOnly || this._reloading || this._saveDiscarded) return
      try {
        if (!this._inputRecorder) {
          const store = officeInputStore(this.projectId, this.file, this._localContentMetadata)
          this._inputRecorder = createInputRecorder({ write: store.write, fileName: this.file.name, trackPresence: true })
          this.inputRecoverySession = this._inputRecorder.sessionId
        }
        this._inputRecorder.event(event)
      } catch (_) { /* Recovery storage must never affect typing or saving. No text logging. */ }
    },
    onSaveSnapshot(msg) {
      const pending = this._saveSnapshot
      if (!pending || pending.acknowledged || msg.saveSnapshotId !== pending.id || !this.saving ||
          this._saveDiscarded || this._reloading || this._checkpointInvalidated ||
          this.file?.id !== pending.fileId || this.projectId !== pending.projectId ||
          (this._backendSaveContext || 0) !== pending.context ||
          documentCheckpointGeneration(this.projectId, pending.fileId) !== pending.generation) return
      pending.acknowledged = true
      // This ordered worker event precedes export, after earlier queued input.
      // Later modified events still re-dirty the document, including during upload.
      this.dirty = false
      this._dirtySince = 0
    },
    officeSaveQuestion(findings) {
      const issues = [], visible = []
      for (const item of findings) {
        if (['originalStoreFull', 'originalUnavailable', 'originalDamaged', 'inspectionFailed', 'passwordRemoved'].includes(item.kind))
          issues.push(this.$t('editor.officeRecovery.' + item.kind))
        else visible.push(this.$t('editor.officeRecovery.features.' + item.kind))
      }
      if (visible.length) issues.push(this.$t('editor.officeRecovery.loss', { items: [...new Set(visible)].join(this.$t('editor.officeRecovery.listSeparator')) }))
      return [...new Set(issues)].join(' ')
    },
    officeLossConsent() {
      if (!this._officeLossDecision || this._officeLossDocument !== `${this.projectId}:${this.file?.id}:${this._backendSaveContext || 0}`) return []
      return [...this._officeLossDecision.accepted.values()].filter(Boolean)
    },
    async handleOfficeContentLoss(bytes, draft, saveContext, { allowQuestion = true } = {}) {
      if (saveContext !== (this._backendSaveContext || 0) || !this.file?.id || !draft?.context ||
          !draft.findings?.length || this._saveDiscarded || this._reloading) return false
      const file = this.file, projectId = this.projectId
      if (file.uid && file.uid !== draft.context.fileUid) return false
      const documentKey = `${projectId}:${file.id}:${saveContext}`
      const current = () => this.file?.id === file.id && this.projectId === projectId &&
        (this._backendSaveContext || 0) === saveContext && !this._saveDiscarded && !this._reloading
      if (this._officeLossDocument !== documentKey) {
        this._officeLossDocument = documentKey
        this._officeLossDecision = new OfficeLossDecision({
          confirmDraft: confirmOfficeDraft,
          choose: async ({ findings }) => {
            const result = await showDialog({ content: this.officeSaveQuestion(findings),
              showCancel: false, danger: false, confirmText: this.$t('editor.officeRecovery.saveCopy'),
              secondaryText: this.$t(findings.some(item => ['originalStoreFull', 'originalUnavailable', 'originalDamaged'].includes(item.kind))
                ? 'editor.officeRecovery.saveWithoutOriginal' : 'editor.officeRecovery.saveAnyway') })
            if (!current()) return null
            if (result.secondary === true) { this.officeLossWaiting = false; return 'overwrite' }
            return result.confirm === true ? 'copy' : null
          },
          saveCopy: async record => { if (current()) return this.saveOfficeRecoveryCopy(record) },
          retrySave: async () => {
            if (!current()) return
            await new Promise(resolve => setTimeout(resolve, 0))
            if (current()) await this.retrySave()
          },
        })
        this._officeLossDecision.open(documentKey)
      }
      const scope = `${new URL(getFileBytesUrl(file.id), globalThis.location?.href).origin}/${draft.context.actorId}/${projectId}/${draft.context.fileUid}`
      this.officeLossWaiting = true
      this.dirty = true
      this.officeRecoveryError = ''
      this.officeDraftRetained = draft.retained !== false
      this.officeLossFindings = draft.findings
      this.$refs?.officeRecoveryBar?.refresh()
      await this._officeLossDecision.check(bytes, draft.findings, {
        key: `${scope}/${draft.context.documentSession}`, scope, revision: draft.revision,
        sourceSha256: draft.sourceSha256, serverDraft: draft, fileName: file.name,
      }, { allowQuestion })
      return false
    },
    async resolveOfficeLoss(action) {
      const decision = this._officeLossDecision, record = decision?.durable
      if (!record || this._officeLossDocument !== `${this.projectId}:${this.file?.id}:${this._backendSaveContext || 0}`) return false
      if (action === 'copy') return this.saveOfficeRecoveryCopy(record)
      if (action !== 'overwrite') return false
      decision.accept(record.findings)
      this.officeLossWaiting = false
      return this.retrySave()
    },
    async resumeOfficeRecovery(record) {
      if (!this.canWrite || this.formatReadOnly || this.saving || this._reloading ||
          record.projectId !== this.projectId || record.fileId !== this.file?.id) return false
      const overlay = Symbol('office-recovery')
      setGlobalOverlay(true, overlay)
      uni.showLoading({ title: this.$t('editor.officeRecovery.resuming'), mask: true })
      try {
        const flushed = await this.flushSave({ final: true })
        if (!flushed && !(this.officeLossWaiting && this._officeDraftCurrent)) return false
        if (record.projectId !== this.projectId || record.fileId !== this.file?.id) return false
        this._pendingOfficeRecovery = record
        const loaded = await this.reloadFromBackend()
        if (!loaded) return false
        this.onDocModified()
        return true
      } finally { this._pendingOfficeRecovery = null; uni.hideLoading(); setGlobalOverlay(false, overlay) }
    },
    async saveOfficeRecoveryCopy(record) {
      if (!record?.bytes?.length) return false
      const url = URL.createObjectURL(new Blob([record.bytes], { type: 'application/octet-stream' }))
      const link = document.createElement('a')
      link.href = url
      const name = record.fileName || this.file?.name || 'document.docx'
      const extension = ['docx', 'xlsx', 'pptx'].includes(this.file?.fileType) ? this.file.fileType : name.split('.').pop()
      const stem = name.toLowerCase().endsWith('.' + extension) ? name.slice(0, -(extension.length + 1)) : name
      link.download = `${stem} (${this.$t('editor.officeRecovery.copySuffix')}).${extension}`
      document.body.appendChild(link); link.click(); link.remove()
      setTimeout(() => URL.revokeObjectURL(url), 60000)
      // Starting a browser download is not proof it finished. Keep the recovery draft and dirty state.
      return true
    },
    // officeCounts: this save repeats one the server refused, with what officeCountsAfterLoss found (dev-board#3142).
    async saveDocument({ trackSnapshot = false, allowQuestion = true, officeCounts = null } = {}) {
      this._savePending = false
      this._keptInCopy = false
      const f = this.file
      if (!f || !this.executor || this.saving || this._saveDiscarded || this._pendingReload) return false
      // 带密码的旧格式只读（O14b），Office 97 之前的格式同样只读（B10）：不写回原文件，修改走「另存为副本」
      if (this._docCrypto?.legacy || this.legacyImport || this.formatReadOnly) return false
      // 一笔保存开始，之前排的退避重试与「N 秒后重试」文案都作废；只有 catch 里认定的安全失败类别才再排。
      this._saveRetryKind = null
      clearTimeout(this._saveRetryTimer)
      this._saveRetryTimer = null
      this.saveRetryDelaySec = 0
      const generation = documentCheckpointGeneration(this.projectId, f.id)
      const barrier = checkpointSaveBarrier(this.projectId, f.id)
      if ((barrier && !barrier.instances?.includes(this)) ||
          (this._checkpointGeneration != null && this._checkpointGeneration !== generation)) this._checkpointInvalidated = true
      if (barrier) return false
      if (this._checkpointInvalidated) return false
      this._checkpointGeneration = generation
      // 最后一道闸（onDocModified 之外的调用方也拦住）：文档没成功加载，
      // 导出的只会是空白 boot 文档——拒绝覆盖后端真文件。
      if (this.docLoadFailed) { this.appendLog('save blocked: 文档未成功加载，拒绝用空白文档覆盖后端文件'); return false }
      // 重载窗口期一笔都别起：这时候导出的是即将被替换掉的旧文档，而且 export 会
      // 把 office 线程占住、拖慢紧跟着的 load_document。
      if (this._reloading) { this.appendLog('save blocked: 正在重载后端最新内容'); return false }
      const fileId = f.id // 数字主键（dev-board#1035）
      if (!fileId) { this.appendLog('save: file has no id'); return false }
      const lease = beginDocumentSave(this.projectId, fileId)
      if (lease === null) return false
      const crashSeq = this._crashSeq || 0
      const engineLost = () => (this._crashSeq || 0) !== crashSeq
      let safeToOverwrite = true // false only while an HTTP upload has an uncertain outcome
      const saveContext = this._backendSaveContext || 0
      const saveProjectId = this.projectId
      let uploadRecoverySeq = null
      let officeExport = null, officeInputCheck = null, officeInputKind = null, officeCounted = false, officeSettled = 0
      const inputRecorder = this._inputRecorder
      let inputRevision = 0
      const typing = this._typing
      let typedSeq = 0, contentAt = 0
      let textLossKept = false
      this.backendFailedUpload = null
      this.versionSaveBusy = false
      this.localSaveReason = null
      this.savedCopyName = ''
      this.saving = true
      // 固定细栏通过 saving/dirty 显示保存状态；statusKey 保留慢保存的兼容状态。
      // 上一次的「保存失败」不能当成要恢复的状态，这次成功了就该回到就绪。
      // （i18n：判据全部按 statusKey 走，不比较 $t 渲染出的显示串。）
      const prevStatusKey = this.statusKey.endsWith('Failed') ? 'ready' : this.statusKey
      clearTimeout(this._slowSaveTimer)
      this._slowSaveTimer = setTimeout(() => { if (this.saving) this.statusKey = 'saving' }, 2000)
      try {
        // dev-board#2775 (B2): a Word file's first save waits for the open-time text check. This save holds `saving`,
        // so a later save, Cmd+S or a close joins it instead of overtaking it.
        const { entry: verdictEntry, verdict: baseline } = await this.awaitBaselineVerdict(fileId)
        if (engineLost()) return false
        if (baseline && (this._reloading || this._saveDiscarded || this._pendingReload ||
            saveContext !== (this._backendSaveContext || 0) || this.file?.id !== fileId || this.projectId !== saveProjectId)) return false
        const textBaseline = baseline ? { mode: baseline.verdict, sha: baseline.sha || null } : null
        // Resolve the exact earlier upload before exporting anything newer. Its receipt can only
        // clear that operation's checkpoint guard, never an unrelated upload with unknown outcome.
        if (this._localContentPending) {
          const pending = this._localContentPending
          if (pending.fileId !== fileId || pending.projectId !== saveProjectId || pending.generation !== generation ||
              pending.saveContext !== saveContext) throw new Error('保存上下文已变化，请保留当前文档并重新核对')
          lease.setOperationId(pending.operationId)
          safeToOverwrite = false; uploadRecoverySeq = this.backendHealthRecoverySeq || 0
          try { await this.uploadPendingLocalContent(pending) } catch (e) {
            // Refused before anything was written: those bytes will never land. This save's own export replaces them
            // (and counts what the user removed); re-sending them would be refused every time.
            if (e?.saveNotPublished !== true || !e.officeDraft) throw e
            resolveDocumentSaveOperation(saveProjectId, fileId, pending.operationId)
            if (this._localContentPending === pending) this._localContentPending = null
          }
          safeToOverwrite = true; uploadRecoverySeq = null
          if (this._reloading || this._saveDiscarded || saveContext !== (this._backendSaveContext || 0) ||
              this.file?.id !== fileId || this.projectId !== saveProjectId) return false
        }
        const name = f.name || (String(fileId) + '.' + String(f.fileType || 'docx'))
        this.appendLog('▶ export_document「' + name + '」…')
        const tExp = Date.now()
        const exportOnce = async () => {
          inputRevision = inputRecorder?.snapshot() || 0
          typedSeq = typing?.seq() || 0
          contentAt = Date.now()
          const params = { name, fileType: f.fileType }
          if (trackSnapshot) {
            params.saveSnapshotId = this._saveSnapshotSeq = (this._saveSnapshotSeq || 0) + 1
            this._saveSnapshot = { id: params.saveSnapshotId, fileId, projectId: saveProjectId,
              context: saveContext, generation, acknowledged: false }
          }
          if (officeCounts) params.officeCountedAt = { editSession: officeCounts.editSession, editGen: officeCounts.editGen }
          const exporting = this._exporting = { changes: trackSnapshot } // trackSnapshot: this save was started for unsaved changes
          const res = await this.executor.executeCommand('export_document', params).finally(() => { if (this._exporting === exporting) this._exporting = null })
          // only a finished export says how long one takes: a wait that ran out would hold autosave back for minutes
          if (res?.success) this._lastExportMs = Date.now() - tExp
          this.appendLog('  ← export ' + (Date.now() - tExp) + 'ms')
          if (!res || !res.success) throw Object.assign(new Error((res && res.message) || 'export_document returned no success'), { code: res?.code, link: res?.link, copy: res?.copy, reason: res?.reason })
          // Structured clone across the relay hops may surface bytes as
          // Uint8Array / ArrayBuffer / plain array — normalize (mirror of the
          // worker's load_document normalization).
          const raw = res.bytes
          let bytes = null
          if (raw instanceof Uint8Array) bytes = raw
          else if (raw instanceof ArrayBuffer) bytes = new Uint8Array(raw)
          else if (raw && raw.buffer instanceof ArrayBuffer) bytes = new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength)
          else if (Array.isArray(raw)) bytes = new Uint8Array(raw)
          if (!bytes || bytes.length === 0) throw new Error('export produced no bytes')
          // the engine counts in an export only when the document moved on after officeCounts
          if (res.officeFeatures === undefined && officeCounts) res.officeFeatures = officeCounts.officeFeatures
          officeCounted = res.officeFeatures !== undefined
          officeSettled = res.settledRevisions || 0
          res.officeIntent = this.officeModelIntent(res.officeFeatures, officeSettled)
          // Marks of changes that the export could not be given back for certain (utils/docxEngineShape.js).
          if (res.unplacedRevisions > 0) res.officeIntent.unplacedRevisions = res.unplacedRevisions
          return { res, bytes }
        }
        let { res, bytes: u8 } = await exportOnce()
        // #2657 block 2 (owner rule): "saved" only when the latest input is read back from the bytes. Missing: export
        // once more. Once an export was found missing, only a later positive read clears it (_latestMismatch): a
        // second export without anything to check, or one that cannot be read, does not.
        // #2657 finding 3: the engine could not apply typed keys before the export: the latest input is not in these
        // bytes whatever they read back — treated like a missing read (one more export, then "not saved").
        const checkOf = r => r.inputNotApplied ? 'missing' : this.savedInputCheck(u8, r.verify)
        let check = await checkOf(res)
        if (check === 'missing') {
          this._latestMismatch = true
          this.appendLog('save check: the latest input is missing from the export; exporting again')
          if (this._reloading || this._saveDiscarded || engineLost()) return false
          ;({ res, bytes: u8 } = await exportOnce())
          check = await checkOf(res)
        }
        if (check === 'ok') this._latestMismatch = false
        else if (this._latestMismatch && check !== 'pending') check = 'missing'
        if (check !== 'ok' && check !== 'none') this.appendLog('save check: ' + check)
        // dev-board#2262: the loaded document's session and edit generation at export — what these bytes contain.
        // Sent with the upload so the backend can tell whether this save covers the AI's last write.
        const edit = typeof res.editSession === 'string' && res.editSession && Number.isSafeInteger(res.editGen) && res.editGen >= 0
          ? { editSession: res.editSession, editGen: res.editGen } : null
        // 重载闸（版本退回 / 检查点恢复）：export 是在换文档之前启动的，导出的这份
        // 字节就是「后端已被改写掉的那个旧版本 + 用户的在途编辑」。上传出去就等于
        // 把律师刚做的退回覆盖回去——这是数据事故，不是体验问题。丢弃这一笔。
        if (this._reloading || this._saveDiscarded) {
          this.appendLog('save aborted: 正在重载后端最新内容，丢弃这一笔在途导出')
          return false
        }
        // The user edited a formula the engine could not read in full: the file keeps the formula, the edit goes to a copy.
        if (res.formulasLost && textBaseline?.mode === 'clean') textBaseline.mode = 'lossy'
        u8 = await this.toSaveBytes(u8)
        u8 = await this.sealForStorage(u8, fileId)
        if (this._reloading || this._saveDiscarded || checkpointSaveBarrier(this.projectId, fileId) ||
            documentCheckpointGeneration(this.projectId, fileId) !== generation) return false
        officeExport = u8
        officeInputCheck = check
        officeInputKind = res.verify?.kind || null
        this.appendLog('  ← exported ' + u8.length + ' bytes, uploading…')
        const tUpload = Date.now()
        // mustExist=1（BUG-14 / v0.49.0 C4-03）：这份文件磁盘上本来就有（元数据非空，或本会话
        // 已经存过一次），目标路径不在了只能是被外部改名 / 移走——后端据此回 409，
        // 而不是在旧路径把旧文件名重新建出来。新建空白文档的第一笔不带：那时它还不在磁盘上。
        const mustExist = f.fileSize > 0 || this._savedOnce
        safeToOverwrite = false
        uploadRecoverySeq = this.backendHealthRecoverySeq || 0
        if (!this._saveSessionId) this._saveSessionId = globalThis.crypto.randomUUID()
        this._saveSeq = (this._saveSeq || 0) + 1
        if (this._localContentMetadata) {
          const pending = await createLocalContentSave(this._localContentMetadata, u8, edit, textBaseline)
          Object.assign(pending, { fileId, projectId: saveProjectId, generation, saveContext, recoverySession: edit?.editSession || this._saveSessionId, recoveryRevision: this._saveSeq, officeIntent: res.officeIntent })
          if (this._reloading || this._saveDiscarded || checkpointSaveBarrier(this.projectId, fileId) ||
              documentCheckpointGeneration(this.projectId, fileId) !== generation ||
              saveContext !== (this._backendSaveContext || 0) || this.file?.id !== fileId ||
              this.projectId !== saveProjectId) { safeToOverwrite = true; return false }
          this._localContentPending = pending
          lease.setOperationId(pending.operationId)
          await this.uploadPendingLocalContent(pending)
        } else {
          // 保存序号围栏（B7）：同一编辑器实例的会话 id + 单调序号。结果不明的旧上传若迟到，
          // 后端在内容锁内发现本会话已落过更大的序号，回 409 STALE_SAVE 且一个字节都不写——
          // 失败后才能安全地自动重存当前（更新的）内容。走查询参数（同 mustExist），旧后端直接忽略。
          const url = getFileWriteUrl(fileId) + '?' + (mustExist ? 'mustExist=1&' : '') +
            'saveSession=' + encodeURIComponent(this._saveSessionId) + '&saveSeq=' + this._saveSeq +
            (edit ? '&editSession=' + encodeURIComponent(edit.editSession) + '&editGen=' + edit.editGen : '') +
            // dev-board#2775: what this editor loaded or last saved; the backend refuses to write over other content
            (this._diskBase?.fileId === fileId ? '&baseSha256=' + this._diskBase.sha : '') +
            // dev-board#2775: the open-time text check this save is judged against (clean / lossy / none / unchecked)
            (textBaseline ? '&textBaseline=' + encodeURIComponent(textBaseline.mode) +
              (textBaseline.sha ? '&baselineSha=' + textBaseline.sha : '') : '')
          // Only a confirmed pre-publication rejection is safe to retry. Keep the same export
          // and save lease; re-exporting would freeze editing and could mix newer input into it.
          for (let attempt = 0; ; attempt++) {
            safeToOverwrite = false
            try {
              const reply = await this.uploadBytes(url, u8, name, res.officeIntent)
              if (engineLost()) {
                safeToOverwrite = true
                let kept = reply
                try { if (typeof kept === 'string') kept = JSON.parse(kept) } catch { kept = null }
                this.noteLateCopy(kept?.textLoss?.copy?.name)
                return false
              }
              textLossKept = this.noteTextLossCopy(reply, fileId)
              break
            } catch (e) {
              // 本会话更新的一笔已经落盘（只可能比这份字节新），这笔不算失败。
              if (e?.staleSave === true) { this.appendLog('  ← newer save already landed (STALE_SAVE)'); textLossKept = !!this._textLossShownName; break }
              if (e?.officeDraft || e?.saveNotPublished !== true || attempt >= 3) throw e
              safeToOverwrite = true
              this.appendLog('save waiting for version work; retry ' + (attempt + 1))
              await new Promise(resolve => setTimeout(resolve, 1000))
              if (this._reloading || this._saveDiscarded || this._pendingReload || this._checkpointInvalidated ||
                  checkpointSaveBarrier(saveProjectId, fileId) ||
                  documentCheckpointGeneration(saveProjectId, fileId) !== generation ||
                  saveContext !== (this._backendSaveContext || 0) || this.file?.id !== fileId ||
                  this.projectId !== saveProjectId) return false
            }
          }
        }
        safeToOverwrite = true
        if (engineLost()) return false // written, but the reopened document is not what was written
        // dev-board#2775 (B6): the save went to a copy; the file itself was not saved. The document stays dirty and the
        // answer is false (no "saved" signal; closing, switching or quitting ask first), but autosave goes on to the
        // same copy and the bar names it.
        if (textLossKept) {
          const changedSince = this.dirty // edited while this save was on its way
          this.dirty = true
          if (!changedSince) this._dirtySince = 0
          this.statusKey = 'ready'
          this.diskConflictNotKept = false
          // this save's own message (the copy) replaces an earlier save's prompt, as a save to the file itself does
          this.officeLossWaiting = false
          this.officeRecoveryError = ''
          this._invalidDocxCopy = null; this.invalidDocxCopied = false
          this._exportUnsettled = false
          this.latestUnsaved = false
          this.saveUnconfirmed = false
          if (check === 'pending') { this._savePaused = false; this._savePending = true; return false }
          if (check === 'missing' || check === 'unknown') {
            if (check === 'missing') this.markLatestUnsaved()
            else this.markSaveUnconfirmed()
            this._saveRetryKind = 'copy' // written again by the caller's retry, on the same back-off as a failed save
            return false
          }
          typing?.confirm(typedSeq) // what was typed before this export is in the copy, which the recovery notice names
          this._savePaused = false
          this._saveRetryAttempt = 0
          this._keptInCopy = true
          if (!changedSince) this.savedCopyName = this._textLossShownName
          return false
        }
        // Not counted: the last baseline stays until these bytes have been counted. After a question about revisions or
        // comments it does not: the user may have accepted a loss, which the old number would let through once more.
        if (officeCounted || this._officeLossAsked) this._officeModelBaseline = res.officeFeatures || null
        this._officeSettled = officeSettled
        this._officeLossAsked = false
        this.countOfficeBaseline(officeCounted ? null : edit)
        inputRecorder?.saved(inputRevision, check)
        if (check === 'ok' || check === 'none') typing?.confirm(typedSeq)
        this._savedContentAt = contentAt
        this._noticeLoss = null // the words typed below that notice are saved: a later stop does not say it again
        this._savedOnce = true
        // dev-board#3186: written while the second check was still running. If it finds a loss, its notice says this save
        // already wrote the file (kept as opened for "恢复原件"); every later save goes to the copy.
        if (baseline?.pending && verdictEntry && verdictEntry === this._baselineVerdict) {
          verdictEntry.wroteFile = true
          if (verdictEntry.settled?.verdict === 'lossy' && this.openNotice && !this.openNotice.savedBefore) {
            this.openNotice = { ...this.openNotice, savedBefore: true }
            this.openNoticeClosed = false
          }
        }
        this.officeLossWaiting = false
        this.officeRecoveryError = ''
        this.savedThisSession = true
        // dev-board#2775 (B11): this save went to the file itself, so an earlier "saved to a copy" no longer holds
        this.forgetTextLossCopy()
        this.scheduleSlidePreviewCapture(u8)
        this.diskConflictNotKept = false
        // 保存确认后通知项目入口刷新；过期文件/重载中的回执不参与当前状态。
        if (!this._reloading && !this._saveDiscarded && !this._pendingReload && !this._checkpointInvalidated &&
            saveContext === (this._backendSaveContext || 0) && this.file?.id === fileId &&
            this.projectId === saveProjectId && documentCheckpointGeneration(saveProjectId, fileId) === generation) {
          try { uni.$emit('awd:file-saved', { projectId: saveProjectId, fileId }) } catch (e) { /* ignore */ }
        }
        this.appendLog('  ← saved to backend (fileId=' + fileId + ')')
        this._lastSavedAt = Date.now()
        this.scheduleEngineHeapCheck()
        this.noteViewPosition()
        this.appendLog('[perf] save bytes=' + (u8 ? u8.length : 0) + ' export=' + (tUpload - tExp) + 'ms upload=' + (Date.now() - tUpload) + 'ms total=' + (Date.now() - tExp) + 'ms')
        this._savePaused = false
        this._invalidDocxCopy = null; this.invalidDocxCopied = false; this._invalidDocxAsked = false
        this._saveRetryAttempt = 0
        this._exportUnsettled = false
        this.statusKey = prevStatusKey
        this.latestUnsaved = false
        this.saveUnconfirmed = false
        // a Calc cell still being typed in: the same "press Enter" hint as a settle that found it (failure 2)
        this.calcCellEditing = (check === 'pending' && !!(res.verify && res.verify.kind === 'calc')) || (this.docKind === 'calc' && !!this._calcCellEditLive)
        if (check === 'pending') {
          // input not handed to the model yet (a PPT text or a Calc cell still being typed in): the bytes went out, the
          // document stays dirty; the end of the edit reports a change and the next save reads it back
          this._savePending = true
          return false
        }
        if (check === 'missing') { this.markLatestUnsaved(); return false }
        if (check === 'unknown') { this.markSaveUnconfirmed(); return false }
        // 这一笔落到后端之后才会被防抖的 commitNow 收成一版——溯源等它一会儿再重拉。
        this.scheduleProvenanceReload()
        return true
      } catch (e) {
        // The engine stopped while this save was running: its failure is not the reopened document's. Only whether
        // the server may still write these bytes is kept.
        if (engineLost()) {
          if (e?.contentChanged === true || e?.textLossRefused === true || e?.saveNotPublished === true ||
              e?.operationFinished === true) safeToOverwrite = true
          if (e?.contentChanged === true) this.noteLateCopy(e.copy?.name)
          this.appendLog('save from before the crash ended: ' + (e?.message || e))
          return false
        }
        // dev-board#2775: the file was changed on disk (add-in, another program) since this editor loaded it.
        // Nothing was written to it. With a copy, the edits are safe in it: show its name and reload the file.
        if (e?.contentChanged === true && saveContext === (this._backendSaveContext || 0) &&
            this.file?.id === fileId && this.projectId === saveProjectId) {
          safeToOverwrite = true
          this._saveRetryKind = null
          if (e.copy?.name) {
            this.diskConflictCopyName = e.copy.name
            this.statusKey = 'ready'
            this.appendLog('save refused: file changed on disk; edits kept as ' + e.copy.name + ', reloading')
            this.reloadFromBackend()
          } else {
            this.diskConflictNotKept = true
            this.inputErrorTitle = this.$t('editor.diskConflict.title')
            this.inputError = this.$t('editor.diskConflict.notKept')
            this.statusKey = 'saveFailed'
            this.appendLog('save refused: file changed on disk; no copy was made')
          }
          return false
        }
        // One save, one prompt (dev-board#2775): the file check (#2732, at export) runs before the text check (at
        // upload), so a save it stops never reaches the text check. Its message replaces an earlier text-check one.
        if (e?.code === 'DOCX_INVALID_XML') this.textLossCopyName = ''
        // dev-board#2775: the save would have lost text nobody edited and no copy could be made. Nothing was written;
        // the edits stay in the editor, marked unsaved, so closing or switching asks first. One message, in the save bar.
        if (e?.textLossRefused === true && saveContext === (this._backendSaveContext || 0) &&
            this.file?.id === fileId && this.projectId === saveProjectId) {
          safeToOverwrite = true
          this._saveRetryKind = 'copy' // nothing was written: the caller tries again on the back-off
          this.textLossCopyName = ''
          this.diskConflictNotKept = true
          this.localSaveReason = 'TEXT_LOSS_NOT_KEPT'
          this.statusKey = 'saveFailed'
          this.dirty = true
          if (!this._dirtySince) this._dirtySince = Date.now()
          this._savePaused = true
          this.appendLog('save refused (' + e.reason + '); nothing was written')
          return false
        }
        // 引擎已经停了（R-086 OOM 中止）：换引擎恢复接管全部状态，这笔不落 saveFailed、也不排重试，
        // 否则恢复期间状态栏会闪「保存失败」、重试还会去导一台新引擎里的旧内容。
        if (e?.code === 'EDITOR_ENGINE_FAILED' || (e?.code === 'EDITOR_DISPOSED' && this._engineRenewal)) {
          this.appendLog('save aborted: document engine stopped')
          return false
        }
        if (e?.saveNotPublished === true && e?.officeDraft && officeExport &&
            saveContext === (this._backendSaveContext || 0) && this.file?.id === fileId && this.projectId === saveProjectId) {
          safeToOverwrite = true
          if (this._localContentPending) {
            resolveDocumentSaveOperation(saveProjectId, fileId, this._localContentPending.operationId)
            this._localContentPending = null
          }
          if (!officeCounted && !officeCounts) {
            const counts = await this.officeCountsAfterLoss(e.officeDraft, officeSettled)
            if (this._reloading || this._saveDiscarded || saveContext !== (this._backendSaveContext || 0) || this.file?.id !== fileId || this.projectId !== saveProjectId) return false
            // Runs right after `finally` has released this save: export and send again, this time with the counts.
            if (counts) return Promise.resolve().then(() => this.saveDocument({ trackSnapshot, allowQuestion, officeCounts: counts }))
              .then(ok => { if (!ok && !this._saveDiscarded) this.dirty = true; return ok })
          }
          if (e.officeDraft.findings?.some(({ kind }) => kind === 'comments' || kind === 'revisions')) this._officeLossAsked = true
          const candidateCurrent = !this.dirty && (officeInputCheck === 'ok' || officeInputCheck === 'none')
          this._officeDraftCurrent = candidateCurrent && e.officeDraft.retained !== false
          this.dirty = true
          this._saveRetryKind = null
          this._savePaused = false
          this.statusKey = 'ready'
          this.$refs?.officeRecoveryBar?.refresh()
          // The question must not claim that a draft contains input the engine has not applied.
          if (officeInputCheck === 'pending') {
            try { await confirmOfficeDraft({ bytes: officeExport, revision: this._saveSeq, serverDraft: e.officeDraft }) }
            catch (_) { this.officeRecoveryError = 'storageFailed'; this.statusKey = 'saveFailed'; return false }
            if (saveContext !== (this._backendSaveContext || 0) || this.file?.id !== fileId || this.projectId !== saveProjectId) return false
            this._savePending = true; this.calcCellEditing = officeInputKind === 'calc'; return false
          }
          if (officeInputCheck === 'missing') { this.markLatestUnsaved(); return false }
          if (officeInputCheck === 'unknown') { this.markSaveUnconfirmed(); return false }
          try { await this.handleOfficeContentLoss(officeExport, e.officeDraft, saveContext, { allowQuestion: allowQuestion && candidateCurrent }) }
          catch {
            this.officeRecoveryError = 'storageFailed'
            this.statusKey = 'saveFailed'
            this.officeLossWaiting = false
          }
          return false
        }
        // Only the server's explicit pre-publication busy response proves this upload
        // cannot arrive later. Network failures and other statuses retain the write guard.
        if (e?.reason === 'ORIGINAL_STORE_FULL') this.officeRecoveryError = 'storageFull'
        else if (e?.reason === 'ORIGINAL_UNAVAILABLE') this.officeRecoveryError = 'storageFailed'
        const notPublished = uploadRecoverySeq !== null && e?.saveNotPublished === true
        this.localSaveReason = e?.code === 'DOCX_INVALID_XML' ? e.code : this._localContentPending ? e?.reason || null : null
        if (e?.code === 'DOCX_INVALID_XML') this.noteInvalidDocxSave(e.link, e.copy, allowQuestion, e.reason)
        if (notPublished || (e?.operationFinished === true && e.operationId === this._localContentPending?.operationId)) safeToOverwrite = true
        this.versionSaveBusy = (notPublished || e?.reason === 'VERSION_BUSY') && saveContext === (this._backendSaveContext || 0) &&
          this.projectId === saveProjectId && this.file?.id === fileId
        if (uploadRecoverySeq !== null && e?.backendUnavailable && !this._backendHealthDisposed && !this._saveDiscarded && !this._reloading &&
            saveContext === (this._backendSaveContext || 0) && this.projectId === saveProjectId && this.file?.id === fileId) {
          this.backendFailedUpload = { fileId, projectId: saveProjectId, recoverySeq: uploadRecoverySeq }
        }
        // 409 = 文件已被移动 / 改名 / 删除（后端 mustExist 围栏）：单独一个状态，让律师知道
        // 不是网络问题；改动留脏，对账把这一行改指到新路径之后「重试保存」即可落到新文件。
        // 404 = 对账认不出新位置、这一行已出索引（外部删除不进回收站，dev-board#903）——
        // 对已装载的文档同样是「被移走了」，落到同一状态才有「另存为…」出口。
        // 文件（或它所在的文件夹）已移入回收站（dev-board#2024）：后端拒收且一个字节不写。
        // 改动留在编辑器里不丢，提示条给「还原」（还原后补存这些改动）与「关闭」。
        this.statusKey = e?.reason === 'FILE_IN_RECYCLE_BIN' ? 'binnedSaveFailed'
          : e && (e.status === 409 || e.status === 404) ? 'movedSaveFailed' : 'saveFailed'
        // 自动重试资格（B7）：引擎导出超时（导出可能仍在跑，重试前先等它结清）、服务端明确
        // 未开始写入、或上传阶段的网络/超时/5xx（结果不明，靠 saveSeq 围栏挡住迟到旧稿）。
        if (uploadRecoverySeq === null && e?.code === 'EDITOR_RESULT_TIMEOUT') {
          this._exportUnsettled = true
          this._saveRetryKind = 'export'
        } else if (notPublished || this.versionSaveBusy) this._saveRetryKind = 'busy'
        else if (uploadRecoverySeq !== null && e?.backendUnavailable === true) this._saveRetryKind = 'upload'
        this.appendLog('save failed: ' + (e && e.message ? e.message : e))
        return false
      } finally {
        this._saveSnapshot = null
        lease?.finish(safeToOverwrite)
        this.saving = false
        clearTimeout(this._slowSaveTimer)
        // 只收回自己挂上去的「保存中…」；失败态是 catch 里刚设的，必须留着
        if (this.statusKey === 'saving' && !engineLost()) this.statusKey = prevStatusKey
      }
    },
    async uploadPendingLocalContent(pending) {
      let saved
      try {
        saved = await saveLocalContent(pending, {
          headers: { ...(getAuthHeaders() || {}), 'X-AWD-Office-Loss-Consent': this.officeLossConsent().join(','),
            'X-AWD-Recovery-Session': pending.recoverySession || pending.operationId,
            'X-AWD-Recovery-Revision': String(pending.recoveryRevision || 0),
            'X-AWD-Office-Edit-Intent': JSON.stringify(pending.officeIntent || {}) },
          onXhr: (xhr, finished) => {
            if (xhr) this._saveXhr = xhr
            else if (this._saveXhr === finished) this._saveXhr = null
          },
        })
      } catch (e) {
        if (e?.operationFinished === true && e.operationId === pending.operationId) {
          resolveDocumentSaveOperation(pending.projectId, pending.fileId, pending.operationId)
        }
        throw e
      }
      resolveDocumentSaveOperation(pending.projectId, pending.fileId, pending.operationId)
      if (this._localContentPending === pending) {
        if (pending.fileId === this.file?.id && pending.projectId === this.projectId &&
            pending.saveContext === (this._backendSaveContext || 0)) {
          this._localContentMetadata = { ...pending.metadata, sha256: saved.sha256, size: saved.size }
        }
        this._localContentPending = null
      }
    },
    // `copy`: the document as the engine wrote it, when only our own rewriting of it failed.
    noteInvalidDocxSave(link, copy, ask = false, reason = '') {
      this.localSaveReason = 'DOCX_INVALID_XML'
      this.diskConflictNotKept = false // one prompt: its own button replaces an earlier refusal's "Save as…"
      this.invalidDocxLink = link || null
      const held = this._invalidDocxCopy = copy ? { bytes: copy, fileId: this.file?.id, fileName: this.file?.name } : null
      this.invalidDocxCopied = !!held
      this.invalidDocxReason = reason || ''
      this.statusKey = 'saveFailed'
      this.dirty = true
      if (!this._dirtySince) this._dirtySince = Date.now()
      this._savePaused = true
      this._saveRetryKind = null
      if (!held || !ask || this._invalidDocxAsked) return
      this._invalidDocxAsked = true // once per document: the button stays in the bar
      showDialog({ content: this.localContentSaveText, danger: false, confirmText: this.$t('editor.officeRecovery.saveCopy') })
        .then(result => { if (result?.confirm === true) return this.saveInvalidDocxCopy(held) })
    },
    // Like the copy of a save that would lose content: a download, sealed as the file was. The document stays unsaved.
    async saveInvalidDocxCopy(held = this._invalidDocxCopy) {
      if (!held) return false
      try { return await this.saveOfficeRecoveryCopy({ fileName: held.fileName, bytes: await this.sealForStorage(held.bytes, held.fileId) }) }
      catch (e) {
        uni.showToast({ title: this.$t('editor.saveCopyAsFailed', { reason: errorText(e) }), icon: 'none' })
        return false
      }
    },
    // 「另存为…」（BUG-14）：目标文件已被外部移走 / 改名且对账认不出新位置时，重试保存
    // 永远 409。导出当前内容，走与 exportPdf 同一条下载链路（桌面主进程接管成系统
    // 「另存为」对话框，用户自选位置）；绝不上传——旧路径已不存在。项目里那份没有更新，
    // 所以改动仍按未保存算，状态保持不变。
    async saveCopyAs() {
      const f = this.file
      if (!f || !this.executor || !this.ready || this._copyExporting) return false
      this._copyExporting = true
      const name = f.name || 'document.' + String(f.fileType || 'docx')
      let res = null, reason = ''
      try { res = await this.executor.executeCommand('export_document', { name }) }
      catch (e) { reason = (e && e.message) || String(e); if (e?.code === 'DOCX_INVALID_XML') res = { code: e.code, link: e.link, copy: e.copy, reason: e.reason } }
      const raw = res && res.success ? res.bytes : null
      let u8 = null
      if (raw instanceof Uint8Array) u8 = raw
      else if (raw instanceof ArrayBuffer) u8 = new Uint8Array(raw)
      else if (raw && raw.buffer instanceof ArrayBuffer) u8 = new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength)
      else if (Array.isArray(raw)) u8 = new Uint8Array(raw)
      if (!u8 || !u8.length) {
        this._copyExporting = false
        if (res?.code === 'DOCX_INVALID_XML') { this.noteInvalidDocxSave(res.link, res.copy, false, res.reason); return this.saveInvalidDocxCopy() }
        reason = reason || (res && (res.message || res.error)) || 'empty'
        this.appendLog('save copy failed: ' + reason)
        uni.showToast({ title: this.$t('editor.saveCopyAsFailed', { reason }), icon: 'none' })
        return false
      }
      u8 = await this.toSaveBytes(u8)
      try { u8 = await this.sealForStorage(u8, f.id) } catch (e) {
        this._copyExporting = false
        this.appendLog('save copy failed: ' + (e && e.message ? e.message : e))
        uni.showToast({ title: this.$t('editor.saveCopyAsFailed', { reason: errorText(e) }), icon: 'none' })
        return false
      }
      this._copyExporting = false
      const url = URL.createObjectURL(new Blob([u8], { type: 'application/octet-stream' }))
      const link = document.createElement('a')
      link.href = url
      link.download = name
      document.body.appendChild(link); link.click(); link.remove()
      setTimeout(() => URL.revokeObjectURL(url), 60000)
      uni.showToast({ title: this.$t('editor.savedCopyAs', { name }), icon: 'none' })
      return true
    },
    // 打开时有密码的文件，导出的明文在离开编辑器前按同一密码重新加密（O14）。
    // 加密失败就让这笔保存失败——绝不把明文写回用户的加密文件。
    async sealForStorage(u8, fileId) {
      const c = this._docCrypto
      if (!c) return u8
      if (c.legacy) throw new Error('password-protected legacy document is read-only')
      if (c.fileId !== fileId) throw new Error('encrypted document session does not match file ' + fileId)
      const { encryptOoxml } = await import('@/utils/officeEncryption.js')
      const sealed = await encryptOoxml(u8, c.session)
      this.appendLog('  ← re-encrypted ' + u8.length + ' → ' + sealed.length + ' bytes')
      return sealed
    },
    // 带密码的旧格式 → 同目录下同密码的 .docx/.xlsx/.pptx 副本（O14b），包含此刻画布上的修改；原文件不动。
    // 建好后把会话交给副本的编辑器（不再问密码）并打开它。
    async saveProtectedCopy() {
      const c = this._docCrypto, f = this.file
      const plain = !c?.legacy && this.legacyImport // Office 97 之前的格式（B10）：不加密，直接另存
      if ((!c?.legacy && !plain) || !f?.id || !this.executor || this.legacyCopyBusy || !this.legacyProtected) return false
      const ext = this.legacyProtected, projectId = this.projectId
      const stem = String(f.name || f.fileName || 'document').replace(/\.[^.]+$/, '')
      this.legacyCopyBusy = true
      try {
        const res = await this.executor.executeCommand('export_document', { name: stem + '.' + ext })
        const raw = res && res.success ? res.bytes : null
        let u8 = raw instanceof Uint8Array ? raw : raw instanceof ArrayBuffer ? new Uint8Array(raw)
          : raw && raw.buffer instanceof ArrayBuffer ? new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength)
            : Array.isArray(raw) ? new Uint8Array(raw) : null
        if (!u8 || !u8.length) throw Object.assign(new Error((res && (res.message || res.error)) || 'export failed'), { code: res?.code, link: res?.link, copy: res?.copy, reason: res?.reason })
        u8 = await this.toSaveBytes(u8)
        const { createEncryptionSession, encryptOoxml, handOffSession } = await import('@/utils/officeEncryption.js')
        const session = plain ? null : await createEncryptionSession(c.password)
        const sealed = plain ? u8 : await encryptOoxml(u8, session)
        let created = null, lastError = null
        for (let i = 0; i < 6 && !created; i++) {
          const name = stem + (i ? ' (' + i + ')' : '') + '.' + ext
          try { created = await createFile(projectId, f.parentId ?? null, name, ext, sealed.length, null) }
          catch (e) { lastError = e }
        }
        if (!created || created.id == null) throw lastError || new Error('create file failed')
        await this.uploadBytes(getFileWriteUrl(created.id), sealed, created.name)
        if (session) handOffSession(created.id, session)
        // 修改已经带进副本：原标签不再算有未保存修改（原文件本来就不写）
        this.dirty = false
        this._dirtySince = 0
        this.appendLog((plain ? '另存为副本 / copy saved: ' : '另存为加密副本 / protected copy saved: ') + created.name)
        uni.showToast({ title: this.$t(plain ? 'editor.legacyProtected.copySavedPlain' : 'editor.legacyProtected.copySaved', { name: created.name }), icon: 'none' })
        uni.$emit('awd:open-evidence-target', { fileId: created.id })
        return true
      } catch (e) {
        this.appendLog('protected copy failed: ' + (e && e.message ? e.message : e))
        if (e?.code === 'DOCX_INVALID_XML') { this.noteInvalidDocxSave(e.link, e.copy, false, e.reason); return false }
        uni.showToast({ title: this.$t('editor.legacyProtected.copyFailed', { reason: errorText(e) }), icon: 'none' })
        return false
      } finally {
        this.legacyCopyBusy = false
      }
    },
    // 加载面板上的密码框（O14）：先在宿主验证密码，对了才重新走装载；密码本身不保存。
    async submitPassword(event) {
      // 回车（@confirm）带着输入框此刻的值：uni 的 v-model 比按键晚一拍，快速输入后直接回车时
      // passwordInput 还缺最后几个字（真机实测 8 位只到了 5 位），会被当成密码错
      const typed = event && event.detail && typeof event.detail.value === 'string' ? event.detail.value : null
      const password = typed != null ? typed : this.passwordInput
      if (!password || this.passwordState === 'checking' || !this.file?.id) return
      const fileId = this.file.id, seq = this._docLoadSeq
      this.passwordState = 'checking'
      try {
        if (!this._bytesPromise) this.prefetchBytes()
        const buf = await this._bytesPromise
        if (!buf) throw new Error('download failed')
        const bytes = new Uint8Array(buf)
        const name = this.file.name || this.file.fileName || ''
        let pending
        if (isEncryptedOoxml(bytes, name)) {
          const { decryptOoxml } = await import('@/utils/officeEncryption.js')
          pending = { fileId, session: (await decryptOoxml(bytes, password)).session }
        } else {
          // 旧格式没有可复用的文件密钥：密码只留在这个编辑器的内存里，供重载与「另存为加密副本」
          const { decryptLegacyOffice } = await import('@/utils/legacyOfficeDecrypt.js')
          await decryptLegacyOffice(bytes, name, password)
          pending = { fileId, legacy: true, password }
        }
        if (fileId !== this.file?.id || seq !== this._docLoadSeq) return
        this._pendingCrypto = pending
        this.passwordInput = ''
        this.passwordState = ''
        this.appendLog('密码已验证，重新装载 / password accepted, loading')
        this.openFailCode = ''
        // docLoadFailed 留给 finishDocLoad 在装载成功后撤：ready 还是上一轮失败时置的 true，
        // 提前撤闸会让装载途中引擎发来的 modified 把刚打开的文档标脏（真机实测，触发一笔多余的自动保存）
        this.statusKey = 'loadingDoc'
        this.bootStageKey = 'openingDoc'
        this.bootCap = Math.max(this.bootCap, 95)
        this.startBootTrickle()
        this.finishDocLoad()
      } catch (e) {
        if (fileId !== this.file?.id) return
        this.passwordState = e?.code === 'WRONG_PASSWORD' ? 'wrong' : e?.code === 'UNSUPPORTED_ENCRYPTION' ? 'unsupported' : 'error'
        // 同系统登录框：输错清空、重新聚焦。uni 的 input 不随 v-model 置空刷新，换 key 重建它
        if (e?.code === 'WRONG_PASSWORD') { this.passwordInput = ''; this.passwordAttempts++ }
      }
    },
    // 文档 Generator 元数据（可溯源性设计规范附录 B4）：把导出件 docProps/app.xml 的
    // <Application> 换成「<产品名> <版本>」。引擎 API 改不到这个字段（oox 导出器硬写
    // GetGeneratorString()，真机探针实证），只能在拿到字节之后打补丁——细节见 docxAppProps.js。
    //
    // 这条链路上任何异常都不许影响保存：开关读不到、字节不是 zip、补丁自检不过，
    // 一律拿回原样的字节继续上传。
    // Every host step between the engine's export and the upload (dev-board#2775): save, save-as copy and the open-time
    // baseline go through it, so the baseline stands for what a save of the untouched file would write. The XML check
    // and the field release run in the relay for exports and baselines alike; encryption is per target (sealForStorage).
    async toSaveBytes(u8) {
      return this.stampGeneratorMetadata(u8)
    },
    // dev-board#2775: start the open-time text check for this load. res: the load_document reply (docx), 'unchecked'
    // (password-protected docx), { recheck } (the check broke the user's engine: run it in a second engine, #3186) or
    // null (not a Word file: no check, saves go as before). 'unchecked' always tells the user the file was not checked.
    startBaselineVerdict(res, { fileId, name, diskShaP, seq } = {}) {
      if (!this._engineRenewal) { this.openNotice = null; this.openNoticeClosed = false }
      this.dropBaselineVerdict()
      if (!res) return null
      const entry = { fileId, seq, settled: null, promise: null, cancel: null, recheck: !!res.recheck, wroteFile: false, dropped: null, wake: null }
      entry.dropped = new Promise(resolve => { entry.wake = resolve })
      const unchecked = () => Promise.resolve(diskShaP).then(sha => ({ verdict: 'unchecked', kinds: [], sha: sha || null }), () => ({ verdict: 'unchecked', kinds: [], sha: null }))
      entry.promise = (res === 'unchecked' ? unchecked()
        : res.recheck ? this.recheckBaseline(entry, res.recheck, { fileId, name, shaOfDisk: diskShaP }).then(v => v || unchecked())
          : this.checkBaseline(res, { fileId, name, shaOfDisk: diskShaP })).then(v => {
        entry.settled = v
        if (this._baselineVerdict === entry && this.file?.id === fileId) {
          this.appendLog('text baseline: ' + v.verdict + (v.kinds?.length ? ' (' + v.kinds.join(', ') + ')' : '') + (entry.wroteFile ? ' (after a save)' : ''))
          this.openNotice = v.verdict === 'lossy' ? { kinds: v.kinds || [], copyName: '', savedBefore: entry.wroteFile }
            : v.verdict === 'unchecked' ? { kinds: [], unverified: true } : null
          // what the file loses is shown when it is known, also when an earlier notice (#3136) was closed meanwhile
          if (this.openNotice) this.openNoticeClosed = false
        }
        return v
      })
      this._baselineVerdict = entry
      return entry
    },
    // dev-board#3186: the current check is dropped (another load, another file, the editor closes); a second engine
    // still busy with it is handed back right away.
    dropBaselineVerdict() {
      const entry = this._baselineVerdict
      this._baselineVerdict = null
      if (entry?.cancel) entry.cancel()
      // a save waiting for it lets go now; its answer no longer belongs to this load (written as unchecked: the
      // backend keeps the file as opened)
      entry?.wake?.({ verdict: 'unchecked', kinds: [], sha: null, dropped: true })
    },
    // dev-board#3186: the open-time check again, in a hidden engine borrowed from the workbench; the user's engine is not
    // touched. Answers clean / lossy, or null when it cannot (no engine to spare, the second engine fails or runs out of
    // time, the answer cannot be had): the caller makes that 'unchecked'.
    async recheckBaseline(entry, { bytes, key }, { fileId, name, shaOfDisk }) {
      const borrow = this.borrowHiddenEngine
      if (recheckFailed.get(fileId) === key) { this.appendLog('text baseline: second engine already failed on these bytes'); return null }
      if (typeof borrow !== 'function') { this.appendLog('text baseline: no second engine here'); return null }
      let handle = null, dropped = false
      const giveBack = () => { const h = handle; handle = null; if (h) { try { this.returnHiddenEngine?.(h) } catch (e) { /* ignore */ } } }
      entry.cancel = () => { dropped = true; giveBack() }
      const failed = (why) => { recheckFailed.set(fileId, key); this.appendLog('text baseline: second engine could not check (' + why + ')'); return null }
      try {
        handle = await borrow({ timeoutMs: RECHECK_BORROW_MS, isCancelled: () => dropped })
        if (dropped) return null
        if (!handle) { this.appendLog('text baseline: no engine to spare'); return null }
        const t0 = Date.now()
        const res = await handle.run('load_document', { bytes, name, baseline: true, fileType: 'docx' }, { timeoutMs: RECHECK_LOAD_MS })
        if (dropped) return null
        this.appendLog('text baseline: second engine answered in ' + (Date.now() - t0) + 'ms')
        if (!res?.success) return failed(res?.code || res?.message || 'no answer')
        if (ENGINE_BROKEN.test(res.baselineError || '')) return failed(res.baselineError)
        giveBack() // its part is done; the backend answers the rest
        const v = await this.checkBaseline(res, { fileId, name, shaOfDisk, opened: bytes })
        if (v.verdict !== 'clean' && v.verdict !== 'lossy') return null
        return v
      } catch (e) {
        return dropped ? null : failed(e && e.message ? e.message : String(e))
      } finally {
        giveBack()
        if (this._baselineVerdict !== entry || dropped) entry.cancel = null
      }
    },
    async checkBaseline(res, { fileId, name, shaOfDisk, opened = null }) {
      let sha = null
      try {
        sha = (await shaOfDisk) || null
        if (!sha) return { verdict: 'none', kinds: [], sha: null }
        if (res?.baselineError) this.appendLog('text baseline not taken: ' + res.baselineError)
        const raw = res?.via === 'file' ? engineBytes(res.baselineBytes) : null
        if (!raw || !raw.length) return { verdict: 'none', kinds: [], sha }
        const bytes = await this.toSaveBytes(raw)
        const url = getFileWriteUrl(fileId).replace(/\/upload$/, '/text-baseline') + '?sha=' + sha
        // a second check (#3186) also sends the bytes it opened: a save may have replaced the file meanwhile
        const reply = await this.postBaseline(url, bytes, name || 'document.docx', opened)
        const data = reply && typeof reply === 'object' && typeof reply.verdict === 'string' ? reply : reply?.data
        if (data?.verdict !== 'clean' && data?.verdict !== 'lossy') return { verdict: 'none', kinds: [], sha }
        const kinds = Array.isArray(data.kinds) ? data.kinds.filter(k => OPEN_LOSS_KINDS.includes(k)) : []
        // a 'lossy' answer that names nothing the editor can show is still lossy for the save
        return { verdict: data.verdict, kinds: data.verdict === 'lossy' ? kinds : [], sha,
          examples: Array.isArray(data.examples) ? data.examples.slice(0, 3) : [], copyName: typeof data.copyName === 'string' ? data.copyName : '' }
      } catch (e) {
        this.appendLog('text baseline check failed: ' + (e && e.message ? e.message : e))
        return { verdict: 'none', kinds: [], sha }
      }
    },
    async postBaseline(url, u8, filename, opened = null) {
      const headers = await getCloudWriteHeaders(url)
      return new Promise((resolve, reject) => {
        const form = new FormData()
        form.append('file', new Blob([u8]), filename)
        if (opened) form.append('opened', new Blob([opened]), filename)
        const xhr = new XMLHttpRequest()
        xhr.open('POST', url, true)
        xhr.timeout = BASELINE_TIMEOUT_MS
        Object.keys(headers).forEach((k) => { if (k.toLowerCase() !== 'content-type') xhr.setRequestHeader(k, headers[k]) })
        xhr.onload = () => {
          if (xhr.status < 200 || xhr.status >= 300) return reject(new Error('text baseline HTTP ' + xhr.status))
          try { resolve(typeof xhr.response === 'string' ? JSON.parse(xhr.response) : xhr.response) } catch (e) { reject(e) }
        }
        xhr.onerror = () => reject(new Error('text baseline: network error'))
        xhr.ontimeout = () => reject(new Error('text baseline: timeout'))
        xhr.onabort = () => reject(new Error('text baseline: aborted'))
        xhr.send(form)
      })
    },
    // The save gate (B2): the verdict for this load, waited for if it is still coming. null = this file has no check.
    // While waiting the document stays marked unsaved and the bar says the file is being checked.
    async awaitBaselineVerdict(fileId) {
      const entry = this._baselineVerdict
      if (!entry || entry.fileId !== fileId) return { entry, verdict: null }
      if (entry.settled) return { entry, verdict: entry.settled }
      const hadDirty = this.dirty
      // this wait's round: a crash, a drop or a later wait makes it stale, and a stale wait leaves the state alone
      const crashSeq = this._crashSeq || 0
      const waitSeq = this._verdictWaitSeq = (this._verdictWaitSeq || 0) + 1
      this.waitingVerdict = true
      this.dirty = true
      if (!this._dirtySince) this._dirtySince = Date.now()
      let timer
      try {
        // a second check (#3186) may take up to its load budget: past the gate the save writes the file as 'unchecked'
        // (the backend keeps the file as opened, for "恢复原件") and the check goes on; its answer still counts
        const late = entry.recheck ? { verdict: 'unchecked', kinds: [], sha: null, pending: true } : { verdict: 'none', kinds: [], sha: null }
        const verdict = await Promise.race([entry.promise, entry.dropped || new Promise(() => {}),
          new Promise(resolve => { timer = setTimeout(() => resolve(entry.settled || late), BASELINE_GATE_MS) })])
        if (verdict?.pending) this.appendLog('text baseline: still checking after ' + BASELINE_GATE_MS + 'ms; this save writes the file (unchecked)')
        return { entry, verdict: verdict || { verdict: 'none', kinds: [], sha: null } }
      } finally {
        clearTimeout(timer)
        if (this._verdictWaitSeq === waitSeq) this.waitingVerdict = false
        // the export below holds whatever was typed while waiting; the callers re-mark the document if the save fails
        if (this._verdictWaitSeq === waitSeq && (this._crashSeq || 0) === crashSeq && this._baselineVerdict === entry) {
          this.dirty = hadDirty
          if (!hadDirty) this._dirtySince = 0
        }
      }
    },
    closeOpenNotice() {
      this.openNoticeClosed = true
      this.revisionsNotShown = false
    },
    async stampGeneratorMetadata(u8) {
      try {
        const application = await documentStampApplication()
        if (!application) return u8
        const stamped = await stampApplication(u8, application)
        if (stamped !== u8) this.appendLog('  ← stamped Application=' + application)
        return stamped && stamped.length ? stamped : u8
      } catch (e) {
        this.appendLog('stamp skipped: ' + (e && e.message ? e.message : e))
        return u8
      }
    },
    // 「此文件在回收站」提示条的「还原」（dev-board#2024）：从最上层仍在回收站的祖先文件夹
    // 开始还原（后端还原只向下级联，单还原文件会挂在看不见的文件夹下），成功后补存改动。
    async restoreFromBin() {
      const f = this.file, projectId = this.projectId
      if (!f?.id || this.binRestoreBusy) return false
      this.binRestoreBusy = true
      try {
        let target = f.id
        for (let hop = 0, id = f.parentId; id != null && id !== 0 && hop < 64; hop++) {
          const res = await getFileDetail(projectId, id)
          const row = res && res.data !== undefined ? res.data : res
          if (!row || !row.isDeleted) break
          target = row.id
          id = row.parentId
        }
        await restoreFile(projectId, target)
        try { uni.$emit('awd:file-restored', { projectId, fileId: target }) } catch (e) { /* ignore */ }
        uni.showToast({ title: this.$t('editor.restoredFromBin'), icon: 'none' })
        if (this.file?.id === f.id && this.statusKey === 'binnedSaveFailed') this.statusKey = 'ready'
        return this.dirty ? this.retrySave() : true
      } catch (e) {
        uni.showToast({ title: this.$t('editor.restoreFromBinFailed', { reason: errorText(e) }), icon: 'none' })
        return false
      } finally {
        this.binRestoreBusy = false
      }
    },
    // dev-board#2775: lowercase hex SHA-256, the same form the backend answers with; null if unavailable
    async contentSha256(bytes) {
      try {
        const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
        return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('')
      } catch { return null }
    },
    // dev-board#2775: the file tree reloaded (window focus, folder watcher, SSE). If this file has no unsaved
    // edits and its bytes on disk are no longer the ones loaded or saved here, show the disk version.
    // Desktop only: in the browser that would download every open document on each refresh.
    async checkDiskChanged() {
      const base = this._diskBase, f = this.file
      const quiet = () => this.file === f && this._diskBase === base && this.active && this.ready && !this.dirty && !this.saving &&
        !this._reloading && !this._pendingReload && !this.docLoadFailed && !this._saveDiscarded
      if (!base || !f || base.fileId !== f.id || this._localContentMetadata || this._diskCheckBusy || !quiet()) return false
      if (Date.now() - (this._diskCheckedAt || 0) < 5000) return false
      this._diskCheckBusy = true
      this._diskCheckedAt = Date.now()
      try {
        const buf = await this.fetchArrayBuffer(getFileBytesUrl(f.id))
        const sha = await this.contentSha256(new Uint8Array(buf || new ArrayBuffer(0)))
        if (!sha || sha === base.sha || !quiet()) return false
        this.appendLog('file changed on disk with no unsaved edits: reloading')
        return await this.reloadFromBackend()
      } catch (e) {
        this.appendLog('disk change check failed: ' + (e?.message || e))
        return false
      } finally { this._diskCheckBusy = false }
    },
    closeBinnedTab() {
      if (!this.file?.id) return
      try { uni.$emit('awd:close-file-tab', { projectId: this.projectId, fileId: this.file.id }) } catch (e) { /* ignore */ }
    },
    // Authed multipart POST — the upload twin of fetchArrayBuffer (backend
    // contract: POST /api/files/{fileId}/upload, part name "file").
    // dev-board#2775: the save went to a copy (text nobody edited would have changed). Said once, on the save that
    // made the copy; later saves of this session go to the same copy quietly. The file on disk stays as it was.
    // Answers whether the save went to a copy. The copy is named once per name: also when the answer to the save that
    // made it was lost and the retry says first:false, and again when the copy was renamed since (its current name).
    noteTextLossCopy(response, fileId) {
      let reply = response
      try { if (typeof reply === 'string') reply = JSON.parse(reply) } catch { return false }
      const kept = reply?.textLoss
      if (!kept?.copy?.name || this.file?.id !== fileId) return false
      this.appendLog('save kept as ' + kept.copy.name + ' (text check)')
      if (!kept.first && this._textLossShownName === kept.copy.name) return true
      const differences = Array.isArray(kept.differences) ? kept.differences.filter(d => d && typeof d === 'object') : []
      this._textLossShownName = kept.copy.name
      this.textLossCopyName = kept.copy.name
      this.textLossPreviousName = typeof kept.previous === 'string' ? kept.previous : ''
      if (this.openNotice) this.openNotice = { ...this.openNotice, copyName: kept.copy.name }
      if (differences.length || kept.first) this.textLossDifferences = differences
      return true
    },
    // The copy no longer belongs to what is in the editor (another file, a reload, a save to the file itself).
    forgetTextLossCopy() {
      this.savedCopyName = ''
      this.textLossCopyName = ''
      this.textLossPreviousName = ''
      this._textLossShownName = ''
      if (this.openNotice?.copyName) this.openNotice = { ...this.openNotice, copyName: '' }
    },
    // The save-to-copy message when the open notice does not hold it. A lossy save lists no places ('open': the file
    // loses content as soon as it is opened): name the kinds the open check found, never "0 places".
    textLossMessage() {
      const places = this.textLossDifferences.filter(d => d.story !== 'open')
      const name = this.textLossCopyName
      if (places.length) return this.$t(places.length >= 3 ? 'editor.textLoss.copySavedMore' : 'editor.textLoss.copySaved', { name, count: places.length }, places.length)
      const kinds = (this.openNotice?.kinds || this._baselineVerdict?.settled?.kinds || []).filter(k => OPEN_LOSS_KINDS.includes(k))
      if (!kinds.length) return this.$t('editor.textLoss.copySavedOpenUnnamed', { name })
      return this.$t('editor.textLoss.copySavedOpen', { name, kinds: this.openLossNames(kinds) })
    },
    openLossNames(kinds) {
      const names = [...new Set(kinds.map(k => OPEN_LOSS_NAMES[k] || k))]
      return names.map(k => this.$t('editor.openLoss.kind.' + k)).join(this.$t('editor.openLoss.joiner'))
    },
    // Said with the copy when Word may not open it; nothing for a copy that Word opens.
    copyMayNotOpenText() {
      const check = this._baselineVerdict
      const kinds = [...this.textLossDifferences.map(d => d.kind), ...(this.openNotice?.kinds || check?.settled?.kinds || [])]
      if (!kinds.some(k => WORD_MAY_NOT_OPEN.includes(k))) return ''
      // a save that came before the answer has changed the original
      return this.$t(this.openNotice?.savedBefore || check?.wroteFile ? 'editor.openLoss.copyMayNotOpenOnly' : 'editor.openLoss.copyMayNotOpen')
    },
    // One line per difference the server listed. The copy is the editor's saved result, not a clean version.
    textLossLines() {
      const places = ['body', 'header', 'footer', 'footnotes', 'endnotes', 'comments']
      return this.textLossDifferences.filter(d => d.story !== 'open').map(d => {
        if (d.story === 'noteCount') return this.$t('editor.textLoss.notesChanged')
        if (d.story === 'fields') return this.$t('editor.textLoss.fieldsHeld')
        const place = this.$t('editor.textLoss.place.' + (places.includes(d.story) ? d.story : 'other'))
        const before = String(d.before || ''), after = String(d.after || '')
        if (d.kind === 'toc' || (!before && !after && OPEN_LOSS_KINDS.includes(d.kind))) return this.$t('editor.textLoss.excerptGone', { place, before: this.openLossNames([d.kind]) })
        if (!after) return this.$t('editor.textLoss.excerptGone', { place, before })
        if (!before) return this.$t('editor.textLoss.excerptAdded', { place, after })
        return this.$t('editor.textLoss.excerpt', { place, before, after })
      })
    },
    async uploadBytes(url, u8, filename, officeIntent = {}) {
      const fileId = this.file?.id
      const projectId = this.projectId
      const crashSeq = this._crashSeq || 0
      const headers = await getCloudWriteHeaders(url)
      if (this.file?.id !== fileId || this.projectId !== projectId || this._saveDiscarded || this._reloading) throw new Error(this.$t('editor.saveCancelled'))
      return new Promise((resolve, reject) => {
        const form = new FormData()
        form.append('file', new Blob([u8]), filename)
        const xhr = new XMLHttpRequest()
        this._saveXhr = xhr
        xhr.open('POST', url, true)
        xhr.timeout = 60000
        Object.keys(headers).forEach((k) => { if (k.toLowerCase() !== 'content-type') xhr.setRequestHeader(k, headers[k]) })
        xhr.setRequestHeader('X-AWD-Office-Edit-Intent', JSON.stringify(officeIntent || {}))
        const consent = this.officeLossConsent()
        if (consent.length) xhr.setRequestHeader('X-AWD-Office-Loss-Consent', consent.join(','))
        xhr.onload = () => {
          if (xhr.status >= 200 && xhr.status < 300) {
            // dev-board#2775: the backend answers sha256 only to a save that sent baseSha256 (this file's own
            // save), and that hash is the next base.
            let saved = null
            try { saved = (typeof xhr.response === 'string' ? JSON.parse(xhr.response) : xhr.response)?.sha256 || null } catch { /* not JSON */ }
            // Not after a crash: the reopened document has its own base, and this hash would let it write over these edits.
            if (saved && this.file?.id === fileId && (this._crashSeq || 0) === crashSeq) this._diskBase = { fileId, sha: saved }
            return resolve(xhr.response)
          }
          let response
          try { response = JSON.parse(xhr.response) } catch { /* An unreadable error cannot prove no write occurred. */ }
          const officeDraft = (xhr.status === 409 || xhr.status === 422) && response?.code === -1 && response.writeState === 'not_started' &&
            ['OFFICE_CONTENT_LOSS', 'OFFICE_INSPECTION_FAILED'].includes(response.reason) ? response.draft : null
          const saveNotPublished = !!officeDraft || (xhr.status === 423 && response?.code === -1 &&
            response.reason === 'VERSION_BUSY' && response.writeState === 'not_started')
          reject(Object.assign(new Error('HTTP ' + xhr.status), {
            status: xhr.status, backendUnavailable: xhr.status >= 500, saveNotPublished, officeDraft,
            staleSave: xhr.status === 409 && response?.reason === 'STALE_SAVE',
            contentChanged: xhr.status === 409 && response?.reason === 'CONTENT_CHANGED_ON_DISK',
            textLossRefused: xhr.status === 409 && response?.writeState === 'not_started' &&
              response?.reason === 'TEXT_LOSS_NOT_KEPT',
            copy: response?.reason === 'CONTENT_CHANGED_ON_DISK' ? response.copy || null : undefined,
            currentSha256: response?.currentSha256 || undefined,
            reason: response?.reason || undefined,
          }))
        }
        xhr.onerror = () => reject(Object.assign(new Error('网络错误 / network error'), { backendUnavailable: true }))
        xhr.ontimeout = () => reject(Object.assign(new Error(this.$t('editor.saveTimeout')), { backendUnavailable: true }))
        xhr.onabort = () => reject(new Error(this.$t('editor.saveCancelled')))
        xhr.onloadend = () => { if (this._saveXhr === xhr) this._saveXhr = null }
        xhr.send(form)
      })
    },
  },
}
</script>

<style scoped>
.libre-office-loss { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 6px 12px; background: var(--awd-surface); color: var(--awd-text); font-size: 13px; }
.libre-office-loss button { margin: 0; padding: 3px 10px; font-size: 13px; line-height: 1.5; }
.libre-input-error { display: flex; align-items: center; gap: 12px; padding: 6px 12px; color: var(--awd-danger); background: var(--awd-surface); font-size: 13px; }
.libre-memory-renew { position: absolute; inset: 0; z-index: 30; display: flex; align-items: center; justify-content: center; background: color-mix(in srgb, var(--awd-surface) 70%, transparent); }
.libre-memory-renew-card { display: flex; flex-direction: column; align-items: center; gap: 10px; width: min(420px, calc(100% - 32px)); padding: 16px; border-radius: 8px; background: var(--awd-surface); box-shadow: 0 4px 16px rgba(0, 0, 0, 0.12); }
.libre-memory-renew-title { font-size: 14px; color: var(--awd-text); text-align: center; }
.libre-memory-renew-input { box-sizing: border-box; width: 100%; height: 72px; padding: 6px 8px; font-size: 14px; border: 1px solid var(--awd-border); border-radius: 6px; background: var(--awd-surface); color: var(--awd-text); }
.libre-not-applied { box-sizing: border-box; display: flex; align-items: flex-start; gap: 8px; padding: 6px 12px;
  border-inline-start: 3px solid var(--awd-danger); background: var(--awd-surface); font-size: 13px; line-height: 1.5; }
.libre-not-applied-text { display: flex; flex-direction: column; min-width: 0; overflow-wrap: anywhere; }
.libre-not-applied-title { font-weight: 600; color: var(--awd-danger-text); }
.libre-not-applied-reason { color: var(--awd-text); }
.libre-text-loss-line { margin-top: 2px; padding-inline-start: 12px; }
.libre-not-applied button { flex-shrink: 0; margin: 0; margin-inline-start: auto; padding: 0 6px; font-size: 18px; line-height: 20px; background: transparent; color: var(--awd-text-2); }
.libre-input-error button { margin: 0 0 0 auto; padding: 0 8px; font-size: 18px; line-height: 24px; background: transparent; color: inherit; }
.libre-open-notice-text { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.libre-editor-wrapper { position: relative; display: flex; flex-direction: column; width: 100%; height: 100%; background: var(--awd-surface); }
/* PPT Present (patrol 1202-2210): only the show controls and the stage while presenting. */
.libre-editor-wrapper.presenting { background: #000; }
.libre-editor-wrapper.presenting .libre-body,
.libre-editor-wrapper.presenting .libre-canvas-wrap,
.libre-editor-wrapper.presenting .libre-host { background: inherit; }
.libre-editor-wrapper.presenting .office-nav, .libre-editor-wrapper.presenting .libre-notice-row { display: none; }
.libre-toolbar-reserve { height: 38px; border-bottom: 1px solid transparent; flex-shrink: 0; }
/* Floating status pill, pinned over the CANVAS's top-right corner (not the
   wrapper's — the review panel sits to the right and would be covered). No
   layout height is reserved — the document canvas gets the full pane. */
.libre-float { position: absolute; top: 6px; right: 16px; z-index: 20; display: flex; align-items: center; gap: 8px; }
.libre-pill { display: flex; align-items: center; gap: 6px; padding: 3px 10px; border-radius: 999px;
  background: var(--awd-info); color: var(--awd-info-text); font-size: 12px; }
.libre-save-retry { cursor: pointer; text-decoration: underline; }
.libre-pill.error { background: var(--awd-danger); color: var(--awd-danger-text); }
.libre-spin { width: 10px; height: 10px; border: 2px solid rgba(229, 231, 235, 0.35); border-top-color: var(--awd-border);
  border-radius: 50%; animation: libre-rot 0.8s linear infinite; }
@keyframes libre-rot { to { transform: rotate(360deg); } }
.libre-body { position: relative; flex: 1; min-height: 0; width: 100%; display: flex; flex-direction: row; background: var(--awd-canvas); }
.libre-canvas-wrap { position: relative; flex: 1; min-width: 0; min-height: 0; height: 100%; background: var(--awd-canvas); }
.libre-host { width: 100%; height: 100%; background: var(--awd-canvas); }
/* Preserve guest dimensions and painting while its independent compositing
   layer is covered. display:none would suspend the editor's first layout. */
.libre-host-loading { opacity: 0; pointer-events: none; }
/* Explicit review overview overlays the native gutter without shrinking the canvas. */
.libre-review-overview { position: absolute; top: 0; right: 0; bottom: 0; z-index: 30; max-width: 100%; box-shadow: -8px 0 24px #00000018; }
.libre-author-prompt {
  display: flex; align-items: center; flex-wrap: wrap; gap: 8px;
  flex-shrink: 0; padding: 6px 10px; box-sizing: border-box;
  background: var(--awd-accent-soft); border-bottom: 1px solid var(--awd-border-subtle);
  font-size: 12px; color: var(--awd-text);
}
.libre-author-prompt-text { min-width: 0; }
.libre-author-prompt-input {
  width: 160px; height: 24px; padding: 0 8px; box-sizing: border-box; font-size: 12px;
  border: 1px solid var(--awd-border); border-radius: 4px; background: var(--awd-surface); color: var(--awd-text);
}
.libre-author-prompt-btn { padding: 2px 10px; border-radius: 4px; cursor: pointer; color: var(--awd-text-2); }
.libre-author-prompt-btn.primary { background: var(--awd-accent); color: var(--awd-text-on-accent); }
.libre-author-prompt-error { color: var(--awd-danger); }
.libre-save-bar {
  display: flex; align-items: center; justify-content: flex-end; gap: 6px;
  height: 26px; flex-shrink: 0; padding: 2px 12px; box-sizing: border-box;
}
.libre-save-bar.is-quiet { display: none; }
.libre-save-state { display: flex; align-items: center; gap: 8px; min-width: 0; max-width: 100%; margin-left: auto; font-size: 11px; line-height: 1.2; color: var(--awd-text-2); }
.libre-save-label { min-width: 0; line-height: 1.2; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.libre-save-state .libre-save-retry { flex-shrink: 0; }
.libre-save-state.error { color: var(--awd-danger); }

/* 概览打开时，画布上的宿主浮层让出面板那 320px（= ReviewPanel .rp 的宽度），画布本身
   不挤宽。不让的话：拖拽关联投放框的右半边与居中提示都被压在面板底下，看不见也点不到。 */
.libre-body.review-overview-open .libre-float { right: calc(320px + 16px); }
.libre-body.review-overview-open .libre-evidence-drop { right: 320px; }
/* 英文面板 432px（dev-board#874，= ReviewPanel .rp.rp-en）。 */
.libre-body.review-overview-open.review-en .libre-float { right: calc(432px + 16px); }
.libre-body.review-overview-open.review-en .libre-evidence-drop { right: 432px; }
/* EvidenceLink 拖放：整个编辑器描一圈边，画布上铺透明接收层；悬停时加深 */
.libre-editor-wrapper.evidence-drop-armed { box-shadow: inset 0 0 0 2px var(--awd-accent); }
.libre-evidence-drop { position: absolute; inset: 0; z-index: 25; display: flex; align-items: flex-end; justify-content: center;
  padding-bottom: 28px; background: rgba(230, 249, 240, 0.25); border: 2px dashed var(--awd-accent); box-sizing: border-box; }
.libre-evidence-drop.over { background: var(--awd-accent-soft); border-color: var(--awd-accent); border-style: solid; }
.libre-evidence-hint { padding: 6px 14px; border-radius: 999px; background: var(--awd-surface); border: 1px solid var(--awd-accent); color: var(--awd-accent-text);
  font-size: 12px; pointer-events: none; }
.libre-review-btn { padding: 3px 10px; border-radius: 999px; background: var(--awd-info);
  color: var(--awd-text-on-accent); font-size: 12px; }
.libre-review-btn.on { background: var(--awd-accent-soft); color: var(--awd-accent-text); }
/* ---- 加载进度面板 ---- */
.libre-loading { position: absolute; inset: 0; z-index: 15; display: flex; align-items: center; justify-content: center;
  background: var(--awd-bg); }
.libre-loading-card { display: flex; flex-direction: column; align-items: center; gap: 10px; width: 320px; max-width: 80%; }
.libre-doc-icon { position: relative; width: 44px; height: 56px; background: var(--awd-surface); border: 1.5px solid var(--awd-border);
  border-radius: 5px; margin-bottom: 4px; overflow: hidden; }
.doc-fold { position: absolute; top: -1px; right: -1px; width: 14px; height: 14px;
  background: var(--awd-bg); border-left: 1.5px solid var(--awd-border); border-bottom: 1.5px solid var(--awd-border); border-radius: 0 0 0 5px; }
.doc-line { position: absolute; left: 8px; height: 4px; border-radius: 2px; background: var(--awd-accent-soft);
  animation: doc-line-pulse 1.6s ease-in-out infinite; }
.doc-line.l1 { top: 20px; width: 26px; animation-delay: 0s; }
.doc-line.l2 { top: 30px; width: 20px; animation-delay: 0.25s; }
.doc-line.l3 { top: 40px; width: 24px; animation-delay: 0.5s; }
@keyframes doc-line-pulse { 0%, 100% { background: var(--awd-surface-3); } 50% { background: var(--awd-mint); } }
.libre-loading-name { font-size: 14px; font-weight: 600; color: var(--awd-text); max-width: 100%;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.libre-progress-track { width: 100%; height: 6px; background: var(--awd-surface-3); border-radius: 999px; overflow: hidden; }
.libre-progress-fill { position: relative; height: 100%; background: var(--awd-mint); border-radius: 999px;
  transition: width 0.5s ease; overflow: hidden; }
.libre-progress-shimmer { position: absolute; inset: 0;
  background: linear-gradient(90deg, transparent, var(--awd-surface), transparent);
  animation: libre-shimmer 1.4s linear infinite; }
@keyframes libre-shimmer { 0% { transform: translateX(-100%); } 100% { transform: translateX(100%); } }
.libre-loading-meta { display: flex; justify-content: space-between; width: 100%; }
.libre-loading-stage { font-size: 12px; color: var(--awd-text-2); }
.libre-loading-pct { font-size: 12px; color: var(--awd-accent-text); font-weight: 600; }
.libre-loading-dl { font-size: 11px; color: var(--awd-text-2); }
.libre-loading-hint { font-size: 11px; color: var(--awd-text-3); margin-top: 6px; }
.libre-loading-error { font-size: 11px; color: var(--awd-danger); margin-top: 6px; text-align: center; }
.libre-loading-retry { margin-top: 8px; padding: 6px 16px; border-radius: 999px; background: var(--awd-accent);
  color: var(--awd-text-on-accent); font-size: 12px; cursor: pointer; }
.libre-loading-retry:hover { background: var(--awd-accent-hover); }
/* ---- 只读预览接力 ---- */
.libre-preview-strip { position: absolute; top: 0; left: 0; right: 0; z-index: 2; display: flex; flex-direction: column;
  gap: 4px; padding: 6px 14px 8px; background: var(--awd-info-soft); border-bottom: 1px solid var(--awd-border);
  backdrop-filter: blur(var(--awd-blur-strip)); }
.libre-strip-track { width: 100%; height: 3px; background: var(--awd-surface-3); border-radius: 999px; overflow: hidden; }
.libre-strip-fill { height: 100%; background: var(--awd-mint); border-radius: 999px; transition: width 0.5s ease; }
.libre-strip-text { font-size: 11px; color: var(--awd-text-2); }
.libre-strip-error { color: var(--awd-danger); }
.libre-strip-reload { align-self: flex-start; margin-top: 2px; padding: 3px 12px; font-size: 11px; }
/* 没有 WebGL：说明行占住进度条那一条的高度（预览区从 34px 起），换下进度条时预览不跳 */
.libre-strip-no-webgl { box-sizing: border-box; height: 34px; justify-content: center; padding-block: 0; }
.libre-no-webgl-text { font-size: 13px; color: var(--awd-text-2); text-align: center; margin-top: 6px; }
.libre-open-failed .libre-loading-error { font-size: 13px; margin-top: 10px; }
.libre-open-failed .libre-loading-retry + .libre-loading-retry { margin-top: 6px; }
.libre-password { display: flex; flex-direction: column; align-items: center; gap: 8px; width: 100%; }
.libre-password-input { box-sizing: border-box; width: min(280px, 100%); height: 34px; margin-top: 4px; padding-inline: 10px;
  border: 1px solid var(--awd-border); border-radius: 8px; background: var(--awd-surface); color: var(--awd-text);
  font-size: 13px; text-align: start; direction: ltr; }
.libre-password-error { font-size: 12px; color: var(--awd-danger); }
.libre-password-submit.busy { opacity: 0.6; cursor: progress; }
.libre-password + .libre-loading-retry { margin-top: 6px; }
.libre-preview-host { position: absolute; inset: 0; top: 34px; overflow-y: auto; background: var(--awd-surface-2); }
/* 预览的是文件本身：版面方向跟文件走，不跟界面语言（阿拉伯语界面下中文合同不能被镜像成右对齐、表格列反序） */
.libre-preview-host { direction: ltr; }
/* docx-preview 生成的页面居中呈现（deep：内容是运行时注入的非 scoped DOM） */
.libre-preview-host :deep(.docx-wrapper) { background: transparent; padding: 16px 0; }
/* 演示文稿冷启动预览：缓存的引擎渲染页做成卡片 */
.libre-preview-host :deep(.awd-slide-preview) { max-width: 960px; margin: 0 auto; padding: 24px 32px 40px;
  display: flex; flex-direction: column; align-items: stretch; gap: 22px; }
.libre-preview-host :deep(.awd-slide-preview-card) { margin: 0; display: flex; flex-direction: column; gap: 8px; }
.libre-preview-host :deep(.awd-slide-preview-card img) { display: block; width: 100%; height: auto; border-radius: 6px;
  background: #fff; box-shadow: 0 1px 2px rgba(31, 35, 40, 0.08), 0 8px 24px rgba(31, 35, 40, 0.10); }
.libre-preview-host :deep(.awd-slide-preview-card figcaption) { text-align: center; font-size: 11px; color: var(--awd-text-3);
  font-variant-numeric: tabular-nums; }
.libre-preview-host :deep(.awd-slide-preview-more) { text-align: center; font-size: 12px; color: var(--awd-text-3); padding-bottom: 8px; }
/* 表格冷启动预览：与 Calc 画布同一观感（白底网格、灰色行列头、底部工作表标签）。
   单元格是文档内容，深浅主题下都保持白底黑字，与引擎画布一致。 */
.libre-preview-host :deep(.awd-sheet-preview) { position: absolute; inset: 0; display: flex; flex-direction: column; background: #fff; }
.libre-preview-host :deep(.awd-sheet-preview__grid) { flex: 1; overflow: hidden; }
.libre-preview-host :deep(.awd-sheet-preview table) { border-collapse: collapse; table-layout: fixed; width: max-content;
  font: 14.7px/1.25 -apple-system, "PingFang SC", "Noto Sans CJK SC", "Microsoft YaHei", sans-serif; color: #000; }
.libre-preview-host :deep(.awd-sheet-preview th) { background: #f3f3f3; color: #444; font-weight: 400; font-size: 12px;
  border: 1px solid #c8c8c8; text-align: center; padding: 0 2px; height: 20px; }
.libre-preview-host :deep(.awd-sheet-preview tr > th:first-child) { font-variant-numeric: tabular-nums; }
.libre-preview-host :deep(.awd-sheet-preview td) { border: 1px solid #dadada; padding: 0 3px; white-space: nowrap; overflow: hidden;
  text-overflow: clip; vertical-align: bottom; }
.libre-preview-host :deep(.awd-sheet-preview__tabs) { flex: none; display: flex; gap: 2px; padding: 0 8px; height: 28px; align-items: flex-end;
  background: #f3f3f3; border-top: 1px solid #c8c8c8; font-size: 12px; color: #444; overflow: hidden; }
.libre-preview-host :deep(.awd-sheet-preview__tabs span) { padding: 4px 14px; white-space: nowrap; }
.libre-preview-host :deep(.awd-sheet-preview__tabs .is-active) { background: #fff; color: #000; font-weight: 600;
  border: 1px solid #c8c8c8; border-top: none; border-radius: 0 0 4px 4px; }
</style>
