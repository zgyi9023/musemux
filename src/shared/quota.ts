import type { MuseAccountRecord, QuotaDetail } from "./types";

export const AUTO_ROUTE_STICKY_MAX_USED_PCT = 85;
export const AUTO_ROUTE_COOLDOWN_MS = 120_000;

export interface AccountQuotaEval {
  depleted: boolean;
  stickyOk: boolean;
  tier: number;
  effectiveUsedPercent: number;
}

export function isQuotaValueDepleted(val: string | null | undefined): boolean {
  const s = (val || "").trim().toLowerCase();
  if (!s) return false;
  return (
    s.includes("已用尽") ||
    s.includes("耗尽") ||
    s.includes("depleted") ||
    s.includes("out of") ||
    s === "0%" ||
    s === "已使用 100%"
  );
}

export function isQuotaValueLow(val: string | null | undefined): boolean {
  const s = (val || "").trim().toLowerCase();
  if (!s) return false;
  return s.includes("偏低") || s.includes("low");
}

export function isQuotaValueUnlimited(val: string | null | undefined): boolean {
  const s = (val || "").trim().toLowerCase();
  return s.includes("无限") || s.includes("unlimited");
}

export function evaluateAccountQuota(acc: Pick<MuseAccountRecord, "quotaDetail" | "quotaText" | "quotaPercent">): AccountQuotaEval {
  const detail: QuotaDetail | null = acc.quotaDetail ?? null;
  if (detail) {
    const planVal = detail.planValue || "";
    const planUsed = detail.planUsedPercent;
    const extraVal = detail.extraValue || "";
    const extraUsed = detail.extraUsedPercent;

    if (isQuotaValueUnlimited(planVal)) {
      return { depleted: false, stickyOk: true, tier: 0, effectiveUsedPercent: 0 };
    }

    const planDepleted =
      (typeof planUsed === "number" && planUsed >= 100) || isQuotaValueDepleted(planVal);
    const planLow =
      !planDepleted &&
      ((typeof planUsed === "number" && planUsed >= AUTO_ROUTE_STICKY_MAX_USED_PCT) ||
        isQuotaValueLow(planVal));

    const hasExtra = Boolean(detail.extraLabel || detail.extraValue || typeof extraUsed === "number");
    const extraDepleted =
      hasExtra &&
      ((typeof extraUsed === "number" && extraUsed >= 100) || isQuotaValueDepleted(extraVal));
    const extraLow =
      hasExtra &&
      !extraDepleted &&
      ((typeof extraUsed === "number" && extraUsed >= AUTO_ROUTE_STICKY_MAX_USED_PCT) ||
        isQuotaValueLow(extraVal));

    if (planDepleted) {
      if (hasExtra && !extraDepleted) {
        const eff = typeof extraUsed === "number" ? extraUsed : extraLow ? 90 : 35;
        return {
          depleted: false,
          stickyOk: !extraLow,
          tier: extraLow ? 4 : 2,
          effectiveUsedPercent: eff,
        };
      }
      return { depleted: true, stickyOk: false, tier: 9, effectiveUsedPercent: 100 };
    }

    const eff = typeof planUsed === "number" ? planUsed : planLow ? 90 : 40;
    return {
      depleted: false,
      stickyOk: !planLow,
      tier: planLow ? 4 : 1,
      effectiveUsedPercent: eff,
    };
  }

  if (isQuotaValueDepleted(acc.quotaText)) {
    return { depleted: true, stickyOk: false, tier: 9, effectiveUsedPercent: 100 };
  }
  if (typeof acc.quotaPercent === "number" && Number.isFinite(acc.quotaPercent)) {
    const rem = Math.max(0, Math.min(100, Math.round(acc.quotaPercent)));
    const used = 100 - rem;
    if (used >= 100) {
      return { depleted: true, stickyOk: false, tier: 9, effectiveUsedPercent: 100 };
    }
    const low = used >= AUTO_ROUTE_STICKY_MAX_USED_PCT || isQuotaValueLow(acc.quotaText);
    return {
      depleted: false,
      stickyOk: !low,
      tier: low ? 4 : 2,
      effectiveUsedPercent: used,
    };
  }

  // Unknown quota: allow selection behind known healthy accounts
  return { depleted: false, stickyOk: true, tier: 3, effectiveUsedPercent: 50 };
}

export function formatRemainingExpiry(
  expiresAtMs: number | null,
  sessionOnly: boolean,
  nowMs = Date.now()
): { text: string; tone: "ok" | "warn" | "danger" | "muted" } {
  if (sessionOnly) {
    return { text: "会话 Cookie", tone: "muted" };
  }
  if (!expiresAtMs) {
    return { text: "有效期未知", tone: "muted" };
  }
  const diffMs = expiresAtMs - nowMs;
  if (diffMs <= 0) {
    return { text: "Cookie 已过期", tone: "danger" };
  }
  const hours = Math.floor(diffMs / 3600_000);
  if (hours < 24) {
    return { text: `约 ${Math.max(1, hours)} 小时后过期`, tone: "warn" };
  }
  const days = Math.floor(hours / 24);
  if (days <= 3) {
    return { text: `剩余 ${days} 天`, tone: "warn" };
  }
  return { text: `剩余 ${days} 天`, tone: "ok" };
}

export const QUOTA_DEFAULT_AVOID_THRESHOLD_PERCENT = 90;
export const QUOTA_STALE_WARN_MS = 6 * 3600_000;
export const QUOTA_STALE_DANGER_MS = 24 * 3600_000;

/** True when dispatch should avoid this account (nearly exhausted). */
export function shouldAvoidQuota(
  acc: Pick<MuseAccountRecord, "quotaDetail" | "quotaText" | "quotaPercent">,
  thresholdPercent: number
): boolean {
  const ev = evaluateAccountQuota(acc);
  if (ev.depleted) return true;
  const threshold = Math.max(1, Math.min(100, thresholdPercent || QUOTA_DEFAULT_AVOID_THRESHOLD_PERCENT));
  return ev.effectiveUsedPercent >= threshold;
}

export function quotaStaleness(
  lastSyncedAtMs: number | null | undefined,
  nowMs: number
): { level: "fresh" | "stale" | "very_stale" | "unknown"; ageMs: number | null; label: string } {
  if (!lastSyncedAtMs) return { level: "unknown", ageMs: null, label: "额度更新时间未知" };
  const ageMs = Math.max(0, nowMs - lastSyncedAtMs);
  const mins = Math.floor(ageMs / 60_000);
  const label =
    mins < 1 ? "刚刚更新" :
    mins < 60 ? `${mins} 分钟前更新` :
    mins < 24 * 60 ? `${Math.floor(mins / 60)} 小时前更新` :
    `${Math.floor(mins / 1440)} 天前更新`;
  if (ageMs > QUOTA_STALE_DANGER_MS) return { level: "very_stale", ageMs, label: `${label}（数据可能已过期）` };
  if (ageMs > QUOTA_STALE_WARN_MS) return { level: "stale", ageMs, label: `${label}（偏旧）` };
  return { level: "fresh", ageMs, label };
}
