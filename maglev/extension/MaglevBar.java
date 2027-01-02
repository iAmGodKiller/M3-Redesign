package app.morphe.extension.maglev.patches.m3nav;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowInsets;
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
 *
 * Matches expo-router's actual BottomTabBar -> View(tablist) -> View(BottomTabItem wrapper) -> Pressable(TabButton)
 * hierarchy, accounting for insets.bottom padding on the outer Animated.View (e.g. 48dp on 3-button nav).
 */
final class MaglevBar {
    private static final int MIN_BAR_HEIGHT_DP = 40;
    private static final int MAX_BAR_HEIGHT_DP = 148;
    private static final int BOTTOM_EXTRA_TOLERANCE_DP = 40;
    private static final int MAX_TREE_DEPTH = 48;
    private static final int MAX_TAB_DESCEND_DEPTH = 4;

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
        int bottomInset = getBottomInset(root, density);
        // Inner tablist ends at screenH - insets.bottom; allow generous slack for 3-button nav & rounding.
        int bottomTol = bottomInset + Math.round(BOTTOM_EXTRA_TOLERANCE_DP * density);
        int[] rootLoc = new int[2];
        root.getLocationInWindow(rootLoc);
        int rootBottom = rootLoc[1] + screenH;
        int[] loc = new int[2];

