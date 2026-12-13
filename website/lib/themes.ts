// Mirrors shared/ui/src/commonMain/kotlin/com/lumina/ui/theme/OmarchyWebsiteThemes.kt,
// the palettes the Lumina app ships. Keep both in sync.

export type OmarchyTheme = {
  id: string
  name: string
  dark: boolean
  background: string
  foreground: string
  accent: string
  surface: string
  raised: string
  muted: string
  border: string
  selection: string
}

type Row = [string, string, boolean, string, string, string, string, string, string, string, string]

const rows: Row[] = [
  ["tokyo-night", "Tokyo Night", true, "#1A1B26", "#C0CAF5", "#9ECE6A", "#1F2230", "#24283B", "#8B93B8", "#414868", "#292E42"],
  ["catppuccin", "Catppuccin", true, "#1E1E2E", "#CDD6F4", "#89B4FA", "#282839", "#313244", "#9399B2", "#585B70", "#45475A"],
  ["gruvbox", "Gruvbox", true, "#282828", "#D4BE98", "#7DAEA3", "#32302F", "#3C3836", "#A89984", "#665C54", "#504945"],
  ["matte-black", "Matte Black", true, "#121212", "#EAEAEA", "#E68E0D", "#181818", "#1E1E1E", "#8A8A8A", "#333333", "#2A2A2A"],
  ["rose-pine", "Rosé Pine", false, "#FAF4ED", "#575279", "#56949F", "#FFFAF3", "#EDE7E1", "#676284", "#CECACD", "#DFDAD9"],
  ["catppuccin-latte", "Catppuccin Latte", false, "#EFF1F5", "#4C4F69", "#1E66F5", "#F8F9FB", "#E3E4E8", "#5C5F77", "#ACB0BE", "#CCD0DA"],
  ["ethereal", "Ethereal", true, "#060B1E", "#FFCEAD", "#7D82D9", "#0C122C", "#131A3A", "#B6A6B2", "#6D7DB6", "#252E56"],
  ["everforest", "Everforest", true, "#2D353B", "#D3C6AA", "#7FBBB3", "#303A40", "#343F44", "#918F84", "#475258", "#3D484D"],
  ["flexoki-light", "Flexoki Light", false, "#FFFCF0", "#100F0F", "#205EA6", "#F9F6EA", "#F2EFE4", "#555450", "#B7B5AC", "#CECDC3"],
  ["hackerman", "Hackerman", true, "#0B0C16", "#DDF7FF", "#82FB9C", "#10121F", "#151828", "#A4B2CA", "#2D3450", "#1F253A"],
  ["kanagawa", "Kanagawa", true, "#1F1F28", "#DCD7BA", "#DCD7BA", "#202838", "#223249", "#A7A492", "#54546D", "#363646"],
  ["last-horizon", "Last Horizon", true, "#0C0B0C", "#FAFCFB", "#B59790", "#0C0B0C", "#0C0B0C", "#A9A5A6", "#584E51", "#584E51"],
  ["lumon", "Lumon", true, "#16242D", "#F2FCFF", "#8BC9EB", "#182836", "#1B2D40", "#A0C1D8", "#304860", "#243D56"],
  ["lupine", "Lupine", false, "#FAFAFA", "#000000", "#3264EB", "#FFFFFF", "#ECECEC", "#484848", "#9E9E9E", "#D0D0D0"],
  ["miasma", "Miasma", true, "#171C17", "#E0E2D4", "#BDCD8A", "#181C17", "#22271E", "#A8AB9D", "#454B35", "#333A28"],
  ["nord", "Nord", true, "#2E3440", "#D8DEE9", "#81A1C1", "#343B49", "#3B4252", "#9FA7B4", "#4C566A", "#434C5E"],
  ["osaka-jade", "Osaka Jade", true, "#111C18", "#F7E8B2", "#509475", "#1A2A22", "#23372B", "#969978", "#53685B", "#32473B"],
  ["retro-82", "Retro 82", true, "#05182E", "#F6DCAC", "#FAA968", "#081E37", "#0A2540", "#9AB69B", "#2A6B78", "#134E5A"],
  ["ristretto", "Ristretto", true, "#2C2525", "#E6D9DB", "#F38D70", "#342A28", "#3D2F2A", "#ACA1A2", "#72696A", "#403E41"],
  ["solitude", "Solitude", true, "#101315", "#CACCCC", "#798186", "#101315", "#101315", "#8A8D90", "#4B4E55", "#343D41"],
  ["vantablack", "Vantablack", true, "#000000", "#FFFFFF", "#8D8D8D", "#0D0D0D", "#1A1A1A", "#A8A8A8", "#7A7A7A", "#1A1A1A"],
  ["white", "White", false, "#FFFFFF", "#000000", "#6E6E6E", "#FFFFFF", "#F5F5F5", "#4A4A4A", "#C0C0C0", "#C0C0C0"],
]

export const themes: OmarchyTheme[] = rows.map(
  ([id, name, dark, background, foreground, accent, surface, raised, muted, border, selection]) => ({
    id,
    name,
    dark,
    background,
    foreground,
    accent,
    surface,
    raised,
    muted,
    border,
    selection,
  }),
)

export const themesByName = [...themes].sort((a, b) => a.name.localeCompare(b.name, "en"))

export const defaultThemeId = "tokyo-night"

export function themeById(id: string | undefined): OmarchyTheme {
  return themes.find((theme) => theme.id === id) ?? themes[0]
}

/** WCAG relative luminance of a #rrggbb color. */
function luminance(hex: string): number {
  const channel = (offset: number) => {
    const value = parseInt(hex.slice(offset, offset + 2), 16) / 255
    return value <= 0.03928 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4
  }
  return 0.2126 * channel(1) + 0.7152 * channel(3) + 0.0722 * channel(5)
}

function contrast(a: string, b: string): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x)
  return (hi + 0.05) / (lo + 0.05)
}

/** Text on an accent fill: whichever of black and white reads better, as the app does. */
export function inkOn(color: string): string {
  return contrast("#000000", color) >= contrast("#FFFFFF", color) ? "#000000" : "#FFFFFF"
}

/** CSS custom properties for every theme, keyed by `data-theme`, mapped onto shadcn's tokens. */
export function themeStylesheet(): string {
  return themes
    .map((t) => {
      const ink = inkOn(t.accent)
      return `html[data-theme="${t.id}"]{color-scheme:${t.dark ? "dark" : "light"};--shade:${t.dark ? "black" : "white"};--light:${t.dark ? "white" : "black"};--background:${t.background};--foreground:${t.foreground};--card:${t.surface};--card-foreground:${t.foreground};--popover:${t.raised};--popover-foreground:${t.foreground};--primary:${t.accent};--primary-foreground:${ink};--secondary:${t.raised};--secondary-foreground:${t.foreground};--muted:${t.surface};--muted-foreground:${t.muted};--accent:${t.selection};--accent-foreground:${t.foreground};--border:${t.border};--input:${t.border};--ring:${t.accent};--selection:${t.selection};}html[data-theme="${t.id}"] .shiki code span{color:var(--shiki-${t.dark ? "dark" : "light"});font-style:var(--shiki-${t.dark ? "dark" : "light"}-font-style);}`
    })
    .join("\n")
}
