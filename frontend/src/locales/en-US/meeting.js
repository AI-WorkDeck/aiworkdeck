// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// All meeting-recording copy: the panel (components/MeetingRecordingPanel.vue) and the
// recording engine (utils/meetingRecorder.js), whose errors render inside that panel.
//
// Copy red lines: no emoji anywhere, and the Chinese strings must never contain the three
// sign-out substrings (see the zh-CN file for the full reasoning).
//
// The tier labels deliberately duplicate platform.js rather than share keys: there they name
// options in a settings dropdown, here they are a status badge on the recording panel.
// The panel title is not here: since #389 the shell's sidebar-header renders it, and its copy
// comes from config.sidebar.meetingRecorder (the rail icon and the title must be one fact).
export default {
  fileTodos: "Create calendar tasks",
  fileExportWord: "Export transcript to Word",
  fileActionFailed: "Action failed: {message}",
  // ---- Transcription tier and the "keep recordings on this device" toggle ----
  tierLabel: 'Transcription',
  tierPlatform: 'Platform-sourced',
  tierByok: 'Your own key',
  tierLocal: 'On this device',
  tierNeedsAccount: 'Account needed',
  tierDescLocal: 'Recording and transcription both happen on this device, and the audio never leaves it. Expect roughly 1.5x real time (a two-hour meeting takes about an hour) and no speaker separation.',
  tierDescByok: 'Transcribed with your own Alibaba Cloud Tingwu account; the audio passes through your own OSS bucket.',
  tierDescNoPlatform: 'This deployment uses your own key. Enter the Tingwu credentials under Settings - Platform Services.',
  tierDescNotConnected: 'Connect your [[brand]] account and transcription works right away, with no Tingwu account of your own.',
  tierDescPlatform: '[[brand]] transcribes for you and charges your account balance by duration; processing may still be charged when no speech is detected. The audio passes through our object storage and is deleted as soon as transcription finishes, with a 24-hour sweep as a backstop.',
  localSwitchLabel: 'Keep recordings on this device',
  autoInterviewLabel: 'Auto-transcribe recordings into interview records',
  autoInterviewDesc: 'When on, new recordings in this project (audio sent from the phone and recordings finished here) are transcribed and turned into an interview record automatically; anything left unfinished is reported in the message center.',
  autoInterviewConfirmTitle: 'Turn on automatic transcription and interview records?',
  autoInterviewConfirmBody: 'When on, every new recording in this project — audio sent from the phone and recordings you finish here — is submitted for transcription automatically, without asking each time. When the transcript is ready, AI drafts "Interview Record-<title>.docx" in the recordings folder. Platform transcription is charged by recording length, and drafting the record is charged by AI usage; local transcription keeps audio on this device, but drafting still calls an AI model. Each recording is processed automatically at most once, and existing recordings are not reprocessed. If transcription or drafting does not finish, you are notified in the message center. You can turn this off at any time.',
  autoInterviewConfirmCheck: 'I understand the costs and processing described above',
  autoInterviewConfirmOk: 'Turn on',
  localSwitchNoteOn: 'Audio is not uploaded and transcription runs on this device; slower than the cloud tier, with no speaker separation.',
  localSwitchNoteReady: 'Once on, audio is not uploaded and transcription runs on this device (slower than the cloud tier, with no speaker separation).',
  localSwitchNoteNeedsModel: 'This needs the on-device transcription model, which you can download below.',
  switchFailed: 'Could not switch. Try again later.',

  // ---- On-device transcription model (downloadable in place) ----
  modelDownloading: 'Downloading model {percent}%',
  cancelDownload: 'Cancel Download',
  // The "~" belongs here, not in {size}: {size} is model-manager's sizeHint (like "1.5 GB",
  // language-neutral) and the same value also feeds the admin confirm copy.
  downloadRuntime: 'Download on-device speech recognition (about {size})',
  downloadModel: 'Download Model (~{size})',
  recheck: 'Check Again',
  downloadStartFailed: 'Could not start the download. Try again later.',

  // ---- No transcription credentials yet (recording still works). Next step depends on tier ----
  notConfiguredPlatform: 'Transcription is unavailable for now: recordings are still saved to project files, but cannot be turned into text. Connect your [[brand]] account under Settings - Account & balance to enable it.',
  notConfiguredByok: 'No transcription service configured: recordings are still saved to project files, but cannot be turned into text. An administrator can enter Alibaba Cloud Tingwu credentials under Settings - Platform Services - Meeting Transcription, or switch to platform-sourced.',

  // ---- Recording ----
  micDeviceLabel: 'Microphone',
  micDeviceFallbackName: 'Microphone {n}',
  micDeviceFallback: 'The selected microphone is unavailable; switched to the default device',
  startRecording: 'Start Recording',
  startHint: 'Tap to start. Speakers are separated automatically, and transcription runs once you stop.',
  recording: 'Recording',
  connectingMic: 'Connecting to microphone…',
  paused: 'Paused',
  interrupted: 'Interrupted',
  pause: 'Pause',
  resume: 'Resume',
  stopRecording: 'Stop Recording',
  stopShort: 'Stop',
  saving: 'Saving...',
  savingShort: 'Saving',
  backgroundHint: 'Recording keeps running when you switch pages, and can be stopped any time from the capsule at the top.',
  otherProjectRecording: 'Another project is recording. Stop it from the capsule at the top and you can start one here.',
  cannotStartRecording: 'Could not start recording',
  noticeTitle: 'Transcription Notice',
  noticeCheckLabel: 'I understand how the recording will be processed',
  noticeConfirm: 'Confirm and continue with cloud transcription',
  noticeSwitchLocal: 'Switch to on-device transcription',
  noticePendingHint: 'Before using cloud transcription, read and confirm the transcription notice (once per computer).',
  noticeReview: 'Review and confirm notice',
  preparing: 'Preparing…',
  noticeSaveFailed: 'Could not save. Try again later.',

  // ---- Recording engine, utils/meetingRecorder.js ----
  alreadyRecording: 'A recording is already in progress',
  recordingUnsupported: 'Recording is not supported in this environment',
  micPermissionDenied: 'Could not get microphone permission. Allow this app to use the microphone in your system settings.',
  finishWriteBackFailed: 'The recording was saved, but its status could not be written back: {message}',
  uploadStalled: 'Upload stalled, retrying (attempt {attempt})',
  uploadHeld: 'The recording is still on this computer and has not been uploaded. Keep this window open until it is',
  uploadHeldKept: 'The recording is saved on this computer and has not been uploaded yet. If you close this window, uploading continues when you open it again',
  uploadAgain: 'Upload again',
  deviceInterrupted: 'The recording device was disconnected or its permission was revoked. Recording has stopped — click Stop to save what was captured.',

  // ---- List and status badges ----
  sectionTitle: 'Recordings',
  empty: 'No recordings yet. Use "Start Recording" above.',
  statusRecording: 'Recording',
  statusRecorded: 'Not transcribed',
  statusTranscribing: 'Transcribing',
  statusTranscribed: 'Transcribed',
  statusEmpty: 'No speech detected',
  statusFailed: 'Transcription failed',

  // ---- Detail actions ----
  renameTitle: 'Rename',
  titlePlaceholder: 'Meeting title',
  playRecording: 'Play Recording',
  stopPlayback: 'Stop Playback',
  delete: 'Delete',
  cancel: 'Cancel',
  save: 'Save',
  saveFailed: 'Could not save: {message}',
  noAudio: 'There is no recording to play',
  playFailed: 'Could not play: {message}',

  // ---- Transcription ----
  needCredentialsHint: 'Configure transcription credentials to turn recordings into text and generate minutes.',
  transcribe: 'Start Transcription',
  retryTranscribe: 'Retry Transcription',
  transcribingHint: 'Transcription and speaker separation are running. This usually takes a few minutes, and you can leave this page.',
  // Progress hint (dev-board#532): stage comes from the backend progress.stage enum
  transcribingStagePreparing: 'Preparing audio (transcoding and upload)',
  transcribingStageLocal: 'Transcribing on this machine',
  transcribingStageUpstream: 'Transcription and speaker separation',
  transcribingProgress: '{stage} - {elapsed} elapsed / about {estimated} expected{mark}',
  transcribingProgressNoEstimate: '{stage} - {elapsed} elapsed',
  transcribingEstimatedMark: ' (estimated)',
  transcribeFailed: 'Transcription failed',
  submitTranscribeFailed: 'Could not submit for transcription: {message}',
  resultUnreadable: 'The transcript could not be read. Try again later; the original recording is still saved.',
  autoTranscribeSkippedSilent: 'No sound was detected, so this recording was not transcribed automatically to avoid charges. Tap "Start Transcription" if there was speech.',
  autoTranscribeSkippedShort: 'The recording is too short, so it was not transcribed automatically. Tap "Start Transcription" if you still need it.',
  autoTranscribeSkippedDeclined: 'The transcription charge was not confirmed. The recording is saved but was not submitted; tap "Start Transcription" when you need it.',
  // ---- Confirmation before a paid transcription (dev-board#968): asked every time, no "don't ask again" ----
  paidConfirmTitle: 'Submit cloud transcription',
  paidConfirmBody: '[[brand]] will transcribe this for you and charge your account balance by audio duration. The charge is held as soon as it is submitted, and processing may still be charged when no speech is detected.',
  paidConfirmDuration: 'Audio length: {duration}',
  paidConfirmEstimate: 'Estimated cost: about {amount} (the final charge may differ)',
  paidConfirmPerMinute: 'Rate: about {amount} per minute (the final charge may differ)',
  paidConfirmInsufficient: 'Insufficient balance: the estimated cost exceeds your account balance, so transcription may not complete.',
  paidConfirmLocalHint: 'To keep the audio on this device and pay nothing, cancel, then turn on "Keep recordings on this device" under Voice > Meeting Recording to transcribe locally.',
  paidConfirmOk: 'Transcribe',
  emptyTranscriptBillingHint: 'Platform transcription may still be charged for processing time. Retrying submits a new task and may incur another charge.',
  emptyTranscriptHint: "No speech was detected. Check the selected microphone, input volume and connection, then play the recording to check for sound. If it contains conversation, you can retry transcription.",

  // ---- Speakers ----
  speakersTitle: 'Speakers (tap to rename)',
  speakerDefaultName: 'Speaker {n}',
  speakerNamePlaceholder: 'Name for Speaker {n}',

  // ---- Minutes and export ----
  generateMinutes: 'Generate Minutes',
  generateInterview: 'Generate Interview Record',
  sendingToAi: 'Handing off to AI...',
  generateMinutesFailed: 'Could not generate minutes: {message}',
  exportTranscript: 'Export Transcript',
  // {folder} is the ACTUAL folder name reported by the backend - never hardcode it: the folder is
  // named in whichever language created it, so a hardcoded name points somewhere wrong half the time
  exported: 'Exported: {name} (see the "{folder}" folder in Explorer)',
  transcriptFallbackName: 'transcript',
  exportFailed: 'Could not export: {message}',

  // ---- Auto summary and transcript ----
  // "Auto Summary" is the vendor-supplied chapter/summary/to-do material, distinct from the
  // AI-written meeting minutes; the two names must not blur together.
  autoSummary: 'Auto Summary',
  todoLeads: 'To-do Leads',
  transcript: 'Transcript',
  expand: 'Expand',
  collapse: 'Collapse',

  // ---- Delete confirmation ----
  deleteDialogTitle: 'Delete Meeting',
  deleteDialogBody: 'This deletes the transcript and the audio file for this meeting and cannot be undone. Delete it?',
  confirmDelete: 'Delete',
  deleteFailed: 'Could not delete: {message}',
  uploadNetworkError: 'Network error',
  uploadTimeout: 'Upload timed out',
  uploadPlatformUnsupported: 'Recording upload is not supported on this platform',
}
