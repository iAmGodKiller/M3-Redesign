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

    static final ChoiceSetting ICON_STYLE = new ChoiceSetting(
            "maglev_icon_style",
            "Icon style",
            "Choose crisp Material 3 Expressive icons or Maglev's original pixel icons.",
            false,
            new String[]{"Material 3 Expressive", "Bold M3 Expressive", "Original Maglev"},
            new int[]{SystemColors.INDIGO, SystemColors.BLUE, 0xFF8E8E93},
            MaglevIcons.STYLE_M3E,
            SystemColors.INDIGO
    ).help("Material 3 Expressive replaces Maglev's pixel tab icons with rounded, dual-state vector icons (outlined unselected, filled when open).");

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
            "Automatically lifts Maglev's floating + button above taller bar styles.",
            false,
            true
    );

    static List<Setting> all() {
        return Arrays.asList(ICON_STYLE, HEADER_BUTTON, LONG_PRESS_MENU, RAISE_FAB);
    }

    /**
     * Seeds initial defaults from Morphe Manager patch options exactly once on fresh installs.
     * Existing user preferences in-app are always preserved (per Morphe patch guidelines).
     */
    static void seedInitialDefaults(Context context, String initialStyle, String initialExpressiveBar,
                                    boolean dynamicColor, String initialIconStyle) {
        SharedPreferences prefs = MaglevApp.INSTANCE.settings(context.getApplicationContext());
        if (prefs.getBoolean(PREF_DEFAULTS_SEEDED, false)) return;

        SharedPreferences.Editor ed = prefs.edit();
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
            // Index 0 = Wallpaper (Android 12+ Material You), Index 1 = Green (lime-adjacent default on older Android)
            ed.putInt(BarSettings.EXPRESSIVE_COLORS.key, dynamicColor ? 0 : 1);
        }

        if (!prefs.contains(ICON_STYLE.key)) {
            int idx = "m3e_bold".equals(initialIconStyle) ? MaglevIcons.STYLE_M3E_BOLD
                    : "pixel".equals(initialIconStyle) ? MaglevIcons.STYLE_ORIGINAL
                    : MaglevIcons.STYLE_M3E;
            ed.putInt(ICON_STYLE.key, idx);
        }

        ed.putBoolean(PREF_DEFAULTS_SEEDED, true);
        ed.apply();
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
