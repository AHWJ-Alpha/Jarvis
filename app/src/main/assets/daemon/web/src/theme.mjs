export const DEFAULT_ACCENT_COLOR = "#b8336a";

export const ACCENT_PRESETS = [
  { id: "magenta", label: "克制品红", hex: "#b8336a" },
  { id: "ocean", label: "晴空蓝", hex: "#2563eb" },
  { id: "sky", label: "天际蓝", hex: "#0284c7" },
  { id: "cyan", label: "冰川青", hex: "#0891b2" },
  { id: "emerald", label: "翡翠绿", hex: "#059669" },
  { id: "amber", label: "琥珀金", hex: "#d97706" },
  { id: "coral", label: "珊瑚红", hex: "#e11d48" },
  { id: "slate", label: "极夜灰", hex: "#475569" }
];

export function normalizeAccentHex(hex, fallback = DEFAULT_ACCENT_COLOR) {
  const raw = String(hex || "").trim().toLowerCase();
  return /^#[0-9a-f]{6}$/.test(raw) ? raw : fallback;
}

function hexToRgb(hex) {
  const clean = normalizeAccentHex(hex).slice(1);
  return [
    parseInt(clean.slice(0, 2), 16),
    parseInt(clean.slice(2, 4), 16),
    parseInt(clean.slice(4, 6), 16)
  ];
}

function rgbToHex([r, g, b]) {
  return `#${[r, g, b].map((v) => Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, "0")).join("")}`;
}

function mixRgb(base, target, ratio) {
  return [
    base[0] + (target[0] - base[0]) * ratio,
    base[1] + (target[1] - base[1]) * ratio,
    base[2] + (target[2] - base[2]) * ratio
  ];
}

export function resolveIsLightTheme(themeMode = "follow") {
  const mode = String(themeMode || "follow").trim().toLowerCase();
  if (mode === "light") return true;
  if (mode === "dark") return false;
  try {
    return Boolean(typeof window !== "undefined" && window.matchMedia?.("(prefers-color-scheme: light)")?.matches);
  } catch {
    return false;
  }
}

export function buildAccentTokens(hex, isLight = false) {
  const normalized = normalizeAccentHex(hex, DEFAULT_ACCENT_COLOR);
  const rgb = hexToRgb(normalized);
  const white = [255, 255, 255];
  const deepSlate = [15, 23, 42];

  const accentRgb = isLight ? rgb : mixRgb(rgb, white, 0.36).map((v) => Math.round(v));
  const lightStopRgb = mixRgb(rgb, white, 0.24).map((v) => Math.round(v));
  const lighterStopRgb = mixRgb(rgb, white, 0.44).map((v) => Math.round(v));
  const darkStopRgb = mixRgb(rgb, deepSlate, 0.22).map((v) => Math.round(v));

  const accent = rgbToHex(accentRgb);
  const lightHex = rgbToHex(lightStopRgb);
  const lighterHex = rgbToHex(lighterStopRgb);
  const darkHex = rgbToHex(darkStopRgb);
  const rgbStr = `${rgb[0]}, ${rgb[1]}, ${rgb[2]}`;
  const lighterRgbStr = `${lighterStopRgb[0]}, ${lighterStopRgb[1]}, ${lighterStopRgb[2]}`;

  return {
    "--accent": accent,
    "--accent-strong": normalized,
    "--accent-rgb": rgbStr,
    "--accent-soft": `rgba(${rgbStr}, ${isLight ? 0.12 : 0.18})`,
    "--aurora-grad": `linear-gradient(135deg, ${lighterHex} 0%, ${normalized} 56%, ${darkHex} 100%)`,
    "--accent-grad": `linear-gradient(135deg, ${lightHex} 0%, ${darkHex} 100%)`,
    "--user-bubble-bg": `linear-gradient(135deg, ${lightHex} 0%, ${darkHex} 100%)`,
    "--user-bubble-shadow": `0 6px 18px rgba(${rgbStr}, 0.28)`,
    "--dock-pill-bg": `linear-gradient(135deg, rgba(${lighterRgbStr}, ${isLight ? 0.16 : 0.22}), rgba(${rgbStr}, ${isLight ? 0.18 : 0.28}))`,
    "--dock-pill-shadow": `inset 0 1px 0 rgba(255, 255, 255, ${isLight ? 0.95 : 0.22}), 0 4px 14px rgba(${rgbStr}, ${isLight ? 0.15 : 0.26})`,
    "--edge-glow-primary": `rgba(${lighterRgbStr}, ${isLight ? 0.18 : 0.22})`,
    "--edge-glow-secondary": `rgba(${rgbStr}, ${isLight ? 0.14 : 0.18})`
  };
}

export function applyAccentColor(hex, themeMode = "follow") {
  if (typeof document === "undefined" || !document.documentElement?.style) return;
  const tokens = buildAccentTokens(hex, resolveIsLightTheme(themeMode));
  for (const [key, value] of Object.entries(tokens)) {
    document.documentElement.style.setProperty(key, value);
  }
}
