export type MemberKind = "muse" | "api" | "cli";
export type AuthState = "unknown" | "authenticated" | "logged_out";
export type ThemeMode = "system" | "light" | "dark";
export type LanguageMode = "auto" | "zh-CN" | "en-US";
export type AppSection = "accounts" | "groups" | "skills_plugins" | "muse_code" | "usage" | "sync" | "memory_backup" | "settings";

export interface ScheduledTaskItem {
  id: string;
  accountId: string;
  accountAlias: string;
  title: string;
  schedule: string;
  status: string;
  nextRun?: string | null;
  source?: string | null;
}

export interface SharedCapabilityItem {
  id: string;
  kind: "skill" | "mcp";
  name: string;
  description: string;
  content?: string;
  mcpUrl?: string;
  mcpTransport?: string;
  mcpCommand?: string;
  sourceAccountId: string;
  sourceAccountAlias: string;
  syncedAccountIds: string[];
  updatedAtMs: number;
}

export interface MemberKey {
  kind: MemberKind;
  id: string;
}

export interface QuotaDetail {
  planLabel: string;
  planValue: string;
  planSubtext: string | null;
  planUsedPercent: number | null;
  extraLabel: string | null;
  extraValue: string | null;
  extraSubtext: string | null;
  extraUsedPercent: number | null;
}

export interface MuseAccountRecord {
  id: string;
  alias: string;
  email: string | null;
  displayName: string | null;
  note: string;
  createdAtMs: number;
  autoAlias: boolean;
  proxyUrl: string | null;
  timezone: string | null;
  avatarUrl: string | null;
  quotaText: string | null;
  quotaPercent: number | null;
  quotaDetail: QuotaDetail | null;
  authState: AuthState;
  cookieExpiresAtMs: number | null;
  cookieSessionOnly: boolean;
  lastSyncedAtMs: number | null;
  pinned?: boolean;
  tags?: string[];
  /** Group dispatch via protocol sidecar for this account (default on). */
  protocolEnabled?: boolean;
  /** Memory backup per-account switch (default on, device-local). */
  memoryBackupEnabled?: boolean;
  lastMemoryBackupAtMs?: number | null;
  /** ok | running | waiting_approval | waiting_passphrase | error:<msg> */
  lastMemoryBackupStatus?: string | null;
}

export interface QuickPromptRecord {
  id: string;
  label: string;
  content: string;
}

export interface AccountPageError {
  accountId: string;
  message: string;
}

export interface AccountBotState {
  accountId: string;
  status: "idle" | "working" | "needs_auth";
}

export interface DownloadItemRecord {
  id: string;
  filename: string;
  path: string;
  receivedBytes: number;
  totalBytes: number;
  status: "downloading" | "done" | "error" | "canceled";
  error?: string | null;
  updatedAtMs: number;
}

export type ExternalAgentKind = "openai_api" | "local_cli";

export interface ExternalAgentRecord {
  id: string;
  kind: ExternalAgentKind;
  name: string;
  baseUrl: string;
  apiKey: string;
  model: string;
  /** P1 CLI model presets for the selector. */
  modelPresets?: string[];
  command: string;
  args: string[];
  workdir: string | null;
  createdAtMs: number;
}

export type MuseCodePresetKind =
  | "official"
  | "magpie"
  | "openrouter"
  | "gemini"
  | "openai"
  | "claude"
  | "deepseek"
  | "custom";

export type MuseCodeAuthMode = "none" | "bearer";

export interface MuseCodeProviderRecord {
  id: string;
  name: string;
  preset: MuseCodePresetKind;
  baseUrl: string;
  apiKey: string;
  model: string;
  authMode: MuseCodeAuthMode;
  lastLatencyMs: number | null;
  availableModels: string[];
  updatedAtMs: number;
}

export interface MuseCodeProxyStatus {
  enabled: boolean;
  running: boolean;
  port: number;
  baseUrl: string;
  activeProviderId: string | null;
  activeProviderName: string | null;
  activeModel: string | null;
  requestsHandled: number;
  lastError: string | null;
}

export interface MuseCodeStatus {
  cliInstalled: boolean;
  cliPath: string | null;
  settingsPath: string;
  settingsExists: boolean;
  hasBackup: boolean;
  backupPath: string;
  activeProviderId: string | null;
  currentBaseUrl: string | null;
  currentAuth: string | null;
  currentModel: string | null;
  usingProxy?: boolean;
  proxy?: MuseCodeProxyStatus;
}

