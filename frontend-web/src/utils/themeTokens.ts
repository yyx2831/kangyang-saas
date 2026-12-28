import type { BrandCssVars, BrandPackage } from '../api/types'

/**
 * 品牌包 → CSS 变量 / dataset（T1.3 注入器的核心）。
 *
 * 铁律：**色阶全部来自服务端** `pkg.colors`，这里只做「枚举 → CSS 值」的映射，
 * 前端不再算一遍色阶——同一口径只有一处实现（服务端 `BrandService`）。
 * 下面的 WCAG 镜像算法只给平台配置页做实时提示与交叉验证，**不用于裁决下发色**。
 */

/** WCAG 相对亮度（前端镜像，仅用于配置页实时预览；唯一裁决是服务端 BrandValidation） */
function luminance(hex: string): number {
  const c = hex.replace('#', '')
  const rgb = [0, 2, 4].map((i) => parseInt(c.slice(i, i + 2), 16) / 255)
  const lin = rgb.map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
  return 0.2126 * lin[0] + 0.7152 * lin[1] + 0.0722 * lin[2]
}

/** 两个颜色的对比度比值（顺序无关） */
export function contrastRatio(a: string, b: string): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x)
  return (hi + 0.05) / (lo + 0.05)
}

const RADIUS = { SMALL: '4px', MEDIUM: '10px', LARGE: '18px' }
const DENSITY = { COMPACT: '12px', COMFORT: '18px', LOOSE: '26px' }
const FONT_SCALE = { NORMAL: '15px', LARGE: '17px', XLARGE: '19px' }
const FONT_STACK = {
  SYSTEM: "'PingFang SC', 'Microsoft YaHei', 'Segoe UI', system-ui, sans-serif",
  SERIF: "'Songti SC', 'SimSun', Georgia, serif",
  ROUNDED: "'PingFang SC', 'Microsoft YaHei', system-ui, sans-serif",
}
const SHADOW = {
  FLAT: 'none',
  SOFT: '0 1px 2px rgba(31,39,51,.06), 0 8px 30px rgba(31,39,51,.10)',
  GLASS: '0 8px 32px rgba(31,39,51,.18)',
}

/** 暗色判定：`AUTO` 跟随系统；这是呈现层选择，不是色阶派生。 */
function resolveDark(v: BrandCssVars): boolean {
  const mode = v.darkMode ?? 'AUTO'
  if (mode === 'DARK') return true
  if (mode === 'LIGHT') return false
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false
}

/**
 * 品牌包 → `:root` 变量字典。
 *
 * Element Plus 桥接给**全套**变量（不只 `--el-color-primary`）：项目已有 3 处在读
 * `--el-color-primary-light-7/-9`，缺了它们自绘元素不会跟着换肤。
 */
export function toCssVars(pkg: BrandPackage): Record<string, string> {
  const c = pkg.colors
  const v = pkg.cssVars
  const dark = resolveDark(v)
  const surface = dark
    ? { bg: '#14181f', card: '#1c2230', ink: '#e6e9ef', muted: '#9aa4b2', line: '#2a313c' }
    : { bg: '#f5f7fa', card: '#ffffff', ink: '#1f2733', muted: '#6b7785', line: '#e4e7ed' }
  const radius = RADIUS[v.radius ?? 'MEDIUM']
  const fontSize = FONT_SCALE[v.fontScale ?? 'NORMAL']
  const fontFamily = FONT_STACK[v.fontFamily ?? 'SYSTEM']

  const out: Record<string, string> = {
    // ── 自绘语义层（替换 main.css 原有 4 个变量）──
    '--ky-brand': c.primary,
    '--ky-brand-on': c.onPrimary,
    '--ky-bg': surface.bg,
    '--ky-card': surface.card,
    '--ky-ink': surface.ink,
    '--ky-muted': surface.muted,
    '--ky-line': surface.line,
    '--ky-radius': radius,
    '--ky-space': DENSITY[v.density ?? 'COMFORT'],
    '--ky-font-size': fontSize,
    '--ky-font-family': fontFamily,
    '--ky-shadow': SHADOW[v.shadow ?? 'SOFT'],

    // ── Element Plus 2.x 桥接（缺了这组，改主色只有自绘元素变色）──
    '--el-color-primary': c.primary,
    '--el-color-primary-light-3': c.light3,
    '--el-color-primary-light-5': c.light5,
    '--el-color-primary-light-7': c.light7,
    '--el-color-primary-light-8': c.light8,
    '--el-color-primary-light-9': c.light9,
    '--el-color-primary-dark-2': c.dark2,
    '--el-border-radius-base': radius,
    '--el-font-size-base': fontSize,
    '--el-font-family': fontFamily,
  }
  for (const [key, val] of Object.entries(c.semantic ?? {})) {
    out[`--el-color-${key}`] = val
  }
  return out
}

/** dataset 供 CSS 选择器用（暗色 / 动效降级 / 长辈模式都从这里派生）。 */
export function toDataset(pkg: BrandPackage): Record<string, string> {
  const v = pkg.cssVars
  const reduced = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false
  const motion = v.motion ?? 'FULL'
  return {
    theme: resolveDark(v) ? 'dark' : 'light',
    density: (v.density ?? 'COMFORT').toLowerCase(),
    fontScale: (v.fontScale ?? 'NORMAL').toLowerCase(),
    // 与 prefers-reduced-motion 取严：用户系统要求减少动效时一律 off
    motion: reduced || motion === 'OFF' ? 'off' : motion === 'REDUCED' ? 'reduced' : 'full',
    glass: String(!!v.glass),
    loginLayout: (v.loginLayout ?? 'SPLIT').toLowerCase(),
    sidebarStyle: (v.sidebarStyle ?? 'SOLID').toLowerCase(),
  }
}
