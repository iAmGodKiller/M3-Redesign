package app.morphe.extension.maglev.patches.m3nav;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Arrays;
import java.util.List;

import app.southstar21.extension.shared.bar.BarSettings;
import app.southstar21.extension.shared.bar.BooleanSetting;
import app.southstar21.extension.shared.bar.ChoiceSetting;
import app.southstar21.extension.shared.bar.Setting;
import app.southstar21.extension.shared.settings.SystemColors;

/**
 * Maglev-specific settings integrated inside southstar21's PatchesMenu (Bar settings page),
 * plus one-time initial default seeding from Morphe Manager patch options (never overriding
 * choices the user already made inside the app).
 */
final class MaglevSettings {
    private static final String PREF_DEFAULTS_SEEDED = "maglev_defaults_seeded_v1";
    private static final String PREF_EDGE_DEFAULT_OFF = "maglev_edge_default_off_v1";

    static final ChoiceSetting ICON_STYLE = new ChoiceSetting(
            "maglev_icon_style",
            "Icon style",
            "Choose crisp Material 3 Expressive icons or Maglev's original pixel icons.",
            false,
            new String[]{"Material 3 Expressive", "Bold M3 Expressive", "Original Maglev"},
            new int[]{SystemColors.INDIGO, SystemColors.BLUE, 0xFF8E8E93},
            MaglevIcons.STYLE_M3E,
            SystemColors.INDIGO
    ).help("Material 3 Expressive replaces Maglev's pixel tab icons with clean rounded vector icons that stay consistent across tabs.");

    static final BooleanSetting INTEGRATED_ADD_BUTTON = new BooleanSetting(
            "maglev_integrated_add",
            "Detached '+' button beside bar",
            "Integrates Maglev's Add a link button as a matching round detached button beside the bar on Transfers.",
            false,
            true
    ).help("Hides Maglev's square floating + button on Transfers and replaces it with a matching detached round button at the end of the navigation bar.");

    static final BooleanSetting HEADER_BUTTON = new BooleanSetting(
            "maglev_header_button",
            "Settings header button",
            "Shows a Bar settings button in the top-right of Maglev's Settings screen.",
            false,
            true
    ).help("Adds a quick Material 3 Expressive button in the empty top-right corner of Maglev's SETTINGS header to open this menu anytime.");

    static final BooleanSetting LONG_PRESS_MENU = new BooleanSetting(
            "maglev_long_press_menu",
            "Hold tab for settings",
            "Long-pressing the Settings or Transfers tab opens this menu.",
            false,
            true
    );

    static final BooleanSetting RAISE_FAB = new BooleanSetting(
            "maglev_raise_fab",
            "Clear Transfers '+' button",
            "Automatically lifts Maglev's floating + button when the detached bar button is off or has no room.",
            false,
            true
    );

    static List<Setting> all() {
        return Arrays.asList(ICON_STYLE, INTEGRATED_ADD_BUTTON, HEADER_BUTTON, LONG_PRESS_MENU, RAISE_FAB);
    }