export type ByokUsageSource = "muse_code" | "group_chat";

export interface MuseAccountDayUsage {
  accountId: string;
  alias: string;
  turns: number;
  estimatedInputTokens: number;
  estimatedOutputTokens: number;
  quotaDeltaPercent: number;
  lastSeenUsedPercent: number | null;
}

export interface ByokModelDayUsage {
  source: ByokUsageSource;
  providerId: string;
  providerName: string;
  model: string;
  requests: number;
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
  exactRequests: number;
}

export interface UsageDayBucket {
  date: string; // YYYY-MM-DD
  museAccounts: Record<string, MuseAccountDayUsage>;
  byokModels: Record<string, ByokModelDayUsage>;
}

export interface UsageHourBucket {
  /** UTC epoch hour start in ms (Math.floor(nowMs / 3_600_000) * 3_600_000) */
  hourStartMs: number;
  museAccounts: Record<string, MuseAccountDayUsage>;
  byokModels: Record<string, ByokModelDayUsage>;
}

export interface UsageLedger {
  version: number;
  updatedAtMs: number;
  days: UsageDayBucket[];
  hours?: UsageHourBucket[];
}

export interface MuseCodeTestResult {
  ok: boolean;
  latencyMs: number;
  statusCode: number | null;
  models: string[];
  message: string;
}

export type SkillScope = "global" | "muse_chat" | "group_chat";

export interface SkillRecord {
  id: string;
  name: string;
  slug: string;
  description: string;
  category: string;
  content: string;
  enabled: boolean;
  scope: SkillScope;
  sourcePath: string | null;
  pluginId: string | null;
  updatedAtMs: number;
}

export interface PluginSlashCommand {
  command: string;
  title: string;
  description: string;
  template: string;
}

export interface PluginWebhookAction {
  id: string;
  name: string;
  description: string;
  url: string;
  method: "POST" | "GET";
  headers: Record<string, string>;
  bodyTemplate: string;
  insertMode: "append_composer" | "copy" | "notify";
}

export interface PluginRecord {
  id: string;
  name: string;
  version: string;
  description: string;
  author: string;
  builtin: boolean;
  enabled: boolean;
  category: "automation" | "ui" | "prompt" | "connector" | "bundle";
  config: Record<string, unknown>;
  customCss?: string;
  slashCommands?: PluginSlashCommand[];
  webhooks?: PluginWebhookAction[];
  bundledSkills?: Array<{
    name: string;
    slug?: string;
    description: string;
    category?: string;
    content: string;
  }>;
  updatedAtMs: number;
}

export type GroupReplyStatus =
  | "queued"
  | "sending"
  | "streaming"
  | "waiting_approval"
  | "done"
  | "stopped"
  | "needs_auth"
  | "error";

export interface GroupChatAttachment {
  id: string;
  /** P1: image | video | file (absent = image, legacy). */
  kind?: "image" | "video" | "file";
  mimeType: string;
  /** Inline data URL for small images; "" for large/local files. */
  dataUrl: string;
  name?: string | null;
  sizeBytes?: number | null;
  /** P1: device-local path under artifacts/ for large files (never synced as-is). */
  localPath?: string | null;
  /** P1: sha256 of the file body, verified on save/upload. */
  sha256?: string | null;
}

export interface GroupQuoteRef {
  messageId: string;
  senderName: string;
  snippet: string;
}

export interface GroupSharedSkill {
  id: string;
  name: string;
  description: string;
  content: string;
  enabled: boolean;
  globalSkillId?: string | null;
}

export interface GroupMemberRole {
  member: MemberKey;
  role: string;
}

export type GroupWorkflowMode = "parallel" | "review" | "a2a_relay" | "commander";

export interface GroupThreadBinding {
  member: MemberKey;
  threadUrl: string;
  updatedAtMs: number;
}

export interface GroupArtifact {
  id: string;
  /** image | video | file */
  kind: string;
  url?: string | null;
  localPath?: string | null;
  dataUrl?: string | null;
  mimeType?: string | null;
  sizeBytes?: number | null;
  sha256?: string | null;
  createdAtMs: number;
  /** P1: original file name reported by the member/sidecar. */
  name?: string | null;
  /** P1: explicit failure when the body could not be saved/verified. */
  saveError?: string | null;
}

/** Whole approval object persisted on a suspended protocol turn. */
export interface GroupApprovalOption {
  label: string;
  decision: string;
  destructive?: boolean;
}

