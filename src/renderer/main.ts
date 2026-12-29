import qrcode from "qrcode-generator";
import {
  COMMON_TIMEZONE_PRESETS,
  LOCAL_PROXY_PRESETS,
  normalizeProxyInput,
} from "../shared/account-network";
import {
  GROUP_SCENARIO_TEMPLATES,
  applyGroupTemplateToMembers,
  type GroupScenarioTemplate,
} from "../shared/group-templates";
import {
  filterValidMembers,
  isSharePreviewCommitValid,
  mergeCompressedAttachment,
  promoteOrderedMember,
  toggleOrderedMember,
} from "../shared/group-ui-helpers";
import { prunePlan, searchGroupMessages } from "../shared/group-search";
import { evaluateAccountQuota, formatRemainingExpiry, quotaStaleness, shouldAvoidQuota } from "../shared/quota";
import {
  createDefaultRelayVaultConfig,
  getAccountRemainingPercent,
} from "../shared/relay-vault";
import { BUILTIN_SKILL_PRESETS, SAMPLE_CUSTOM_PLUGIN_MANIFEST } from "../shared/skills-plugins";
import {
  aggregateUsageLedger,
  formatCompactTokens,
  usageSummaryToCsv,
  type UsageRange,
} from "../shared/usage";
import type {
  AppSection,
  DownloadItemRecord,
  ExternalAgentKind,
  GroupChatAttachment,
  GroupChatRecord,
  GroupQuoteRef,
  GroupSharedSkill,
  GroupWorkflowMode,
  LanguageMode,
  ManagerSnapshot,
  MemberKey,
  MemberKind,
  MuseAccountRecord,
  MuseCodeAuthMode,
  MuseCodePresetKind,
  MuseCodeProviderRecord,
  MuseCodeTestResult,
  RelayVaultConfig,
  RelayVaultPeerRule,
  RelayVaultStorageMode,
  ScheduledTaskItem,
  SharedCapabilityItem,
  SkillScope,
} from "../shared/types";
import type { MuseDesktopApi } from "./bridge";
import { createNativeMuseApi } from "./bridge";
import {
  buildAuditCapabilitiesPrompt,
  buildBatchImportCapabilitiesPrompt,
  parseCapabilitiesReply,
  wrapGroupMemoryIsolationPrompt,
} from "./capability-sync";
import { renderGroupRichMarkdown } from "./group-markdown";
import {
  MAX_SHARE_MESSAGES_ALL,
  renderGroupShareCard,
  type ShareCardRenderResult,
} from "./group-share-card";
import { loadLanguagePref, resolveLang, saveLanguagePref, t } from "./i18n";
import { applyEnglishDomPass, pickLocalizedReleaseNotes, translateZhToEn } from "./i18n-dom";
import { BRAND_LOGO_SVG, ICO } from "./icons";

const api: MuseDesktopApi = createNativeMuseApi();
let snapshot: ManagerSnapshot | null = null;
let localToast: { text: string; isError: boolean } | null = null;
let dismissedSnapshotNotice: string | null = null;
let lastSeenSnapshotNotice: string | null = null;
let snapshotNoticeTimer: number | null = null;
let toastTimer: number | null = null;

// Local UI state
let sidebarCollapsed = false;
let accountSearch = "";
let selectedAccountTag = "";
let skillsTab: "skills" | "plugins" | "sync_hub" = "skills";
let syncSubTab: "backup" | "relay_vault" = "backup";
let relayVaultSoulAccountId = "";
let relayVaultDraft: RelayVaultConfig | null = null;
// 1.13.0 approval-notify form draft: typed webhook URLs/secret live
// only in this in-memory draft until saved to the Mac 0600 file.
const approvalNotifyDraft: {
  wecomUrl: string; qqUrl: string; qqSecret: string;
  qqMode: "official" | "webhook" | null;
  qqBotAppId: string; qqBotSecret: string; qqBotOpenId: string;
  qqBotAddLink: string;
  wecomEnabled: boolean | null; qqEnabled: boolean | null;
  reminder: number | null;
  monitorAccountPage: boolean | null;
} = {
  wecomUrl: "", qqUrl: "", qqSecret: "", qqMode: null,
  qqBotAppId: "", qqBotSecret: "", qqBotOpenId: "", qqBotAddLink: "",
  wecomEnabled: null, qqEnabled: null, reminder: null,
  monitorAccountPage: null,
};
// Saved QQ-bot add-link / QR image, fetched on demand from the Mac
// host (kept out of the snapshot); rendered locally as a QR.
const qqBotQrCache = { loaded: false, loading: false, addLink: "", qrImageDataUrl: "" };
let relayVaultDraftDirty = false;
let relayVaultPeerReaderId = "";
let relayVaultPeerSourceId = "";
let relayVaultManualSourceId = "";
let skillSearch = "";
let languagePref: LanguageMode = loadLanguagePref();
const CAP_STORAGE_KEY = "muse_shared_capabilities_v1";
let sharedCapabilities: SharedCapabilityItem[] = (() => {
  try {
    const raw = localStorage.getItem(CAP_STORAGE_KEY);
    if (raw) {
      const parsed = JSON.parse(raw);
      if (Array.isArray(parsed)) return parsed;
    }
  } catch {
    // ignore
  }
  return [];
})();
let capSourceAccountId = "";
let capTargetAccountId = "";
let capPasteOpen = false;
let capPasteText = "";
let miniMode = false;
let splitSecondaryAccountId: string | null = null;
let splitRatio = 0.5;
let preSplitSidebarCollapsed: boolean | null = null;
let splitDualSend = false;

function isSplitViewActive(): boolean {
  if (miniMode || !snapshot || !splitSecondaryAccountId) return false;
  if (splitSecondaryAccountId === snapshot.activeAccountId) return false;
  return snapshot.accounts.some((a) => a.id === splitSecondaryAccountId);
}

async function openSplitView(preferredSecondaryId?: string): Promise<void> {
  if (!snapshot) return;
  if (miniMode) {
    showToast(bi("请先退出迷你模式再开启分屏", "Exit Mini Mode to use Split View"), false);
    return;
  }
  const activeId = snapshot.activeAccountId;
  const candidates = snapshot.accounts.filter((a) => a.id !== activeId);
  if (candidates.length === 0) {
    showToast(bi("至少需要 2 个账号才能开启分屏对照", "Add at least 2 accounts to use Split View"), false);
    return;
  }
  const targetId =
    preferredSecondaryId && candidates.some((a) => a.id === preferredSecondaryId)
      ? preferredSecondaryId
      : candidates.find((a) => snapshot!.warmAccountIds.includes(a.id))?.id || candidates[0].id;

  const wasActive = isSplitViewActive();
  splitSecondaryAccountId = targetId;
  if (!wasActive) {
    preSplitSidebarCollapsed = sidebarCollapsed;
    if (!sidebarCollapsed) {
      sidebarCollapsed = true;
      await api.setSidebarCollapsed(true);
    }
  }
  if (snapshot.activeSection !== "accounts") {
    await api.setSection("accounts");
  }
  const res = await api.setSplitView(targetId, splitRatio);
  splitSecondaryAccountId = res.secondaryAccountId || targetId;
  if (typeof res.ratio === "number" && res.ratio > 0) splitRatio = res.ratio;
  render();
}

async function closeSplitView(): Promise<void> {
  if (!splitSecondaryAccountId) return;
  splitSecondaryAccountId = null;
  splitDualSend = false;
  await api.setSplitView(null);
  if (preSplitSidebarCollapsed !== null) {
    const restore = preSplitSidebarCollapsed;
    preSplitSidebarCollapsed = null;
    if (sidebarCollapsed !== restore) {
      sidebarCollapsed = restore;
      await api.setSidebarCollapsed(restore);
    }
  }
  render();
}

async function swapSplitAccounts(): Promise<void> {
  if (!snapshot || !isSplitViewActive() || !splitSecondaryAccountId || !snapshot.activeAccountId) return;
  const prevActive = snapshot.activeAccountId;
  const nextActive = splitSecondaryAccountId;
  splitSecondaryAccountId = prevActive;
  await api.selectAccount(nextActive);
  await api.setSplitView(prevActive, splitRatio);
  render();
}
let groupIsolateMemory = (() => {
  try { return localStorage.getItem("muse_group_isolate_mem_v1") === "1"; } catch { return false; }
})();
let dynamicAvatarAccent = (() => {
  try { return localStorage.getItem("muse_dynamic_accent_v1") === "1"; } catch { return false; }
})();
let privacyPin = (() => {
  try { return localStorage.getItem("muse_privacy_pin_v1") || ""; } catch { return ""; }
})();
let appLocked = Boolean(privacyPin);
let lockError = "";
let lastAccentAvatarKey = "";
let lastRenderedShellHtml = "";
let lastRenderedShellLang = "";
let lastRenderedGroupFeedHtml = "";
let lastRenderedGroupShellNoFeed = "";
let isImeComposing = false;
let pendingRenderAfterIme = false;
// A native <select> menu is torn down when render() replaces
// root.innerHTML, and background snapshots (5s account probe,
// relay events, quota) arrive constantly — so an open dropdown
// used to snap shut and the pick was lost/reset to the old value.
// While a select menu is open, defer full renders and flush once
// the interaction ends (change / Escape / blur / click elsewhere),
// with a failsafe so the UI can never stay stale for long.
let selectMenuOpenId: string | null = null;
let selectMenuOpenedAtMs = 0;
let pendingRenderAfterSelect = false;
let selectMenuFailsafeTimer: number | null = null;
function beginSelectInteraction(id: string): void {
  selectMenuOpenId = id;
  selectMenuOpenedAtMs = Date.now();
  if (selectMenuFailsafeTimer !== null) window.clearTimeout(selectMenuFailsafeTimer);
  selectMenuFailsafeTimer = window.setTimeout(() => {
    selectMenuFailsafeTimer = null;
    endSelectInteraction(0);
  }, 20000);
}
function endSelectInteraction(flushDelayMs: number): void {
  if (!selectMenuOpenId && !pendingRenderAfterSelect) return;
  selectMenuOpenId = null;
  if (selectMenuFailsafeTimer !== null) {
    window.clearTimeout(selectMenuFailsafeTimer);
    selectMenuFailsafeTimer = null;
  }
  if (pendingRenderAfterSelect) {
    // Give the change handler's own snapshot a chance to render
    // first (it clears the pending flag); flush only if none came.
    window.setTimeout(() => {
      if (pendingRenderAfterSelect && !selectMenuOpenId) {
        pendingRenderAfterSelect = false;
        render();
      }
    }, flushDelayMs);
  }
}

function applyDynamicAvatarAccent(): void {
  const root = document.documentElement;
  if (!dynamicAvatarAccent || !snapshot) {
    if (lastAccentAvatarKey) {
      root.style.removeProperty("--primary");
      root.style.removeProperty("--primary-soft");
      lastAccentAvatarKey = "";
    }
    return;
  }
  const acc = snapshot.accounts.find((a) => a.id === snapshot?.activeAccountId);
  const src = acc?.avatarUrl || "";
  if (!src) {
    root.style.removeProperty("--primary");
    root.style.removeProperty("--primary-soft");
    lastAccentAvatarKey = "";
    return;
  }
  if (src === lastAccentAvatarKey) return;
  lastAccentAvatarKey = src;
  const img = new Image();
  img.crossOrigin = "anonymous";
  img.onload = () => {
    try {
      const c = document.createElement("canvas");
      c.width = 16;
      c.height = 16;
      const ctx = c.getContext("2d");
      if (!ctx) return;
      ctx.drawImage(img, 0, 0, 16, 16);
      const data = ctx.getImageData(0, 0, 16, 16).data;
      let rSum = 0, gSum = 0, bSum = 0, count = 0;
      for (let i = 0; i < data.length; i += 4) {
        if (data[i + 3] < 128) continue;
        const r = data[i], g = data[i + 1], b = data[i + 2];
        const max = Math.max(r, g, b), min = Math.min(r, g, b);
        if (max - min < 22 || max < 40 || min > 225) continue;
        rSum += r; gSum += g; bSum += b; count += 1;
      }
      if (count < 4) return;
      const r = Math.max(24, Math.min(205, Math.round(rSum / count)));
      const g = Math.max(24, Math.min(185, Math.round(gSum / count)));
      const b = Math.max(24, Math.min(215, Math.round(bSum / count)));
      root.style.setProperty("--primary", `rgb(${r}, ${g}, ${b})`);
      root.style.setProperty("--primary-soft", `rgba(${r}, ${g}, ${b}, 0.12)`);
    } catch {
      // ignore cross-origin canvas taint
    }
  };
  img.src = src;
}

function bi(zh: string, en: string): string {
  return resolveLang(languagePref) === "en-US" ? en : zh;
}

function saveSharedCapabilities(): void {
  try {
    localStorage.setItem(CAP_STORAGE_KEY, JSON.stringify(sharedCapabilities));
  } catch {
    // ignore
  }
}

function mergeSharedCapabilities(incoming: SharedCapabilityItem[]): number {
  let addedOrUpdated = 0;
  for (const item of incoming) {
    const idx = sharedCapabilities.findIndex(
      (x) => x.kind === item.kind && x.name.toLowerCase() === item.name.toLowerCase()
    );
    if (idx >= 0) {
      const prev = sharedCapabilities[idx];
      const mergedSynced = Array.from(new Set([...prev.syncedAccountIds, ...item.syncedAccountIds]));
      sharedCapabilities[idx] = { ...prev, ...item, id: prev.id, syncedAccountIds: mergedSynced };
    } else {
      sharedCapabilities.unshift(item);
    }
    addedOrUpdated += 1;
  }
  saveSharedCapabilities();
  return addedOrUpdated;
}
let selectedGroupTargets: MemberKey[] = [];
let selectedAutoChannels: MemberKind[] = [];
const groupDraftByGroup = new Map<string, string>();
const groupDraftVersionByGroup = new Map<string, number>();
const groupSendInFlightByGroup = new Set<string>();
const groupAttachmentsByGroup = new Map<string, GroupChatAttachment[]>();
const groupAttachmentEpochByGroup = new Map<string, number>();
const groupCompressingCountByGroup = new Map<string, number>();
const groupQuoteByGroup = new Map<string, GroupQuoteRef>();
const groupRoundsByGroup = new Map<string, number>();
let groupSearchQuery = "";
let groupsTab: "groups" | "direct" = "groups";
let directDraftByChat = new Map<string, string>();

function getGroupAttachments(groupId: string): GroupChatAttachment[] {
  return groupAttachmentsByGroup.get(groupId) || [];
}

function getGroupAttachmentEpoch(groupId: string): number {
  return groupAttachmentEpochByGroup.get(groupId) || 0;
}

function bumpGroupAttachmentEpoch(groupId: string): number {
  const next = getGroupAttachmentEpoch(groupId) + 1;
  groupAttachmentEpochByGroup.set(groupId, next);
  return next;
}

function isGroupCompressingImages(groupId: string): boolean {
  return (groupCompressingCountByGroup.get(groupId) || 0) > 0;
}

function getGroupRounds(groupId: string): number {
  return groupRoundsByGroup.get(groupId) || 1;
}

function isDarkThemeActive(): boolean {
  return document.documentElement.dataset.theme === "dark";
}

function decodeUtf8Base64(b64: string): string {
  try {
    return decodeURIComponent(escape(atob(b64)));
  } catch {
    try {
      return atob(b64);
    } catch {
      return "";
    }
  }
}

async function compressImageFileToAttachment(file: File): Promise<GroupChatAttachment | null> {
  const allowed = ["image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif"];
  const rawType = (file.type || "").toLowerCase();
  if (rawType && !allowed.includes(rawType)) {
    showToast(bi("仅支持 PNG / JPG / WebP / GIF 格式图片", "Only PNG / JPG / WebP / GIF images are supported"), true);
    return null;
  }
  const mime = allowed.includes(rawType) ? rawType : "image/png";
  const rawDataUrl = await new Promise<string>((resolve) => {
    const reader = new FileReader();
    reader.onload = () => resolve(typeof reader.result === "string" ? reader.result : "");
    reader.onerror = () => resolve("");
    reader.readAsDataURL(file);
  });
  if (!/^data:image\/(?:png|jpeg|jpg|webp|gif);base64,/i.test(rawDataUrl)) {
    showToast(bi("仅支持 PNG / JPG / WebP / GIF 格式图片", "Only PNG / JPG / WebP / GIF images are supported"), true);
    return null;
  }

  // Compress large non-GIF images so store JSON and multimodal API payloads stay fast
  let finalDataUrl = rawDataUrl;
  let finalMime = mime;
  if (mime !== "image/gif" && (file.size > 900_000 || rawDataUrl.length > 1_200_000)) {
    const compressed = await new Promise<string>((resolve) => {
      const img = new Image();
      img.onload = () => {
        try {
          const maxDim = 1600;
          let w = img.naturalWidth || 800;
          let h = img.naturalHeight || 600;
          if (w > maxDim || h > maxDim) {
            const scale = maxDim / Math.max(w, h);
            w = Math.max(1, Math.round(w * scale));
            h = Math.max(1, Math.round(h * scale));
          }
          const c = document.createElement("canvas");
          c.width = w;
          c.height = h;
          const ctx = c.getContext("2d");
          if (!ctx) { resolve(""); return; }
          ctx.drawImage(img, 0, 0, w, h);
          resolve(c.toDataURL("image/jpeg", 0.85));
        } catch {
          resolve("");
        }
      };
      img.onerror = () => resolve("");
      img.src = rawDataUrl;
    });
    if (compressed.startsWith("data:image/")) {
      finalDataUrl = compressed;
      finalMime = "image/jpeg";
    }
  }
  if (finalDataUrl.length > 5_400_000) {
    showToast(bi("单张图片过大（超过 4MB 限制），请压缩后重试", "Image exceeds 4MB limit"), true);
    return null;
  }
  return {
    id: `att_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`,
    kind: "image",
    name: (file.name || `image-${Date.now().toString().slice(-4)}.png`).slice(0, 80),
    mimeType: finalMime,
    dataUrl: finalDataUrl,
    sizeBytes: Math.round((finalDataUrl.length * 3) / 4),
  };
}

async function addImageFilesToGroup(groupId: string, files: FileList | File[]): Promise<void> {
  const list = Array.from(files).filter((f) => f && f.type.startsWith("image/"));
  if (list.length === 0) return;
  const startEpoch = getGroupAttachmentEpoch(groupId);
  groupCompressingCountByGroup.set(groupId, (groupCompressingCountByGroup.get(groupId) || 0) + 1);
  lastRenderedShellHtml = "";
  render();
  try {
    for (const f of list) {
      if (getGroupAttachmentEpoch(groupId) !== startEpoch) break;
      if (!snapshot?.groupChats.some((g) => g.id === groupId) && !(snapshot?.directChats || []).some((c) => c.id === groupId)) break;
      if (getGroupAttachments(groupId).length >= 4) {
        showToast(bi("单条消息最多附带 4 张图片", "Up to 4 images per message"), true);
        break;
      }
      const att = await compressImageFileToAttachment(f);
      if (!att) continue;
      if (!snapshot?.groupChats.some((g) => g.id === groupId) && !(snapshot?.directChats || []).some((c) => c.id === groupId)) break;
      const merged = mergeCompressedAttachment({
        liveAttachments: getGroupAttachments(groupId),
        startEpoch,
        currentEpoch: getGroupAttachmentEpoch(groupId),
        incoming: att,
        maxCount: 4,
      });
      if (merged.status === "stale") break;
      if (merged.status === "limit") {
        showToast(bi("单条消息最多附带 4 张图片", "Up to 4 images per message"), true);
        break;
      }
      groupAttachmentsByGroup.set(groupId, merged.next);
      lastRenderedShellHtml = "";
      render();
    }
  } finally {
    const remaining = Math.max(0, (groupCompressingCountByGroup.get(groupId) || 1) - 1);
    if (remaining === 0) groupCompressingCountByGroup.delete(groupId);
    else groupCompressingCountByGroup.set(groupId, remaining);
    lastRenderedShellHtml = "";
    render();
  }
}

/** P1: drag/drop video/file -> chunked bridge upload (512KB chunks). */
async function addFilesToGroupChunked(groupId: string, files: File[]): Promise<void> {
  for (const file of files) {
    if (getGroupAttachments(groupId).length >= 4) {
      showToast(bi("单条消息最多附带 4 个附件", "Up to 4 attachments per message"), true);
      break;
    }
    if (file.size > 200 * 1024 * 1024) {
      showToast(bi(`附件超过 200MB 上限：${file.name}`, `Attachment over 200MB: ${file.name}`), true);
      continue;
    }
    let uploadId = "";
    try {
      const begin = await api.uploadAttachmentChunk({ phase: "begin", name: file.name });
      uploadId = begin.uploadId || "";
      const CHUNK = 512 * 1024;
      for (let off = 0; off < file.size; off += CHUNK) {
        const buf = new Uint8Array(await file.slice(off, off + CHUNK).arrayBuffer());
        let bin = "";
        for (let i = 0; i < buf.length; i += 0x8000) {
          bin += String.fromCharCode(...buf.subarray(i, i + 0x8000));
        }
        await api.uploadAttachmentChunk({
          phase: "chunk",
          uploadId,
          dataBase64: btoa(bin),
        });
      }
      const fin = await api.uploadAttachmentChunk({
        phase: "finish",
        uploadId,
        name: file.name,
        sizeBytes: file.size,
      });
      if (fin.attachment) {
        groupAttachmentsByGroup.set(groupId, [
          ...getGroupAttachments(groupId),
          fin.attachment,
        ]);
        lastRenderedShellHtml = "";
        render();
      }
    } catch (e) {
      if (uploadId) {
        void api.uploadAttachmentChunk({ phase: "abort", uploadId }).catch(() => undefined);
      }
      showToast(
        bi(`附件上传失败：${file.name}（${e instanceof Error ? e.message : String(e)}）`,
           `Attachment upload failed: ${file.name}`),
        true
      );
    }
  }
}

async function convertDataUrlToPng(dataUrl: string): Promise<string> {
  if (dataUrl.toLowerCase().startsWith("data:image/png;base64,")) return dataUrl;
  return await new Promise<string>((resolve, reject) => {
    const img = new Image();
    img.onload = () => {
      try {
        const c = document.createElement("canvas");
        c.width = img.naturalWidth || 800;
        c.height = img.naturalHeight || 600;
        const ctx = c.getContext("2d");
        if (!ctx) { reject(new Error("Canvas unavailable")); return; }
        ctx.drawImage(img, 0, 0);
        resolve(c.toDataURL("image/png"));
      } catch (e) {
        reject(e);
      }
    };
    img.onerror = () => reject(new Error("Failed to decode image"));
    img.src = dataUrl;
  });
}

function getGroupDraft(groupId: string): string {
  return groupDraftByGroup.get(groupId) || "";
}

function setGroupDraft(groupId: string, value: string): number {
  groupDraftByGroup.set(groupId, value);
  const nextVer = (groupDraftVersionByGroup.get(groupId) || 0) + 1;
  groupDraftVersionByGroup.set(groupId, nextVer);
  return nextVer;
}

function getGroupDraftVersion(groupId: string): number {
  return groupDraftVersionByGroup.get(groupId) || 0;
}
let syncPassphrase = "";
let memoryPassphraseInput = "";
let memoryRestoreBackupId = "";
let memoryRestoreTargetId = "";
let memoryRestoreMode: "merge" | "overwrite" = "merge";
const memoryPreviewByBackup = new Map<string, Array<{ name: string; charCount: number }>>();

const AVATAR_GRADIENTS = [
  "linear-gradient(135deg, #0058d6, #2589ff)",
  "linear-gradient(135deg, #0284c7, #06b6d4)",
  "linear-gradient(135deg, #059669, #10b981)",
  "linear-gradient(135deg, #d97706, #f59e0b)",
  "linear-gradient(135deg, #4f46e5, #6366f1)",
  "linear-gradient(135deg, #0f766e, #0284c7)",
];

function avatarGradientFor(seed: string): string {
  let hash = 0;
  for (let i = 0; i < seed.length; i += 1) {
    hash = (hash * 31 + seed.charCodeAt(i)) >>> 0;
  }
  return AVATAR_GRADIENTS[hash % AVATAR_GRADIENTS.length];
}

type ModalState =
  | null
  | {
      kind: "account";
      editingId: string | null;
      alias: string;
      email: string;
      note: string;
      tags: string;
      proxyUrl: string;
      timezone: string;
      cookieText: string;
      proxyTestMsg: string;
      protocolEnabled: boolean;
    }
  | {
      kind: "quick_prompts";
      editingId: string | null;
      label: string;
      content: string;
    }
  | {
      kind: "group";
      editingId: string | null;
      name: string;
      members: MemberKey[];
      templateId?: string | null;
      workflowMode?: GroupWorkflowMode;
      sharedContext?: string;
    }
  | {
      kind: "group_share";
      groupId: string;
      scope: "latest_round" | "all";
      theme: "light" | "dark";
      redactEmails: boolean;
      previewDataUrl: string;
      rendering: boolean;
      error: string;
      renderSeq: number;
      stats: ShareCardRenderResult | null;
    }
  | {
      kind: "image_preview";
      src: string;
      name: string;
      mediaKind?: "image" | "video";
    }
  | {
      kind: "external_agents";
      editingId: string | null;
      agentKind: ExternalAgentKind;
      name: string;
      baseUrl: string;
      apiKey: string;
      model: string;
      command: string;
      args: string;
      workdir: string;
      modelPresets?: string;
    }
  | {
      kind: "muse_code_provider";
      editingId: string | null;
      preset: MuseCodePresetKind;
      name: string;
      baseUrl: string;
      apiKey: string;
      model: string;
      authMode: MuseCodeAuthMode;
      testing: boolean;
      testResult: MuseCodeTestResult | null;
      availableModels: string[];
    }
  | {
      kind: "group_archive";
      groupId: string;
      keepDays: number;
      keepCount: number;
      backupDone: boolean;
    }
  | {
      kind: "group_brief";
      groupId: string;
      text: string;
    }
  | {
      kind: "group_knowledge";
      groupId: string;
      tab: "context" | "skills" | "roles";
      sharedContext: string;
      sharedSkills: GroupSharedSkill[];
      memberRoles: Record<string, string>;
    }
  | {
      kind: "skill_editor";
      editingId: string | null;
      name: string;
      slug: string;
      description: string;
      category: string;
      scope: SkillScope;
      content: string;
    }
  | {
      kind: "plugin_install";
      rawJson: string;
    }
  | {
      kind: "plugin_config";
      pluginId: string;
      customCss: string;
      extraDanger: string;
      cooldownMs: number;
      preferAlwaysAllow: boolean;
      allowAllPermissions: boolean;
      intervalMins: number;
    }
  | {
      kind: "update";
    }
  | {
      kind: "downloads";
    }
  | {
      kind: "donate";
    }
  | {
      kind: "tasks";
      loading: boolean;
      items: ScheduledTaskItem[];
    }
  | {
      kind: "command_palette";
      query: string;
    }
  | {
      kind: "pin_setup";
      pin1: string;
      pin2: string;
      error: string;
    }
  | {
      kind: "relay";
      tab: "lan" | "remote";
      selectedLanIdx: number;
      portInput: string;
      relayUrlInput: string;
      testing?: boolean;
      diagResult?: {
        ok: boolean;
        normalizedUrl: string;
        summary: string;
        hint: string;
        steps: Array<{ id: string; label: string; ok: boolean; detail: string; ms?: number }>;
      } | null;
      troubleshootOpen?: boolean;
      troubleshootInput?: string;
      loginSyncDeviceId?: string;
      loginSyncChecked?: string[];
      troubleshootOutcome?: {
        status: "ok" | "warn" | "err";
        title: string;
        reason: string;
        solution: string;
        fixCommand?: string;
        extractedUrl?: string;
      } | null;
    };

function diagnoseRelayLogText(raw: string): {
  status: "ok" | "warn" | "err";
  title: string;
  reason: string;
  solution: string;
  fixCommand?: string;
  extractedUrl?: string;
} {
  const txt = (raw || "").trim();
  const urlMatch = txt.match(/(?:wss?|https?):\/\/[a-z0-9._-]+(?::\d+)?(?:\/[^\s"'<>]*)?/i);
  const extractedUrl = urlMatch ? urlMatch[0].replace(/[.,;)]+$/, "") : undefined;

  if (/Could not detect a directory containing static files/i.test(txt)) {
    return {
      status: "err",
      title: "部署目录或命令不对（误触发了静态网站检测）",
      reason: "你在错误的目录下执行了部署命令（没有读到 relay-worker/wrangler.toml），导致 Wrangler 误以为你要部署一个静态网页。",
      solution: "请先 cd 进入仓库里的 relay-worker 文件夹，再执行 npx wrangler deploy（不要用 pages deploy）。",
      fixCommand: "cd relay-worker && npx wrangler deploy",
    };
  }
  if (/new_sqlite_classes|must use.*sqlite|Durable Objects.*free plan|10097/i.test(txt)) {
    return {
      status: "err",
      title: "Cloudflare 免费版需使用 SQLite Durable Object 迁移",
      reason: "免费账号部署 Durable Objects 必须使用 new_sqlite_classes（本仓库最新版本已内置此配置）。",
      solution: "请确保拉取了最新的 relay-worker/wrangler.toml，并在 relay-worker 目录重新执行部署。",
      fixCommand: "cd relay-worker && npx wrangler deploy",
    };
  }
  if (/workers\.dev subdomain|register a workers\.dev|10063/i.test(txt)) {
    return {
      status: "warn",
      title: "Cloudflare 账号尚未开通 workers.dev 子域名",
      reason: "新注册的 Cloudflare 账号首次部署 Worker 前，需要先在网页后台免费领取一个 workers.dev 子域名。",
      solution: "打开 dash.cloudflare.com → 左侧「Workers & Pages」→ 按提示设置一次免费子域名，然后重新运行部署命令即可。",
      fixCommand: "cd relay-worker && npx wrangler deploy",
    };
  }
  if (/Authentication error|not logged in|CLOUDFLARE_API_TOKEN|10000|Unable to authenticate/i.test(txt)) {
    return {
      status: "err",
      title: "尚未登录 Cloudflare 账号或登录已过期",
      reason: "终端里的 Wrangler 没有拿到 Cloudflare 授权令牌。",
      solution: "先运行登录命令在浏览器点「Allow」授权，再执行部署。",
      fixCommand: "cd relay-worker && npx wrangler login && npx wrangler deploy",
    };
  }
  if (/Missing entry-point|No wrangler\.(toml|json)|Could not resolve.*index\.js/i.test(txt)) {
    return {
      status: "err",
      title: "当前目录缺少中继配置文件（wrangler.toml）",
      reason: "终端没有处于 relay-worker 目录内。",
      solution: "请先进入 MuseMux 仓库的 relay-worker 目录再执行部署。",
      fixCommand: "cd relay-worker && npx wrangler deploy",
    };
  }
  if (/ENOTFOUND|ETIMEDOUT|ECONNRESET|ECONNREFUSED|fetch failed|certificate/i.test(txt)) {
    return {
      status: "err",
      title: "终端网络无法连接 Cloudflare 接口",
      reason: "当前终端未走代理，或本地网络屏蔽了 api.cloudflare.com。",
      solution: "请在终端开启代理环境变量（HTTPS_PROXY）或开启系统增强模式后重试部署。",
    };
  }
  if (/Uploaded|Published|Deployed/i.test(txt) && extractedUrl) {
    return {
      status: "ok",
      title: "日志显示已部署成功！正在自动为你实测连通性…",
      reason: `已从日志中识别到中继地址：${extractedUrl}`,
      solution: "已自动填入上方输入框并开始实测 /health 与加密通道握手，请看上方检测结果。",
      extractedUrl,
    };
  }
  if (extractedUrl) {
    return {
      status: "ok",
      title: "已识别到中继地址，正在自动实测是否可用…",
      reason: `识别到地址：${extractedUrl}`,
      solution: "已自动填入上方输入框并开始 3 项连通性自检，几秒后就能看到到底好没好。",
      extractedUrl,
    };
  }
  if (/ERROR|✘|failed|Exception|TypeError/i.test(txt)) {
    return {
      status: "err",
      title: "检测到终端报错",
      reason: "这条日志包含错误输出，尚未完成 Worker 部署。",
      solution: "请确认：1) Node.js >= 18；2) 终端当前目录是 relay-worker；3) 已运行 npx wrangler login 登录 Cloudflare。",
      fixCommand: "cd relay-worker && npx wrangler login && npx wrangler deploy",
    };
  }
  return {
    status: "warn",
    title: "未识别到具体错误或中继域名",
    reason: "你可以粘贴完整的终端输出（含报错行或 workers.dev 网址），或直接在上方输入中继地址点「测试中继」。",
    solution: "标准一键部署命令如下：",
    fixCommand: "cd relay-worker && npx wrangler login && npx wrangler deploy",
  };
}

function makeQrSvg(text: string): string {
  try {
    const qr = qrcode(0, "M");
    qr.addData(text);
    qr.make();
    return qr.createSvgTag({ scalable: true, margin: 2 });
  } catch {
    return `<div class="hint-text">二维码生成失败</div>`;
  }
}

let modal: ModalState = null;
let modalNeedsAnim = false;
const DISMISSED_UPDATE_KEY = "muse_dismissed_update_ver_v1";
let autoPromptedUpdateVer: string | null = null;

function getDismissedUpdateVersion(): string {
  try {
    return localStorage.getItem(DISMISSED_UPDATE_KEY) || "";
  } catch {
    return "";
  }
}

function rememberDismissedUpdateVersion(ver?: string | null): void {
  if (!ver) return;
  try {
    localStorage.setItem(DISMISSED_UPDATE_KEY, ver);
  } catch {
    // ignore
  }
}

function maybeAutoPromptUpdate(snap: ManagerSnapshot | null): void {
  const upd = snap?.updateState;
  if (!upd?.hasUpdate || !upd.latestVersion || upd.status !== "available") return;
  if (modal !== null) return;
  const ver = upd.latestVersion;
  if (autoPromptedUpdateVer === ver || getDismissedUpdateVersion() === ver) return;
  autoPromptedUpdateVer = ver;
  void openModal({ kind: "update" });
}

function maskProxyUrl(raw: string): string {
  try {
    const u = new URL(raw);
    return `${u.protocol}//${u.hostname}${u.port ? ":" + u.port : ""}`;
  } catch {
    return "独立代理";
  }
}

function esc(s: unknown): string {
  return String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function showToast(text: string, isError = false): void {
  const displayText = resolveLang(languagePref) === "en-US" ? translateZhToEn(text) : text;
  localToast = { text: displayText, isError };
  if (toastTimer) window.clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => {
    localToast = null;
    render();
  }, 4500);
  render();
}

function applyTheme(): void {
  if (snapshot?.platform) {
    document.documentElement.dataset.platform = snapshot.platform;
  }
  const mode = snapshot?.settings.theme ?? "system";
  const prefersDark = window.matchMedia?.("(prefers-color-scheme: dark)").matches;
  const resolved = mode === "system" ? (prefersDark ? "dark" : "light") : mode;
  document.documentElement.dataset.theme = resolved;
}

async function openModal(next: ModalState): Promise<void> {
  modalNeedsAnim = Boolean(next) && (!modal || modal.kind !== next?.kind);
  modal = next;
  await api.setModalOpen(Boolean(next));
  render();
}

async function toggleSidebar(): Promise<void> {
  sidebarCollapsed = !sidebarCollapsed;
  await api.setSidebarCollapsed(sidebarCollapsed);
  render();
}

async function runAction<T>(fn: () => Promise<T>, successMsg?: string): Promise<T | null> {
  try {
    const res = await fn();
    if (successMsg) showToast(successMsg, false);
    return res;
  } catch (err) {
    const msg = err instanceof Error ? err.message : String(err);
    showToast(msg.replace(/^Error invoking remote method '[^']+':\s*(Error:\s*)?/, ""), true);
    return null;
  }
}

function memberId(k: MemberKey): string {
  return `${k.kind}:${k.id}`;
}

function resolveMemberName(k: MemberKey): string {
  if (!snapshot) return k.id;
  if (k.kind === "muse") {
    return snapshot.accounts.find((a) => a.id === k.id)?.alias || "已删除 Muse 账号";
  }
  return snapshot.externalAgents.find((e) => e.id === k.id)?.name || "外部 Agent";
}

function getActiveDirectChat() {
  if (!snapshot || !snapshot.activeDirectChatId) return null;
  return (snapshot.directChats || []).find((c) => c.id === snapshot!.activeDirectChatId) || null;
}

function getActiveGroup(): GroupChatRecord | null {
  if (!snapshot || !snapshot.activeGroupId) return null;
  return snapshot.groupChats.find((g) => g.id === snapshot!.activeGroupId) || null;
}

function getActiveAccount(): MuseAccountRecord | null {
  if (!snapshot || !snapshot.activeAccountId) return null;
  return snapshot.accounts.find((a) => a.id === snapshot!.activeAccountId) || null;
}

function formatBytes(bytes?: number | null): string {
  if (!bytes || bytes <= 0) return "";
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function formatDownloadSize(bytes?: number | null): string {
  const n = Number(bytes || 0);
  if (!Number.isFinite(n) || n <= 0) return "0 KB";
  if (n >= 1024 * 1024 * 1024) return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  if (n >= 1024 * 1024) return `${(n / (1024 * 1024)).toFixed(1)} MB`;
  return `${Math.max(1, Math.round(n / 1024))} KB`;
}

function summarizeDownloads(items: DownloadItemRecord[] | undefined) {
  const list = items || [];
  const active = list.filter((d) => d.status === "downloading");
  const done = list.filter((d) => d.status === "done");
  const received = active.reduce((acc, d) => acc + Math.max(0, d.receivedBytes || 0), 0);
  const total = active.reduce((acc, d) => acc + Math.max(0, d.totalBytes || 0), 0);
  const hasKnownTotal = active.length > 0 && active.every((d) => (d.totalBytes || 0) > 0) && total > 0;
  const pct = hasKnownTotal ? Math.max(2, Math.min(100, (received / total) * 100)) : 0;
  const metaText = hasKnownTotal
    ? `${formatDownloadSize(received)} / ${formatDownloadSize(total)}`
    : received > 0
      ? `${formatDownloadSize(received)}`
      : "准备中…";
  return { list, active, done, received, total, hasKnownTotal, pct, metaText };
}

function renderSidebarDownloadPill(): string {
  const summary = summarizeDownloads(snapshot?.downloads);
  if (summary.active.length > 0) {
    const label = `${summary.active.length} 个文件`;
    return `
      <button class="dl-pill" id="btn-open-downloads-modal" title="查看下载进度与文件">
        <span class="dl-pill-count">${esc(label)}</span>
        <span class="dl-pill-meta" data-dl-pill-meta="1">${esc(summary.metaText)}</span>
        <span class="dl-pill-chev" aria-hidden="true">
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 18 15 12 9 6"/></svg>
        </span>
        <span class="dl-pill-track">
          <span class="dl-pill-fill ${summary.hasKnownTotal ? "" : "indeterminate"}" data-dl-pill-bar="1" style="width:${summary.hasKnownTotal ? summary.pct.toFixed(1) : "38"}%"></span>
        </span>
      </button>
    `;
  }
  if (summary.done.length > 0) {
    const latest = summary.done[0];
    return `
      <button class="dl-pill done" id="btn-open-downloads-modal" title="查看最近下载的文件">
        <span class="dl-pill-dot"></span>
        <span class="dl-pill-count">已保存 ${summary.done.length} 个</span>
        <span class="dl-pill-meta">${esc(latest.filename)}</span>
        <span class="dl-pill-chev" aria-hidden="true">
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 18 15 12 9 6"/></svg>
        </span>
        <span class="dl-pill-track">
          <span class="dl-pill-fill done" style="width:100%"></span>
        </span>
      </button>
    `;
  }
  return "";
}

function sectionHasSidebar(sec: AppSection): boolean {
  return sec === "accounts" || sec === "groups" || sec === "skills_plugins";
}

// ------------------------------------------------------------------ Unified Top Bar

let usageRange: UsageRange = "24h";
let usageDetailTab: "breakdown" | "time" = "breakdown";

function renderTopBar(): string {
  if (!snapshot) return "";
  if (miniMode) {
    const chips = snapshot.accounts
      .map((acc) => {
        const active = acc.id === snapshot?.activeAccountId;
        const avHtml = acc.avatarUrl
          ? `<img src="${esc(acc.avatarUrl)}" alt="" />`
          : esc((acc.alias || "M").slice(0, 1).toUpperCase());
        return `
          <button class="mini-acc-chip ${active ? "active" : ""}" data-mini-select-acc="${esc(acc.id)}" data-no-drag="1" title="${esc(acc.alias)}">
            <span class="mini-acc-av" style="${acc.avatarUrl ? "" : `background:${avatarGradientFor(acc.id)}`}">${avHtml}</span>
            <span>${esc(acc.alias.slice(0, 10))}</span>
          </button>
        `;
      })
      .join("");
    return `
      <header class="topbar mini-topbar" data-window-drag="1">
        <div class="topbar-left" style="gap:6px;flex:1;min-width:0">
          <div class="mini-acc-rail" data-no-drag="1">${chips}</div>
        </div>
        <div class="topbar-right" style="gap:4px">
          <button class="top-icon-btn" id="btn-toggle-mini-mode" data-no-drag="1" title="${t("miniExpand", languagePref)} (${modKeyLabel()}M)">${ICO.layout}</button>
        </div>
      </header>
    `;
  }
  const sec = snapshot.activeSection;
  const isDark = document.documentElement.dataset.theme === "dark";
  const hasSidebar = sectionHasSidebar(sec);
  const upd = snapshot.updateState;

  let updateBtnHtml = "";
  if (upd?.status === "downloading") {
    const pct = Math.round((upd.progress || 0) * 100);
    updateBtnHtml = `<button class="update-pill" id="btn-open-update-modal" data-no-drag="1">${ICO.download} ${t("updating", languagePref)} ${pct}%</button>`;
  } else if (upd?.hasUpdate && upd.latestVersion) {
    updateBtnHtml = `<button class="update-pill pulse" id="btn-open-update-modal" data-no-drag="1" title="${bi("发现新版本，点击查看并下载（手动替换）", "New version available")}">${ICO.sparkles} ${t("updatePrefix", languagePref)} v${esc(upd.latestVersion)}</button>`;
  }

  let primaryCta = `<button class="btn sm primary" id="btn-top-primary-cta" data-no-drag="1">${ICO.plus} ${t("addAccount", languagePref)}</button>`;
  if (sec === "groups") {
    primaryCta = `<button class="btn sm primary" id="btn-top-primary-cta" data-no-drag="1">${ICO.plus} ${t("newGroup", languagePref)}</button>`;
  } else if (sec === "skills_plugins") {
    primaryCta =
      skillsTab === "skills"
        ? `<button class="btn sm primary" id="btn-top-primary-cta" data-no-drag="1">${ICO.plus} ${t("newSkill", languagePref)}</button>`
        : skillsTab === "plugins"
          ? `<button class="btn sm primary" id="btn-top-primary-cta" data-no-drag="1">${ICO.plus} ${t("installPlugin", languagePref)}</button>`
          : `<button class="btn sm primary" id="btn-top-primary-cta" data-no-drag="1">${ICO.refresh} ${bi("盘点当前账号", "Audit Active Account")}</button>`;
  } else if (sec === "muse_code") {
    primaryCta = `<button class="btn sm primary" id="btn-top-primary-cta" data-no-drag="1">${ICO.plus} ${bi("新增供应商", "Add Provider")}</button>`;
  } else if (sec === "sync" || sec === "settings" || sec === "usage" || sec === "memory_backup") {
    primaryCta = `<button class="btn sm" id="btn-back-workspace" data-no-drag="1">${t("backWorkspace", languagePref)}</button>`;
  }

  const pendingAuthIds = new Set(
    (snapshot.accountBotStates || []).filter((b) => b.status === "needs_auth").map((b) => b.accountId)
  );
  const pendingAuthCount = snapshot.accounts.filter((a) => pendingAuthIds.has(a.id)).length;

  return `
    <header class="topbar" data-window-drag="1">
      <div class="topbar-left">
        ${
          hasSidebar
            ? `<button class="top-icon-btn ${sidebarCollapsed ? "" : "active"} ${sidebarCollapsed && pendingAuthCount > 0 ? "has-alert-dot" : ""}" id="btn-toggle-sidebar" data-no-drag="1" title="${pendingAuthCount > 0 ? `有 ${pendingAuthCount} 个账号等待确认，展开侧栏查看` : `展开 / 收起侧栏 (${modKeyLabel()}\\)`}">${ICO.sidebar}</button>`
            : ""
        }
        <div class="brand-pill">
          <div class="brand-mark">${BRAND_LOGO_SVG}</div>
          <span class="brand-name">MuseMux</span>
        </div>
      </div>

      <nav class="topbar-nav" data-no-drag="1">
        <button class="nav-pill ${sec === "accounts" ? "active" : ""}" data-nav="accounts">
          ${ICO.layers}
          <span>${t("navAccounts", languagePref)}</span>
          ${
            pendingAuthCount > 0
              ? `<span class="nav-alert-pill" title="${bi(`${pendingAuthCount} 个账号等待确认/批准`, `${pendingAuthCount} account(s) awaiting approval`)}">${t("pendingApprovalCount", languagePref)} ${pendingAuthCount}</span>`
              : snapshot.accounts.length > 0
                ? `<span class="nav-count">${snapshot.accounts.length}</span>`
                : ""
          }
        </button>
        <button class="nav-pill ${sec === "groups" ? "active" : ""}" data-nav="groups">
          ${ICO.groups}
          <span>${t("navGroups", languagePref)}</span>
          ${snapshot.groupChats.length > 0 ? `<span class="nav-count">${snapshot.groupChats.length}</span>` : ""}
        </button>
        <button class="nav-pill ${sec === "skills_plugins" ? "active" : ""}" data-nav="skills_plugins">
          ${ICO.puzzle}
          <span>${t("navSkills", languagePref)}</span>
        </button>
        <button class="nav-pill ${sec === "muse_code" ? "active" : ""}" data-nav="muse_code">
          ${ICO.terminal}
          <span>Muse Code</span>
          ${(snapshot.museCodeProviders?.length ?? 0) > 0 ? `<span class="nav-count">${snapshot.museCodeProviders!.length}</span>` : ""}
        </button>
        <button class="nav-pill ${sec === "memory_backup" ? "active" : ""}" data-nav="memory_backup">
          ${ICO.book}
          <span>${bi("记忆备份", "Memory")}</span>
          ${(snapshot.memoryBackupState?.pendingApprovals?.length ?? 0) > 0 ? `<span class="nav-alert-pill">${snapshot.memoryBackupState!.pendingApprovals.length}</span>` : (snapshot.memoryBackups?.length ?? 0) > 0 ? `<span class="nav-count">${snapshot.memoryBackups!.length}</span>` : ""}
        </button>
      </nav>

      <div class="topbar-right">
        ${updateBtnHtml}
        ${snapshot.accounts.length > 1 ? `<button class="top-icon-btn ${isSplitViewActive() ? "active" : ""}" id="btn-toggle-split-view" data-no-drag="1" title="${bi(`双号分屏对照 (${modKeyLabel()}⇧\\)`, `Split View (${modKeyLabel()}Shift+\\)`)}">${ICO.columns}</button>` : ""}
        <button class="top-icon-btn ${sec === "usage" ? "active" : ""}" data-nav="usage" data-no-drag="1" title="${bi("用量统计看板", "Usage & Token Analytics")}">${ICO.chart}</button>
        <button class="top-icon-btn" id="btn-open-tasks-modal" data-no-drag="1" title="${t("tasksTitle", languagePref)}">${ICO.calendar}</button>
        <button class="top-icon-btn" id="btn-toggle-mini-mode" data-no-drag="1" title="${t("miniModeTitle", languagePref)}">${ICO.miniWin}</button>
        ${privacyPin ? `<button class="top-icon-btn" id="btn-lock-now" data-no-drag="1" title="${t("settingsPinLockNow", languagePref)}">${ICO.lock}</button>` : ""}
        <button class="top-icon-btn ${snapshot.relayState?.running ? "has-online-dot" : ""}" id="btn-open-relay-modal" data-no-drag="1" title="${snapshot.relayState?.running ? bi("手机互联运行中 · 点击查看扫码配对", "Mobile Relay running") : bi("手机互联（Muse Relay）· 手机扫码连接多个 Muse 账号", "Mobile Relay Pairing")}">${ICO.phone}</button>
        <button class="top-icon-btn ${sec === "sync" ? "active" : ""}" data-nav="sync" data-no-drag="1" title="加密备份与 WebDAV 同步">${ICO.sync}</button>
        <button class="top-icon-btn ${sec === "settings" ? "active" : ""}" data-nav="settings" data-no-drag="1" title="偏好设置与检查更新">${ICO.settings}</button>
        <button class="top-icon-btn top-lang-btn" id="btn-toggle-lang" data-no-drag="1" data-no-i18n="1" title="${resolveLang(languagePref) === "zh-CN" ? "Switch to English" : "切换为简体中文"}">${resolveLang(languagePref) === "zh-CN" ? "EN" : "中"}</button>
        <button class="top-icon-btn" id="btn-toggle-theme" data-no-drag="1" title="切换深浅色主题">${isDark ? ICO.sun : ICO.moon}</button>
        <div class="top-divider"></div>
        ${primaryCta}
      </div>
    </header>
  `;
}

// ------------------------------------------------------------------ Sidebar

let draggedAccountId: string | null = null;

function renderAccountCard(acc: MuseAccountRecord, idx: number): string {
  if (!snapshot) return "";
  const isActive = snapshot.activeAccountId === acc.id;
  const isWarm = snapshot.warmAccountIds.includes(acc.id);
  const isSyncing = (snapshot.syncingAccountIds || []).includes(acc.id);
  const pageErr = snapshot.accountErrors.find((e) => e.accountId === acc.id);
  const botState = (snapshot.accountBotStates || []).find((b) => b.accountId === acc.id)?.status || "idle";
  const statusCls = pageErr
    ? "err"
    : acc.authState === "logged_out"
      ? "err"
      : botState === "needs_auth"
        ? "warn pulse"
        : botState === "working"
          ? "working pulse"
          : acc.authState === "authenticated"
            ? "ok"
            : "warn";
  const expiry = formatRemainingExpiry(acc.cookieExpiresAtMs, acc.cookieSessionOnly);
  const initial = (acc.alias || "M").slice(0, 1).toUpperCase();
  const grad = avatarGradientFor(acc.id || acc.alias);

  let quotaHtml = "";
  if (acc.quotaDetail) {
    const d = acc.quotaDetail;
    const pct = d.planUsedPercent ?? 0;
    const fillCls = pct >= 95 ? "danger" : pct >= 80 ? "warn" : "";
    const extraPct = typeof d.extraUsedPercent === "number" ? d.extraUsedPercent : null;
    const extraFillCls = extraPct !== null ? (extraPct >= 95 ? "danger" : extraPct >= 80 ? "warn" : "") : "";
    quotaHtml = `
      <div class="quota-box">
        <div class="quota-row">
          <span class="quota-label">${esc(d.planLabel)}</span>
          <strong class="quota-val">${esc(d.planValue)}</strong>
        </div>
        ${
          typeof d.planUsedPercent === "number"
            ? `<div class="quota-bar"><div class="quota-fill ${fillCls}" style="width:${pct}%"></div></div>`
            : ""
        }
        ${d.planSubtext ? `<div class="quota-row"><span style="color:var(--text-muted)">${esc(d.planSubtext)}</span></div>` : ""}
        ${
          d.extraLabel
            ? `<div class="quota-row quota-row-extra">
                <span class="quota-label">${esc(d.extraLabel)}</span>
                <strong class="quota-val">${esc(d.extraValue || "")}</strong>
              </div>
              ${extraPct !== null ? `<div class="quota-bar"><div class="quota-fill ${extraFillCls}" style="width:${extraPct}%"></div></div>` : ""}`
            : ""
        }
      </div>
    `;
  } else if (acc.quotaText && acc.quotaText !== "正在同步额度…") {
    quotaHtml = `<div class="quota-box"><div class="quota-row"><span>额度</span><strong>${esc(acc.quotaText)}</strong></div></div>`;
  } else if (isSyncing && acc.authState !== "logged_out") {
    quotaHtml = `<div class="quota-box"><div class="quota-row"><span style="color:var(--text-muted)">正在同步额度与状态…</span></div><div class="quota-bar"><div class="quota-fill syncing" style="width:45%"></div></div></div>`;
  }

  // Only the currently active account is expanded; prewarmed background accounts stay cleanly collapsed
  const isExpanded = isActive;
  const subText =
    acc.email ||
    acc.note ||
    (acc.authState === "authenticated"
      ? isSyncing
        ? "已登录 · 正在同步邮箱与额度…"
        : "已登录（点邮箱图标识别）"
      : "待登录");

  if (!isExpanded) {
    let compactBarPct: number | null = null;
    let compactBarCls = "";
    let compactQuotaLabel = "";
    if (acc.authState === "logged_out") {
      compactQuotaLabel = "未登录";
    } else if (pageErr) {
      compactQuotaLabel = "状态异常";
    } else if (acc.quotaDetail) {
      const d = acc.quotaDetail;
      const pPct = typeof d.planUsedPercent === "number" ? d.planUsedPercent : null;
      const ePct = typeof d.extraUsedPercent === "number" ? d.extraUsedPercent : null;
      const safePlanLabel = d.planLabel || bi("基础额度", "Plan");
      if (pPct !== null && pPct >= 100 && ePct !== null) {
        compactBarPct = ePct;
        compactBarCls = ePct >= 95 ? "danger" : ePct >= 80 ? "warn" : "";
        compactQuotaLabel = `基础已满 · 额外 ${ePct}%`;
      } else if (pPct !== null) {
        compactBarPct = pPct;
        compactBarCls = pPct >= 95 ? "danger" : pPct >= 80 ? "warn" : "";
        compactQuotaLabel = `${safePlanLabel} ${pPct}%`;
      } else {
        compactQuotaLabel = d.planValue || safePlanLabel;
      }
    } else if (isSyncing) {
      compactQuotaLabel = "同步额度中…";
    } else if (acc.quotaText && acc.quotaText !== "正在同步额度…") {
      compactQuotaLabel = acc.quotaText;
    } else {
      compactQuotaLabel = acc.email || "点击切换";
    }

    const compactExpiry =
      acc.authState !== "logged_out"
        ? expiry.text.replace(/^剩余\s*/, "")
        : "未登录";

    const needsAuth = botState === "needs_auth";
    const compactTitle = `${acc.email || acc.alias}${needsAuth ? " · 等待确认 / 批准，点击前往" : isWarm ? " · 已后台预热，点击秒切" : ""}`;
    const warmPill =
      needsAuth
        ? `<span class="compact-warm-pill warn pulse-badge">待确认</span>`
        : botState === "working"
          ? `<span class="compact-warm-pill working">工作中</span>`
          : isWarm
            ? `<span class="compact-warm-pill" title="已后台预热，点击即可秒切">秒切</span>`
            : "";
    const pinBadge = acc.pinned ? `<span class="acc-pin-badge" title="已置顶">${ICO.pin}</span>` : "";
    const tagPills =
      acc.tags && acc.tags.length > 0
        ? `<div class="acc-tag-row compact">${acc.tags.slice(0, 3).map((t) => `<span class="acc-tag-pill">${esc(t)}</span>`).join("")}</div>`
        : "";

    return `
      <div class="acc-card compact ${isWarm ? "warm-ready" : ""} ${acc.pinned ? "pinned" : ""} ${needsAuth ? "needs-auth" : ""}" data-select-account="${esc(acc.id)}" draggable="true" title="${esc(compactTitle)}">
        <div class="acc-head">
          <div class="acc-avatar-wrap">
            <div class="acc-avatar compact ${acc.avatarUrl ? "has-photo" : ""}" style="${acc.avatarUrl ? "" : `background:${grad}`}">
              ${acc.avatarUrl ? `<img src="${esc(acc.avatarUrl)}" alt="" draggable="false" />` : esc(initial)}
            </div>
            <span class="acc-status-ring ${statusCls}"></span>
          </div>
          <div class="acc-main">
            <div class="acc-name-row">
              ${pinBadge}
              <span class="acc-name">${esc(acc.alias)}</span>
              ${warmPill}
              <span class="compact-expiry ${expiry.tone}">${esc(compactExpiry)}</span>
              ${idx < 9 ? `<span class="kbd">${modKeyLabel()}${idx + 1}</span>` : ""}
            </div>
            ${
              needsAuth
                ? `<div class="compact-auth-hint">等待确认 / 批准 · 点击前往处理</div>`
                : `<div class="compact-quota-row">
                    ${
                      isSyncing && compactBarPct === null
                        ? `<div class="quota-bar compact"><div class="quota-fill syncing" style="width:45%"></div></div>`
                        : compactBarPct !== null
                          ? `<div class="quota-bar compact"><div class="quota-fill ${compactBarCls}" style="width:${compactBarPct}%"></div></div>`
                          : ""
                    }
                    <span class="compact-quota-text ${pageErr || acc.authState === "logged_out" ? "danger" : ""}">${esc(compactQuotaLabel)}</span>
                  </div>`
            }
            ${tagPills}
          </div>
        </div>
      </div>
    `;
  }

  return `
    <div class="acc-card ${isActive ? "active" : ""} ${acc.pinned ? "pinned" : ""} ${botState === "needs_auth" ? "needs-auth" : ""}" data-select-account="${esc(acc.id)}" draggable="true">
      <div class="acc-head">
        <div class="acc-avatar-wrap">
          <div class="acc-avatar ${acc.avatarUrl ? "has-photo" : ""}" style="${acc.avatarUrl ? "" : `background:${grad}`}">
            ${acc.avatarUrl ? `<img src="${esc(acc.avatarUrl)}" alt="" draggable="false" />` : esc(initial)}
          </div>
          <span class="acc-status-ring ${statusCls}" title="${esc(pageErr?.message || (botState === "working" ? "Muse Bot 工作中" : botState === "needs_auth" ? "等待授权确认" : acc.authState))}"></span>
        </div>
        <div class="acc-main">
          <div class="acc-name-row">
            ${acc.pinned ? `<span class="acc-pin-badge" title="已置顶">${ICO.pin}</span>` : ""}
            <span class="acc-name">${esc(acc.alias)}</span>
            ${idx < 9 ? `<span class="kbd">${modKeyLabel()}${idx + 1}</span>` : ""}
          </div>
          <div class="acc-sub">${esc(subText)}</div>
        </div>
      </div>

      ${pageErr ? `<div class="msg-err">${esc(pageErr.message)}</div>` : ""}
      ${quotaHtml}

      <div class="acc-meta-row">
        ${acc.authState !== "logged_out" ? `<span class="badge ${expiry.tone}">${esc(expiry.text)}</span>` : `<span class="badge danger">未登录</span>`}
        ${acc.proxyUrl ? `<span class="badge muted" title="${esc(maskProxyUrl(acc.proxyUrl))}">独立代理</span>` : ""}
        ${botState === "working" ? `<span class="badge">工作中</span>` : botState === "needs_auth" ? `<span class="badge warn">待授权</span>` : isWarm ? `<span class="badge ok">在线</span>` : ""}
        ${isSyncing ? `<span class="badge muted">同步中</span>` : ""}
        ${(acc.tags || []).map((t) => `<span class="acc-tag-pill">${esc(t)}</span>`).join("")}
      </div>

      <div class="acc-ops" data-stop-prop="1">
        <button class="btn xs ghost" data-edit-account="${esc(acc.id)}" title="账号设置 / 标签 / 代理 / Cookie">${ICO.sliders} 配置</button>
        <div class="spacer"></div>
        <button class="icon-op ${acc.pinned ? "active" : ""}" data-pin-account="${esc(acc.id)}" title="${acc.pinned ? "取消置顶" : "置顶账号"}">${ICO.pin}</button>
        <button class="icon-op" data-copy-cookie="${esc(acc.id)}" title="复制 Cookie (Netscape)">${ICO.cookie}</button>
        <button class="icon-op" data-meta-center="${esc(acc.id)}" title="打开 Meta 账户中心识别邮箱">${ICO.mail}</button>
        <button class="icon-op" data-clear-account="${esc(acc.id)}" title="清理容器并重新登录">${ICO.logout}</button>
        <button class="icon-op danger" data-delete-account="${esc(acc.id)}" title="删除账号">${ICO.trash}</button>
      </div>
    </div>
  `;
}

const GITHUB_REPO_URL = "https://github.com/zgyi9023/musemux";
const GITHUB_ISSUE_URL = "https://github.com/zgyi9023/musemux/issues/new";
const WEBSITE_URL_ZH = "https://github.com/zgyi9023/musemux#readme";
const WEBSITE_URL_EN = "https://github.com/zgyi9023/musemux#readme";
const COMMUNITY_URL_ZH = "https://github.com/zgyi9023/musemux/discussions";
const COMMUNITY_URL_EN = "https://github.com/zgyi9023/musemux/discussions";

function renderSidebarCommunityBanner(): string {
  const isEn = resolveLang(languagePref) === "en-US";
  const siteUrl = isEn ? WEBSITE_URL_EN : WEBSITE_URL_ZH;
  const communityUrl = isEn ? COMMUNITY_URL_EN : COMMUNITY_URL_ZH;
  return `
    <div class="gh-dock">
      <button class="gh-dock-btn issue" data-open-url="${siteUrl}" title="${bi("访问 MuseMux 官网与生态推荐", "Visit Official Website")}">
        <span class="gh-dock-ico">${ICO.globe}</span>
        <span>${bi("官网", "Site")}</span>
      </button>
      <span class="gh-dock-sep"></span>
      <button class="gh-dock-btn issue" data-open-url="${communityUrl}" title="${bi("加入官方交流群（微信 / Telegram）", "Join Official Community Group")}">
        <span class="gh-dock-ico">${ICO.accounts}</span>
        <span>${bi("交流群", "Group")}</span>
      </button>
      <span class="gh-dock-sep"></span>
      <button class="gh-dock-btn star" data-open-url="${GITHUB_REPO_URL}" title="${bi("喜欢请在 GitHub 点个 Star", "Star on GitHub")}">
        <span class="gh-dock-ico">${ICO.github}</span>
        <span>Star</span>
      </button>
    </div>
  `;
}

function isWinPlatform(): boolean {
  return snapshot?.platform === "win32";
}

function modKeyLabel(): string {
  return isWinPlatform() ? "Ctrl+" : "⌘";
}

function revealInFolderLabel(): string {
  return isWinPlatform() ? "在资源管理器中显示" : "在访达中显示";
}

function renderSidebar(): string {
  if (!snapshot || !sectionHasSidebar(snapshot.activeSection)) return "";

  const hideSidebarNotice = sidebarCollapsed || miniMode;
  const showSnapshotNotice = snapshot.notice && snapshot.notice !== dismissedSnapshotNotice;
  const noticeHtml = hideSidebarNotice
    ? ""
    : localToast
      ? `<div class="notice-bar ${localToast.isError ? "error" : ""}">
          <span class="notice-bar-text">${esc(localToast.text)}</span>
          <button class="notice-bar-close" id="btn-dismiss-notice" title="关闭提示">${ICO.close}</button>
        </div>`
      : showSnapshotNotice
        ? `<div class="notice-bar">
            <span class="notice-bar-text">${esc(snapshot.notice!)}</span>
            <button class="notice-bar-close" id="btn-dismiss-notice" title="关闭提示">${ICO.close}</button>
          </div>`
        : "";

  const collapsedCls = sidebarCollapsed ? "collapsed" : "";

  if (snapshot.activeSection === "accounts") {
    const q = accountSearch.trim().toLowerCase();
    const allTags = Array.from(
      new Set(snapshot.accounts.flatMap((a) => a.tags || []).map((t) => t.trim()).filter(Boolean))
    );
    if (selectedAccountTag && !allTags.includes(selectedAccountTag)) {
      selectedAccountTag = "";
    }
    const filtered = snapshot.accounts
      .map((acc, idx) => ({ acc, idx }))
      .filter(({ acc }) => {
        if (selectedAccountTag && !(acc.tags || []).includes(selectedAccountTag)) return false;
        if (!q) return true;
        return (
          acc.alias.toLowerCase().includes(q) ||
          (acc.email || "").toLowerCase().includes(q) ||
          (acc.note || "").toLowerCase().includes(q) ||
          (acc.tags || []).some((t) => t.toLowerCase().includes(q))
        );
      })
      .sort((a, b) => Number(Boolean(b.acc.pinned)) - Number(Boolean(a.acc.pinned)) || a.idx - b.idx);

    const tagBarHtml =
      allTags.length > 0
        ? `<div class="tag-filter-row">
            <button class="tag-chip ${selectedAccountTag === "" ? "active" : ""}" data-filter-tag="">全部</button>
            ${allTags.map((t) => `<button class="tag-chip ${selectedAccountTag === t ? "active" : ""}" data-filter-tag="${esc(t)}">${esc(t)}</button>`).join("")}
          </div>`
        : "";

    const cards =
      snapshot.accounts.length === 0
        ? `<div class="hint-text" style="padding:18px 8px;text-align:center">暂无账号。<br/>添加后可隔离登录、群聊派活并查看额度。</div>`
        : filtered.length === 0
          ? `<div class="hint-text" style="padding:16px 8px;text-align:center">未找到匹配的账号。</div>`
          : filtered.map(({ acc, idx }) => renderAccountCard(acc, idx)).join("");

    const bgPendingAuth = snapshot.accounts.filter(
      (a) =>
        a.id !== snapshot!.activeAccountId &&
        (snapshot!.accountBotStates || []).some((b) => b.accountId === a.id && b.status === "needs_auth")
    );
    const pendingAuthBanner =
      bgPendingAuth.length > 0
        ? `<button class="auth-alert-banner" data-select-account="${esc(bgPendingAuth[0].id)}" title="点击立即切换到该账号处理确认">
            <span class="auth-alert-dot"></span>
            <span class="auth-alert-text">${
              bgPendingAuth.length === 1
                ? `「${esc(bgPendingAuth[0].alias)}」等待确认 / 批准`
                : `${bgPendingAuth.length} 个账号等待确认：${bgPendingAuth.slice(0, 2).map((a) => esc(a.alias)).join("、")}`
            }</span>
            <span class="auth-alert-go">前往 →</span>
          </button>`
        : "";

    return `
      <aside class="sidebar ${collapsedCls}">
        <div class="sidebar-top">
          <div class="search-box">
            <span class="search-box-ico">${ICO.search}</span>
            <input class="search-input" id="account-search-input" placeholder="筛选账号 / 邮箱 / 标签…" value="${esc(accountSearch)}" />
          </div>
          <button class="icon-op" id="btn-refresh-all" title="刷新所有账号额度">${ICO.refresh}</button>
        </div>
        ${tagBarHtml}
        ${pendingAuthBanner}
        ${noticeHtml}
        <div class="sidebar-body">${cards}</div>
        ${renderSidebarDownloadPill()}
        ${renderSidebarCommunityBanner()}
        <div class="sidebar-foot">
          <span>${snapshot.accounts.length} 账号 · ${snapshot.warmAccountIds.length} 已预热</span>
          <span class="kbd">${modKeyLabel()}1-9 切号</span>
        </div>
      </aside>
    `;
  }

  if (snapshot.activeSection === "groups") {
    const groupCards =
      snapshot.groupChats.length === 0
        ? `<div class="hint-text" style="padding:18px 8px;text-align:center">暂无群聊。<br/>新建后可向多个账号派活，原生协议带名会话不串话。</div>`
        : snapshot.groupChats
            .map((g) => {
              const active = snapshot!.activeGroupId === g.id;
              const modeLabel =
                g.workflowMode === "commander"
                  ? bi("指挥官", "Commander")
                  : g.workflowMode === "review"
                    ? bi("评审流", "Review")
                    : g.workflowMode === "a2a_relay"
                      ? bi("A2A接力", "A2A")
                      : bi("并行", "Parallel");
              return `
                <div class="acc-card ${active ? "active" : ""}" data-select-group="${esc(g.id)}">
                  <div class="acc-name-row">
                    <span class="acc-name">${esc(g.name)}</span>
                    <span class="badge">${modeLabel}</span>
                    <span class="badge muted">${g.members.length}人</span>
                    ${isolationBadge(g.syncToOtherDevices !== false, g.memoryIsolated === true)}
                  </div>
                  <div class="acc-sub">${g.messages.length} 条消息 · ${g.sharedSkills.filter((s) => s.enabled).length} 技能已启用</div>
                  <div class="acc-ops" data-stop-prop="1">
                    <button class="btn xs ghost" data-edit-group="${esc(g.id)}">${ICO.edit} 成员</button>
                    <div class="spacer"></div>
                    <button class="icon-op danger" data-delete-group="${esc(g.id)}" title="删除群聊">${ICO.trash}</button>
                  </div>
                </div>
              `;
            })
            .join("");

    return `
      <aside class="sidebar ${collapsedCls}">
        <div class="sidebar-section-head">
          <span class="sidebar-section-title">
            <button class="btn xs ${groupsTab === "groups" && !snapshot.activeDirectChatId ? "primary" : "ghost"}" data-groups-tab="groups">${bi("群聊", "Groups")}</button>
            <button class="btn xs ${groupsTab === "direct" || snapshot.activeDirectChatId ? "primary" : "ghost"}" data-groups-tab="direct">${bi("单聊", "Direct")}</button>
          </span>
          <button class="btn xs" id="btn-manage-ext">${ICO.terminal} API/CLI (${snapshot.externalAgents.length})</button>
        </div>
        ${groupsTab === "direct" || snapshot.activeDirectChatId ? renderDirectSidebar() : ""}
        ${noticeHtml}
        <div style="padding:8px 10px 0">
          <input id="group-search-input" type="search" placeholder="${bi("跨群搜索消息…", "Search all groups…")}"
            value="${esc(groupSearchQuery)}" style="width:100%" />
          ${groupSearchQuery.trim() ? `<div class="group-search-results">${
            searchGroupMessages(snapshot.groupChats, groupSearchQuery, 50)
              .map((h) => `<button class="group-search-hit" data-search-hit-group="${esc(h.groupId)}" data-search-hit-msg="${esc(h.messageId)}">
                  <strong>${esc(h.groupName)}</strong> · ${esc(h.senderName)}
                  <span class="hint-text">${esc(new Date(h.createdAtMs).toLocaleString())}</span>
                  <div class="hint-text">${esc(h.snippet)}</div>
                </button>`)
              .join("") || `<div class="hint-text" style="padding:8px">${bi("无匹配消息", "No matches")}</div>`
          }</div>` : ""}
        </div>
        ${groupsTab === "direct" || snapshot.activeDirectChatId ? "" : `<div class="sidebar-body">${groupCards}</div>`}
        ${renderSidebarDownloadPill()}
        <div class="sidebar-foot">
          <span>${snapshot.groupChats.length} 群聊 · ${(snapshot.directChats || []).length} 单聊 · ${snapshot.externalAgents.length} 外部成员</span>
        </div>
      </aside>
    `;
  }

  // skills_plugins
  const enabledSkills = snapshot.skills.filter((s) => s.enabled).length;
  const enabledPlugins = snapshot.plugins.filter((p) => p.enabled).length;
  return `
    <aside class="sidebar ${collapsedCls}">
      <div class="sidebar-section-head">
        <span class="sidebar-section-title">${bi("扩展分类", "Extensions")}</span>
      </div>
      ${noticeHtml}
      <div class="sidebar-body">
        <button class="sidebar-nav-item ${skillsTab === "skills" ? "active" : ""}" data-sp-tab="skills">
          <span class="sidebar-nav-left">${ICO.book}<span>${bi("Skill 技能库", "Skills Library")}</span></span>
          <span class="badge muted">${enabledSkills}/${snapshot.skills.length}</span>
        </button>
        <button class="sidebar-nav-item ${skillsTab === "sync_hub" ? "active" : ""}" data-sp-tab="sync_hub">
          <span class="sidebar-nav-left">${ICO.sync}<span>${bi("跨号能力同步", "Skill & MCP Sync")}</span></span>
          <span class="badge muted">${sharedCapabilities.length}</span>
        </button>
        <button class="sidebar-nav-item ${skillsTab === "plugins" ? "active" : ""}" data-sp-tab="plugins">
          <span class="sidebar-nav-left">${ICO.puzzle}<span>${bi("Muse 插件管理", "Plugins")}</span></span>
          <span class="badge muted">${enabledPlugins}/${snapshot.plugins.length}</span>
        </button>
        <div class="divider-h"></div>
        <span class="sidebar-section-title" style="padding:2px 4px">${bi("快捷操作", "Quick Actions")}</span>
        <button class="btn sm" id="btn-new-skill" style="justify-content:flex-start">${ICO.plus} ${bi("新建自定义 Skill", "New Custom Skill")}</button>
        <button class="btn sm" id="btn-import-skill-md" style="justify-content:flex-start">${ICO.fileText} ${bi("导入 SKILL.md 文件", "Import SKILL.md")}</button>
        <button class="btn sm" id="btn-scan-skill-dir" style="justify-content:flex-start">${ICO.folder} ${bi("扫描本地 Skills 目录", "Scan Local Folder")}</button>
        <button class="btn sm" id="btn-install-plugin" style="justify-content:flex-start">${ICO.zap} ${bi("安装自定义插件 JSON", "Install Plugin JSON")}</button>
        <button class="btn sm" id="btn-import-plugin-file" style="justify-content:flex-start">${ICO.upload} ${bi("从文件导入插件", "Import Plugin File")}</button>
        <div class="panel-card" style="margin-top:auto;padding:12px">
          <div class="panel-card-title" style="font-size:12px">${ICO.sparkles} ${bi("使用提示", "Tips")}</div>
          <div class="hint-text">
            ${bi(
              "• 在 Muse 输入框输入 <code>/slug</code> 可直接呼出 Skill 快捷补全。<br/>• 「跨号能力同步」可盘点当前号的 Skill/MCP 并一键同步给其他账号。",
              "• Type <code>/slug</code> in Muse composer for quick Skill autocomplete.<br/>• Use Skill & MCP Sync to audit one account and batch-sync to others."
            )}
          </div>
        </div>
      </div>
    </aside>
  `;
}

// ------------------------------------------------------------------ Stages

function renderAccountsStage(): string {
  const acc = getActiveAccount();
  if (!acc || !snapshot) {
    return `
      <main class="stage dotted">
        <div class="atelier-empty">
          <div class="atelier-card">
            <div class="atelier-left">
              <div class="atelier-emblem">${BRAND_LOGO_SVG}</div>
              <div class="atelier-kicker">MUSEMUX · MACOS NATIVE</div>
              <h2>多个 Muse，<br/>一个桌面调度</h2>
              <p>每个账号独立容器隔离登录、互不串号；群聊派活走原生协议带名会话，额度看板与记忆备份一处管理。手机绑定后可远程派活、审批确认卡，确认卡不会自动批准。</p>
              <div class="atelier-actions">
                <button class="btn primary" id="btn-empty-add">${ICO.plus} 登录或导入 Muse 账号</button>
                <button class="btn" id="btn-empty-legacy">${ICO.upload} 迁移旧版扩展备份</button>
              </div>
              <div class="hint-text" style="margin-top:4px;display:flex;align-items:center;gap:6px;flex-wrap:wrap">
                <span>当前版本 v${esc(snapshot?.appVersion || "1.6.8")}</span>
                <span>·</span>
                <button class="btn xs ghost" id="btn-empty-check-update" style="padding:1px 6px">检查更新</button>
                <span>·</span>
                <button class="btn xs ghost" data-open-url="${GITHUB_REPO_URL}" title="喜欢请在 GitHub 点个 Star" style="padding:1px 6px">${ICO.github} Star</button>
                <button class="btn xs ghost" data-open-url="${GITHUB_ISSUE_URL}" title="需要更多功能？请提 Issue" style="padding:1px 6px">${ICO.messageCircle} 反馈</button>
              </div>
            </div>
            <div class="atelier-right">
              <div class="atelier-steps">
                <div class="atelier-step">
                  <div class="step-num">01</div>
                  <div>
                    <strong>多账号隔离</strong>
                    <span>独立 WKWebsiteDataStore、Cookie 与代理，切换不串号，额度一处看清。</span>
                  </div>
                </div>
                <div class="atelier-step">
                  <div class="step-num">02</div>
                  <div>
                    <strong>群聊派活不串话</strong>
                    <span>原生协议为每个群建带名专属会话；发送结果不明先对账，不盲目重发。</span>
                  </div>
                </div>
                <div class="atelier-step">
                  <div class="step-num">03</div>
                  <div>
                    <strong>记忆备份与远程审批</strong>
                    <span>账号记忆可加密备份与恢复；绑定手机可远程派活并审批确认卡，决定留痕、绝不自动批准。</span>
                  </div>
                </div>
              </div>
              <div class="atelier-shortcuts">
                <span>快捷键：</span>
                <span class="kbd" style="margin-left:0">${modKeyLabel()}1–9 切号</span>
                <span class="kbd" style="margin-left:0">${modKeyLabel()}[ / ] 上下号</span>
                <span class="kbd" style="margin-left:0">${modKeyLabel()}\\ 侧栏</span>
              </div>
            </div>
          </div>
        </div>
      </main>
    `;
  }

  const enabledSkills = snapshot.skills.filter((s) => s.enabled && s.scope !== "group_chat");
  const skillOptions = enabledSkills
    .map((s) => `<option value="${esc(s.id)}">/${esc(s.slug)} · ${esc(s.name)}</option>`)
    .join("");
  const grad = avatarGradientFor(acc.id || acc.alias);
  const initial = (acc.alias || "M").slice(0, 1).toUpperCase();
  const hasMultipleAccounts = snapshot.accounts.length > 1;
  const planPct = acc.quotaDetail?.planUsedPercent ?? null;
  const isQuotaTight = planPct !== null && planPct >= 90;
  const quickPrompts = snapshot.quickPrompts || [];

  return `
    <main class="stage">
      <div class="subbar">
        <div class="nav-icon-group">
          <button class="icon-op" id="btn-muse-back" title="后退">${ICO.arrowLeft}</button>
          <button class="icon-op" id="btn-muse-forward" title="前进">${ICO.arrowRight}</button>
          <button class="icon-op" id="btn-muse-home" title="新建对话 / 回到 Muse 首页">${ICO.home}</button>
        </div>
        <div class="acc-avatar ${acc.avatarUrl ? "has-photo" : ""}" style="width:22px;height:22px;border-radius:6px;font-size:10.5px;${acc.avatarUrl ? "" : `background:${grad}`}">
          ${acc.avatarUrl ? `<img src="${esc(acc.avatarUrl)}" alt="" draggable="false" />` : esc(initial)}
        </div>
        <span class="subbar-title">${esc(acc.alias)}</span>
        ${acc.proxyUrl ? `<span class="badge muted">${esc(maskProxyUrl(acc.proxyUrl))}</span>` : ""}
        <div class="spacer"></div>
        ${
          hasMultipleAccounts
            ? `<button class="btn sm ${isQuotaTight ? "warn-soft" : ""}" id="btn-switch-best-quota" title="自动切换到剩余额度最充裕的账号">${ICO.zap} ${isQuotaTight ? "额度将满 · 切充裕号" : "最充裕号"}</button>
               <button class="btn sm" id="btn-continue-best" title="提取当前对话上下文，切到额度最充裕账号继续聊">${ICO.cornerUpRight} 续聊</button>`
            : ""
        }
        <button class="btn sm" id="btn-open-spaces" title="打开 Muse Spaces">${ICO.layout} Spaces</button>
        <button class="btn sm" id="btn-export-md" title="导出当前 Muse 对话为 Markdown">${ICO.download} 导出</button>
        <button class="btn sm" id="btn-refresh-cur-quota" title="同步当前账号额度">${ICO.zap} 额度</button>
        <button class="icon-op" id="btn-muse-copy-url" title="复制当前页面链接">${ICO.link}</button>
        <button class="icon-op" id="btn-reload-muse" title="刷新当前页面">${ICO.refresh}</button>
      </div>
      <div class="prompt-bar">
        <span class="prompt-bar-label">${ICO.sparkles} 常用指令</span>
        ${
          isSplitViewActive()
            ? `<button class="prompt-dual-toggle ${splitDualSend ? "active" : ""}" id="btn-toggle-split-dual" title="${bi("开启后点击常用指令或 Skill 将同时填入左右两个账号", "Send prompts/skills to both split panes")}">${ICO.columns} ${splitDualSend ? bi("双号同发", "Both Panes") : bi("仅左屏", "Left Only")}</button>`
            : ""
        }
        <div class="prompt-pills">
          ${quickPrompts
            .map(
              (qp) =>
                `<button class="prompt-pill" data-run-prompt="${esc(qp.id)}" title="${esc(qp.content)}（点击填入，Shift+点击直接发送）">${esc(qp.label)}</button>`
            )
            .join("")}
          <button class="prompt-pill manage" id="btn-manage-prompts" title="管理自定义常用指令">${ICO.plus} 管理</button>
        </div>
        <select class="select prompt-skill-select" id="quick-inject-skill">
          <option value="">快捷注入 Skill…</option>
          ${skillOptions}
        </select>
      </div>
      ${(() => {
        if (!isSplitViewActive() || !splitSecondaryAccountId) {
          return `
            <div class="stage-empty-simple" style="opacity:0.42;pointer-events:none">
              <p>正在呈现「${esc(acc.alias)}」的独立 Muse 会话容器…</p>
            </div>
          `;
        }
        const secAcc = snapshot!.accounts.find((a) => a.id === splitSecondaryAccountId);
        if (!secAcc) return "";
        const secGrad = avatarGradientFor(secAcc.alias);
        const secInitial = (secAcc.alias || "M").slice(0, 1).toUpperCase();
        const pct = (Math.max(0.28, Math.min(0.72, splitRatio)) * 100).toFixed(2);
        const otherOptions = snapshot!.accounts
          .filter((a) => a.id !== acc.id)
          .map(
            (a) =>
              `<option value="${esc(a.id)}" ${a.id === secAcc.id ? "selected" : ""}>${esc(a.alias)}</option>`
          )
          .join("");
        return `
          <div class="split-stage-shell" id="split-stage-shell">
            <div class="split-header-bar" style="grid-template-columns:calc(${pct}% - 3px) 6px 1fr">
              <div class="split-pane-head primary">
                <div class="acc-avatar ${acc.avatarUrl ? "has-photo" : ""}" style="width:18px;height:18px;border-radius:5px;font-size:9.5px;${acc.avatarUrl ? "" : `background:${grad}`}">
                  ${acc.avatarUrl ? `<img src="${esc(acc.avatarUrl)}" alt="" draggable="false" />` : esc(initial)}
                </div>
                <span class="split-pane-name">${esc(acc.alias)}</span>
                <span class="split-pane-tag">${bi("左屏", "Left")}</span>
              </div>
              <div class="split-header-cap" data-split-drag="1" title="${bi("拖动调整左右比例 · 双击复位 50/50", "Drag to resize · Double-click to reset")}"></div>
              <div class="split-pane-head secondary">
                <div class="acc-avatar ${secAcc.avatarUrl ? "has-photo" : ""}" style="width:18px;height:18px;border-radius:5px;font-size:9.5px;${secAcc.avatarUrl ? "" : `background:${secGrad}`}">
                  ${secAcc.avatarUrl ? `<img src="${esc(secAcc.avatarUrl)}" alt="" draggable="false" />` : esc(secInitial)}
                </div>
                <select class="split-pane-select" id="split-secondary-select" title="${bi("切换右侧分屏账号", "Switch right pane account")}">
                  ${otherOptions}
                </select>
                <span class="split-pane-tag secondary">${bi("右屏", "Right")}</span>
                <div class="spacer"></div>
                <button class="icon-op" id="btn-split-swap" title="${bi("互换左右账号", "Swap left and right")}">${ICO.swap}</button>
                <button class="icon-op" id="btn-split-close" title="${bi("退出分屏", "Exit Split View")}">${ICO.close}</button>
              </div>
            </div>
            <div class="split-divider-track">
              <div class="split-divider" id="split-divider" data-split-drag="1" style="left:calc(${pct}% - 3px)" title="${bi("拖动调整左右比例 · 双击复位 50/50", "Drag to resize · Double-click to reset")}"></div>
            </div>
          </div>
        `;
      })()}
    </main>
  `;
}

const fetchedModelsByAgent = new Map<string, string[]>();
const modelFetchNoticeByAgent = new Map<string, string>();

/**
 * P1 model selector. Muse: protocol cannot specify a model, so the
 * control is disabled showing 默认模型 (never faked). API: searchable
 * input backed by /models with config+manual fallback. CLI: presets
 * from config, effective only via {model} placeholder.
 */
function renderModelSelector(opts: {
  scope: "direct" | "group";
  chatId?: string;
  groupId?: string;
  member: MemberKey;
  current: string | null;
}): string {
  if (!snapshot) return "";
  const dataAttrs =
    `data-model-scope="${opts.scope}" data-model-member-kind="${esc(opts.member.kind)}" ` +
    `data-model-member-id="${esc(opts.member.id)}" ` +
    (opts.chatId ? `data-model-chat-id="${esc(opts.chatId)}" ` : "") +
    (opts.groupId ? `data-model-group-id="${esc(opts.groupId)}" ` : "");
  if (opts.member.kind === "muse") {
    return `<span class="model-selector" title="${bi("协议通道不支持指定模型", "Protocol cannot specify a model")}">
      <select disabled><option>${bi("默认模型", "Default model")}</option></select></span>`;
  }
  const agent = snapshot.externalAgents.find((e) => e.id === opts.member.id);
  if (!agent) {
    return `<span class="model-selector hint-text">${bi("成员未配置", "Not configured")}</span>`;
  }
  const current = opts.current || "";
  if (agent.kind === "openai_api") {
    const fetched = fetchedModelsByAgent.get(agent.id) || [];
    const options = [...new Set([agent.model, ...fetched].filter(Boolean))]
      .map((m) => `<option value="${esc(m)}"></option>`)
      .join("");
    const listId = `models-${opts.scope}-${agent.id}-${opts.chatId || opts.groupId || ""}`;
    const notice = modelFetchNoticeByAgent.get(agent.id);
    return `<span class="model-selector">
      <input ${dataAttrs} data-model-input="1" list="${esc(listId)}" value="${esc(current)}"
        placeholder="${esc(agent.model)}" title="${bi("模型（留空用配置模型，可搜索/手输）", "Model (empty = config; searchable/manual)")}" />
      <datalist id="${esc(listId)}">${options}</datalist>
      <button class="btn xs ghost" data-fetch-models="${esc(agent.id)}" title="${bi("从 /models 拉取模型列表", "Fetch /models")}">${ICO.refresh}</button>
      ${notice ? `<span class="hint-text">${esc(notice)}</span>` : ""}
    </span>`;
  }
  const hasPlaceholder = (agent.args || []).some((a) => a.includes("{model}"));
  if (!hasPlaceholder) {
    return `<span class="model-selector" title="${bi("CLI 参数无 {model} 占位，实际模型为配置值", "No {model} placeholder in CLI args; config model applies")}">
      <select disabled><option>${esc(agent.model || bi("CLI 配置模型", "CLI config model"))}</option></select></span>`;
  }
  const presets = [...new Set([agent.model, ...(agent.modelPresets || []), current].filter(Boolean))];
  return `<span class="model-selector">
    <input ${dataAttrs} data-model-input="1" list="cli-presets-${esc(agent.id)}-${opts.scope}" value="${esc(current)}"
      placeholder="${esc(agent.model || bi("CLI 模型预设", "CLI model preset"))}" title="${bi("CLI 模型（经 {model} 占位传入，留空用配置）", "CLI model via {model} placeholder")}" />
    <datalist id="cli-presets-${esc(agent.id)}-${opts.scope}">${presets.map((m) => `<option value="${esc(m)}"></option>`).join("")}</datalist>
  </span>`;
}

/** 1.13.8 per-chat isolation toggles (group + direct). Boundary:
 * Mux guarantees no cross-device sync and no cross-chat context
 * injection; the platform account's own memory learning is decided
 * by the platform — strong isolation needs a dedicated account. */
function isolationBadge(sync: boolean, iso: boolean): string {
  if (!sync) return `<span class="badge danger">${bi("仅本机", "Local only")}${iso ? bi("·已隔离", "·Isolated") : ""}</span>`;
  if (iso) return `<span class="badge ok">${bi("已隔离", "Isolated")}</span>`;
  return "";
}
function renderIsolationToggles(kind: "group" | "direct", id: string, sync: boolean, iso: boolean): string {
  const boundary = bi(
    "Mux 层隔离：不同步则另一端不可见、不进跨端快照与记忆备份同步；记忆隔离开则不注入共享上下文/简报/技能，独立协议会话。边界：消息发给成员 Muse 账号后，平台账号自身记忆是否学习由平台决定，Mux 无法保证账号记忆零污染——强隔离请用专用账号。",
    "Mux-level isolation: local-only chats are invisible on the other device and excluded from cross-device snapshots and memory-backup sync; memory isolation skips shared context/brief/skills with a separate protocol session. Boundary: once a message reaches a member Muse account, whether the platform account learns from it is up to the platform — Mux cannot guarantee zero account-memory pollution; use a dedicated account for strong isolation."
  );
  return `
    <span class="hint-text" title="${esc(boundary)}" style="display:inline-flex;gap:10px;align-items:center">
      <label title="${esc(boundary)}"><input type="checkbox" data-iso-sync="${kind}:${esc(id)}" ${sync ? "checked" : ""} /> ${bi("同步到其他设备", "Sync to other devices")}</label>
      <label title="${esc(boundary)}"><input type="checkbox" data-iso-mem="${kind}:${esc(id)}" ${iso ? "checked" : ""} /> ${bi("记忆隔离", "Memory isolation")}</label>
      ${isolationBadge(sync, iso)}
    </span>`;
}
async function applyIsolationToggle(kind: "group" | "direct", id: string, patch: { sync?: boolean; isolated?: boolean }) {
  let deleteRemoteCopy: boolean | undefined;
  if (patch.sync === false) {
    const keep = confirm(
      bi(
        "关同步后：本对话只存在本机，另一端不可见；历史保留本机，记忆隔离自动开启（可手动关）。\n\n另一端已同步的副本：点「确定」保留副本（默认，不删，之后不再更新）；点「取消」则在下次同步时删除另一端副本。",
        "Sync off: this chat stays on this device only and is invisible on the other device; history is kept here and memory isolation turns on automatically (you may turn it off).\n\nExisting copy on the other device: OK keeps it (default, no longer updated); Cancel deletes it on the next sync."
      )
    );
    deleteRemoteCopy = !keep;
  }
  try {
    snapshot = await api.setChatIsolation({ kind, id, ...patch, deleteRemoteCopy });
  } catch (err) {
    showToast(err instanceof Error ? err.message : String(err), true);
  }
  render();
}
function bindIsolationToggles() {
  document.querySelectorAll<HTMLInputElement>("[data-iso-sync]").forEach((el) => {
    el.addEventListener("change", () => {
      const [kind, id] = (el.dataset.isoSync || "").split(/:(.+)/).filter(Boolean);
      void applyIsolationToggle(kind as "group" | "direct", id, { sync: el.checked });
    });
  });
  document.querySelectorAll<HTMLInputElement>("[data-iso-mem]").forEach((el) => {
    el.addEventListener("change", () => {
      const [kind, id] = (el.dataset.isoMem || "").split(/:(.+)/).filter(Boolean);
      void applyIsolationToggle(kind as "group" | "direct", id, { isolated: el.checked });
    });
  });
}

/** P1 direct-chat sidebar: member picker + conversation list. */
function renderDirectSidebar(): string {
  if (!snapshot) return "";
  const memberOptions = [
    ...snapshot.accounts.map(
      (a) =>
        `<option value="muse:${esc(a.id)}">${esc(a.alias)}（Muse 账号${a.authState === "logged_out" ? "·未登录" : ""}）</option>`
    ),
    ...snapshot.externalAgents.map(
      (e) =>
        `<option value="${e.kind === "openai_api" ? "api" : "cli"}:${esc(e.id)}">${esc(e.name)}（${e.kind === "openai_api" ? "API" : "CLI"}）</option>`
    ),
  ].join("");
  const cards = (snapshot.directChats || [])
    .slice()
    .sort((a, b) => b.updatedAtMs - a.updatedAtMs)
    .map((c) => {
      const active = snapshot!.activeDirectChatId === c.id;
      const kindLabel =
        c.member.kind === "muse" ? "Muse" : c.member.kind === "api" ? "API" : "CLI";
      const dangling =
        c.member.kind !== "muse" &&
        !snapshot!.externalAgents.some((e) => e.id === c.member.id);
      return `
        <div class="acc-card ${active ? "active" : ""}" data-select-direct="${esc(c.id)}">
          <div class="acc-name-row">
            <span class="acc-name">${esc(c.title)}</span>
            <span class="badge">${kindLabel}</span>
            ${isolationBadge(c.syncToOtherDevices !== false, c.memoryIsolated === true)}
            ${dangling ? `<span class="badge danger">${bi("成员未在本机配置", "Member not configured here")}</span>` : ""}
          </div>
          <div class="acc-sub">${esc(resolveMemberName(c.member))} · ${c.messages.length} 条消息${c.model ? ` · ${esc(c.model)}` : ""}</div>
          <div class="acc-ops" data-stop-prop="1">
            <div class="spacer"></div>
            <button class="icon-op danger" data-delete-direct="${esc(c.id)}" title="${bi("删除单聊", "Delete direct chat")}">${ICO.trash}</button>
          </div>
        </div>`;
    })
    .join("");
  return `
    <div style="padding:8px 10px 0">
      <div class="row" style="gap:6px">
        <select id="direct-member-picker" style="flex:1;min-width:0">${memberOptions}</select>
        <button class="btn xs primary" id="btn-new-direct">${ICO.plus} ${bi("新建单聊", "New")}</button>
      </div>
      <div class="hint-text" style="margin-top:6px">${bi("Muse 账号走协议通道；API/CLI 复用外部成员配置。单聊与群聊上下文互不串扰。", "Muse via protocol; API/CLI reuse member config. Contexts stay separate.")}</div>
    </div>
    <div class="sidebar-body">${cards || `<div class="hint-text" style="padding:18px 8px;text-align:center">${bi("暂无单聊，选择成员新建。", "No direct chats yet.")}</div>`}</div>`;
}

function renderDirectMessages(chat: NonNullable<ReturnType<typeof getActiveDirectChat>>): string {
  const darkNow = isDarkThemeActive();
  if (chat.messages.length === 0) {
    return `<div class="stage-empty-simple"><p>${bi("开始与该成员一对一对话。历史会持久化并随同步包同步（外部成员的 Key 不进同步）。", "Start a 1:1 conversation. History persists and syncs (API keys never sync).")}</p></div>`;
  }
  return chat.messages
    .map((msg) => {
      const statusText =
        msg.status === "queued" ? bi("排队中…", "Queued…")
        : msg.status === "sending" ? bi("发送中…", "Sending…")
        : msg.status === "streaming" ? bi("生成中…", "Streaming…")
        : msg.status === "waiting_approval" ? bi("待授权·已挂起", "Waiting approval")
        : msg.status === "needs_auth" ? bi("待授权", "Needs Auth")
        : msg.status === "error" ? bi("失败", "Error") : "";
      const attsHtml =
        Array.isArray(msg.attachments) && msg.attachments.length > 0
          ? `<div class="msg-att-row">${msg.attachments
              .map((att) =>
                /^data:image\/(?:png|jpeg|jpg|webp|gif);base64,/i.test(att.dataUrl)
                  ? `<span class="msg-att-thumb"><img src="${esc(att.dataUrl)}" alt="${esc(att.name)}" /></span>`
                  : `<span class="msg-att-file">${att.kind === "video" ? "🎬" : "📄"} ${esc(att.name)} · ${formatBytes(att.sizeBytes)}</span>`
              )
              .join("")}</div>`
          : "";
      const artifactsHtml =
        Array.isArray(msg.artifacts) && msg.artifacts.length > 0
          ? `<div class="msg-artifact-row">${msg.artifacts
              .map((art, idx) => {
                if (art.saveError) {
                  return `<span class="msg-artifact-error">⚠ ${esc(art.name || bi("产物", "Artifact"))}：${esc(art.saveError)}</span>`;
                }
                const src = art.dataUrl || art.url || "";
                if (art.kind === "image" && src && /^(data:image\/|https:\/\/)/i.test(src)) {
                  return `<button class="msg-artifact-thumb" data-preview-artifact-msg="${esc(msg.id)}" data-preview-artifact-idx="${idx}"><img src="${esc(src)}" alt="" loading="lazy" /></button>`;
                }
                const label = art.kind === "video" ? bi("视频", "Video") : bi("文件", "File");
                return `<span class="msg-artifact-file">
                    <span>${art.kind === "video" ? "🎬" : "📄"} ${esc(art.name || label)} · ${formatBytes(art.sizeBytes)}</span>
                    <button class="btn xs" data-play-artifact-msg="${esc(msg.id)}" data-play-artifact-idx="${idx}">${art.kind === "video" ? bi("播放", "Play") : bi("预览", "Preview")}</button>
                    <button class="btn xs ghost" data-save-artifact-msg="${esc(msg.id)}" data-save-artifact-idx="${idx}">${bi("保存", "Save")}</button>
                  </span>`;
              })
              .join("")}</div>`
          : "";
      const bodyHtml =
        msg.role === "assistant"
          ? msg.content
            ? `<div class="msg-body rich" data-no-i18n="1">${renderGroupRichMarkdown(msg.content, darkNow)}</div>`
            : `<div class="msg-body">${esc(msg.status === "waiting_approval" ? bi("已挂起：请在下方确认卡上选择，批准后自动续跑…", "Suspended: choose on the approval card below…") : msg.status === "streaming" || msg.status === "sending" ? bi("正在等待回复…", "Waiting for reply…") : "")}</div>`
          : msg.content
            ? `<div class="msg-body" data-no-i18n="1">${esc(msg.content)}</div>`
            : "";
      return `
        <div class="msg-card ${msg.role}" data-msg-id="${esc(msg.id)}">
          <div class="msg-head">
            <span>${esc(msg.senderName)}</span>
            ${msg.model ? `<span class="badge muted" title="${bi("实际模型", "Actual model")}">${esc(msg.model)}</span>` : ""}
            ${statusText ? `<span class="badge ${msg.status === "error" || msg.status === "needs_auth" ? "danger" : "warn"}">${statusText}</span>` : ""}
          </div>
          ${bodyHtml}
          ${msg.status === "waiting_approval" && msg.protocolApproval ? `
          <div class="msg-approval-card">
            <div class="msg-approval-title">${bi("待确认操作（协议通道已挂起，不会自动批准）", "Approval needed (never auto-approved)")}</div>
            <div class="msg-approval-summary" data-no-i18n="1">${esc(msg.protocolApproval.summary)}</div>
            <div class="msg-approval-actions">
              ${msg.protocolApproval.options.map((opt) => `
                <button class="btn sm ${opt.destructive ? "danger-btn" : "primary"}" data-direct-approval-msg="${esc(msg.id)}" data-approval-decision="${esc(opt.decision)}">${esc(opt.label)}</button>
              `).join("")}
            </div>
          </div>` : ""}
          ${artifactsHtml}
          ${attsHtml}
          ${msg.error ? `<div class="msg-err">${esc(msg.error)}</div>` : ""}
        </div>`;
    })
    .join("");
}

function renderDirectStage(): string {
  const chat = getActiveDirectChat();
  if (!chat || !snapshot) return renderGroupStage();
  const generating = chat.messages.some(
    (m) => m.role === "assistant" && ["queued", "sending", "streaming"].includes(m.status)
  );
  const pending = getGroupAttachments(chat.id);
  const draft = directDraftByChat.get(chat.id) || "";
  const dangling =
    chat.member.kind !== "muse" &&
    !snapshot.externalAgents.some((e) => e.id === chat.member.id);
  return `
    <main class="stage">
      <div class="stage-subbar">
        <strong>${esc(chat.title)}</strong>
        <span class="badge">${chat.member.kind === "muse" ? "Muse · " + bi("协议", "Protocol") : chat.member.kind.toUpperCase()}</span>
        <span class="hint-text">${esc(resolveMemberName(chat.member))}</span>
        ${renderModelSelector({ scope: "direct", chatId: chat.id, member: chat.member, current: chat.model || null })}
        ${renderIsolationToggles("direct", chat.id, chat.syncToOtherDevices !== false, chat.memoryIsolated === true)}
        <div class="spacer"></div>
        ${generating ? `<button class="btn sm danger" id="btn-direct-stop">${bi("停止生成", "Stop")}</button>` : ""}
      </div>
      ${dangling ? `<div class="notice-bar danger">${bi("该外部成员未在本机配置（配置与 Key 不随同步包传输），请先在本机 API/CLI 中创建同名成员后再发送。", "This external member is not configured on this device (config/keys never sync). Create it locally first.")}</div>` : ""}
      <div class="chat-feed" id="direct-messages">
        ${renderDirectMessages(chat)}
      </div>
      <div class="chat-composer" id="direct-composer-drop">
        ${pending.length > 0 ? `<div class="msg-att-row">${pending
          .map(
            (att, idx) =>
              `<span class="msg-att-file">${att.kind === "video" ? "🎬" : att.kind === "file" ? "📄" : "🖼"} ${esc(att.name)} · ${formatBytes(att.sizeBytes)}
                <button class="icon-op" data-direct-remove-att="${idx}" title="${bi("移除", "Remove")}">${ICO.close}</button></span>`
          )
          .join("")}</div>` : ""}
        <div class="composer-box">
          <button class="btn sm ghost composer-img-btn" id="btn-direct-attach" title="${bi("添加附件（视频/大文件走分片上传）", "Attach files")}">${ICO.plus}</button>
          <textarea id="direct-composer-input" rows="3" style="flex:1" placeholder="${bi("输入消息，Enter 发送，Shift+Enter 换行；可粘贴图片/拖放文件", "Message… Enter to send")}">${esc(draft)}</textarea>
          <button class="btn primary" id="btn-direct-send" ${generating ? "disabled" : ""}>${bi("发送", "Send")}</button>
        </div>
      </div>
    </main>`;
}

function renderGroupStage(): string {
  const g = getActiveGroup();
  const isEn = resolveLang(languagePref) === "en-US";
  if (!g || !snapshot) {
    const tplCards = GROUP_SCENARIO_TEMPLATES.map(
      (tpl) => `
        <button class="grp-tpl-card" data-empty-tpl="${esc(tpl.id)}">
          <div class="grp-tpl-head">
            <span class="grp-tpl-title">${esc(isEn ? tpl.nameEn : tpl.nameZh)}</span>
            <span class="badge">${esc(isEn ? tpl.badgeEn : tpl.badgeZh)}</span>
          </div>
          <div class="grp-tpl-desc">${esc(isEn ? tpl.descEn : tpl.descZh)}</div>
        </button>
      `
    ).join("");
    return `
      <main class="stage dotted">
        <div class="stage-empty-simple" style="max-width:740px">
          <div style="width:52px;height:52px;border-radius:15px;background:var(--primary-soft);color:var(--primary);display:flex;align-items:center;justify-content:center">${ICO.groups}</div>
          <h2 style="font-size:19px;font-weight:750;color:var(--text-main)">${bi("创建一个 Muse 多号协作群聊", "Create a Multi-Agent Group Chat")}</h2>
          <p style="max-width:520px;line-height:1.6">${bi("将多个独立隔离的 Muse 账号与 OpenAI 兼容 API / 本地 CLI Agent 拉入群聊，支持指挥官派活、评审流水线、多轮托管讨论与一键长图分享。", "Combine isolated Muse accounts with OpenAI-compatible APIs & local CLI agents in one room: Commander mode, review pipelines, multi-round discussions & shareable PNG cards.")}</p>
          <div class="grp-tpl-grid">${tplCards}</div>
          <button class="btn primary" id="btn-empty-group">${ICO.plus} ${bi("自定义创建群聊", "Create Custom Group")}</button>
        </div>
      </main>
    `;
  }

  const membersList = g.members.map((m) => ({ key: m, name: resolveMemberName(m) }));
  const isAllSelected = selectedGroupTargets.length === 0 && selectedAutoChannels.length === 0;
  const hasMuseMember = g.members.some((m) => m.kind === "muse");
  const hasGenerating = g.messages.some(
    (m) => m.role === "assistant" && (m.status === "queued" || m.status === "sending" || m.status === "streaming" || m.status === "waiting_approval")
  );
  const darkNow = isDarkThemeActive();
  const pendingAttachments = getGroupAttachments(g.id);
  const activeQuote = groupQuoteByGroup.get(g.id) || null;
  const activeRounds = getGroupRounds(g.id);

  const messagesHtml =
    g.messages.length === 0
      ? `
        <div class="stage-empty-simple" style="max-width:660px">
          <p style="margin-bottom:6px">${bi("在下方输入问题（支持粘贴/上传截图），可点名特定成员、使用「@Muse 自动选号」，或一键套用下方协作模板：", "Ask a question below (paste/drop images supported), @mention members, or apply a scenario template to this room:")}</p>
          <div class="grp-tpl-grid compact">
            ${GROUP_SCENARIO_TEMPLATES.map(
              (tpl) => `
                <button class="grp-tpl-card" data-apply-live-tpl="${esc(tpl.id)}">
                  <div class="grp-tpl-head">
                    <span class="grp-tpl-title">${esc(isEn ? tpl.nameEn : tpl.nameZh)}</span>
                    <span class="badge">${esc(isEn ? tpl.badgeEn : tpl.badgeZh)}</span>
                  </div>
                  <div class="grp-tpl-desc">${esc(isEn ? tpl.descEn : tpl.descZh)}</div>
                </button>
              `
            ).join("")}
          </div>
        </div>
      `
      : g.messages
          .map((msg) => {
            const statusText =
              msg.status === "queued"
                ? bi("排队中…", "Queued…")
                : msg.status === "sending"
                  ? bi("发送中…", "Sending…")
                  : msg.status === "streaming"
                    ? bi("生成中…", "Streaming…")
                    : msg.status === "stopped"
                      ? bi("已停止", "Stopped")
                      : msg.status === "waiting_approval"
                      ? bi("待授权·已挂起", "Waiting approval")
                      : msg.status === "needs_auth"
                        ? bi("待授权", "Needs Auth")
                        : msg.status === "error"
                          ? bi("失败", "Error")
                          : "";
            const statusBadgeCls =
              msg.status === "error" || msg.status === "needs_auth"
                ? "danger"
                : msg.status === "stopped"
                  ? "muted"
                  : "warn";
            const quoteHtml = msg.quote
              ? `<div class="msg-quote-ref">
                   <span class="msg-quote-who">${ICO.quote} ${bi("引用", "Replying to")} ${esc(msg.quote.senderName)}</span>
                   <span class="msg-quote-snip">${esc(msg.quote.snippet)}</span>
                 </div>`
              : "";
            const attsHtml =
              Array.isArray(msg.attachments) && msg.attachments.length > 0
                ? `<div class="msg-att-row">
                    ${msg.attachments
                      .map((att, idx) =>
                        /^data:image\/(?:png|jpeg|jpg|webp|gif);base64,/i.test(att.dataUrl)
                          ? `<button class="msg-att-thumb" data-preview-img-msg="${esc(msg.id)}" data-preview-img-idx="${idx}" title="${esc(att.name)}">
                               <img src="${esc(att.dataUrl)}" alt="${esc(att.name)}" />
                             </button>`
                          : `<span class="msg-att-file" title="${esc(att.name)}">${att.kind === "video" ? "🎬" : "📄"} ${esc(att.name)} · ${formatBytes(att.sizeBytes)}</span>`
                      )
                      .join("")}
                   </div>`
                : "";
            const artifactsHtml =
              Array.isArray(msg.artifacts) && msg.artifacts.length > 0
                ? `<div class="msg-artifact-row">
                    ${msg.artifacts
                      .map((art, idx) => {
                        if (art.saveError) {
                          return `<span class="msg-artifact-error">⚠ ${esc(art.name || bi("产物", "Artifact"))}：${esc(art.saveError)}</span>`;
                        }
                        const src = art.dataUrl || art.url || "";
                        if (art.kind === "image" && src && /^(data:image\/|https:\/\/)/i.test(src)) {
                          return `<button class="msg-artifact-thumb" data-preview-artifact-msg="${esc(msg.id)}" data-preview-artifact-idx="${idx}" title="${bi("成员生成图片，点击预览", "Generated image, click to preview")}">
                               <img src="${esc(src)}" alt="" loading="lazy" />
                             </button>`;
                        }
                        const label = art.kind === "video" ? bi("视频", "Video") : bi("文件", "File");
                        return `<span class="msg-artifact-file">
                               <span>${art.kind === "video" ? "🎬" : "📄"} ${esc(art.name || label)} · ${formatBytes(art.sizeBytes)}</span>
                               <button class="btn xs" data-play-artifact-msg="${esc(msg.id)}" data-play-artifact-idx="${idx}">${art.kind === "video" ? bi("播放", "Play") : bi("预览", "Preview")}</button>
                               <button class="btn xs ghost" data-save-artifact-msg="${esc(msg.id)}" data-save-artifact-idx="${idx}">${bi("保存", "Save")}</button>
                             </span>`;
                      })
                      .join("")}
                   </div>`
                : "";
            const bodyHtml =
              msg.role === "assistant"
                ? msg.content
                  ? `<div class="msg-body rich" data-no-i18n="1">${renderGroupRichMarkdown(msg.content, darkNow)}</div>`
                  : `<div class="msg-body">${esc(msg.status === "waiting_approval" ? msg.protocolApproval ? bi("已挂起：请在下方确认卡上选择，批准后自动续跑…", "Suspended: choose on the approval card below to resume…") : bi("已挂起：请前往该账号页面点击允许，批准后自动续跑…", "Suspended: approve on the account page to resume…") : msg.status === "streaming" ? bi("正在等待回复…", "Waiting for reply…") : msg.status === "stopped" ? bi("已手动停止生成", "Generation stopped") : "")}</div>`
                : msg.content
                  ? `<div class="msg-body" data-no-i18n="1">${esc(msg.content)}</div>`
                  : "";
            return `
              <div class="msg-card ${msg.role}" data-msg-id="${esc(msg.id)}">
                <div class="msg-head">
                  <span>${esc(msg.senderName)}</span>
                  ${msg.stageLabel ? `<span class="badge">${esc(msg.stageLabel)}</span>` : ""}
                  ${msg.autoRoutedChannel ? `<span class="badge ok">${bi("自动选号", "Auto")}:${esc(msg.autoRoutedChannel)}</span>` : ""}
                  ${msg.channel ? `<span class="badge ${msg.channel === "protocol" ? "ok" : "muted"}">${msg.channel === "protocol" ? bi("协议", "Protocol") : "DOM"}</span>` : ""}
                  ${msg.model ? `<span class="badge muted" title="${bi("实际模型", "Actual model")}">${esc(msg.model)}</span>` : ""}
                  ${statusText ? `<span class="badge ${statusBadgeCls}">${statusText}</span>` : ""}
                </div>
                ${quoteHtml}
                ${bodyHtml}
                ${msg.status === "waiting_approval" && msg.protocolApproval ? `
                <div class="msg-approval-card">
                  <div class="msg-approval-title">${bi("待确认操作（协议通道已挂起，不会自动批准）", "Approval needed (protocol turn suspended, never auto-approved)")}</div>
                  <div class="msg-approval-summary" data-no-i18n="1">${esc(msg.protocolApproval.summary)}</div>
                  <div class="msg-approval-actions">
                    ${msg.protocolApproval.options.map((opt) => `
                      <button class="btn sm ${opt.destructive ? "danger-btn" : "primary"}" data-approval-msg="${esc(msg.id)}" data-approval-decision="${esc(opt.decision)}">${esc(opt.label)}</button>
                    `).join("")}
                  </div>
                </div>` : ""}
                ${artifactsHtml}
                ${attsHtml}
                ${msg.error ? `<div class="msg-err">${esc(msg.error)}</div>` : ""}
                ${
                  msg.role === "assistant"
                    ? `<div class="msg-foot">
                        ${msg.content ? `<button class="btn xs ghost" data-quote-msg="${esc(msg.id)}">${ICO.quote} ${bi("引用追问", "Quote")}</button>` : ""}
                        ${msg.content ? `<button class="btn xs ghost" data-pin-msg="${esc(msg.id)}">${ICO.pin} ${bi("沉淀上下文", "Pin")}</button>` : ""}
                        ${
                          msg.status === "error" || msg.status === "needs_auth" || msg.status === "stopped"
                            ? `<button class="btn xs" data-retry-msg="${esc(msg.id)}">${ICO.refresh} ${bi("重试", "Retry")}</button>`
                            : ""
                        }
                      </div>`
                    : ""
                }
              </div>
            `;
          })
          .join("");

  return `
    <main class="stage">
      <div class="group-wrap">
        <div class="subbar">
          <span class="subbar-title">${esc(g.name)}</span>
          <span class="badge muted">${g.members.length} ${bi("成员", "members")}</span>
          <div class="spacer"></div>
          ${
            hasGenerating
              ? `<button class="btn sm danger-btn" id="btn-group-stop">${ICO.stopSquare} ${bi("停止生成", "Stop")}</button>`
              : ""
          }
          ${
            g.messages.length > 0
              ? `<button class="btn sm" id="btn-group-share-img" title="${bi(`一键生成高清分享长图 (${modKeyLabel()}⇧S)`, `Export shareable long image (${modKeyLabel()}Shift+S)`)}">${ICO.share} ${bi("分享长图", "Share PNG")}</button>`
              : ""
          }
          <button class="btn sm" id="btn-group-brief" title="${bi("团队共享简报：带版本号，派活时增量投递变更段", "Team brief: versioned, changed segments delivered on dispatch")}">${ICO.fileText} ${bi("共享简报", "Brief")}${g.brief ? ` v${g.brief.version}` : ""}</button>
          <button class="btn sm" id="btn-group-knowledge">${ICO.book} ${bi("知识与技能", "Knowledge")} (${g.sharedSkills.filter((s) => s.enabled).length})</button>
          <button class="btn sm" id="btn-group-pin-round">${ICO.pin} ${bi("沉淀本轮", "Pin Round")}</button>
          <button class="btn sm" id="btn-group-export-md" title="${bi("导出本群为 Markdown", "Export group as Markdown")}">${ICO.download} MD</button>
          <button class="btn sm" id="btn-group-export-json" title="${bi("导出本群为 JSON（不含本地路径/凭据）", "Export group as JSON")}">${ICO.download} JSON</button>
          <button class="btn sm" id="btn-group-archive" title="${bi("按保留策略归档修剪旧消息（修剪前先导出备份）", "Archive-prune old messages")}">${ICO.folder} ${bi("归档", "Archive")}</button>
          <button class="btn sm" id="btn-group-new-topic">${ICO.sparkles} ${bi("新话题", "New Topic")}</button>
        </div>

        <div class="workflow-bar">
          <span style="color:var(--text-sub);font-weight:550">${bi("协作模式", "Mode")}</span>
          <div class="seg-group">
            <button class="seg-btn ${g.workflowMode === "parallel" ? "active" : ""}" data-wf-mode="parallel">${bi("并行", "Parallel")}</button>
            <button class="seg-btn ${g.workflowMode === "commander" ? "active" : ""}" data-wf-mode="commander">${bi("指挥官", "Commander")}</button>
            <button class="seg-btn ${g.workflowMode === "review" ? "active" : ""}" data-wf-mode="review">${bi("评审流", "Review")}</button>
            <button class="seg-btn ${g.workflowMode === "a2a_relay" ? "active" : ""}" data-wf-mode="a2a_relay">${bi("A2A接力", "A2A Relay")}</button>
          </div>
          ${
            g.workflowMode === "a2a_relay"
              ? `<span style="color:var(--text-sub)">${bi("接力上限", "Max Hops")}</span>
                 <div class="seg-group">
                   ${[1, 2, 3]
                     .map(
                       (h) =>
                         `<button class="seg-btn ${g.maxRelayHops === h ? "active" : ""}" data-wf-hops="${h}">${h}${bi("跳", "x")}</button>`
                     )
                     .join("")}
                 </div>`
              : ""
          }
          <span class="hint-text">
            ${
              g.workflowMode === "commander"
                ? bi("第1位指挥官拆解派活 → 专家并行执行 → 指挥官汇总拍板", "1st dispatches tasks → specialists run in parallel → 1st synthesizes")
                : g.workflowMode === "review"
                  ? bi("第1位出初稿 → 中间成员交叉评审 → 末位综合定稿", "1st drafts → middle review → last synthesizes")
                  : g.workflowMode === "a2a_relay"
                    ? bi("成员可在回复中 @其他成员 自动接力", "Members can @mention each other to relay")
                    : bi("所有目标成员并行响应", "All target members reply in parallel")
            }
          </span>
          <div class="spacer"></div>
          ${renderIsolationToggles("group", g.id, g.syncToOtherDevices !== false, g.memoryIsolated === true)}
        </div>

        <div class="chat-feed" id="chat-feed" data-group-id="${esc(g.id)}"><!--MUSE_CHAT_FEED_START-->${messagesHtml}<!--MUSE_CHAT_FEED_END--></div>

        <div class="chat-composer" id="group-composer-drop">
          <div class="model-selector-row">
            ${membersList
              .map(
                (m) =>
                  `<label class="model-selector-label">${esc(m.name)} ${renderModelSelector({
                    scope: "group",
                    groupId: g.id,
                    member: m.key,
                    current:
                      (g.memberModels || []).find(
                        (mm) => mm.member.kind === m.key.kind && mm.member.id === m.key.id
                      )?.model || null,
                  })}</label>`
              )
              .join("")}
          </div>
          <div class="chip-row">
            <button class="chip ${isAllSelected ? "active" : ""}" id="chip-target-all">${bi("@全体成员", "@All")}</button>
            ${
              hasMuseMember
                ? `<button class="chip ${selectedAutoChannels.includes("muse") ? "active" : ""}" data-auto-channel="muse">${ICO.zap} ${bi("@Muse 自动选号", "@Muse Auto")}</button>`
                : ""
            }
            ${membersList
              .map((m) => {
                const active = selectedGroupTargets.some((t) => memberId(t) === memberId(m.key));
                return `<button class="chip ${active ? "active" : ""}" data-toggle-target="${esc(memberId(m.key))}">@${esc(m.name)}</button>`;
              })
              .join("")}
            <div class="spacer"></div>
            ${
              g.workflowMode !== "a2a_relay"
                ? `<div class="rounds-picker" title="${bi("托管多轮自动讨论：专家将看到上一轮彼此观点并收敛结论", "Auto multi-round discussion: members critique prior replies and converge")}">
                     <span class="rounds-label">${bi("托管轮数", "Rounds")}</span>
                     <div class="seg-group">
                       ${[1, 2, 3, 4, 5]
                         .map(
                           (n) =>
                             `<button class="seg-btn ${activeRounds === n ? "active" : ""}" data-set-rounds="${n}">${n === 1 ? bi("单轮", "1x") : `${n}${bi("轮", "x")}`}</button>`
                         )
                         .join("")}
                     </div>
                   </div>`
                : ""
            }
          </div>
          ${
            activeQuote
              ? `<div class="composer-quote-chip">
                   <span class="composer-quote-text">${ICO.quote} <strong>${esc(activeQuote.senderName)}</strong>：${esc(activeQuote.snippet)}</span>
                   <button class="icon-op" id="btn-clear-quote" title="${bi("取消引用", "Clear quote")}">${ICO.close}</button>
                 </div>`
              : ""
          }
          ${
            pendingAttachments.length > 0 || isGroupCompressingImages(g.id)
              ? `<div class="composer-att-strip">
                   ${pendingAttachments
                     .map((att) =>
                       att.dataUrl && att.dataUrl.startsWith("data:image/")
                         ? `
                         <div class="composer-att-item">
                           <img src="${esc(att.dataUrl)}" alt="${esc(att.name)}" />
                           <button class="composer-att-rm" data-rm-att="${esc(att.id)}" title="${bi("移除附件", "Remove attachment")}">×</button>
                         </div>
                       `
                         : `
                         <div class="composer-att-item composer-att-file" title="${esc(att.name)}">
                           <span>${att.kind === "video" ? "🎬" : "📄"} ${esc(att.name)} · ${formatBytes(att.sizeBytes)}</span>
                           <button class="composer-att-rm" data-rm-att="${esc(att.id)}" title="${bi("移除附件", "Remove attachment")}">×</button>
                         </div>
                       `
                     )
                     .join("")}
                   ${
                     isGroupCompressingImages(g.id)
                       ? `<div class="composer-att-loading">${bi("图片压缩中…", "Compressing…")}</div>`
                       : ""
                   }
                 </div>`
              : ""
          }
          <div class="composer-box">
            <input type="file" id="group-img-input" accept="image/png,image/jpeg,image/webp,image/gif" multiple style="display:none" />
            <button class="btn sm ghost composer-img-btn" id="btn-group-pick-img" title="${bi("添加图片（也支持直接粘贴或拖拽截图）", "Attach images (paste or drag & drop supported)")}">${ICO.image}</button>
            <button class="btn sm ghost composer-img-btn" id="btn-group-pick-file" title="${bi("添加视频/大文件（协议分片上传，最大 200MB）", "Attach video / large file (chunked protocol upload, max 200MB)")}">${ICO.fileText}</button>
            <textarea id="group-input" rows="2" placeholder="${bi("输入群聊问题（Enter 发送，Shift+Enter 换行，支持粘贴截图、@成员名 或 @Muse）…", "Ask the group (Enter to send, Shift+Enter for newline, paste screenshots, @member or @Muse)…")}">${esc(getGroupDraft(g.id))}</textarea>
            ${
              hasGenerating
                ? `<button class="btn danger-btn" id="btn-group-stop-inline" style="height:36px;padding:0 12px">${ICO.stopSquare} ${bi("停止", "Stop")}</button>`
                : ""
            }
            <button class="btn primary" id="btn-group-send" ${groupSendInFlightByGroup.has(g.id) || isGroupCompressingImages(g.id) ? "disabled" : ""} style="height:36px;padding:0 16px">${ICO.send} ${isGroupCompressingImages(g.id) ? bi("处理图片…", "Preparing…") : bi("发送", "Send")}</button>
          </div>
        </div>
      </div>
    </main>
  `;
}

function renderSkillsPluginsStage(): string {
  if (!snapshot) return `<main class="stage"></main>`;

  if (skillsTab === "skills") {
    const q = skillSearch.trim().toLowerCase();
    const filtered = snapshot.skills.filter(
      (s) =>
        !q ||
        s.name.toLowerCase().includes(q) ||
        s.slug.toLowerCase().includes(q) ||
        s.description.toLowerCase().includes(q) ||
        s.category.toLowerCase().includes(q)
    );

    const presetChips = BUILTIN_SKILL_PRESETS.map((p, idx) => {
      const exists = snapshot!.skills.some((s) => s.slug === p.slug);
      return `<button class="btn xs" data-add-preset-skill="${idx}" ${exists ? "disabled" : ""}>${exists ? "✓" : "+"} ${esc(p.name)}</button>`;
    }).join("");

    const groupOpts = snapshot.groupChats
      .map((g) => `<option value="${esc(g.id)}">${esc(g.name)}</option>`)
      .join("");

    const cards = filtered
      .map(
        (sk) => `
          <div class="panel-card ${sk.enabled ? "" : "disabled-card"}">
            <div class="panel-card-head">
              <div>
                <div class="panel-card-title">
                  <span>${esc(sk.name)}</span>
                  <span class="badge">/${esc(sk.slug)}</span>
                  <span class="badge muted">${esc(sk.category)}</span>
                  ${sk.pluginId ? `<span class="badge ok">插件附带</span>` : ""}
                </div>
                <div class="panel-card-desc">${esc(sk.description || "无说明")}</div>
              </div>
              <input type="checkbox" class="switch" data-toggle-skill="${esc(sk.id)}" ${sk.enabled ? "checked" : ""} />
            </div>
            <div class="skill-preview">${esc(sk.content)}</div>
            <div class="card-actions">
              <button class="btn xs primary" data-inject-skill="${esc(sk.id)}" title="填入当前 Muse 对话框">${ICO.send} 发给 Muse</button>
              ${
                snapshot!.groupChats.length > 0
                  ? `<button class="btn xs" data-attach-skill-group="${esc(sk.id)}">${ICO.plus} 挂到群聊</button>`
                  : ""
              }
              <div class="spacer"></div>
              <button class="icon-op" data-export-skill="${esc(sk.id)}" title="导出 SKILL.md">${ICO.download}</button>
              <button class="icon-op" data-edit-skill="${esc(sk.id)}" title="编辑">${ICO.edit}</button>
              <button class="icon-op danger" data-delete-skill="${esc(sk.id)}" title="删除">${ICO.trash}</button>
            </div>
          </div>
        `
      )
      .join("");

    return `
      <main class="stage">
        <div class="subbar">
          <span class="subbar-title">${ICO.book} Skill 技能库（兼容 SKILL.md）</span>
          <div class="spacer"></div>
          <input class="input" id="skill-search-input" style="width:220px;padding:5px 10px;font-size:12px" placeholder="搜索技能名 / slug / 分类…" value="${esc(skillSearch)}" />
          ${
            snapshot.groupChats.length > 0
              ? `<select class="select" id="attach-target-group" style="width:155px;padding:5px 9px;font-size:12px">${groupOpts}</select>`
              : ""
          }
        </div>
        <div class="stage-body">
          <div class="panel-card" style="margin-bottom:14px;padding:12px 14px">
            <div class="field-row" style="flex-wrap:wrap">
              <span style="font-weight:600;font-size:12.5px">内置预设：</span>
              ${presetChips}
              <div class="spacer"></div>
              <span class="hint-text">目录：<code>${esc(snapshot.settings.skillsWatchDir || snapshot.skillsDir)}</code></span>
            </div>
          </div>
          <div class="section-grid">${cards || `<div class="hint-text">没有匹配的技能。</div>`}</div>
        </div>
      </main>
    `;
  }

  if (skillsTab === "sync_hub") {
    const accounts = snapshot.accounts;
    const defaultSource =
      (capSourceAccountId && accounts.some((a) => a.id === capSourceAccountId)
        ? capSourceAccountId
        : snapshot.activeAccountId || accounts[0]?.id) || "";
    const defaultTarget =
      (capTargetAccountId && accounts.some((a) => a.id === capTargetAccountId)
        ? capTargetAccountId
        : accounts.find((a) => a.id !== defaultSource)?.id || accounts[0]?.id) || "";
    const sourceOpts = accounts
      .map((a) => `<option value="${esc(a.id)}" ${a.id === defaultSource ? "selected" : ""}>${esc(a.alias)}</option>`)
      .join("");
    const targetOpts = accounts
      .map((a) => {
        const unsynced = sharedCapabilities.filter((c) => !c.syncedAccountIds.includes(a.id)).length;
        const suffix = sharedCapabilities.length > 0 ? ` (${bi(`待同步 ${unsynced}`, `${unsynced} pending`)})` : "";
        return `<option value="${esc(a.id)}" ${a.id === defaultTarget ? "selected" : ""}>${esc(a.alias)}${suffix}</option>`;
      })
      .join("");

    const unsyncedForTarget = sharedCapabilities.filter((c) => defaultTarget && !c.syncedAccountIds.includes(defaultTarget));

    const capCards = sharedCapabilities
      .map((c) => {
        const isSyncedToTarget = Boolean(defaultTarget && c.syncedAccountIds.includes(defaultTarget));
        const detailLine =
          c.kind === "mcp"
            ? [c.mcpTransport, c.mcpUrl, c.mcpCommand].filter(Boolean).join(" · ")
            : (c.content || "").slice(0, 220);
        return `
          <div class="panel-card">
            <div class="panel-card-head">
              <div>
                <div class="panel-card-title">
                  <span class="badge ${c.kind === "mcp" ? "ok" : ""}">${c.kind === "mcp" ? "MCP" : "Skill"}</span>
                  <span>${esc(c.name)}</span>
                  <span class="badge muted">${bi("来源", "From")}: ${esc(c.sourceAccountAlias)}</span>
                  ${isSyncedToTarget ? `<span class="badge ok">${t("capSyncedTag", languagePref)}</span>` : ""}
                </div>
                <div class="panel-card-desc">${esc(c.description || bi("无说明", "No description"))}</div>
              </div>
              <button class="icon-op danger" data-delete-cap="${esc(c.id)}" title="${t("capDelete", languagePref)}">${ICO.trash}</button>
            </div>
            ${detailLine ? `<div class="skill-preview">${esc(detailLine)}</div>` : ""}
            <div class="card-actions">
              <button class="btn xs primary" data-sync-one-cap="${esc(c.id)}" ${!defaultTarget ? "disabled" : ""}>${ICO.send} ${bi("同步到目标账号", "Sync to Target")}</button>
              <div class="spacer"></div>
              <span class="hint-text">${bi(`已同步 ${c.syncedAccountIds.length} 个号`, `Synced to ${c.syncedAccountIds.length}`)}</span>
            </div>
          </div>
        `;
      })
      .join("");

    return `
      <main class="stage">
        <div class="subbar">
          <span class="subbar-title">${ICO.sync} ${t("capHubTitle", languagePref)}</span>
          <div class="spacer"></div>
          ${
            accounts.length > 0 && sharedCapabilities.length > 0
              ? `<span class="hint-text">${t("capSyncSelected", languagePref)}</span>
                 <select class="select" id="cap-target-select" style="width:185px;padding:5px 9px;font-size:12px">${targetOpts}</select>
                 <button class="btn sm primary" id="btn-cap-batch-sync" ${unsyncedForTarget.length === 0 ? "disabled" : ""}>${ICO.zap} ${t("capBatchSync", languagePref)} (${unsyncedForTarget.length})</button>`
              : ""
          }
        </div>
        <div class="stage-body">
          <div class="panel-card" style="margin-bottom:14px;padding:14px 16px">
            <div class="panel-card-desc" style="margin-bottom:10px">${t("capHubDesc", languagePref)}</div>
            <div class="field-row" style="flex-wrap:wrap;gap:8px">
              ${
                accounts.length > 0
                  ? `<select class="select" id="cap-source-select" style="width:160px;padding:5px 9px;font-size:12px">${sourceOpts}</select>`
                  : ""
              }
              <button class="btn sm primary" id="btn-cap-send-audit" ${accounts.length === 0 ? "disabled" : ""}>${ICO.send} ${t("capStepAudit", languagePref)}</button>
              <button class="btn sm" id="btn-cap-read-reply" ${accounts.length === 0 ? "disabled" : ""}>${ICO.download} ${t("capStepRead", languagePref)}</button>
              <button class="btn sm" id="btn-cap-toggle-paste">${ICO.fileText} ${t("capStepPaste", languagePref)}</button>
            </div>
            ${
              capPasteOpen
                ? `<div style="margin-top:10px;display:flex;flex-direction:column;gap:8px">
                    <textarea id="cap-paste-textarea" class="textarea mono" rows="5" placeholder="${bi("粘贴 Muse 返回的 JSON 代码块…", "Paste JSON code block returned by Muse…")}">${esc(capPasteText)}</textarea>
                    <div class="field-row">
                      <button class="btn sm primary" id="btn-cap-import-pasted">${ICO.plus} ${bi("解析并入库", "Parse & Import")}</button>
                    </div>
                  </div>`
                : ""
            }
          </div>
          <div class="section-grid">${capCards || `<div class="hint-text">${t("capEmpty", languagePref)}</div>`}</div>
        </div>
      </main>
    `;
  }

  const pluginCards = snapshot.plugins
    .map((pl) => {
      const featureBadges = [
        pl.builtin ? `<span class="badge">内置</span>` : `<span class="badge ok">自定义</span>`,
        `<span class="badge muted">v${esc(pl.version)}</span>`,
        pl.customCss ? `<span class="badge muted">CSS</span>` : "",
        pl.slashCommands?.length ? `<span class="badge muted">${pl.slashCommands.length} Slash</span>` : "",
        pl.webhooks?.length ? `<span class="badge muted">${pl.webhooks.length} Webhook</span>` : "",
        pl.bundledSkills?.length ? `<span class="badge muted">${pl.bundledSkills.length} 技能</span>` : "",
      ]
        .filter(Boolean)
        .join("");

      const webhooksHtml =
        pl.enabled && pl.webhooks?.length
          ? `<div style="display:flex;flex-direction:column;gap:6px;padding-top:8px;border-top:1px dashed var(--border)">
              ${pl.webhooks
                .map(
                  (wh) => `
                <div class="field-row">
                  <input class="input" data-wh-plugin-id="${esc(pl.id)}" data-wh-id="${esc(wh.id)}" placeholder="输入参数传递给 ${esc(wh.name)}…" style="padding:5px 9px;font-size:12px" />
                  <button class="btn xs primary" data-run-wh-plugin="${esc(pl.id)}" data-run-wh-id="${esc(wh.id)}">${ICO.play} ${esc(wh.name)}</button>
                </div>`
                )
                .join("")}
            </div>`
          : "";

      return `
        <div class="panel-card ${pl.enabled ? "" : "disabled-card"}">
          <div class="panel-card-head">
            <div>
              <div class="panel-card-title">
                <span>${esc(pl.name)}</span>
                ${featureBadges}
              </div>
              <div class="panel-card-desc">${esc(pl.description)}</div>
            </div>
            <input type="checkbox" class="switch" data-toggle-plugin="${esc(pl.id)}" ${pl.enabled ? "checked" : ""} />
          </div>
          ${webhooksHtml}
          <div class="card-actions">
            ${
              pl.id === "builtin-auto-approve" ||
              pl.id === "builtin-custom-theme-css" ||
              pl.id === "builtin-quota-keepalive" ||
              !pl.builtin
                ? `<button class="btn xs" data-config-plugin="${esc(pl.id)}">${ICO.sliders} 配置</button>`
                : ""
            }
            <div class="spacer"></div>
            <button class="icon-op" data-export-plugin="${esc(pl.id)}" title="导出插件 JSON">${ICO.download}</button>
            ${!pl.builtin ? `<button class="icon-op danger" data-delete-plugin="${esc(pl.id)}" title="卸载插件">${ICO.trash}</button>` : ""}
          </div>
        </div>
      `;
    })
    .join("");

  return `
    <main class="stage">
      <div class="subbar">
        <span class="subbar-title">${ICO.puzzle} Muse 插件管理</span>
        <div class="spacer"></div>
        <button class="btn sm primary" id="btn-top-install-plugin">${ICO.plus} 安装自定义插件</button>
      </div>
      <div class="stage-body">
        <div class="section-grid">${pluginCards}</div>
      </div>
    </main>
  `;
}

const MUSE_CODE_PRESETS: Array<{
  preset: MuseCodePresetKind;
  labelZh: string;
  labelEn: string;
  defaultName: string;
  baseUrl: string;
  authMode: MuseCodeAuthMode;
  defaultModel: string;
  hintZh: string;
  hintEn: string;
}> = [
  {
    preset: "magpie",
    labelZh: "本地 Magpie",
    labelEn: "Local Magpie",
    defaultName: "Magpie 本地网关",
    baseUrl: "http://127.0.0.1:3425/v1",
    authMode: "none",
    defaultModel: "",
    hintZh: "零配置对接本地 Magpie 订阅池（auth: none）",
    hintEn: "Zero-config local Magpie gateway (auth: none)",
  },
  {
    preset: "openrouter",
    labelZh: "OpenRouter",
    labelEn: "OpenRouter",
    defaultName: "OpenRouter",
    baseUrl: "https://openrouter.ai/api/v1",
    authMode: "bearer",
    defaultModel: "google/gemini-2.5-pro",
    hintZh: "一个 Key 切换 Gemini / GPT / Claude / DeepSeek",
    hintEn: "One key for Gemini / GPT / Claude / DeepSeek",
  },
  {
    preset: "gemini",
    labelZh: "Gemini 兼容接口",
    labelEn: "Gemini OpenAI-Compat",
    defaultName: "Google Gemini",
    baseUrl: "https://generativelanguage.googleapis.com/v1beta/openai",
    authMode: "bearer",
    defaultModel: "gemini-2.5-pro",
    hintZh: "直连 Google AI Studio OpenAI 兼容端点",
    hintEn: "Direct Google AI Studio OpenAI-compatible endpoint",
  },
  {
    preset: "openai",
    labelZh: "OpenAI / GPT",
    labelEn: "OpenAI / GPT",
    defaultName: "OpenAI",
    baseUrl: "https://api.openai.com/v1",
    authMode: "bearer",
    defaultModel: "gpt-4.1",
    hintZh: "直连 OpenAI 官方 API 额度",
    hintEn: "Direct OpenAI API endpoint",
  },
  {
    preset: "claude",
    labelZh: "Claude (兼容网关)",
    labelEn: "Claude (Compat Gateway)",
    defaultName: "Claude (OpenRouter)",
    baseUrl: "https://openrouter.ai/api/v1",
    authMode: "bearer",
    defaultModel: "anthropic/claude-sonnet-4",
    hintZh: "Muse Code 仅支持 OpenAI 兼容协议：请填写 OpenRouter、本地 Magpie 或支持协议转换的中转站地址（不可直连 api.anthropic.com）",
    hintEn: "Muse Code requires OpenAI-compatible endpoints: use OpenRouter, local Magpie, or a compatible relay (direct api.anthropic.com is unsupported)",
  },
  {
    preset: "deepseek",
    labelZh: "DeepSeek",
    labelEn: "DeepSeek",
    defaultName: "DeepSeek",
    baseUrl: "https://api.deepseek.com/v1",
    authMode: "bearer",
    defaultModel: "deepseek-chat",
    hintZh: "直连 DeepSeek 官方 API",
    hintEn: "Direct DeepSeek API endpoint",
  },
  {
    preset: "custom",
    labelZh: "自定义中转 / 本地",
    labelEn: "Custom Relay / Local",
    defaultName: "自定义 API",
    baseUrl: "",
    authMode: "bearer",
    defaultModel: "",
    hintZh: "任意 OpenAI 兼容中转站、CLIProxyAPI 或 Ollama",
    hintEn: "Any OpenAI-compatible relay, CLIProxyAPI, or Ollama",
  },
];

function openMuseCodeProviderModal(
  presetOrRec?: MuseCodePresetKind | MuseCodeProviderRecord
): void {
  if (presetOrRec && typeof presetOrRec === "object") {
    void openModal({
      kind: "muse_code_provider",
      editingId: presetOrRec.id,
      preset: presetOrRec.preset,
      name: presetOrRec.name,
      baseUrl: presetOrRec.baseUrl,
      apiKey: presetOrRec.apiKey || "",
      model: presetOrRec.model || "",
      authMode: presetOrRec.authMode || "bearer",
      testing: false,
      testResult: null,
      availableModels: presetOrRec.availableModels || [],
    });
    return;
  }
  const p = MUSE_CODE_PRESETS.find((x) => x.preset === (presetOrRec || "openrouter")) || MUSE_CODE_PRESETS[1];
  void openModal({
    kind: "muse_code_provider",
    editingId: null,
    preset: p.preset,
    name: p.defaultName,
    baseUrl: p.baseUrl,
    apiKey: "",
    model: p.defaultModel,
    authMode: p.authMode,
    testing: false,
    testResult: null,
    availableModels: [],
  });
}

function maskSecretInline(secret: string): string {
  const s = secret.trim();
  if (!s) return "";
  if (s.length <= 8) return "••••";
  return `${s.slice(0, 4)}••••${s.slice(-4)}`;
}

function renderSubViewNotice(): string {
  if (localToast) {
    return `<div class="notice-bar ${localToast.isError ? "error" : ""}" style="margin:0">
      <span class="notice-bar-text">${esc(localToast.text)}</span>
      <button class="notice-bar-close" id="btn-dismiss-notice" title="${bi("关闭提示", "Dismiss")}">${ICO.close}</button>
    </div>`;
  }
  if (snapshot?.notice && snapshot.notice !== dismissedSnapshotNotice) {
    return `<div class="notice-bar" style="margin:0">
      <span class="notice-bar-text">${esc(snapshot.notice)}</span>
      <button class="notice-bar-close" id="btn-dismiss-notice" title="${bi("关闭提示", "Dismiss")}">${ICO.close}</button>
    </div>`;
  }
  return "";
}

function renderMuseCodeStage(): string {
  if (!snapshot) return `<main class="stage"></main>`;
  const providers = snapshot.museCodeProviders || [];
  const st = snapshot.museCodeStatus;
  const isWin = snapshot.platform === "win32";
  const installCmd = isWin
    ? "irm https://dev.meta.ai/install.ps1 | iex"
    : "curl -fsSL https://dev.meta.ai/install.sh | bash";
  const isOfficialActive = !st?.currentBaseUrl || st.activeProviderId === "official";
  const activeProv = providers.find((p) => p.id === st?.activeProviderId) || null;
  const noticeHtml = renderSubViewNotice();

  const presetCards = MUSE_CODE_PRESETS.map(
    (p) => `
      <button class="mc-preset-card" data-mc-preset="${esc(p.preset)}" title="${esc(bi(p.hintZh, p.hintEn))}">
        <div class="mc-preset-top">
          <span class="mc-preset-name">${esc(bi(p.labelZh, p.labelEn))}</span>
          <span class="mc-preset-add">${ICO.plus}</span>
        </div>
        <div class="mc-preset-desc">${esc(bi(p.hintZh, p.hintEn))}</div>
      </button>
    `
  ).join("");

  const officialCard = `
    <div class="card mc-prov-card ${isOfficialActive ? "is-active" : ""}">
      <div class="row" style="justify-content:space-between;align-items:flex-start;gap:8px">
        <div style="min-width:0">
          <div style="font-weight:750;font-size:14px">${bi("Meta 官方默认", "Meta Official Default")}</div>
          <div class="hint-text" style="margin-top:3px;line-height:1.45">${bi("使用 Meta 官方 OAuth 登录与原生额度，不走第三方接口", "Uses native Meta OAuth login & built-in quota without third-party endpoints")}</div>
        </div>
        ${
          isOfficialActive
            ? `<span class="pill ok">${bi("当前生效", "Active")}</span>`
            : `<span class="pill">${bi("官方", "Official")}</span>`
        }
      </div>
      <div class="row" style="margin-top:auto;padding-top:12px;gap:8px;flex-wrap:wrap">
        <button class="btn sm ${isOfficialActive ? "" : "primary"}" data-mc-apply="official" ${isOfficialActive ? "disabled" : ""}>
          ${isOfficialActive ? bi("✓ 当前正在使用", "✓ Active") : bi("切回官方默认", "Switch to Official")}
        </button>
      </div>
    </div>
  `;

  const providerCards = providers
    .map((p) => {
      const active = st?.activeProviderId === p.id;
      const presetMeta = MUSE_CODE_PRESETS.find((x) => x.preset === p.preset);
      const authLabel =
        p.authMode === "none"
          ? bi("无鉴权 (none)", "No Auth (none)")
          : p.apiKey.trim()
            ? `Bearer ${maskSecretInline(p.apiKey)}`
            : bi("环境变量 META_API_KEY", "Env META_API_KEY");
      return `
        <div class="card mc-prov-card ${active ? "is-active" : ""}">
          <div class="row" style="justify-content:space-between;align-items:flex-start;gap:8px">
            <div style="min-width:0">
              <div class="row" style="gap:6px;flex-wrap:wrap">
                <span style="font-weight:750;font-size:14px">${esc(p.name)}</span>
                ${presetMeta ? `<span class="pill">${esc(bi(presetMeta.labelZh, presetMeta.labelEn))}</span>` : ""}
                ${p.lastLatencyMs ? `<span class="pill ok">${p.lastLatencyMs}ms</span>` : ""}
              </div>
              <div class="hint-text" style="margin-top:4px;word-break:break-all;font-family:var(--mono);font-size:11.5px">${esc(p.baseUrl)}</div>
            </div>
            ${active ? `<span class="pill ok">${bi("当前生效", "Active")}</span>` : ""}
          </div>
          <div class="row" style="margin-top:8px;gap:12px;flex-wrap:wrap;font-size:12px;color:var(--text-2)">
            <span><strong>${bi("模型：", "Model: ")}</strong>${esc(p.model || bi("跟随服务端默认", "Server default"))}</span>
            <span><strong>${bi("鉴权：", "Auth: ")}</strong>${esc(authLabel)}</span>
          </div>
          <div class="row" style="margin-top:auto;padding-top:12px;gap:6px;flex-wrap:wrap">
            <button class="btn sm ${active ? "" : "primary"}" data-mc-apply="${esc(p.id)}" ${active ? "disabled" : ""}>
              ${active ? bi("✓ 当前正在使用", "✓ Active") : bi("立即启用", "Activate")}
            </button>
            <button class="btn sm" data-mc-test="${esc(p.id)}">${ICO.zap} ${bi("测速/拉模型", "Test & Fetch")}</button>
            <button class="btn sm" data-mc-sync-group="${esc(p.id)}" title="${bi("一键同步到群聊室外部 Agent，可在群里直接 @ 它", "Sync to Group Chat external agents")}">${ICO.groups} ${bi("同步到群聊", "Add to Group")}</button>
            <button class="btn sm" data-mc-edit="${esc(p.id)}">${bi("编辑", "Edit")}</button>
            <button class="btn sm danger" data-mc-del="${esc(p.id)}">${bi("删除", "Delete")}</button>
          </div>
        </div>
      `;
    })
    .join("");

  const activeNameLabel = isOfficialActive
    ? bi("Meta 官方默认", "Meta Official")
    : `${activeProv ? activeProv.name : st?.currentBaseUrl || "Custom"}${st?.currentModel ? ` · ${st.currentModel}` : ""}`;

  const onboardingStrip =
    providers.length === 0
      ? `
        <div class="mc-intro-box">
          <div class="mc-intro-what">
            <span class="pill" style="background:var(--panel-bg);border-color:var(--primary-soft-border);color:var(--primary)">${bi("功能说明", "What is this?")}</span>
            <p>${bi(
              "<strong>让你的 Muse 接入任何第三方模型。</strong>Muse Code 默认只走 Meta 官方模型；在这里一键接入你自己的 <strong>Gemini / Claude / GPT / DeepSeek / OpenRouter 或本地网关</strong>，点击即热切生效（Key 不落盘、免重启终端），还能一键同步到「群聊室」协作。",
              "<strong>Connect your Muse to any third-party model.</strong> Muse Code defaults to Meta's built-in model — plug in your own <strong>Gemini, Claude, GPT, DeepSeek, OpenRouter, or local gateway</strong> in one click, hot-switch live with keys kept off disk, and sync into Group Chat."
            )}</p>
          </div>
          <div class="mc-guide">
            <div class="mc-guide-step ${st?.cliInstalled ? "done" : ""}">
              <span class="mc-step-num">${st?.cliInstalled ? "✓" : "1"}</span>
              <div>
                <strong>${bi("安装 Muse Code CLI", "Install Muse Code CLI")}</strong>
                <span>${st?.cliInstalled ? bi("已检测到本机 CLI，可直接切换模型", "CLI detected and ready") : bi("还没装？点下方「复制安装命令」到终端执行", "Click Copy Install Cmd below and run in terminal")}</span>
              </div>
            </div>
            <div class="mc-guide-step">
              <span class="mc-step-num">2</span>
              <div>
                <strong>${bi("选一个预设填入 API Key", "Pick a Preset & Add Key")}</strong>
                <span>${bi("支持 Gemini / OpenAI / Claude 网关 / DeepSeek / 本地 Magpie", "Works with Gemini, OpenAI, Claude gateways, DeepSeek & Magpie")}</span>
              </div>
            </div>
            <div class="mc-guide-step">
              <span class="mc-step-num">3</span>
              <div>
                <strong>${bi("点「立即启用」热切生效", "Click Activate to Hot-Switch")}</strong>
                <span>${bi("终端里直接跑 muse 立即用新模型，无需重启或改环境变量", "Run muse in terminal immediately — no restarts or env edits")}</span>
              </div>
            </div>
          </div>
        </div>
      `
      : "";

  return `
    <main class="stage">
      <div class="stage-body">
        <div class="centered-canvas">
          <div class="canvas-header">
            <div>
              <h1>${ICO.terminal} Muse Code · ${bi("终端编程模型热切", "CLI Model Switcher")}</h1>
              <p class="hint-text" style="margin:4px 0 0">${bi("让你的 Muse（Muse Code）一键接入任何第三方模型与本地网关，自动保留 MCP 配置，明文 Key 不落盘。", "Connect your Muse (Muse Code) to any third-party model or local gateway in one click while keeping MCP settings safe and API keys off disk.")}</p>
            </div>
            <div class="row" style="gap:8px;flex-shrink:0">
              <button class="btn sm" id="btn-mc-refresh">${ICO.refresh} ${bi("刷新", "Refresh")}</button>
              <button class="btn sm primary" id="btn-mc-add">${ICO.plus} ${bi("新增供应商", "Add Provider")}</button>
            </div>
          </div>

          ${noticeHtml}
          ${onboardingStrip}

          <div class="mc-status-grid">
            <div class="card mc-status-card">
              <div class="mc-status-head">
                <span class="mc-status-label">${bi("当前生效配置", "Active Configuration")}</span>
                <span class="pill ${st?.cliInstalled ? "ok" : ""}">
                  ${st?.cliInstalled ? bi("✓ CLI 已安装", "✓ CLI Installed") : bi("未检测到 muse CLI", "CLI Not Installed")}
                </span>
              </div>
              <div class="mc-status-value">${esc(activeNameLabel)}</div>
              <div class="hint-text mc-mono-line" title="${esc(st?.settingsPath || "~/.config/muse/settings.json")}">
                ${esc(st?.settingsPath || "~/.config/muse/settings.json")}
              </div>
              <div class="row" style="margin-top:auto;padding-top:10px;gap:6px;flex-wrap:wrap">
                ${
                  !st?.cliInstalled
                    ? `<button class="btn xs primary" id="btn-mc-copy-install" data-install-cmd="${esc(installCmd)}">${ICO.terminal} ${bi("复制安装命令", "Copy Install Cmd")}</button>`
                    : ""
                }
                <button class="btn xs" id="btn-mc-open-file">${ICO.folder} ${bi("查看配置文件", "Reveal File")}</button>
                ${
                  st?.hasBackup
                    ? `<button class="btn xs" id="btn-mc-restore-bak">${ICO.refresh} ${bi("还原备份", "Restore Backup")}</button>`
                    : ""
                }
                ${
                  !isOfficialActive
                    ? `<button class="btn xs" data-mc-apply="official">${bi("恢复官方默认", "Reset Official")}</button>`
                    : ""
                }
              </div>
            </div>

            <div class="card mc-status-card">
              <div class="mc-status-head">
                <span class="mc-status-label">${bi("本机热切代理", "Local Hot-Switch Proxy")}</span>
                <span class="pill ${st?.proxy?.running ? "ok" : ""}">
                  ${
                    st?.proxy?.enabled
                      ? st.proxy.running
                        ? bi("● 运行中", "● Running")
                        : bi("启动中…", "Starting…")
                      : bi("直连模式", "Direct Mode")
                  }
                </span>
              </div>
              <div class="mc-status-value" style="font-family:var(--mono);font-size:13.5px">
                ${st?.proxy?.enabled ? esc(st.proxy.baseUrl || "http://127.0.0.1:18421/v1") : bi("已关闭（API Key 写入配置文件）", "Off (Writes key to settings.json)")}
              </div>
              <div class="hint-text" style="font-size:12px;line-height:1.45">
                ${bi(
                  "推荐开启：明文 API Key 不落盘、切模型免重启终端，并自动统计精确 Token。",
                  "Recommended: keeps API keys off disk, hot-switches without terminal restarts, and tracks exact tokens."
                )}
                ${st?.proxy?.requestsHandled ? ` · ${bi("已转发", "Forwarded")} ${st.proxy.requestsHandled} ${bi("次", "reqs")}` : ""}
                ${st?.proxy?.lastError ? `<div style="color:var(--danger);margin-top:4px">${esc(st.proxy.lastError)}</div>` : ""}
              </div>
              <div class="row" style="margin-top:auto;padding-top:10px;gap:6px;flex-wrap:wrap">
                <button class="btn xs ${st?.proxy?.enabled ? "" : "primary"}" id="btn-mc-toggle-proxy">
                  ${st?.proxy?.enabled ? bi("切回直连模式", "Switch to Direct") : bi("开启热切代理", "Enable Proxy")}
                </button>
                <button class="btn xs" id="btn-mc-open-usage">${ICO.chart} ${bi("查看用量统计", "Usage Stats")}</button>
              </div>
            </div>
          </div>

          <div class="mc-block">
            <div class="mc-block-head">
              <h2>${bi("我的供应商", "My Providers")}</h2>
              <span class="pill">${providers.length + 1} ${bi("个可用", "available")}</span>
            </div>
            <div class="section-grid">
              ${officialCard}
              ${
                providers.length > 0
                  ? providerCards
                  : `<button class="mc-empty-add-card" data-mc-preset="openrouter">
                      ${ICO.plus}
                      <strong>${bi("添加你的第一个第三方供应商", "Add Your First Custom Provider")}</strong>
                      <span>${bi("支持 OpenRouter、Gemini、OpenAI、Claude 兼容网关、DeepSeek 或本地 Magpie", "Connect OpenRouter, Gemini, OpenAI, Claude gateways, DeepSeek, or local Magpie")}</span>
                    </button>`
              }
            </div>
          </div>

          <div class="mc-block">
            <div class="mc-block-head">
              <h2>${bi("一键添加常用预设", "Quick-Add Presets")}</h2>
              <span class="hint-text" style="font-size:12px">${bi("点击任意平台自动填好接口地址与默认模型", "Click any provider to pre-fill endpoint & model")}</span>
            </div>
            <div class="mc-preset-grid">${presetCards}</div>
          </div>
        </div>
      </div>
    </main>
  `;
}

function formatHourAxisLabel(ms: number): string {
  const d = new Date(ms);
  const h = d.getHours();
  if (resolveLang(languagePref) === "en-US") {
    if (h === 0) return "12 AM";
    if (h < 12) return `${h} AM`;
    if (h === 12) return "12 PM";
    return `${h - 12} PM`;
  }
  if (h === 0) return "凌晨0时";
  if (h < 6) return `凌晨${h}时`;
  if (h < 12) return `上午${h}时`;
  if (h === 12) return "中午12时";
  if (h < 18) return `下午${h - 12}时`;
  return `晚上${h - 12}时`;
}

function niceChartMax(rawMax: number): number {
  if (rawMax <= 0) return 100;
  const exp = Math.pow(10, Math.floor(Math.log10(rawMax)));
  const frac = rawMax / exp;
  let nice = 10;
  if (frac <= 1.2) nice = 1.2;
  else if (frac <= 1.5) nice = 1.5;
  else if (frac <= 2) nice = 2;
  else if (frac <= 3) nice = 3;
  else if (frac <= 5) nice = 5;
  else if (frac <= 6) nice = 6;
  else if (frac <= 8) nice = 8;
  return Math.max(10, Math.ceil(nice * exp));
}

/** Monotone cubic spline (Fritsch-Carlson) so smooth curves never undershoot below y=0. */
function buildMonotonePath(pts: Array<{ x: number; y: number }>, baseY: number): { line: string; area: string } {
  if (pts.length === 0) return { line: "", area: "" };
  if (pts.length === 1) {
    const p = pts[0];
    return {
      line: `M ${p.x.toFixed(1)} ${p.y.toFixed(1)}`,
      area: `M ${p.x.toFixed(1)} ${baseY.toFixed(1)} L ${p.x.toFixed(1)} ${p.y.toFixed(1)} L ${p.x.toFixed(1)} ${baseY.toFixed(1)} Z`,
    };
  }
  const n = pts.length;
  const dx: number[] = [];
  const dy: number[] = [];
  const m: number[] = [];
  for (let i = 0; i < n - 1; i++) {
    dx.push(pts[i + 1].x - pts[i].x || 1);
    dy.push(pts[i + 1].y - pts[i].y);
    m.push(dy[i] / dx[i]);
  }
  const t: number[] = new Array(n).fill(0);
  t[0] = m[0];
  t[n - 1] = m[n - 2];
  for (let i = 1; i < n - 1; i++) {
    if (m[i - 1] * m[i] <= 0) {
      t[i] = 0;
    } else {
      const w1 = 2 * dx[i] + dx[i - 1];
      const w2 = dx[i] + 2 * dx[i - 1];
      t[i] = (w1 + w2) / (w1 / m[i - 1] + w2 / m[i]);
    }
  }
  let line = `M ${pts[0].x.toFixed(1)} ${pts[0].y.toFixed(1)}`;
  for (let i = 0; i < n - 1; i++) {
    const p0 = pts[i];
    const p1 = pts[i + 1];
    const h = dx[i] / 3;
    const c1x = p0.x + h;
    const c1y = Math.min(baseY, p0.y + t[i] * h);
    const c2x = p1.x - h;
    const c2y = Math.min(baseY, p1.y - t[i + 1] * h);
    line += ` C ${c1x.toFixed(1)} ${c1y.toFixed(1)}, ${c2x.toFixed(1)} ${c2y.toFixed(1)}, ${p1.x.toFixed(1)} ${p1.y.toFixed(1)}`;
  }
  const last = pts[n - 1];
  const area = `${line} L ${last.x.toFixed(1)} ${baseY.toFixed(1)} L ${pts[0].x.toFixed(1)} ${baseY.toFixed(1)} Z`;
  return { line, area };
}

function renderSmoothUsageChart(
  points: Array<{
    axisLabel: string;
    tooltip: string;
    museTokens: number;
    byokTokens: number;
  }>,
  tickIndices: number[]
): string {
  const W = 540;
  const H = 186;
  const padL = 44;
  const padR = 14;
  const padT = 14;
  const padB = 28;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;
  const baseY = padT + plotH;

  const rawMax = Math.max(0, ...points.map((p) => Math.max(p.museTokens, p.byokTokens)));
  const maxY = niceChartMax(rawMax);
  const count = points.length;
  const xFor = (i: number) => (count <= 1 ? padL + plotW / 2 : padL + (i / (count - 1)) * plotW);
  const yFor = (v: number) => baseY - Math.max(0, Math.min(1, v / maxY)) * plotH;

  const musePts = points.map((p, i) => ({ x: xFor(i), y: yFor(p.museTokens) }));
  const byokPts = points.map((p, i) => ({ x: xFor(i), y: yFor(p.byokTokens) }));
  const hasMuse = points.some((p) => p.museTokens > 0);
  const hasByok = points.some((p) => p.byokTokens > 0);

  const musePath = buildMonotonePath(musePts, baseY);
  const byokPath = buildMonotonePath(byokPts, baseY);

  const yTicks = [0, Math.round(maxY / 2), maxY];
  const gridLines = yTicks
    .map((val) => {
      const y = yFor(val);
      return `
        <line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}" class="${val === 0 ? "usage-axis-base" : "usage-grid-line"}" />
        <text x="${padL - 8}" y="${(y + 3.5).toFixed(1)}" text-anchor="end" class="usage-axis-label">${esc(formatCompactTokens(val))}</text>
      `;
    })
    .join("");

  const xLabels = tickIndices
    .filter((idx) => idx >= 0 && idx < count)
    .map((idx, pos, arr) => {
      const anchor = pos === 0 ? "start" : pos === arr.length - 1 ? "end" : "middle";
      return `<text x="${xFor(idx).toFixed(1)}" y="${H - 6}" text-anchor="${anchor}" class="usage-axis-label">${esc(points[idx].axisLabel)}</text>`;
    })
    .join("");

  const bandW = count > 1 ? plotW / (count - 1) : plotW;
  const hitZones = points
    .map((p, i) => {
      const cx = xFor(i);
      const rx = Math.max(padL, cx - bandW / 2);
      const rw = Math.min(W - padR - rx, i === 0 || i === count - 1 ? bandW / 2 + 2 : bandW);
      const peakVal = Math.max(p.museTokens, p.byokTokens);
      const dotY = yFor(peakVal);
      return `
        <g class="usage-hit-band">
          <title>${esc(p.tooltip)}</title>
          <rect x="${rx.toFixed(1)}" y="${padT}" width="${Math.max(4, rw).toFixed(1)}" height="${plotH}" fill="transparent" />
          <line x1="${cx.toFixed(1)}" y1="${padT}" x2="${cx.toFixed(1)}" y2="${baseY}" class="usage-hover-guide" />
          ${peakVal > 0 ? `<circle cx="${cx.toFixed(1)}" cy="${dotY.toFixed(1)}" r="3.6" class="usage-hover-dot" />` : ""}
        </g>
      `;
    })
    .join("");

  return `
    <svg class="usage-area-svg" viewBox="0 0 ${W} ${H}" preserveAspectRatio="xMidYMid meet" role="img" aria-label="Token trend chart">
      <defs>
        <linearGradient id="usageGradMuse" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="#6366f1" stop-opacity="0.26" />
          <stop offset="100%" stop-color="#6366f1" stop-opacity="0.01" />
        </linearGradient>
        <linearGradient id="usageGradByok" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="#10b981" stop-opacity="0.26" />
          <stop offset="100%" stop-color="#10b981" stop-opacity="0.01" />
        </linearGradient>
      </defs>
      ${gridLines}
      ${
        hasMuse
          ? `<path d="${musePath.area}" fill="url(#usageGradMuse)" />
             <path d="${musePath.line}" fill="none" stroke="#6366f1" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />`
          : ""
      }
      ${
        hasByok
          ? `<path d="${byokPath.area}" fill="url(#usageGradByok)" />
             <path d="${byokPath.line}" fill="none" stroke="#10b981" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" />`
          : ""
      }
      ${
        !hasMuse && !hasByok
          ? `<line x1="${padL}" y1="${baseY}" x2="${W - padR}" y2="${baseY}" stroke="#6366f1" stroke-width="1.5" stroke-opacity="0.35" />`
          : ""
      }
      ${xLabels}
      ${hitZones}
    </svg>
  `;
}

/** P1 quota dashboard: all accounts' weekly usage/reset on one screen. */
function renderQuotaDashboard(): string {
  if (!snapshot) return "";
  const threshold = snapshot.settings.quotaAvoidThresholdPercent || 90;
  const now = Date.now();
  const cards = snapshot.accounts
    .map((acc) => {
      const d = acc.quotaDetail;
      const ev = evaluateAccountQuota(acc);
      const used = d?.planUsedPercent ?? ev.effectiveUsedPercent;
      const avoid = shouldAvoidQuota(acc, threshold);
      const stale = quotaStaleness(acc.lastSyncedAtMs, now);
      const staleCls =
        stale.level === "very_stale" || stale.level === "unknown"
          ? "danger"
          : stale.level === "stale"
            ? "warn"
            : "muted";
      const barColor = ev.depleted || used >= threshold ? "#c0392b" : used >= 70 ? "#e67e22" : "#27ae60";
      return `
        <div class="quota-dash-card">
          <div class="row" style="justify-content:space-between;align-items:center">
            <strong>${esc(acc.alias)}</strong>
            ${ev.depleted
              ? `<span class="badge danger">${bi("额度耗尽", "Depleted")}</span>`
              : avoid
                ? `<span class="badge warn">${bi(`派活避开（≥${threshold}%）`, `Avoided (≥${threshold}%)`)}</span>`
                : `<span class="badge ok">${bi("可派活", "Assignable")}</span>`}
          </div>
          <div class="quota-dash-pct" style="color:${barColor}">${d ? `${used}%` : bi("未知", "Unknown")}</div>
          <div class="usage-mini-track"><div style="width:${Math.max(0, Math.min(100, used))}%;height:100%;background:${barColor};border-radius:4px"></div></div>
          <div class="hint-text">${esc(d?.planLabel || "")} ${esc(d?.planValue || acc.quotaText || "")}</div>
          ${d?.planSubtext ? `<div class="hint-text">${esc(d.planSubtext)}</div>` : ""}
          ${d?.extraValue ? `<div class="hint-text">${esc(d.extraLabel || "")} ${esc(d.extraValue)}${d.extraSubtext ? ` · ${esc(d.extraSubtext)}` : ""}</div>` : ""}
          <div><span class="badge ${staleCls}">${esc(stale.label)}</span>
          ${acc.authState === "logged_out" ? `<span class="badge danger">${bi("未登录", "Logged out")}</span>` : ""}</div>
        </div>`;
    })
    .join("");
  return `
    <div class="card" style="margin-bottom:14px">
      <div class="row" style="justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px">
        <strong>${bi("六账号额度看板", "Account Quota Dashboard")}</strong>
        <label class="hint-text">${bi("派活避开阈值（周用量 ≥）", "Avoid threshold (weekly used ≥)")}
          <input type="number" id="quota-avoid-threshold" min="1" max="100" step="1" style="width:60px" value="${threshold}" /> %
        </label>
      </div>
      <div class="quota-dash-grid">${cards || `<div class="hint-text">${bi("暂无账号", "No accounts")}</div>`}</div>
    </div>`;
}

function renderUsageStage(): string {
  if (!snapshot) return `<main class="stage"></main>`;
  const summary = aggregateUsageLedger(snapshot.usageLedger, usageRange);
  const accMap = new Map(snapshot.accounts.map((a) => [a.id, a]));
  const noticeHtml = renderSubViewNotice();
  const is24h = usageRange === "24h" || usageRange === "today";

  const ranges: Array<{ id: UsageRange; zh: string; en: string }> = [
    { id: "24h", zh: "过去 24 小时", en: "24 Hours" },
    { id: "7d", zh: "7 天", en: "7 Days" },
    { id: "30d", zh: "30 天", en: "30 Days" },
    { id: "all", zh: "全部", en: "All Time" },
  ];
  const rangeBtns = ranges
    .map(
      (r) =>
        `<button class="btn xs ${usageRange === r.id || (usageRange === "today" && r.id === "24h") ? "primary" : ""}" data-usage-range="${r.id}">${bi(r.zh, r.en)}</button>`
    )
    .join("");

  const grandTotal = summary.museEstimatedTotalTokens + summary.byokTotalTokens;
  const museShare = grandTotal > 0 ? Math.round((summary.museEstimatedTotalTokens / grandTotal) * 1000) / 10 : 0;
  const byokShare = grandTotal > 0 ? Math.round((summary.byokTotalTokens / grandTotal) * 1000) / 10 : 0;

  let chartHtml = "";
  if (is24h) {
    const pts = summary.hourlySeries.map((h) => {
      const endD = new Date(h.hourStartMs + 3_600_000);
      const endLabel = `${String(endD.getHours()).padStart(2, "0")}:${String(endD.getMinutes()).padStart(2, "0")}`;
      const span = `${h.label}–${endLabel}`;
      return {
        axisLabel: formatHourAxisLabel(h.hourStartMs),
        tooltip: `${span} · Muse ≈ ${formatCompactTokens(h.museEstimatedTokens)} (${h.museTurns}${bi("轮", "t")}) · BYOK ${formatCompactTokens(h.byokTokens)} (${h.byokRequests}${bi("次", " req")})`,
        museTokens: h.museEstimatedTokens,
        byokTokens: h.byokTokens,
      };
    });
    chartHtml = renderSmoothUsageChart(pts, [0, 6, 12, 18, 23]);
  } else {
    const days = summary.dailySeries.slice(-30);
    if (days.length >= 2) {
      const pts = days.map((d) => ({
        axisLabel: d.date.slice(5),
        tooltip: `${d.date} · Muse ≈ ${formatCompactTokens(d.museEstimatedTokens)} (${d.museTurns}${bi("轮", "t")}) · BYOK ${formatCompactTokens(d.byokTokens)} (${d.byokRequests}${bi("次", " req")})`,
        museTokens: d.museEstimatedTokens,
        byokTokens: d.byokTokens,
      }));
      const mid = Math.floor((pts.length - 1) / 2);
      chartHtml = renderSmoothUsageChart(pts, [0, mid, pts.length - 1]);
    } else if (days.length === 1) {
      const d = days[0];
      const pts = [
        { axisLabel: "", tooltip: "", museTokens: 0, byokTokens: 0 },
        {
          axisLabel: d.date.slice(5),
          tooltip: `${d.date} · Muse ≈ ${formatCompactTokens(d.museEstimatedTokens)} · BYOK ${formatCompactTokens(d.byokTokens)}`,
          museTokens: d.museEstimatedTokens,
          byokTokens: d.byokTokens,
        },
        { axisLabel: "", tooltip: "", museTokens: 0, byokTokens: 0 },
      ];
      chartHtml = renderSmoothUsageChart(pts, [1]);
    } else {
      chartHtml = `<div class="hint-text" style="padding:48px 0;text-align:center">${bi("当前时间范围内暂无用量记录", "No usage recorded in this period yet")}</div>`;
    }
  }

  // Proportional token-type bar (Muse In / Muse Out / BYOK In / BYOK Out)
  const typeParts = [
    { label: bi("Muse 输入", "Muse In"), value: summary.museEstimatedInputTokens, color: "#6366f1" },
    { label: bi("Muse 输出", "Muse Out"), value: summary.museEstimatedOutputTokens, color: "#a5b4fc" },
    { label: bi("BYOK 输入", "BYOK In"), value: summary.byokInputTokens, color: "#10b981" },
    { label: bi("BYOK 输出", "BYOK Out"), value: summary.byokOutputTokens, color: "#6ee7b7" },
  ];
  const typeBarHtml =
    grandTotal > 0
      ? typeParts
          .filter((p) => p.value > 0)
          .map((p) => {
            const pct = Math.max(1.5, (p.value / grandTotal) * 100);
            return `<div style="width:${pct.toFixed(2)}%;background:${p.color}" title="${esc(p.label)}: ${formatCompactTokens(p.value)}"></div>`;
          })
          .join("")
      : `<div style="width:100%;background:var(--border)"></div>`;

  const maxMuseTok = Math.max(1, ...summary.museRows.map((r) => r.estimatedTotalTokens));
  const museRowsHtml =
    summary.museRows.length > 0
      ? summary.museRows
          .map((row, idx) => {
            const acc = accMap.get(row.accountId);
            const curQuota = acc?.quotaDetail?.planValue || acc?.quotaText || "";
            const usedPct = acc?.quotaDetail?.planUsedPercent ?? null;
            const sharePct = grandTotal > 0 ? ((row.estimatedTotalTokens / grandTotal) * 100).toFixed(1) : "0.0";
            const barW = Math.max(3, Math.round((row.estimatedTotalTokens / maxMuseTok) * 100));
            return `
              <div class="usage-detail-row">
                <div class="usage-detail-rank">${idx + 1}</div>
                <div style="min-width:160px;flex:1">
                  <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
                    <strong style="font-size:13.5px">${esc(acc?.alias || row.alias)}</strong>
                    <span class="hint-text" style="font-size:11.5px">
                      ${curQuota ? esc(curQuota) : bi("站内账号", "Muse Account")}${usedPct !== null ? ` (${usedPct}%)` : ""}
                    </span>
                  </div>
                  <div class="usage-mini-track"><div class="usage-mini-fill muse" style="width:${barW}%"></div></div>
                </div>
                <div class="row" style="gap:16px;align-items:center;flex-wrap:wrap;font-size:12.5px">
                  <div style="text-align:right">
                    <div class="hint-text" style="font-size:11px">${bi("额度增量", "Quota Δ")}</div>
                    <strong style="font-family:var(--mono)">${row.quotaDeltaPercent > 0 ? `+${row.quotaDeltaPercent}%` : "0%"}</strong>
                  </div>
                  <div style="text-align:right">
                    <div class="hint-text" style="font-size:11px">${bi("对话轮次", "Turns")}</div>
                    <strong style="font-family:var(--mono)">${row.turns}</strong>
                  </div>
                  <div style="text-align:right;min-width:44px">
                    <div class="hint-text" style="font-size:11px">${bi("占比", "Share")}</div>
                    <span style="font-family:var(--mono)">${sharePct}%</span>
                  </div>
                  <div style="text-align:right;min-width:124px">
                    <div class="hint-text" style="font-size:11px">${bi("估算 Token", "Est. Tokens")}</div>
                    <strong style="font-family:var(--mono)">≈ ${formatCompactTokens(row.estimatedTotalTokens)}</strong>
                    <span class="hint-text" style="font-family:var(--mono);font-size:11px"> (${formatCompactTokens(row.estimatedInputTokens)}/${formatCompactTokens(row.estimatedOutputTokens)})</span>
                  </div>
                </div>
              </div>
            `;
          })
          .join("")
      : `<div class="hint-text" style="padding:14px 0">${bi("暂无 Muse 站内用量记录。在工作台对话、群聊室或额度变化时会自动记录。", "No Muse account usage recorded yet. Chatting, group turns, and quota updates are tracked automatically.")}</div>`;

  const maxByokTok = Math.max(1, ...summary.byokRows.map((r) => r.totalTokens));
  const byokRowsHtml =
    summary.byokRows.length > 0
      ? summary.byokRows
          .map((row, idx) => {
            const accBadge =
              row.exactRequests === row.requests
                ? `<span class="pill ok">${bi("精确", "Exact")}</span>`
                : row.exactRequests > 0
                  ? `<span class="pill">${bi("混合", "Mixed")}</span>`
                  : `<span class="pill">${bi("估算", "Est.")}</span>`;
            const srcBadge =
              row.source === "muse_code"
                ? `<span class="pill">Muse Code</span>`
                : `<span class="pill">${bi("群聊室", "Group Chat")}</span>`;
            const sharePct = grandTotal > 0 ? ((row.totalTokens / grandTotal) * 100).toFixed(1) : "0.0";
            const barW = Math.max(3, Math.round((row.totalTokens / maxByokTok) * 100));
            return `
              <div class="usage-detail-row">
                <div class="usage-detail-rank">${idx + 1}</div>
                <div style="min-width:180px;flex:1">
                  <div class="row" style="gap:6px;align-items:center;flex-wrap:wrap">
                    <strong style="font-size:13.5px">${esc(row.providerName)}</strong>
                    <span class="hint-text" style="font-family:var(--mono);font-size:11.5px">${esc(row.model)}</span>
                    ${srcBadge}
                    ${accBadge}
                  </div>
                  <div class="usage-mini-track"><div class="usage-mini-fill byok" style="width:${barW}%"></div></div>
                </div>
                <div class="row" style="gap:16px;align-items:center;flex-wrap:wrap;font-size:12.5px">
                  <div style="text-align:right">
                    <div class="hint-text" style="font-size:11px">${bi("请求数", "Requests")}</div>
                    <strong style="font-family:var(--mono)">${row.requests}</strong>
                  </div>
                  <div style="text-align:right">
                    <div class="hint-text" style="font-size:11px">${bi("输入 / 输出", "In / Out")}</div>
                    <span style="font-family:var(--mono)">${formatCompactTokens(row.inputTokens)} / ${formatCompactTokens(row.outputTokens)}</span>
                  </div>
                  <div style="text-align:right;min-width:44px">
                    <div class="hint-text" style="font-size:11px">${bi("占比", "Share")}</div>
                    <span style="font-family:var(--mono)">${sharePct}%</span>
                  </div>
                  <div style="text-align:right;min-width:78px">
                    <div class="hint-text" style="font-size:11px">${bi("总 Token", "Total")}</div>
                    <strong style="font-family:var(--mono);color:var(--accent)">${formatCompactTokens(row.totalTokens)}</strong>
                  </div>
                </div>
              </div>
            `;
          })
          .join("")
      : `<div class="hint-text" style="padding:14px 0">${bi("暂无站外 BYOK 用量记录。开启 Muse Code 本机回环代理或在群聊室调用外部 API 后会自动统计精确 Token。", "No external BYOK usage yet. Enable the Muse Code loopback proxy or use Group Chat API agents to track exact tokens.")}</div>`;

  // Time breakdown table (Hourly when in 24h mode, Daily when in 7d/30d/all)
  let timeRowsHtml = "";
  if (is24h) {
    const activeHours = summary.hourlySeries
      .slice()
      .reverse()
      .filter((h) => h.totalTokens > 0 || h.museTurns > 0 || h.byokRequests > 0 || h.museQuotaDeltaPercent > 0);
    const maxHourTok = Math.max(1, ...activeHours.map((h) => h.totalTokens));
    timeRowsHtml =
      activeHours.length > 0
        ? activeHours
            .map((h, idx) => {
              const d = new Date(h.hourStartMs);
              const endD = new Date(h.hourStartMs + 3_600_000);
              const dateTag = `${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
              const endLabel = `${String(endD.getHours()).padStart(2, "0")}:${String(endD.getMinutes()).padStart(2, "0")}`;
              const span = `${dateTag} ${h.label}–${endLabel}`;
              const sharePct = grandTotal > 0 ? ((h.totalTokens / grandTotal) * 100).toFixed(1) : "0.0";
              const barW = Math.max(3, Math.round((h.totalTokens / maxHourTok) * 100));
              return `
                <div class="usage-detail-row">
                  <div class="usage-detail-rank">${idx + 1}</div>
                  <div style="min-width:165px;flex:1">
                    <div class="row" style="gap:8px;align-items:center">
                      <strong style="font-family:var(--mono);font-size:13px">${esc(span)}</strong>
                      <span class="hint-text" style="font-size:11.5px">${esc(formatHourAxisLabel(h.hourStartMs))}</span>
                    </div>
                    <div class="usage-mini-track"><div class="usage-mini-fill muse" style="width:${barW}%"></div></div>
                  </div>
                  <div class="row" style="gap:16px;align-items:center;flex-wrap:wrap;font-size:12.5px">
                    <div style="text-align:right">
                      <div class="hint-text" style="font-size:11px">${bi("轮次 / 请求", "Turns / Reqs")}</div>
                      <strong style="font-family:var(--mono)">${h.museTurns} / ${h.byokRequests}</strong>
                    </div>
                    <div style="text-align:right">
                      <div class="hint-text" style="font-size:11px">${bi("额度增量", "Quota Δ")}</div>
                      <strong style="font-family:var(--mono)">${h.museQuotaDeltaPercent > 0 ? `+${h.museQuotaDeltaPercent}%` : "0%"}</strong>
                    </div>
                    <div style="text-align:right;min-width:44px">
                      <div class="hint-text" style="font-size:11px">${bi("占比", "Share")}</div>
                      <span style="font-family:var(--mono)">${sharePct}%</span>
                    </div>
                    <div style="text-align:right;min-width:110px">
                      <div class="hint-text" style="font-size:11px">${bi("总 Token", "Total")}</div>
                      <strong style="font-family:var(--mono)">${formatCompactTokens(h.totalTokens)}</strong>
                      <span class="hint-text" style="font-family:var(--mono);font-size:11px"> (${formatCompactTokens(h.museInputTokens + h.byokInputTokens)}/${formatCompactTokens(h.museOutputTokens + h.byokOutputTokens)})</span>
                    </div>
                  </div>
                </div>
              `;
            })
            .join("")
        : `<div class="hint-text" style="padding:16px 0;text-align:center">${
            summary.hourlyFallbackUsed
              ? bi("当前仅含升级前的当日汇总记录，新产生的对话与 BYOK 请求将自动按小时细分展示。", "Only pre-upgrade daily totals exist so far; new conversations and BYOK requests will be tracked hourly.")
              : bi("过去 24 小时暂无活跃小时记录。", "No hourly activity recorded in the last 24 hours yet.")
          }</div>`;
  } else {
    const revDays = summary.dailySeries.slice().reverse();
    const maxDayTok = Math.max(1, ...revDays.map((d) => d.museEstimatedTokens + d.byokTokens));
    timeRowsHtml =
      revDays.length > 0
        ? revDays
            .map((d, idx) => {
              const tot = d.museEstimatedTokens + d.byokTokens;
              const sharePct = grandTotal > 0 ? ((tot / grandTotal) * 100).toFixed(1) : "0.0";
              const barW = Math.max(3, Math.round((tot / maxDayTok) * 100));
              return `
                <div class="usage-detail-row">
                  <div class="usage-detail-rank">${idx + 1}</div>
                  <div style="min-width:150px;flex:1">
                    <strong style="font-family:var(--mono);font-size:13px">${esc(d.date)}</strong>
                    <div class="usage-mini-track"><div class="usage-mini-fill muse" style="width:${barW}%"></div></div>
                  </div>
                  <div class="row" style="gap:16px;align-items:center;flex-wrap:wrap;font-size:12.5px">
                    <div style="text-align:right">
                      <div class="hint-text" style="font-size:11px">${bi("对话 / 请求", "Turns / Reqs")}</div>
                      <strong style="font-family:var(--mono)">${d.museTurns} / ${d.byokRequests}</strong>
                    </div>
                    <div style="text-align:right">
                      <div class="hint-text" style="font-size:11px">${bi("Muse 估算", "Muse Est.")}</div>
                      <span style="font-family:var(--mono)">≈ ${formatCompactTokens(d.museEstimatedTokens)}</span>
                    </div>
                    <div style="text-align:right">
                      <div class="hint-text" style="font-size:11px">BYOK</div>
                      <span style="font-family:var(--mono)">${formatCompactTokens(d.byokTokens)}</span>
                    </div>
                    <div style="text-align:right;min-width:44px">
                      <div class="hint-text" style="font-size:11px">${bi("占比", "Share")}</div>
                      <span style="font-family:var(--mono)">${sharePct}%</span>
                    </div>
                    <div style="text-align:right;min-width:78px">
                      <div class="hint-text" style="font-size:11px">${bi("总 Token", "Total")}</div>
                      <strong style="font-family:var(--mono)">${formatCompactTokens(tot)}</strong>
                    </div>
                  </div>
                </div>
              `;
            })
            .join("")
        : `<div class="hint-text" style="padding:16px 0;text-align:center">${bi("当前时间范围内暂无用量记录。", "No usage recorded in this period yet.")}</div>`;
  }

  return `
    <main class="stage">
      <div class="stage-body">
        <div class="centered-canvas">
          <div class="canvas-header">
            <div>
              <h1>${ICO.chart} ${bi("用量统计看板", "Usage & Token Analytics")}</h1>
              <p class="hint-text" style="margin:4px 0 0">${bi("按小时或按天查看多账号 Muse 额度消耗、对话轮次以及 Muse Code / 群聊室的精确 BYOK Token。", "Track hourly and daily Muse account turns & quota alongside exact BYOK API tokens.")}</p>
            </div>
          </div>

          <div class="usage-toolbar">
            <div class="usage-range-seg">${rangeBtns}</div>
            <div class="row" style="gap:6px;flex-wrap:wrap">
              <button class="btn xs" id="btn-usage-copy-csv">${ICO.download} ${bi("复制 CSV", "Copy CSV")}</button>
              <button class="btn xs" id="btn-usage-copy-json">${ICO.copy} ${bi("复制 JSON", "Copy JSON")}</button>
              <button class="btn xs danger" id="btn-usage-reset">${bi("清空统计", "Reset")}</button>
            </div>
          </div>

          ${noticeHtml}

          ${renderQuotaDashboard()}

          <div class="card usage-hero-card">
            <div class="usage-hero-left">
              <div class="usage-hero-total">${formatCompactTokens(grandTotal)}</div>
              <div class="hint-text" style="font-size:12px;margin-top:2px">
                ${summary.museTotalTurns} ${bi("轮站内对话", "Muse turns")} · ${summary.byokTotalRequests} ${bi("次 BYOK 请求", "BYOK reqs")}
              </div>
              <div class="usage-source-list">
                <div class="usage-source-item">
                  <div class="usage-source-head">
                    <span class="usage-dot muse"></span>
                    <strong>${bi("Muse 站内（估算）", "Muse Web (Est.)")}</strong>
                    <span class="usage-source-val">≈ ${formatCompactTokens(summary.museEstimatedTotalTokens)}</span>
                  </div>
                  <div class="hint-text" style="font-size:11.5px;padding-left:16px">
                    ${bi(`占 Token 的 ${museShare}% · ${summary.museRows.length} 个账号 · 额度增量 +${summary.museTotalQuotaDeltaPercent}%`, `${museShare}% of tokens · ${summary.museRows.length} accounts · Quota +${summary.museTotalQuotaDeltaPercent}%`)}
                  </div>
                </div>
                <div class="usage-source-item">
                  <div class="usage-source-head">
                    <span class="usage-dot byok"></span>
                    <strong>${bi("站外 BYOK", "External BYOK")}</strong>
                    <span class="usage-source-val">${formatCompactTokens(summary.byokTotalTokens)}</span>
                  </div>
                  <div class="hint-text" style="font-size:11.5px;padding-left:16px">
                    ${bi(`占 Token 的 ${byokShare}% · ${summary.byokExactRequests}/${summary.byokTotalRequests} 次精确`, `${byokShare}% of tokens · ${summary.byokExactRequests}/${summary.byokTotalRequests} exact`)}
                  </div>
                </div>
              </div>
            </div>
            <div class="usage-hero-chart">
              <div class="row" style="justify-content:space-between;align-items:center;margin-bottom:6px;gap:8px;flex-wrap:wrap">
                <div style="font-weight:650;font-size:13px">
                  ${is24h ? bi("每小时处理的 Token（过去 24 小时）", "Hourly Tokens (Last 24 Hours)") : bi("每日处理的 Token 趋势", "Daily Token Trend")}
                </div>
                <div class="row" style="gap:10px;font-size:11px;color:var(--text-muted)">
                  <span><span class="usage-dot muse" style="display:inline-block;margin-right:4px"></span>${bi("Muse 估算", "Muse Est.")}</span>
                  <span><span class="usage-dot byok" style="display:inline-block;margin-right:4px"></span>BYOK</span>
                </div>
              </div>
              ${chartHtml}
              ${
                summary.hourlyFallbackUsed
                  ? `<div class="hint-text" style="font-size:11px;margin-top:4px">${bi("当前显示升级前的今日累计数据；接下来新产生的对话与 API 请求将按小时实时绘制曲线。", "Showing today's pre-upgrade total; new activity will populate the hourly curve automatically.")}</div>`
                  : ""
              }
            </div>
          </div>

          <div class="card">
            <div class="usage-kpi-strip">
              <div>
                <div class="hint-text" style="font-size:11.5px">${bi("总处理 Token", "Total Tokens")}</div>
                <div class="usage-kpi-val">${formatCompactTokens(grandTotal)}</div>
              </div>
              <div>
                <div class="hint-text" style="font-size:11.5px">${bi("Muse 估算输入", "Muse Est. In")}</div>
                <div class="usage-kpi-val">${formatCompactTokens(summary.museEstimatedInputTokens)}</div>
              </div>
              <div>
                <div class="hint-text" style="font-size:11.5px">${bi("Muse 估算输出", "Muse Est. Out")}</div>
                <div class="usage-kpi-val">${formatCompactTokens(summary.museEstimatedOutputTokens)}</div>
              </div>
              <div>
                <div class="hint-text" style="font-size:11.5px">${bi("BYOK 输入 / 输出", "BYOK In / Out")}</div>
                <div class="usage-kpi-val">${formatCompactTokens(summary.byokInputTokens)} / ${formatCompactTokens(summary.byokOutputTokens)}</div>
              </div>
              <div>
                <div class="hint-text" style="font-size:11.5px">${bi("Muse 额度增量", "Quota Delta")}</div>
                <div class="usage-kpi-val">+${summary.museTotalQuotaDeltaPercent}%</div>
              </div>
            </div>
            <div style="margin-top:14px">
              <div class="hint-text" style="font-size:11.5px;margin-bottom:6px">${bi("按类型统计的 Token", "Tokens by Type")}</div>
              <div class="usage-type-bar">${typeBarHtml}</div>
              <div class="row" style="gap:14px;flex-wrap:wrap;margin-top:8px;font-size:11.5px;color:var(--text-muted)">
                ${typeParts
                  .map(
                    (p) =>
                      `<span><span style="display:inline-block;width:8px;height:8px;border-radius:2px;background:${p.color};margin-right:5px"></span>${esc(p.label)} <strong style="color:var(--text-main);font-family:var(--mono)">${formatCompactTokens(p.value)}</strong></span>`
                  )
                  .join("")}
              </div>
            </div>
          </div>

          <div class="card">
            <div class="row" style="justify-content:space-between;align-items:center;margin-bottom:10px;gap:10px;flex-wrap:wrap">
              <div style="font-weight:700;font-size:14px">${bi("用量明细", "Breakdown")}</div>
              <div class="usage-range-seg">
                <button class="btn xs ${usageDetailTab === "breakdown" ? "primary" : ""}" data-usage-detail-tab="breakdown">${bi("账号 / 模型", "Accounts & Models")}</button>
                <button class="btn xs ${usageDetailTab === "time" ? "primary" : ""}" data-usage-detail-tab="time">${is24h ? bi("小时", "Hourly") : bi("每日", "Daily")}</button>
              </div>
            </div>
            ${
              usageDetailTab === "time"
                ? timeRowsHtml
                : `
                  <div style="margin-bottom:14px">
                    <div class="row" style="justify-content:space-between;align-items:center;margin-bottom:4px">
                      <div style="font-weight:650;font-size:13px">${bi("Muse 站内分账号统计", "Muse Per-Account Usage")}</div>
                      <span class="pill">${summary.museRows.length} ${bi("个账号", "accounts")}</span>
                    </div>
                    <div class="hint-text" style="font-size:11.5px;margin-bottom:6px">
                      ${bi("注：Meta 官方网页端仅返回额度百分比，不公开单次推理 Token；此处额度增量与对话轮次为实测值，Token 数为基于对话文本长度的近似估算。", "Note: Meta web only exposes quota %, not raw inference tokens. Quota delta and turns are exact; Muse token counts are text-based estimates.")}
                    </div>
                    ${museRowsHtml}
                  </div>
                  <div>
                    <div class="row" style="justify-content:space-between;align-items:center;margin-bottom:4px">
                      <div style="font-weight:650;font-size:13px">${bi("站外 BYOK 用量（按供应商 / 模型）", "External BYOK Usage (By Provider & Model)")}</div>
                      <span class="pill ok">${summary.byokExactRequests}/${summary.byokTotalRequests} ${bi("精确", "exact")}</span>
                    </div>
                    ${byokRowsHtml}
                  </div>
                `
            }
          </div>
        </div>
      </div>
    </main>
  `;
}

function getEffectiveRelayVaultConfig(): RelayVaultConfig {
  const fromSnap = snapshot?.settings.relayVault;
  const base = fromSnap
    ? {
        ...createDefaultRelayVaultConfig(),
        ...fromSnap,
        relayChainAccountIds: [...(fromSnap.relayChainAccountIds || [])],
        peerRules: (fromSnap.peerRules || []).map((r) => ({ ...r })),
        accountProfiles: (fromSnap.accountProfiles || []).map((p) => ({ ...p })),
      }
    : createDefaultRelayVaultConfig();
  if (relayVaultDraft && relayVaultDraftDirty) return relayVaultDraft;
  relayVaultDraft = base;
  return base;
}

function renderSyncStage(): string {
  if (!snapshot) return `<main class="stage"></main>`;
  const wd = snapshot.settings.webdav;
  const syncSt = snapshot.syncState;
  const syncStrength = (() => {
    const pass = syncPassphrase.trim();
    if (pass.length < 12) return bi("口令强度：不足 12 位，不能用于增量同步", "Passphrase too short for incremental sync (min 12)");
    let score = 1;
    if (pass.length >= 16) score++;
    const classes = [/[a-z]/, /[A-Z]/, /[0-9]/, /[^A-Za-z0-9]/].filter((re) => re.test(pass)).length;
    if (classes >= 3) score++;
    if (classes === 4 && pass.length >= 20) score++;
    return bi("口令强度：", "Passphrase strength: ") +
      [bi("弱，建议加长并混合大小写/数字/符号", "weak"), bi("弱", "weak"), bi("中", "medium"), bi("强", "strong"), bi("很强", "very strong")][Math.min(score, 4)];
  })();
  const syncStatusText = !syncSt || !syncSt.lastSyncAtMs
    ? (syncSt?.lastStatus === "error"
        ? bi("上次同步失败：", "Last sync failed: ") + esc(syncSt.lastError)
        : bi("尚未同步", "Not synced yet"))
    : bi("上次同步：", "Last sync: ") +
      esc(new Date(syncSt.lastSyncAtMs).toLocaleString()) + " · " + esc(syncSt.lastSummary);
  const noticeHtml = renderSubViewNotice();
  const rv = getEffectiveRelayVaultConfig();
  const rvStatus = snapshot.relayVaultStatus;
  const accounts = snapshot.accounts;

  const tabsHtml = `
    <div class="sync-subtabs" role="tablist">
      <button class="sync-subtab ${syncSubTab === "backup" ? "active" : ""}" data-sync-subtab="backup" role="tab">
        ${ICO.lock} ${bi("加密备份与云同步", "Encrypted Backup & WebDAV")}
      </button>
      <button class="sync-subtab ${syncSubTab === "relay_vault" ? "active" : ""}" data-sync-subtab="relay_vault" role="tab">
        ${ICO.sync} ${bi("共享记忆库与自动接力", "Shared Vault & Auto-Relay")}
        ${rv.enabled ? `<span class="badge ok">${bi("运行中", "Active")}</span>` : ""}
      </button>
    </div>
  `;

  if (syncSubTab === "relay_vault") {
    if (!relayVaultSoulAccountId || !accounts.some((a) => a.id === relayVaultSoulAccountId)) {
      relayVaultSoulAccountId = snapshot.activeAccountId || accounts[0]?.id || "";
    }
    if (!relayVaultPeerReaderId || !accounts.some((a) => a.id === relayVaultPeerReaderId)) {
      relayVaultPeerReaderId = accounts[1]?.id || accounts[0]?.id || "";
    }
    if (!relayVaultPeerSourceId || !accounts.some((a) => a.id === relayVaultPeerSourceId)) {
      relayVaultPeerSourceId = accounts[0]?.id || "";
    }
    if (!relayVaultManualSourceId || !accounts.some((a) => a.id === relayVaultManualSourceId)) {
      relayVaultManualSourceId = snapshot.activeAccountId || accounts[0]?.id || "";
    }

    const activeSoulProf = rv.accountProfiles.find((p) => p.accountId === relayVaultSoulAccountId);
    const activeSoulText = activeSoulProf?.soulMd || "";
    const accById = new Map(accounts.map((a) => [a.id, a]));
    const chainAccounts = rv.relayChainAccountIds
      .map((id) => accById.get(id))
      .filter((a): a is MuseAccountRecord => Boolean(a));
    const availableForChain = accounts.filter((a) => !rv.relayChainAccountIds.includes(a.id));
    const hourOpts = Array.from({ length: 24 }, (_, h) => {
      const label = `${String(h).padStart(2, "0")}:00`;
      return `<option value="${h}" ${rv.dailyBackupHour === h ? "selected" : ""}>${label}</option>`;
    }).join("");
    const fmtTs = (ms: number | null | undefined) =>
      ms ? new Date(ms).toLocaleString() : bi("尚未执行", "Never");

    return `
      <main class="stage">
        <div class="stage-body">
          <div class="centered-canvas">
            <div class="canvas-header">
              <div>
                <h1>${bi("多号共享记忆库 & 限额自动接力链", "Multi-Account Shared Vault & Auto-Relay")}</h1>
                <p>${bi("把多账号接入同一个网盘或 WebDAV：每日备份 soul.md / skills / agents / tasks，支持指定账号互读与限额自动接棒。", "Connect accounts to one shared drive or WebDAV: daily backups of soul.md/skills/agents/tasks, peer reading, and automatic quota-limit handoff.")}</p>
              </div>
            </div>
            ${tabsHtml}
            ${noticeHtml}

            <div class="panel-card">
              <div class="panel-card-head">
                <div>
                  <div class="panel-card-title">${ICO.folder} ${bi("1. 共享存储位置（Google Drive / WebDAV 任选）", "1. Shared Storage Backend")}</div>
                  <div class="panel-card-desc">${bi("每个账号自动写入 profiles/<账号>/（含 soul.md、skills.md、agents.md、tasks.md），限额应急任务写入 emergency-handoff/pending/。", "Each account writes to profiles/<account>/{soul,skills,agents,tasks}.md; emergency handoffs use emergency-handoff/pending/.")}</div>
                </div>
                <label class="rv-inline-toggle">
                  <span>${bi("启用自动备份与接力", "Enable Automation")}</span>
                  <input type="checkbox" class="switch" id="rv-enabled" ${rv.enabled ? "checked" : ""} />
                </label>
              </div>

              <div class="rv-mode-grid">
                <button class="rv-mode-btn ${rv.storageMode === "local_folder" ? "active" : ""}" data-rv-mode="local_folder">
                  <strong>${bi("本地同步目录（推荐）", "Local Sync Folder")}</strong>
                  <small>${bi("直接指向 Google Drive / iCloud / OneDrive 桌面同步文件夹，零 Token 过期", "Point directly to Google Drive / iCloud / OneDrive desktop folder")}</small>
                </button>
                <button class="rv-mode-btn ${rv.storageMode === "webdav" ? "active" : ""}" data-rv-mode="webdav">
                  <strong>${bi("WebDAV 私有网盘", "Private WebDAV")}</strong>
                  <small>${bi("复用「加密备份」页的 WebDAV 地址与密码，更重隐私可控", "Reuses your WebDAV server for maximum self-hosted privacy")}</small>
                </button>
                <button class="rv-mode-btn ${rv.storageMode === "google_drive" ? "active" : ""}" data-rv-mode="google_drive">
                  <strong>${bi("Google Drive API 直连", "Google Drive Direct API")}</strong>
                  <small>${bi("无需桌面客户端，直接通过 Google Drive v3 API 读写共享目录", "Direct read/write via official Google Drive v3 API")}</small>
                </button>
              </div>

              ${
                rv.storageMode === "local_folder"
                  ? `
                    <div class="field">
                      <label>${bi("共享同步目录路径", "Local Sync Folder Path")}</label>
                      <div class="field-row">
                        <input id="rv-local-path" class="input" style="flex:1" placeholder="${bi("例如 ~/Google Drive/My Drive/Muse-Relay-Vault", "e.g. ~/Google Drive/My Drive/Muse-Relay-Vault")}" value="${esc(rv.localFolderPath)}" />
                        <button class="btn" id="btn-rv-pick-folder">${ICO.folder} ${bi("选择文件夹…", "Browse…")}</button>
                      </div>
                    </div>
                  `
                  : rv.storageMode === "webdav"
                    ? `
                      <div class="field">
                        <label>${bi("WebDAV 子目录名", "WebDAV Subfolder")}</label>
                        <input id="rv-webdav-subdir" class="input" placeholder="Muse-Relay-Vault" value="${esc(rv.webdavSubdir)}" />
                        <div class="hint-text" style="margin-top:4px">${
                          wd.url
                            ? bi(`当前复用 WebDAV：${esc(wd.url)}`, `Using WebDAV: ${esc(wd.url)}`)
                            : bi("尚未配置 WebDAV 地址，请先切到左侧「加密备份与云同步」填写 WebDAV 连接信息。", "No WebDAV URL configured yet — set it in the Encrypted Backup tab first.")
                        }</div>
                      </div>
                    `
                    : `
                      <div class="field-row">
                        <div class="field" style="flex:1">
                          <label>${bi("Google Drive 根目录名", "Drive Root Folder Name")}</label>
                          <input id="rv-gd-name" class="input" value="${esc(rv.googleDriveFolderName)}" placeholder="Muse-Relay-Vault" />
                        </div>
                        <div class="field" style="flex:1">
                          <label>${bi("指定 Folder ID（可选）", "Explicit Folder ID (Optional)")}</label>
                          <input id="rv-gd-id" class="input" value="${esc(rv.googleDriveFolderId)}" placeholder="${bi("留空则自动查找或创建", "Leave empty to auto-create")}" />
                        </div>
                      </div>
                      <div class="field">
                        <label>${bi("Google Drive OAuth Access Token", "Google Drive OAuth Access Token")}</label>
                        <input id="rv-gd-token" class="input" type="password" value="${esc(rv.googleDriveAccessToken)}" placeholder="ya29.a0..." />
                        <div class="hint-text" style="margin-top:4px">${bi("Token 仅存本地并仅请求 www.googleapis.com；若不希望手动续期 Token，推荐改用「本地同步目录」直接选择 Google Drive 桌面盘。", "Stored locally and pinned strictly to www.googleapis.com. For zero token expiry, use Local Sync Folder with Google Drive Desktop.")}</div>
                      </div>
                    `
              }

              <div class="field-row" style="justify-content:space-between;align-items:center">
                <span class="hint-text">${bi(`上次备份：${fmtTs(rvStatus?.lastBackupAtMs)} · 上次扫描：${fmtTs(rvStatus?.lastScanAtMs)}`, `Last backup: ${fmtTs(rvStatus?.lastBackupAtMs)} · Last scan: ${fmtTs(rvStatus?.lastScanAtMs)}`)}</span>
                <button class="btn primary" id="btn-rv-save">${ICO.shield} ${bi("保存共享库配置", "Save Vault Settings")}</button>
              </div>
            </div>

            <div class="panel-card">
              <div class="panel-card-head">
                <div>
                  <div class="panel-card-title">${ICO.fileText} ${bi("2. 每日全号备份 & 各账号 soul.md 人设档案", "2. Daily Backup & Account soul.md")}</div>
                  <div class="panel-card-desc">${bi("按账号单独维护 soul.md 人设/记忆原则，并自动打包当前会话进度、启用技能与外部 Agent 清单。", "Maintain a dedicated soul.md per account and automatically bundle tasks, enabled skills, and agents.")}</div>
                </div>
                <button class="btn primary sm" id="btn-rv-backup-all" ${accounts.length === 0 ? "disabled" : ""}>${ICO.upload} ${bi("立即备份全部账号", "Backup All Now")}</button>
              </div>

              <div class="field-row" style="align-items:center">
                <label class="rv-inline-toggle" style="margin-right:12px">
                  <input type="checkbox" class="switch" id="rv-daily-enabled" ${rv.dailyBackupEnabled ? "checked" : ""} />
                  <span>${bi("每日自动定时备份", "Daily Auto Backup")}</span>
                </label>
                <span class="hint-text">${bi("每日触发时间：", "Run daily after:")}</span>
                <select id="rv-daily-hour" class="input" style="width:110px">${hourOpts}</select>
                ${rv.lastDailyBackupDate ? `<span class="badge muted">${bi(`已备 ${esc(rv.lastDailyBackupDate)}`, `Done ${esc(rv.lastDailyBackupDate)}`)}</span>` : ""}
              </div>

              ${
                accounts.length === 0
                  ? `<div class="hint-text">${bi("请先在工作台添加至少一个 Muse 账号。", "Add at least one Muse account first.")}</div>`
                  : `
                    <div class="field" style="margin-top:6px">
                      <div class="field-row" style="justify-content:space-between;align-items:center;margin-bottom:4px">
                        <label style="margin:0">${bi("编辑账号的 soul.md", "Edit Account soul.md")}</label>
                        <div class="field-row">
                          <select id="rv-soul-account" class="input" style="width:190px">
                            ${accounts.map((a) => `<option value="${esc(a.id)}" ${a.id === relayVaultSoulAccountId ? "selected" : ""}>${esc(a.alias)}</option>`).join("")}
                          </select>
                          <button class="btn sm" id="btn-rv-backup-one">${ICO.upload} ${bi("仅备份此号", "Backup This")}</button>
                        </div>
                      </div>
                      <textarea id="rv-soul-text" class="input rv-textarea" rows="5" data-no-i18n="1" placeholder="${bi("# Soul&#10;- 擅长领域：全栈审计 / 架构设计&#10;- 输出风格：先给结论再给步骤&#10;- 长期偏好：...", "# Soul&#10;- Role &amp; strengths&#10;- Preferred tone &amp; constraints")}">${esc(activeSoulText)}</textarea>
                    </div>
                  `
              }
            </div>

            <div class="panel-card">
              <div class="panel-card-title">${ICO.link} ${bi("3. 指定账号互相读取共享档案", "3. Cross-Account Peer Sharing Rules")}</div>
              <div class="panel-card-desc">${bi("配置「账号 A 读取账号 B 的共享备份」，随时一键将 B 的 soul.md / skills / agents / tasks 注入到 A 的当前会话继续协作。", "Configure Account A to read Account B's vault backup and inject it into A's composer with one click.")}</div>

              ${
                accounts.length < 2
                  ? `<div class="hint-text">${bi("添加至少 2 个 Muse 账号后即可配置互读规则。", "Add at least 2 Muse accounts to create peer sharing rules.")}</div>`
                  : `
                    <div class="rv-peer-adder">
                      <select id="rv-peer-reader" class="input">
                        ${accounts.map((a) => `<option value="${esc(a.id)}" ${a.id === relayVaultPeerReaderId ? "selected" : ""}>${bi("接收号：", "Reader: ")}${esc(a.alias)}</option>`).join("")}
                      </select>
                      <span class="rv-arrow">←</span>
                      <select id="rv-peer-source" class="input">
                        ${accounts.map((a) => `<option value="${esc(a.id)}" ${a.id === relayVaultPeerSourceId ? "selected" : ""}>${bi("读取：", "From: ")}${esc(a.alias)}</option>`).join("")}
                      </select>
                      <label class="rv-chk"><input type="checkbox" id="rv-chk-soul" checked /> soul</label>
                      <label class="rv-chk"><input type="checkbox" id="rv-chk-skills" checked /> skills</label>
                      <label class="rv-chk"><input type="checkbox" id="rv-chk-agents" checked /> agents</label>
                      <label class="rv-chk"><input type="checkbox" id="rv-chk-tasks" checked /> tasks</label>
                      <button class="btn sm primary" id="btn-rv-add-peer">${ICO.plus} ${bi("添加规则", "Add Rule")}</button>
                    </div>
                  `
              }

              <div class="rv-list">
                ${
                  rv.peerRules.length === 0
                    ? `<div class="hint-text">${bi("暂无互读规则。添加后支持一键读取并注入协作上下文。", "No peer rules yet.")}</div>`
                    : rv.peerRules
                        .map((rule) => {
                          const readerName = accById.get(rule.readerAccountId)?.alias || rule.readerAccountId;
                          const sourceName = accById.get(rule.sourceAccountId)?.alias || rule.sourceAccountId;
                          const tags = [
                            rule.includeSoul ? "soul.md" : "",
                            rule.includeSkills ? "skills" : "",
                            rule.includeAgents ? "agents" : "",
                            rule.includeTasks ? "tasks" : "",
                          ].filter(Boolean);
                          return `
                            <div class="rv-row">
                              <div class="rv-row-main">
                                <strong data-no-i18n="1">${esc(readerName)}</strong>
                                <span class="rv-arrow">←</span>
                                <span data-no-i18n="1">${esc(sourceName)}</span>
                                <span class="rv-tags">${tags.map((tg) => `<span class="badge muted">${tg}</span>`).join("")}</span>
                              </div>
                              <div class="rv-row-ops">
                                <button class="btn xs" data-rv-peer-inject="${esc(rule.id)}" data-auto="0">${bi("读取到输入框", "Load Draft")}</button>
                                <button class="btn xs primary" data-rv-peer-inject="${esc(rule.id)}" data-auto="1">${ICO.send} ${bi("读取并发送", "Inject & Send")}</button>
                                <button class="btn xs danger-ghost" data-rv-peer-del="${esc(rule.id)}">${ICO.trash}</button>
                              </div>
                            </div>
                          `;
                        })
                        .join("")
                }
              </div>
            </div>

            <div class="panel-card">
              <div class="panel-card-head">
                <div>
                  <div class="panel-card-title">${ICO.zap} ${bi("4. 限额应急自动接力链（多号串联接棒）", "4. Quota-Limit Emergency Relay Chain")}</div>
                  <div class="panel-card-desc">${bi("当接力链中某账号剩余额度触达阈值时，自动打包 soul.md + 技能 + 当前进度写入 emergency-handoff/pending/，并立刻唤醒下一棒健康账号接力；后台按设定周期扫描紧急目录，自动认领来自其他设备的应急任务。", "When an account hits the quota threshold, automatically saves a handoff packet to emergency-handoff/pending/ and wakes the next healthy account in order.")}</div>
                </div>
                <label class="rv-inline-toggle">
                  <span>${bi("开启自动接力", "Auto-Relay")}</span>
                  <input type="checkbox" class="switch" id="rv-auto-relay" ${rv.autoRelayEnabled ? "checked" : ""} />
                </label>
              </div>

              <div class="field-row">
                <div class="field" style="flex:1">
                  <label>${bi("自动触发阈值（剩余额度 ≤）", "Trigger Threshold (Remaining ≤)")}</label>
                  <select id="rv-threshold" class="input">
                    ${[0, 5, 10, 15, 20].map((v) => `<option value="${v}" ${rv.relayThresholdRemainingPct === v ? "selected" : ""}>${v}%</option>`).join("")}
                  </select>
                </div>
                <div class="field" style="flex:1">
                  <label>${bi("扫描 emergency-handoff 周期", "Emergency Folder Scan Interval")}</label>
                  <select id="rv-scan-interval" class="input">
                    ${[15, 30, 60, 120].map((v) => `<option value="${v}" ${rv.emergencyScanIntervalMins === v ? "selected" : ""}>${bi(`每 ${v} 分钟`, `Every ${v} min`)}</option>`).join("")}
                  </select>
                </div>
              </div>

              <div class="rv-chain-box">
                <div class="rv-chain-head">
                  <strong>${bi("接力链顺序（从第 1 棒依次向后接力，末尾自动循环）", "Relay Chain Order (1 → 2 → 3 → …)")}</strong>
                  ${
                    availableForChain.length > 0
                      ? `
                        <div class="field-row">
                          <select id="rv-chain-add-select" class="input" style="width:180px">
                            ${availableForChain.map((a) => `<option value="${esc(a.id)}">${esc(a.alias)}</option>`).join("")}
                          </select>
                          <button class="btn sm" id="btn-rv-chain-add">${ICO.plus} ${bi("加入链条", "Add to Chain")}</button>
                        </div>
                      `
                      : ""
                  }
                </div>
                ${
                  chainAccounts.length === 0
                    ? `<div class="hint-text">${bi("尚未添加接力链账号；留空时手动接力将按账号列表顺序挑选健康账号。", "No accounts in chain yet.")}</div>`
                    : `
                      <div class="rv-list">
                        ${chainAccounts
                          .map((acc, idx) => {
                            const rem = getAccountRemainingPercent(acc);
                            const badgeCls =
                              acc.authState === "logged_out"
                                ? "danger"
                                : rem !== null && rem <= rv.relayThresholdRemainingPct
                                  ? "warn"
                                  : "ok";
                            const badgeTxt =
                              acc.authState === "logged_out"
                                ? bi("未登录", "Logged Out")
                                : rem !== null
                                  ? bi(`剩余 ${rem}%`, `${rem}% left`)
                                  : bi("待同步", "Pending");
                            return `
                              <div class="rv-row">
                                <div class="rv-row-main">
                                  <span class="rv-step-num">#${idx + 1}</span>
                                  <strong data-no-i18n="1">${esc(acc.alias)}</strong>
                                  <span class="badge ${badgeCls}">${badgeTxt}</span>
                                </div>
                                <div class="rv-row-ops">
                                  <button class="btn xs" data-rv-chain-move="${esc(acc.id)}" data-dir="-1" ${idx === 0 ? "disabled" : ""}>↑</button>
                                  <button class="btn xs" data-rv-chain-move="${esc(acc.id)}" data-dir="1" ${idx === chainAccounts.length - 1 ? "disabled" : ""}>↓</button>
                                  <button class="btn xs danger-ghost" data-rv-chain-rm="${esc(acc.id)}">${ICO.trash}</button>
                                </div>
                              </div>
                            `;
                          })
                          .join("")}
                      </div>
                    `
                }
              </div>

              <div class="field-row" style="margin-top:8px;flex-wrap:wrap;gap:8px">
                ${
                  accounts.length >= 2
                    ? `
                      <select id="rv-manual-source" class="input" style="width:180px">
                        ${accounts.map((a) => `<option value="${esc(a.id)}" ${a.id === relayVaultManualSourceId ? "selected" : ""}>${bi("从：", "From: ")}${esc(a.alias)}</option>`).join("")}
                      </select>
                      <button class="btn primary" id="btn-rv-trigger-handoff">${ICO.zap} ${bi("立即接力给下一棒", "Handoff Now")}</button>
                    `
                    : ""
                }
                <button class="btn" id="btn-rv-scan-now">${ICO.refresh} ${bi("立即扫描紧急目录并认领", "Scan Emergency Folder")}</button>
              </div>

              <div class="rv-pending-box">
                <div class="rv-pending-head">
                  <span>${bi("紧急待认领队列", "Pending Emergency Handoffs")} (<code>emergency-handoff/pending/</code>)</span>
                  <span class="badge ${(rvStatus?.pendingEmergencyCount || 0) > 0 ? "warn" : "muted"}">${rvStatus?.pendingEmergencyCount || 0}</span>
                </div>
                ${
                  (rvStatus?.pendingTasks || []).length === 0
                    ? `<div class="hint-text">${esc(rvStatus?.lastMessage || bi("当前无待认领任务。若其他设备向该目录投递 .md 任务包，将在下次扫描时自动唤醒可用账号接手。", "No pending handoff tasks."))}</div>`
                    : (rvStatus?.pendingTasks || [])
                        .map(
                          (task) => `
                            <div class="rv-pending-item" data-no-i18n="1">
                              <div><strong>${esc(task.title)}</strong> <span class="badge muted">${esc(task.sourceAccountAlias)}</span></div>
                              <div class="hint-text">${esc(task.preview || task.fileName)}</div>
                            </div>
                          `
                        )
                        .join("")
                }
              </div>
            </div>
          </div>
        </div>
      </main>
    `;
  }

  return `
    <main class="stage">
      <div class="stage-body">
        <div class="centered-canvas">
          <div class="canvas-header">
            <div>
              <h1>加密备份与云同步</h1>
              <p>所有账号 Cookie、代理配置、群聊记录与 Skill/插件均采用本地 AES-256-GCM 端到端加密。</p>
            </div>
          </div>
          ${tabsHtml}
          ${noticeHtml}

          <div class="panel-card">
            <div class="panel-card-title">${ICO.lock} 本地加密备份文件（.musebackup）</div>
            <div class="panel-card-desc">口令仅在本地用于 PBKDF2-SHA256 密钥派生与加解密，绝不上传。导入采用增量合并，不会覆盖本地已有数据。</div>
            <div class="field">
              <label>加密 / 解密口令（整包备份至少 4 位；增量同步至少 12 位，两端一致）</label>
              <input id="sync-passphrase" class="input" type="password" placeholder="输入自定义口令…" value="${esc(syncPassphrase)}" />
            </div>
            <div class="field-row">
              <button class="btn primary" id="btn-export-backup">${ICO.download} 导出加密备份</button>
              <button class="btn" id="btn-import-backup">${ICO.upload} 导入并增量合并</button>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.sync} WebDAV 端到端加密云同步</div>
            <div class="panel-card-desc">兼容坚果云、Nextcloud、AList / OpenList、NAS 等标准 WebDAV 服务（公网强制 HTTPS，局域网支持 HTTP）。</div>
            <div class="field">
              <label>WebDAV 目录地址</label>
              <input id="wd-url" class="input" placeholder="例如 https://dav.jianguoyun.com/dav/musemux/" value="${esc(wd.url)}" />
            </div>
            <div class="field-row">
              <div class="field" style="flex:1">
                <label>用户名</label>
                <input id="wd-user" class="input" value="${esc(wd.username)}" />
              </div>
              <div class="field" style="flex:1">
                <label>应用密码</label>
                <input id="wd-pass" class="input" type="password" value="${esc(wd.password)}" />
              </div>
              <div class="field" style="flex:1">
                <label>同步文件名</label>
                <input id="wd-file" class="input" value="${esc(wd.filename)}" />
              </div>
            </div>
            <div class="field-row">
              <button class="btn" id="btn-wd-test">测试连接</button>
              <button class="btn primary" id="btn-wd-push">${ICO.upload} 加密上传</button>
              <button class="btn" id="btn-wd-pull">${ICO.download} 拉取合并</button>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.sync} Mac ↔ Android 增量同步</div>
            <div class="panel-card-desc">账号元数据 / 群成员与会话绑定 / 群消息 / 设置按记录分片加密同步到上方 WebDAV 目录的 <code>muse-switcher-sync-v2/</code>（AES-256-GCM，PBKDF2 600k，口令至少 12 位），改一条消息只传一个分片。Cookie 与登录态不同步：每个设备需各自登录；凭据同步不做，避免登录态扩散。首次配对请在两端填同一 WebDAV 目录与同一口令，先在一端同步再到另一端。</div>
            <div class="hint-text">${esc(syncStrength)}</div>
            <div class="hint-text" style="margin-top:4px">${syncStatusText}</div>
            <label class="rv-chk" style="margin-top:8px;display:flex;gap:8px;align-items:center">
              <input type="checkbox" class="switch" id="sync-auto" ${snapshot.settings.autoSyncEnabled ? "checked" : ""} />
              <span>自动增量同步（默认关，手动开启；开启后先手动同步一次，本次运行内每 5 分钟自动双向同步。口令只存内存不落盘，重启后需再手动同步一次）</span>
            </label>
            <label class="rv-chk" style="margin-top:8px;display:flex;gap:8px;align-items:center">
              <input type="checkbox" class="switch" id="sync-artifacts" ${snapshot.settings.artifactSyncEnabled ? "checked" : ""} />
              <span>同步产物/附件文件本体（默认关，只同步元数据；开启后按 sha256 去重、512KB 分片加密增量同步，失败自动重试）</span>
            </label>
            <div style="display:flex;gap:14px;align-items:center;margin-top:8px;flex-wrap:wrap">
              <label class="hint-text">单文件上限
                <input type="number" id="sync-artifact-max-file" min="1" max="64" step="1" style="width:64px"
                  value="${Math.round((snapshot.settings.artifactSyncMaxFileBytes || 25 * 1024 * 1024) / 1024 / 1024)}" /> MB
              </label>
              <label class="hint-text">总上限
                <input type="number" id="sync-artifact-max-total" min="1" max="2048" step="10" style="width:72px"
                  value="${Math.round((snapshot.settings.artifactSyncMaxTotalBytes || 200 * 1024 * 1024) / 1024 / 1024)}" /> MB
              </label>
            </div>
            ${
              syncSt && syncSt.conflicts && syncSt.conflicts.length
                ? `<div style="margin-top:10px">
                    <div class="hint-text">冲突副本已保留 ${syncSt.conflicts.length} 条（记录级 LWW，落败版本未丢弃；确认无用后可清除）</div>
                    ${syncSt.conflicts
                      .map((c, idx) => ({ c, idx }))
                      .reverse()
                      .slice(0, 20)
                      .map(({ c, idx }) => {
                        let preview = c.discardedPayloadJson || "";
                        try {
                          preview = JSON.stringify(JSON.parse(preview), null, 2);
                        } catch {}
                        if (preview.length > 2000) preview = preview.slice(0, 2000) + "…（已截断）";
                        const kind = (c.recordId || "").split(":")[0] || "record";
                        return `<details style="margin-top:6px;border:1px solid var(--border);border-radius:8px;padding:8px">
                          <summary style="cursor:pointer">${esc(kind)} · ${esc(c.recordId)} · ${c.atMs ? esc(new Date(c.atMs).toLocaleString()) : ""}${c.discardedDeleted ? " · 落败版本为删除" : ""}</summary>
                          <div class="hint-text" style="margin-top:4px">保留设备 ${esc((c.keptDeviceId || "").slice(0, 12))} · 副本设备 ${esc((c.discardedDeviceId || "").slice(0, 12))}</div>
                          <pre style="white-space:pre-wrap;word-break:break-all;font-size:11px;max-height:220px;overflow:auto">${esc(preview || "（空）")}</pre>
                          <button class="btn xs" data-conflict-dismiss="${idx}">清除此副本</button>
                        </details>`;
                      })
                      .join("")}
                    ${syncSt.conflicts.length > 20 ? `<div class="hint-text" style="margin-top:4px">仅显示最近 20 条，共 ${syncSt.conflicts.length} 条</div>` : ""}
                    <button class="btn xs" id="btn-conflicts-clear" style="margin-top:8px">清空全部冲突副本</button>
                  </div>`
                : ""
            }
            <div class="field-row" style="margin-top:10px">
              <button class="btn primary" id="btn-sync-now">${ICO.sync} 立即增量同步（双向）</button>
              <button class="btn" id="btn-sync-export">导出同步包</button>
              <button class="btn" id="btn-sync-import">导入同步包</button>
              <button class="btn" id="btn-sync-reset">重置远端同步</button>
            </div>
            <div class="hint-text" style="margin-top:4px">「重置远端同步」仅用于换口令/口令遗失时覆盖远端分片；错误口令同步不会覆盖本地或远端数据。</div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.puzzle} 从旧版 Chrome 扩展迁移</div>
            <div class="panel-card-desc">选择旧版扩展导出的 <code>muse-accounts-YYYY-MM-DD.json</code>，一键迁移全部账号与登录态到独立桌面容器。</div>
            <div><button class="btn" id="btn-import-legacy-chrome">${ICO.upload} 导入旧版扩展 JSON</button></div>
          </div>
        </div>
      </div>
    </main>
  `;
}

function memoryBackupStatusText(acc: MuseAccountRecord): string {
  const st = acc.lastMemoryBackupStatus || "";
  const at = acc.lastMemoryBackupAtMs
    ? new Date(acc.lastMemoryBackupAtMs).toLocaleString()
    : "";
  if (st === "ok") return bi(`上次成功：${at}`, `Last ok: ${at}`);
  if (st === "running") return bi("备份中…", "Backing up…");
  if (st === "waiting_approval")
    return bi("已挂起：等待确认卡决策", "Suspended: awaiting approval");
  if (st === "waiting_passphrase")
    return bi("已到期：等待设置同步/备份口令后补跑", "Due: waiting for passphrase");
  if (st.startsWith("error:"))
    return bi(`上次失败：${st.slice(6)}`, `Last failed: ${st.slice(6)}`);
  return at
    ? bi(`上次备份：${at}`, `Last backup: ${at}`)
    : bi("尚未备份", "Not backed up yet");
}

function renderMemoryBackupStage(): string {
  if (!snapshot) return `<main class="stage"></main>`;
  const accounts = snapshot.accounts;
  const backups = snapshot.memoryBackups || [];
  const mbState = snapshot.memoryBackupState;
  const armed = Boolean(mbState?.passphraseArmed);
  const running = new Set(mbState?.runningAccountIds || []);
  const interval = snapshot.settings.memoryBackupInterval || "daily";
  const keep = snapshot.settings.memoryBackupKeep ?? 10;
  if (!memoryRestoreBackupId || !backups.some((b) => b.id === memoryRestoreBackupId)) {
    memoryRestoreBackupId = backups[0]?.id || "";
  }
  if (!memoryRestoreTargetId || !accounts.some((a) => a.id === memoryRestoreTargetId)) {
    memoryRestoreTargetId = snapshot.activeAccountId || accounts[0]?.id || "";
  }
  const restoreBackup = backups.find((b) => b.id === memoryRestoreBackupId);
  const lastRestore = mbState?.lastRestoreResult;
  const fmtBytes = (n: number) =>
    n >= 1024 * 1024
      ? `${(n / 1024 / 1024).toFixed(1)} MB`
      : n >= 1024
        ? `${(n / 1024).toFixed(1)} KB`
        : `${n} B`;

  const approvalCards = (mbState?.pendingApprovals || [])
    .map(
      (p) => `
      <div class="msg-approval-card" style="margin-bottom:10px">
        <div class="msg-approval-title">${bi(
          `待确认操作：「${esc(p.accountAlias)}」记忆${p.kind === "backup" ? "备份" : "恢复"}已挂起，不会自动批准`,
          `Approval needed: memory ${p.kind} for ${esc(p.accountAlias)} is suspended`
        )}</div>
        <div class="msg-approval-summary" data-no-i18n="1">${esc(p.approval.summary)}</div>
        <div class="msg-approval-actions">
          ${p.approval.options
            .map(
              (opt) => `<button class="btn sm ${opt.destructive ? "danger-btn" : "primary"}" data-mb-approval-job="${esc(p.jobId)}" data-mb-approval-decision="${esc(opt.decision)}">${esc(opt.label)}</button>`
            )
            .join("")}
        </div>
      </div>`
    )
    .join("");

  const accountRows = accounts
    .map((acc) => {
      const count = backups.filter((b) => b.accountId === acc.id).length;
      const isRunning = running.has(acc.id);
      return `
      <div class="mb-row">
        <div class="mb-row-main">
          <div style="font-weight:650">${esc(acc.alias)} <span class="badge muted">${count} ${bi("份版本", "versions")}</span>${isRunning ? ` <span class="badge ok">${bi("进行中", "running")}</span>` : ""}</div>
          <div class="hint-text">${esc(memoryBackupStatusText(acc))}</div>
        </div>
        <label class="rv-chk" style="display:flex;gap:6px;align-items:center">
          <input type="checkbox" class="switch" data-mb-enabled="${esc(acc.id)}" ${acc.memoryBackupEnabled !== false ? "checked" : ""} />
          <span>${bi("定时备份", "Scheduled")}</span>
        </label>
        <button class="btn sm primary" data-mb-backup-now="${esc(acc.id)}" ${isRunning ? "disabled" : ""}>${ICO.sync} ${bi("立即备份", "Back up now")}</button>
      </div>`;
    })
    .join("");

  const backupRows = backups
    .map((b) => {
      const preview = memoryPreviewByBackup.get(b.id);
      return `
      <div class="mb-row">
        <div class="mb-row-main">
          <div style="font-weight:650">${esc(b.accountAlias)} · ${esc(new Date(b.createdAtMs).toLocaleString())}</div>
          <div class="hint-text">${fmtBytes(b.sizeBytes)} · ${b.sectionCount} ${bi("段有内容", "sections")} · sha256 ${esc(b.sha256.slice(0, 8))} · ${bi("设备", "device")} ${esc(b.deviceId)}</div>
          ${
            preview
              ? `<div class="hint-text" data-no-i18n="1">${preview.map((s) => `${esc(s.name)} ${s.charCount}字`).join(" · ")}</div>`
              : ""
          }
        </div>
        <button class="btn sm" data-mb-preview="${esc(b.id)}">${bi("脱敏预览", "Preview")}</button>
        <button class="btn sm" data-mb-export="${esc(b.id)}">${bi("导出明文", "Export")}</button>
        <button class="btn sm" data-mb-restore-pick="${esc(b.id)}">${bi("恢复…", "Restore…")}</button>
        <button class="btn sm danger-btn" data-mb-delete="${esc(b.id)}">${bi("删除", "Delete")}</button>
      </div>`;
    })
    .join("");

  return `
    <main class="stage">
      <div class="stage-body">
        <div class="centered-canvas">
          <div class="canvas-header">
            <div>
              <h1>${bi("记忆备份", "Memory Backup")}</h1>
              <p>${bi(
                "把每个账号的记忆文件（MEMORY / USER / IDENTITY / SOUL / topics / people / groups / 目标 / 笔记）加密备份，跨设备恢复。每次备份/恢复都会消耗对应账号的额度。",
                "Encrypted per-account memory snapshots with cross-device restore. Each backup/restore consumes that account's quota."
              )}</p>
            </div>
          </div>
          ${renderSubViewNotice()}
          ${approvalCards}

          <div class="panel-card">
            <div class="panel-card-title">${ICO.lock} ${bi("同步/备份口令（必填）", "Sync / backup passphrase (required)")}</div>
            <div class="panel-card-desc">${bi(
              "快照用同步口令派生密钥加密（PBKDF2 600k + AES-256-GCM），本地与同步中只存密文；Mac 与 Android 用同一口令即可互相恢复。口令至少 12 位、与增量同步同一口令，仅保存在内存中不落盘，重启后需重新输入（或先手动增量同步一次）。未设置口令时定时备份会等待补跑，不会明文保存。",
              "Snapshots are encrypted with a passphrase-derived key; only ciphertext is stored/synced. Same passphrase on Mac and Android enables cross-restore. Min 12 chars, memory-only."
            )}</div>
            <div class="field">
              <label>${armed ? bi("口令状态：已保存在内存", "Passphrase: armed in memory") : bi("口令状态：未设置", "Passphrase: not set")}</label>
              <input id="mb-passphrase" class="input" type="password" placeholder="${bi("输入同步/备份口令…", "Enter passphrase…")}" value="${esc(memoryPassphraseInput)}" />
            </div>
            <div class="field-row">
              <button class="btn primary" id="btn-mb-set-pass">${bi("保存口令到内存", "Save passphrase to memory")}</button>
              <button class="btn" id="btn-mb-clear-pass" ${armed ? "" : "disabled"}>${bi("清除内存口令", "Clear")}</button>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.calendar} ${bi("定时备份", "Schedule")}</div>
            <div class="panel-card-desc">${bi(
              "App 运行时按间隔自动备份已开启的账号（同账号串行、全局并发上限 2），启动时会补跑过期账号。失败后 1 小时内不自动重试。每个账号只保留最新若干份，超出自动修剪并同步删除。",
              "Runs while the app is open (per-account serial, max 2 concurrent), catches up overdue accounts on launch, prunes old versions."
            )}</div>
            <div class="field-row">
              <div class="field" style="flex:1">
                <label>${bi("备份间隔", "Interval")}</label>
                <select id="mb-interval" class="select">
                  <option value="off" ${interval === "off" ? "selected" : ""}>${bi("关闭", "Off")}</option>
                  <option value="6h" ${interval === "6h" ? "selected" : ""}>${bi("每 6 小时", "Every 6 hours")}</option>
                  <option value="daily" ${interval === "daily" ? "selected" : ""}>${bi("每天", "Daily")}</option>
                  <option value="weekly" ${interval === "weekly" ? "selected" : ""}>${bi("每周", "Weekly")}</option>
                </select>
              </div>
              <div class="field" style="flex:1">
                <label>${bi("每账号保留份数", "Keep per account")}</label>
                <input id="mb-keep" class="input" type="number" min="1" max="50" value="${keep}" />
              </div>
              <div class="field" style="align-self:flex-end">
                <button class="btn" id="btn-mb-save-schedule">${bi("保存定时设置", "Save schedule")}</button>
              </div>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.layers} ${bi("账号", "Accounts")}</div>
            ${accountRows || `<div class="hint-text">${bi("暂无账号", "No accounts")}</div>`}
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.book} ${bi("版本历史", "Version history")}</div>
            <div class="panel-card-desc">${bi(
              "脱敏预览只显示段名与字数，不显示内容；导出明文会把快照原文写到你选择的文件，请妥善保管。",
              "Preview shows section names/counts only. Export writes plaintext to a file you choose."
            )}</div>
            ${backupRows || `<div class="hint-text">${bi("暂无备份版本，先设置口令后点「立即备份」", "No backups yet")}</div>`}
          </div>

          <div class="panel-card">
            <div class="panel-card-title">${ICO.upload} ${bi("恢复到账号", "Restore to account")}</div>
            <div class="panel-card-desc">${bi(
              "恢复会分片发送快照并要求目标账号写入其记忆文件，完成后自动抽查 3 个事实核对。合并模式保留现有内容并补入缺失信息；覆盖模式整体替换对应文件（「（无）」段跳过）。恢复消耗目标账号额度，请确认目标账号无误。",
              "Restore sends the snapshot in parts, asks the target account to write its memory files, then spot-checks 3 facts. Merge keeps existing content; overwrite replaces files."
            )}</div>
            <div class="field-row">
              <div class="field" style="flex:2">
                <label>${bi("备份版本", "Backup version")}</label>
                <select id="mb-restore-backup" class="select">
                  ${backups.map((b) => `<option value="${esc(b.id)}" ${b.id === memoryRestoreBackupId ? "selected" : ""}>${esc(b.accountAlias)} · ${esc(new Date(b.createdAtMs).toLocaleString())} · ${esc(b.sha256.slice(0, 8))}</option>`).join("")}
                </select>
              </div>
              <div class="field" style="flex:1">
                <label>${bi("目标账号", "Target account")}</label>
                <select id="mb-restore-target" class="select">
                  ${accounts.map((a) => `<option value="${esc(a.id)}" ${a.id === memoryRestoreTargetId ? "selected" : ""}>${esc(a.alias)}</option>`).join("")}
                </select>
              </div>
              <div class="field" style="flex:1">
                <label>${bi("模式", "Mode")}</label>
                <select id="mb-restore-mode" class="select">
                  <option value="merge" ${memoryRestoreMode === "merge" ? "selected" : ""}>${bi("合并（默认）", "Merge")}</option>
                  <option value="overwrite" ${memoryRestoreMode === "overwrite" ? "selected" : ""}>${bi("覆盖", "Overwrite")}</option>
                </select>
              </div>
            </div>
            <div class="field-row">
              <button class="btn primary" id="btn-mb-restore" ${restoreBackup ? "" : "disabled"}>${bi("开始恢复", "Start restore")}</button>
            </div>
            ${
              lastRestore
                ? `<div class="hint-text" style="margin-top:8px">${bi("上次恢复", "Last restore")}：「${esc(lastRestore.targetAlias)}」${lastRestore.mode === "overwrite" ? bi("覆盖", "overwrite") : bi("合并", "merge")} · ${esc(new Date(lastRestore.atMs).toLocaleString())} · ${bi("判定", "verdict")} <strong>${lastRestore.verdict === "success" ? bi("成功", "success") : lastRestore.verdict === "partial" ? bi("部分成功", "partial") : bi("失败", "failed")}</strong> · ${esc(lastRestore.detail)}</div>`
                : ""
            }
          </div>
        </div>
      </div>
    </main>
  `;
}

function renderSettingsStage(): string {
  if (!snapshot) return `<main class="stage"></main>`;
  const st = snapshot.settings;
  const upd = snapshot.updateState;
  const isChecking = upd?.status === "checking";
  const isUpdating = upd?.status === "downloading";
  const pct = Math.round((upd?.progress || 0) * 100);

  const noticeHtml = renderSubViewNotice();

  return `
    <main class="stage">
      <div class="stage-body">
        <div class="centered-canvas">
          <div class="canvas-header">
            <div>
              <h1>${t("settingsTitle", languagePref)}</h1>
              <p>MuseMux v${esc(snapshot.appVersion)} · ${isWinPlatform() ? "Native Windows Tauri + WebView2" : "Native macOS AppKit + WKWebView"}</p>
            </div>
          </div>
          ${noticeHtml}

          <div class="panel-card">
            <div class="panel-card-head">
              <div>
                <div class="panel-card-title">
                  ${ICO.sparkles} 软件更新
                  <span class="badge muted">当前 v${esc(snapshot.appVersion)}</span>
                  ${
                    upd?.hasUpdate && upd.latestVersion
                      ? `<span class="badge">新版本 v${esc(upd.latestVersion)}</span>`
                      : upd?.status === "up_to_date"
                        ? `<span class="badge ok">已是最新</span>`
                        : upd?.status === "error"
                          ? `<span class="badge muted">检查失败</span>`
                          : ""
                  }
                </div>
                <div class="panel-card-desc">${esc(upd?.message || "从 GitHub Releases（zgyi9023/musemux）检查新版本；有新版时下载更新包并校验 SHA-256，解压后手动替换，不会自动安装。")}</div>
              </div>
              <div class="field-row">
                <button class="btn sm" id="btn-check-updates" ${isChecking || isUpdating ? "disabled" : ""}>${ICO.refresh} ${isChecking ? "检查中…" : "检查更新"}</button>
                ${
                  upd?.hasUpdate
                    ? `<button class="btn sm primary" id="btn-open-update-modal-settings" ${isUpdating ? "disabled" : ""}>${ICO.download} ${isUpdating ? `下载中 ${pct}%` : "下载更新包"}</button>`
                    : ""
                }
              </div>
            </div>
            ${
              isUpdating
                ? `<div class="update-banner">
                    <div class="quota-row"><strong data-upd-progress-msg="1">${esc(upd?.message || "正在更新…")}</strong><span data-upd-progress-pct="1">${pct}%</span></div>
                    <div class="quota-bar"><div class="quota-fill" data-upd-progress-bar="1" style="width:${pct}%"></div></div>
                  </div>`
                : ""
            }
            ${upd?.hasUpdate && upd.releaseNotes ? `<div class="release-notes-box" data-no-i18n="1" style="margin-top:10px;max-height:160px;overflow:auto">${esc(pickLocalizedReleaseNotes(upd.releaseNotes, resolveLang(languagePref)).slice(0, 1200))}</div>` : ""}
            <div class="field-row" style="gap:8px;align-items:center;margin-top:8px">
              ${upd?.releaseUrl ? `<button class="btn sm" id="btn-open-release-url-settings">打开 Release 页</button>` : ""}
              <small>${upd?.checkedAtMs ? `上次检查：${esc(new Date(upd.checkedAtMs).toLocaleString())}（自动检查每 6 小时至多一次，结果缓存；失败下次启动重试）` : "尚未检查过更新"}</small>
            </div>
            <div class="toggle-row" style="border-top:1px solid var(--border);padding-top:10px">
              <div>
                <strong>自动检查更新</strong>
                <small>每 6 小时至多自动查一次 GitHub Releases（结果缓存，失败下次启动重试，失败原因常驻上方卡片）；接口限流时自动走备用通道确认版本。发现新版时界面提示并推一条系统通知（每个版本只推一次，受桌面通知开关控制）。不会自动下载或安装，下载校验 SHA-256 后由你确认手动替换，无校验文件不安装。</small>
              </div>
              <input type="checkbox" class="switch" id="set-auto-updates" ${st.autoCheckUpdates === true ? "checked" : ""} />
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">常规与保活</div>
            <div class="toggle-row">
              <div>
                <strong>工具权限自动审批（Muse 前台与后台保活账号）</strong>
                <small>自动点击授权按钮，严格拦截删除、退出、支付、改密等高危操作。</small>
              </div>
              <input type="checkbox" class="switch" id="set-auto-approve" ${st.autoApprove ? "checked" : ""} />
            </div>
            <div class="toggle-row">
              <div>
                <strong>${bi("群聊协议通道（优先）", "Group Protocol Channel (preferred)")}</strong>
                <small>${bi("群派活优先走协议 sidecar 的带名会话，发送前失败重试一次后回退页面 DOM；确认卡挂起等你决策，绝不自动批准。可在每个账号里单独关闭。", "Group dispatch prefers the protocol sidecar named session; pre-submit failures retry once then fall back to DOM. Approval cards suspend for your decision, never auto-approved. Can be disabled per account.")}</small>
              </div>
              <input type="checkbox" class="switch" id="set-protocol-group" ${st.protocolGroupEnabled !== false ? "checked" : ""} />
            </div>
            <div class="toggle-row">
              <div>
                <strong>${bi("全自动派活 API（本机）", "Auto Dispatch API (local)")}</strong>
                <small>${bi("开启后在本机 127.0.0.1:18422 提供带令牌的派活接口，指挥账号 Muse 经 SSH 调用即可给群成员派任务、查回复，无需手动粘贴。令牌在应用数据目录 dispatch-api-token（0600）。确认卡仍挂起等你决策，绝不自动批准。", "When on, exposes a token-authenticated dispatch API on 127.0.0.1:18422 so the main Muse can dispatch to group members over SSH without manual pasting. Token: dispatch-api-token (0600) in app data. Approval cards still suspend, never auto-approved.")}</small>
              </div>
              <input type="checkbox" class="switch" id="set-dispatch-api" ${st.dispatchApiEnabled === true ? "checked" : ""} />
            </div>
            ${(() => {
              const an = snapshot.approvalNotify;
              const wecomOn = approvalNotifyDraft.wecomEnabled ?? an?.wecomEnabled === true;
              const qqOn = approvalNotifyDraft.qqEnabled ?? an?.qqEnabled === true;
              const reminder = approvalNotifyDraft.reminder ?? an?.reminderMinutes ?? 10;
              const monitorAccountPage = approvalNotifyDraft.monitorAccountPage
                ?? an?.monitorAccountPageApprovals !== false;
              const qqMode = approvalNotifyDraft.qqMode ?? an?.qqMode ?? "webhook";
              const qqOfficial = qqMode === "official";
              const captureListening = an?.qqCaptureState === "listening";
              const botCredsSaved = an?.qqBotAppIdConfigured === true && an?.qqBotSecretConfigured === true;
              const botAnySaved = an?.qqBotAppIdConfigured === true || an?.qqBotSecretConfigured === true || an?.qqBotOpenIdConfigured === true;
              return `
            <div style="border-top:1px solid var(--border);padding-top:10px;margin-top:4px">
              <strong>审批通知接口（企业微信 / QQ）</strong>
              <div><small>各账号任务/单聊/账号页面出现确认卡时，Mac 汇聚后经下面接口通知你（可分别启停）：同一张卡每个接口只通知一次，超时未处理再提醒一次。摘要脱敏（账号、来源、截断概要、等待时长），不含完整内容/链接/密钥；地址与密钥只存本机 approval-notify.json（0600），不进同步与界面快照、不回显明文。通知只是提醒，不能批准确认卡。企业微信/QQ 开关、QQ 通知方式、监控账号页审批与超时提醒切换后立即保存；地址与密钥填写后点下方「保存通知接口」。</small></div>
              <div class="toggle-row">
                <div>
                  <strong>监控账号页审批</strong>
                  <small>默认开。轮询每个已登录账号自己的页面（含后台/休眠页面周期唤醒探测、已释放的冷账号轮流短暂唤醒探测，不占预热名额），不在任何群聊/单聊里的账号出现确认卡也会推 QQ/企业微信，并显示在手机审批页（标注「账号页面」）。边界：账号页卡没有协议编号，手机仅显示、按钮禁用，不能代批，需回 Mac 打开该账号页面处理；与群聊/单聊同一张卡只推一次。关闭后只监控群聊/单聊/记忆备份。此开关不改变「工具权限自动审批」——若自动审批开着，卡可能在探测前已被自动放行（日志会标注疑似自动放行）。${(an?.accountPagePendingCount ?? 0) > 0 ? `当前账号页待批 ${an?.accountPagePendingCount} 张。` : ""}</small>
                </div>
                <input type="checkbox" class="switch" id="an-monitor-account-page" ${monitorAccountPage ? "checked" : ""} />
              </div>
              <div class="toggle-row">
                <div>
                  <strong>企业微信群机器人</strong>
                  <small>${an?.wecomConfigured ? "已配置地址（输入框留空表示不修改，重新粘贴可更换）" : "在企业微信群里添加「群机器人」后，把 webhook 地址粘贴到下面"}</small>
                </div>
                <input type="checkbox" class="switch" id="an-wecom-enabled" ${wecomOn ? "checked" : ""} />
              </div>
              <div class="field-row" style="gap:8px">
                <input type="password" class="input" id="an-wecom-url" autocomplete="off" placeholder="${an?.wecomConfigured ? "已配置（留空不修改）" : "粘贴企业微信 webhook 地址（https://qyapi.weixin.qq.com/…）"}" value="${esc(approvalNotifyDraft.wecomUrl)}" style="flex:1;min-width:260px" />
                <button class="btn sm" id="btn-an-test-wecom" ${an?.wecomConfigured ? "" : "disabled"}>发送测试</button>
                ${an?.wecomConfigured ? `<button class="btn sm" id="btn-an-clear-wecom">清除</button>` : ""}
              </div>
              <div class="toggle-row">
                <div>
                  <strong>QQ 审批通知</strong>
                  <small>${qqOfficial ? "QQ 官方机器人私聊通知（推荐）：用开放平台机器人的 AppID/AppSecret 主动私聊你" : "通用 webhook：把 JSON 发到你自己的桥接/转发地址（旧配置保留，切回官方机器人不丢失）"}</small>
                </div>
                <input type="checkbox" class="switch" id="an-qq-enabled" ${qqOn ? "checked" : ""} />
              </div>
              <div class="field-row" style="gap:8px;align-items:center">
                <small>QQ 通知方式</small>
                <select id="an-qq-mode" class="select" style="min-width:260px">
                  <option value="official" ${qqOfficial ? "selected" : ""}>QQ 官方机器人（推荐）</option>
                  <option value="webhook" ${qqOfficial ? "" : "selected"}>通用 webhook（旧方式）</option>
                </select>
                <small>两种方式二选一发送，配置互不覆盖；切换后点「保存通知接口」生效。</small>
              </div>
              ${qqOfficial ? `
              <div><small>配置步骤：① QQ 开放平台 q.qq.com 创建机器人，接入方式选 <strong>WebSocket</strong>（不要填 Webhook 回调地址）；② 服务范围开通<strong>单聊</strong>，沙箱/开发设置里把自己加为测试用户（开发体验用户）；③ 在开发设置复制 AppID、生成 AppSecret，只填到下面并点「保存通知接口」（不要发到任何聊天）；④ <strong>扫码添加机器人</strong>：在开放平台机器人页点机器人名字旁的链接图标复制主页/添加链接，粘贴到下面生成二维码（本地离线生成，不外传），或导入开放平台的二维码图片，手机 QQ 扫码加好友；⑤ 点「捕获 openid」，3 分钟内给机器人发任意一条私聊消息，自动填入接收人；⑥ 打开上方 QQ 开关并保存，点「发送测试」，私聊收到即完成。主动私聊受官方频控（未认证 5 次/秒、30 次/分；同一好友 20 次/分、每天最多 1000 条），且必须先加好友并互动过；未加好友/拒收/无权限时测试会明确显示原因。</small></div>
              <div class="field-row" style="gap:8px;margin-top:8px">
                <input type="text" class="input" id="an-qqbot-appid" autocomplete="off" placeholder="${an?.qqBotAppIdConfigured ? "AppID 已配置（留空不修改）" : "AppID（开放平台开发设置里复制）"}" value="${esc(approvalNotifyDraft.qqBotAppId)}" style="flex:1;min-width:260px" />
              </div>
              <div class="field-row" style="gap:8px;margin-top:8px">
                <input type="password" class="input" id="an-qqbot-secret" autocomplete="off" placeholder="${an?.qqBotSecretConfigured ? "AppSecret 已配置（留空不修改，不回显）" : "AppSecret（只填这里，不要发聊天；只存本机 0600）"}" value="${esc(approvalNotifyDraft.qqBotSecret)}" style="flex:1;min-width:260px" />
              </div>

              <div style="margin-top:10px"><strong>扫码添加机器人</strong></div>
              <div><small>在 QQ 开放平台机器人页，点机器人名字旁的链接图标复制主页/添加链接，粘贴到下面：二维码在本机离线生成（不调用在线服务、不外传），链接只存本机 approval-notify.json（0600）。也可以导入开放平台保存的二维码图片直接展示。手机 QQ 扫码添加好友后，再走下面的 openid 捕获。</small></div>
              <div class="field-row" style="gap:8px;margin-top:8px">
                <input type="text" class="input" id="an-qqbot-addlink" autocomplete="off" placeholder="${an?.qqBotAddLinkConfigured ? "添加链接已保存（粘贴新链接可替换，留空不修改）" : "粘贴机器人主页/添加链接（开放平台机器人名字旁链接图标复制）"}" value="${esc(approvalNotifyDraft.qqBotAddLink)}" style="flex:1;min-width:260px" />
                <button class="btn sm" id="btn-an-import-qqbot-qr">导入二维码图片</button>
                <input type="file" id="an-qqbot-qr-file" accept="image/png,image/jpeg,image/webp" style="display:none" />
                ${(an?.qqBotAddLinkConfigured || an?.qqBotQrImageConfigured) ? `<button class="btn sm" id="btn-an-clear-qqbot-qr">清除二维码</button>` : ""}
              </div>
              <div class="field-row" style="gap:12px;margin-top:8px;align-items:flex-start">
                <div id="an-qqbot-qr-box" style="width:184px;height:184px;background:#fff;border:1px solid var(--border);border-radius:8px;padding:8px;box-sizing:border-box;display:flex;align-items:center;justify-content:center;overflow:hidden">${approvalNotifyDraft.qqBotAddLink.trim() ? makeQrSvg(approvalNotifyDraft.qqBotAddLink.trim()) : qqBotQrCache.qrImageDataUrl ? `<img src="${qqBotQrCache.qrImageDataUrl}" alt="机器人添加二维码" style="max-width:100%;max-height:100%" />` : qqBotQrCache.addLink ? makeQrSvg(qqBotQrCache.addLink) : `<small style="color:#666;text-align:center">粘贴添加链接或导入二维码图片后，这里显示二维码</small>`}</div>
                <div><small>${approvalNotifyDraft.qqBotAddLink.trim() ? "预览：粘贴的链接已生成二维码，点「保存通知接口」后长期保留；现在即可用手机 QQ 扫码添加。" : an?.qqBotQrImageConfigured ? "已保存导入的二维码图片，手机 QQ 扫码即可添加机器人好友。" : an?.qqBotAddLinkConfigured ? "已保存添加链接，二维码本地生成；手机 QQ 扫码即可添加机器人好友。" : "还没有二维码：粘贴链接（输入即预览，保存后保留）或导入图片，二选一即可。"}<br/>扫码添加后：点下方「捕获 openid」→ 给机器人发一条私聊消息 → 点「发送测试」。</small></div>
              </div>
              <div class="field-row" style="gap:8px;margin-top:8px">
                <input type="password" class="input" id="an-qqbot-openid" autocomplete="off" placeholder="${an?.qqBotOpenIdConfigured ? "接收人 openid 已配置（留空不修改）" : "接收人 openid（点右侧捕获自动填入，也可手动粘贴；不是 QQ 号）"}" value="${esc(approvalNotifyDraft.qqBotOpenId)}" style="flex:1;min-width:260px" />
                <button class="btn sm" id="btn-an-capture-qqbot" ${botCredsSaved ? "" : "disabled"}>${captureListening ? "停止捕获" : "捕获 openid"}</button>
                <button class="btn sm" id="btn-an-test-qq" ${an?.qqBotConfigured ? "" : "disabled"}>发送测试</button>
                ${botAnySaved ? `<button class="btn sm" id="btn-an-clear-qqbot">清除机器人配置</button>` : ""}
              </div>
              ${an?.qqCaptureMessage ? `<div><small>捕获状态：${esc(an.qqCaptureMessage)}</small></div>` : `<div><small>${botCredsSaved ? "AppID/AppSecret 已保存，可点「捕获 openid」；捕获期间请勿让其他程序同时连同一机器人。" : "先填 AppID/AppSecret 并点「保存通知接口」，「捕获 openid」才会可用。"}</small></div>`}
              ` : `
              <div class="field-row" style="gap:8px">
                <input type="password" class="input" id="an-qq-url" autocomplete="off" placeholder="${an?.qqConfigured ? "已配置（留空不修改）" : "粘贴 QQ webhook 地址（https://…）"}" value="${esc(approvalNotifyDraft.qqUrl)}" style="flex:1;min-width:260px" />
                <button class="btn sm" id="btn-an-test-qq" ${an?.qqConfigured ? "" : "disabled"}>发送测试</button>
                ${an?.qqConfigured ? `<button class="btn sm" id="btn-an-clear-qq">清除</button>` : ""}
              </div>
              <div class="field-row" style="gap:8px;margin-top:8px">
                <input type="password" class="input" id="an-qq-secret" autocomplete="off" placeholder="${an?.qqSecretConfigured ? "QQ 密钥已配置（留空不修改）" : "QQ 密钥（可选，发送时带 X-MuseMux-Secret 与 HMAC 签名头）"}" value="${esc(approvalNotifyDraft.qqSecret)}" style="flex:1;min-width:260px" />
              </div>
              <div><small>通用 webhook 请求为 JSON（含 account/summary/waitingMinutes 与 text.content）。官方机器人配置如已填写会被保留，切回「QQ 官方机器人」即可继续用。</small></div>
              `}
              <div class="toggle-row">
                <div>
                  <strong>超时未处理提醒</strong>
                  <small>首次通知后仍未处理时，每个接口再提醒一次；关闭则只通知一次。</small>
                </div>
                <select id="an-reminder" class="select" style="min-width:205px">
                  ${[0, 5, 10, 30, 60].map((v) => `<option value="${v}" ${reminder === v ? "selected" : ""}>${v === 0 ? "关闭" : `${v} 分钟后提醒一次`}</option>`).join("")}
                </select>
              </div>
              <div class="field-row" style="gap:8px;align-items:center">
                <button class="btn sm primary" id="btn-an-save">保存通知接口</button>
                ${an?.lastResult ? `<small>最近结果：${esc(an.lastResult)}</small>` : `<small>填好后先点「保存通知接口」，再点对应「发送测试」确认收到。</small>`}
              </div>
            </div>`;
            })()}
            ${(() => {
              const autoPl = snapshot.plugins.find((p) => p.id === "builtin-auto-approve");
              const preferSingle = autoPl?.config?.preferSingleAllow !== false;
              return `
                <div class="toggle-row">
                  <div>
                    <strong>${bi("自动审批策略", "Auto-Approve Strategy")}</strong>
                    <small>${bi("默认优先点击「允许一次」；也可切换为优先点击「总是允许 / 始终允许」（仍严格拦截高危操作）。", "Defaults to clicking Allow Once; can switch to prefer Always Allow (high-risk actions remain blocked).")}</small>
                  </div>
                  <select id="set-auto-approve-mode" class="select" style="min-width:205px">
                    <option value="single" ${preferSingle ? "selected" : ""}>${bi("优先「允许一次」（推荐）", "Prefer Allow Once (Recommended)")}</option>
                    <option value="always" ${!preferSingle ? "selected" : ""}>${bi("优先「总是允许」", "Prefer Always Allow")}</option>
                  </select>
                </div>
              `;
            })()}
            <div class="toggle-row">
              <div>
                <strong>同网络最大预热账号数</strong>
                <small>未单独配置代理的账号共用同一网络出口；默认最多预热 2 个最近使用的账号，兼顾秒切与账号安全。配置了独立代理的账号不受此上限限制。</small>
              </div>
              <select id="set-same-proxy-limit" class="select" style="min-width:205px">
                ${[
                  { v: 1, label: "仅当前 1 个（最稳妥）" },
                  { v: 2, label: "最多 2 个（推荐）" },
                  { v: 3, label: "最多 3 个（更流畅）" },
                  { v: 8, label: "最多 8 个（全预热）" },
                ]
                  .map((opt) => {
                    const cur = st.isolateSameProxyKeepAlive ? 1 : (st.sameProxyWarmLimit ?? 2);
                    const matched = cur === opt.v || (opt.v === 8 && cur > 3);
                    return `<option value="${opt.v}" ${matched ? "selected" : ""}>${opt.label}</option>`;
                  })
                  .join("")}
              </select>
            </div>
            <div class="toggle-row">
              <div>
                <strong>后台账号静默休眠（降低同 IP 风控）</strong>
                <small>切走后自动暂停隐藏账号的后台长连接与心跳请求，减少同网络下的并发活动并节省内存与电量；切回时自动无感恢复。</small>
              </div>
              <input type="checkbox" class="switch" id="set-pause-bg-conns" ${st.pauseBackgroundConnections !== false ? "checked" : ""} />
            </div>
            <div class="toggle-row">
              <div>
                <strong>立即释放后台内存</strong>
                <small>立即卸载所有非当前展示的后台 WebView 进程以释放内存（账号登录态与 Cookie 会完整保留在本地磁盘）。</small>
              </div>
              <button class="btn sm" id="btn-free-bg-memory">${ICO.zap} 释放内存</button>
            </div>
            <div class="toggle-row">
              <div>
                <strong>后台任务完成与授权提醒（macOS 系统通知）</strong>
                <small>当后台或最小化的 Muse 账号完成回复，或等待授权确认时，发送系统通知，点击直达对应账号。</small>
              </div>
              <input type="checkbox" class="switch" id="set-desktop-notify" ${st.desktopNotifications !== false ? "checked" : ""} />
            </div>
            <div class="toggle-row">
              <div>
                <strong>关闭窗口时最小化到系统托盘</strong>
                <small>保留菜单栏快捷入口与后台保活状态。</small>
              </div>
              <input type="checkbox" class="switch" id="set-tray" ${st.minimizeToTray ? "checked" : ""} />
            </div>
            <div class="toggle-row">
              <div>
                <strong>后台静默保活 / 额度巡检间隔</strong>
                <small>设为 0 表示仅手动刷新。</small>
              </div>
              <select id="set-sync-interval" class="select" style="width:140px">
                ${[0, 5, 15, 30, 60]
                  .map(
                    (m) =>
                      `<option value="${m}" ${st.silentSyncIntervalMins === m ? "selected" : ""}>${m === 0 ? "仅手动 (0)" : `每 ${m} 分钟`}</option>`
                  )
                  .join("")}
              </select>
            </div>
            <div class="toggle-row">
              <div>
                <strong>${t("settingsLangTitle", languagePref)}</strong>
                <small>${t("settingsLangDesc", languagePref)}</small>
              </div>
              <select id="set-language" class="select" style="width:140px">
                <option value="auto" ${languagePref === "auto" ? "selected" : ""}>${t("settingsLangAuto", languagePref)}</option>
                <option value="zh-CN" ${languagePref === "zh-CN" ? "selected" : ""}>简体中文</option>
                <option value="en-US" ${languagePref === "en-US" ? "selected" : ""}>English</option>
              </select>
            </div>
            <div class="toggle-row">
              <div>
                <strong>${t("settingsThemeTitle", languagePref)}</strong>
                <small>${t("settingsThemeDesc", languagePref)}</small>
              </div>
              <select id="set-theme" class="select" style="width:140px">
                <option value="system" ${st.theme === "system" ? "selected" : ""}>${t("settingsThemeAuto", languagePref)}</option>
                <option value="light" ${st.theme === "light" ? "selected" : ""}>${t("settingsThemeLight", languagePref)}</option>
                <option value="dark" ${st.theme === "dark" ? "selected" : ""}>${t("settingsThemeDark", languagePref)}</option>
              </select>
            </div>
            <div class="toggle-row">
              <div>
                <strong>${bi("随头像动态强调色（可选）", "Dynamic Avatar Accent (Optional)")}</strong>
                <small>${bi("开启后自动提取当前 Muse 头像主色调微调界面强调色；关闭则保持默认主题色。", "Subtly adapts accent color from active Muse avatar; off keeps default accent.")}</small>
              </div>
              <input type="checkbox" class="switch" id="set-dynamic-accent" ${dynamicAvatarAccent ? "checked" : ""} />
            </div>
            <div class="toggle-row">
              <div>
                <strong>${t("settingsPinTitle", languagePref)}</strong>
                <small>${t("settingsPinDesc", languagePref)}</small>
              </div>
              <div class="field-row" style="gap:6px">
                <button class="btn sm" id="btn-open-pin-setup">${ICO.lock} ${privacyPin ? t("settingsPinChange", languagePref) : t("settingsPinSet", languagePref)}</button>
                ${privacyPin ? `<button class="btn sm" id="btn-settings-lock-now">${t("settingsPinLockNow", languagePref)}</button>` : ""}
                ${privacyPin ? `<button class="btn sm danger" id="btn-clear-pin">${t("settingsPinClear", languagePref)}</button>` : ""}
              </div>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">Muse 站点选择器适配器覆盖（高级）</div>
            <div class="panel-card-desc">当 muse.ai 前端 DOM 更新导致群聊无法定位输入框或回复区域时，可在此覆盖选择器配置（JSON 数组）。</div>
            <textarea id="site-adapters-json" class="textarea mono" rows="8" placeholder="留空表示使用内置 Muse 适配规则…">${esc(snapshot.siteAdapters.overrideJson || JSON.stringify(snapshot.siteAdapters.adapters[0], null, 2))}</textarea>
            <div class="field-row">
              <button class="btn primary" id="btn-save-adapters">保存适配覆盖</button>
              <button class="btn" id="btn-reset-adapters">恢复默认</button>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-head">
              <div>
                <div class="panel-card-title">${ICO.github} 开源仓库与反馈</div>
                <div class="panel-card-desc">喜欢欢迎点个 Star 支持，有新需求或问题欢迎提交 Issue。</div>
              </div>
              <div class="field-row">
                <button class="btn sm primary" data-open-url="${GITHUB_REPO_URL}">${ICO.github} Star</button>
                <button class="btn sm" data-open-url="${resolveLang(languagePref) === "en-US" ? COMMUNITY_URL_EN : COMMUNITY_URL_ZH}">${ICO.accounts} ${bi("交流群", "Community")}</button>
                <button class="btn sm" data-open-url="${GITHUB_ISSUE_URL}">${ICO.messageCircle} ${bi("提 Issue", "Issue")}</button>
                <button class="btn sm" id="btn-open-donate-modal">${bi("打赏支持", "Support")}</button>
              </div>
            </div>
          </div>

          <div class="panel-card">
            <div class="panel-card-title">本地数据目录</div>
            <div class="hint-text">数据目录：<code>${esc(snapshot.userDataDir)}</code><br/>Skills 目录：<code>${esc(snapshot.skillsDir)}</code></div>
          </div>
        </div>
      </div>
    </main>
  `;
}

// ------------------------------------------------------------------ Modals

function renderModal(): string {
  if (!modal || !snapshot) return "";

  const modalBackdropCls = modalNeedsAnim ? "modal-backdrop animate-in" : "modal-backdrop";
  const modalBoxCls = modalNeedsAnim ? "modal-box animate-in" : "modal-box";

  if (modal.kind === "relay") {
    const rm = modal;
    const cfg = snapshot.settings.relay || {
      enabled: false,
      port: 17420,
      token: "",
      relayUrl: "",
      roomId: "",
      e2eeKey: "",
      mobileBaseUrl: "",
    };
    const st = snapshot.relayState;
    const lanUrls = st?.lanUrls || [];
    const safeIdx = Math.min(rm.selectedLanIdx, Math.max(0, lanUrls.length - 1));
    const activeLanBase = lanUrls[safeIdx] || "";
    const activeLanPairUrl = activeLanBase && cfg.token ? `${activeLanBase}/#pair=${cfg.token}` : st?.pairUrl || "";
    const remotePairUrl = st?.remotePairUrl || "";
    const boundDevices = cfg.devices || [];
    const boundOnline = new Set(st?.boundOnlineDeviceIds || []);
    const pendingPairing = st?.pendingPairing || null;
    const androidPayload = st?.androidPairPayload || "";
    const fmtMs = (ms?: number | null) =>
      ms ? new Date(ms).toLocaleString() : "—";
    const androidSection = `
      <div style="border:1px solid var(--border);border-radius:12px;padding:12px;display:flex;flex-direction:column;gap:10px">
        <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap">
          <div>
            <div style="font-weight:650;font-size:13.5px">Android App 设备绑定（远程派活与审批）</div>
            <div class="hint-text">一次性配对码 + 两端校验码核对 + 本机确认后绑定；手机可派活/查状态/催办，不能看对话、不能操作终端/文件，可单设备撤销。确认卡审批需在下方单独开启。</div>
          </div>
          ${
            androidPayload || pendingPairing
              ? `<button class="btn sm" id="btn-cancel-android-pair">取消配对</button>`
              : `<button class="btn sm primary" id="btn-start-android-pair" ${cfg.enabled && cfg.relayUrl ? "" : "disabled"}>添加 Android 设备</button>`
          }
        </div>
        ${
          pendingPairing
            ? `<div style="background:var(--panel-subtle);border-radius:10px;padding:12px;text-align:center">
                <div style="font-weight:650">「${esc(pendingPairing.deviceName)}」正在请求绑定</div>
                <div class="hint-text">请核对手机上显示的校验码与下方一致，再点确认绑定：</div>
                <div style="font-size:34px;font-weight:800;letter-spacing:6px;margin:6px 0">${esc(pendingPairing.sas)}</div>
                <div style="display:flex;gap:8px;justify-content:center">
                  <button class="btn sm primary" id="btn-confirm-pairing">校验码一致，确认绑定</button>
                  <button class="btn sm" id="btn-reject-pairing">拒绝</button>
                </div>
              </div>`
            : androidPayload
              ? `<div class="relay-qr-wrap">
                  <div class="relay-qr-box">${makeQrSvg(androidPayload)}</div>
                  <div class="relay-qr-info">
                    <div style="font-weight:650;font-size:13.5px">用 MuseMux Android App 扫码绑定</div>
                    <div class="hint-text">配对码 5 分钟内有效、只能用一次（${esc(fmtMs(st?.androidPairExpiresAtMs))} 前）。扫码后手机与本机会各显示 6 位校验码，核对一致后在本机确认。</div>
                    <div class="hint-text">无法扫码时在手机手输：短码 <strong style="font-size:15px;letter-spacing:2px">${esc(st?.androidManualCode || "")}</strong>（安全性弱于扫码）</div>
                    <div class="relay-url-box">中继 ${esc(cfg.relayUrl)}<br/>房间 ${esc(cfg.roomId)}</div>
                  </div>
                </div>`
              : `<div class="hint-text">${cfg.enabled ? (cfg.relayUrl ? "点「添加 Android 设备」生成一次性配对二维码。" : "先在上方填写并保存中继地址。") : "先开启上方手机互联开关（默认关闭，开启后才会连接中继）。"}</div>`
        }
        ${
          boundDevices.length
            ? `<div style="display:flex;flex-direction:column;gap:6px">
                ${boundDevices
                  .map(
                    (d) => `<div style="display:flex;align-items:center;justify-content:space-between;gap:10px;background:var(--panel-subtle);border-radius:10px;padding:8px 10px">
                      <div>
                        <span style="font-weight:650">${esc(d.deviceName)}</span>
                        <span class="hint-text">${boundOnline.has(d.deviceId) ? "● 在线" : "○ 离线"} · 绑定于 ${esc(fmtMs(d.createdAtMs))} · 最近连接 ${esc(fmtMs(d.lastSeenAtMs))}</span>
                      </div>
                      <button class="btn sm" data-revoke-device="${esc(d.deviceId)}" data-device-name="${esc(d.deviceName)}">撤销</button>
                    </div>`
                  )
                  .join("")}
              </div>`
            : `<div class="hint-text">尚无已绑定设备。</div>`
        }
        <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;background:var(--panel-subtle);border-radius:10px;padding:10px">
          <div>
            <div style="font-weight:650">允许已绑定手机审批确认卡</div>
            <div class="hint-text">默认关闭。开启后，绑定手机可查看待确认详情（账号/操作/摘要）并批准或拒绝——公网中继与局域网直连均可：局域网下审批详情与决定走同一套端到端加密通道（P-256 ECDH + AES-GCM），决定经设备密钥签名（含 nonce 防重放）、手机一次点选即提交并留痕，超时不自动批准。关闭后确认卡只能在本机处理。</div>
          </div>
          <button class="btn sm ${cfg.allowRemoteApproval ? "primary" : ""}" id="btn-toggle-remote-approval">${cfg.allowRemoteApproval ? "已开启 · 点击关闭" : "开启远程审批"}</button>
        </div>
        ${
          (snapshot.approvalAudit || []).length
            ? `<div style="display:flex;flex-direction:column;gap:6px">
                <div style="font-weight:650">远程审批记录（最近 ${Math.min(10, (snapshot.approvalAudit || []).length)} 条）</div>
                ${[...(snapshot.approvalAudit || [])].slice(-10).reverse().map((a) => `
                  <div style="background:var(--panel-subtle);border-radius:10px;padding:8px 10px">
                    <div><span style="font-weight:650">${esc(a.member)}</span> · ${esc(a.group)} · ${esc(a.decisionLabel)} <span class="hint-text">${esc(a.result === "resumed" ? "已继续" : a.result === "waiting_again" ? "又有新确认卡" : a.result === "error" ? "恢复失败" : "已受理")}</span></div>
                    <div class="hint-text">${esc(fmtMs(a.atMs))} · ${esc(a.deviceName)} · ${esc(a.summary.slice(0, 80))}</div>
                  </div>`).join("")}
              </div>`
            : `<div class="hint-text">暂无远程审批记录。</div>`
        }
      </div>
    `;

    const loginSyncChecked = new Set(rm.loginSyncChecked || []);
    const loginSyncDeviceId =
      rm.loginSyncDeviceId && boundDevices.some((d) => d.deviceId === rm.loginSyncDeviceId)
        ? rm.loginSyncDeviceId
        : boundDevices[0]?.deviceId || "";
    const syncedLogins = snapshot.syncedLogins || [];
    const loginSyncOffer = snapshot.loginSyncOffer || null;
    const statusLabel = (s: string) =>
      s === "active" ? "手机已登录" : s === "logout_pending" ? "待手机上线执行登出" : "已失效（手机已登出）";
    const loginSyncSection = `
      <div style="border:1px solid var(--border);border-radius:12px;padding:12px;display:flex;flex-direction:column;gap:10px">
        <div>
          <div style="font-weight:650;font-size:13.5px">同步登录态到手机（手动 · 仅局域网）</div>
          <div class="hint-text">默认关闭、不会自动同步。每次都要在这里逐个勾选账号并确认，手机在同一局域网（或 Tailscale）内点「接收」后，经端到端加密通道一次性交付，手机本机模式即可免重登。公网中继禁止传输 Cookie。只传 muse.ai / meta.com 的必要登录 Cookie，不传密码、不传其他站点。</div>
          <div class="hint-text" style="color:var(--danger,#c0392b)">风险：同步后手机持有这些账号的登录钥匙；双设备同时在线可能触发平台风控；手机丢失/被盗时，拿到手机的人可能直接进入这些账号。可在下方「手机登录态管理」随时让手机登出。</div>
        </div>
        ${
          boundDevices.length === 0
            ? `<div class="hint-text">尚无已绑定设备：先在「公网加密中继」页「添加 Android 设备」完成一次绑定，之后局域网直连即可同步。</div>`
            : `
        <div class="field" style="margin:0">
          <label>目标手机（已绑定设备）</label>
          <select id="m-login-sync-device" class="input">
            ${boundDevices.map((d) => `<option value="${esc(d.deviceId)}" ${d.deviceId === loginSyncDeviceId ? "selected" : ""}>${esc(d.deviceName)}${boundOnline.has(d.deviceId) ? " · 在线" : ""}</option>`).join("")}
          </select>
        </div>
        <div style="display:flex;flex-direction:column;gap:6px">
          <div class="hint-text">勾选要同步的账号（默认不勾选任何账号，包括新加的账号）：</div>
          ${(snapshot.accounts || []).map((a) => `
            <label style="display:flex;align-items:center;gap:8px;background:var(--panel-subtle);border-radius:10px;padding:8px 10px;cursor:pointer">
              <input type="checkbox" data-login-sync-account="${esc(a.id)}" ${loginSyncChecked.has(a.id) ? "checked" : ""} />
              <span style="font-weight:650">${esc(a.alias)}</span>
              <span class="hint-text">${a.authState === "logged_out" ? "Mac 上未登录（同步会失败）" : "Mac 上已登录"}${syncedLogins.some((r) => r.deviceId === loginSyncDeviceId && r.accountId === a.id && r.status === "active") ? " · 已同步到该手机" : ""}</span>
            </label>`).join("")}
        </div>
        ${
          loginSyncOffer
            ? `<div style="background:var(--panel-subtle);border-radius:10px;padding:10px">
                <div style="font-weight:650">等待手机接收：${esc(loginSyncOffer.accountAliases.join("、"))} → ${esc(loginSyncOffer.deviceName)}</div>
                <div class="hint-text">请在 5 分钟内（${esc(fmtMs(loginSyncOffer.expiresAtMs))} 前）让手机与本机同一局域网，在手机 MuseMux「设置 → 同步登录态」点「接收同步登录态」。超时或取消后需重新勾选确认。</div>
                <button class="btn sm" id="btn-cancel-login-sync" style="margin-top:6px">取消本次同步</button>
              </div>`
            : `<button class="btn sm primary" id="btn-create-login-sync" ${loginSyncChecked.size ? "" : "disabled"}>确认并同步勾选的 ${loginSyncChecked.size} 个账号到手机</button>`
        }`
        }
        <div style="border-top:1px solid var(--border);padding-top:10px;display:flex;flex-direction:column;gap:6px">
          <div style="font-weight:650;font-size:13.5px">手机登录态管理</div>
          <div class="hint-text">「让手机登出」只是清除手机本机保存的同步登录态，让该账号在手机上失效；不注销账号本身、不影响 Mac 登录。服务端会话彻底失效需改密码或在平台「登出所有设备」，Mux 不代做。手机离线时指令排队，下次连接（中继或局域网）先执行再回报。</div>
          ${
            syncedLogins.length === 0
              ? `<div class="hint-text">还没有账号同步到手机。</div>`
              : syncedLogins.map((r) => `
              <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;background:var(--panel-subtle);border-radius:10px;padding:8px 10px">
                <div>
                  <span style="font-weight:650">${esc(r.accountAlias)}</span>
                  <span class="hint-text">→ ${esc(r.deviceName)} · 同步于 ${esc(fmtMs(r.syncedAtMs))} · ${esc(statusLabel(r.status))}${r.loggedOutAtMs ? ` · ${esc(fmtMs(r.loggedOutAtMs))}` : ""}</span>
                </div>
                ${r.status === "active" ? `<button class="btn sm" data-phone-logout="${esc(r.accountId)}" data-device-id="${esc(r.deviceId)}" data-alias="${esc(r.accountAlias)}">让手机登出</button>` : ""}
              </div>`).join("")
          }
          ${
            boundDevices.filter((d) => syncedLogins.some((r) => r.deviceId === d.deviceId && r.status === "active")).map((d) => `
              <button class="btn sm" data-phone-logout-all="${esc(d.deviceId)}" data-device-name="${esc(d.deviceName)}">让「${esc(d.deviceName)}」全部已同步账号登出</button>`).join("")
          }
        </div>
        ${
          (snapshot.loginSyncAudit || []).length
            ? `<div style="display:flex;flex-direction:column;gap:6px">
                <div style="font-weight:650">登录态同步记录（最近 ${Math.min(8, (snapshot.loginSyncAudit || []).length)} 条，不含 Cookie）</div>
                ${[...(snapshot.loginSyncAudit || [])].slice(-8).reverse().map((a) => `
                  <div class="hint-text">${esc(fmtMs(a.atMs))} · ${esc(a.action)} · ${esc(a.accountAliases.join("、") || "—")} → ${esc(a.deviceName)}${a.detail ? ` · ${esc(a.detail)}` : ""}</div>`).join("")}
              </div>`
            : ""
        }
      </div>
    `;
    const statusBadge = !cfg.enabled
      ? `<span class="relay-status-pill">未开启</span>`
      : rm.tab === "remote"
        ? st?.remoteConnected
          ? `<span class="relay-status-pill ok">● 公网加密中继已连接${st.connectedPeers > 0 ? ` · ${st.connectedPeers} 台手机在线` : ""}</span>`
          : `<span class="relay-status-pill">${cfg.relayUrl ? "正在连接公网中继…" : "未填写中继地址"}</span>`
        : st?.running
          ? `<span class="relay-status-pill ok">● 局域网服务运行中 (端口 ${st.port})</span>`
          : `<span class="relay-status-pill">正在启动局域网服务…</span>`;

    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="${modalBoxCls}" style="max-width:560px">
          <div class="modal-head">
            <span>${ICO.phone} 手机互联 · Muse Relay</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body" style="gap:14px">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:12px">
              <div>
                <div style="font-weight:650;font-size:14px">启用手机端远程连接</div>
                <div class="hint-text">电脑保持开机时，手机浏览器扫码即可像 App 一样控制所有 Muse 账号与群聊</div>
              </div>
              <button class="btn sm ${cfg.enabled ? "primary" : ""}" id="btn-relay-toggle">
                ${cfg.enabled ? "已开启 · 点击关闭" : "立即开启"}
              </button>
            </div>

            <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap">
              <div class="seg-group">
                <button class="seg-btn ${rm.tab === "lan" ? "active" : ""}" id="btn-relay-tab-lan">局域网 / Tailscale 直连</button>
                <button class="seg-btn ${rm.tab === "remote" ? "active" : ""}" id="btn-relay-tab-remote">公网加密中继 (4G/5G)</button>
              </div>
              ${statusBadge}
            </div>

            ${st?.error ? `<div class="msg-err">${esc(st.error)}</div>` : ""}

            ${
              rm.tab === "lan"
                ? `
              ${
                cfg.enabled && activeLanPairUrl
                  ? `
                <div class="relay-qr-wrap">
                  <div class="relay-qr-box">${makeQrSvg(activeLanPairUrl)}</div>
                  <div class="relay-qr-info">
                    <div style="font-weight:650;font-size:13.5px">用 MuseMux App 内扫码局域网直连（或手机浏览器打开，可添加到主屏幕）</div>
                    ${
                      lanUrls.length > 1
                        ? `<div class="field" style="margin:0">
                            <select id="m-relay-lan-select" class="input" style="padding:5px 8px;font-size:12px">
                              ${lanUrls
                                .map(
                                  (u, i) =>
                                    `<option value="${i}" ${i === safeIdx ? "selected" : ""}>${esc(u)}${u.includes("100.") ? " (Tailscale)" : ""}</option>`
                                )
                                .join("")}
                            </select>
                          </div>`
                        : ""
                    }
                    <div class="relay-url-box">${esc(activeLanPairUrl)}</div>
                    <div style="display:flex;gap:8px;flex-wrap:wrap">
                      <button class="btn sm primary" id="btn-copy-lan-pair">复制配对链接</button>
                      <button class="btn sm" id="btn-open-lan-preview">本机浏览器预览</button>
                    </div>
                  </div>
                </div>
              `
                  : `<div class="hint-text" style="padding:18px;text-align:center;background:var(--panel-subtle);border-radius:12px">点击上方「立即开启」后，将自动生成局域网 / Tailscale 扫码配对二维码。</div>`
              }
              <div class="field" style="display:flex;flex-direction:row;align-items:center;gap:10px;margin:0">
                <label style="margin:0;white-space:nowrap">监听端口</label>
                <input id="m-relay-port" class="input" type="number" min="1024" max="65535" value="${esc(rm.portInput)}" style="width:110px" />
                <button class="btn sm" id="btn-save-relay-port">应用端口</button>
                <span class="hint-text">手机需与电脑在同一 Wi-Fi 或 Tailscale 虚拟局域网；App 内扫此码直连，扫中继码则走公网加密中继。已绑定设备在局域网直连下也可审批确认卡（详情与决定端到端加密+签名）；未绑定设备请先在公网中继页「添加设备」绑定一次。连不上时检查 Mac 防火墙是否允许 MuseMux 接入连接</span>
              </div>
            `
                : `
              <div class="field" style="margin:0">
                <label>Cloudflare Worker 中继地址（AES-256-GCM 端到端加密，服务器看不到明文）</label>
                <div style="display:flex;gap:8px;flex-wrap:wrap">
                  <input id="m-relay-url" class="input mono" value="${esc(rm.relayUrlInput)}" placeholder="例如：https://relay.example.com（workers.dev 的 WS 可能被账号策略拦截，建议绑自定义域名）" style="flex:1;min-width:220px" />
                  <button class="btn sm" id="btn-test-relay-url" ${rm.testing ? "disabled" : ""}>${rm.testing ? "检测中…" : "测试中继"}</button>
                  <button class="btn sm primary" id="btn-save-relay-url" ${rm.testing ? "disabled" : ""}>保存并连接</button>
                </div>
                <div class="hint-text">
                  免费自建（每天 10 万次免费请求，支持直接粘贴 https:// 或 wss://）：
                  <a href="#" data-open-url="https://github.com/zgyi9023/musemux/tree/main/relay-worker">查看 1 分钟部署说明</a>
                </div>
              </div>

              ${
                rm.diagResult
                  ? `<div class="relay-diag-card ${rm.diagResult.ok ? "ok" : "err"}">
                      <div class="relay-diag-head">
                        <span>${rm.diagResult.ok ? "✅" : "❌"} ${esc(rm.diagResult.summary)}</span>
                      </div>
                      <div class="relay-diag-steps">
                        ${rm.diagResult.steps
                          .map(
                            (step) => `
                            <div class="relay-diag-step ${step.ok ? "ok" : "err"}">
                              <span class="relay-diag-dot">${step.ok ? "✓" : "✕"}</span>
                              <span class="relay-diag-lbl">${esc(step.label)}</span>
                              <span class="relay-diag-det">${esc(step.detail)}</span>
                            </div>`
                          )
                          .join("")}
                      </div>
                      ${rm.diagResult.hint ? `<div class="relay-diag-hint">💡 ${esc(rm.diagResult.hint)}</div>` : ""}
                    </div>`
                  : ""
              }

              <div class="relay-trouble-box">
                <button class="relay-trouble-toggle" id="btn-toggle-troubleshoot" type="button">
                  <span>🔧 部署报错 / 不确定好没好？粘贴终端输出一键排障</span>
                  <span>${rm.troubleshootOpen ? "▴" : "▾"}</span>
                </button>
                ${
                  rm.troubleshootOpen
                    ? `<div class="relay-trouble-body">
                        <textarea id="m-relay-troubleshoot" class="input textarea mono" rows="3" placeholder="把终端的报错信息（如 ✘ [ERROR] ...）或部署后打印的网址整段粘贴到这里…">${esc(rm.troubleshootInput || "")}</textarea>
                        <div style="display:flex;gap:8px;align-items:center;justify-content:space-between;flex-wrap:wrap">
                          <span class="hint-text">自动识别常见部署报错，或自动提取网址并实测连通性</span>
                          <button class="btn sm primary" id="btn-run-troubleshoot" ${rm.testing ? "disabled" : ""}>立即诊断</button>
                        </div>
                        ${
                          rm.troubleshootOutcome
                            ? `<div class="relay-diag-card ${rm.troubleshootOutcome.status}">
                                <div class="relay-diag-head">${
                                  rm.troubleshootOutcome.status === "ok"
                                    ? "✅"
                                    : rm.troubleshootOutcome.status === "warn"
                                      ? "⚠️"
                                      : "❌"
                                } ${esc(rm.troubleshootOutcome.title)}</div>
                                <div class="relay-diag-hint" style="margin-top:4px"><strong>原因：</strong>${esc(rm.troubleshootOutcome.reason)}</div>
                                <div class="relay-diag-hint" style="margin-top:4px"><strong>解决：</strong>${esc(rm.troubleshootOutcome.solution)}</div>
                                ${
                                  rm.troubleshootOutcome.fixCommand
                                    ? `<div class="relay-cmd-row">
                                        <code>${esc(rm.troubleshootOutcome.fixCommand)}</code>
                                        <button class="btn sm" id="btn-copy-fix-cmd" data-cmd="${esc(rm.troubleshootOutcome.fixCommand)}">复制命令</button>
                                      </div>`
                                    : ""
                                }
                              </div>`
                            : ""
                        }
                      </div>`
                    : ""
                }
              </div>
              ${androidSection}
              ${
                cfg.enabled && remotePairUrl
                  ? `
                <div class="relay-qr-wrap">
                  <div class="relay-qr-box">${makeQrSvg(remotePairUrl)}</div>
                  <div class="relay-qr-info">
                    <div style="font-weight:650;font-size:13.5px">旧版手机网页配对码（legacy）</div>
                    <div class="hint-text">⚠️ 此码等同密码：拿到它的人可完整控制所有账号（含批准确认卡），勿截图外传。Android App 请用上方设备绑定。加密密钥仅保存在二维码与本地设备中，中继服务器仅转发密文。</div>
                    <div class="relay-url-box">${esc(remotePairUrl)}</div>
                    <div style="display:flex;gap:8px;flex-wrap:wrap">
                      <button class="btn sm primary" id="btn-copy-remote-pair">复制外网配对链接</button>
                    </div>
                  </div>
                </div>
              `
                  : `<div class="hint-text" style="padding:16px;text-align:center;background:var(--panel-subtle);border-radius:12px">旧版手机网页（legacy）配对码需自托管手机端页面后生成；Android App 绑定不需要，直接用上方「添加 Android 设备」。</div>`
              }
            `
            }
            ${loginSyncSection}
            <div class="hint-text" style="margin-top:10px;font-size:11.5px;opacity:.85">安全提示：配对凭证保存在二维码链接与手机本地存储中，共享屏幕或更换设备后建议点击下方「重置配对密钥」立即作废旧令牌。</div>
          </div>
          <div class="modal-foot" style="justify-content:space-between">
            <button class="btn sm" id="btn-reset-relay-secrets" title="立即作废旧二维码与已配对手机">重置配对密钥</button>
            <button class="btn primary" id="btn-cancel-modal">完成</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "donate") {
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="${modalBoxCls}" style="max-width:360px">
          <div class="modal-head">
            <span>${bi("微信打赏支持", "WeChat Support")}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body" style="align-items:center;text-align:center;gap:12px">
            <img src="./assets/wechat-donate.png" alt="${bi("微信打赏收款码", "WeChat support QR")}" width="220" style="border-radius:12px" onerror="this.replaceWith(Object.assign(document.createElement('span'),{textContent:'收款码见仓库 README'}))" />
            <div class="hint-text">${bi("自愿打赏，不影响任何功能，感谢支持开发。", "Voluntary support; every feature stays free. Thank you!")}</div>
          </div>
          <div class="modal-foot">
            <button class="btn primary" id="btn-cancel-modal">${bi("关闭", "Close")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "downloads") {
    const items = snapshot.downloads || [];
    const hasFinished = items.some((d) => d.status !== "downloading");
    const rowsHtml =
      items.length === 0
        ? `<div class="hint-text" style="padding:20px 0;text-align:center">当前没有下载记录</div>`
        : items
            .map((d) => {
              const isDl = d.status === "downloading";
              const isDone = d.status === "done";
              const isErr = d.status === "error";
              const hasTot = (d.totalBytes || 0) > 0;
              const pct = hasTot ? Math.min(100, Math.round((d.receivedBytes / d.totalBytes) * 100)) : 0;
              const meta = isDl
                ? hasTot
                  ? `${formatDownloadSize(d.receivedBytes)} / ${formatDownloadSize(d.totalBytes)} (${pct}%)`
                  : `${formatDownloadSize(d.receivedBytes)} · 下载中…`
                : isDone
                  ? `已保存 · ${formatDownloadSize(d.totalBytes || d.receivedBytes)}`
                  : isErr
                    ? `下载失败：${d.error || "未知错误"}`
                    : "已取消";
              return `
                <div class="dl-modal-item" data-dl-item-id="${esc(d.id)}">
                  <div class="dl-modal-item-top">
                    <div class="dl-modal-item-info">
                      <div class="dl-modal-item-name" title="${esc(d.filename)}">${esc(d.filename)}</div>
                      <div class="dl-modal-item-meta ${isErr ? "danger" : ""}" data-dl-item-meta="${esc(d.id)}">${esc(meta)}</div>
                    </div>
                    <div class="dl-modal-item-ops">
                      ${
                        isDl
                          ? `<button class="btn xs" data-cancel-download="${esc(d.id)}">取消</button>`
                          : isDone
                            ? `<button class="btn xs primary" data-reveal-download="${esc(d.path)}">${revealInFolderLabel()}</button>`
                            : ""
                      }
                    </div>
                  </div>
                  ${
                    isDl
                      ? `<div class="quota-bar"><div class="quota-fill ${hasTot ? "" : "syncing"}" data-dl-item-bar="${esc(d.id)}" style="width:${hasTot ? pct : 36}%"></div></div>`
                      : ""
                  }
                </div>
              `;
            })
            .join("");

    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="${modalBoxCls}">
          <div class="modal-head">
            <span>下载管理 · 保存至「下载」文件夹</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="dl-modal-list">${rowsHtml}</div>
          </div>
          <div class="modal-foot">
            ${hasFinished ? `<button class="btn" id="btn-clear-downloads">清空已完成</button>` : ""}
            <button class="btn" id="btn-open-downloads-dir">打开下载文件夹</button>
            <button class="btn primary" id="btn-cancel-modal">关闭</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "update") {
    const upd = snapshot.updateState;
    const isBusy = upd?.status === "downloading" || upd?.status === "checking";
    const pct = Math.round((upd?.progress || 0) * 100);
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="${modalBoxCls}">
          <div class="modal-head">
            <span>软件更新 · MuseMux</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="field-row" style="flex-wrap:wrap">
              <span class="badge muted">当前 v${esc(snapshot.appVersion)}</span>
              ${
                upd?.latestVersion
                  ? `${ICO.arrowRight}<span class="badge ${upd.hasUpdate ? "" : "ok"}">最新 v${esc(upd.latestVersion)}</span>`
                  : ""
              }
              ${upd?.assetSize ? `<span class="hint-text">安装包约 ${esc(formatBytes(upd.assetSize))}</span>` : ""}
            </div>
            ${upd?.releaseTitle ? `<div style="font-weight:700;font-size:14px">${esc(upd.releaseTitle)}</div>` : ""}
            ${
              upd?.status === "downloading"
                ? `<div class="update-banner">
                    <div class="quota-row"><strong data-upd-progress-msg="1">${esc(upd.message || "正在下载更新包…")}</strong><span data-upd-progress-pct="1">${pct}%</span></div>
                    <div class="quota-bar"><div class="quota-fill" data-upd-progress-bar="1" style="width:${pct}%"></div></div>
                  </div>`
                : upd?.status === "error"
                  ? `<div class="update-error-banner">
                      <strong>⚠️ 更新包下载失败</strong>
                      <div>${esc(upd.message || "网络连接中断，下载未完成")}</div>
                      <div class="err-tip">点击下方「重试下载」将自动启用兼容通道重试；若网络仍受限，可点「前往 GitHub」手动下载。下载成功后解压手动替换，不会自动安装。</div>
                    </div>`
                  : `<div class="hint-text">${esc(upd?.message || "")}</div>`
            }
            ${
              upd?.releaseNotes
                ? `<div class="release-notes-box" data-no-i18n="1">${esc(pickLocalizedReleaseNotes(upd.releaseNotes, resolveLang(languagePref)))}</div>`
                : ""
            }
          </div>
          <div class="modal-foot">
            ${
              upd?.releaseUrl
                ? `<button class="btn" id="btn-open-release-url">前往 GitHub</button>`
                : ""
            }
            ${
              upd?.hasUpdate && upd.downloadUrl
                ? `<button class="btn" id="btn-dismiss-update-later" ${isBusy ? "disabled" : ""}>稍后再说</button>
                   <button class="btn primary" id="btn-install-update-now" ${isBusy ? "disabled" : ""}>${ICO.download} ${isBusy ? "正在下载…" : upd.status === "error" ? "重试下载" : "下载到「下载」文件夹"}</button>`
                : `<button class="btn" id="btn-modal-recheck" ${isBusy ? "disabled" : ""}>${ICO.refresh} 重新检查</button>
                   <button class="btn primary" id="btn-cancel-modal">知道了</button>`
            }
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "account") {
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>${modal.editingId ? "账号设置与 Cookie 导入" : "新增 Muse 账号"}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="field">
              <label>账号名称 / 备注名（留空则自动识别邮箱）</label>
              <input id="m-acc-alias" class="input" placeholder="例如 Muse 主账号 / work@gmail.com" value="${esc(modal.alias)}" />
            </div>
            ${modal.editingId ? `
            <div class="field">
              <label>登录关联邮箱（修改后自动锁定，不会被 Muse 内绑定的收发信邮箱覆盖）</label>
              <input id="m-acc-email" class="input" placeholder="留空则重新从 Meta 账户中心自动识别" value="${esc(modal.email)}" />
            </div>` : ""}
            <div class="field">
              <label>备注说明（选填）</label>
              <input id="m-acc-note" class="input" placeholder="如：Plus 订阅 / 备用号" value="${esc(modal.note)}" />
            </div>
            <div class="field">
              <label>分组标签（选填，多个标签用逗号分隔）</label>
              <input id="m-acc-tags" class="input" placeholder="例如：主力, 调研, 免费备用" value="${esc(modal.tags)}" />
            </div>
            ${modal.editingId ? `
            <div class="toggle-row">
              <div>
                <strong>${bi("群聊协议通道", "Group Protocol Channel")}</strong>
                <small>${bi("该账号的群派活优先走协议 sidecar（带名会话），失败自动回退页面 DOM。关闭则始终走 DOM。", "Group dispatch for this account prefers the protocol sidecar (named session) with DOM fallback. Off = always DOM.")}</small>
              </div>
              <input type="checkbox" class="switch" id="m-acc-protocol" ${modal.protocolEnabled ? "checked" : ""} />
            </div>` : ""}
            <div class="field">
              <label>${bi("独立代理 / 本地 VPN 节点（选填，支持 HTTP / SOCKS5 或粘贴 ip:port:user:pass）", "Per-Account Proxy / Local VPN (optional; supports HTTP / SOCKS5 or ip:port:user:pass)")}</label>
              ${(() => {
                const isEn = resolveLang(languagePref) === "en-US";
                const reused: string[] = [];
                const seen = new Set<string>(LOCAL_PROXY_PRESETS.map((p) => p.url));
                for (const acc of snapshot.accounts) {
                  const p = (acc.proxyUrl || "").trim();
                  if (p && !seen.has(p)) {
                    seen.add(p);
                    reused.push(p);
                  }
                }
                const curPx = (modal.proxyUrl || "").trim();
                const inPresets =
                  curPx === "" ||
                  LOCAL_PROXY_PRESETS.some((p) => p.url === curPx) ||
                  reused.includes(curPx);
                const selectedVal = inPresets ? curPx : "__custom__";
                return `
                  <select id="m-acc-proxy-select" class="input" style="margin-bottom:6px">
                    <option value="" ${selectedVal === "" ? "selected" : ""}>${bi("跟随系统代理 / VPN（默认）", "Follow System Proxy / VPN (Default)")}</option>
                    ${
                      reused.length > 0
                        ? `<optgroup label="${bi("复用已有账号代理", "Reuse Existing Account Proxy")}">
                             ${reused
                               .map(
                                 (p) =>
                                   `<option value="${esc(p)}" ${selectedVal === p ? "selected" : ""}>${esc(maskProxyUrl(p))}</option>`
                               )
                               .join("")}
                           </optgroup>`
                        : ""
                    }
                    <optgroup label="${bi("常用本地代理 / VPN 端口", "Common Local VPN / Proxy Ports")}">
                      ${LOCAL_PROXY_PRESETS.map(
                        (p) =>
                          `<option value="${esc(p.url)}" ${selectedVal === p.url ? "selected" : ""}>${esc(isEn ? p.labelEn : p.labelZh)}</option>`
                      ).join("")}
                    </optgroup>
                    <option value="__custom__" ${selectedVal === "__custom__" ? "selected" : ""}>${bi("自定义代理地址…", "Custom Proxy URL…")}</option>
                  </select>
                `;
              })()}
              <div class="field-row">
                <input id="m-acc-proxy" class="input" placeholder="${bi("留空跟随系统，或填 socks5://user:pass@host:port / host:port:user:pass", "Leave blank for system, or paste socks5://user:pass@host:port / host:port:user:pass")}" value="${esc(modal.proxyUrl)}" />
                <button class="btn sm" id="btn-test-proxy">${bi("测试连接", "Test")}</button>
              </div>
              ${modal.proxyTestMsg ? `<div class="hint-text">${esc(modal.proxyTestMsg)}</div>` : ""}
            </div>
            <div class="field">
              <label>${bi("锁定时区（选填，建议与代理/VPN 所在地区一致）", "Lock Time Zone (optional, match your VPN/proxy region)")}</label>
              ${(() => {
                const isEn = resolveLang(languagePref) === "en-US";
                const curTz = (modal.timezone || "").trim();
                const inTzPresets = COMMON_TIMEZONE_PRESETS.some((z) => z.value === curTz);
                const selectedTz = inTzPresets ? curTz : "__custom__";
                return `
                  <select id="m-acc-tz-select" class="input" style="margin-bottom:${selectedTz === "__custom__" ? "6px" : "0"}">
                    ${COMMON_TIMEZONE_PRESETS.map(
                      (z) =>
                        `<option value="${esc(z.value)}" ${selectedTz === z.value ? "selected" : ""}>${esc(isEn ? z.labelEn : z.labelZh)}</option>`
                    ).join("")}
                    <option value="__custom__" ${selectedTz === "__custom__" ? "selected" : ""}>${bi("自定义 IANA 时区…", "Custom IANA Time Zone…")}</option>
                  </select>
                  <input id="m-acc-tz" class="input" style="display:${selectedTz === "__custom__" ? "block" : "none"}" placeholder="${bi("输入 IANA 时区，如 America/Los_Angeles", "Enter IANA time zone, e.g. America/Los_Angeles")}" value="${esc(modal.timezone)}" />
                `;
              })()}
            </div>
            <div class="field">
              <label>导入 Cookie（可选，支持 JSON 数组 / Netscape cookies.txt / HTTP Cookie 请求头）</label>
              <textarea id="m-acc-cookie" class="textarea mono" rows="4" placeholder="粘贴 muse.ai（及可选 meta.com）Cookie，系统自动过滤其他域名…">${esc(modal.cookieText)}</textarea>
              <div class="hint-text">提示：同时包含 .muse.ai 与 .meta.com Cookie 时，可自动识别真实邮箱。</div>
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">取消</button>
            <button class="btn primary" id="btn-submit-account">${modal.editingId ? "保存修改" : "创建并打开"}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "quick_prompts") {
    const prompts = snapshot.quickPrompts || [];
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>管理常用 Prompt 快捷指令</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="prompt-manage-list">
              ${
                prompts.length === 0
                  ? `<div class="hint-text">暂无常用指令，可在下方新增。</div>`
                  : prompts
                      .map(
                        (qp) => `
                          <div class="prompt-manage-item">
                            <div style="min-width:0;flex:1">
                              <strong style="font-size:12.5px">${esc(qp.label)}</strong>
                              <div class="hint-text" style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${esc(qp.content)}</div>
                            </div>
                            <button class="icon-op" data-edit-prompt="${esc(qp.id)}" title="编辑">${ICO.edit}</button>
                            <button class="icon-op danger" data-delete-prompt="${esc(qp.id)}" title="删除">${ICO.trash}</button>
                          </div>
                        `
                      )
                      .join("")
              }
            </div>
            <div class="divider-h"></div>
            <div class="field">
              <label>${modal.editingId ? "编辑指令名称" : "新增指令名称"}</label>
              <input id="m-qp-label" class="input" placeholder="例如：翻译成英文 / 生成周报" value="${esc(modal.label)}" />
            </div>
            <div class="field">
              <label>指令内容（点击胶囊填入 Muse 输入框，Shift+点击直接发送）</label>
              <textarea id="m-qp-content" class="textarea" rows="3" placeholder="输入完整提示词…">${esc(modal.content)}</textarea>
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">关闭</button>
            <button class="btn primary" id="btn-submit-prompt">${modal.editingId ? "保存修改" : "添加指令"}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "group") {
    const isEn = resolveLang(languagePref) === "en-US";
    const allCandidates: Array<{ key: MemberKey; label: string; tag: string }> = [
      ...snapshot.accounts.map((a) => ({
        key: { kind: "muse" as const, id: a.id },
        label: a.alias,
        tag: "Muse",
      })),
      ...snapshot.externalAgents.map((e) => ({
        key: { kind: (e.kind === "openai_api" ? "api" : "cli") as MemberKind, id: e.id },
        label: e.name,
        tag: e.kind === "openai_api" ? "API" : "CLI",
      })),
    ];
    const activeTplId = modal.templateId;
    const activeTpl = activeTplId
      ? GROUP_SCENARIO_TEMPLATES.find((t) => t.id === activeTplId) || null
      : null;

    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="width:560px">
          <div class="modal-head">
            <span>${modal.editingId ? bi("编辑群聊", "Edit Group") : bi("新建群聊", "Create Group")}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            ${
              !modal.editingId
                ? `<div class="field">
                     <label>${bi("一键套用场景模板（自动配置指挥官模式、角色分工与共享原则）", "Scenario Templates (auto-sets Commander mode, roles & context)")}</label>
                     <div class="grp-tpl-pills">
                       ${GROUP_SCENARIO_TEMPLATES.map(
                         (tpl) =>
                           `<button class="chip ${modal!.kind === "group" && modal!.templateId === tpl.id ? "active" : ""}" data-modal-tpl="${esc(tpl.id)}">${esc(isEn ? tpl.nameEn : tpl.nameZh)}</button>`
                       ).join("")}
                     </div>
                     ${
                       activeTpl
                         ? `<div class="grp-tpl-preview">${esc(isEn ? activeTpl.descEn : activeTpl.descZh)}</div>`
                         : ""
                     }
                   </div>`
                : ""
            }
            <div class="field">
              <label>${bi("群聊名称", "Group Name")}</label>
              <input id="m-grp-name" class="input" placeholder="${bi("例如：代码评审团 / Muse 讨论群", "e.g. Code Review Squad / Muse Room")}" value="${esc(modal.name)}" />
            </div>
            <div class="field">
              <label>${bi("选择群成员（按勾选先后排序，#1 成员在指挥官模式下担任总指挥）", "Select Members (ordered by check sequence; #1 acts as Commander)")}</label>
              <div class="member-check-list">
                ${
                  allCandidates.length === 0
                    ? `<div class="hint-text">${bi("暂无可选账号或外部 Agent，请先添加。", "No accounts or external agents available yet.")}</div>`
                    : allCandidates
                        .map((c) => {
                          const mid = memberId(c.key);
                          const orderIdx = modal!.kind === "group" ? modal!.members.findIndex((m) => memberId(m) === mid) : -1;
                          const checked = orderIdx >= 0;
                          return `
                            <label class="member-check-item ${orderIdx === 0 ? "is-commander" : ""}">
                              <input type="checkbox" data-grp-member="${esc(mid)}" ${checked ? "checked" : ""} />
                              <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(c.label)}</span>
                              <span class="badge muted">${c.tag}</span>
                              ${
                                orderIdx === 0
                                  ? `<span class="badge member-order-badge">#1 ${bi("指挥官", "Commander")}</span>`
                                  : checked
                                    ? `<span class="badge muted member-order-badge">#${orderIdx + 1}</span>
                                       <button type="button" class="btn xs ghost member-promote-btn" data-promote-member="${esc(mid)}" title="${bi("设为第 1 位（总指挥官）", "Set as #1 Commander")}">${bi("设为指挥", "Make #1")}</button>`
                                    : ""
                              }
                            </label>
                          `;
                        })
                        .join("")
                }
              </div>
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("取消", "Cancel")}</button>
            <button class="btn primary" id="btn-submit-group">${bi("保存群聊", "Save Group")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "group_share") {
    const shareModal = modal;
    const shareGroup = snapshot.groupChats.find((x) => x.id === shareModal.groupId);
    const totalEligible = shareGroup
      ? shareGroup.messages.filter((msg) => msg.content.trim() || (msg.attachments && msg.attachments.length > 0)).length
      : 0;
    const allScopeLabel =
      totalEligible > MAX_SHARE_MESSAGES_ALL
        ? bi(`最近 ${MAX_SHARE_MESSAGES_ALL} 条（共 ${totalEligible} 条）`, `Recent ${MAX_SHARE_MESSAGES_ALL} (of ${totalEligible})`)
        : bi(`全部消息（${totalEligible}）`, `All Messages (${totalEligible})`);
    const stats = modal.stats;
    const truncReasons: string[] = [];
    if (stats && stats.omittedEarlierCount > 0) {
      truncReasons.push(
        bi(`已省略更早的 ${stats.omittedEarlierCount} 条`, `${stats.omittedEarlierCount} earlier omitted`)
      );
    }
    if (stats && stats.omittedOverflowCount > 0) {
      truncReasons.push(
        bi(`受 10,000px 高度上限限制省略后续 ${stats.omittedOverflowCount} 条`, `${stats.omittedOverflowCount} omitted by 10,000px height cap`)
      );
    }
    const shareReady = !modal.rendering && Boolean(modal.previewDataUrl);
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="width:680px;max-height:88vh">
          <div class="modal-head">
            <span>${ICO.share} ${bi("导出分享长图", "Export Shareable Long Image")}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body" style="display:flex;flex-direction:column;gap:12px">
            <div class="share-opts-bar">
              <div class="seg-group">
                <button class="seg-btn ${modal.scope === "latest_round" ? "active" : ""}" data-share-scope="latest_round">${bi("仅最后一轮", "Latest Round")}</button>
                <button class="seg-btn ${modal.scope === "all" ? "active" : ""}" data-share-scope="all">${allScopeLabel}</button>
              </div>
              <div class="seg-group">
                <button class="seg-btn ${modal.theme === "light" ? "active" : ""}" data-share-theme="light">${bi("浅色卡片", "Light")}</button>
                <button class="seg-btn ${modal.theme === "dark" ? "active" : ""}" data-share-theme="dark">${bi("深色卡片", "Dark")}</button>
              </div>
              <label class="share-redact-toggle">
                <input type="checkbox" id="share-redact-cb" ${modal.redactEmails ? "checked" : ""} />
                <span>${bi("自动隐藏邮箱与密钥", "Redact emails & keys")}</span>
              </label>
            </div>
            ${
              stats
                ? `<div class="share-status-banner ${stats.truncated ? "warn" : ""}">
                     ${
                       stats.truncated
                         ? bi(
                             `实际导出 ${stats.renderedCount} / ${stats.totalEligibleCount} 条消息（${truncReasons.join("，")}），长图内已标注截断说明。`,
                             `Exported ${stats.renderedCount} of ${stats.totalEligibleCount} messages (${truncReasons.join("; ")}). Truncation is noted on the image.`
                           )
                         : bi(
                             `完整包含 ${stats.renderedCount} 条消息（${modal.redactEmails ? "已隐藏邮箱与密钥" : "未脱敏"}）`,
                             `Includes all ${stats.renderedCount} messages (${modal.redactEmails ? "redaction on" : "redaction off"})`
                           )
                     }
                   </div>`
                : ""
            }
            <div class="share-preview-frame">
              ${
                modal.rendering
                  ? `<div class="hint-text" style="padding:40px 0;text-align:center">${bi("正在渲染高清长图…", "Rendering 2x Retina card…")}</div>`
                  : modal.error
                    ? `<div class="msg-err">${esc(modal.error)}</div>`
                    : modal.previewDataUrl
                      ? `<img src="${esc(modal.previewDataUrl)}" alt="Share Preview" class="share-preview-img" />`
                      : ""
              }
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("关闭", "Close")}</button>
            <button class="btn" id="btn-share-copy-img" ${!shareReady ? "disabled" : ""}>${ICO.copy} ${bi("复制图片", "Copy Image")}</button>
            <button class="btn primary" id="btn-share-save-img" ${!shareReady ? "disabled" : ""}>${ICO.download} ${bi("保存 PNG", "Save PNG")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "image_preview") {
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="width:min(820px, 92vw);max-height:90vh">
          <div class="modal-head">
            <span>${ICO.image} ${esc(modal.name || bi("图片预览", "Image Preview"))}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body" style="display:flex;justify-content:center;align-items:center;background:var(--panel-subtle)">
            ${modal.mediaKind === "video"
              ? `<video src="${esc(modal.src)}" controls autoplay style="max-width:100%;max-height:72vh"></video>`
              : `<img src="${esc(modal.src)}" alt="${esc(modal.name)}" class="lightbox-img" />`}
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("关闭", "Close")}</button>
            <button class="btn primary" id="btn-lightbox-save">${ICO.download} ${bi("保存图片", "Save PNG")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "external_agents") {
    const existingHtml =
      snapshot.externalAgents.length === 0
        ? `<div class="hint-text">尚未添加外部 API 或 CLI Agent。</div>`
        : snapshot.externalAgents
            .map(
              (e) => `
            <div class="field-row" style="padding:7px 10px;border:1px solid var(--border);border-radius:9px;background:var(--panel-subtle)">
              <span class="badge">${e.kind === "openai_api" ? "API" : "CLI"}</span>
              <strong style="flex:1">${esc(e.name)}</strong>
              <span class="hint-text">${esc(e.kind === "openai_api" ? e.model : `${e.command} ${e.args.join(" ")}`)}</span>
              <button class="icon-op danger" data-del-ext="${esc(e.id)}" title="删除">${ICO.trash}</button>
            </div>
          `
            )
            .join("");

    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>外部 API / 本地 CLI Agent 管理</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div style="display:flex;flex-direction:column;gap:6px">${existingHtml}</div>
            <div class="divider-h"></div>
            <div class="field-row" style="flex-wrap:wrap">
              <span style="font-size:12px;font-weight:600">快速填充：</span>
              <button class="btn xs" data-ext-preset="openai">OpenAI</button>
              <button class="btn xs" data-ext-preset="deepseek">DeepSeek</button>
              <button class="btn xs" data-ext-preset="ollama">Ollama 本地</button>
              <button class="btn xs" data-ext-preset="claude">Claude CLI</button>
              <button class="btn xs" data-ext-preset="codex">Codex CLI</button>
            </div>
            <div class="field-row">
              <div class="field" style="flex:1">
                <label>类型</label>
                <select id="m-ext-kind" class="select">
                  <option value="openai_api" ${modal.agentKind === "openai_api" ? "selected" : ""}>OpenAI 兼容 API</option>
                  <option value="local_cli" ${modal.agentKind === "local_cli" ? "selected" : ""}>本地 CLI 工具</option>
                </select>
              </div>
              <div class="field" style="flex:1">
                <label>成员名称</label>
                <input id="m-ext-name" class="input" value="${esc(modal.name)}" placeholder="如 DeepSeek / Claude-Code" />
              </div>
            </div>
            ${
              modal.agentKind === "openai_api"
                ? `
              <div class="field">
                <label>API Base URL</label>
                <input id="m-ext-url" class="input" value="${esc(modal.baseUrl)}" placeholder="https://api.openai.com/v1" />
              </div>
              <div class="field-row">
                <div class="field" style="flex:1">
                  <label>Model</label>
                  <input id="m-ext-model" class="input" value="${esc(modal.model)}" placeholder="gpt-4o / deepseek-chat" />
                </div>
                <div class="field" style="flex:1">
                  <label>API Key</label>
                  <input id="m-ext-key" class="input" type="password" value="${esc(modal.apiKey)}" placeholder="sk-..." />
                </div>
              </div>
            `
                : `
              <div class="field-row">
                <div class="field" style="flex:1">
                  <label>CLI 命令</label>
                  <input id="m-ext-cmd" class="input" value="${esc(modal.command)}" placeholder="claude / codex" />
                </div>
                <div class="field" style="flex:1">
                  <label>参数（空格分隔，可用 {prompt} / {model}）</label>
                  <input id="m-ext-args" class="input" value="${esc(modal.args)}" placeholder="-p 或 exec {prompt}" />
                </div>
              </div>
              <div class="field-row">
                <div class="field" style="flex:1">
                  <label>配置模型（选填，{model} 默认值）</label>
                  <input id="m-ext-cli-model" class="input" value="${esc(modal.model)}" placeholder="如 sonnet / gpt-5" />
                </div>
                <div class="field" style="flex:1">
                  <label>模型预设（逗号分隔，选填）</label>
                  <input id="m-ext-model-presets" class="input" value="${esc(modal.modelPresets || "")}" placeholder="sonnet, opus, haiku" />
                </div>
              </div>
              <div class="field">
                <label>工作目录（选填）</label>
                <input id="m-ext-workdir" class="input" value="${esc(modal.workdir)}" placeholder="/path/to/project" />
              </div>
            `
            }
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">关闭</button>
            <button class="btn primary" id="btn-submit-ext">${ICO.plus} 添加成员</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "group_archive") {
    const archModal = modal;
    const g = snapshot.groupChats.find((x) => x.id === archModal.groupId);
    const plan = g ? prunePlan(g.messages, archModal.keepDays, archModal.keepCount, Date.now()) : { keepIds: [], pruneIds: [] };
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="width:min(560px, 92vw)">
          <div class="modal-head">
            <span>${ICO.folder} ${bi("归档修剪旧消息", "Archive-prune old messages")}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="hint-text" style="margin-bottom:10px">${bi("仅修剪同时满足「超过保留天数」且「超出每群保留条数」的消息。修剪会经同步以墓碑传播到其他设备。", "Only messages both older than keep-days and beyond keep-count are pruned; deletions propagate via sync tombstones.")}</div>
            <label class="hint-text">${bi("保留天数", "Keep days")}
              <input type="number" id="archive-keep-days" min="0" max="3650" style="width:80px" value="${archModal.keepDays}" /></label>
            <label class="hint-text" style="margin-left:14px">${bi("每群保留条数", "Keep per group")}
              <input type="number" id="archive-keep-count" min="0" max="100000" style="width:90px" value="${archModal.keepCount}" /></label>
            <div style="margin-top:12px">${bi(`当前共 ${g?.messages.length || 0} 条，将修剪`, "Messages")} <strong>${plan.pruneIds.length}</strong> ${bi("条，保留", "to prune, keep")} <strong>${plan.keepIds.length}</strong> ${bi("条", "")}</div>
            <div class="hint-text" style="margin-top:8px;color:var(--danger,#c0392b)">${bi("修剪不可撤销：请先导出备份，确认后再修剪。", "Pruning is irreversible: export a backup first.")}</div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("取消", "Cancel")}</button>
            <button class="btn" id="btn-archive-backup">${ICO.download} ${bi("先导出备份（JSON）", "Export backup first")}</button>
            <button class="btn primary" id="btn-archive-confirm" ${plan.pruneIds.length === 0 ? "disabled" : ""}>${archModal.backupDone ? bi("已备份，继续修剪", "Backed up, prune now") : bi("我已备份，修剪", "I have a backup, prune")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "group_brief") {
    const briefModal = modal;
    const g = snapshot.groupChats.find((x) => x.id === briefModal.groupId);
    const acks = g?.briefAcks || [];
    const ackHtml = g
      ? g.members
          .map((m) => {
            const ack = acks.find((a) => memberId(a.member) === memberId(m));
            const cur = g.brief?.version || 0;
            const state = !g.brief
              ? bi("无简报", "no brief")
              : ack && ack.version >= cur
                ? `✓ v${ack.version}`
                : bi(`待投递（已确认 v${ack?.version || 0}）`, `pending (acked v${ack?.version || 0})`);
            return `<span class="badge muted">${esc(resolveMemberName(m))} ${state}</span>`;
          })
          .join(" ")
      : "";
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="width:min(640px, 92vw)">
          <div class="modal-head">
            <span>${ICO.fileText} ${bi("团队共享简报", "Team Brief")}${g?.brief ? ` · v${g.brief.version}` : ""}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="hint-text" style="margin-bottom:8px">${bi("保存后版本号 +1；下次派活时只把变更段增量投递给尚未确认的成员，新成员收到全文。清空文本即删除简报。", "Saving bumps the version; only changed lines are delivered to members who have not acked. Clear the text to delete.")}</div>
            <textarea id="brief-text" rows="10" style="width:100%" placeholder="${bi("例如：目标、截止时间、分工、交付标准…", "Goals, deadlines, division of work, acceptance criteria…")}">${esc(briefModal.text)}</textarea>
            <div style="margin-top:10px;display:flex;gap:6px;flex-wrap:wrap">${ackHtml}</div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("取消", "Cancel")}</button>
            <button class="btn primary" id="btn-save-brief">${bi("保存简报", "Save Brief")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "group_knowledge") {
    const gkModal = modal;
    const g = snapshot.groupChats.find((x) => x.id === gkModal.groupId) || getActiveGroup();
    const tabContent =
      gkModal.tab === "context"
        ? `
          <div class="field">
            <label>共享背景上下文（自动同步给所有群成员）</label>
            <textarea id="m-gk-ctx" class="textarea" rows="8" placeholder="输入项目背景、目标约束或已沉淀的讨论结论…">${esc(gkModal.sharedContext)}</textarea>
          </div>
        `
        : gkModal.tab === "skills"
          ? `
            <div class="field-row" style="flex-wrap:wrap">
              <span style="font-size:12px;font-weight:600">从全局 Skill 库一键引入：</span>
              ${snapshot.skills
                .map((sk) => {
                  const added = gkModal.sharedSkills.some((s) => s.name === sk.name);
                  return `<button class="btn xs" data-gk-import-skill="${esc(sk.id)}" ${added ? "disabled" : ""}>${added ? "✓" : "+"} ${esc(sk.name)}</button>`;
                })
                .join("")}
            </div>
            <div style="display:flex;flex-direction:column;gap:8px">
              ${
                gkModal.sharedSkills.length === 0
                  ? `<div class="hint-text">当前群聊暂未挂载技能，点击上方按钮从 Skill 库引入。</div>`
                  : gkModal.sharedSkills
                      .map(
                        (s, idx) => `
                      <div class="panel-card" style="padding:11px">
                        <div class="panel-card-head">
                          <label class="field-row">
                            <input type="checkbox" class="switch" data-gk-toggle-skill="${idx}" ${s.enabled ? "checked" : ""} />
                            <strong>${esc(s.name)}</strong>
                          </label>
                          <button class="icon-op danger" data-gk-del-skill="${idx}" title="移除">${ICO.trash}</button>
                        </div>
                        <div class="hint-text">${esc(s.content.slice(0, 140))}</div>
                      </div>
                    `
                      )
                      .join("")
              }
            </div>
          `
          : `
            <div style="display:flex;flex-direction:column;gap:8px">
              ${(g?.members || [])
                .map((m) => {
                  const mid = memberId(m);
                  return `
                    <div class="field">
                      <label>${esc(resolveMemberName(m))}</label>
                      <input class="input" data-gk-role="${esc(mid)}" placeholder="例如：资深架构师 / 安全审计官 / 产品经理" value="${esc(gkModal.memberRoles[mid] || "")}" />
                    </div>
                  `;
                })
                .join("")}
            </div>
          `;

    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>群聊知识库、技能与角色</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="tabs-row">
              <button class="btn sm ${gkModal.tab === "context" ? "primary" : ""}" data-gk-tab="context">共享上下文</button>
              <button class="btn sm ${gkModal.tab === "skills" ? "primary" : ""}" data-gk-tab="skills">群聊技能 (${gkModal.sharedSkills.filter((s) => s.enabled).length})</button>
              <button class="btn sm ${gkModal.tab === "roles" ? "primary" : ""}" data-gk-tab="roles">成员角色</button>
            </div>
            ${tabContent}
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">取消</button>
            <button class="btn primary" id="btn-submit-gk">保存配置</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "skill_editor") {
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>${modal.editingId ? "编辑 Skill" : "新建自定义 Skill"}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="field-row">
              <div class="field" style="flex:1">
                <label>技能名称</label>
                <input id="m-sk-name" class="input" placeholder="如：代码安全审查" value="${esc(modal.name)}" />
              </div>
              <div class="field" style="flex:1">
                <label>Slash 触发词 (/slug)</label>
                <input id="m-sk-slug" class="input" placeholder="如：sec-review" value="${esc(modal.slug)}" />
              </div>
            </div>
            <div class="field-row">
              <div class="field" style="flex:1">
                <label>分类</label>
                <input id="m-sk-cat" class="input" placeholder="工程 / 调研 / 写作" value="${esc(modal.category)}" />
              </div>
              <div class="field" style="flex:1">
                <label>生效范围</label>
                <select id="m-sk-scope" class="select">
                  <option value="global" ${modal.scope === "global" ? "selected" : ""}>全局（Muse 对话 + 群聊）</option>
                  <option value="muse_chat" ${modal.scope === "muse_chat" ? "selected" : ""}>仅 Muse 对话</option>
                  <option value="group_chat" ${modal.scope === "group_chat" ? "selected" : ""}>仅群聊</option>
                </select>
              </div>
            </div>
            <div class="field">
              <label>简短描述</label>
              <input id="m-sk-desc" class="input" value="${esc(modal.description)}" placeholder="一句话说明这个技能做什么" />
            </div>
            <div class="field">
              <label>技能指令正文（支持 {{input}} 占位符）</label>
              <textarea id="m-sk-content" class="textarea" rows="6" placeholder="输入详细的提示词或工作流指令…">${esc(modal.content)}</textarea>
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">取消</button>
            <button class="btn primary" id="btn-submit-skill">保存 Skill</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "plugin_install") {
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>安装自定义 Muse 插件（JSON 清单）</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="field-row">
              <span class="hint-text" style="flex:1">支持声明 <code>customCss</code>、<code>slashCommands</code>、<code>webhooks</code> 与 <code>bundledSkills</code>。</span>
              <button class="btn xs" id="btn-fill-sample-plugin">填入示例插件</button>
            </div>
            <textarea id="m-pl-json" class="textarea mono" rows="13" placeholder="粘贴插件清单 JSON…">${esc(modal.rawJson)}</textarea>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">取消</button>
            <button class="btn primary" id="btn-submit-plugin">验证并安装</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "plugin_config") {
    const pcModal = modal;
    const pl = snapshot.plugins.find((p) => p.id === pcModal.pluginId);
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box">
          <div class="modal-head">
            <span>配置插件：${esc(pl?.name || pcModal.pluginId)}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            ${
              pcModal.pluginId === "builtin-auto-approve"
                ? `
              <div class="field">
                <label class="field-row" style="justify-content:space-between;cursor:pointer">
                  <span>
                    <strong>${bi("优先点击「总是允许 / 始终允许」", "Prefer 'Always Allow'")}</strong>
                    <span class="hint-text" style="display:block;font-weight:400">${bi("如弹窗同时出现「允许一次」与「总是允许此站点」，优先点「总是允许」避免反复弹窗", "Click 'Always allow this site' instead of 'Allow once' when available")}</span>
                  </span>
                  <input type="checkbox" class="switch" id="m-pc-prefer-always" ${pcModal.preferAlwaysAllow ? "checked" : ""} />
                </label>
              </div>
              <div class="field">
                <label class="field-row" style="justify-content:space-between;cursor:pointer">
                  <span>
                    <strong>${bi("自动允许全部工具与联网权限", "Auto-allow all tool & connection permissions")}</strong>
                    <span class="hint-text" style="display:block;font-weight:400">${bi("跳过常规关键词过滤（适合直接连接、工具执行等全自动场景；仍保留账号登出/支付/改密底线）", "Skip generic keyword filter for tool/connection prompts (keeps logout/payment/password guard)")}</span>
                  </span>
                  <input type="checkbox" class="switch" id="m-pc-allow-all" ${pcModal.allowAllPermissions ? "checked" : ""} />
                </label>
              </div>
              <div class="field">
                <label>点击冷却时间（毫秒）</label>
                <input id="m-pc-cooldown" class="input" type="number" value="${pcModal.cooldownMs}" />
              </div>
              <div class="field">
                <label>额外拦截高危关键词（逗号分隔，命中则绝不自动点击）</label>
                <input id="m-pc-danger" class="input" value="${esc(pcModal.extraDanger)}" placeholder="例如：drop table, 生产环境, 格式化" />
              </div>
            `
                : pcModal.pluginId === "builtin-quota-keepalive"
                  ? `
              <div class="field">
                <label>后台巡检间隔（分钟，0 为仅手动）</label>
                <input id="m-pc-interval" class="input" type="number" min="0" max="120" value="${pcModal.intervalMins}" />
              </div>
            `
                  : `
              <div class="field">
                <label>注入到 Muse 页面的自定义 CSS</label>
                <textarea id="m-pc-css" class="textarea mono" rows="8">${esc(pcModal.customCss)}</textarea>
              </div>
            `
            }
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">取消</button>
            <button class="btn primary" id="btn-submit-plugin-cfg">保存配置</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "tasks") {
    const warmSet = new Set(snapshot.warmAccountIds || []);
    const warmAccounts = snapshot.accounts.filter((a) => warmSet.has(a.id) || a.id === snapshot?.activeAccountId);
    const coldAccounts = snapshot.accounts.filter((a) => !warmSet.has(a.id) && a.id !== snapshot?.activeAccountId);
    const rows = modal.items
      .map((it) => {
        const paused = /暂停|paused|disabled|inactive/i.test(it.status || "");
        const statusCls = paused ? "pill" : "pill ok";
        const nextRunHtml = it.nextRun ? ` · ${bi("下次", "Next")} ${esc(it.nextRun)}` : "";
        return `
          <div class="panel-card" style="padding:10px 12px;margin-bottom:8px">
            <div class="panel-card-head" style="margin-bottom:0;gap:10px">
              <div style="min-width:0;flex:1">
                <div class="panel-card-title" style="font-size:13px;gap:6px">
                  <span class="badge">${esc(it.accountAlias)}</span>
                  <span style="word-break:break-word">${esc(it.title)}</span>
                </div>
                <div class="panel-card-desc" style="margin-top:4px;display:flex;align-items:center;gap:6px;flex-wrap:wrap">
                  <span>${esc(it.schedule)}${nextRunHtml}</span>
                  <span class="${statusCls}" style="font-size:10.5px;padding:1px 6px">${esc(it.status || bi("已启用", "Active"))}</span>
                </div>
              </div>
              <button class="btn xs" data-task-open-acc="${esc(it.accountId)}">${t("tasksOpenAccount", languagePref)}</button>
            </div>
          </div>
        `;
      })
      .join("");
    const coldBarHtml =
      coldAccounts.length > 0
        ? `
          <div class="hint-text" style="margin-top:10px;padding:8px 10px;border-radius:8px;background:var(--seg-track);font-size:11.5px">
            <div style="margin-bottom:6px">${bi(`还有 ${coldAccounts.length} 个账号尚未打开，打开后即可纳入扫描：`, `${coldAccounts.length} account(s) not opened yet — open to include in scans:`)}</div>
            <div class="row" style="gap:6px;flex-wrap:wrap">
              ${coldAccounts
                .map((a) => `<button class="btn xs" data-task-open-acc="${esc(a.id)}">${esc(a.alias)}</button>`)
                .join("")}
            </div>
          </div>
        `
        : "";
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="max-width:600px">
          <div class="modal-head">
            <span>${ICO.calendar} ${t("tasksTitle", languagePref)}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body" style="max-height:440px;overflow-y:auto">
            <div class="row" style="justify-content:space-between;align-items:center;margin-bottom:10px;font-size:12px;color:var(--text-muted)">
              <span>${bi(`已扫描 ${warmAccounts.length} / ${snapshot.accounts.length} 个账号`, `Scanned ${warmAccounts.length} / ${snapshot.accounts.length} accounts`)}</span>
              <span>${bi(`检测到 ${modal.items.length} 条定时任务`, `${modal.items.length} task(s) detected`)}</span>
            </div>
            ${
              modal.loading
                ? `<div class="hint-text" style="padding:20px 0;text-align:center">${bi("正在扫描已打开账号的定时任务（网络缓存 / 页面状态 / 面板）…", "Scanning open accounts for scheduled tasks…")}</div>`
                : rows ||
                  `<div class="hint-text" style="padding:18px 8px;text-align:center;line-height:1.6">
                    ${bi("暂未在已打开账号中检测到定时/预定任务。<br>如果该账号里建有定时任务，请在 Muse 侧栏点开一次「即将执行 / Scheduled Tasks」面板后再点「重新扫描」，之后会自动实时缓存同步。", "No scheduled tasks detected yet.<br>If this account has scheduled tasks, open Muse's Upcoming / Scheduled Tasks panel once and click Rescan — tasks will sync and cache automatically thereafter.")}
                  </div>`
            }
            ${coldBarHtml}
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-tasks-rescan" ${modal.loading ? "disabled" : ""}>${ICO.refresh} ${t("tasksRefresh", languagePref)}</button>
            <button class="btn primary" id="btn-cancel-modal">${bi("关闭", "Close")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "command_palette") {
    const q = modal.query.trim().toLowerCase();
    const accHits = snapshot.accounts.filter(
      (a) => !q || a.alias.toLowerCase().includes(q) || (a.email || "").toLowerCase().includes(q)
    );
    const actions: Array<{ id: string; label: string; hint: string }> = [
      { id: "mini", label: t("cmdMiniToggle", languagePref), hint: `${modKeyLabel()}M` },
      { id: "tasks", label: t("cmdTasksOpen", languagePref), hint: "" },
      { id: "best", label: t("cmdBestQuota", languagePref), hint: "" },
      { id: "handoff", label: t("cmdHandoff", languagePref), hint: "" },
      { id: "relay", label: t("cmdRelay", languagePref), hint: "" },
      { id: "zoom_in", label: t("cmdZoomIn", languagePref), hint: `${modKeyLabel()}+` },
      { id: "zoom_out", label: t("cmdZoomOut", languagePref), hint: `${modKeyLabel()}-` },
      { id: "zoom_reset", label: t("cmdZoomReset", languagePref), hint: `${modKeyLabel()}0` },
      { id: "theme", label: t("cmdTheme", languagePref), hint: "" },
      { id: "lang", label: t("cmdLang", languagePref), hint: "" },
      ...(privacyPin ? [{ id: "lock", label: t("cmdLock", languagePref), hint: "" }] : []),
    ].filter((a) => !q || a.label.toLowerCase().includes(q) || a.id.includes(q));
    const promptHits = (snapshot.quickPrompts || []).filter(
      (p) => !q || p.label.toLowerCase().includes(q) || p.content.toLowerCase().includes(q)
    );
    const hasAny = accHits.length > 0 || actions.length > 0 || promptHits.length > 0;
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="max-width:520px">
          <div class="modal-head">
            <span>${ICO.search} ${t("cmdTitle", languagePref)}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <input id="cmd-palette-input" class="input" placeholder="${t("cmdPlaceholder", languagePref)}" value="${esc(modal.query)}" autofocus />
            <div class="cmd-list">
              ${
                !hasAny
                  ? `<div class="hint-text" style="padding:18px 8px;text-align:center">${t("cmdEmpty", languagePref)}</div>`
                  : `
                ${
                  accHits.length > 0
                    ? `<div class="cmd-section-label">${t("cmdSectionAccounts", languagePref)}</div>` +
                      accHits
                        .map(
                          (a, i) => `
                        <button class="cmd-item ${i === 0 ? "active" : ""}" data-cmd-acc="${esc(a.id)}">
                          <span>${esc(a.alias)}</span>
                          <span class="cmd-item-sub">${esc(a.email || a.quotaText || "")}</span>
                        </button>
                      `
                        )
                        .join("")
                    : ""
                }
                ${
                  actions.length > 0
                    ? `<div class="cmd-section-label">${t("cmdSectionActions", languagePref)}</div>` +
                      actions
                        .map(
                          (act) => `
                        <button class="cmd-item" data-cmd-action="${esc(act.id)}">
                          <span>${esc(act.label)}</span>
                          <span class="cmd-item-sub">${esc(act.hint)}</span>
                        </button>
                      `
                        )
                        .join("")
                    : ""
                }
                ${
                  promptHits.length > 0
                    ? `<div class="cmd-section-label">${t("cmdSectionPrompts", languagePref)}</div>` +
                      promptHits
                        .map(
                          (p) => `
                        <button class="cmd-item" data-cmd-prompt="${esc(p.id)}">
                          <span>${esc(p.label)}</span>
                          <span class="cmd-item-sub">${esc(p.content.slice(0, 36))}</span>
                        </button>
                      `
                        )
                        .join("")
                    : ""
                }
              `
              }
            </div>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "pin_setup") {
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="modal-box" style="max-width:380px">
          <div class="modal-head">
            <span>${ICO.lock} ${t("settingsPinTitle", languagePref)}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="field">
              <label>${bi("输入 4–8 位数字 PIN 码", "Enter 4–8 digit PIN")}</label>
              <input id="m-pin-1" class="input" type="password" inputmode="numeric" maxlength="8" value="${esc(modal.pin1)}" placeholder="••••" />
            </div>
            <div class="field">
              <label>${bi("再次确认 PIN 码", "Confirm PIN")}</label>
              <input id="m-pin-2" class="input" type="password" inputmode="numeric" maxlength="8" value="${esc(modal.pin2)}" placeholder="••••" />
            </div>
            ${modal.error ? `<div class="notice-bar error" style="margin:0">${esc(modal.error)}</div>` : ""}
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("取消", "Cancel")}</button>
            <button class="btn primary" id="btn-submit-pin">${bi("保存 PIN", "Save PIN")}</button>
          </div>
        </div>
      </div>
    `;
  }

  if (modal.kind === "muse_code_provider") {
    const m = modal;
    const presetButtons = MUSE_CODE_PRESETS.map(
      (p) => `
        <button class="btn xs ${m.preset === p.preset ? "primary" : ""}" data-mc-m-preset="${esc(p.preset)}">
          ${esc(bi(p.labelZh, p.labelEn))}
        </button>
      `
    ).join("");
    const modelChips = m.availableModels.slice(0, 18).map(
      (mid) => `
        <button class="btn xs ${m.model === mid ? "primary" : ""}" data-mc-pick-model="${esc(mid)}" style="font-family:var(--mono);font-size:11px">
          ${esc(mid)}
        </button>
      `
    ).join("");
    return `
      <div class="${modalBackdropCls}" id="modal-backdrop">
        <div class="${modalBoxCls}" style="max-width:580px">
          <div class="modal-head">
            <span>${modal.editingId ? bi("编辑 Muse Code 供应商", "Edit Muse Code Provider") : bi("新增 Muse Code 供应商", "Add Muse Code Provider")}</span>
            <button class="icon-op" id="btn-close-modal">${ICO.close}</button>
          </div>
          <div class="modal-body">
            <div class="field">
              <label>${bi("预设模板", "Preset Template")}</label>
              <div class="row" style="gap:6px;flex-wrap:wrap">${presetButtons}</div>
              ${(() => {
                const curPreset = MUSE_CODE_PRESETS.find((x) => x.preset === m.preset);
                return curPreset
                  ? `<div class="hint-text" style="margin-top:6px;line-height:1.45">${esc(bi(curPreset.hintZh, curPreset.hintEn))}</div>`
                  : "";
              })()}
            </div>
            <div class="field">
              <label>${bi("供应商名称", "Provider Name")}</label>
              <input id="m-mc-name" class="input" value="${esc(modal.name)}" placeholder="OpenRouter / Gemini / Magpie" />
            </div>
            <div class="field">
              <label>Base URL</label>
              <input id="m-mc-url" class="input" value="${esc(modal.baseUrl)}" placeholder="https://openrouter.ai/api/v1" />
            </div>
            <div class="field">
              <label>${bi("鉴权模式", "Auth Mode")}</label>
              <select id="m-mc-auth" class="input">
                <option value="bearer" ${modal.authMode === "bearer" ? "selected" : ""}>${bi("Bearer API Key（云端 API / 中转站）", "Bearer API Key (Cloud API / Relay)")}</option>
                <option value="none" ${modal.authMode === "none" ? "selected" : ""}>${bi("无鉴权 none（本地 Magpie / Ollama / 本地网关）", "No Auth - none (Local Magpie / Ollama)")}</option>
              </select>
            </div>
            ${
              modal.authMode === "bearer"
                ? `
              <div class="field">
                <label>API Key <span class="hint-text" style="font-weight:400">(${bi("留空则写入 auth: bearer，读取终端环境变量 META_API_KEY", "Leave empty to write auth: bearer and use META_API_KEY env")})</span></label>
                <input id="m-mc-key" class="input" type="password" value="${esc(modal.apiKey)}" placeholder="sk-..." />
              </div>
            `
                : ""
            }
            <div class="field">
              <div class="row" style="justify-content:space-between;align-items:center">
                <label style="margin:0">${bi("默认模型（可选）", "Default Model (Optional)")}</label>
                <button class="btn xs" id="btn-mc-modal-test" ${modal.testing ? "disabled" : ""}>
                  ${ICO.zap} ${modal.testing ? bi("测速中…", "Testing…") : bi("测速并拉取模型列表", "Test & Fetch Models")}
                </button>
              </div>
              <input id="m-mc-model" class="input" value="${esc(modal.model)}" placeholder="google/gemini-2.5-pro / gpt-4.1 / deepseek-chat" />
              ${
                modal.testResult
                  ? `<div class="notice-bar ${modal.testResult.ok ? "" : "error"}" style="margin:6px 0 0">${esc(modal.testResult.message)}</div>`
                  : ""
              }
              ${
                modelChips
                  ? `<div class="row" style="gap:5px;flex-wrap:wrap;margin-top:8px;max-height:110px;overflow:auto">${modelChips}</div>`
                  : ""
              }
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" id="btn-cancel-modal">${bi("取消", "Cancel")}</button>
            <button class="btn primary" id="btn-submit-mc-provider">${bi("保存供应商", "Save Provider")}</button>
          </div>
        </div>
      </div>
    `;
  }

  return "";
}

function renderLockScreen(): string {
  if (!appLocked || !privacyPin) return "";
  return `
    <div class="lock-overlay">
      <div class="lock-card">
        <div class="lock-icon">${ICO.lock}</div>
        <h2 style="font-size:17px;font-weight:750;margin:0">${t("lockHeading", languagePref)}</h2>
        <p class="hint-text" style="margin:0">${t("lockSub", languagePref)}</p>
        <input id="lock-pin-input" class="input" type="password" inputmode="numeric" maxlength="8" placeholder="${t("lockPlaceholder", languagePref)}" style="text-align:center;letter-spacing:0.25em;font-size:16px" autofocus />
        ${lockError ? `<div class="notice-bar error" style="width:100%;margin:0">${esc(lockError)}</div>` : ""}
        <button class="btn primary" id="btn-unlock-pin" style="width:100%;justify-content:center">${t("lockUnlock", languagePref)}</button>
      </div>
    </div>
  `;
}

// The native side positions the Muse webview with layout constants, but
// WebView2 scales this UI for the Windows text-size setting, so the rendered
// sidebar/topbar can be wider/taller than the constants and the webview
// covers a strip of the UI. Report what actually rendered (CSS pixels plus
// the CSS viewport, which lets the native side convert back to window
// coordinates). Anything the current view can't measure stays null and the
// native side keeps its last good value.
let lastReportedStageLayout = "";
let stageLayoutTimer: number | null = null;
function scheduleStageLayoutReport(): void {
  if (stageLayoutTimer !== null) window.clearTimeout(stageLayoutTimer);
  stageLayoutTimer = window.setTimeout(() => {
    stageLayoutTimer = null;
    reportStageLayout();
  }, 260);
}
function reportStageLayout(): void {
  const sidebar = document.querySelector(".sidebar:not(.collapsed)");
  const topbar = document.querySelector(".topbar");
  const promptBar = document.querySelector(".prompt-bar");
  const rect = (el: Element | null) => (el ? el.getBoundingClientRect() : null);
  const sidebarRect = rect(sidebar);
  const topbarRect = rect(topbar);
  const promptRect = rect(promptBar);
  const layout = {
    sidebarWidth: sidebarRect && sidebarRect.width > 40 ? sidebarRect.width : null,
    stageTop: promptRect && promptRect.bottom > 40 ? promptRect.bottom : null,
    topBarHeight: topbarRect && topbarRect.height > 10 ? topbarRect.height : null,
    viewportWidth: window.innerWidth,
    viewportHeight: window.innerHeight,
  };
  if (!layout.viewportWidth || !layout.viewportHeight) return;
  const key = JSON.stringify(layout);
  if (key === lastReportedStageLayout) return;
  lastReportedStageLayout = key;
  void api.reportStageLayout(layout).catch(() => {
    lastReportedStageLayout = "";
  });
}

function render(): void {
  applyTheme();
  applyDynamicAvatarAccent();
  const root = document.getElementById("app");
  if (!root || !snapshot) return;

  const curNotice = snapshot.notice || null;
  if (curNotice !== lastSeenSnapshotNotice) {
    lastSeenSnapshotNotice = curNotice;
    if (snapshotNoticeTimer !== null) {
      window.clearTimeout(snapshotNoticeTimer);
      snapshotNoticeTimer = null;
    }
    if (curNotice) {
      if (dismissedSnapshotNotice === curNotice) {
        dismissedSnapshotNotice = null;
      }
      snapshotNoticeTimer = window.setTimeout(() => {
        snapshotNoticeTimer = null;
        if (snapshot?.notice === curNotice) {
          dismissedSnapshotNotice = curNotice;
          render();
        }
      }, 5000);
    } else {
      dismissedSnapshotNotice = null;
    }
  }

  if (appLocked && privacyPin) {
    const existingPin = document.getElementById("lock-pin-input") as HTMLInputElement | null;
    const savedPinVal = existingPin?.value || "";
    const wasFocused = document.activeElement === existingPin;
    lastRenderedShellHtml = "";
    void api.setModalOpen(true);
    root.innerHTML = renderLockScreen();
    const inp = document.getElementById("lock-pin-input") as HTMLInputElement | null;
    if (inp && savedPinVal) inp.value = savedPinVal;
    const tryUnlock = () => {
      if ((inp?.value || "").trim() === privacyPin) {
        appLocked = false;
        lockError = "";
        void api.setModalOpen(Boolean(modal));
        render();
      } else {
        lockError = t("lockWrong", languagePref);
        if (inp) inp.value = "";
        render();
      }
    };
    document.getElementById("btn-unlock-pin")?.addEventListener("click", tryUnlock);
    inp?.addEventListener("keydown", (e) => {
      if (e.key === "Enter") tryUnlock();
    });
    if (wasFocused || !existingPin) inp?.focus();
    return;
  }

  const prevSidebarScroll = document.querySelector(".sidebar-body")?.scrollTop ?? 0;
  const prevStageScroll = document.querySelector(".stage-body")?.scrollTop ?? 0;
  const prevModalScroll = document.querySelector(".modal-body")?.scrollTop ?? 0;

  let stageHtml = "";
  if (miniMode) stageHtml = `<main class="stage"></main>`;
  else if (snapshot.activeSection === "accounts") stageHtml = renderAccountsStage();
  else if (snapshot.activeSection === "groups")
    stageHtml = getActiveDirectChat() ? renderDirectStage() : renderGroupStage();
  else if (snapshot.activeSection === "skills_plugins") stageHtml = renderSkillsPluginsStage();
  else if (snapshot.activeSection === "muse_code") stageHtml = renderMuseCodeStage();
  else if (snapshot.activeSection === "usage") stageHtml = renderUsageStage();
  else if (snapshot.activeSection === "sync") stageHtml = renderSyncStage();
  else if (snapshot.activeSection === "memory_backup") stageHtml = renderMemoryBackupStage();
  else stageHtml = renderSettingsStage();

  const showFloatingNotice = sectionHasSidebar(snapshot.activeSection) && (sidebarCollapsed || miniMode);
  const floatingNoticeHtml = showFloatingNotice
    ? (() => {
        const inner = renderSubViewNotice();
        return inner ? `<div class="floating-topbar-notice">${inner}</div>` : "";
      })()
    : "";

  const nextHtml = `
    <div class="app-frame">
      ${renderTopBar()}
      ${floatingNoticeHtml}
      <div class="workspace">
        ${miniMode ? "" : renderSidebar()}
        ${stageHtml}
      </div>
    </div>
    ${renderModal()}
  `;
  const resolvedLang = resolveLang(languagePref);
  document.documentElement.lang = resolvedLang;
  if (nextHtml === lastRenderedShellHtml && resolvedLang === lastRenderedShellLang) {
    return;
  }

  // Fast-path: surgical #chat-feed-only update during group chat streaming so #group-input
  // NEVER loses focus or cancels Chinese IME composition.
  const FEED_START_MARK = "<!--MUSE_CHAT_FEED_START-->";
  const FEED_END_MARK = "<!--MUSE_CHAT_FEED_END-->";
  const feedStartIdx = nextHtml.indexOf(FEED_START_MARK);
  const feedEndIdx = feedStartIdx >= 0 ? nextHtml.indexOf(FEED_END_MARK, feedStartIdx) : -1;
  const hasFeedMarkers = feedStartIdx >= 0 && feedEndIdx > feedStartIdx && !modal;
  const nextFeedHtml = hasFeedMarkers
    ? nextHtml.slice(feedStartIdx + FEED_START_MARK.length, feedEndIdx)
    : "";
  const nextShellNoFeed = hasFeedMarkers
    ? nextHtml.slice(0, feedStartIdx) + "<!--MUSE_CHAT_FEED-->" + nextHtml.slice(feedEndIdx + FEED_END_MARK.length)
    : "";

  const patchExistingFeedOnly = (): boolean => {
    const existingFeed = document.getElementById("chat-feed");
    if (!hasFeedMarkers || !existingFeed) return false;
    const activeGid = snapshot?.activeGroupId || "";
    if (existingFeed.dataset.groupId !== activeGid) return false;
    if (nextFeedHtml !== lastRenderedGroupFeedHtml) {
      const wasNearBottom =
        existingFeed.scrollHeight - existingFeed.scrollTop - existingFeed.clientHeight < 96;
      const prevFeedTop = existingFeed.scrollTop;
      existingFeed.innerHTML = nextFeedHtml;
      if (resolvedLang === "en-US") {
        applyEnglishDomPass(existingFeed);
      }
      bindGroupFeedEvents();
      if (wasNearBottom) existingFeed.scrollTop = existingFeed.scrollHeight;
      else existingFeed.scrollTop = prevFeedTop;
      lastRenderedGroupFeedHtml = nextFeedHtml;
    }
    return true;
  };

  if (
    hasFeedMarkers &&
    nextShellNoFeed === lastRenderedGroupShellNoFeed &&
    resolvedLang === lastRenderedShellLang &&
    patchExistingFeedOnly()
  ) {
    lastRenderedShellHtml = nextHtml;
    return;
  }

  // Never tear down the DOM while a native select menu is open:
  // replacing innerHTML closes the menu and discards the pick.
  if (selectMenuOpenId) {
    pendingRenderAfterSelect = true;
    return;
  }
  pendingRenderAfterSelect = false;

  // Never tear down the DOM while the user is actively composing CJK/IME text in any input/textarea
  const curActiveEl = document.activeElement as HTMLInputElement | HTMLTextAreaElement | null;
  const isEditingInput = Boolean(
    curActiveEl &&
      (curActiveEl.tagName === "TEXTAREA" || curActiveEl.tagName === "INPUT") &&
      root.contains(curActiveEl)
  );
  if (isImeComposing && isEditingInput) {
    if (hasFeedMarkers) patchExistingFeedOnly();
    pendingRenderAfterIme = true;
    return;
  }

  // Preserve active input/textarea focus + cursor selection + smart feed scroll across full shell re-renders
  const focusId = isEditingInput && curActiveEl?.id ? curActiveEl.id : null;
  const selectFocusId =
    curActiveEl?.tagName === "SELECT" && curActiveEl.id && root.contains(curActiveEl)
      ? curActiveEl.id
      : null;
  const focusSelStart =
    focusId && typeof curActiveEl?.selectionStart === "number" ? curActiveEl.selectionStart : null;
  const focusSelEnd =
    focusId && typeof curActiveEl?.selectionEnd === "number" ? curActiveEl.selectionEnd : null;
  const prevFeedEl = document.getElementById("chat-feed");
  const prevFeedGroupId = prevFeedEl?.dataset.groupId || "";
  const prevFeedScroll = prevFeedEl?.scrollTop ?? 0;
  const prevFeedWasNearBottom =
    !prevFeedEl || prevFeedEl.scrollHeight - prevFeedEl.scrollTop - prevFeedEl.clientHeight < 96;

  lastRenderedShellHtml = nextHtml;
  lastRenderedShellLang = resolvedLang;
  lastRenderedGroupFeedHtml = hasFeedMarkers ? nextFeedHtml : "";
  lastRenderedGroupShellNoFeed = hasFeedMarkers ? nextShellNoFeed : "";
  root.innerHTML = nextHtml;
  modalNeedsAnim = false;
  if (resolvedLang === "en-US") {
    applyEnglishDomPass(root);
  }

  bindEvents();
  requestAnimationFrame(reportStageLayout);
  // The sidebar animates its width; measure again once it has settled.
  scheduleStageLayoutReport();

  const nextSidebar = document.querySelector(".sidebar-body");
  if (nextSidebar && prevSidebarScroll > 0) nextSidebar.scrollTop = prevSidebarScroll;
  const nextStage = document.querySelector(".stage-body");
  if (nextStage && prevStageScroll > 0) nextStage.scrollTop = prevStageScroll;
  const nextModal = document.querySelector(".modal-body");
  if (nextModal && prevModalScroll > 0) nextModal.scrollTop = prevModalScroll;
  const feed = document.getElementById("chat-feed");
  if (feed) {
    if (prevFeedGroupId && feed.dataset.groupId === prevFeedGroupId && !prevFeedWasNearBottom) {
      feed.scrollTop = prevFeedScroll;
    } else {
      feed.scrollTop = feed.scrollHeight;
    }
  }

  if (selectFocusId && document.activeElement?.id !== selectFocusId) {
    document.getElementById(selectFocusId)?.focus({ preventScroll: true });
  }
  if (focusId) {
    const restored = document.getElementById(focusId) as HTMLInputElement | HTMLTextAreaElement | null;
    if (restored && !restored.disabled) {
      restored.focus({ preventScroll: true });
      if (focusSelStart !== null && focusSelEnd !== null) {
        try {
          const maxLen = restored.value.length;
          restored.setSelectionRange(Math.min(focusSelStart, maxLen), Math.min(focusSelEnd, maxLen));
        } catch {
          // ignore input types that don't support setSelectionRange
        }
      }
    }
  }
}

// ------------------------------------------------------------------ Event Binding

function openAddAccountModal(): Promise<void> {
  return openModal({
    kind: "account",
    editingId: null,
    alias: "",
    email: "",
    note: "",
    tags: "",
    proxyUrl: "",
    timezone: "",
    cookieText: "",
    proxyTestMsg: "",
    protocolEnabled: true,
  });
}

function openCreateGroupModal(template?: GroupScenarioTemplate): Promise<void> {
  const isEn = resolveLang(languagePref) === "en-US";
  const defaultMembers: MemberKey[] = [
    ...(snapshot?.accounts.slice(0, 3).map((a) => ({ kind: "muse" as const, id: a.id })) || []),
    ...(snapshot?.externalAgents.slice(0, 2).map((e) => ({
      kind: (e.kind === "openai_api" ? "api" : "cli") as MemberKind,
      id: e.id,
    })) || []),
  ].slice(0, template ? 3 : 2);
  return openModal({
    kind: "group",
    editingId: null,
    name: template ? (isEn ? template.nameEn : template.nameZh) : "",
    members: defaultMembers,
    templateId: template?.id || null,
    workflowMode: template?.workflowMode,
    sharedContext: template?.sharedContext,
  });
}

async function refreshGroupSharePreview(): Promise<void> {
  if (!modal || modal.kind !== "group_share" || !snapshot) return;
  const currentModal = modal;
  const g = snapshot.groupChats.find((x) => x.id === currentModal.groupId);
  if (!g) return;
  const reqSeq = (currentModal.renderSeq || 0) + 1;
  currentModal.renderSeq = reqSeq;
  const reqSnapshot = {
    renderSeq: reqSeq,
    scope: currentModal.scope,
    theme: currentModal.theme,
    redactEmails: currentModal.redactEmails,
  };
  // Invalidate any stale preview immediately so Save/Copy cannot export outdated options (e.g. unredacted image)
  currentModal.previewDataUrl = "";
  currentModal.stats = null;
  currentModal.rendering = true;
  currentModal.error = "";
  render();
  try {
    const result = await renderGroupShareCard({
      group: g,
      scope: reqSnapshot.scope,
      theme: reqSnapshot.theme,
      redactEmails: reqSnapshot.redactEmails,
    });
    if (
      modal !== currentModal ||
      !isSharePreviewCommitValid(reqSnapshot, {
        renderSeq: currentModal.renderSeq,
        scope: currentModal.scope,
        theme: currentModal.theme,
        redactEmails: currentModal.redactEmails,
      })
    ) {
      return;
    }
    currentModal.previewDataUrl = result.dataUrl;
    currentModal.stats = result;
    currentModal.rendering = false;
    render();
  } catch (err) {
    if (
      modal !== currentModal ||
      !isSharePreviewCommitValid(reqSnapshot, {
        renderSeq: currentModal.renderSeq,
        scope: currentModal.scope,
        theme: currentModal.theme,
        redactEmails: currentModal.redactEmails,
      })
    ) {
      return;
    }
    currentModal.previewDataUrl = "";
    currentModal.stats = null;
    currentModal.rendering = false;
    currentModal.error = err instanceof Error ? err.message : String(err);
    render();
  }
}

function openNewSkillModal(): Promise<void> {
  return openModal({
    kind: "skill_editor",
    editingId: null,
    name: "",
    slug: "",
    description: "",
    category: "自定义",
    scope: "global",
    content: "",
  });
}

function bindGroupFeedEvents(): void {
  document.querySelectorAll<HTMLElement>("[data-apply-live-tpl]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      const tpl = GROUP_SCENARIO_TEMPLATES.find((t) => t.id === el.dataset.applyLiveTpl);
      if (!g || !tpl) return;
      void runAction(async () => {
        await api.updateGroupWorkflow(g.id, tpl.workflowMode, 2);
        await api.updateGroupKnowledge({
          groupId: g.id,
          sharedContext: tpl.sharedContext,
          sharedSkills: g.sharedSkills,
          memberRoles: applyGroupTemplateToMembers(tpl, g.members),
        });
        showToast(bi(`已套用「${tpl.nameZh}」场景模板`, `Applied "${tpl.nameEn}" template`));
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-quote-msg]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      const msg = g?.messages.find((m) => m.id === el.dataset.quoteMsg);
      if (!g || !msg) return;
      const snippet = msg.content.replace(/\s+/g, " ").trim().slice(0, 180);
      groupQuoteByGroup.set(g.id, {
        messageId: msg.id,
        senderName: msg.senderName,
        snippet,
      });
      if (msg.sender && !selectedGroupTargets.some((t) => memberId(t) === memberId(msg.sender!))) {
        selectedGroupTargets = [msg.sender];
        selectedAutoChannels = [];
      }
      lastRenderedShellHtml = "";
      render();
      (document.getElementById("group-input") as HTMLTextAreaElement | null)?.focus();
    };
  });

  document.querySelectorAll<HTMLElement>("[data-preview-img-msg]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      const msg = g?.messages.find((m) => m.id === el.dataset.previewImgMsg);
      const idx = Number(el.dataset.previewImgIdx || 0);
      const att = msg?.attachments?.[idx];
      if (!att) return;
      void openModal({
        kind: "image_preview",
        src: att.dataUrl,
        name: att.name || "image.png",
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-preview-artifact-msg]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      const msg = g?.messages.find((m) => m.id === el.dataset.previewArtifactMsg);
      const idx = Number(el.dataset.previewArtifactIdx || 0);
      const art = msg?.artifacts?.[idx];
      const src = art?.dataUrl || art?.url || "";
      if (!src) return;
      void openModal({ kind: "image_preview", src, name: "generated.png" });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-play-artifact-msg]").forEach((el) => {
    el.onclick = () => {
      const msgId = el.dataset.playArtifactMsg!;
      const idx = Number(el.dataset.playArtifactIdx || 0);
      void runAction(async () => {
        const prev = await api.getArtifactPreview({ messageId: msgId, index: idx });
        await openModal({
          kind: "image_preview",
          src: prev.dataUrl,
          name: prev.name || bi("产物预览", "Artifact preview"),
          mediaKind: prev.kind === "video" ? "video" : "image",
        });
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-save-artifact-msg]").forEach((el) => {
    el.onclick = () => {
      void runAction(() =>
        api.saveGroupArtifact({
          messageId: el.dataset.saveArtifactMsg!,
          index: Number(el.dataset.saveArtifactIdx || 0),
        })
      );
    };
  });

  document.querySelectorAll<HTMLElement>("[data-mermaid-toggle]").forEach((btn) => {
    btn.onclick = () => {
      const card = btn.closest(".gm-mermaid-card");
      if (!card) return;
      const svgBox = card.querySelector<HTMLElement>(".gm-mermaid-svg");
      const srcBox = card.querySelector<HTMLElement>(".gm-mermaid-src");
      if (!svgBox || !srcBox) return;
      const showingSrc = srcBox.style.display !== "none";
      srcBox.style.display = showingSrc ? "none" : "block";
      svgBox.style.display = showingSrc ? "block" : "none";
      btn.textContent = showingSrc ? bi("源码", "Source") : bi("图表", "Diagram");
    };
  });

  document.querySelectorAll<HTMLElement>("[data-mermaid-copy], [data-copy-code]").forEach((btn) => {
    btn.onclick = () => {
      const b64 = btn.dataset.mermaidCopy || btn.dataset.copyCode || "";
      const decoded = decodeUtf8Base64(b64);
      if (!decoded) return;
      void navigator.clipboard
        ?.writeText(decoded)
        .then(() => showToast(bi("已复制代码到剪贴板", "Code copied to clipboard")))
        .catch(() => showToast(bi("复制失败", "Copy failed"), true));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-open-ext-url]").forEach((a) => {
    a.onclick = (e) => {
      e.preventDefault();
      const u = a.dataset.openExtUrl;
      if (u && /^https?:\/\//i.test(u)) void api.openExternalUrl(u);
    };
  });

  document.querySelectorAll<HTMLElement>("[data-pin-msg]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      const msg = g?.messages.find((m) => m.id === el.dataset.pinMsg);
      if (!g || !msg) return;
      void runAction(() =>
        api.appendGroupSharedContext(g.id, `[${msg.senderName}] ${msg.content.slice(0, 600)}`)
      );
    };
  });

  document.querySelectorAll<HTMLElement>("[data-approval-msg]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      if (g && el.dataset.approvalMsg && el.dataset.approvalDecision) {
        void runAction(() =>
          api.decideGroupApproval({
            groupId: g.id,
            messageId: el.dataset.approvalMsg!,
            decision: el.dataset.approvalDecision!,
          })
        );
      }
    };
  });

  // P1 direct chats
  document.querySelectorAll<HTMLElement>("[data-groups-tab]").forEach((el) => {
    el.onclick = () => {
      groupsTab = el.dataset.groupsTab === "direct" ? "direct" : "groups";
      if (groupsTab === "groups" && snapshot?.activeDirectChatId) {
        void runAction(() => api.selectDirectChat(null));
      } else {
        lastRenderedShellHtml = "";
        render();
      }
    };
  });
  document.getElementById("btn-new-direct")?.addEventListener("click", () => {
    const picker = document.getElementById("direct-member-picker") as HTMLSelectElement | null;
    const raw = picker?.value || "";
    const sep = raw.indexOf(":");
    if (sep < 0) return;
    const member = { kind: raw.slice(0, sep), id: raw.slice(sep + 1) } as MemberKey;
    void runAction(() => api.createDirectChat({ member }));
  });
  document.querySelectorAll<HTMLElement>("[data-select-direct]").forEach((el) => {
    el.onclick = (e) => {
      if ((e.target as HTMLElement).closest("[data-stop-prop]")) return;
      groupsTab = "direct";
      void runAction(() => api.selectDirectChat(el.dataset.selectDirect!));
    };
  });
  document.querySelectorAll<HTMLElement>("[data-delete-direct]").forEach((el) => {
    el.onclick = () => {
      if (!confirm(bi("删除该单聊？删除会同步到其他设备。", "Delete this direct chat? Deletion syncs."))) return;
      void runAction(() => api.deleteDirectChat(el.dataset.deleteDirect!));
    };
  });
  document.querySelectorAll<HTMLElement>("[data-direct-approval-msg]").forEach((el) => {
    el.onclick = () => {
      const chat = getActiveDirectChat();
      if (chat && el.dataset.directApprovalMsg && el.dataset.approvalDecision) {
        void runAction(() =>
          api.decideDirectApproval({
            chatId: chat.id,
            messageId: el.dataset.directApprovalMsg!,
            decision: el.dataset.approvalDecision!,
          })
        );
      }
    };
  });
  document.getElementById("btn-direct-stop")?.addEventListener("click", () => {
    const chat = getActiveDirectChat();
    if (chat) void runAction(() => api.stopDirectChat(chat.id));
  });
  document.getElementById("btn-direct-attach")?.addEventListener("click", () => {
    const chat = getActiveDirectChat();
    if (!chat) return;
    void runAction(async () => {
      const res = await api.pickGroupAttachments();
      if (res.canceled || !res.attachments?.length) return;
      groupAttachmentsByGroup.set(
        chat.id,
        [...getGroupAttachments(chat.id), ...res.attachments].slice(0, 4)
      );
      lastRenderedShellHtml = "";
      render();
    });
  });
  document.querySelectorAll<HTMLElement>("[data-direct-remove-att]").forEach((el) => {
    el.onclick = () => {
      const chat = getActiveDirectChat();
      if (!chat) return;
      const idx = Number(el.dataset.directRemoveAtt);
      groupAttachmentsByGroup.set(
        chat.id,
        getGroupAttachments(chat.id).filter((_, i) => i !== idx)
      );
      lastRenderedShellHtml = "";
      render();
    };
  });
  const directInput = document.getElementById("direct-composer-input") as HTMLTextAreaElement | null;
  if (directInput) {
    const chat = getActiveDirectChat();
    directInput.addEventListener("input", () => {
      if (chat) directDraftByChat.set(chat.id, directInput.value);
    });
    directInput.addEventListener("keydown", (e) => {
      if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        document.getElementById("btn-direct-send")?.click();
      }
    });
    directInput.addEventListener("paste", (e) => {
      const files = Array.from(e.clipboardData?.files || []);
      const images = files.filter((f) => f.type.startsWith("image/"));
      if (chat && images.length > 0) {
        e.preventDefault();
        void addImageFilesToGroup(chat.id, images);
      }
    });
  }
  const directDrop = document.getElementById("direct-composer-drop");
  if (directDrop) {
    directDrop.addEventListener("dragover", (e) => e.preventDefault());
    directDrop.addEventListener("drop", (e) => {
      e.preventDefault();
      const chat = getActiveDirectChat();
      if (!chat) return;
      const files = Array.from(e.dataTransfer?.files || []);
      const images = files.filter((f) => f.type.startsWith("image/") && f.size <= 4 * 1024 * 1024);
      const others = files.filter((f) => !images.includes(f));
      if (images.length > 0) void addImageFilesToGroup(chat.id, images);
      if (others.length > 0) void addFilesToGroupChunked(chat.id, others);
    });
  }
  document.getElementById("btn-direct-send")?.addEventListener("click", () => {
    const chat = getActiveDirectChat();
    const input = document.getElementById("direct-composer-input") as HTMLTextAreaElement | null;
    if (!chat || !input) return;
    const content = input.value.trim();
    const attachments = getGroupAttachments(chat.id);
    if (!content && attachments.length === 0) return;
    void runAction(async () => {
      await api.sendDirectMessage({ chatId: chat.id, content, attachments });
      directDraftByChat.delete(chat.id);
      groupAttachmentsByGroup.delete(chat.id);
      bumpGroupAttachmentEpoch(chat.id);
    });
  });

  document.querySelectorAll<HTMLInputElement>("[data-model-input]").forEach((el) => {
    el.addEventListener("change", () => {
      const model = el.value.trim() || null;
      const member = {
        kind: el.dataset.modelMemberKind,
        id: el.dataset.modelMemberId,
      } as MemberKey;
      if (el.dataset.modelScope === "direct" && el.dataset.modelChatId) {
        void runAction(() =>
          api.setDirectChatModel({ chatId: el.dataset.modelChatId!, model })
        );
      } else if (el.dataset.modelScope === "group" && el.dataset.modelGroupId) {
        void runAction(() =>
          api.setGroupMemberModel({ groupId: el.dataset.modelGroupId!, member, model })
        );
      }
    });
  });
  document.querySelectorAll<HTMLElement>("[data-fetch-models]").forEach((el) => {
    el.onclick = () => {
      const agentId = el.dataset.fetchModels!;
      void runAction(async () => {
        try {
          const res = await api.fetchExternalModels(agentId);
          fetchedModelsByAgent.set(agentId, res.models || []);
          modelFetchNoticeByAgent.set(
            agentId,
            bi(`已拉取 ${res.models?.length || 0} 个模型`, `${res.models?.length || 0} models`)
          );
        } catch (err) {
          modelFetchNoticeByAgent.set(
            agentId,
            bi("拉取失败，用配置模型或手输", "Fetch failed; use config/manual")
          );
          showToast(String((err as Error)?.message || err), true);
        }
        lastRenderedShellHtml = "";
        render();
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-retry-msg]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      if (g) void runAction(() => api.retryGroupMessage(g.id, el.dataset.retryMsg!));
    };
  });
}

function bindEvents(): void {
  document.querySelectorAll<HTMLElement>("[data-nav]").forEach((el) => {
    el.onclick = () => {
      const sec = el.dataset.nav as AppSection;
      if (sec !== "sync") {
        relayVaultDraftDirty = false;
        relayVaultDraft = null;
      }
      void runAction(() => api.setSection(sec));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-open-url]").forEach((el) => {
    el.onclick = (e) => {
      e.preventDefault();
      const url = el.dataset.openUrl;
      if (url) void runAction(() => api.openExternalUrl(url));
    };
  });

  document.getElementById("btn-back-workspace")?.addEventListener("click", () => {
    void runAction(() => api.setSection("accounts"));
  });

  document.getElementById("btn-toggle-sidebar")?.addEventListener("click", () => {
    void toggleSidebar();
  });

  document.getElementById("btn-toggle-lang")?.addEventListener("click", () => {
    const next: LanguageMode = resolveLang(languagePref) === "zh-CN" ? "en-US" : "zh-CN";
    languagePref = next;
    saveLanguagePref(next);
    render();
  });

  document.getElementById("btn-toggle-theme")?.addEventListener("click", () => {
    const isDark = document.documentElement.dataset.theme === "dark";
    void runAction(() => api.updateSettings({ theme: isDark ? "light" : "dark" }));
  });

  const openTasksModal = async () => {
    await openModal({ kind: "tasks", loading: true, items: [] });
    try {
      const items = await api.scanScheduledTasks();
      if (modal?.kind === "tasks") {
        modal = { kind: "tasks", loading: false, items };
        render();
      }
    } catch {
      if (modal?.kind === "tasks") {
        modal = { kind: "tasks", loading: false, items: [] };
        render();
      }
    }
  };
  const toggleMiniCompanion = async () => {
    const next = !miniMode;
    try {
      if (next && snapshot && snapshot.activeSection !== "accounts") {
        await api.setSection("accounts");
      }
      if (modal) await openModal(null);
      const res = await api.setMiniMode(next);
      miniMode = Boolean(res?.mini);
      render();
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err), true);
    }
  };
  const lockAppNow = () => {
    if (!privacyPin) return;
    appLocked = true;
    lockError = "";
    void api.setModalOpen(true);
    render();
  };

  document.getElementById("btn-toggle-split-view")?.addEventListener("click", () => {
    if (isSplitViewActive()) void closeSplitView();
    else void openSplitView();
  });
  document.getElementById("btn-split-swap")?.addEventListener("click", () => {
    void swapSplitAccounts();
  });
  document.getElementById("btn-split-close")?.addEventListener("click", () => {
    void closeSplitView();
  });
  document.getElementById("btn-toggle-split-dual")?.addEventListener("click", () => {
    splitDualSend = !splitDualSend;
    render();
  });
  document.getElementById("split-secondary-select")?.addEventListener("change", (e) => {
    const nextId = (e.target as HTMLSelectElement).value;
    if (nextId) void openSplitView(nextId);
  });
  document.querySelectorAll<HTMLElement>("[data-split-open]").forEach((el) => {
    el.onclick = (e) => {
      e.stopPropagation();
      const targetId = el.dataset.splitOpen;
      if (!targetId) return;
      if (splitSecondaryAccountId === targetId && isSplitViewActive()) {
        void closeSplitView();
      } else {
        void openSplitView(targetId);
      }
    };
  });
  document.querySelectorAll<HTMLElement>("[data-split-drag]").forEach((handle) => {
    handle.ondblclick = () => {
      if (!splitSecondaryAccountId) return;
      splitRatio = 0.5;
      void api.setSplitView(splitSecondaryAccountId, 0.5).then(() => render());
    };
    handle.onpointerdown = (ev: PointerEvent) => {
      const shell = document.getElementById("split-stage-shell");
      if (!shell || !splitSecondaryAccountId) return;
      ev.preventDefault();
      handle.setPointerCapture?.(ev.pointerId);
      const dividerEl = document.getElementById("split-divider");
      const headerEl = shell.querySelector<HTMLElement>(".split-header-bar");
      dividerEl?.classList.add("dragging");
      const rect = shell.getBoundingClientRect();
      let rafId = 0;
      let latestRatio = splitRatio;

      const applyRatio = (clientX: number) => {
        if (rect.width <= 120) return;
        latestRatio = Math.max(0.28, Math.min(0.72, (clientX - rect.left) / rect.width));
        splitRatio = latestRatio;
        const pct = (latestRatio * 100).toFixed(2);
        if (dividerEl) dividerEl.style.left = `calc(${pct}% - 3px)`;
        if (headerEl) headerEl.style.gridTemplateColumns = `calc(${pct}% - 3px) 6px 1fr`;
        if (!rafId && splitSecondaryAccountId) {
          const secId = splitSecondaryAccountId;
          rafId = requestAnimationFrame(() => {
            rafId = 0;
            void api.setSplitView(secId, latestRatio);
          });
        }
      };

      const onMove = (me: PointerEvent) => applyRatio(me.clientX);
      const onUp = () => {
        dividerEl?.classList.remove("dragging");
        window.removeEventListener("pointermove", onMove);
        window.removeEventListener("pointerup", onUp);
        window.removeEventListener("pointercancel", onUp);
        if (rafId) {
          cancelAnimationFrame(rafId);
          rafId = 0;
        }
        if (splitSecondaryAccountId) {
          void api.setSplitView(splitSecondaryAccountId, latestRatio);
        }
      };
      window.addEventListener("pointermove", onMove);
      window.addEventListener("pointerup", onUp);
      window.addEventListener("pointercancel", onUp);
    };
  });

  document.getElementById("btn-open-tasks-modal")?.addEventListener("click", () => {
    void openTasksModal();
  });
  document.getElementById("btn-toggle-mini-mode")?.addEventListener("click", () => {
    void toggleMiniCompanion();
  });
  document.getElementById("btn-lock-now")?.addEventListener("click", lockAppNow);
  document.getElementById("btn-settings-lock-now")?.addEventListener("click", lockAppNow);

  document.querySelectorAll<HTMLElement>("[data-mini-select-acc]").forEach((el) => {
    el.onclick = () => {
      void runAction(() => api.selectAccount(el.dataset.miniSelectAcc!));
    };
  });

  document.getElementById("btn-tasks-rescan")?.addEventListener("click", () => {
    void openTasksModal();
  });
  document.querySelectorAll<HTMLElement>("[data-task-open-acc]").forEach((el) => {
    el.onclick = () => {
      const accId = el.dataset.taskOpenAcc!;
      void (async () => {
        await openModal(null);
        await runAction(() => api.selectAccount(accId));
      })();
    };
  });

  const cmdInp = document.getElementById("cmd-palette-input") as HTMLInputElement | null;
  if (cmdInp && modal?.kind === "command_palette") {
    cmdInp.focus();
    cmdInp.setSelectionRange(cmdInp.value.length, cmdInp.value.length);
    cmdInp.addEventListener("input", () => {
      if (modal?.kind === "command_palette") {
        modal.query = cmdInp.value;
        render();
      }
    });
    cmdInp.addEventListener("keydown", (e) => {
      if (e.key === "Enter") {
        e.preventDefault();
        document.querySelector<HTMLElement>(".cmd-list .cmd-item")?.click();
      }
    });
  }
  document.querySelectorAll<HTMLElement>("[data-cmd-acc]").forEach((el) => {
    el.onclick = () => {
      const id = el.dataset.cmdAcc!;
      void (async () => {
        await openModal(null);
        await runAction(() => api.selectAccount(id));
      })();
    };
  });
  document.querySelectorAll<HTMLElement>("[data-cmd-prompt]").forEach((el) => {
    el.onclick = () => {
      const qp = snapshot?.quickPrompts?.find((p) => p.id === el.dataset.cmdPrompt);
      if (!qp) return;
      void (async () => {
        await openModal(null);
        await api.setSection("accounts");
        await api.injectTextToActiveMuse(qp.content, false);
        showToast(bi(`已填入「${qp.label}」`, `Inserted '${qp.label}'`));
      })();
    };
  });
  document.querySelectorAll<HTMLElement>("[data-cmd-action]").forEach((el) => {
    el.onclick = () => {
      const act = el.dataset.cmdAction!;
      void (async () => {
        await openModal(null);
        if (act === "mini") await toggleMiniCompanion();
        else if (act === "tasks") await openTasksModal();
        else if (act === "best") await runAction(() => api.switchToBestQuotaAccount());
        else if (act === "handoff") await runAction(() => api.continueConversationOnBestAccount());
        else if (act === "relay") document.getElementById("btn-open-relay-modal")?.click();
        else if (act === "zoom_in") {
          const r = await api.setActiveMuseZoom(0.1);
          showToast(`${bi("页面缩放", "Zoom")}: ${r.zoomPercent}%`);
        } else if (act === "zoom_out") {
          const r = await api.setActiveMuseZoom(-0.1);
          showToast(`${bi("页面缩放", "Zoom")}: ${r.zoomPercent}%`);
        } else if (act === "zoom_reset") {
          const r = await api.setActiveMuseZoom(0);
          showToast(`${bi("页面缩放", "Zoom")}: ${r.zoomPercent}%`);
        } else if (act === "theme") {
          const isDark = document.documentElement.dataset.theme === "dark";
          await runAction(() => api.updateSettings({ theme: isDark ? "light" : "dark" }));
        } else if (act === "lang") {
          languagePref = resolveLang(languagePref) === "zh-CN" ? "en-US" : "zh-CN";
          saveLanguagePref(languagePref);
          render();
        } else if (act === "lock") {
          lockAppNow();
        }
      })();
    };
  });

  document.getElementById("btn-open-pin-setup")?.addEventListener("click", () => {
    void openModal({ kind: "pin_setup", pin1: "", pin2: "", error: "" });
  });
  document.getElementById("btn-clear-pin")?.addEventListener("click", () => {
    privacyPin = "";
    try { localStorage.removeItem("muse_privacy_pin_v1"); } catch {}
    showToast(bi("已关闭应用隐私锁", "Privacy PIN lock disabled"));
    render();
  });
  document.getElementById("btn-submit-pin")?.addEventListener("click", () => {
    if (modal?.kind !== "pin_setup") return;
    const p1 = ((document.getElementById("m-pin-1") as HTMLInputElement | null)?.value || "").trim();
    const p2 = ((document.getElementById("m-pin-2") as HTMLInputElement | null)?.value || "").trim();
    if (!/^\d{4,8}$/.test(p1)) {
      modal.pin1 = p1; modal.pin2 = p2;
      modal.error = bi("请输入 4–8 位纯数字 PIN 码", "Enter a 4–8 digit numeric PIN");
      render();
      return;
    }
    if (p1 !== p2) {
      modal.pin1 = p1; modal.pin2 = p2;
      modal.error = bi("两次输入的 PIN 码不一致", "PIN codes do not match");
      render();
      return;
    }
    privacyPin = p1;
    try { localStorage.setItem("muse_privacy_pin_v1", p1); } catch {}
    void openModal(null);
    showToast(bi("隐私 PIN 码已保存", "Privacy PIN saved"));
  });

  document.getElementById("set-dynamic-accent")?.addEventListener("change", (e) => {
    dynamicAvatarAccent = (e.target as HTMLInputElement).checked;
    try { localStorage.setItem("muse_dynamic_accent_v1", dynamicAvatarAccent ? "1" : "0"); } catch {}
    applyDynamicAvatarAccent();
    render();
  });

  bindIsolationToggles();

  document.getElementById("btn-top-primary-cta")?.addEventListener("click", () => {
    const sec = snapshot?.activeSection ?? "accounts";
    if (sec === "accounts") void openAddAccountModal();
    else if (sec === "groups") void openCreateGroupModal();
    else if (sec === "skills_plugins") {
      if (skillsTab === "skills") void openNewSkillModal();
      else if (skillsTab === "sync_hub") document.getElementById("btn-cap-send-audit")?.click();
      else void openModal({ kind: "plugin_install", rawJson: "" });
    } else if (sec === "muse_code") {
      openMuseCodeProviderModal("openrouter");
    }
  });

  document.getElementById("btn-open-relay-modal")?.addEventListener("click", () => {
    const cfg = snapshot?.settings.relay;
    void openModal({
      kind: "relay",
      tab: cfg?.relayUrl ? "remote" : "lan",
      selectedLanIdx: 0,
      portInput: String(cfg?.port || 17420),
      relayUrlInput: cfg?.relayUrl || "",
      testing: false,
      diagResult: null,
      troubleshootOpen: false,
      troubleshootInput: "",
      troubleshootOutcome: null,
    });
  });

  document.getElementById("btn-open-update-modal")?.addEventListener("click", () => {
    void openModal({ kind: "update" });
  });
  document.getElementById("btn-open-update-modal-settings")?.addEventListener("click", () => {
    void openModal({ kind: "update" });
  });
  document.getElementById("btn-empty-check-update")?.addEventListener("click", () => {
    void runAction(async () => {
      await api.checkForUpdates(false);
      await openModal({ kind: "update" });
    });
  });
  document.getElementById("btn-check-updates")?.addEventListener("click", () => {
    void runAction(() => api.checkForUpdates(false));
  });
  document.getElementById("btn-open-release-url-settings")?.addEventListener("click", () => {
    const url = snapshot?.updateState?.releaseUrl;
    if (url) void runAction(() => api.openExternalUrl(url));
  });

  document.getElementById("account-search-input")?.addEventListener("input", (e) => {
    accountSearch = (e.target as HTMLInputElement).value;
    render();
    const inp = document.getElementById("account-search-input") as HTMLInputElement | null;
    if (inp) {
      inp.focus();
      inp.setSelectionRange(accountSearch.length, accountSearch.length);
    }
  });

  document.getElementById("btn-empty-add")?.addEventListener("click", () => void openAddAccountModal());
  document.getElementById("btn-empty-legacy")?.addEventListener("click", () => {
    void runAction(() => api.importLegacyChromeExport());
  });
  document.getElementById("btn-open-downloads-modal")?.addEventListener("click", () => {
    void openModal({ kind: "downloads" });
  });

  document.getElementById("btn-dismiss-notice")?.addEventListener("click", () => {
    if (localToast) {
      localToast = null;
    } else if (snapshot?.notice) {
      dismissedSnapshotNotice = snapshot.notice;
    }
    render();
  });

  document.getElementById("btn-refresh-all")?.addEventListener("click", () => {
    void runAction(() => api.refreshAccountQuota());
  });

  document.querySelectorAll<HTMLElement>("[data-stop-prop]").forEach((el) => {
    el.addEventListener("click", (e) => e.stopPropagation());
  });

  document.querySelectorAll<HTMLElement>("[data-select-account]").forEach((el) => {
    const accId = el.dataset.selectAccount!;
    el.onclick = () => {
      void runAction(() => api.selectAccount(accId));
    };
    el.addEventListener("contextmenu", (e) => {
      if (!snapshot || accId === snapshot.activeAccountId || snapshot.accounts.length < 2) return;
      e.preventDefault();
      void openSplitView(accId);
    });
    el.addEventListener("dragstart", (e) => {
      draggedAccountId = accId;
      el.classList.add("dragging");
      e.dataTransfer?.setData("text/plain", accId);
    });
    el.addEventListener("dragend", () => {
      draggedAccountId = null;
      el.classList.remove("dragging");
      document.querySelectorAll(".acc-card.drag-over").forEach((c) => c.classList.remove("drag-over"));
    });
    el.addEventListener("dragover", (e) => {
      if (!draggedAccountId || draggedAccountId === accId) return;
      e.preventDefault();
      el.classList.add("drag-over");
    });
    el.addEventListener("dragleave", () => {
      el.classList.remove("drag-over");
    });
    el.addEventListener("drop", (e) => {
      e.preventDefault();
      el.classList.remove("drag-over");
      if (!draggedAccountId || draggedAccountId === accId || !snapshot) return;
      const ids = snapshot.accounts.map((a) => a.id);
      const fromIdx = ids.indexOf(draggedAccountId);
      const toIdx = ids.indexOf(accId);
      if (fromIdx < 0 || toIdx < 0) return;
      ids.splice(fromIdx, 1);
      ids.splice(toIdx, 0, draggedAccountId);
      draggedAccountId = null;
      void runAction(() => api.reorderAccounts(ids));
    });
  });

  document.querySelectorAll<HTMLElement>("[data-filter-tag]").forEach((el) => {
    el.onclick = () => {
      selectedAccountTag = el.dataset.filterTag || "";
      render();
    };
  });

  document.querySelectorAll<HTMLElement>("[data-pin-account]").forEach((el) => {
    el.onclick = () => {
      void runAction(() => api.togglePinAccount(el.dataset.pinAccount!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-edit-account]").forEach((el) => {
    el.onclick = () => {
      const acc = snapshot?.accounts.find((a) => a.id === el.dataset.editAccount);
      if (!acc) return;
      void openModal({
        kind: "account",
        editingId: acc.id,
        alias: acc.alias,
        email: acc.email || "",
        note: acc.note,
        tags: (acc.tags || []).join(", "),
        proxyUrl: acc.proxyUrl || "",
        timezone: acc.timezone || "",
        cookieText: "",
        proxyTestMsg: "",
        protocolEnabled: acc.protocolEnabled !== false,
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-copy-cookie]").forEach((el) => {
    el.onclick = () => {
      void runAction(() => api.copyAccountCookies(el.dataset.copyCookie!, "netscape"));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-meta-center]").forEach((el) => {
    el.onclick = () => {
      void runAction(() => api.openMetaAccountCenter(el.dataset.metaCenter!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-clear-account]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("确定清理该账号隔离容器内的所有登录态并重新登录？")) return;
      void runAction(() => api.clearAccountSession(el.dataset.clearAccount!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-delete-account]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("确定删除该账号及其隔离容器数据？")) return;
      void runAction(() => api.deleteAccount(el.dataset.deleteAccount!));
    };
  });

  document.getElementById("btn-reload-muse")?.addEventListener("click", () => {
    void runAction(() => api.reloadActiveMuse());
  });
  document.getElementById("btn-muse-back")?.addEventListener("click", () => {
    void runAction(() => api.navigateActiveMuse("back"));
  });
  document.getElementById("btn-muse-forward")?.addEventListener("click", () => {
    void runAction(() => api.navigateActiveMuse("forward"));
  });
  document.getElementById("btn-muse-home")?.addEventListener("click", () => {
    void runAction(() => api.navigateActiveMuse("home"));
  });
  document.getElementById("btn-muse-copy-url")?.addEventListener("click", () => {
    void runAction(() => api.copyActiveMuseUrl());
  });
  document.getElementById("btn-switch-best-quota")?.addEventListener("click", () => {
    void runAction(() => api.switchToBestQuotaAccount());
  });
  document.getElementById("btn-continue-best")?.addEventListener("click", () => {
    void runAction(() => api.continueConversationOnBestAccount());
  });
  document.querySelectorAll<HTMLElement>("[data-run-prompt]").forEach((el) => {
    el.onclick = (e) => {
      const qp = (snapshot?.quickPrompts || []).find((p) => p.id === el.dataset.runPrompt);
      if (!qp) return;
      const autoSend = (e as MouseEvent).shiftKey;
      if (isSplitViewActive() && splitDualSend && snapshot?.activeAccountId && splitSecondaryAccountId) {
        const leftId = snapshot.activeAccountId;
        const rightId = splitSecondaryAccountId;
        void runAction(async () => {
          const [r1, r2] = await Promise.all([
            api.injectTextToAccount(leftId, qp.content, autoSend),
            api.injectTextToAccount(rightId, qp.content, autoSend),
          ]);
          if (!r1.ok && !r2.ok) throw new Error(r1.error || r2.error || "注入失败");
        }, autoSend ? `已向左右双号发送「${qp.label}」` : `已将「${qp.label}」同步填入左右双号`);
        return;
      }
      void runAction(async () => {
        const res = await api.injectTextToActiveMuse(qp.content, autoSend);
        if (!res.ok) throw new Error(res.error || "注入失败");
      }, autoSend ? `已发送「${qp.label}」` : `已填入「${qp.label}」到 Muse 输入框`);
    };
  });
  document.getElementById("btn-manage-prompts")?.addEventListener("click", () => {
    void openModal({ kind: "quick_prompts", editingId: null, label: "", content: "" });
  });
  document.getElementById("btn-refresh-cur-quota")?.addEventListener("click", () => {
    if (snapshot?.activeAccountId) void runAction(() => api.refreshAccountQuota(snapshot!.activeAccountId!));
  });
  document.getElementById("btn-open-spaces")?.addEventListener("click", () => {
    if (snapshot?.activeAccountId) void runAction(() => api.openMuseSpaces(snapshot!.activeAccountId!));
  });
  document.getElementById("btn-export-md")?.addEventListener("click", () => {
    void runAction(() => api.exportActiveConversation());
  });
  document.getElementById("quick-inject-skill")?.addEventListener("change", (e) => {
    const sel = e.target as HTMLSelectElement;
    const sk = snapshot?.skills.find((s) => s.id === sel.value);
    sel.value = "";
    if (!sk) return;
    if (isSplitViewActive() && splitDualSend && snapshot?.activeAccountId && splitSecondaryAccountId) {
      const leftId = snapshot.activeAccountId;
      const rightId = splitSecondaryAccountId;
      void runAction(async () => {
        const [r1, r2] = await Promise.all([
          api.injectTextToAccount(leftId, sk.content, false),
          api.injectTextToAccount(rightId, sk.content, false),
        ]);
        if (!r1.ok && !r2.ok) throw new Error(r1.error || r2.error || "注入失败");
      }, `已将技能「${sk.name}」同步填入左右双号`);
      return;
    }
    void runAction(async () => {
      const res = await api.injectTextToActiveMuse(sk.content, false);
      if (!res.ok) throw new Error(res.error || "注入失败");
    }, `已将技能「${sk.name}」填入 Muse 输入框`);
  });

  document.getElementById("btn-empty-group")?.addEventListener("click", () => void openCreateGroupModal());
  document.querySelectorAll<HTMLElement>("[data-empty-tpl]").forEach((el) => {
    el.onclick = () => {
      const tpl = GROUP_SCENARIO_TEMPLATES.find((t) => t.id === el.dataset.emptyTpl);
      void openCreateGroupModal(tpl);
    };
  });
  document.querySelectorAll<HTMLElement>("[data-apply-live-tpl]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      const tpl = GROUP_SCENARIO_TEMPLATES.find((t) => t.id === el.dataset.applyLiveTpl);
      if (!g || !tpl) return;
      void runAction(async () => {
        await api.updateGroupWorkflow(g.id, tpl.workflowMode, g.maxRelayHops || 2);
        await api.updateGroupKnowledge({
          groupId: g.id,
          sharedContext: tpl.sharedContext,
          sharedSkills: g.sharedSkills,
          memberRoles: applyGroupTemplateToMembers(tpl, g.members),
        });
      }, bi(`已套用模板「${tpl.nameZh}」（指挥官模式与角色分工已就绪）`, `Applied "${tpl.nameEn}" template`));
    };
  });

  document.getElementById("btn-manage-ext")?.addEventListener("click", () => {
    void openModal({
      kind: "external_agents",
      editingId: null,
      agentKind: "openai_api",
      name: "",
      baseUrl: "https://api.openai.com/v1",
      apiKey: "",
      model: "gpt-4o",
      command: "claude",
      args: "-p",
      workdir: "",
    });
  });

  document.querySelectorAll<HTMLElement>("[data-select-group]").forEach((el) => {
    el.onclick = () => {
      selectedGroupTargets = [];
      selectedAutoChannels = [];
      void runAction(() => api.selectGroupChat(el.dataset.selectGroup!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-edit-group]").forEach((el) => {
    el.onclick = () => {
      const g = snapshot?.groupChats.find((x) => x.id === el.dataset.editGroup);
      if (!g) return;
      void openModal({
        kind: "group",
        editingId: g.id,
        name: g.name,
        members: [...g.members],
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-delete-group]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("确定删除该群聊？")) return;
      const gid = el.dataset.deleteGroup!;
      groupDraftByGroup.delete(gid);
      groupDraftVersionByGroup.delete(gid);
      bumpGroupAttachmentEpoch(gid);
      groupAttachmentsByGroup.delete(gid);
      groupCompressingCountByGroup.delete(gid);
      groupQuoteByGroup.delete(gid);
      groupRoundsByGroup.delete(gid);
      selectedGroupTargets = [];
      selectedAutoChannels = [];
      void runAction(() => api.deleteGroupChat(gid));
    };
  });

  const searchInput = document.getElementById("group-search-input") as HTMLInputElement | null;
  searchInput?.addEventListener("input", () => {
    groupSearchQuery = searchInput.value;
    lastRenderedShellHtml = "";
    render();
    const el = document.getElementById("group-search-input") as HTMLInputElement | null;
    if (el) {
      el.focus();
      el.setSelectionRange(el.value.length, el.value.length);
    }
  });
  document.querySelectorAll<HTMLElement>("[data-search-hit-group]").forEach((el) => {
    el.onclick = () => {
      const gid = el.dataset.searchHitGroup!;
      const mid = el.dataset.searchHitMsg!;
      void runAction(async () => {
        await api.selectGroupChat(gid);
        requestAnimationFrame(() => {
          document
            .querySelector(`[data-msg-id="${mid}"]`)
            ?.scrollIntoView({ block: "center", behavior: "smooth" });
        });
      });
    };
  });
  document.getElementById("btn-group-export-md")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (g) void runAction(() => api.exportGroupChat({ groupId: g.id, format: "md" }));
  });
  document.getElementById("btn-group-export-json")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (g) void runAction(() => api.exportGroupChat({ groupId: g.id, format: "json" }));
  });
  document.getElementById("btn-group-archive")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g || !snapshot) return;
    void openModal({
      kind: "group_archive",
      groupId: g.id,
      keepDays: snapshot.settings.groupArchiveKeepDays ?? 90,
      keepCount: snapshot.settings.groupArchiveKeepMessagesPerGroup ?? 500,
      backupDone: false,
    });
  });
  const syncArchiveInputs = () => {
    if (modal?.kind !== "group_archive") return;
    const days = Number((document.getElementById("archive-keep-days") as HTMLInputElement | null)?.value);
    const count = Number((document.getElementById("archive-keep-count") as HTMLInputElement | null)?.value);
    if (Number.isFinite(days)) modal.keepDays = Math.max(0, days);
    if (Number.isFinite(count)) modal.keepCount = Math.max(0, count);
    lastRenderedShellHtml = "";
    render();
  };
  document.getElementById("archive-keep-days")?.addEventListener("change", syncArchiveInputs);
  document.getElementById("archive-keep-count")?.addEventListener("change", syncArchiveInputs);
  document.getElementById("btn-archive-backup")?.addEventListener("click", () => {
    if (modal?.kind !== "group_archive") return;
    const groupId = modal.groupId;
    void runAction(async () => {
      const res = await api.exportGroupChat({ groupId, format: "json" });
      if (!res.canceled && modal?.kind === "group_archive") {
        modal.backupDone = true;
        lastRenderedShellHtml = "";
        render();
      }
    });
  });
  document.getElementById("btn-archive-confirm")?.addEventListener("click", () => {
    if (modal?.kind !== "group_archive") return;
    const { groupId, keepDays, keepCount } = modal;
    if (!confirm(bi("确认修剪旧消息？此操作不可撤销，删除会同步到其他设备。", "Prune old messages? Irreversible; deletions sync to other devices."))) return;
    void runAction(async () => {
      await api.updateSettings({
        groupArchiveKeepDays: keepDays,
        groupArchiveKeepMessagesPerGroup: keepCount,
      });
      await api.archiveGroupMessages({ groupId, keepDays, keepCount, backupConfirmed: true });
      await openModal(null);
    });
  });

  document.getElementById("btn-group-brief")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g) return;
    void openModal({ kind: "group_brief", groupId: g.id, text: g.brief?.text || "" });
  });
  document.getElementById("btn-save-brief")?.addEventListener("click", () => {
    if (modal?.kind !== "group_brief") return;
    const text = (document.getElementById("brief-text") as HTMLTextAreaElement | null)?.value || "";
    const groupId = modal.groupId;
    void runAction(async () => {
      await api.updateGroupBrief({ groupId, text });
      await openModal(null);
    });
  });

  document.getElementById("btn-group-knowledge")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g) return;
    const roles: Record<string, string> = {};
    for (const r of g.memberRoles) roles[memberId(r.member)] = r.role;
    void openModal({
      kind: "group_knowledge",
      groupId: g.id,
      tab: "context",
      sharedContext: g.sharedContext,
      sharedSkills: g.sharedSkills.map((s) => ({ ...s })),
      memberRoles: roles,
    });
  });

  document.getElementById("btn-group-pin-round")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (g) void runAction(() => api.pinLatestRoundConclusion(g.id));
  });

  const handleStopGroup = () => {
    const g = getActiveGroup();
    if (g) void runAction(() => api.stopGroupGeneration(g.id));
  };
  document.getElementById("btn-group-stop")?.addEventListener("click", handleStopGroup);
  document.getElementById("btn-group-stop-inline")?.addEventListener("click", handleStopGroup);

  document.getElementById("btn-group-share-img")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g) return;
    void openModal({
      kind: "group_share",
      groupId: g.id,
      scope: "latest_round",
      theme: isDarkThemeActive() ? "dark" : "light",
      redactEmails: true,
      previewDataUrl: "",
      rendering: true,
      error: "",
      renderSeq: 0,
      stats: null,
    }).then(() => void refreshGroupSharePreview());
  });

  document.querySelectorAll<HTMLElement>("[data-set-rounds]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      if (!g) return;
      const n = Math.max(1, Math.min(5, Number(el.dataset.setRounds) || 1));
      groupRoundsByGroup.set(g.id, n);
      render();
    };
  });

  document.getElementById("btn-clear-quote")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g) return;
    groupQuoteByGroup.delete(g.id);
    lastRenderedShellHtml = "";
    render();
  });

  document.querySelectorAll<HTMLElement>("[data-rm-att]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      if (!g) return;
      const next = getGroupAttachments(g.id).filter((a) => a.id !== el.dataset.rmAtt);
      if (next.length === 0) groupAttachmentsByGroup.delete(g.id);
      else groupAttachmentsByGroup.set(g.id, next);
      lastRenderedShellHtml = "";
      render();
    };
  });

  const imgInput = document.getElementById("group-img-input") as HTMLInputElement | null;
  document.getElementById("btn-group-pick-img")?.addEventListener("click", () => {
    imgInput?.click();
  });
  document.getElementById("btn-group-pick-file")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g) return;
    void runAction(async () => {
      const res = await api.pickGroupAttachments();
      if (res.canceled || !res.attachments?.length) return;
      const merged = [...getGroupAttachments(g.id), ...res.attachments].slice(0, 4);
      groupAttachmentsByGroup.set(g.id, merged);
      lastRenderedShellHtml = "";
      render();
    });
  });
  imgInput?.addEventListener("change", () => {
    const g = getActiveGroup();
    if (g && imgInput.files && imgInput.files.length > 0) {
      void addImageFilesToGroup(g.id, imgInput.files);
      imgInput.value = "";
    }
  });

  const dropComposer = document.getElementById("group-composer-drop");
  if (dropComposer) {
    dropComposer.addEventListener("dragover", (e) => {
      e.preventDefault();
      dropComposer.classList.add("drag-over");
    });
    dropComposer.addEventListener("dragleave", () => {
      dropComposer.classList.remove("drag-over");
    });
    dropComposer.addEventListener("drop", (e) => {
      e.preventDefault();
      dropComposer.classList.remove("drag-over");
      const g = getActiveGroup();
      if (g && e.dataTransfer?.files && e.dataTransfer.files.length > 0) {
        const all = Array.from(e.dataTransfer.files);
        const imgs = all.filter((f) => f.type.startsWith("image/") && f.size <= 4 * 1024 * 1024);
        const rest = all.filter((f) => !imgs.includes(f));
        if (imgs.length > 0) void addImageFilesToGroup(g.id, imgs);
        if (rest.length > 0) void addFilesToGroupChunked(g.id, rest);
      }
    });
  }

  document.getElementById("btn-group-new-topic")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g) return;
    const keep = confirm("开启新话题：点击「确定」保留共享上下文，点击「取消」同时清空共享上下文。");
    bumpGroupAttachmentEpoch(g.id);
    groupAttachmentsByGroup.delete(g.id);
    groupQuoteByGroup.delete(g.id);
    void runAction(() => api.startGroupNewTopic(g.id, keep));
  });

  document.querySelectorAll<HTMLElement>("[data-wf-mode]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      if (!g) return;
      void runAction(() =>
        api.updateGroupWorkflow(g.id, el.dataset.wfMode as GroupWorkflowMode, g.maxRelayHops)
      );
    };
  });

  document.querySelectorAll<HTMLElement>("[data-wf-hops]").forEach((el) => {
    el.onclick = () => {
      const g = getActiveGroup();
      if (!g) return;
      void runAction(() =>
        api.updateGroupWorkflow(g.id, g.workflowMode, Number(el.dataset.wfHops))
      );
    };
  });

  document.getElementById("chip-target-all")?.addEventListener("click", () => {
    selectedGroupTargets = [];
    selectedAutoChannels = [];
    render();
  });

  document.querySelectorAll<HTMLElement>("[data-auto-channel]").forEach((el) => {
    el.onclick = () => {
      const ch = el.dataset.autoChannel as MemberKind;
      selectedAutoChannels = selectedAutoChannels.includes(ch)
        ? selectedAutoChannels.filter((x) => x !== ch)
        : [...selectedAutoChannels, ch];
      render();
    };
  });

  document.querySelectorAll<HTMLElement>("[data-toggle-target]").forEach((el) => {
    el.onclick = () => {
      const [kind, id] = el.dataset.toggleTarget!.split(":") as [MemberKind, string];
      const key: MemberKey = { kind, id };
      const exists = selectedGroupTargets.some((t) => memberId(t) === memberId(key));
      selectedGroupTargets = exists
        ? selectedGroupTargets.filter((t) => memberId(t) !== memberId(key))
        : [...selectedGroupTargets, key];
      render();
    };
  });

  const groupInput = document.getElementById("group-input") as HTMLTextAreaElement | null;
  if (groupInput) {
    groupInput.addEventListener("input", () => {
      const g = getActiveGroup();
      if (g) setGroupDraft(g.id, groupInput.value);
    });
    groupInput.addEventListener("paste", (e) => {
      const g = getActiveGroup();
      const items = e.clipboardData?.items;
      if (!g || !items) return;
      const files: File[] = [];
      for (const item of Array.from(items)) {
        if (item.kind === "file" && item.type.startsWith("image/")) {
          const f = item.getAsFile();
          if (f) files.push(f);
        }
      }
      if (files.length > 0) {
        e.preventDefault();
        void addImageFilesToGroup(g.id, files);
      }
    });
    groupInput.addEventListener("keydown", (e) => {
      // Enter sends, Shift+Enter inserts newline; ⌘/Ctrl+Enter also sends.
      // Guard IME composition so confirming a Chinese candidate never sends.
      if (e.key === "Enter" && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
        e.preventDefault();
        document.getElementById("btn-group-send")?.click();
      }
    });
  }

  document.getElementById("btn-group-send")?.addEventListener("click", () => {
    const g = getActiveGroup();
    if (!g || groupSendInFlightByGroup.has(g.id)) return;
    const gid = g.id;
    if (isGroupCompressingImages(gid)) {
      showToast(bi("图片正在压缩，请稍候片刻再发送", "Images are still compressing — please wait a moment"), true);
      return;
    }
    const rawText = getGroupDraft(gid).trim();
    const pendingAtts = [...getGroupAttachments(gid)];
    const pendingQuote = groupQuoteByGroup.get(gid) || null;
    const rounds = getGroupRounds(gid);
    if (!rawText && pendingAtts.length === 0) return;
    // Per-chat isolation notice is added by the native prompt
    // builder; the legacy global toggle still wraps other groups.
    const text =
      rawText && groupIsolateMemory && g.memoryIsolated !== true
        ? wrapGroupMemoryIsolationPrompt(rawText, resolveLang(languagePref))
        : rawText;
    // Clear draft, attachments & quote immediately and bump epoch so in-flight compressions can never resurrect sent images
    const clearedVersion = setGroupDraft(gid, "");
    const sentEpoch = bumpGroupAttachmentEpoch(gid);
    groupAttachmentsByGroup.delete(gid);
    groupQuoteByGroup.delete(gid);
    groupSendInFlightByGroup.add(gid);
    // Render through normal pipeline (not raw DOM mutation) so lastRenderedShellHtml always stays in sync
    render();
    void (async () => {
      try {
        await api.sendGroupMessage({
          groupId: gid,
          content: text,
          targetMembers: selectedGroupTargets.length > 0 ? selectedGroupTargets : undefined,
          autoChannels: selectedAutoChannels.length > 0 ? selectedAutoChannels : undefined,
          attachments: pendingAtts.length > 0 ? pendingAtts : undefined,
          quote: pendingQuote || undefined,
          discussionRounds: rounds > 1 ? rounds : undefined,
        });
      } catch (err) {
        // Restore failed draft only if the user hasn't started typing a newer draft in this group
        if (getGroupDraftVersion(gid) === clearedVersion && !getGroupDraft(gid).trim()) {
          setGroupDraft(gid, rawText);
        }
        if (
          pendingAtts.length > 0 &&
          getGroupAttachmentEpoch(gid) === sentEpoch &&
          getGroupAttachments(gid).length === 0
        ) {
          groupAttachmentsByGroup.set(gid, pendingAtts);
        }
        if (pendingQuote && !groupQuoteByGroup.has(gid)) {
          groupQuoteByGroup.set(gid, pendingQuote);
        }
        showToast(err instanceof Error ? err.message : String(err), true);
      } finally {
        groupSendInFlightByGroup.delete(gid);
        lastRenderedShellHtml = "";
        render();
      }
    })();
  });

  bindGroupFeedEvents();

  document.querySelectorAll<HTMLElement>("[data-sp-tab]").forEach((el) => {
    el.onclick = () => {
      skillsTab = el.dataset.spTab as "skills" | "plugins" | "sync_hub";
      render();
    };
  });

  document.getElementById("cap-source-select")?.addEventListener("change", (e) => {
    capSourceAccountId = (e.target as HTMLSelectElement).value;
    render();
  });
  document.getElementById("cap-target-select")?.addEventListener("change", (e) => {
    capTargetAccountId = (e.target as HTMLSelectElement).value;
    render();
  });
  document.getElementById("btn-cap-toggle-paste")?.addEventListener("click", () => {
    capPasteOpen = !capPasteOpen;
    render();
  });
  document.getElementById("cap-paste-textarea")?.addEventListener("input", (e) => {
    capPasteText = (e.target as HTMLTextAreaElement).value;
  });
  document.getElementById("btn-cap-send-audit")?.addEventListener("click", () => {
    const srcId =
      (document.getElementById("cap-source-select") as HTMLSelectElement | null)?.value ||
      snapshot?.activeAccountId ||
      snapshot?.accounts[0]?.id;
    if (!srcId) return;
    capSourceAccountId = srcId;
    const prompt = buildAuditCapabilitiesPrompt(resolveLang(languagePref));
    void runAction(async () => {
      await api.selectAccount(srcId);
      const res = await api.injectTextToActiveMuse(prompt, true);
      if (!res.ok) throw new Error(res.error || bi("发送盘点指令失败，请先打开该账号", "Failed to send audit prompt"));
    }, bi("已发送能力盘点指令，等 Muse 回复后回到「跨号能力同步」点击「读取回复并入库」", "Audit prompt sent. Click 'Import Latest Reply' once Muse finishes."));
  });
  document.getElementById("btn-cap-read-reply")?.addEventListener("click", () => {
    const srcId =
      (document.getElementById("cap-source-select") as HTMLSelectElement | null)?.value ||
      snapshot?.activeAccountId ||
      snapshot?.accounts[0]?.id;
    if (!srcId) return;
    const srcAcc = snapshot?.accounts.find((a) => a.id === srcId);
    void runAction(async () => {
      if (snapshot?.activeAccountId !== srcId) {
        await api.selectAccount(srcId);
      }
      const res = await api.readActiveMuseLatestReply();
      if (!res.ok || !res.text) {
        throw new Error(bi("未读取到回复内容，可展开「手动粘贴 JSON」导入", "Could not read latest reply. You can paste JSON manually."));
      }
      const items = parseCapabilitiesReply(res.text, srcId, srcAcc?.alias || "Muse");
      if (items.length === 0) {
        throw new Error(bi("回复中未解析到有效 JSON 能力列表，请确认 Muse 已回复完毕", "No valid Skill/MCP JSON array found in latest reply."));
      }
      const n = mergeSharedCapabilities(items);
      showToast(bi(`已从「${srcAcc?.alias || "Muse"}」收录 ${n} 项能力`, `Imported ${n} capabilities from ${srcAcc?.alias || "Muse"}`));
      render();
    });
  });
  document.getElementById("btn-cap-import-pasted")?.addEventListener("click", () => {
    const srcId =
      (document.getElementById("cap-source-select") as HTMLSelectElement | null)?.value ||
      snapshot?.activeAccountId ||
      snapshot?.accounts[0]?.id ||
      "manual";
    const srcAcc = snapshot?.accounts.find((a) => a.id === srcId);
    const items = parseCapabilitiesReply(capPasteText, srcId, srcAcc?.alias || "Muse");
    if (items.length === 0) {
      showToast(bi("未解析到有效 JSON 数组，请检查格式", "No valid JSON array found"), true);
      return;
    }
    const n = mergeSharedCapabilities(items);
    capPasteText = "";
    capPasteOpen = false;
    showToast(bi(`已收录 ${n} 项共享能力`, `Imported ${n} shared capabilities`));
    render();
  });
  document.getElementById("btn-cap-batch-sync")?.addEventListener("click", () => {
    const targetId =
      (document.getElementById("cap-target-select") as HTMLSelectElement | null)?.value ||
      capTargetAccountId;
    if (!targetId) return;
    const unsynced = sharedCapabilities.filter((c) => !c.syncedAccountIds.includes(targetId));
    if (unsynced.length === 0) return;
    const prompt = buildBatchImportCapabilitiesPrompt(unsynced, resolveLang(languagePref));
    void runAction(async () => {
      await api.selectAccount(targetId);
      const res = await api.injectTextToActiveMuse(prompt, false);
      if (!res.ok) throw new Error(res.error || bi("填入同步指令失败", "Failed to fill sync prompt"));
      for (const item of unsynced) {
        if (!item.syncedAccountIds.includes(targetId)) item.syncedAccountIds.push(targetId);
      }
      saveSharedCapabilities();
    }, bi(`已将 ${unsynced.length} 项能力同步指令填入目标账号输入框，确认后发送即可`, `Filled ${unsynced.length} capabilities into target account composer`));
  });
  document.querySelectorAll<HTMLElement>("[data-sync-one-cap]").forEach((el) => {
    el.onclick = () => {
      const cap = sharedCapabilities.find((c) => c.id === el.dataset.syncOneCap);
      const targetId =
        (document.getElementById("cap-target-select") as HTMLSelectElement | null)?.value ||
        capTargetAccountId ||
        snapshot?.accounts.find((a) => a.id !== cap?.sourceAccountId)?.id;
      if (!cap || !targetId) return;
      const prompt = buildBatchImportCapabilitiesPrompt([cap], resolveLang(languagePref));
      void runAction(async () => {
        await api.selectAccount(targetId);
        const res = await api.injectTextToActiveMuse(prompt, false);
        if (!res.ok) throw new Error(res.error || bi("填入同步指令失败", "Failed to fill sync prompt"));
        if (!cap.syncedAccountIds.includes(targetId)) cap.syncedAccountIds.push(targetId);
        saveSharedCapabilities();
      }, bi(`已将「${cap.name}」同步指令填入目标账号输入框`, `Filled '${cap.name}' sync prompt into target account`));
    };
  });
  document.querySelectorAll<HTMLElement>("[data-delete-cap]").forEach((el) => {
    el.onclick = () => {
      sharedCapabilities = sharedCapabilities.filter((c) => c.id !== el.dataset.deleteCap);
      saveSharedCapabilities();
      render();
    };
  });

  document.getElementById("skill-search-input")?.addEventListener("input", (e) => {
    skillSearch = (e.target as HTMLInputElement).value;
    render();
    const inp = document.getElementById("skill-search-input") as HTMLInputElement | null;
    if (inp) {
      inp.focus();
      inp.setSelectionRange(skillSearch.length, skillSearch.length);
    }
  });

  document.getElementById("btn-new-skill")?.addEventListener("click", () => void openNewSkillModal());
  document.getElementById("btn-import-skill-md")?.addEventListener("click", () => {
    void runAction(() => api.importSkillMarkdownFiles());
  });
  document.getElementById("btn-scan-skill-dir")?.addEventListener("click", () => {
    void runAction(() => api.scanLocalSkillsFolder());
  });

  const openInstallPlugin = () => openModal({ kind: "plugin_install", rawJson: "" });
  document.getElementById("btn-install-plugin")?.addEventListener("click", openInstallPlugin);
  document.getElementById("btn-top-install-plugin")?.addEventListener("click", openInstallPlugin);
  document.getElementById("btn-import-plugin-file")?.addEventListener("click", () => {
    void runAction(() => api.importPluginJsonFile());
  });

  document.querySelectorAll<HTMLElement>("[data-add-preset-skill]").forEach((el) => {
    el.onclick = () => {
      const preset = BUILTIN_SKILL_PRESETS[Number(el.dataset.addPresetSkill)];
      if (!preset) return;
      void runAction(() => api.upsertSkill(preset), `已添加预设技能「${preset.name}」`);
    };
  });

  document.querySelectorAll<HTMLInputElement>("[data-toggle-skill]").forEach((el) => {
    el.onchange = () => {
      void runAction(() => api.toggleSkill(el.dataset.toggleSkill!, el.checked));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-inject-skill]").forEach((el) => {
    el.onclick = () => {
      const sk = snapshot?.skills.find((s) => s.id === el.dataset.injectSkill);
      if (!sk) return;
      void runAction(async () => {
        await api.setSection("accounts");
        const res = await api.injectTextToActiveMuse(sk.content, false);
        if (!res.ok) throw new Error(res.error || "请先选中并打开一个 Muse 账号");
      }, `已将「${sk.name}」填入 Muse 输入框`);
    };
  });

  document.querySelectorAll<HTMLElement>("[data-attach-skill-group]").forEach((el) => {
    el.onclick = () => {
      const sel = document.getElementById("attach-target-group") as HTMLSelectElement | null;
      const gid = sel?.value || snapshot?.groupChats[0]?.id;
      if (!gid) return;
      void runAction(() => api.attachSkillToGroup(el.dataset.attachSkillGroup!, gid));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-export-skill]").forEach((el) => {
    el.onclick = () => {
      void runAction(() => api.exportSkillMarkdown(el.dataset.exportSkill!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-edit-skill]").forEach((el) => {
    el.onclick = () => {
      const sk = snapshot?.skills.find((s) => s.id === el.dataset.editSkill);
      if (!sk) return;
      void openModal({
        kind: "skill_editor",
        editingId: sk.id,
        name: sk.name,
        slug: sk.slug,
        description: sk.description,
        category: sk.category,
        scope: sk.scope,
        content: sk.content,
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-delete-skill]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("确定删除该 Skill？")) return;
      void runAction(() => api.deleteSkill(el.dataset.deleteSkill!));
    };
  });

  document.querySelectorAll<HTMLInputElement>("[data-toggle-plugin]").forEach((el) => {
    el.onchange = () => {
      void runAction(() => api.togglePlugin(el.dataset.togglePlugin!, el.checked));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-config-plugin]").forEach((el) => {
    el.onclick = () => {
      const pl = snapshot?.plugins.find((p) => p.id === el.dataset.configPlugin);
      if (!pl) return;
      void openModal({
        kind: "plugin_config",
        pluginId: pl.id,
        customCss: pl.customCss || "",
        extraDanger: String(pl.config?.extraDangerKeywords ?? ""),
        cooldownMs: Number(pl.config?.cooldownMs ?? 4000),
        preferAlwaysAllow: pl.config?.preferSingleAllow === false,
        allowAllPermissions: pl.config?.allowAllPermissions === true,
        intervalMins: Number(pl.config?.intervalMins ?? snapshot?.settings.silentSyncIntervalMins ?? 0),
      });
    };
  });

  document.querySelectorAll<HTMLElement>("[data-export-plugin]").forEach((el) => {
    el.onclick = () => {
      void runAction(() => api.exportPluginJson(el.dataset.exportPlugin!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-delete-plugin]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("确定卸载该自定义插件及其附带技能？")) return;
      void runAction(() => api.deletePlugin(el.dataset.deletePlugin!));
    };
  });

  document.querySelectorAll<HTMLElement>("[data-run-wh-plugin]").forEach((el) => {
    el.onclick = () => {
      const pid = el.dataset.runWhPlugin || "";
      const wid = el.dataset.runWhId || "";
      const row = el.closest(".field-row");
      const inp = row?.querySelector<HTMLInputElement>("input[data-wh-plugin-id]") ?? null;
      void runAction(() => api.runPluginWebhook(pid, wid, inp?.value || ""));
    };
  });

  const syncPassInp = document.getElementById("sync-passphrase") as HTMLInputElement | null;
  if (syncPassInp) {
    syncPassInp.addEventListener("input", () => {
      syncPassphrase = syncPassInp.value;
    });
  }
  const readWebDavForm = () => ({
    url: (document.getElementById("wd-url") as HTMLInputElement)?.value || "",
    username: (document.getElementById("wd-user") as HTMLInputElement)?.value || "",
    password: (document.getElementById("wd-pass") as HTMLInputElement)?.value || "",
    filename: (document.getElementById("wd-file") as HTMLInputElement)?.value || "muse-switcher-sync.musebackup",
  });

  document.getElementById("btn-export-backup")?.addEventListener("click", () => {
    void runAction(() => api.exportEncryptedBackup(syncPassphrase));
  });
  document.getElementById("btn-import-backup")?.addEventListener("click", () => {
    void runAction(() => api.importEncryptedBackup(syncPassphrase));
  });
  document.getElementById("btn-wd-test")?.addEventListener("click", () => {
    void runAction(async () => {
      const res = await api.testWebDav(readWebDavForm());
      showToast(res.message, !res.ok);
    });
  });
  document.getElementById("btn-wd-push")?.addEventListener("click", () => {
    void runAction(() => api.pushWebDav(readWebDavForm(), syncPassphrase));
  });
  document.getElementById("btn-wd-pull")?.addEventListener("click", () => {
    void runAction(() => api.pullWebDav(readWebDavForm(), syncPassphrase));
  });
  document.getElementById("btn-sync-now")?.addEventListener("click", () => {
    void runAction(() => api.syncNow(readWebDavForm(), syncPassphrase, false));
  });
  document.getElementById("btn-sync-reset")?.addEventListener("click", () => {
    if (!confirm("确定重置远端增量同步？将用当前口令覆盖远端 manifest 与分片（本地数据不变）。")) return;
    void runAction(() => api.syncNow(readWebDavForm(), syncPassphrase, true));
  });
  document.getElementById("btn-sync-export")?.addEventListener("click", () => {
    void runAction(() => api.exportSyncPackage(syncPassphrase));
  });
  document.getElementById("btn-sync-import")?.addEventListener("click", () => {
    void runAction(() => api.importSyncPackage(syncPassphrase));
  });
  document.getElementById("sync-artifacts")?.addEventListener("change", (e) => {
    void runAction(() =>
      api.updateSettings({ artifactSyncEnabled: (e.target as HTMLInputElement).checked })
    );
  });
  document.getElementById("sync-artifact-max-file")?.addEventListener("change", (e) => {
    const mb = Math.max(1, Math.min(64, Number((e.target as HTMLInputElement).value) || 25));
    void runAction(() => api.updateSettings({ artifactSyncMaxFileBytes: mb * 1024 * 1024 }));
  });
  document.getElementById("sync-artifact-max-total")?.addEventListener("change", (e) => {
    const mb = Math.max(1, Math.min(2048, Number((e.target as HTMLInputElement).value) || 200));
    void runAction(() => api.updateSettings({ artifactSyncMaxTotalBytes: mb * 1024 * 1024 }));
  });
  document.getElementById("sync-auto")?.addEventListener("change", (e) => {
    const on = (e.target as HTMLInputElement).checked;
    void runAction(async () => {
      await api.updateSettings({ autoSyncEnabled: on });
      showToast(
        on
          ? "自动同步已开启：请先手动同步一次，本次运行内将每 5 分钟自动同步"
          : "自动同步已关闭"
      );
    });
  });
  document.querySelectorAll<HTMLElement>("[data-conflict-dismiss]").forEach((el) => {
    el.onclick = () => {
      const idx = Number(el.dataset.conflictDismiss);
      if (!Number.isInteger(idx)) return;
      void runAction(() => api.dismissSyncConflict(idx));
    };
  });
  document.getElementById("btn-conflicts-clear")?.addEventListener("click", () => {
    if (!confirm("确定清空全部冲突副本？落败版本将不再保留（当前生效数据不受影响）。")) return;
    void runAction(() => api.dismissSyncConflict(-1));
  });
  document.getElementById("btn-import-legacy-chrome")?.addEventListener("click", () => {
    void runAction(() => api.importLegacyChromeExport());
  });

  // Memory backup page handlers
  const mbPassInp = document.getElementById("mb-passphrase") as HTMLInputElement | null;
  if (mbPassInp) {
    mbPassInp.addEventListener("input", () => {
      memoryPassphraseInput = mbPassInp.value;
    });
  }
  document.getElementById("btn-mb-set-pass")?.addEventListener("click", () => {
    const pass = memoryPassphraseInput;
    void runAction(async () => {
      await api.setMemoryBackupPassphrase(pass);
      memoryPassphraseInput = "";
      syncPassphrase = pass;
    });
  });
  document.getElementById("btn-mb-clear-pass")?.addEventListener("click", () => {
    memoryPassphraseInput = "";
    void runAction(() => api.setMemoryBackupPassphrase(""));
  });
  document.getElementById("btn-mb-save-schedule")?.addEventListener("click", () => {
    const interval = (document.getElementById("mb-interval") as HTMLSelectElement)?.value as
      | "off"
      | "6h"
      | "daily"
      | "weekly";
    const keepRaw = Number(
      (document.getElementById("mb-keep") as HTMLInputElement)?.value || 10
    );
    void runAction(() =>
      api.updateSettings({
        memoryBackupInterval: interval,
        memoryBackupKeep: Math.max(1, Math.min(50, Math.floor(keepRaw) || 10)),
      })
    );
  });
  document.querySelectorAll<HTMLElement>("[data-mb-backup-now]").forEach((el) => {
    el.onclick = () => {
      const accountId = el.dataset.mbBackupNow!;
      void runAction(() => api.memoryBackupNow(accountId, memoryPassphraseInput));
    };
  });
  document.querySelectorAll<HTMLInputElement>("[data-mb-enabled]").forEach((el) => {
    el.addEventListener("change", () => {
      void runAction(() => api.setMemoryBackupEnabled(el.dataset.mbEnabled!, el.checked));
    });
  });
  document.querySelectorAll<HTMLElement>("[data-mb-preview]").forEach((el) => {
    el.onclick = () => {
      const backupId = el.dataset.mbPreview!;
      void runAction(async () => {
        const res = await api.previewMemoryBackup(backupId, memoryPassphraseInput);
        memoryPreviewByBackup.set(backupId, res.sections);
        render();
      });
    };
  });
  document.querySelectorAll<HTMLElement>("[data-mb-export]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("导出会把该备份的明文快照写到你选择的文件，含账号记忆原文。确定导出？")) return;
      void runAction(() => api.exportMemoryBackup(el.dataset.mbExport!, memoryPassphraseInput));
    };
  });
  document.querySelectorAll<HTMLElement>("[data-mb-delete]").forEach((el) => {
    el.onclick = () => {
      if (!confirm("确定删除这份记忆备份版本？下次增量同步时也会同步删除到其他设备。")) return;
      const backupId = el.dataset.mbDelete!;
      memoryPreviewByBackup.delete(backupId);
      void runAction(() => api.deleteMemoryBackup(backupId));
    };
  });
  document.querySelectorAll<HTMLElement>("[data-mb-restore-pick]").forEach((el) => {
    el.onclick = () => {
      memoryRestoreBackupId = el.dataset.mbRestorePick!;
      render();
      document.getElementById("btn-mb-restore")?.scrollIntoView({ behavior: "smooth" });
    };
  });
  document.getElementById("mb-restore-backup")?.addEventListener("change", (e) => {
    memoryRestoreBackupId = (e.target as HTMLSelectElement).value;
  });
  document.getElementById("mb-restore-target")?.addEventListener("change", (e) => {
    memoryRestoreTargetId = (e.target as HTMLSelectElement).value;
  });
  document.getElementById("mb-restore-mode")?.addEventListener("change", (e) => {
    memoryRestoreMode = (e.target as HTMLSelectElement).value as "merge" | "overwrite";
  });
  document.getElementById("btn-mb-restore")?.addEventListener("click", () => {
    const backup = (snapshot?.memoryBackups || []).find(
      (b) => b.id === memoryRestoreBackupId
    );
    const target = snapshot?.accounts.find((a) => a.id === memoryRestoreTargetId);
    if (!backup || !target) return;
    const modeText = memoryRestoreMode === "overwrite" ? "覆盖" : "合并";
    if (
      !confirm(
        `确定把「${backup.accountAlias}」${new Date(backup.createdAtMs).toLocaleString()} 的记忆备份以${modeText}模式恢复到「${target.alias}」？\n目标账号的记忆文件将被${memoryRestoreMode === "overwrite" ? "整体覆盖" : "合并改写"}，并消耗该账号额度。`
      )
    ) {
      return;
    }
    void runAction(() =>
      api.restoreMemoryBackup({
        backupId: backup.id,
        targetAccountId: target.id,
        mode: memoryRestoreMode,
        passphrase: memoryPassphraseInput,
      })
    );
  });
  document.querySelectorAll<HTMLElement>("[data-mb-approval-job]").forEach((el) => {
    el.onclick = () => {
      void runAction(() =>
        api.decideMemoryBackupApproval({
          jobId: el.dataset.mbApprovalJob!,
          decision: el.dataset.mbApprovalDecision!,
        })
      );
    };
  });

  // Sync sub-tab switcher & Relay Vault handlers
  document.querySelectorAll<HTMLElement>("[data-sync-subtab]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const next = btn.dataset.syncSubtab as "backup" | "relay_vault";
      if (next && next !== syncSubTab) {
        if (next === "backup") {
          relayVaultDraftDirty = false;
          relayVaultDraft = null;
        }
        syncSubTab = next;
        render();
      }
    });
  });

  const syncVaultDraftFromDom = (forPersist = false): RelayVaultConfig => {
    const cur = getEffectiveRelayVaultConfig();
    const enabledEl = document.getElementById("rv-enabled") as HTMLInputElement | null;
    if (enabledEl) cur.enabled = enabledEl.checked;
    const localEl = document.getElementById("rv-local-path") as HTMLInputElement | null;
    if (localEl) cur.localFolderPath = forPersist ? localEl.value.trim() : localEl.value;
    const wdEl = document.getElementById("rv-webdav-subdir") as HTMLInputElement | null;
    if (wdEl) cur.webdavSubdir = forPersist ? (wdEl.value.trim() || "Muse-Relay-Vault") : wdEl.value;
    const gdNameEl = document.getElementById("rv-gd-name") as HTMLInputElement | null;
    if (gdNameEl) cur.googleDriveFolderName = forPersist ? (gdNameEl.value.trim() || "Muse-Relay-Vault") : gdNameEl.value;
    const gdIdEl = document.getElementById("rv-gd-id") as HTMLInputElement | null;
    if (gdIdEl) cur.googleDriveFolderId = forPersist ? gdIdEl.value.trim() : gdIdEl.value;
    const gdTokEl = document.getElementById("rv-gd-token") as HTMLInputElement | null;
    if (gdTokEl) cur.googleDriveAccessToken = forPersist ? gdTokEl.value.trim() : gdTokEl.value;
    const dailyEnEl = document.getElementById("rv-daily-enabled") as HTMLInputElement | null;
    if (dailyEnEl) cur.dailyBackupEnabled = dailyEnEl.checked;
    const dailyHourEl = document.getElementById("rv-daily-hour") as HTMLSelectElement | null;
    if (dailyHourEl) {
      const n = Number(dailyHourEl.value);
      cur.dailyBackupHour = Number.isFinite(n) ? Math.max(0, Math.min(23, Math.trunc(n))) : 23;
    }
    const autoRelEl = document.getElementById("rv-auto-relay") as HTMLInputElement | null;
    if (autoRelEl) cur.autoRelayEnabled = autoRelEl.checked;
    const thrEl = document.getElementById("rv-threshold") as HTMLSelectElement | null;
    if (thrEl) {
      const n = Number(thrEl.value);
      cur.relayThresholdRemainingPct = Number.isFinite(n) ? Math.max(0, Math.min(50, Math.trunc(n))) : 5;
    }
    const scanEl = document.getElementById("rv-scan-interval") as HTMLSelectElement | null;
    if (scanEl) {
      const n = Number(scanEl.value);
      cur.emergencyScanIntervalMins = Number.isFinite(n) ? Math.max(5, Math.min(240, Math.trunc(n))) : 60;
    }
    const soulEl = document.getElementById("rv-soul-text") as HTMLTextAreaElement | null;
    if (soulEl && relayVaultSoulAccountId) {
      const idx = cur.accountProfiles.findIndex((p) => p.accountId === relayVaultSoulAccountId);
      if (idx >= 0) cur.accountProfiles[idx].soulMd = soulEl.value;
      else cur.accountProfiles.push({ accountId: relayVaultSoulAccountId, soulMd: soulEl.value, lastBackupAtMs: null });
    }
    if (forPersist && snapshot?.settings.relayVault) {
      const srv = snapshot.settings.relayVault;
      cur.lastDailyBackupDate = srv.lastDailyBackupDate || "";
      const srvTs = new Map((srv.accountProfiles || []).map((p) => [p.accountId, p.lastBackupAtMs]));
      for (const p of cur.accountProfiles) {
        const sTs = srvTs.get(p.accountId);
        if (typeof sTs === "number") {
          p.lastBackupAtMs = Math.max(sTs, p.lastBackupAtMs || 0);
        }
      }
    }
    relayVaultDraft = cur;
    relayVaultDraftDirty = true;
    return cur;
  };

  const persistVaultDraft = async (cfgToSave?: RelayVaultConfig, msg?: string) => {
    const cfg = cfgToSave ?? syncVaultDraftFromDom(true);
    const res = await runAction(async () => {
      snapshot = await api.saveRelayVaultConfig(cfg);
      relayVaultDraftDirty = false;
      relayVaultDraft = null;
      if (msg) showToast(msg);
      render();
      return true;
    });
    // Only discard on failure if this was a discrete structural mutation (e.g. chain/rule click),
    // preserving unsaved text edits (soul.md / paths / tokens) so the user can fix and retry.
    if (!res && cfgToSave) {
      relayVaultDraftDirty = false;
      relayVaultDraft = null;
      render();
    }
  };

  document.querySelectorAll<HTMLElement>("[data-rv-mode]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const cur = syncVaultDraftFromDom(false);
      const mode = btn.dataset.rvMode as RelayVaultStorageMode;
      if (mode) {
        cur.storageMode = mode;
        relayVaultDraft = cur;
        relayVaultDraftDirty = true;
        render();
      }
    });
  });

  ["rv-enabled", "rv-daily-enabled", "rv-daily-hour", "rv-auto-relay", "rv-threshold", "rv-scan-interval"].forEach((id) => {
    document.getElementById(id)?.addEventListener("change", () => {
      void persistVaultDraft();
    });
  });

  ["rv-local-path", "rv-webdav-subdir", "rv-gd-name", "rv-gd-id", "rv-gd-token", "rv-soul-text"].forEach((id) => {
    document.getElementById(id)?.addEventListener("input", () => {
      syncVaultDraftFromDom(false);
    });
  });

  document.getElementById("rv-soul-account")?.addEventListener("change", (e) => {
    syncVaultDraftFromDom(false);
    relayVaultSoulAccountId = (e.target as HTMLSelectElement).value;
    render();
  });

  document.getElementById("btn-rv-pick-folder")?.addEventListener("click", () => {
    void runAction(async () => {
      const res = await api.pickRelayVaultFolder();
      if (res.path) {
        const cur = syncVaultDraftFromDom(true);
        cur.localFolderPath = res.path;
        await persistVaultDraft(cur, bi(`已设置共享目录：${res.path}`, `Vault folder set: ${res.path}`));
      }
    });
  });

  document.getElementById("btn-rv-save")?.addEventListener("click", () => {
    void persistVaultDraft(undefined, bi("已保存共享记忆库配置", "Shared Vault settings saved"));
  });

  document.getElementById("btn-rv-backup-all")?.addEventListener("click", () => {
    void runAction(async () => {
      const cfg = syncVaultDraftFromDom(true);
      snapshot = await api.saveRelayVaultConfig(cfg);
      relayVaultDraftDirty = false;
      relayVaultDraft = null;
      const res = await api.backupRelayVaultNow(null);
      snapshot = res.snapshot;
      showToast(res.message);
      render();
    });
  });

  document.getElementById("btn-rv-backup-one")?.addEventListener("click", () => {
    void runAction(async () => {
      const cfg = syncVaultDraftFromDom(true);
      snapshot = await api.saveRelayVaultConfig(cfg);
      relayVaultDraftDirty = false;
      relayVaultDraft = null;
      const res = await api.backupRelayVaultNow(relayVaultSoulAccountId);
      snapshot = res.snapshot;
      showToast(res.message);
      render();
    });
  });

  document.getElementById("rv-peer-reader")?.addEventListener("change", (e) => {
    relayVaultPeerReaderId = (e.target as HTMLSelectElement).value;
  });
  document.getElementById("rv-peer-source")?.addEventListener("change", (e) => {
    relayVaultPeerSourceId = (e.target as HTMLSelectElement).value;
  });
  document.getElementById("btn-rv-add-peer")?.addEventListener("click", () => {
    const readerId = (document.getElementById("rv-peer-reader") as HTMLSelectElement | null)?.value || relayVaultPeerReaderId;
    const sourceId = (document.getElementById("rv-peer-source") as HTMLSelectElement | null)?.value || relayVaultPeerSourceId;
    if (!readerId || !sourceId || readerId === sourceId) {
      showToast(bi("接收账号与来源账号不能相同", "Reader and source accounts must differ"), true);
      return;
    }
    const includeSoul = (document.getElementById("rv-chk-soul") as HTMLInputElement | null)?.checked ?? true;
    const includeSkills = (document.getElementById("rv-chk-skills") as HTMLInputElement | null)?.checked ?? true;
    const includeAgents = (document.getElementById("rv-chk-agents") as HTMLInputElement | null)?.checked ?? true;
    const includeTasks = (document.getElementById("rv-chk-tasks") as HTMLInputElement | null)?.checked ?? true;
    if (!includeSoul && !includeSkills && !includeAgents && !includeTasks) {
      showToast(bi("请至少勾选一项要共享的内容（soul / skills / agents / tasks）", "Select at least one item to share"), true);
      return;
    }
    const cur = syncVaultDraftFromDom(true);
    const existingIdx = cur.peerRules.findIndex(
      (r) => r.readerAccountId === readerId && r.sourceAccountId === sourceId
    );
    const nextRules = cur.peerRules.map((r) => ({ ...r }));
    if (existingIdx >= 0) {
      nextRules[existingIdx] = {
        ...nextRules[existingIdx],
        includeSoul,
        includeSkills,
        includeAgents,
        includeTasks,
      };
    } else {
      const newRule: RelayVaultPeerRule = {
        id: `peer-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
        readerAccountId: readerId,
        sourceAccountId: sourceId,
        includeSoul,
        includeSkills,
        includeAgents,
        includeTasks,
      };
      nextRules.push(newRule);
    }
    void persistVaultDraft(
      { ...cur, peerRules: nextRules },
      existingIdx >= 0
        ? bi("已更新该组账号互读规则", "Updated peer sharing rule")
        : bi("已添加账号互读共享规则", "Added peer sharing rule")
    );
  });

  document.querySelectorAll<HTMLElement>("[data-rv-peer-del]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const id = btn.dataset.rvPeerDel;
      if (!id) return;
      const cur = syncVaultDraftFromDom(true);
      const nextRules = cur.peerRules.filter((r) => r.id !== id);
      void persistVaultDraft({ ...cur, peerRules: nextRules }, bi("已删除互读规则", "Removed peer rule"));
    });
  });

  document.querySelectorAll<HTMLElement>("[data-rv-peer-inject]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const id = btn.dataset.rvPeerInject;
      const autoSub = btn.dataset.auto === "1";
      if (!id) return;
      void runAction(async () => {
        if (relayVaultDraftDirty) {
          snapshot = await api.saveRelayVaultConfig(syncVaultDraftFromDom(true));
          relayVaultDraftDirty = false;
          relayVaultDraft = null;
        }
        const res = await api.readPeerVaultAndInject(id, autoSub);
        snapshot = res.snapshot;
        showToast(res.message, !res.injected);
        render();
      });
    });
  });

  document.getElementById("btn-rv-chain-add")?.addEventListener("click", () => {
    const sel = document.getElementById("rv-chain-add-select") as HTMLSelectElement | null;
    const accId = sel?.value;
    if (!accId) return;
    const cur = syncVaultDraftFromDom(true);
    if (!cur.relayChainAccountIds.includes(accId)) {
      const nextChain = [...cur.relayChainAccountIds, accId];
      void persistVaultDraft({ ...cur, relayChainAccountIds: nextChain }, bi("已加入接力链", "Added to relay chain"));
    }
  });

  document.querySelectorAll<HTMLElement>("[data-rv-chain-move]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const accId = btn.dataset.rvChainMove;
      const dir = Number(btn.dataset.dir || 0);
      if (!accId || !dir) return;
      const cur = syncVaultDraftFromDom(true);
      const idx = cur.relayChainAccountIds.indexOf(accId);
      const nextIdx = idx + dir;
      if (idx < 0 || nextIdx < 0 || nextIdx >= cur.relayChainAccountIds.length) return;
      const copy = [...cur.relayChainAccountIds];
      [copy[idx], copy[nextIdx]] = [copy[nextIdx], copy[idx]];
      void persistVaultDraft({ ...cur, relayChainAccountIds: copy });
    });
  });

  document.querySelectorAll<HTMLElement>("[data-rv-chain-rm]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const accId = btn.dataset.rvChainRm;
      if (!accId) return;
      const cur = syncVaultDraftFromDom(true);
      const nextChain = cur.relayChainAccountIds.filter((id) => id !== accId);
      void persistVaultDraft({ ...cur, relayChainAccountIds: nextChain }, bi("已移出接力链", "Removed from relay chain"));
    });
  });

  document.getElementById("rv-manual-source")?.addEventListener("change", (e) => {
    relayVaultManualSourceId = (e.target as HTMLSelectElement).value;
  });

  document.getElementById("btn-rv-trigger-handoff")?.addEventListener("click", () => {
    const srcId = (document.getElementById("rv-manual-source") as HTMLSelectElement | null)?.value || relayVaultManualSourceId;
    if (!srcId) return;
    void runAction(async () => {
      if (relayVaultDraftDirty) {
        snapshot = await api.saveRelayVaultConfig(syncVaultDraftFromDom(true));
        relayVaultDraftDirty = false;
        relayVaultDraft = null;
      }
      const res = await api.triggerEmergencyRelay(srcId, null, "手动触发任务接力");
      snapshot = res.snapshot;
      showToast(res.message, !res.dispatched);
      render();
    });
  });

  document.getElementById("btn-rv-scan-now")?.addEventListener("click", () => {
    void runAction(async () => {
      if (relayVaultDraftDirty) {
        snapshot = await api.saveRelayVaultConfig(syncVaultDraftFromDom(true));
        relayVaultDraftDirty = false;
        relayVaultDraft = null;
      }
      const res = await api.scanEmergencyHandoffNow(true);
      snapshot = res.snapshot;
      showToast(res.message);
      render();
    });
  });

  document.getElementById("set-auto-updates")?.addEventListener("change", (e) => {
    void runAction(() => api.updateSettings({ autoCheckUpdates: (e.target as HTMLInputElement).checked }));
  });
  document.getElementById("set-protocol-group")?.addEventListener("change", (e) => {
    void runAction(() => api.updateSettings({ protocolGroupEnabled: (e.target as HTMLInputElement).checked }));
  });
  document.getElementById("set-dispatch-api")?.addEventListener("change", (e) => {
    void runAction(() => api.updateSettings({ dispatchApiEnabled: (e.target as HTMLInputElement).checked }));
  });
  // Approval-notify settings (draft survives re-renders; secrets
  // live only in this in-memory draft until saved to the Mac file).
  document.getElementById("an-wecom-url")?.addEventListener("input", (e) => {
    approvalNotifyDraft.wecomUrl = (e.target as HTMLInputElement).value;
  });
  document.getElementById("an-qq-url")?.addEventListener("input", (e) => {
    approvalNotifyDraft.qqUrl = (e.target as HTMLInputElement).value;
  });
  document.getElementById("an-qq-secret")?.addEventListener("input", (e) => {
    approvalNotifyDraft.qqSecret = (e.target as HTMLInputElement).value;
  });
  document.getElementById("an-qqbot-appid")?.addEventListener("input", (e) => {
    approvalNotifyDraft.qqBotAppId = (e.target as HTMLInputElement).value;
  });
  document.getElementById("an-qqbot-secret")?.addEventListener("input", (e) => {
    approvalNotifyDraft.qqBotSecret = (e.target as HTMLInputElement).value;
  });
  document.getElementById("an-qqbot-openid")?.addEventListener("input", (e) => {
    approvalNotifyDraft.qqBotOpenId = (e.target as HTMLInputElement).value;
  });
  document.getElementById("an-qqbot-addlink")?.addEventListener("input", (e) => {
    approvalNotifyDraft.qqBotAddLink = (e.target as HTMLInputElement).value;
    // Live local QR preview without a full re-render (keeps focus).
    const box = document.getElementById("an-qqbot-qr-box");
    const link = approvalNotifyDraft.qqBotAddLink.trim();
    if (box && link) box.innerHTML = makeQrSvg(link);
    else if (box && !link) render();
  });
  // Switches / mode / reminder persist immediately. Previously they
  // only changed the in-memory draft until "保存通知接口" was clicked,
  // so the UI could show QQ on while approval-notify.json (and the
  // monitor) still had qqEnabled=false. Text fields (URLs/secrets)
  // still use the explicit save button below.
  const saveApprovalNotifyPatch = async (
    patch: Parameters<typeof api.updateApprovalNotify>[0],
    successMsg: string,
    rollback: () => void,
  ) => {
    const snap = await runAction(() => api.updateApprovalNotify(patch));
    if (snap) {
      showToast(successMsg);
    } else {
      rollback();
      render();
    }
  };
  document.getElementById("an-wecom-enabled")?.addEventListener("change", (e) => {
    const checked = (e.target as HTMLInputElement).checked;
    approvalNotifyDraft.wecomEnabled = checked;
    void saveApprovalNotifyPatch(
      { wecomEnabled: checked },
      checked ? "企业微信审批通知已开启并保存" : "企业微信审批通知已关闭并保存",
      () => { approvalNotifyDraft.wecomEnabled = null; },
    );
  });
  document.getElementById("an-qq-enabled")?.addEventListener("change", (e) => {
    const checked = (e.target as HTMLInputElement).checked;
    approvalNotifyDraft.qqEnabled = checked;
    void saveApprovalNotifyPatch(
      { qqEnabled: checked },
      checked ? "QQ 审批通知已开启并保存" : "QQ 审批通知已关闭并保存",
      () => { approvalNotifyDraft.qqEnabled = null; },
    );
  });
  document.getElementById("an-monitor-account-page")?.addEventListener("change", (e) => {
    const checked = (e.target as HTMLInputElement).checked;
    approvalNotifyDraft.monitorAccountPage = checked;
    void saveApprovalNotifyPatch(
      { monitorAccountPageApprovals: checked },
      checked
        ? "监控账号页审批已开启并保存（账号页卡也会推 QQ/企业微信，手机仅显示）"
        : "监控账号页审批已关闭并保存（只监控群聊/单聊/记忆备份）",
      () => { approvalNotifyDraft.monitorAccountPage = null; },
    );
  });
  document.getElementById("an-reminder")?.addEventListener("change", (e) => {
    const value = Number((e.target as HTMLSelectElement).value);
    approvalNotifyDraft.reminder = value;
    void saveApprovalNotifyPatch(
      { reminderMinutes: value },
      "超时提醒已保存",
      () => { approvalNotifyDraft.reminder = null; },
    );
  });
  document.getElementById("an-qq-mode")?.addEventListener("change", (e) => {
    const mode =
      (e.target as HTMLSelectElement).value === "official" ? "official" : "webhook";
    approvalNotifyDraft.qqMode = mode;
    render();
    void saveApprovalNotifyPatch(
      { qqMode: mode },
      "QQ 通知方式已保存",
      () => { approvalNotifyDraft.qqMode = null; },
    );
  });
  // Fetch the saved add-link / QR image once when the official-bot
  // section is on screen (values are kept out of the snapshot).
  if (document.getElementById("an-qqbot-appid") && !qqBotQrCache.loaded && !qqBotQrCache.loading) {
    qqBotQrCache.loading = true;
    void api.getQqBotAddQr()
      .then((qr) => {
        qqBotQrCache.addLink = qr?.addLink ?? "";
        qqBotQrCache.qrImageDataUrl = qr?.qrImageDataUrl ?? "";
      })
      .catch(() => { /* leave empty; configured-flags still show */ })
      .finally(() => {
        qqBotQrCache.loaded = true;
        qqBotQrCache.loading = false;
        if (document.getElementById("an-qqbot-appid")) render();
      });
  }
  document.getElementById("btn-an-save")?.addEventListener("click", () => {
    const patch: Parameters<typeof api.updateApprovalNotify>[0] = {
      wecomEnabled: approvalNotifyDraft.wecomEnabled
        ?? (document.getElementById("an-wecom-enabled") as HTMLInputElement)?.checked ?? false,
      qqEnabled: approvalNotifyDraft.qqEnabled
        ?? (document.getElementById("an-qq-enabled") as HTMLInputElement)?.checked ?? false,
      qqMode: approvalNotifyDraft.qqMode ?? snapshot?.approvalNotify?.qqMode ?? "webhook",
      reminderMinutes: approvalNotifyDraft.reminder
        ?? Number((document.getElementById("an-reminder") as HTMLSelectElement)?.value ?? 10),
      monitorAccountPageApprovals: approvalNotifyDraft.monitorAccountPage
        ?? (document.getElementById("an-monitor-account-page") as HTMLInputElement)?.checked ?? true,
    };
    if (approvalNotifyDraft.wecomUrl.trim()) patch.wecomWebhookUrl = approvalNotifyDraft.wecomUrl.trim();
    if (approvalNotifyDraft.qqUrl.trim()) patch.qqWebhookUrl = approvalNotifyDraft.qqUrl.trim();
    if (approvalNotifyDraft.qqSecret) patch.qqSecret = approvalNotifyDraft.qqSecret;
    if (approvalNotifyDraft.qqBotAppId.trim()) patch.qqBotAppId = approvalNotifyDraft.qqBotAppId.trim();
    if (approvalNotifyDraft.qqBotSecret.trim()) patch.qqBotAppSecret = approvalNotifyDraft.qqBotSecret.trim();
    if (approvalNotifyDraft.qqBotOpenId.trim()) patch.qqBotOpenId = approvalNotifyDraft.qqBotOpenId.trim();
    if (approvalNotifyDraft.qqBotAddLink.trim()) patch.qqBotAddLink = approvalNotifyDraft.qqBotAddLink.trim();
    void runAction(async () => {
      const snap = await api.updateApprovalNotify(patch);
      approvalNotifyDraft.wecomUrl = "";
      approvalNotifyDraft.qqUrl = "";
      approvalNotifyDraft.qqSecret = "";
      approvalNotifyDraft.qqBotAppId = "";
      approvalNotifyDraft.qqBotSecret = "";
      approvalNotifyDraft.qqBotOpenId = "";
      approvalNotifyDraft.qqBotAddLink = "";
      approvalNotifyDraft.qqMode = null;
      approvalNotifyDraft.wecomEnabled = null;
      approvalNotifyDraft.qqEnabled = null;
      approvalNotifyDraft.reminder = null;
      approvalNotifyDraft.monitorAccountPage = null;
      qqBotQrCache.loaded = false;
      showToast("审批通知接口已保存");
      return snap;
    });
  });
  document.getElementById("btn-an-test-wecom")?.addEventListener("click", () => {
    void runAction(() => api.testApprovalNotify("wecom"));
  });
  document.getElementById("btn-an-test-qq")?.addEventListener("click", () => {
    void runAction(() => api.testApprovalNotify("qq"));
  });
  document.getElementById("btn-an-capture-qqbot")?.addEventListener("click", () => {
    const listening = snapshot?.approvalNotify?.qqCaptureState === "listening";
    void runAction(() => api.captureQqBotOpenId(!listening));
  });
  document.getElementById("btn-an-import-qqbot-qr")?.addEventListener("click", () => {
    document.getElementById("an-qqbot-qr-file")?.click();
  });
  document.getElementById("an-qqbot-qr-file")?.addEventListener("change", (e) => {
    const file = (e.target as HTMLInputElement).files?.[0];
    if (!file) return;
    if (file.size > 2 * 1024 * 1024) {
      showToast("二维码图片太大了（上限约 2MB），请换一张成员甲点的截图", true);
      return;
    }
    const reader = new FileReader();
    reader.onload = () => {
      const dataUrl = String(reader.result ?? "");
      void runAction(async () => {
        const snap = await api.updateApprovalNotify({ qqBotQrImageDataUrl: dataUrl });
        qqBotQrCache.loaded = false;
        showToast("二维码图片已导入（只存本机），手机 QQ 扫码即可添加机器人");
        return snap;
      });
    };
    reader.readAsDataURL(file);
  });
  document.getElementById("btn-an-clear-qqbot-qr")?.addEventListener("click", () => {
    if (!confirm("清除已保存的机器人添加链接与二维码图片？")) return;
    approvalNotifyDraft.qqBotAddLink = "";
    qqBotQrCache.loaded = false;
    qqBotQrCache.addLink = "";
    qqBotQrCache.qrImageDataUrl = "";
    void runAction(() => api.updateApprovalNotify({ clearQqBotAddQr: true }));
  });
  document.getElementById("btn-an-clear-qqbot")?.addEventListener("click", () => {
    if (!confirm("清除已保存的 QQ 官方机器人 AppID/AppSecret/openid 与添加二维码，并关闭 QQ 通知？通用 webhook 配置不受影响。")) return;
    qqBotQrCache.loaded = false;
    qqBotQrCache.addLink = "";
    qqBotQrCache.qrImageDataUrl = "";
    void runAction(() => api.updateApprovalNotify({ clearQqBot: true }));
  });
  document.getElementById("btn-an-clear-wecom")?.addEventListener("click", () => {
    if (!confirm("清除已保存的企业微信 webhook 地址并关闭该接口？")) return;
    void runAction(() => api.updateApprovalNotify({ clearWecom: true }));
  });
  document.getElementById("btn-an-clear-qq")?.addEventListener("click", () => {
    if (!confirm("清除已保存的 QQ webhook 地址与密钥并关闭该接口？官方机器人配置不受影响。")) return;
    void runAction(() => api.updateApprovalNotify({ clearQq: true }));
  });
  document.getElementById("set-auto-approve")?.addEventListener("change", (e) => {
    void runAction(() => api.updateSettings({ autoApprove: (e.target as HTMLInputElement).checked }));
  });
  document.getElementById("set-auto-approve-mode")?.addEventListener("change", (e) => {
    const preferSingleAllow = (e.target as HTMLSelectElement).value !== "always";
    void runAction(() => api.updatePluginConfig("builtin-auto-approve", { preferSingleAllow }));
  });
  document.getElementById("set-same-proxy-limit")?.addEventListener("change", (e) => {
    const val = Number((e.target as HTMLSelectElement).value);
    void runAction(() =>
      api.updateSettings({
        sameProxyWarmLimit: val,
        isolateSameProxyKeepAlive: val <= 1,
      })
    );
  });
  document.getElementById("set-pause-bg-conns")?.addEventListener("change", (e) => {
    void runAction(() =>
      api.updateSettings({ pauseBackgroundConnections: (e.target as HTMLInputElement).checked })
    );
  });
  document.getElementById("btn-free-bg-memory")?.addEventListener("click", () => {
    void runAction(async () => {
      const res = await api.freeBackgroundMemory();
      showToast(
        res.freed > 0
          ? `已释放 ${res.freed} 个后台容器内存`
          : "暂无可释放的后台容器"
      );
    });
  });
  document.getElementById("set-desktop-notify")?.addEventListener("change", (e) => {
    void runAction(() =>
      api.updateSettings({ desktopNotifications: (e.target as HTMLInputElement).checked })
    );
  });
  document.getElementById("set-tray")?.addEventListener("change", (e) => {
    void runAction(() => api.updateSettings({ minimizeToTray: (e.target as HTMLInputElement).checked }));
  });
  document.getElementById("set-sync-interval")?.addEventListener("change", (e) => {
    void runAction(() =>
      api.updateSettings({ silentSyncIntervalMins: Number((e.target as HTMLSelectElement).value) })
    );
  });
  document.getElementById("set-language")?.addEventListener("change", (e) => {
    const next = (e.target as HTMLSelectElement).value as LanguageMode;
    languagePref = next;
    saveLanguagePref(next);
    render();
  });
  document.getElementById("set-theme")?.addEventListener("change", (e) => {
    void runAction(() =>
      api.updateSettings({ theme: (e.target as HTMLSelectElement).value as "system" | "light" | "dark" })
    );
  });
  document.getElementById("btn-save-adapters")?.addEventListener("click", () => {
    const raw = (document.getElementById("site-adapters-json") as HTMLTextAreaElement)?.value || "";
    void runAction(() => api.saveSiteAdapterOverrides(raw));
  });
  document.getElementById("btn-reset-adapters")?.addEventListener("click", () => {
    void runAction(() => api.resetSiteAdapterOverrides());
  });
  document.getElementById("btn-open-donate-modal")?.addEventListener("click", () => {
    void openModal({ kind: "donate" });
  });

  const closeCurrentModal = () => {
    if (modal?.kind === "update" && snapshot?.updateState?.hasUpdate && snapshot.updateState.latestVersion) {
      rememberDismissedUpdateVersion(snapshot.updateState.latestVersion);
    }
    void openModal(null);
  };
  document.getElementById("btn-close-modal")?.addEventListener("click", closeCurrentModal);
  document.getElementById("btn-cancel-modal")?.addEventListener("click", closeCurrentModal);
  document.getElementById("modal-backdrop")?.addEventListener("click", (e) => {
    if (e.target === e.currentTarget) closeCurrentModal();
  });

  if (modal?.kind === "relay") {
    const rm = modal;
    const cfg = snapshot?.settings.relay;
    document.getElementById("btn-relay-toggle")?.addEventListener("click", () => {
      const nextEnabled = !(cfg?.enabled);
      void runAction(() =>
        nextEnabled && !cfg?.relayUrl
          ? api.updateRelayConfig({
              enabled: true,
              relayUrl: rm.relayUrlInput.trim(),
            })
          : api.updateRelayConfig({ enabled: nextEnabled })
      );
    });
    document.getElementById("btn-relay-tab-lan")?.addEventListener("click", () => {
      rm.tab = "lan";
      render();
    });
    document.getElementById("btn-relay-tab-remote")?.addEventListener("click", () => {
      rm.tab = "remote";
      render();
    });
    document.getElementById("m-relay-lan-select")?.addEventListener("change", (e) => {
      rm.selectedLanIdx = Number((e.target as HTMLSelectElement).value) || 0;
      render();
    });
    document.getElementById("m-relay-port")?.addEventListener("input", (e) => {
      rm.portInput = (e.target as HTMLInputElement).value;
    });
    document.getElementById("btn-save-relay-port")?.addEventListener("click", () => {
      const p = Number(rm.portInput);
      if (!Number.isFinite(p) || p < 1024 || p > 65535) {
        showToast("端口范围需在 1024 ~ 65535 之间", true);
        return;
      }
      void runAction(() => api.updateRelayConfig({ port: Math.round(p) }));
    });
    const runRelayTest = async (targetUrl: string): Promise<void> => {
      const clean = targetUrl.trim();
      if (!clean) {
        rm.diagResult = {
          ok: false,
          normalizedUrl: "",
          summary: "请先输入中继地址",
          hint: "填好 Cloudflare Worker 地址后再点测试，或点下方排障助手粘贴部署日志。",
          steps: [],
        };
        render();
        return;
      }
      rm.testing = true;
      render();
      try {
        const res = await api.testRelayEndpoint(clean);
        if (modal !== rm) return;
        rm.diagResult = res;
        if (res.normalizedUrl) {
          rm.relayUrlInput = res.normalizedUrl;
        }
        showToast(res.ok ? res.summary : `检测未通过：${res.summary}`, !res.ok);
      } catch (err) {
        if (modal !== rm) return;
        rm.diagResult = {
          ok: false,
          normalizedUrl: clean,
          summary: "检测执行失败",
          hint: String((err as Error)?.message || err),
          steps: [],
        };
      } finally {
        rm.testing = false;
        if (modal === rm) render();
      }
    };
    document.getElementById("m-relay-url")?.addEventListener("input", (e) => {
      rm.relayUrlInput = (e.target as HTMLInputElement).value;
    });
    document.getElementById("btn-test-relay-url")?.addEventListener("click", () => {
      void runRelayTest(rm.relayUrlInput);
    });
    document.getElementById("btn-save-relay-url")?.addEventListener("click", () => {
      const url = rm.relayUrlInput.trim();
      void (async () => {
        await runAction(() => api.updateRelayConfig({ relayUrl: url, enabled: true }));
        if (url) {
          await runRelayTest(url);
        } else {
          rm.diagResult = null;
          render();
        }
      })();
    });
    document.getElementById("btn-toggle-troubleshoot")?.addEventListener("click", () => {
      rm.troubleshootOpen = !rm.troubleshootOpen;
      render();
    });
    document.getElementById("m-relay-troubleshoot")?.addEventListener("input", (e) => {
      rm.troubleshootInput = (e.target as HTMLTextAreaElement).value;
    });
    document.getElementById("btn-run-troubleshoot")?.addEventListener("click", () => {
      const outcome = diagnoseRelayLogText(rm.troubleshootInput || "");
      rm.troubleshootOutcome = outcome;
      if (outcome.extractedUrl) {
        rm.relayUrlInput = outcome.extractedUrl;
        render();
        void runRelayTest(outcome.extractedUrl);
      } else {
        render();
      }
    });
    document.getElementById("btn-copy-fix-cmd")?.addEventListener("click", (e) => {
      const cmd = (e.currentTarget as HTMLElement).dataset.cmd || "";
      if (cmd) {
        void navigator.clipboard?.writeText(cmd).catch(() => {});
        showToast("已复制修复命令到剪贴板");
      }
    });
    document.getElementById("btn-copy-lan-pair")?.addEventListener("click", () => {
      const lanUrls = snapshot?.relayState?.lanUrls || [];
      const base = lanUrls[Math.min(rm.selectedLanIdx, Math.max(0, lanUrls.length - 1))] || "";
      const link = base && cfg?.token ? `${base}/#pair=${cfg.token}` : snapshot?.relayState?.pairUrl || "";
      if (link) {
        void navigator.clipboard?.writeText(link).catch(() => {});
        showToast("已复制局域网配对链接");
      }
    });
    document.getElementById("btn-open-lan-preview")?.addEventListener("click", () => {
      const lanUrls = snapshot?.relayState?.lanUrls || [];
      const base = lanUrls[Math.min(rm.selectedLanIdx, Math.max(0, lanUrls.length - 1))] || "";
      const link = base && cfg?.token ? `${base}/#pair=${cfg.token}` : snapshot?.relayState?.pairUrl || "";
      if (link) void runAction(() => api.openExternalUrl(link));
    });
    document.getElementById("btn-copy-remote-pair")?.addEventListener("click", () => {
      const link = snapshot?.relayState?.remotePairUrl || "";
      if (link) {
        void navigator.clipboard?.writeText(link).catch(() => {});
        showToast("已复制公网加密配对链接");
      }
    });
    document.getElementById("btn-reset-relay-secrets")?.addEventListener("click", () => {
      if (!confirm("确定要重置配对密钥吗？旧二维码与已绑定的 Android 设备将立即作废，需要重新配对。")) return;
      void runAction(() => api.resetRelaySecrets());
    });
    document.getElementById("btn-start-android-pair")?.addEventListener("click", () => {
      void runAction(() => api.startRelayPairing());
    });
    document.getElementById("btn-toggle-remote-approval")?.addEventListener("click", () => {
      const next = !(snapshot?.settings.relay?.allowRemoteApproval ?? false);
      if (next && !confirm("开启后，已绑定手机可远程批准/拒绝确认卡（决定签名留痕，绝不自动批准）。确定开启？")) return;
      void runAction(() => api.updateRelayConfig({ allowRemoteApproval: next }));
    });
    document.getElementById("btn-cancel-android-pair")?.addEventListener("click", () => {
      void runAction(() => api.cancelRelayPairing());
    });
    document.getElementById("btn-confirm-pairing")?.addEventListener("click", () => {
      void runAction(() => api.confirmRelayPairing(), "已绑定该设备");
    });
    document.getElementById("btn-reject-pairing")?.addEventListener("click", () => {
      void runAction(() => api.rejectRelayPairing());
    });
    document.querySelectorAll<HTMLElement>("[data-revoke-device]").forEach((el) => {
      el.addEventListener("click", () => {
        const name = el.dataset.deviceName || "该设备";
        if (!confirm(`确定撤销「${name}」的远程派活与审批权限吗？撤销后该手机需重新配对。`)) return;
        void runAction(() => api.revokeRelayDevice(el.dataset.revokeDevice!));
      });
    });
    document.getElementById("m-login-sync-device")?.addEventListener("change", (e) => {
      rm.loginSyncDeviceId = (e.target as HTMLSelectElement).value;
      render();
    });
    document.querySelectorAll<HTMLInputElement>("[data-login-sync-account]").forEach((el) => {
      el.addEventListener("change", () => {
        const set = new Set(rm.loginSyncChecked || []);
        if (el.checked) set.add(el.dataset.loginSyncAccount!);
        else set.delete(el.dataset.loginSyncAccount!);
        rm.loginSyncChecked = [...set];
        render();
      });
    });
    document.getElementById("btn-create-login-sync")?.addEventListener("click", () => {
      const deviceId = (document.getElementById("m-login-sync-device") as HTMLSelectElement | null)?.value || rm.loginSyncDeviceId || "";
      const accountIds = rm.loginSyncChecked || [];
      const aliases = (snapshot?.accounts || [])
        .filter((a) => accountIds.includes(a.id)).map((a) => a.alias).join("、");
      const deviceName = (snapshot?.settings.relay?.devices || [])
        .find((d) => d.deviceId === deviceId)?.deviceName || "已绑定手机";
      if (!deviceId || !accountIds.length) return;
      if (!confirm(
        `确认把以下账号的登录态同步到手机「${deviceName}」？\n\n${aliases}\n\n` +
        "风险：同步后手机持有这些账号的登录钥匙；双设备同时在线可能触发平台风控；" +
        "手机丢失/被盗时，拿到手机的人可能直接进入这些账号。\n\n" +
        "仅经局域网加密通道一次性传输，公网中继不传 Cookie。确认后请在 5 分钟内在手机设置里点「接收同步登录态」。"
      )) return;
      void runAction(
        () => api.createLoginSyncOffer({ deviceId, accountIds }),
        "已准备同步，请在手机上接收"
      );
    });
    document.getElementById("btn-cancel-login-sync")?.addEventListener("click", () => {
      void runAction(() => api.cancelLoginSyncOffer());
    });
    document.querySelectorAll<HTMLElement>("[data-phone-logout]").forEach((el) => {
      el.addEventListener("click", () => {
        const alias = el.dataset.alias || "该账号";
        if (!confirm(`让手机登出「${alias}」？\n\n只清除手机本机保存的同步登录态，不注销账号本身、不影响 Mac 登录。手机离线时排队，下次连接执行。`)) return;
        void runAction(
          () => api.requestPhoneLogout({ deviceId: el.dataset.deviceId!, accountId: el.dataset.phoneLogout! }),
          "登出指令已下发"
        );
      });
    });
    document.querySelectorAll<HTMLElement>("[data-phone-logout-all]").forEach((el) => {
      el.addEventListener("click", () => {
        const name = el.dataset.deviceName || "该手机";
        if (!confirm(`让「${name}」上全部已同步账号登出？\n\n只清除手机本机登录态，不影响 Mac 登录。手机离线时排队执行。`)) return;
        void runAction(
          () => api.requestPhoneLogout({ deviceId: el.dataset.phoneLogoutAll!, all: true }),
          "全部登出指令已下发"
        );
      });
    });
  }

  if (modal?.kind === "downloads") {
    document.querySelectorAll<HTMLElement>("[data-cancel-download]").forEach((el) => {
      el.onclick = () => void runAction(() => api.cancelDownload(el.dataset.cancelDownload!));
    });
    document.querySelectorAll<HTMLElement>("[data-reveal-download]").forEach((el) => {
      el.onclick = () => void runAction(() => api.revealDownload(el.dataset.revealDownload!));
    });
    document.getElementById("btn-open-downloads-dir")?.addEventListener("click", () => {
      void runAction(() => api.revealDownload(""));
    });
    document.getElementById("btn-clear-downloads")?.addEventListener("click", () => {
      void runAction(async () => {
        await api.clearFinishedDownloads();
        if ((snapshot?.downloads || []).length === 0) await openModal(null);
      });
    });
  }

  if (modal?.kind === "update") {
    document.getElementById("btn-dismiss-update-later")?.addEventListener("click", closeCurrentModal);
    document.getElementById("btn-modal-recheck")?.addEventListener("click", () => {
      void runAction(() => api.checkForUpdates(false));
    });
    document.getElementById("btn-install-update-now")?.addEventListener("click", () => {
      void runAction(() => api.installUpdate());
    });
    document.getElementById("btn-open-release-url")?.addEventListener("click", () => {
      const url = snapshot?.updateState?.releaseUrl;
      if (url) void runAction(() => api.openExternalUrl(url));
    });
  }

  if (modal?.kind === "account") {
    const m = modal;
    const syncAccountModalDraft = () => {
      m.alias = (document.getElementById("m-acc-alias") as HTMLInputElement)?.value || "";
      m.email = (document.getElementById("m-acc-email") as HTMLInputElement)?.value || m.email || "";
      m.note = (document.getElementById("m-acc-note") as HTMLInputElement)?.value || "";
      m.tags = (document.getElementById("m-acc-tags") as HTMLInputElement)?.value || "";
      const rawPx = (document.getElementById("m-acc-proxy") as HTMLInputElement)?.value || "";
      m.proxyUrl = normalizeProxyInput(rawPx);
      m.timezone = ((document.getElementById("m-acc-tz") as HTMLInputElement)?.value || "").trim();
      m.cookieText = (document.getElementById("m-acc-cookie") as HTMLTextAreaElement)?.value || "";
    };

    const proxyInputEl = document.getElementById("m-acc-proxy") as HTMLInputElement | null;
    const proxySelectEl = document.getElementById("m-acc-proxy-select") as HTMLSelectElement | null;
    proxySelectEl?.addEventListener("change", () => {
      const val = proxySelectEl.value;
      if (val === "__custom__") {
        proxyInputEl?.focus();
        return;
      }
      if (proxyInputEl) proxyInputEl.value = val;
      m.proxyUrl = val;
    });
    proxyInputEl?.addEventListener("input", () => {
      if (proxySelectEl) {
        const matched = Array.from(proxySelectEl.options).some((o) => o.value === proxyInputEl.value);
        proxySelectEl.value = matched ? proxyInputEl.value : "__custom__";
      }
    });
    proxyInputEl?.addEventListener("blur", () => {
      const normalized = normalizeProxyInput(proxyInputEl.value);
      if (normalized !== proxyInputEl.value) {
        proxyInputEl.value = normalized;
      }
      m.proxyUrl = normalized;
      if (proxySelectEl) {
        const matched = Array.from(proxySelectEl.options).some((o) => o.value === normalized);
        proxySelectEl.value = matched ? normalized : "__custom__";
      }
    });

    const tzSelectEl = document.getElementById("m-acc-tz-select") as HTMLSelectElement | null;
    const tzInputEl = document.getElementById("m-acc-tz") as HTMLInputElement | null;
    tzSelectEl?.addEventListener("change", () => {
      const val = tzSelectEl.value;
      if (val === "__custom__") {
        if (tzInputEl) {
          tzInputEl.style.display = "block";
          tzSelectEl.style.marginBottom = "6px";
          tzInputEl.focus();
        }
        return;
      }
      if (tzInputEl) {
        tzInputEl.value = val;
        tzInputEl.style.display = "none";
        tzSelectEl.style.marginBottom = "0";
      }
      m.timezone = val;
    });

    document.getElementById("btn-test-proxy")?.addEventListener("click", () => {
      syncAccountModalDraft();
      const proxy = m.proxyUrl;
      m.proxyTestMsg = bi("正在测速…", "Testing…");
      render();
      void runAction(async () => {
        const res = await api.testProxy(proxy);
        if (modal !== m) return;
        // Exit IP fields are optional: older backends and the no-proxy
        // case simply omit them, and a failed lookup is reported next to
        // the connectivity result instead of replacing it.
        const exit = res.exitIp
          ? ` · ${bi("出口 IP", "Exit IP")} ${res.exitIp}${res.exitCountry ? ` (${res.exitCountry})` : ""}`
          : res.exitIpError
            ? ` · ${bi("出口 IP 查询失败", "Exit IP lookup failed")}：${res.exitIpError}`
            : "";
        m.proxyTestMsg = res.message + exit;
        render();
      });
    });

    document.getElementById("btn-submit-account")?.addEventListener("click", () => {
      const alias = (document.getElementById("m-acc-alias") as HTMLInputElement)?.value || "";
      const emailEl = document.getElementById("m-acc-email") as HTMLInputElement | null;
      const email = emailEl ? emailEl.value.trim() : undefined;
      const note = (document.getElementById("m-acc-note") as HTMLInputElement)?.value || "";
      const tagsRaw = (document.getElementById("m-acc-tags") as HTMLInputElement)?.value || "";
      const tags = tagsRaw
        .split(/[,，、;；]+/)
        .map((t) => t.trim())
        .filter(Boolean);
      const proxyUrl = normalizeProxyInput(
        (document.getElementById("m-acc-proxy") as HTMLInputElement)?.value || ""
      );
      const tzSelVal = (document.getElementById("m-acc-tz-select") as HTMLSelectElement | null)?.value;
      const tzRaw =
        tzSelVal !== undefined && tzSelVal !== "__custom__"
          ? tzSelVal
          : ((document.getElementById("m-acc-tz") as HTMLInputElement)?.value || "").trim();
      const timezone = tzRaw;
      const cookieText = (document.getElementById("m-acc-cookie") as HTMLTextAreaElement)?.value || "";
      void runAction(async () => {
        if (m.editingId) {
          await api.updateAccount({
            accountId: m.editingId,
            alias,
            email: emailEl ? (email || null) : undefined,
            note,
            tags,
            proxyUrl: proxyUrl || null,
            timezone: timezone || null,
            cookieText: cookieText || undefined,
            protocolEnabled: (document.getElementById("m-acc-protocol") as HTMLInputElement | null)?.checked ?? m.protocolEnabled,
          });
        } else {
          await api.createAccount({ alias, note, tags, proxyUrl, timezone, cookieText });
        }
        await openModal(null);
      });
    });
  }

  if (modal?.kind === "quick_prompts") {
    const m = modal;
    document.querySelectorAll<HTMLElement>("[data-edit-prompt]").forEach((el) => {
      el.onclick = () => {
        const qp = (snapshot?.quickPrompts || []).find((p) => p.id === el.dataset.editPrompt);
        if (!qp) return;
        m.editingId = qp.id;
        m.label = qp.label;
        m.content = qp.content;
        render();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-delete-prompt]").forEach((el) => {
      el.onclick = () => {
        const id = el.dataset.deletePrompt!;
        void runAction(async () => {
          await api.deleteQuickPrompt(id);
          if (m.editingId === id) {
            m.editingId = null;
            m.label = "";
            m.content = "";
          }
          render();
        });
      };
    });
    document.getElementById("btn-submit-prompt")?.addEventListener("click", () => {
      const label = (document.getElementById("m-qp-label") as HTMLInputElement)?.value || "";
      const content = (document.getElementById("m-qp-content") as HTMLTextAreaElement)?.value || "";
      void runAction(async () => {
        await api.upsertQuickPrompt({ id: m.editingId || undefined, label, content });
        m.editingId = null;
        m.label = "";
        m.content = "";
        render();
      });
    });
  }

  if (modal?.kind === "group") {
    const m = modal;
    const syncOrderedMembers = (): MemberKey[] => {
      const validIds = new Set<string>();
      document.querySelectorAll<HTMLInputElement>("[data-grp-member]").forEach((cb) => {
        if (cb.dataset.grpMember) validIds.add(cb.dataset.grpMember);
      });
      return filterValidMembers(m.members, validIds);
    };
    const syncNameDraft = () => {
      const curNameInput = (document.getElementById("m-grp-name") as HTMLInputElement | null)?.value;
      if (typeof curNameInput === "string") m.name = curNameInput;
    };
    document.querySelectorAll<HTMLInputElement>("[data-grp-member]").forEach((cb) => {
      cb.addEventListener("change", () => {
        syncNameDraft();
        const [kind, id] = cb.dataset.grpMember!.split(":") as [MemberKind, string];
        m.members = toggleOrderedMember(m.members, { kind, id }, cb.checked);
        render();
      });
    });
    document.querySelectorAll<HTMLElement>("[data-promote-member]").forEach((btn) => {
      btn.onclick = (e) => {
        e.preventDefault();
        e.stopPropagation();
        syncNameDraft();
        const [kind, id] = btn.dataset.promoteMember!.split(":") as [MemberKind, string];
        m.members = promoteOrderedMember(m.members, { kind, id });
        render();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-modal-tpl]").forEach((el) => {
      el.onclick = () => {
        const tpl = GROUP_SCENARIO_TEMPLATES.find((t) => t.id === el.dataset.modalTpl);
        if (!tpl) return;
        const isEn = resolveLang(languagePref) === "en-US";
        syncNameDraft();
        m.members = syncOrderedMembers();
        if (m.templateId === tpl.id) {
          m.templateId = null;
          m.workflowMode = undefined;
          m.sharedContext = undefined;
        } else {
          m.templateId = tpl.id;
          m.name = isEn ? tpl.nameEn : tpl.nameZh;
          m.workflowMode = tpl.workflowMode;
          m.sharedContext = tpl.sharedContext;
        }
        render();
      };
    });
    document.getElementById("btn-submit-group")?.addEventListener("click", () => {
      const name = (document.getElementById("m-grp-name") as HTMLInputElement)?.value || "";
      const members = syncOrderedMembers();
      const tpl = m.templateId
        ? GROUP_SCENARIO_TEMPLATES.find((t) => t.id === m.templateId) || null
        : null;
      void runAction(async () => {
        if (m.editingId) {
          await api.updateGroupChat(m.editingId, name, members);
        } else {
          selectedGroupTargets = [];
          selectedAutoChannels = [];
          const nextSnap = await api.createGroupChat(name, members);
          if (tpl) {
            const newId =
              nextSnap.activeGroupId || nextSnap.groupChats[nextSnap.groupChats.length - 1]?.id;
            if (newId) {
              await api.updateGroupWorkflow(newId, tpl.workflowMode, 2);
              await api.updateGroupKnowledge({
                groupId: newId,
                sharedContext: tpl.sharedContext,
                sharedSkills: [],
                memberRoles: applyGroupTemplateToMembers(tpl, members),
              });
            }
          }
        }
        await openModal(null);
      });
    });
  }

  if (modal?.kind === "group_share") {
    const m = modal;
    document.querySelectorAll<HTMLElement>("[data-share-scope]").forEach((el) => {
      el.onclick = () => {
        const nextScope = el.dataset.shareScope as "latest_round" | "all";
        if (m.scope === nextScope) return;
        m.scope = nextScope;
        void refreshGroupSharePreview();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-share-theme]").forEach((el) => {
      el.onclick = () => {
        const nextTheme = el.dataset.shareTheme as "light" | "dark";
        if (m.theme === nextTheme) return;
        m.theme = nextTheme;
        void refreshGroupSharePreview();
      };
    });
    document.getElementById("share-redact-cb")?.addEventListener("change", (e) => {
      m.redactEmails = (e.target as HTMLInputElement).checked;
      void refreshGroupSharePreview();
    });
    document.getElementById("btn-share-save-img")?.addEventListener("click", () => {
      if (m.rendering || !m.previewDataUrl) return;
      const g = snapshot?.groupChats.find((x) => x.id === m.groupId);
      const suggested = `${(g?.name || "muse-group").replace(/\s+/g, "-")}-${Date.now().toString().slice(-5)}.png`;
      void runAction(async () => {
        await api.saveGroupShareImage(m.previewDataUrl, suggested);
      });
    });
    document.getElementById("btn-share-copy-img")?.addEventListener("click", () => {
      if (m.rendering || !m.previewDataUrl) return;
      const snapshotDataUrl = m.previewDataUrl;
      void (async () => {
        try {
          const resp = await fetch(snapshotDataUrl);
          const blob = await resp.blob();
          const ClipboardItemCtor = (window as unknown as { ClipboardItem?: typeof ClipboardItem }).ClipboardItem;
          if (ClipboardItemCtor && navigator.clipboard?.write) {
            await navigator.clipboard.write([new ClipboardItemCtor({ "image/png": blob })]);
            showToast(bi("已复制高清长图到剪贴板", "PNG copied to clipboard"));
          } else {
            showToast(bi("当前环境不支持直接复制图片，请点击「保存 PNG」", "Clipboard image write unavailable — use Save PNG"), true);
          }
        } catch {
          showToast(bi("复制图片失败，请点击「保存 PNG」直接保存", "Copy failed — use Save PNG instead"), true);
        }
      })();
    });
  }

  if (modal?.kind === "image_preview") {
    const m = modal;
    document.getElementById("btn-lightbox-save")?.addEventListener("click", () => {
      void runAction(async () => {
        const pngUrl = await convertDataUrlToPng(m.src);
        const suggested = (m.name || "muse-image.png").replace(/\.[a-z0-9]+$/i, "") + ".png";
        await api.saveGroupShareImage(pngUrl, suggested);
      });
    });
  }

  if (modal?.kind === "external_agents") {
    const m = modal;
    document.getElementById("m-ext-kind")?.addEventListener("change", (e) => {
      m.agentKind = (e.target as HTMLSelectElement).value as ExternalAgentKind;
      render();
    });
    document.querySelectorAll<HTMLElement>("[data-ext-preset]").forEach((el) => {
      el.onclick = () => {
        const p = el.dataset.extPreset;
        if (p === "openai") Object.assign(m, { agentKind: "openai_api", name: "GPT-4o", baseUrl: "https://api.openai.com/v1", model: "gpt-4o" });
        if (p === "deepseek") Object.assign(m, { agentKind: "openai_api", name: "DeepSeek", baseUrl: "https://api.deepseek.com/v1", model: "deepseek-chat" });
        if (p === "ollama") Object.assign(m, { agentKind: "openai_api", name: "Ollama-Qwen", baseUrl: "http://127.0.0.1:11434/v1", model: "qwen2.5:14b" });
        if (p === "claude") Object.assign(m, { agentKind: "local_cli", name: "Claude-Code", command: "claude", args: "-p" });
        if (p === "codex") Object.assign(m, { agentKind: "local_cli", name: "Codex-CLI", command: "codex", args: "exec {prompt}" });
        render();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-del-ext]").forEach((el) => {
      el.onclick = () => {
        const id = el.dataset.delExt!;
        void runAction(async () => {
          await api.deleteExternalAgent(id);
          render();
        });
      };
    });
    document.getElementById("btn-submit-ext")?.addEventListener("click", () => {
      const name = (document.getElementById("m-ext-name") as HTMLInputElement)?.value || "";
      const baseUrl = (document.getElementById("m-ext-url") as HTMLInputElement)?.value || "";
      const model =
        (document.getElementById("m-ext-model") as HTMLInputElement)?.value ||
        (document.getElementById("m-ext-cli-model") as HTMLInputElement)?.value ||
        "";
      const presetsRaw =
        (document.getElementById("m-ext-model-presets") as HTMLInputElement)?.value || "";
      const apiKey = (document.getElementById("m-ext-key") as HTMLInputElement)?.value || "";
      const command = (document.getElementById("m-ext-cmd") as HTMLInputElement)?.value || "";
      const argsRaw = (document.getElementById("m-ext-args") as HTMLInputElement)?.value || "";
      const workdir = (document.getElementById("m-ext-workdir") as HTMLInputElement)?.value || "";
      void runAction(async () => {
        await api.upsertExternalAgent({
          kind: m.agentKind,
          name,
          baseUrl,
          apiKey,
          model,
          command,
          args: argsRaw.split(/\s+/).filter(Boolean),
          workdir: workdir || null,
          modelPresets: presetsRaw.split(",").map((x) => x.trim()).filter(Boolean),
        });
        m.name = "";
        render();
      }, "已添加外部 Agent");
    });
  }

  if (modal?.kind === "group_knowledge") {
    const m = modal;
    const syncDrafts = () => {
      const ctxEl = document.getElementById("m-gk-ctx") as HTMLTextAreaElement | null;
      if (ctxEl) m.sharedContext = ctxEl.value;
      document.querySelectorAll<HTMLInputElement>("[data-gk-role]").forEach((inp) => {
        m.memberRoles[inp.dataset.gkRole!] = inp.value;
      });
    };
    document.querySelectorAll<HTMLElement>("[data-gk-tab]").forEach((el) => {
      el.onclick = () => {
        syncDrafts();
        m.tab = el.dataset.gkTab as "context" | "skills" | "roles";
        render();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-gk-import-skill]").forEach((el) => {
      el.onclick = () => {
        const sk = snapshot?.skills.find((s) => s.id === el.dataset.gkImportSkill);
        if (!sk) return;
        m.sharedSkills.push({
          id: crypto.randomUUID(),
          name: sk.name,
          description: sk.description,
          content: sk.content,
          enabled: true,
          globalSkillId: sk.id,
        });
        render();
      };
    });
    document.querySelectorAll<HTMLInputElement>("[data-gk-toggle-skill]").forEach((el) => {
      el.onchange = () => {
        const idx = Number(el.dataset.gkToggleSkill);
        if (m.sharedSkills[idx]) m.sharedSkills[idx].enabled = el.checked;
      };
    });
    document.querySelectorAll<HTMLElement>("[data-gk-del-skill]").forEach((el) => {
      el.onclick = () => {
        m.sharedSkills.splice(Number(el.dataset.gkDelSkill), 1);
        render();
      };
    });
    document.getElementById("btn-submit-gk")?.addEventListener("click", () => {
      syncDrafts();
      const memberRoles = Object.entries(m.memberRoles)
        .filter(([, role]) => role.trim())
        .map(([keyStr, role]) => {
          const [kind, id] = keyStr.split(":") as [MemberKind, string];
          return { member: { kind, id }, role };
        });
      void runAction(async () => {
        await api.updateGroupKnowledge({
          groupId: m.groupId,
          sharedContext: m.sharedContext,
          sharedSkills: m.sharedSkills,
          memberRoles,
        });
        await openModal(null);
      }, "已保存群聊知识与技能");
    });
  }

  if (modal?.kind === "skill_editor") {
    const m = modal;
    document.getElementById("btn-submit-skill")?.addEventListener("click", () => {
      void runAction(async () => {
        await api.upsertSkill({
          id: m.editingId || undefined,
          name: (document.getElementById("m-sk-name") as HTMLInputElement).value,
          slug: (document.getElementById("m-sk-slug") as HTMLInputElement).value,
          category: (document.getElementById("m-sk-cat") as HTMLInputElement).value,
          scope: (document.getElementById("m-sk-scope") as HTMLSelectElement).value as SkillScope,
          description: (document.getElementById("m-sk-desc") as HTMLInputElement).value,
          content: (document.getElementById("m-sk-content") as HTMLTextAreaElement).value,
        });
        await openModal(null);
      }, "已保存 Skill");
    });
  }

  if (modal?.kind === "plugin_install") {
    const m = modal;
    document.getElementById("btn-fill-sample-plugin")?.addEventListener("click", () => {
      m.rawJson = SAMPLE_CUSTOM_PLUGIN_MANIFEST;
      render();
    });
    document.getElementById("btn-submit-plugin")?.addEventListener("click", () => {
      const raw = (document.getElementById("m-pl-json") as HTMLTextAreaElement).value;
      void runAction(async () => {
        await api.installCustomPlugin(raw);
        await openModal(null);
      });
    });
  }

  if (modal?.kind === "plugin_config") {
    const m = modal;
    document.getElementById("btn-submit-plugin-cfg")?.addEventListener("click", () => {
      void runAction(async () => {
        if (m.pluginId === "builtin-auto-approve") {
          const cooldownMs = Number((document.getElementById("m-pc-cooldown") as HTMLInputElement).value || 4000);
          const extraDangerKeywords = (document.getElementById("m-pc-danger") as HTMLInputElement).value || "";
          const preferAlways = (document.getElementById("m-pc-prefer-always") as HTMLInputElement)?.checked ?? false;
          const allowAllPermissions = (document.getElementById("m-pc-allow-all") as HTMLInputElement)?.checked ?? false;
          await api.updatePluginConfig(m.pluginId, {
            cooldownMs,
            extraDangerKeywords,
            preferSingleAllow: !preferAlways,
            allowAllPermissions,
          });
        } else if (m.pluginId === "builtin-quota-keepalive") {
          const intervalMins = Number((document.getElementById("m-pc-interval") as HTMLInputElement).value || 0);
          await api.updatePluginConfig(m.pluginId, { intervalMins });
        } else {
          const css = (document.getElementById("m-pc-css") as HTMLTextAreaElement).value || "";
          await api.updatePluginConfig(m.pluginId, {}, css);
        }
        await openModal(null);
      });
    });
  }

  // ---- Muse Code Stage & Modal Events ----
  if (snapshot?.activeSection === "muse_code") {
    document.getElementById("btn-mc-add")?.addEventListener("click", () => openMuseCodeProviderModal("openrouter"));
    document.getElementById("btn-mc-refresh")?.addEventListener("click", () => {
      void runAction(async () => {
        const st = await api.getMuseCodeStatus();
        if (snapshot) snapshot.museCodeStatus = st;
        render();
      }, bi("已刷新 Muse Code 本机配置状态", "Refreshed Muse Code status"));
    });
    document.getElementById("btn-mc-open-file")?.addEventListener("click", () => {
      void runAction(() => api.openMuseCodeSettingsFile());
    });
    document.getElementById("btn-mc-restore-bak")?.addEventListener("click", () => {
      void runAction(() => api.restoreMuseCodeBackup());
    });
    document.getElementById("btn-mc-open-usage")?.addEventListener("click", () => {
      void runAction(() => api.setSection("usage"));
    });
    document.getElementById("btn-mc-toggle-proxy")?.addEventListener("click", () => {
      const curEnabled = Boolean(snapshot?.museCodeStatus?.proxy?.enabled);
      void runAction(() => api.setMuseCodeProxyConfig({ enabled: !curEnabled }));
    });
    document.getElementById("btn-mc-copy-install")?.addEventListener("click", (e) => {
      const cmd = (e.currentTarget as HTMLElement).dataset.installCmd || "";
      if (cmd) {
        navigator.clipboard?.writeText(cmd).catch(() => {});
        showToast(bi("已复制 Muse Code 安装命令，去终端粘贴执行即可", "Copied Muse Code install command"));
      }
    });
    document.querySelectorAll<HTMLElement>("[data-mc-preset]").forEach((el) => {
      el.onclick = () => openMuseCodeProviderModal(el.dataset.mcPreset as MuseCodePresetKind);
    });
    document.querySelectorAll<HTMLElement>("[data-mc-apply]").forEach((el) => {
      el.onclick = () => {
        const id = el.dataset.mcApply || "official";
        void runAction(() => api.applyMuseCodeProvider(id));
      };
    });
    document.querySelectorAll<HTMLElement>("[data-mc-edit]").forEach((el) => {
      el.onclick = () => {
        const rec = (snapshot?.museCodeProviders || []).find((p) => p.id === el.dataset.mcEdit);
        if (rec) openMuseCodeProviderModal(rec);
      };
    });
    document.querySelectorAll<HTMLElement>("[data-mc-del]").forEach((el) => {
      el.onclick = () => {
        const id = el.dataset.mcDel!;
        void runAction(() => api.deleteMuseCodeProvider(id), bi("已删除供应商", "Provider deleted"));
      };
    });
    document.querySelectorAll<HTMLElement>("[data-mc-test]").forEach((el) => {
      el.onclick = () => {
        const rec = (snapshot?.museCodeProviders || []).find((p) => p.id === el.dataset.mcTest);
        if (!rec) return;
        void runAction(async () => {
          const res = await api.testMuseCodeProvider({
            id: rec.id,
            baseUrl: rec.baseUrl,
            apiKey: rec.apiKey,
            authMode: rec.authMode,
          });
          showToast(res.message, !res.ok);
        });
      };
    });
    document.querySelectorAll<HTMLElement>("[data-mc-sync-group]").forEach((el) => {
      el.onclick = () => {
        const rec = (snapshot?.museCodeProviders || []).find((p) => p.id === el.dataset.mcSyncGroup);
        if (!rec) return;
        void runAction(
          () =>
            api.upsertExternalAgent({
              kind: "openai_api",
              name: rec.name,
              baseUrl: rec.baseUrl,
              apiKey: rec.apiKey,
              model: rec.model || rec.availableModels[0] || "gpt-4.1",
            }),
          bi(`已将「${rec.name}」同步到群聊室外部成员`, `Synced "${rec.name}" to Group Chat agents`)
        );
      };
    });
  }

  if (snapshot?.activeSection === "usage") {
    document.querySelectorAll<HTMLElement>("[data-usage-range]").forEach((el) => {
      el.onclick = () => {
        usageRange = (el.dataset.usageRange as UsageRange) || "24h";
        render();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-usage-detail-tab]").forEach((el) => {
      el.onclick = () => {
        usageDetailTab = el.dataset.usageDetailTab === "time" ? "time" : "breakdown";
        render();
      };
    });
    document.getElementById("btn-usage-copy-csv")?.addEventListener("click", () => {
      const summary = aggregateUsageLedger(snapshot?.usageLedger, usageRange);
      const csv = usageSummaryToCsv(summary);
      navigator.clipboard?.writeText(csv).catch(() => {});
      showToast(bi("已复制当前范围的 CSV 用量报表到剪贴板", "Copied usage CSV report to clipboard"));
    });
    document.getElementById("btn-usage-copy-json")?.addEventListener("click", () => {
      const summary = aggregateUsageLedger(snapshot?.usageLedger, usageRange);
      navigator.clipboard?.writeText(JSON.stringify(summary, null, 2)).catch(() => {});
      showToast(bi("已复制当前范围的 JSON 用量数据到剪贴板", "Copied usage JSON to clipboard"));
    });
    document.getElementById("quota-avoid-threshold")?.addEventListener("change", (e) => {
      const v = Math.max(1, Math.min(100, Number((e.target as HTMLInputElement).value) || 90));
      void runAction(() => api.updateSettings({ quotaAvoidThresholdPercent: v }));
    });
    document.getElementById("btn-usage-reset")?.addEventListener("click", () => {
      if (!confirm(bi("确认清空全部本地用量统计记录吗？此操作不可撤销。", "Reset all local usage analytics? This cannot be undone."))) {
        return;
      }
      void runAction(() => api.resetUsageStats("all"));
    });
  }

  if (modal?.kind === "muse_code_provider") {
    const m = modal;
    const syncMcDraft = () => {
      const n = document.getElementById("m-mc-name") as HTMLInputElement | null;
      const u = document.getElementById("m-mc-url") as HTMLInputElement | null;
      const k = document.getElementById("m-mc-key") as HTMLInputElement | null;
      const mod = document.getElementById("m-mc-model") as HTMLInputElement | null;
      const auth = document.getElementById("m-mc-auth") as HTMLSelectElement | null;
      if (n) m.name = n.value;
      if (u) m.baseUrl = u.value;
      if (k) m.apiKey = k.value;
      if (mod) m.model = mod.value;
      if (auth) m.authMode = auth.value === "none" ? "none" : "bearer";
    };
    document.getElementById("m-mc-auth")?.addEventListener("change", () => {
      syncMcDraft();
      render();
    });
    document.querySelectorAll<HTMLElement>("[data-mc-m-preset]").forEach((el) => {
      el.onclick = () => {
        syncMcDraft();
        const p = MUSE_CODE_PRESETS.find((x) => x.preset === el.dataset.mcMPreset);
        if (!p) return;
        m.preset = p.preset;
        if (!m.editingId) {
          m.name = p.defaultName;
          m.baseUrl = p.baseUrl;
          m.model = p.defaultModel;
        } else {
          if (p.baseUrl) m.baseUrl = p.baseUrl;
          if (p.defaultModel) m.model = p.defaultModel;
        }
        m.authMode = p.authMode;
        m.testResult = null;
        render();
      };
    });
    document.querySelectorAll<HTMLElement>("[data-mc-pick-model]").forEach((el) => {
      el.onclick = () => {
        syncMcDraft();
        m.model = el.dataset.mcPickModel || "";
        render();
      };
    });
    document.getElementById("btn-mc-modal-test")?.addEventListener("click", () => {
      syncMcDraft();
      m.testing = true;
      m.testResult = null;
      render();
      void (async () => {
        try {
          const res = await api.testMuseCodeProvider({
            id: m.editingId || undefined,
            baseUrl: m.baseUrl,
            apiKey: m.apiKey,
            authMode: m.authMode,
          });
          if (modal !== m) return;
          m.testResult = res;
          if (res.models.length > 0) {
            m.availableModels = res.models;
            if (!m.model.trim()) m.model = res.models[0];
          }
        } catch (err) {
          if (modal !== m) return;
          m.testResult = {
            ok: false,
            latencyMs: 0,
            statusCode: null,
            models: [],
            message: err instanceof Error ? err.message : String(err),
          };
        } finally {
          m.testing = false;
          if (modal === m) render();
        }
      })();
    });
    document.getElementById("btn-submit-mc-provider")?.addEventListener("click", () => {
      syncMcDraft();
      void runAction(async () => {
        await api.upsertMuseCodeProvider({
          id: m.editingId || undefined,
          name: m.name,
          preset: m.preset,
          baseUrl: m.baseUrl,
          apiKey: m.apiKey,
          model: m.model,
          authMode: m.authMode,
          lastLatencyMs: m.testResult?.ok ? m.testResult.latencyMs : undefined,
          availableModels: m.availableModels,
        });
        await openModal(null);
      }, bi("已保存 Muse Code 供应商", "Saved Muse Code provider"));
    });
  }
}

// Global Native macOS Titlebar Drag, Double-Click Zoom & ⌘\ Sidebar Toggle
function setupNativeWindowInteractions(): void {
  const isInteractiveTarget = (target: EventTarget | null): boolean => {
    const el = target instanceof HTMLElement ? target : null;
    if (!el) return true;
    return Boolean(el.closest("button, a, input, select, textarea, [data-no-drag]"));
  };

  document.addEventListener("mousedown", (e) => {
    if (e.button !== 0 || e.detail > 1) return;
    const el = e.target instanceof HTMLElement ? e.target : null;
    if (!el?.closest("[data-window-drag]")) return;
    if (isInteractiveTarget(el)) return;
    e.preventDefault();
    void api.startWindowDrag();
  });

  document.addEventListener("dblclick", (e) => {
    const el = e.target instanceof HTMLElement ? e.target : null;
    if (!el?.closest("[data-window-drag]")) return;
    if (isInteractiveTarget(el)) return;
    void api.toggleWindowZoom();
  });

  document.addEventListener("pointerdown", (e) => {
    const el = e.target instanceof HTMLElement ? e.target.closest("select") : null;
    if (el && !(el as HTMLSelectElement).disabled) {
      beginSelectInteraction(el.id || "__select");
    } else if (selectMenuOpenId) {
      endSelectInteraction(50);
    }
  }, true);
  document.addEventListener("keydown", (e) => {
    const el = e.target instanceof HTMLElement ? e.target.closest("select") : null;
    if (el && [" ", "Enter", "ArrowDown", "ArrowUp"].includes(e.key)) {
      beginSelectInteraction(el.id || "__select");
    } else if (e.key === "Escape" && selectMenuOpenId) {
      endSelectInteraction(50);
    }
  }, true);
  document.addEventListener("change", (e) => {
    if (e.target instanceof HTMLSelectElement) endSelectInteraction(400);
  }, true);
  document.addEventListener("focusout", (e) => {
    // Ignore a focusout fired by the menu opening itself; a real
    // dismissal/blur happens well after the menu has been open.
    if (e.target instanceof HTMLSelectElement && selectMenuOpenId
        && Date.now() - selectMenuOpenedAtMs > 600) {
      endSelectInteraction(50);
    }
  }, true);
  window.addEventListener("blur", () => endSelectInteraction(0));

  document.addEventListener("compositionstart", () => {
    isImeComposing = true;
  });
  const flushImePendingRender = () => {
    if (!isImeComposing && !pendingRenderAfterIme) return;
    isImeComposing = false;
    if (pendingRenderAfterIme) {
      pendingRenderAfterIme = false;
      window.setTimeout(() => render(), 0);
    }
  };
  document.addEventListener("compositionend", () => {
    // Defer render by one macrotask so WKWebView's post-compositionend `input` event updates drafts first.
    isImeComposing = false;
    if (pendingRenderAfterIme) {
      pendingRenderAfterIme = false;
      window.setTimeout(() => render(), 0);
    }
  });
  document.addEventListener("focusout", flushImePendingRender);
  window.addEventListener("blur", flushImePendingRender);

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && modal && !appLocked) {
      e.preventDefault();
      if (modal.kind === "update" && snapshot?.updateState?.latestVersion) {
        rememberDismissedUpdateVersion(snapshot.updateState.latestVersion);
      }
      void openModal(null);
      return;
    }
    const mod = e.metaKey || e.ctrlKey;
    if (!mod || e.altKey || appLocked) return;
    const k = e.key.toLowerCase();
    if (k === "s" && e.shiftKey && snapshot?.activeSection === "groups" && !modal) {
      e.preventDefault();
      document.getElementById("btn-group-share-img")?.click();
      return;
    }
    if (k === "k") {
      e.preventDefault();
      if (modal?.kind === "command_palette") void openModal(null);
      else void openModal({ kind: "command_palette", query: "" });
      return;
    }
    if (k === "m") {
      e.preventDefault();
      document.getElementById("btn-toggle-mini-mode")?.click();
      return;
    }
    if (e.key === "=" || e.key === "+") {
      e.preventDefault();
      void api.setActiveMuseZoom(0.1).then((r) => showToast(`${bi("页面缩放", "Zoom")}: ${r.zoomPercent}%`));
      return;
    }
    if (e.key === "-") {
      e.preventDefault();
      void api.setActiveMuseZoom(-0.1).then((r) => showToast(`${bi("页面缩放", "Zoom")}: ${r.zoomPercent}%`));
      return;
    }
    if (e.key === "0") {
      e.preventDefault();
      void api.setActiveMuseZoom(0).then((r) => showToast(`${bi("页面缩放", "Zoom")}: ${r.zoomPercent}%`));
      return;
    }
    if (e.key === "\\" || e.key === "|") {
      e.preventDefault();
      if (e.shiftKey) {
        if (isSplitViewActive()) void closeSplitView();
        else void openSplitView();
      } else {
        void toggleSidebar();
      }
      return;
    }
    if (isWinPlatform() && snapshot && snapshot.accounts.length > 0 && !modal) {
      if (e.key >= "1" && e.key <= "9") {
        const idx = Number(e.key) - 1;
        if (idx < snapshot.accounts.length) {
          e.preventDefault();
          void runAction(() => api.selectAccount(snapshot!.accounts[idx].id));
        }
      } else if (e.key === "[" || e.key === "]") {
        const cur = snapshot.accounts.findIndex((a) => a.id === snapshot!.activeAccountId);
        const len = snapshot.accounts.length;
        const nextIdx = e.key === "[" ? (cur <= 0 ? len - 1 : cur - 1) : (cur < 0 ? 0 : (cur + 1) % len);
        e.preventDefault();
        void runAction(() => api.selectAccount(snapshot!.accounts[nextIdx].id));
      }
    }
  });
}

function patchUpdateProgressInPlace(next: ManagerSnapshot): boolean {
  const prevUpd = snapshot?.updateState;
  const nextUpd = next.updateState;
  if (!prevUpd || !nextUpd) return false;
  const bothUpdating =
    prevUpd.status === "downloading" && nextUpd.status === "downloading";
  if (!bothUpdating) return false;
  if (snapshot?.activeSection !== next.activeSection) return false;
  if (snapshot?.notice !== next.notice) return false;

  const pct = Math.round((nextUpd.progress || 0) * 100);
  const bars = document.querySelectorAll<HTMLElement>("[data-upd-progress-bar]");
  if (bars.length === 0) return false;

  bars.forEach((bar) => {
    bar.style.width = `${pct}%`;
  });
  document.querySelectorAll<HTMLElement>("[data-upd-progress-pct]").forEach((el) => {
    el.textContent = `${pct}%`;
  });
  document.querySelectorAll<HTMLElement>("[data-upd-progress-msg]").forEach((el) => {
    el.textContent = nextUpd.message || "正在下载更新包…";
  });
  const updatingLabel = bi("更新中", "Updating");
  const topPill = document.getElementById("btn-open-update-modal");
  if (topPill) topPill.innerHTML = `${ICO.download} ${updatingLabel} ${pct}%`;
  const setBtn = document.getElementById("btn-open-update-modal-settings");
  if (setBtn) setBtn.innerHTML = `${ICO.download} ${updatingLabel} ${pct}%`;
  return true;
}

function patchDownloadProgressInPlace(next: ManagerSnapshot): boolean {
  const prevDls = snapshot?.downloads || [];
  const nextDls = next.downloads || [];
  if (prevDls.length === 0 || prevDls.length !== nextDls.length) return false;
  if (snapshot?.activeSection !== next.activeSection) return false;
  if (snapshot?.notice !== next.notice) return false;
  if (snapshot?.activeAccountId !== next.activeAccountId) return false;
  const sameShape = prevDls.every((d, i) => d.id === nextDls[i].id && d.status === nextDls[i].status);
  if (!sameShape) return false;
  const hasActive = nextDls.some((d) => d.status === "downloading");
  if (!hasActive) return false;

  const summary = summarizeDownloads(nextDls);
  const metaEl = document.querySelector<HTMLElement>("[data-dl-pill-meta]");
  const barEl = document.querySelector<HTMLElement>("[data-dl-pill-bar]");
  if (metaEl) metaEl.textContent = summary.metaText;
  if (barEl) {
    barEl.classList.toggle("indeterminate", !summary.hasKnownTotal);
    barEl.style.width = `${summary.hasKnownTotal ? summary.pct.toFixed(1) : "38"}%`;
  }

  for (const d of nextDls) {
    if (d.status !== "downloading") continue;
    const hasTot = (d.totalBytes || 0) > 0;
    const pct = hasTot ? Math.min(100, Math.round((d.receivedBytes / d.totalBytes) * 100)) : 0;
    const safeDlId = typeof CSS !== "undefined" && CSS.escape ? CSS.escape(d.id) : d.id.replace(/["\\]/g, "\\$&");
    const itemMeta = document.querySelector<HTMLElement>(`[data-dl-item-meta="${safeDlId}"]`);
    if (itemMeta) {
      itemMeta.textContent = hasTot
        ? `${formatDownloadSize(d.receivedBytes)} / ${formatDownloadSize(d.totalBytes)} (${pct}%)`
        : `${formatDownloadSize(d.receivedBytes)} · 下载中…`;
    }
    const itemBar = document.querySelector<HTMLElement>(`[data-dl-item-bar="${safeDlId}"]`);
    if (itemBar) {
      itemBar.classList.toggle("syncing", !hasTot);
      itemBar.style.width = `${hasTot ? pct : 36}%`;
    }
  }
  return Boolean(metaEl || modal?.kind === "downloads");
}

let lastPendingAuthIds = new Set<string>();
let lastPendingChimeAt = 0;

function playPendingAuthChime(): void {
  const now = Date.now();
  if (now - lastPendingChimeAt < 8000) return;
  lastPendingChimeAt = now;
  try {
    const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    const playTone = (freq: number, startOffset: number, dur: number) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = "sine";
      osc.frequency.setValueAtTime(freq, ctx.currentTime + startOffset);
      gain.gain.setValueAtTime(0.001, ctx.currentTime + startOffset);
      gain.gain.exponentialRampToValueAtTime(0.11, ctx.currentTime + startOffset + 0.02);
      gain.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + startOffset + dur);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(ctx.currentTime + startOffset);
      osc.stop(ctx.currentTime + startOffset + dur + 0.02);
    };
    playTone(659.25, 0, 0.14);
    playTone(880, 0.13, 0.18);
    setTimeout(() => {
      ctx.close().catch(() => {});
    }, 500);
  } catch {
    // Ignore audio autoplay restrictions
  }
}

async function init(): Promise<void> {
  setupNativeWindowInteractions();
  window.addEventListener("resize", () => requestAnimationFrame(reportStageLayout));
  api.onSnapshot((next) => {
    const nextPendingIds = new Set(
      (next.accountBotStates || []).filter((b) => b.status === "needs_auth").map((b) => b.accountId)
    );
    let hasNewlyPending = false;
    for (const id of nextPendingIds) {
      if (!lastPendingAuthIds.has(id)) {
        hasNewlyPending = true;
        break;
      }
    }
    lastPendingAuthIds = nextPendingIds;
    if (hasNewlyPending) {
      playPendingAuthChime();
    }

    const prevActiveId = snapshot?.activeAccountId ?? null;
    if (splitSecondaryAccountId) {
      if (!next.accounts.some((a) => a.id === splitSecondaryAccountId)) {
        splitSecondaryAccountId = null;
        splitDualSend = false;
      } else if (splitSecondaryAccountId === next.activeAccountId) {
        splitSecondaryAccountId = prevActiveId && prevActiveId !== next.activeAccountId ? prevActiveId : null;
      }
    }
    document.documentElement.dataset.platform = next.platform || "darwin";
    if (patchUpdateProgressInPlace(next) || patchDownloadProgressInPlace(next)) {
      snapshot = next;
      return;
    }
    const prevSnap = snapshot;
    snapshot = next;
    // Never interrupt an active modal with unrelated background account/quota snapshots
    if (modal && modal.kind !== "update" && modal.kind !== "downloads") {
      if (modal.kind === "relay") {
        const relaySame =
          JSON.stringify(prevSnap?.relayState ?? null) === JSON.stringify(next.relayState ?? null) &&
          JSON.stringify(prevSnap?.settings?.relay ?? null) === JSON.stringify(next.settings?.relay ?? null);
        if (relaySame) return;
      } else {
        return;
      }
    }
    render();
    maybeAutoPromptUpdate(next);
  });
  snapshot = await api.getSnapshot();
  document.documentElement.dataset.platform = snapshot.platform || "darwin";
  render();
  maybeAutoPromptUpdate(snapshot);
}

void init();
