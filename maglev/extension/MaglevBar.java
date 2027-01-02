package app.morphe.extension.maglev.patches.m3nav;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.southstar21.extension.shared.bar.BarTab;

/**
 * Discovers Maglev's React Native bottom tab bar, tabs, badges, active selection,
 * theme color, SETTINGS header anchor, and Transfers '+' FAB from the live view hierarchy
 * without mutating Fabric/Yoga children or touching Hermes bytecode.
 */
final class MaglevBar {
    private static final int MIN_BAR_HEIGHT_DP = 44;
    private static final int MAX_BAR_HEIGHT_DP = 148;
    private static final int BOTTOM_SNAP_TOLERANCE_DP = 32;

    private static final Pattern COUNT_BADGE = Pattern.compile(",\\s*(\\d+)\\s+new\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOT_BADGE = Pattern.compile(",\\s*new\\s+reply\\b", Pattern.CASE_INSENSITIVE);

    private static final Map<String, String> TAB_LABELS = new LinkedHashMap<>();

    static {
        TAB_LABELS.put("transfers", "Transfers");
        TAB_LABELS.put("search", "Search");
        TAB_LABELS.put("browser", "Browser");
        TAB_LABELS.put("settings", "Settings");
        TAB_LABELS.put("assistant", "Assistant");
        TAB_LABELS.put("feeds", "Feeds");
    }

    static final class TabInfo {
        final String id;
        final String label;
        final View view;
        final boolean selected;
        final int badge;

        TabInfo(String id, String label, View view, boolean selected, int badge) {
            this.id = id;
            this.label = label;
            this.view = view;
            this.selected = selected;
            this.badge = badge;
        }
    }

    static final class FoundBar {
        final ViewGroup outer;
        final ViewGroup row;
        final List<TabInfo> tabs;

        FoundBar(ViewGroup outer, ViewGroup row, List<TabInfo> tabs) {
            this.outer = outer;
            this.row = row;
            this.tabs = tabs;
        }
    }

    static FoundBar find(Activity activity, View root) {
        if (root == null) return null;
        int screenW = root.getWidth();
        int screenH = root.getHeight();
        if (screenW <= 0 || screenH <= 0) return null;

        float density = activity.getResources().getDisplayMetrics().density;
        int minH = Math.round(MIN_BAR_HEIGHT_DP * density);
        int maxH = Math.round(MAX_BAR_HEIGHT_DP * density);
        int bottomTol = Math.round(BOTTOM_SNAP_TOLERANCE_DP * density);
        int[] loc = new int[2];

        return search(root, screenW, screenH, minH, maxH, bottomTol, density, loc, 0);
    }

    private static FoundBar search(View node, int screenW, int screenH, int minH, int maxH,
                                   int bottomTol, float density, int[] loc, int depth) {
        if (!(node instanceof ViewGroup) || node.getVisibility() != View.VISIBLE || depth > 22) return null;
        ViewGroup vg = (ViewGroup) node;
        for (int i = vg.getChildCount() - 1; i >= 0; i--) {
            FoundBar deeper = search(vg.getChildAt(i), screenW, screenH, minH, maxH, bottomTol, density, loc, depth + 1);
            if (deeper != null) return deeper;
        }

        int count = vg.getChildCount();
        if (count < 2 || count > 6) return null;
        int w = vg.getWidth(), h = vg.getHeight();
        if (w < screenW * 0.78f || h < minH || h > maxH) return null;

        vg.getLocationOnScreen(loc);
        if (loc[1] + h < screenH - bottomTol) return null;

        List<TabInfo> tabs = new ArrayList<>();
        int known = 0;
        for (int i = 0; i < count; i++) {
            View child = vg.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child.getWidth() <= 0) continue;
            TabInfo info = parseTab(child, i);
            if (info != null) {
                tabs.add(info);
                if (TAB_LABELS.containsKey(info.id.equals("index") ? "transfers" : info.id.equals("browse") ? "browser" : info.id)) {
                    known++;
                }
            }
        }

        if (tabs.size() < 2 || known < 2 || !isHorizontalRow(tabs)) return null;

        // Walk up one level if there's an outer bar wrapper holding the system nav bottom inset padding.
        ViewGroup outer = vg;
        ViewParent p = vg.getParent();
        if (p instanceof ViewGroup) {
            ViewGroup pg = (ViewGroup) p;
            int maxOuterH = maxH + Math.round(56f * density);
            if (pg.getWidth() >= screenW * 0.85f && pg.getHeight() >= minH && pg.getHeight() <= maxOuterH) {
                outer = pg;
            }
        }
        return new FoundBar(outer, vg, tabs);
    }