export interface GroupApprovalRecord {
  provider: string;
  approvalId: string;
  conversationId?: string | null;
  dispatchId?: string | null;
  displayHint?: string | null;
  messageRevision?: number | null;
  allowAlwaysScope?: string | null;
  inputMode?: string | null;
  inputPlaceholder?: string | null;
  summary: string;
  options: GroupApprovalOption[];
  /** Protocol session the approval belongs to (resume handle). */
  sessionId?: string | null;
  receivedAtMs?: number | null;
}

export interface GroupProtocolSession {
  member: MemberKey;
  sessionId: string;
  title: string;
  updatedAtMs: number;
}

export interface GroupContextDelivery {
  member: MemberKey;
  deliveredMessageIds: string[];
  fingerprint: string;
  updatedAtMs: number;
  /** P1: last team-brief version delivered to this member. */
  briefVersion?: number;
}

/** P1 team shared brief, versioned per group. */
export interface GroupBrief {
  version: number;
  text: string;
  /** Previous version text, for changed-segment delivery. */
  prevText?: string | null;
  updatedAtMs: number;
  updatedBy?: string | null;
}

export interface GroupBriefAck {
  member: MemberKey;
  version: number;
  updatedAtMs: number;
}

export interface GroupChatMessage {
  id: string;
  role: "user" | "assistant";
  sender: MemberKey | null;
  senderName: string;
  content: string;
  createdAtMs: number;
  status: GroupReplyStatus;
  targets: MemberKey[];
  error: string | null;
  stageLabel?: string | null;
  hopDepth?: number;
  autoRoutedChannel?: string | null;
  attachments?: GroupChatAttachment[];
  quote?: GroupQuoteRef | null;
  artifacts?: GroupArtifact[] | null;
  /** Dispatch channel that produced / is producing this reply. */
  channel?: "protocol" | "dom" | null;
  /** Present while a protocol turn is suspended on a confirmation card. */
  protocolApproval?: GroupApprovalRecord | null;
  /** P1: actual model that produced this reply (Muse = "默认模型"). */
  model?: string | null;
}

/** P1 direct (1:1) chat with one member; messages reuse GroupChatMessage. */
export interface DirectChatRecord {
  id: string;
  member: MemberKey;
  title: string;
  createdAtMs: number;
  updatedAtMs: number;
  /** Remembered model for this conversation (API/CLI; Muse = default). */
  model?: string | null;
  messages: GroupChatMessage[];
  /** 1.13.8 per-chat isolation switches. */
  syncToOtherDevices?: boolean;
  memoryIsolated?: boolean;
  remoteCopyDeletePending?: boolean;
  isolationEpoch?: number;
}

export interface GroupChatRecord {
  id: string;
  name: string;
  members: MemberKey[];
  createdAtMs: number;
  messages: GroupChatMessage[];
  sharedContext: string;
  sharedSkills: GroupSharedSkill[];
  memberRoles: GroupMemberRole[];
  workflowMode: GroupWorkflowMode;
  maxRelayHops: number;
  threadBindings: GroupThreadBinding[];
  contextDelivery?: GroupContextDelivery[];
  protocolSessions?: GroupProtocolSession[];
  protocolTopicEpoch?: number;
  /** P1 team shared brief + per-member acknowledged versions. */
  brief?: GroupBrief | null;
  briefAcks?: GroupBriefAck[];
  /** P1 per-member model choice in this group (item 7). */
  memberModels?: GroupMemberModel[];
  /** 1.13.8 per-chat isolation switches. */
  syncToOtherDevices?: boolean;
  memoryIsolated?: boolean;
  remoteCopyDeletePending?: boolean;
}

export interface GroupMemberModel {
  member: MemberKey;
  model: string;
  updatedAtMs: number;
}

export interface SiteAdapterConfig {
  id: string;
  name: string;
  hostPatterns: string[];
  composerSelectors: string[];
  sendButtonSelectors: string[];
  stopButtonSelectors: string[];
  messageListSelectors: string[];
  assistantMessageSelectors: string[];
  newChatSelectors: string[];
  newChatUrl: string | null;
  threadUrlPatterns: string[];
  transientStatusWords: string[];
  chatApiPatterns: string[];
  preferEnterSubmit: boolean;
  asyncAgent: boolean;
}

export interface SiteAdaptersSnapshot {
  adapters: SiteAdapterConfig[];
  hasOverrides: boolean;
  overrideJson: string;
}

export interface WebDavConfig {
  url: string;
  username: string;
  password: string;
  filename: string;
}

