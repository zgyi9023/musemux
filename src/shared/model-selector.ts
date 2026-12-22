/**
 * P1 model selector resolution (pure logic).
 * Muse protocol has no model field (verified in sidecar source), so
 * Muse accounts always resolve to the default model, never faked.
 */
export const MUSE_DEFAULT_MODEL_LABEL = "默认模型";

export function resolveEffectiveModel(opts: {
  kind: "muse" | "api" | "cli";
  chosen?: string | null;
  configModel?: string | null;
  cliArgs?: string[];
}): { model: string; selectable: boolean; note: string } {
  const chosen = (opts.chosen || "").trim();
  const config = (opts.configModel || "").trim();
  if (opts.kind === "muse") {
    return {
      model: MUSE_DEFAULT_MODEL_LABEL,
      selectable: false,
      note: "协议通道不支持指定模型",
    };
  }
  if (opts.kind === "api") {
    return { model: chosen || config, selectable: true, note: "" };
  }
  const hasPlaceholder = (opts.cliArgs || []).some((a) => a.includes("{model}"));
  if (!hasPlaceholder) {
    return {
      model: config || "CLI 配置模型",
      selectable: false,
      note: "CLI 参数无 {model} 占位，实际模型为配置值",
    };
  }
  return { model: chosen || config, selectable: true, note: "" };
}

export function parseModelsResponse(json: unknown): string[] {
  const data = (json as { data?: unknown })?.data;
  if (!Array.isArray(data)) return [];
  const ids = data
    .map((d) => (d as { id?: unknown })?.id)
    .filter((id): id is string => typeof id === "string" && id.length > 0);
  return [...new Set(ids)].sort();
}

export function modelsEndpoint(baseUrl: string): string {
  const clean = baseUrl.trim().replace(/\/+$/, "");
  if (clean.endsWith("/chat/completions")) {
    return clean.slice(0, -"/chat/completions".length) + "/models";
  }
  if (clean.endsWith("/models")) return clean;
  return clean + "/models";
}