    private static TabInfo parseTab(View view, int index) {
        CharSequence desc = view.getContentDescription();
        if (desc == null) return null;
        String raw = desc.toString().trim();
        if (raw.isEmpty()) return null;

        String lower = raw.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : TAB_LABELS.entrySet()) {
            String key = entry.getKey();
            if (lower.equals(key) || lower.startsWith(key + ",")) {
                String id = canonicalId(key);
                int badge = parseBadge(raw);
                return new TabInfo(id, entry.getValue(), view, view.isSelected(), badge);
            }
        }
        return new TabInfo("tab" + index, raw.split(",", 2)[0].trim(), view, view.isSelected(), parseBadge(raw));
    }

    private static String canonicalId(String lowerName) {
        if ("transfers".equals(lowerName)) return "index";
        if ("browser".equals(lowerName)) return "browse";
        return lowerName;
    }

    private static int parseBadge(String desc) {
        Matcher m = COUNT_BADGE.matcher(desc);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                return BarTab.DOT;
            }
        }
        if (DOT_BADGE.matcher(desc).find()) return BarTab.DOT;
        return 0;
    }

    private static boolean isHorizontalRow(List<TabInfo> tabs) {
        int prevCenter = -1;
        int firstTop = -1;
        for (TabInfo t : tabs) {
            View c = t.view;
            int center = c.getLeft() + c.getWidth() / 2;
            if (prevCenter >= 0 && center <= prevCenter) return false;
            prevCenter = center;
            if (firstTop < 0) firstTop = c.getTop();
            else if (Math.abs(c.getTop() - firstTop) > Math.max(18, c.getHeight() / 2)) return false;
        }
        return true;
    }

    /** Reads the opaque background color from the stock tab bar or its parent containers. */
    static int findPageColor(View start) {
        View cur = start;
        int hops = 0;
        while (cur != null && hops < 8) {
            Drawable bg = cur.getBackground();
            if (bg instanceof ColorDrawable) {
                int c = ((ColorDrawable) bg).getColor();
                if (Color.alpha(c) >= 240) return c;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
            hops++;
        }
        return 0;
    }

    /** Locates Maglev's top "SETTINGS" header TextView when the root Settings tab is on screen. */
    static TextView findSettingsHeader(View root, float density) {
        int maxTop = Math.round(145f * density);
        int[] loc = new int[2];
        // Abort if a pushed stack screen ("Go back" button) is visible near the top.
        if (hasVisibleBackButton(root, maxTop, loc, 0)) return null;
        return findHeaderText(root, "SETTINGS", maxTop, loc, 0);
    }

    private static boolean hasVisibleBackButton(View node, int maxTop, int[] loc, int depth) {
        if (node == null || node.getVisibility() != View.VISIBLE || depth > 18) return false;
        CharSequence desc = node.getContentDescription();
        if (desc != null && "go back".equals(desc.toString().trim().toLowerCase(Locale.ROOT))) {
            node.getLocationOnScreen(loc);
            if (loc[1] >= 0 && loc[1] < maxTop && node.getWidth() > 0) return true;
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasVisibleBackButton(vg.getChildAt(i), maxTop, loc, depth + 1)) return true;
            }
        }
        return false;
    }

    private static TextView findHeaderText(View node, String target, int maxTop, int[] loc, int depth) {
        if (node == null || node.getVisibility() != View.VISIBLE || depth > 20) return null;
        if (node instanceof TextView) {
            TextView tv = (TextView) node;
            CharSequence text = tv.getText();
            if (text != null && target.equals(text.toString().trim())) {
                tv.getLocationOnScreen(loc);
                if (loc[1] >= 0 && loc[1] < maxTop && tv.getWidth() > 0 && tv.getHeight() > 0) {
                    return tv;
                }
            }
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                TextView found = findHeaderText(vg.getChildAt(i), target, maxTop, loc, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Finds Maglev's Transfers '+' FloatingActionButton wrapper so we can lift it above taller bars. */
    static View findAddFab(View root, int screenH, int[] loc, int depth) {
        if (root == null || root.getVisibility() != View.VISIBLE || depth > 22) return null;
        CharSequence desc = root.getContentDescription();
        if (desc != null && "add a link or torrent".equals(desc.toString().trim().toLowerCase(Locale.ROOT))) {
            root.getLocationOnScreen(loc);
            if (loc[1] > screenH * 0.45f && root.getHeight() > 0) return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View found = findAddFab(vg.getChildAt(i), screenH, loc, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private MaglevBar() {
    }
}