export interface BoundRelayDevice {
  deviceId: string;
  idPub: string;
  deviceName: string;
  platform: string;
  createdAtMs: number;
  lastSeenAtMs: number;
  scope: string;
  relayTokenHash: string;
}

export interface RelayPendingPairing {
  deviceId: string;
  deviceName: string;
  platform: string;
  sas: string;
  expiresAtMs: number;
}

export interface RelayConfig {
  enabled: boolean;
  port: number;
  token: string;
  relayUrl: string;
  roomId: string;
  e2eeKey: string;
  mobileBaseUrl: string;
  devices?: BoundRelayDevice[];
  allowRemoteApproval?: boolean;
  pendingRelayRevokes?: string[];
  pairFailedAttempts?: number;
}

export interface RelayState {
  running: boolean;
  port: number;
  lanUrls: string[];
  pairUrl: string | null;
  remoteConnected: boolean;
  remotePairUrl: string | null;
  lastClientAtMs: number | null;
  connectedPeers: number;
  error: string | null;
  androidPairPayload?: string | null;
  androidManualCode?: string | null;
  androidPairExpiresAtMs?: number | null;
  hostDeviceId?: string | null;
  pendingPairing?: RelayPendingPairing | null;
  boundOnlineDeviceIds?: string[];
}

export type RelayVaultStorageMode = "local_folder" | "webdav" | "google_drive";

export interface RelayVaultPeerRule {
  id: string;
  readerAccountId: string;
  sourceAccountId: string;
  includeSoul: boolean;
  includeSkills: boolean;
  includeAgents: boolean;
  includeTasks: boolean;
}

export interface RelayVaultAccountProfile {
  accountId: string;
  soulMd: string;
  lastBackupAtMs: number | null;
}

export interface RelayVaultConfig {
  enabled: boolean;
  storageMode: RelayVaultStorageMode;
  localFolderPath: string;
  webdavSubdir: string;
  googleDriveFolderName: string;
  googleDriveAccessToken: string;
  googleDriveFolderId: string;
  dailyBackupEnabled: boolean;
  dailyBackupHour: number;
  lastDailyBackupDate: string;
  autoRelayEnabled: boolean;
  relayChainAccountIds: string[];
  relayThresholdRemainingPct: number;
  emergencyScanIntervalMins: number;
  peerRules: RelayVaultPeerRule[];
  accountProfiles: RelayVaultAccountProfile[];
}

export interface RelayVaultEmergencyTask {
  id: string;
  fileName: string;
  sourceAccountId: string;
  sourceAccountAlias: string;
  targetAccountId: string | null;
  title: string;
  createdAtMs: number;
  status: "pending" | "done";
  preview: string;
}

export interface RelayVaultStatus {
  lastBackupAtMs: number | null;
  lastScanAtMs: number | null;
  lastRelayAtMs: number | null;
  lastMessage: string | null;
  pendingEmergencyCount: number;
  pendingTasks: RelayVaultEmergencyTask[];
}

export interface AppSettings {
  theme: ThemeMode;
  language?: LanguageMode;
  minimizeToTray: boolean;
  globalShortcut: string;
  autoApprove: boolean;
  isolateSameProxyKeepAlive: boolean;
  sameProxyWarmLimit?: number;
  pauseBackgroundConnections?: boolean;
  desktopNotifications?: boolean;
  silentSyncIntervalMins: number;
  skillsWatchDir: string;
  webdav: WebDavConfig;
  autoCheckUpdates?: boolean;
  /** Group dispatch prefers the protocol sidecar, DOM as fallback. */
  protocolGroupEnabled?: boolean;
  dispatchApiEnabled?: boolean;
  /** Milestone C: also sync artifact file bodies (by sha256, capped). Default off. */
  artifactSyncEnabled?: boolean;
  /** P1: per-file artifact sync cap in bytes. Default 25MB. */
  artifactSyncMaxFileBytes?: number;
  /** P1: total artifact sync cap in bytes. Default 200MB. */
  artifactSyncMaxTotalBytes?: number;
  /** P1: dispatch avoids accounts at/above this weekly used %. Default 90. */
  quotaAvoidThresholdPercent?: number;
  /** P1 archive retention: keep messages newer than N days. Default 90. */
  groupArchiveKeepDays?: number;
  /** P1 archive retention: always keep newest N per group. Default 500. */
  groupArchiveKeepMessagesPerGroup?: number;
  /** Milestone D: periodic auto-sync, default off, device-local. */
  autoSyncEnabled?: boolean;
  /** Memory backup schedule, device-local. Default "daily". */
  memoryBackupInterval?: "off" | "6h" | "daily" | "weekly";
  /** Keep newest N memory backups per account. Default 10. */
  memoryBackupKeep?: number;
  relay?: RelayConfig;
  relayVault?: RelayVaultConfig;
}