        return search(root, screenW, rootBottom, minH, maxH, bottomInset, bottomTol, density, loc, 0);
    }

    @SuppressWarnings("deprecation")
    private static int getBottomInset(View root, float density) {
        try {
            WindowInsets insets = root.getRootWindowInsets();
            if (insets != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    return insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                }
                return insets.getSystemWindowInsetBottom();
            }
        } catch (Throwable ignored) {
        }
        return Math.round(56f * density);
    }

    private static FoundBar search(View node, int screenW, int rootBottom, int minH, int maxH,
                                   int bottomInset, int bottomTol, float density, int[] loc, int depth) {
        if (!(node instanceof ViewGroup) || node.getVisibility() != View.VISIBLE || depth > MAX_TREE_DEPTH) {
            return null;
        }
        ViewGroup vg = (ViewGroup) node;
        for (int i = vg.getChildCount() - 1; i >= 0; i--) {
            FoundBar deeper = search(vg.getChildAt(i), screenW, rootBottom, minH, maxH, bottomInset, bottomTol, density, loc, depth + 1);
            if (deeper != null) return deeper;
        }

        int count = vg.getChildCount();
        if (count < 2 || count > 6) return null;
        int w = vg.getWidth(), h = vg.getHeight();
        if (w < screenW * 0.78f || h < minH || h > maxH) return null;

        vg.getLocationInWindow(loc);
        if (loc[1] + h < rootBottom - bottomTol) return null;

        List<TabInfo> tabs = new ArrayList<>();
        int known = 0;
        for (int i = 0; i < count; i++) {
            View slot = vg.getChildAt(i);
            if (slot.getVisibility() != View.VISIBLE || slot.getWidth() <= 0) continue;
            // expo-router wraps each TabButton Pressable inside a BottomTabItem View with no contentDescription.
            TabInfo info = parseTabSlot(slot, i, 0);
            if (info != null) {
                tabs.add(info);
                if (isKnownTabId(info.id)) {
                    known++;
                }
            }
        }

        if (tabs.size() < 2 || known < 2 || !isHorizontalRow(tabs, loc)) return null;

        // Walk up to the outer Animated.View bar wrapper that carries backgroundColor and paddingBottom=insets.bottom.
        ViewGroup outer = vg;
        int maxOuterH = maxH + bottomInset + Math.round(48f * density);
        ViewParent p = vg.getParent();
        for (int hop = 0; hop < 2 && p instanceof ViewGroup; hop++) {
            ViewGroup pg = (ViewGroup) p;
            if (pg.getWidth() >= screenW * 0.85f && pg.getHeight() >= minH && pg.getHeight() <= maxOuterH) {
                outer = pg;
                p = pg.getParent();
            } else {
                break;
            }
        }
        return new FoundBar(outer, vg, tabs);
    }

    private static boolean isKnownTabId(String id) {
        return "index".equals(id) || "search".equals(id) || "browse".equals(id)
                || "settings".equals(id) || "assistant".equals(id) || "feeds".equals(id);
    }

    private static TabInfo parseTabSlot(View view, int index, int depth) {
        if (view == null || view.getVisibility() != View.VISIBLE || depth > MAX_TAB_DESCEND_DEPTH) {
            return null;
        }
        TabInfo direct = parseTabView(view, index);
        if (direct != null && isKnownTabId(direct.id)) {
            return direct;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            TabInfo fallback = direct;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TabInfo found = parseTabSlot(vg.getChildAt(i), index, depth + 1);
                if (found != null) {
                    if (isKnownTabId(found.id)) return found;
                    if (fallback == null) fallback = found;
                }
            }
            return fallback;
        }
        return direct;
    }

    private static TabInfo parseTabView(View view, int index) {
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

    private static boolean isHorizontalRow(List<TabInfo> tabs, int[] loc) {
        int prevCenter = Integer.MIN_VALUE;
        int firstCenterY = Integer.MIN_VALUE;
        for (TabInfo t : tabs) {
            View c = t.view;
            // Use window coordinates: each Pressable's getLeft() is 0 relative to its BottomTabItem wrapper!
            c.getLocationInWindow(loc);
            int centerX = loc[0] + c.getWidth() / 2;
            int centerY = loc[1] + c.getHeight() / 2;
            if (prevCenter != Integer.MIN_VALUE && centerX <= prevCenter) return false;
            prevCenter = centerX;
            if (firstCenterY == Integer.MIN_VALUE) firstCenterY = centerY;
            else if (Math.abs(centerY - firstCenterY) > Math.max(24, c.getHeight() / 2)) return false;
        }
        return true;
    }

    /** Reads the opaque background color from the stock tab bar or its parent containers. */
    static int findPageColor(View start) {
        View cur = start;
        int hops = 0;
        while (cur != null && hops < 10) {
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
        if (root == null) return null;
        int maxTop = Math.round(200f * density);
        int[] rootLoc = new int[2];
        root.getLocationInWindow(rootLoc);
        int[] loc = new int[2];
        return findHeaderText(root, "SETTINGS", rootLoc[1], maxTop, loc, 0);
    }

    private static boolean headerHasBackButton(View header) {
        ViewParent parent = header.getParent();
        if (!(parent instanceof ViewGroup)) return false;
        return containsBackButton((ViewGroup) parent, 0);
    }

    private static boolean containsBackButton(View node, int depth) {
        if (node == null || node.getVisibility() != View.VISIBLE || depth > 4) return false;
        CharSequence desc = node.getContentDescription();
        if (desc != null && "go back".equals(desc.toString().trim().toLowerCase(Locale.ROOT))) {
            return node.getWidth() > 0;
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsBackButton(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static TextView findHeaderText(View node, String target, int rootTop, int maxTop, int[] loc, int depth) {
        if (node == null || node.getVisibility() != View.VISIBLE || depth > MAX_TREE_DEPTH) return null;
        if (node instanceof TextView) {
            TextView tv = (TextView) node;
            CharSequence text = tv.getText();
            if (text != null && target.equalsIgnoreCase(text.toString().trim()) && tv.isShown()) {
                tv.getLocationInWindow(loc);
                int relTop = loc[1] - rootTop;
                if (relTop >= 0 && relTop < maxTop && tv.getWidth() > 0 && tv.getHeight() > 0
                        && !headerHasBackButton(tv)) {
                    return tv;
                }
            }
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                TextView found = findHeaderText(vg.getChildAt(i), target, rootTop, maxTop, loc, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Finds Maglev's Transfers '+' FloatingActionButton wrapper so we can lift it above taller bars. */
    static View findAddFab(View root, int screenH, int[] loc, int depth) {
        if (root == null || root.getVisibility() != View.VISIBLE || depth > MAX_TREE_DEPTH) return null;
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
