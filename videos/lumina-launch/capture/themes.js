// Mirrors shared/ui/src/commonMain/kotlin/com/lumina/ui/theme/OmarchyWebsiteThemes.kt
// [id, name, dark, background, foreground, accent, surface, raised, muted, border, selection]
window.OMARCHY_THEMES = [
  ["tokyo-night", "Tokyo Night", 1, "#1A1B26", "#C0CAF5", "#9ECE6A", "#1F2230", "#24283B", "#8B93B8", "#414868", "#292E42"],
  ["catppuccin", "Catppuccin", 1, "#1E1E2E", "#CDD6F4", "#89B4FA", "#282839", "#313244", "#9399B2", "#585B70", "#45475A"],
  ["gruvbox", "Gruvbox", 1, "#282828", "#D4BE98", "#7DAEA3", "#32302F", "#3C3836", "#A89984", "#665C54", "#504945"],
  ["matte-black", "Matte Black", 1, "#121212", "#EAEAEA", "#E68E0D", "#181818", "#1E1E1E", "#8A8A8A", "#333333", "#2A2A2A"],
  ["rose-pine", "Rosé Pine", 0, "#FAF4ED", "#575279", "#56949F", "#FFFAF3", "#EDE7E1", "#676284", "#CECACD", "#DFDAD9"],
  ["catppuccin-latte", "Catppuccin Latte", 0, "#EFF1F5", "#4C4F69", "#1E66F5", "#F8F9FB", "#E3E4E8", "#5C5F77", "#ACB0BE", "#CCD0DA"],
  ["ethereal", "Ethereal", 1, "#060B1E", "#FFCEAD", "#7D82D9", "#0C122C", "#131A3A", "#B6A6B2", "#6D7DB6", "#252E56"],
  ["everforest", "Everforest", 1, "#2D353B", "#D3C6AA", "#7FBBB3", "#303A40", "#343F44", "#918F84", "#475258", "#3D484D"],
  ["flexoki-light", "Flexoki Light", 0, "#FFFCF0", "#100F0F", "#205EA6", "#F9F6EA", "#F2EFE4", "#555450", "#B7B5AC", "#CECDC3"],
  ["hackerman", "Hackerman", 1, "#0B0C16", "#DDF7FF", "#82FB9C", "#10121F", "#151828", "#A4B2CA", "#2D3450", "#1F253A"],
  ["kanagawa", "Kanagawa", 1, "#1F1F28", "#DCD7BA", "#DCD7BA", "#202838", "#223249", "#A7A492", "#54546D", "#363646"],
  ["last-horizon", "Last Horizon", 1, "#0C0B0C", "#FAFCFB", "#B59790", "#0C0B0C", "#0C0B0C", "#A9A5A6", "#584E51", "#584E51"],
  ["lumon", "Lumon", 1, "#16242D", "#F2FCFF", "#8BC9EB", "#182836", "#1B2D40", "#A0C1D8", "#304860", "#243D56"],
  ["lupine", "Lupine", 0, "#FAFAFA", "#000000", "#3264EB", "#FFFFFF", "#ECECEC", "#484848", "#9E9E9E", "#D0D0D0"],
  ["miasma", "Miasma", 1, "#171C17", "#E0E2D4", "#BDCD8A", "#181C17", "#22271E", "#A8AB9D", "#454B35", "#333A28"],
  ["nord", "Nord", 1, "#2E3440", "#D8DEE9", "#81A1C1", "#343B49", "#3B4252", "#9FA7B4", "#4C566A", "#434C5E"],
  ["osaka-jade", "Osaka Jade", 1, "#111C18", "#F7E8B2", "#509475", "#1A2A22", "#23372B", "#969978", "#53685B", "#32473B"],
  ["retro-82", "Retro 82", 1, "#05182E", "#F6DCAC", "#FAA968", "#081E37", "#0A2540", "#9AB69B", "#2A6B78", "#134E5A"],
  ["ristretto", "Ristretto", 1, "#2C2525", "#E6D9DB", "#F38D70", "#342A28", "#3D2F2A", "#ACA1A2", "#72696A", "#403E41"],
  ["solitude", "Solitude", 1, "#101315", "#CACCCC", "#798186", "#101315", "#101315", "#8A8D90", "#4B4E55", "#343D41"],
  ["vantablack", "Vantablack", 1, "#000000", "#FFFFFF", "#8D8D8D", "#0D0D0D", "#1A1A1A", "#A8A8A8", "#7A7A7A", "#1A1A1A"],
  ["white", "White", 0, "#FFFFFF", "#000000", "#6E6E6E", "#FFFFFF", "#F5F5F5", "#4A4A4A", "#C0C0C0", "#C0C0C0"],
].map(([id, name, dark, bg, fg, accent, surface, raised, muted, border, selection]) => ({
  id, name, dark: !!dark, bg, fg, accent, surface, raised, muted, border, selection,
}));