export type UpdateStatusKind =
  | "idle"
  | "checking"
  | "available"
  | "up_to_date"
  | "downloading"
  | "downloaded"
  | "error";

export interface UpdateState {
  status: UpdateStatusKind;
  currentVersion: string;
  latestVersion: string | null;
  hasUpdate: boolean;
  releaseTitle: string | null;
  releaseNotes: string | null;
  releaseUrl: string | null;
  downloadUrl: string | null;
  assetName: string | null;
  assetSize: number | null;
  assetSha256?: string | null;
  publishedAt: string | null;
  checkedAtMs: number | null;
  progress: number;
  message: string | null;
}

export interface ProxyTestResult {
  ok: boolean;
  latencyMs: number;
  statusCode: number | null;
  targetHost: string;
  usedProxy: boolean;
  message: string;
  /**
   * Exit IP observed through the tested proxy chain itself. Absent/null
   * when no proxy was configured (the lookup is not run at all then) or
   * when the lookup failed — see exitIpError. Never filled from a direct
   * connection as a fallback.
   */
  exitIp?: string | null;
  /** Two-letter country code for the exit IP, when the endpoint gives one. */
  exitCountry?: string | null;
  /**
   * Why the exit IP lookup failed, with proxy credentials redacted.
   * Separate from `ok`, which still describes muse.ai connectivity only.
   */
  exitIpError?: string | null;
}

export interface CookieSpec {
  name: string;
  value: string;
  domain: string;
  path: string;
  secure: boolean;
  httpOnly: boolean;
  sameSite?: "lax" | "strict" | "none" | "unspecified";
  expirationDate?: number;
  hostOnly?: boolean;
  session?: boolean;
}

export interface CookieExpirySummary {
  expiresAtMs: number | null;
  sessionOnly: boolean;
}

export interface SyncImportSummary {
  addedAccounts: number;
  updatedAccounts: number;
  importedCookieAccounts: number;
  mergedGroups: number;
  mergedExternalAgents: number;
  mergedSkills: number;
  mergedPlugins: number;
}

export interface WebDavTestResult {
  ok: boolean;
  remoteUrl: string;
  fileExists: boolean;
  message: string;
}

export interface WebDavPushResult {
  remoteUrl: string;
  accountCount: number;
  cookieAccountCount: number;
  sizeBytes: number;
}

export interface MuseStoreFile {
  version: number;
  accounts: MuseAccountRecord[];
  lastActiveAccountId: string | null;
  groupChats: GroupChatRecord[];
  externalAgents: ExternalAgentRecord[];
  museCodeProviders?: MuseCodeProviderRecord[];
  activeMuseCodeProviderId?: string | null;
  museCodeProxyEnabled?: boolean;
  museCodeProxyPort?: number;
  skills: SkillRecord[];
  plugins: PluginRecord[];
  siteAdapterOverrides: SiteAdapterConfig[];
  settings: AppSettings;
}

export interface ApprovalAuditRecord {
  id: string;
  atMs: number;
  deviceId: string;
  deviceName: string;
  kind: string;
  member: string;
  group: string;
  decision: string;
  decisionLabel: string;
  summary: string;
  clientRequestId: string;
  result: string;
  resultAtMs?: number | null;
}

export interface ManagerSnapshot {
  platform: string;
  appVersion: string;
  activeSection: AppSection;
  accounts: MuseAccountRecord[];
  activeAccountId: string | null;
  warmAccountIds: string[];
  accountErrors: AccountPageError[];
  accountBotStates?: AccountBotState[];
  syncingAccountIds?: string[];
  groupChats: GroupChatRecord[];
  activeGroupId: string | null;
  directChats?: DirectChatRecord[];
  activeDirectChatId?: string | null;
  externalAgents: ExternalAgentRecord[];
  museCodeProviders?: MuseCodeProviderRecord[];
  museCodeStatus?: MuseCodeStatus;
  usageLedger?: UsageLedger;
  skills: SkillRecord[];
  plugins: PluginRecord[];
  quickPrompts?: QuickPromptRecord[];
  siteAdapters: SiteAdaptersSnapshot;
  settings: AppSettings;
  globalShortcutActive: boolean;
  globalShortcutError: string | null;
  notice: string | null;
  userDataDir: string;
  skillsDir: string;
  updateState?: UpdateState;
  downloads?: DownloadItemRecord[];
  relayState?: RelayState;
  relayVaultStatus?: RelayVaultStatus;
  syncState?: SyncState;
  /** Memory backup version metadata (never ciphertext). */
  memoryBackups?: MemoryBackupMeta[];
  memoryBackupState?: MemoryBackupStateInfo;
  approvalAudit?: ApprovalAuditRecord[];
  /** 1.13.7 login-sync audit + synced registry (no cookie data). */
  loginSyncAudit?: LoginSyncAuditRecord[];
  syncedLogins?: SyncedLoginRecord[];
  loginSyncOffer?: LoginSyncOfferInfo | null;
  /** Approval-notify config, masked (never URLs/secrets/AppSecret). */
  approvalNotify?: ApprovalNotifyState;
}