    /**
     * Seeds initial defaults from Morphe Manager patch options exactly once on fresh installs.
     * Existing user preferences in-app are always preserved (per Morphe patch guidelines).
     */
    static void seedInitialDefaults(Context context, String initialStyle, String initialExpressiveBar,
                                    String initialColorTheme, String initialIconStyle) {
        SharedPreferences prefs = MaglevApp.INSTANCE.settings(context.getApplicationContext());
        SharedPreferences.Editor ed = null;

        // One-time migration: turn off the dark bottom gradient fade behind the bar so no black bar remains.
        if (!prefs.getBoolean(PREF_EDGE_DEFAULT_OFF, false)) {
            ed = prefs.edit();
            ed.putBoolean(BarSettings.FROSTED_EDGE.key, false);
            ed.putBoolean(PREF_EDGE_DEFAULT_OFF, true);
        }

        if (!prefs.getBoolean(PREF_DEFAULTS_SEEDED, false)) {
            if (ed == null) ed = prefs.edit();
            if (!prefs.contains(BarSettings.ON.key)) {
                ed.putBoolean(BarSettings.ON.key, true);
            }

            // Style: expressive (default), glass, frosted, solid
            if (!prefs.contains(BarSettings.SOLID.key) && !prefs.contains(BarSettings.EXPRESSIVE.key)) {
                if ("glass".equals(initialStyle)) {
                    ed.putBoolean(BarSettings.SOLID.key, false);
                    ed.putBoolean(BarSettings.EXPRESSIVE.key, false);
                    ed.putBoolean(BarSettings.SOUTHSTAR21_STYLE.key, true);
                } else if ("frosted".equals(initialStyle)) {
                    ed.putBoolean(BarSettings.SOLID.key, false);
                    ed.putBoolean(BarSettings.EXPRESSIVE.key, false);
                    ed.putBoolean(BarSettings.SOUTHSTAR21_STYLE.key, false);
                    ed.putInt("liquid_glass_opacity", 92);
                    ed.putInt("liquid_glass_blur_radius", 16);
                    ed.putInt("liquid_glass_refraction", 40);
                    ed.putInt("liquid_glass_vibrancy", 110);
                    ed.putInt("liquid_glass_edge_clarity", 30);
                } else if ("solid".equals(initialStyle)) {
                    ed.putBoolean(BarSettings.SOLID.key, true);
                    ed.putBoolean(BarSettings.EXPRESSIVE.key, false);
                } else {
                    // Default: Material 3 Expressive floating bar
                    ed.putBoolean(BarSettings.SOLID.key, true);
                    ed.putBoolean(BarSettings.EXPRESSIVE.key, true);
                }
            }

            if (!prefs.contains(BarSettings.EXPRESSIVE_BAR.key)) {
                int barIdx = parseIndex(initialExpressiveBar, 0, 4);
                ed.putInt(BarSettings.EXPRESSIVE_BAR.key, barIdx);
            }

            if (!prefs.contains(BarSettings.EXPRESSIVE_COLORS.key)) {
                ed.putInt(BarSettings.EXPRESSIVE_COLORS.key, parseExpressiveColor(initialColorTheme));
            }

            int tintIdx = parseGlassTint(initialColorTheme);
            if (tintIdx > 0 && !prefs.contains("liquid_glass_tint")) {
                ed.putInt("liquid_glass_tint", tintIdx);
            }

            if (!prefs.contains(ICON_STYLE.key)) {
                int idx = "m3e_bold".equals(initialIconStyle) ? MaglevIcons.STYLE_M3E_BOLD
                        : "pixel".equals(initialIconStyle) ? MaglevIcons.STYLE_ORIGINAL
                        : MaglevIcons.STYLE_M3E;
                ed.putInt(ICON_STYLE.key, idx);
            }

            ed.putBoolean(PREF_DEFAULTS_SEEDED, true);
        }

        if (ed != null) ed.apply();
    }

    private static int parseExpressiveColor(String raw) {
        if ("maglev_lime".equals(raw)) return 11;
        if ("maglev_cyan".equals(raw)) return 12;
        if ("maglev_pink".equals(raw)) return 13;
        if ("maglev_mint".equals(raw)) return 14;
        if ("false".equals(raw)) return 1;
        return 0; // Wallpaper (Android 12+)
    }

    private static int parseGlassTint(String raw) {
        if ("maglev_lime".equals(raw)) return 9;
        if ("maglev_cyan".equals(raw)) return 10;
        if ("maglev_pink".equals(raw)) return 11;
        if ("maglev_mint".equals(raw)) return 12;
        return 0;
    }

    private static int parseIndex(String raw, int fallback, int max) {
        if (raw == null) return fallback;
        try {
            return Math.max(0, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private MaglevSettings() {
    }
}
