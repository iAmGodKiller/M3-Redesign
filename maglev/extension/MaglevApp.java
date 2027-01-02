package app.morphe.extension.maglev.patches.m3nav;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.View;

import java.util.Arrays;
import java.util.List;

import app.southstar21.extension.shared.bar.BarApp;
import app.southstar21.extension.shared.bar.BarTab;
import app.southstar21.extension.shared.bar.Setting;
import app.southstar21.extension.shared.menu.MenuApp;
import app.southstar21.extension.shared.settings.ColorMath;

/**
 * Maglev integration adapter for southstar21's FloatingBar, Glass/Expressive garages,
 * and full in-app PatchesMenu.
 */
final class MaglevApp extends BarApp {
    static final MaglevApp INSTANCE = new MaglevApp();
    static final MenuApp MENU = new MenuApp(INSTANCE, "M3-Redesign");

    private static volatile int livePageColor = 0;
    private static volatile Boolean liveDark = null;

    private MaglevApp() {
    }

    static boolean updateThemeFromPageColor(int color) {
        if (Color.alpha(color) < 220) return false;
        boolean dark = ColorMath.luminance(color) < 0.45f;
        boolean changed = livePageColor != color || liveDark == null || liveDark != dark;
        livePageColor = color;
        liveDark = dark;
        return changed;
    }

    @Override
    public String name() {
        return "Maglev";
    }

    @Override
    public char codeLetter() {
        return 'V';
    }

    @Override
    public SharedPreferences settings(Context application) {
        return application.getSharedPreferences("m3redesign_maglev_bar", Context.MODE_PRIVATE);
    }

    @Override
    public SharedPreferences state(Context application) {
        return application.getSharedPreferences("m3redesign_maglev_state", Context.MODE_PRIVATE);
    }

    @Override
    public boolean dark(Context context) {
        Boolean detected = liveDark;
        if (detected != null) return detected;
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night != Configuration.UI_MODE_NIGHT_NO;
    }

    @Override
    public List<BarTab> previewTabs(Activity activity) {
        int iconStyle = MaglevSettings.ICON_STYLE.get();
        if (iconStyle == MaglevIcons.STYLE_ORIGINAL) iconStyle = MaglevIcons.STYLE_M3E;
        return Arrays.asList(
                new BarTab("index", "Transfers", MaglevIcons.forTab("index", iconStyle, null)),
                new BarTab("search", "Search", MaglevIcons.forTab("search", iconStyle, null)),
                new BarTab("browse", "Browser", MaglevIcons.forTab("browse", iconStyle, null)),
                new BarTab("settings", "Settings", MaglevIcons.forTab("settings", iconStyle, null))
        );
    }

    @Override
    public List<Setting> ownBehavior() {
        return MaglevSettings.all();
    }

    @Override
    public int badgeColor(boolean dark) {
        return dark ? 0xFFFF4D79 : 0xFFC71F4B;
    }

    @Override
    public int surface(boolean dark) {
        int page = page(dark);
        if (page != 0) return dark ? ColorMath.mix(page, 0xFFFFFFFF, 0.08f) : ColorMath.mix(page, 0xFF000000, 0.03f);
        return dark ? 0xFF0D1117 : 0xFFF5F5F0;
    }

    @Override
    public int page(boolean dark) {
        int p = livePageColor;
        if (Color.alpha(p) == 255 && (ColorMath.luminance(p) < 0.45f) == dark) return p;
        return dark ? 0xFF05070A : 0xFFF5F5F0;
    }

    @Override
    public boolean isSheet(View view) {
        // React Native Modals render in their own Dialog windows above MainActivity.
        return false;
    }

    @Override
    public void report(String part, Throwable error) {
        MaglevM3NavHelper.recordError("BarKit:" + part, error);
    }
}