export interface LoginSyncAuditRecord {
  id: string;
  atMs: number;
  action: string;
  deviceId: string;
  deviceName: string;
  accountAliases: string[];
  cookieCount: number;
  detail: string;
}

export interface SyncedLoginRecord {
  deviceId: string;
  deviceName: string;
  accountId: string;
  accountAlias: string;
  syncedAtMs: number;
  cookieCount: number;
  status: "active" | "logout_pending" | "logged_out" | string;
  logoutCommandId?: string | null;
  logoutRequestedAtMs?: number | null;
  loggedOutAtMs?: number | null;
}

export interface LoginSyncOfferInfo {
  deviceId: string;
  deviceName: string;
  accountAliases: string[];
  expiresAtMs: number;
}

/** Masked approval-notification state from the Mac host. */
export interface ApprovalNotifyState {
  wecomEnabled: boolean;
  wecomConfigured: boolean;
  qqEnabled: boolean;
  qqConfigured: boolean;
  qqSecretConfigured: boolean;
  /** 1.13.2 QQ transport: official bot vs legacy generic webhook. */
  qqMode?: "official" | "webhook";
  qqBotAppIdConfigured?: boolean;
  qqBotSecretConfigured?: boolean;
  qqBotOpenIdConfigured?: boolean;
  qqBotConfigured?: boolean;
  qqCaptureState?: "idle" | "listening" | "captured" | "error";
  qqCaptureMessage?: string | null;
  qqBotAddLinkConfigured?: boolean;
  qqBotQrImageConfigured?: boolean;
  reminderMinutes: number;
  /** 1.13.9 account-page approval monitor (default on). */
  monitorAccountPageApprovals?: boolean;
  accountPagePendingCount?: number;
  lastResult?: string | null;
  lastResultAtMs?: number | null;
}

/** Memory backup version metadata shown in the UI. */
export interface MemoryBackupMeta {
  id: string;
  accountId: string;
  accountAlias: string;
  createdAtMs: number;
  deviceId: string;
  sectionCount: number;
  sizeBytes: number;
  sha256: string;
  formatVersion: number;
}

export interface MemoryBackupPendingApproval {
  jobId: string;
  accountId: string;
  accountAlias: string;
  kind: "backup" | "restore";
  approval: {
    provider: string;
    approvalId: string;
    summary: string;
    options: Array<{ label: string; decision: string; destructive?: boolean }>;
  };
}

export interface MemoryRestoreResultInfo {
  backupId: string;
  targetAccountId: string;
  targetAlias: string;
  mode: "merge" | "overwrite";
  verdict: "success" | "partial" | "failed";
  detail: string;
  atMs: number;
}

export interface MemoryBackupStateInfo {
  passphraseArmed: boolean;
  runningAccountIds: string[];
  pendingApprovals: MemoryBackupPendingApproval[];
  lastRestoreResult?: MemoryRestoreResultInfo | null;
}

/** Milestone C incremental-sync bookkeeping (device-local). */
export interface SyncState {
  deviceId: string;
  seq: number;
  lastSyncAtMs: number;
  lastStatus: string;
  lastError: string;
  lastSummary: string;
  known: Record<string, unknown>;
  conflicts: Array<{
    recordId: string;
    keptDeviceId: string;
    discardedDeviceId: string;
    discardedPayloadJson: string;
    discardedDeleted: boolean;
    atMs: number;
  }>;
  log: string[];
}

export interface SyncResultInfo {
  pushedShards: number;
  pulledShards: number;
  appliedRecords: number;
  conflictCount: number;
  uploadedBytes: number;
  downloadedBytes: number;
  summary: string;
}
