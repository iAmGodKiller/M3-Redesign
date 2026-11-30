package app.morphe.extension.instagram.patches.savedtab;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.Preference;
import android.preference.PreferenceCategory;
import android.preference.PreferenceFragment;
import android.preference.PreferenceScreen;
import android.preference.SwitchPreference;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Adds a customizable Saved bookmark tab button to Instagram's bottom tab bar ({@code tab_bar}).
 *
 * <p>Designed to coexist seamlessly alongside HushGram:
 * <ul>
 *   <li>Uses its own isolated {@link SharedPreferences} file and extension package.</li>
 *   <li>Gives the bookmark {@link ImageView} Instagram's native {@code tab_icon} ID and explicit
 *       intrinsic vector dimensions so HushGram's Glass tab bar, Liquid glass layout, icon scaling,
 *       icon recoloring, slide-across-tabs, and accent tinting all apply automatically.</li>
 *   <li>Injects live "Show Saved tab on tab bar" and "Saved tab position" options into
 *       HushGram Settings &gt; Tab bar (both via build-time hook when patched together and via
 *       runtime {@link FragmentManager.FragmentLifecycleCallbacks} fallback), and also opens a
 *       quick settings dialog on long-press of the Saved tab button.</li>
 *   <li>Opens Instagram's native Saved screen directly with the active account's
 *       {@code UserSession} token and sets HushGram's {@code hushgram_saved_from_bookmark} flag
 *       so Saved opens on the All tab with a back arrow whenever HushGram's Saved patch is active.</li>
 * </ul>
 */
@SuppressWarnings({"unused", "deprecation"})
public final class InstagramSavedTabFilter {

    private static final String PREFS_NAME = "morphe_ig_saved_tab_prefs";
    private static final String PREF_ENABLED = "morphe_ig_saved_tab_enabled";
    private static final String PREF_POSITION = "morphe_ig_saved_tab_position";

    private static final String SAVED_TAB_TAG = "morphe_ig_saved_tab_button";

    // Instagram native resource ID names (stable across builds).
    private static final String ID_TAB_BAR = "tab_bar";
    private static final String ID_TAB_ICON = "tab_icon";
    private static final String ID_FEED_TAB = "feed_tab";
    private static final String ID_SEARCH_TAB = "search_tab";
    private static final String ID_CLIPS_TAB = "clips_tab";
    private static final String ID_PROFILE_TAB = "profile_tab";

    // Instagram native Saved URL handler constants (457+ and <=456.1).
    private static final String SAVED_LINK = "instagram://saved";
    private static final String SAVED_HANDLER_NEW =
            "com.instagram.save.urlhandlers.saved.SavedUrlHandlerActivity";
    private static final String SAVED_HANDLER_OLD =
            "com.instagram.urlhandlers.saved.SavedUrlHandlerActivity";
    private static final String LINK_BUNDLE_EXTRA = "com.instagram.url.extra.BUNDLE";
    private static final String SESSION_TOKEN_KEY = "IgSessionManager.SESSION_TOKEN_KEY";
    private static final String USER_SESSION_CLASS = "com.instagram.common.session.UserSession";
    // Recognized by HushGram's SavedHome when installed alongside this patch.
    private static final String HUSHGRAM_FROM_BOOKMARK = "hushgram_saved_from_bookmark";

    // Optional HushGram runtime interop class names (accessed purely via cached reflection).
    private static final String HUSHGRAM_PREF_FRAGMENT =
            "app.hushgram.extension.instagram.settings.HushgramPreferenceFragment";
    private static final String HUSHGRAM_TOGGLE_CLASS =
            "app.hushgram.extension.instagram.settings.HushgramPreferenceFragment$Toggle";
    private static final String HUSHGRAM_ROW_CLASS =
            "app.hushgram.extension.instagram.settings.HushgramPreferenceFragment$Row";
    private static final String HUSHGRAM_ACCENT_THEME =
            "app.hushgram.extension.instagram.misc.AccentTheme";

    public static final String POS_BEFORE_PROFILE = "before_profile";
    public static final String POS_AFTER_HOME = "after_home";
    public static final String POS_AFTER_SEARCH = "after_search";
    public static final String POS_MIDDLE = "middle";
    public static final String POS_END = "end";
    public static final String POS_START = "start";

    private static final String[] POSITION_VALUES = new String[]{
            POS_BEFORE_PROFILE,
            POS_AFTER_HOME,
            POS_AFTER_SEARCH,
            POS_MIDDLE,
            POS_END,
            POS_START,
    };

    private static final String[] POSITION_LABELS = new String[]{
            "Before Profile",
            "After Home",
            "After Search",
            "Middle",
            "End (after Profile)",
            "Start (before Home)",
    };

    private static final long LAYOUT_SYNC_THROTTLE_MS = 180L;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final Map<Activity, ActivityState> ACTIVITY_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<ViewGroup, Boolean> WATCHED_TAB_BARS =
            Collections.synchronizedMap(new WeakHashMap<>());

    // Cached reflection lookups (avoid repeated Class.forName on draw/layout passes).
    private static volatile boolean accentMethodResolved;
    @Nullable
    private static volatile Method accentBarIconsMethod;
    private static volatile String cachedDiscoveredSavedHandler;

    private InstagramSavedTabFilter() {
    }

    /**
     * Overridden at patch time by {@code InstagramSavedTabPatch} from the Morphe patch option.
     */
    public static boolean defaultEnabled() {
        return true;
    }

    /**
     * Overridden at patch time by {@code InstagramSavedTabPatch} from the Morphe patch option.
     */
    public static String defaultPosition() {
        return POS_BEFORE_PROFILE;
    }

    /**
     * Entry point called from {@code InstagramAppShell.onCreate()}.
     */
    public static void install(@Nullable Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            if (!(appCtx instanceof Application)) {
                if (context instanceof Application) {
                    appCtx = context;
                } else {
                    return;
                }
            }
            if (!INSTALLED.compareAndSet(false, true)) return;
            ((Application) appCtx).registerActivityLifecycleCallbacks(new LifecycleWatcher());
        } catch (Throwable ignored) {
        }
    }

    /**
     * Secondary entry point called from {@code InstagramMainActivity.onCreate(Bundle)}.
     */
    public static void onActivityReady(@Nullable Activity activity) {
        if (activity == null) return;
        try {
            install(activity.getApplicationContext());
            attachToActivity(activity);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Build-time hook called at the end of HushGram's {@code TabBarCategory.add(...)} when both
     * HushGram and this patch are applied together in Morphe Manager.
     */
    public static void onHushgramTabBarCategory(
            @Nullable PreferenceScreen screen,
            @Nullable Context context
    ) {
        if (screen == null || context == null) return;
        try {
            if (screen.findPreference(PREF_ENABLED) != null) return;
            PreferenceCategory target = findOrCreateTabBarCategory(screen, context);
            if (target == null) return;
            addPreferencesToCategory(target, context);
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Preferences
    // -------------------------------------------------------------------------

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(@Nullable Context context) {
        if (context == null) return defaultEnabled();
        try {
            return prefs(context).getBoolean(PREF_ENABLED, defaultEnabled());
        } catch (Throwable ignored) {
            return defaultEnabled();
        }
    }

    public static void setEnabled(@Nullable Context context, boolean enabled) {
        if (context == null) return;
        try {
            prefs(context).edit().putBoolean(PREF_ENABLED, enabled).apply();
            refreshAllActivities();
        } catch (Throwable ignored) {
        }
    }

    public static String getPosition(@Nullable Context context) {
        String fallback = normalizePosition(defaultPosition());
        if (context == null) return fallback;
        try {
            return normalizePosition(prefs(context).getString(PREF_POSITION, fallback));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static void setPosition(@Nullable Context context, @Nullable String position) {
        if (context == null) return;
        try {
            String clean = normalizePosition(position);
            prefs(context).edit().putString(PREF_POSITION, clean).apply();
            refreshAllActivities();
        } catch (Throwable ignored) {
        }
    }

    private static String normalizePosition(@Nullable String raw) {
        if (raw == null) return POS_BEFORE_PROFILE;
        for (String valid : POSITION_VALUES) {
            if (valid.equals(raw)) return valid;
        }
        return POS_BEFORE_PROFILE;
    }

    private static String positionLabel(@Nullable String position) {
        String normalized = normalizePosition(position);
        for (int i = 0; i < POSITION_VALUES.length; i++) {
            if (POSITION_VALUES[i].equals(normalized)) {
                return POSITION_LABELS[i];
            }
        }
        return POSITION_LABELS[0];
    }

    private static int positionIndex(@Nullable String position) {
        String normalized = normalizePosition(position);
        for (int i = 0; i < POSITION_VALUES.length; i++) {
            if (POSITION_VALUES[i].equals(normalized)) return i;
        }
        return 0;
    }

    // -------------------------------------------------------------------------
    // Activity & Fragment lifecycle watching
    // -------------------------------------------------------------------------

    private static void attachToActivity(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        ActivityState state;
        synchronized (ACTIVITY_STATES) {
            state = ACTIVITY_STATES.get(activity);
            if (state == null) {
                state = new ActivityState(activity);
                ACTIVITY_STATES.put(activity, state);
            }
        }

        if (!state.fragmentCallbacksRegistered) {
            state.fragmentCallbacksRegistered = true;
            try {
                FragmentManager fm = activity.getFragmentManager();
                if (fm != null) {
                    fm.registerFragmentLifecycleCallbacks(
                            new HushgramSettingsFallbackWatcher(),
                            true
                    );
                }
            } catch (Throwable ignored) {
            }
        }

        if (!state.layoutWatcherRegistered && activity.getWindow() != null) {
            final View decor = activity.getWindow().getDecorView();
            if (decor != null) {
                state.layoutWatcherRegistered = true;
                final ActivityState capturedState = state;
                final WeakReference<Activity> actRef = new WeakReference<>(activity);
                decor.getViewTreeObserver().addOnGlobalLayoutListener(
                        new ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override
                            public void onGlobalLayout() {
                                Activity act = actRef.get();
                                if (act == null || act.isFinishing() || act.isDestroyed()) {
                                    try {
                                        if (decor.getViewTreeObserver().isAlive()) {
                                            decor.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    return;
                                }
                                long now = SystemClock.uptimeMillis();
                                if (now - capturedState.lastSyncMs < LAYOUT_SYNC_THROTTLE_MS) {
                                    if (!capturedState.trailingPosted) {
                                        capturedState.trailingPosted = true;
                                        decor.postDelayed(() -> {
                                            capturedState.trailingPosted = false;
                                            Activity a = actRef.get();
                                            if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                                                capturedState.lastSyncMs = SystemClock.uptimeMillis();
                                                syncActivityTabBar(a);
                                            }
                                        }, LAYOUT_SYNC_THROTTLE_MS);
                                    }
                                    return;
                                }
                                capturedState.lastSyncMs = now;
                                syncActivityTabBar(act);
                            }
                        }
                );
            }
        }

        MAIN_HANDLER.post(() -> syncActivityTabBar(activity));
    }

    private static void refreshAllActivities() {
        Runnable task = () -> {
            List<Activity> snapshot = new ArrayList<>();
            synchronized (ACTIVITY_STATES) {
                snapshot.addAll(ACTIVITY_STATES.keySet());
            }
            for (Activity activity : snapshot) {
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                    syncActivityTabBar(activity);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN_HANDLER.post(task);
        }
    }

    // -------------------------------------------------------------------------
    // Tab bar injection, positioning, and styling
    // -------------------------------------------------------------------------

    private static void syncActivityTabBar(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (activity.getWindow() == null) return;
        try {
            View decor = activity.getWindow().getDecorView();
            if (decor == null) return;

            int tabBarId = resolveId(activity, ID_TAB_BAR);
            if (tabBarId == 0) return;

            View tabBarView = decor.findViewById(tabBarId);
            if (!(tabBarView instanceof ViewGroup)) return;
            ViewGroup tabBar = (ViewGroup) tabBarView;

            watchTabBar(activity, tabBar);

            boolean enabled = isEnabled(activity);
            View existing = findSavedTabButton(tabBar);

            if (!enabled) {
                if (existing != null) {
                    tabBar.removeView(existing);
                    tabBar.requestLayout();
                }
                return;
            }

            // Wait until Instagram has populated at least one native tab button.
            int nativeCount = countNativeChildren(tabBar);
            if (nativeCount <= 0) return;

            String position = getPosition(activity);
            int targetIndex = computeTargetIndex(activity, tabBar, position);

            if (existing == null) {
                View button = createSavedTabButton(activity, tabBar);
                int safeIndex = Math.max(0, Math.min(targetIndex, tabBar.getChildCount()));
                tabBar.addView(button, safeIndex);
                existing = button;
            } else {
                int currentIndex = tabBar.indexOfChild(existing);
                int safeTarget = Math.max(0, Math.min(targetIndex, tabBar.getChildCount() - 1));
                if (currentIndex != safeTarget) {
                    tabBar.removeView(existing);
                    int insertAt = Math.max(0, Math.min(targetIndex, tabBar.getChildCount()));
                    tabBar.addView(existing, insertAt);
                }
                syncButtonLayoutParams(tabBar, existing);
            }

            updateSavedTabVisuals(activity, tabBar, existing);
        } catch (Throwable ignored) {
        }
    }

    private static void watchTabBar(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
        synchronized (WATCHED_TAB_BARS) {
            if (WATCHED_TAB_BARS.containsKey(tabBar)) return;
            WATCHED_TAB_BARS.put(tabBar, Boolean.TRUE);
        }
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        tabBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            Activity act = actRef.get();
            if (act == null || act.isFinishing() || act.isDestroyed()) return;
            // Keep icon color and position in sync after tab switches (e.g. Reels dark bar) or HushGram changes.
            v.post(() -> {
                Activity a = actRef.get();
                if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                    syncActivityTabBar(a);
                }
            });
        });
    }

    @Nullable
    private static View findSavedTabButton(@NonNull ViewGroup tabBar) {
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            View child = tabBar.getChildAt(i);
            if (SAVED_TAB_TAG.equals(child.getTag())) {
                return child;
            }
        }
        return null;
    }

    private static int countNativeChildren(@NonNull ViewGroup tabBar) {
        int count = 0;
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            View child = tabBar.getChildAt(i);
            if (!SAVED_TAB_TAG.equals(child.getTag())) {
                count++;
            }
        }
        return count;
    }

    private static int computeTargetIndex(
            @NonNull Activity activity,
            @NonNull ViewGroup tabBar,
            @NonNull String position
    ) {
        // Build ordered list of native children (excluding our own Saved button).
        List<View> nativeChildren = new ArrayList<>();
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            View child = tabBar.getChildAt(i);
            if (!SAVED_TAB_TAG.equals(child.getTag())) {
                nativeChildren.add(child);
            }
        }
        int total = nativeChildren.size();
        if (total == 0) return 0;

        if (POS_START.equals(position)) {
            return 0;
        }
        if (POS_END.equals(position)) {
            return total;
        }
        if (POS_AFTER_HOME.equals(position)) {
            int homeId = resolveId(activity, ID_FEED_TAB);
            int idx = indexOfId(nativeChildren, homeId);
            return idx >= 0 ? idx + 1 : Math.min(1, total);
        }
        if (POS_AFTER_SEARCH.equals(position)) {
            int searchId = resolveId(activity, ID_SEARCH_TAB);
            int idx = indexOfId(nativeChildren, searchId);
            return idx >= 0 ? idx + 1 : Math.min(2, total);
        }
        if (POS_MIDDLE.equals(position)) {
            List<Integer> visibleIndices = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                if (nativeChildren.get(i).getVisibility() != View.GONE) {
                    visibleIndices.add(i);
                }
            }
            if (visibleIndices.isEmpty()) return total / 2;
            int midSlot = visibleIndices.size() / 2;
            return midSlot < visibleIndices.size() ? visibleIndices.get(midSlot) : total;
        }

        // Default: POS_BEFORE_PROFILE
        int profileId = resolveId(activity, ID_PROFILE_TAB);
        int profileIdx = indexOfId(nativeChildren, profileId);
        if (profileIdx >= 0) {
            return profileIdx;
        }
        return Math.max(0, total - 1);
    }

    private static int indexOfId(List<View> views, int id) {
        if (id == 0) return -1;
        for (int i = 0; i < views.size(); i++) {
            if (views.get(i).getId() == id) return i;
        }
        return -1;
    }

    private static View createSavedTabButton(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
        FrameLayout container = new FrameLayout(activity);
        container.setTag(SAVED_TAB_TAG);
        container.setClickable(true);
        container.setFocusable(true);
        container.setContentDescription("Saved");
        container.setClipChildren(false);
        container.setClipToPadding(false);

        // Apply native borderless ripple touch feedback (preserved by HushGram's GlassTabBar).
        try {
            TypedValue out = new TypedValue();
            if (activity.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, out, true)
                    && out.resourceId != 0) {
                container.setBackgroundResource(out.resourceId);
            }
        } catch (Throwable ignored) {
        }

        syncButtonLayoutParams(tabBar, container);

        // Create inner icon ImageView with Instagram's native tab_icon ID so HushGram's
        // TabIcons scaling and GlassTabBar recoloring apply automatically.
        ImageView iconView = new ImageView(activity);
        int tabIconId = resolveId(activity, ID_TAB_ICON);
        if (tabIconId != 0) {
            iconView.setId(tabIconId);
        }
        iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iconView.setDuplicateParentStateEnabled(true);
        iconView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        float density = activity.getResources().getDisplayMetrics().density;
        int iconSizePx = resolveSiblingIconSizePx(activity, tabBar, Math.round(24f * density));
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(
                iconSizePx,
                iconSizePx,
                Gravity.CENTER
        );
        iconView.setLayoutParams(iconLp);

        SavedBookmarkDrawable drawable = new SavedBookmarkDrawable(density);
        drawable.setColor(resolveIconColor(activity, tabBar));
        iconView.setImageDrawable(drawable);

        container.addView(iconView);

        // Native press-scale bounce feel.
        container.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                iconView.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80L).start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                iconView.animate().scaleX(1f).scaleY(1f).setDuration(120L).start();
            }
            return false;
        });

        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        container.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            Activity act = actRef.get();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                openSavedScreen(act);
            }
        });

        container.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            Activity act = actRef.get();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                showQuickSettingsDialog(act);
            }
            return true;
        });

        return container;
    }

    private static void syncButtonLayoutParams(@NonNull ViewGroup tabBar, @NonNull View button) {
        ViewGroup.LayoutParams current = button.getLayoutParams();
        if (tabBar instanceof LinearLayout) {
            LinearLayout.LayoutParams target = findSiblingLinearLayoutParams(tabBar);
            if (current instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) current;
                if (lp.width != target.width
                        || lp.height != target.height
                        || lp.weight != target.weight
                        || lp.gravity != target.gravity) {
                    lp.width = target.width;
                    lp.height = target.height;
                    lp.weight = target.weight;
                    lp.gravity = target.gravity;
                    button.setLayoutParams(lp);
                }
            } else {
                button.setLayoutParams(target);
            }
        } else if (current == null) {
            View sibling = firstVisibleNativeChild(tabBar);
            int width = sibling != null && sibling.getLayoutParams() != null
                    ? sibling.getLayoutParams().width
                    : ViewGroup.LayoutParams.WRAP_CONTENT;
            int height = sibling != null && sibling.getLayoutParams() != null
                    ? sibling.getLayoutParams().height
                    : ViewGroup.LayoutParams.MATCH_PARENT;
            button.setLayoutParams(new ViewGroup.LayoutParams(width, height));
        }
    }

    private static LinearLayout.LayoutParams findSiblingLinearLayoutParams(@NonNull ViewGroup tabBar) {
        View sibling = firstVisibleNativeChild(tabBar);
        if (sibling != null && sibling.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) sibling.getLayoutParams();
            float weight = slp.weight > 0f ? slp.weight : 1f;
            int width = slp.weight > 0f ? 0 : slp.width;
            LinearLayout.LayoutParams copy = new LinearLayout.LayoutParams(
                    width,
                    slp.height != 0 ? slp.height : ViewGroup.LayoutParams.MATCH_PARENT,
                    weight
            );
            copy.gravity = Gravity.CENTER_VERTICAL;
            return copy;
        }
        LinearLayout.LayoutParams fallback = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f
        );
        fallback.gravity = Gravity.CENTER_VERTICAL;
        return fallback;
    }

    @Nullable
    private static View firstVisibleNativeChild(@NonNull ViewGroup tabBar) {
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            View child = tabBar.getChildAt(i);
            if (SAVED_TAB_TAG.equals(child.getTag())) continue;
            if (child.getVisibility() == View.VISIBLE) return child;
        }
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            View child = tabBar.getChildAt(i);
            if (!SAVED_TAB_TAG.equals(child.getTag())) return child;
        }
        return null;
    }

    private static int resolveSiblingIconSizePx(
            @NonNull Activity activity,
            @NonNull ViewGroup tabBar,
            int fallbackPx
    ) {
        float density = activity.getResources().getDisplayMetrics().density;
        int minPx = Math.round(20f * density);
        int maxPx = Math.round(30f * density);
        int tabIconId = resolveId(activity, ID_TAB_ICON);
        if (tabIconId != 0) {
            for (int i = 0; i < tabBar.getChildCount(); i++) {
                View child = tabBar.getChildAt(i);
                if (SAVED_TAB_TAG.equals(child.getTag())) continue;
                if (child.getVisibility() != View.VISIBLE) continue;
                View icon = child.findViewById(tabIconId);
                if (icon instanceof ImageView) {
                    int measured = Math.max(icon.getWidth(), icon.getHeight());
                    if (measured <= 0 && icon.getLayoutParams() != null) {
                        measured = Math.max(
                                icon.getLayoutParams().width,
                                icon.getLayoutParams().height
                        );
                    }
                    if (measured >= minPx && measured <= maxPx) {
                        return measured;
                    }
                }
            }
        }
        return Math.max(minPx, Math.min(maxPx, fallbackPx));
    }

    private static void updateSavedTabVisuals(
            @NonNull Activity activity,
            @NonNull ViewGroup tabBar,
            @NonNull View button
    ) {
        if (!(button instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) button;
        ImageView iconView = null;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof ImageView) {
                iconView = (ImageView) child;
                break;
            }
        }
        if (iconView == null) return;

        // Match sibling icon container size if it wasn't measured yet on initial creation.
        float density = activity.getResources().getDisplayMetrics().density;
        int targetSize = resolveSiblingIconSizePx(activity, tabBar, Math.round(24f * density));
        ViewGroup.LayoutParams lp = iconView.getLayoutParams();
        if (lp != null && (lp.width != targetSize || lp.height != targetSize)) {
            lp.width = targetSize;
            lp.height = targetSize;
            iconView.setLayoutParams(lp);
        }

        Drawable d = iconView.getDrawable();
        if (d instanceof SavedBookmarkDrawable) {
            int color = resolveIconColor(activity, tabBar);
            ((SavedBookmarkDrawable) d).setColor(color);
        }
    }

    /**
     * Resolves the icon ink color so the Saved bookmark matches Instagram's sibling tab icons
     * across Light mode, Dark mode, Reels (always-dark tab bar), and HushGram Accent color.
     */
    private static int resolveIconColor(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
        boolean darkSurface = isDarkTabBarSurface(activity, tabBar);
        int baseColor = darkSurface ? 0xFFF5F5F5 : 0xFF0C1014;
        return applyHushgramAccentIfPresent(baseColor);
    }

    private static boolean isDarkTabBarSurface(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
        // 1. On Reels, Instagram forces the bottom tab bar dark even in Light theme.
        int clipsId = resolveId(activity, ID_CLIPS_TAB);
        if (clipsId != 0) {
            View clipsTab = tabBar.findViewById(clipsId);
            if (clipsTab != null && clipsTab.isSelected()) {
                return true;
            }
        }

        // 2. Inspect tab_bar's opaque background color when present.
        Integer bgColor = extractOpaqueBackgroundColor(tabBar);
        if (bgColor != null) {
            double lum = (0.299 * Color.red(bgColor)
                    + 0.587 * Color.green(bgColor)
                    + 0.114 * Color.blue(bgColor)) / 255.0;
            return lum < 0.5;
        }

        // 3. Fall back to Android night-mode configuration.
        int uiMode = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return uiMode == Configuration.UI_MODE_NIGHT_YES;
    }

    @Nullable
    private static Integer extractOpaqueBackgroundColor(@NonNull View view) {
        Drawable bg = view.getBackground();
        if (bg instanceof ColorDrawable) {
            int c = ((ColorDrawable) bg).getColor();
            if (Color.alpha(c) >= 180) return c;
        } else if (bg instanceof GradientDrawable) {
            ColorStateList csl = ((GradientDrawable) bg).getColor();
            if (csl != null) {
                int c = csl.getDefaultColor();
                if (Color.alpha(c) >= 180) return c;
            }
        }
        return null;
    }

    private static int applyHushgramAccentIfPresent(int baseColor) {
        try {
            if (!accentMethodResolved) {
                accentMethodResolved = true;
                try {
                    Class<?> cls = Class.forName(HUSHGRAM_ACCENT_THEME);
                    Method m = cls.getMethod("barIcons", int.class);
                    accentBarIconsMethod = m;
                } catch (Throwable ignored) {
                }
            }
            Method m = accentBarIconsMethod;
            if (m != null) {
                Object res = m.invoke(null, baseColor);
                if (res instanceof Integer) {
                    return (Integer) res;
                }
            }
        } catch (Throwable ignored) {
        }
        return baseColor;
    }

    // -------------------------------------------------------------------------
    // Opening Instagram's native Saved screen
    // -------------------------------------------------------------------------

    private static void openSavedScreen(@NonNull Activity activity) {
        try {
            String pkg = activity.getPackageName();
            String token = findSessionToken(activity);

            Bundle linkBundle = new Bundle();
            if (token != null && !token.isEmpty()) {
                linkBundle.putString(SESSION_TOKEN_KEY, token);
            }
            // Compatible with HushGram's SavedHome patch so Saved opens on "All" with back arrow.
            linkBundle.putBoolean(HUSHGRAM_FROM_BOOKMARK, true);

            PackageManager pm = activity.getPackageManager();

            // 1. Try known SavedUrlHandlerActivity class names (457+ first, then <=456.1).
            String[] knownHandlers = new String[]{
                    SAVED_HANDLER_NEW,
                    SAVED_HANDLER_OLD,
            };
            for (String handler : knownHandlers) {
                Intent intent = buildSavedIntent(pkg, handler, linkBundle);
                if (pm.resolveActivity(intent, 0) != null) {
                    activity.startActivity(intent);
                    return;
                }
            }

            // 2. Future-proof discovery: scan package activities for any *SavedUrlHandlerActivity.
            String discovered = discoverSavedHandlerActivity(activity);
            if (discovered != null) {
                Intent intent = buildSavedIntent(pkg, discovered, linkBundle);
                if (pm.resolveActivity(intent, 0) != null) {
                    activity.startActivity(intent);
                    return;
                }
            }

            // 3. Final fallback: implicit instagram://saved URI scoped to Instagram's package.
            Intent fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(SAVED_LINK))
                    .setPackage(pkg)
                    .putExtra(LINK_BUNDLE_EXTRA, linkBundle);
            if (pm.resolveActivity(fallback, 0) != null) {
                activity.startActivity(fallback);
                return;
            }

            Toast.makeText(activity, "Could not open Saved screen", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static Intent buildSavedIntent(String pkg, String handlerClass, Bundle linkBundle) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(SAVED_LINK))
                .setClassName(pkg, handlerClass)
                .putExtra(LINK_BUNDLE_EXTRA, linkBundle);
    }

    @Nullable
    private static String discoverSavedHandlerActivity(@NonNull Activity activity) {
        if (cachedDiscoveredSavedHandler != null) {
            return cachedDiscoveredSavedHandler.isEmpty() ? null : cachedDiscoveredSavedHandler;
        }
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(
                    activity.getPackageName(),
                    PackageManager.GET_ACTIVITIES
            );
            if (info != null && info.activities != null) {
                for (ActivityInfo ai : info.activities) {
                    if (ai != null && ai.name != null && ai.name.endsWith("SavedUrlHandlerActivity")) {
                        cachedDiscoveredSavedHandler = ai.name;
                        return ai.name;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        cachedDiscoveredSavedHandler = "";
        return null;
    }

    @Nullable
    private static String findSessionToken(@NonNull Activity activity) {
        // Primary: locate UserSession field on InstagramMainActivity or its superclasses.
        for (Class<?> type = activity.getClass();
             type != null && type != Activity.class && type != Object.class;
             type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(field.getModifiers())) continue;
                    if (!USER_SESSION_CLASS.equals(field.getType().getName())) continue;
                    field.setAccessible(true);
                    Object session = field.get(activity);
                    if (session == null) continue;
                    Object token = session.getClass().getMethod("getToken").invoke(session);
                    if (token instanceof String && !((String) token).isEmpty()) {
                        return (String) token;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        // Secondary: check Activity Intent extras for a session token.
        try {
            Intent intent = activity.getIntent();
            if (intent != null) {
                String direct = intent.getStringExtra(SESSION_TOKEN_KEY);
                if (direct != null && !direct.isEmpty()) return direct;
                Bundle extra = intent.getBundleExtra(LINK_BUNDLE_EXTRA);
                if (extra != null) {
                    String fromBundle = extra.getString(SESSION_TOKEN_KEY);
                    if (fromBundle != null && !fromBundle.isEmpty()) return fromBundle;
                }
            }
        } catch (Throwable ignored) {
        }

        return null;
    }

    // -------------------------------------------------------------------------
    // HushGram Settings > Tab bar integration + Long-press Quick Settings
    // -------------------------------------------------------------------------

    @Nullable
    private static PreferenceCategory findOrCreateTabBarCategory(
            @NonNull PreferenceScreen screen,
            @NonNull Context context
    ) {
        PreferenceCategory tabBarCat = findTabBarCategory(screen);
        if (tabBarCat != null) return tabBarCat;

        // If HushGram's TabBarCategory was not built (e.g. user disabled HushGram's tab bar patches),
        // create a clean Tab bar category at the end of the screen.
        PreferenceCategory created = new PreferenceCategory(context);
        created.setTitle("Tab bar");
        screen.addPreference(created);
        return created;
    }

    @Nullable
    private static PreferenceCategory findTabBarCategory(@NonNull PreferenceScreen screen) {
        PreferenceCategory lastCategory = null;
        for (int i = 0; i < screen.getPreferenceCount(); i++) {
            Preference pref = screen.getPreference(i);
            if (!(pref instanceof PreferenceCategory)) continue;
            PreferenceCategory cat = (PreferenceCategory) pref;
            lastCategory = cat;

            CharSequence title = cat.getTitle();
            if (title != null && title.toString().equalsIgnoreCase("Tab bar")) {
                return cat;
            }
            // Locale-independent check via known HushGram Tab bar preference keys.
            for (int j = 0; j < cat.getPreferenceCount(); j++) {
                String key = cat.getPreference(j).getKey();
                if (key == null) continue;
                if (key.contains("glass_tab_bar")
                        || key.contains("hide_reels_tab")
                        || key.contains("tab_bar_layout")
                        || key.contains("tab_order")) {
                    return cat;
                }
            }
        }
        return lastCategory;
    }

    private static List<Preference> addPreferencesToCategory(
            @NonNull PreferenceCategory category,
            @NonNull Context context
    ) {
        List<Preference> added = new ArrayList<>(2);

        SwitchPreference enabledToggle = createStyledToggle(context);
        enabledToggle.setKey(PREF_ENABLED);
        enabledToggle.setTitle("Show Saved tab on tab bar");
        enabledToggle.setSummary(
                "Adds a Saved bookmark button to Instagram's bottom tab bar for one-tap access "
                        + "to your Saved posts and collections."
        );
        enabledToggle.setPersistent(false);
        enabledToggle.setChecked(isEnabled(context));

        Preference positionRow = createStyledRow(context);
        positionRow.setKey(PREF_POSITION);
        positionRow.setTitle("Saved tab position");
        positionRow.setSummary(positionLabel(getPosition(context)));
        positionRow.setPersistent(false);
        positionRow.setEnabled(isEnabled(context));

        enabledToggle.setOnPreferenceChangeListener((pref, newValue) -> {
            boolean checked = Boolean.TRUE.equals(newValue);
            setEnabled(context, checked);
            positionRow.setEnabled(checked);
            return true;
        });

        positionRow.setOnPreferenceClickListener(pref -> {
            showPositionPickerDialog(pref.getContext(), chosen -> {
                setPosition(pref.getContext(), chosen);
                positionRow.setSummary(positionLabel(chosen));
            });
            return true;
        });

        category.addPreference(enabledToggle);
        category.addPreference(positionRow);
        added.add(enabledToggle);
        added.add(positionRow);
        return added;
    }

    /**
     * Instantiates HushGram's styled {@code HushgramPreferenceFragment$Toggle} via reflection when
     * available so the switch matches HushGram's exact colors and Material switch theme; falls back
     * to standard {@link SwitchPreference}.
     */
    private static SwitchPreference createStyledToggle(@NonNull Context context) {
        try {
            Class<?> toggleCls = Class.forName(HUSHGRAM_TOGGLE_CLASS);
            Constructor<?> ctor = toggleCls.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            Object instance = ctor.newInstance(context);
            if (instance instanceof SwitchPreference) {
                return (SwitchPreference) instance;
            }
        } catch (Throwable ignored) {
        }
        return new SwitchPreference(context);
    }

    /**
     * Instantiates HushGram's styled {@code HushgramPreferenceFragment$Row} via reflection when
     * available; falls back to standard {@link Preference}.
     */
    private static Preference createStyledRow(@NonNull Context context) {
        try {
            Class<?> rowCls = Class.forName(HUSHGRAM_ROW_CLASS);
            Constructor<?> ctor = rowCls.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            Object instance = ctor.newInstance(context);
            if (instance instanceof Preference) {
                return (Preference) instance;
            }
        } catch (Throwable ignored) {
        }
        return new Preference(context);
    }

    /**
     * Runtime fallback for HushGram Settings &gt; Tab bar injection in case HushGram's extension
     * classes were not present in the DEX when this patch's {@code finalize} ran.
     */
    @SuppressWarnings("unchecked")
    private static void injectIntoHushgramFragmentIfNeeded(@NonNull Fragment fragment) {
        try {
            if (!(fragment instanceof PreferenceFragment)) return;
            PreferenceFragment pf = (PreferenceFragment) fragment;
            PreferenceScreen screen = pf.getPreferenceScreen();
            Context context = fragment.getContext();
            if (screen == null || context == null) return;
            if (screen.findPreference(PREF_ENABLED) != null) return;

            // Check HushGram's searchableRows map first (since folded categories may detach rows from screen).
            PreferenceCategory tabBarCat = null;
            Map<PreferenceCategory, List<Preference>> searchableRows = null;
            try {
                Field f = fragment.getClass().getDeclaredField("searchableRows");
                f.setAccessible(true);
                Object obj = f.get(fragment);
                if (obj instanceof Map) {
                    searchableRows = (Map<PreferenceCategory, List<Preference>>) obj;
                    for (Map.Entry<PreferenceCategory, List<Preference>> entry : searchableRows.entrySet()) {
                        PreferenceCategory cat = entry.getKey();
                        List<Preference> rows = entry.getValue();
                        if (rows != null) {
                            for (Preference r : rows) {
                                if (PREF_ENABLED.equals(r.getKey())) return;
                            }
                        }
                        if (isTabBarCategory(cat, rows)) {
                            tabBarCat = cat;
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            if (tabBarCat == null) {
                tabBarCat = findTabBarCategory(screen);
            }
            if (tabBarCat == null) return;

            Context rowContext = tabBarCat.getContext() != null ? tabBarCat.getContext() : context;
            List<Preference> added = addPreferencesToCategory(tabBarCat, rowContext);

            if (searchableRows != null) {
                List<Preference> catRows = searchableRows.get(tabBarCat);
                if (catRows != null) {
                    catRows.addAll(added);
                }
            }

            try {
                Field aliasesField = fragment.getClass().getDeclaredField("searchAliases");
                aliasesField.setAccessible(true);
                Object obj = aliasesField.get(fragment);
                if (obj instanceof Map) {
                    Map<Preference, String> aliases = (Map<Preference, String>) obj;
                    for (Preference p : added) {
                        aliases.put(p, "saved bookmark tab bar " + p.getTitle());
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                Method filter = fragment.getClass().getDeclaredMethod("filterSettings");
                filter.setAccessible(true);
                filter.invoke(fragment);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isTabBarCategory(
            @Nullable PreferenceCategory cat,
            @Nullable List<Preference> rows
    ) {
        if (cat == null) return false;
        CharSequence title = cat.getTitle();
        if (title != null && title.toString().equalsIgnoreCase("Tab bar")) return true;
        if (rows != null) {
            for (Preference r : rows) {
                String key = r.getKey();
                if (key == null) continue;
                if (key.contains("glass_tab_bar")
                        || key.contains("hide_reels_tab")
                        || key.contains("tab_bar_layout")
                        || key.contains("tab_order")) {
                    return true;
                }
            }
        }
        return false;
    }

    private interface PositionCallback {
        void onPicked(String positionValue);
    }

    private static void showPositionPickerDialog(
            @NonNull Context context,
            @NonNull PositionCallback callback
    ) {
        try {
            int current = positionIndex(getPosition(context));
            new AlertDialog.Builder(context)
                    .setTitle("Saved tab position")
                    .setSingleChoiceItems(POSITION_LABELS, current, (dialog, which) -> {
                        if (which >= 0 && which < POSITION_VALUES.length) {
                            callback.onPicked(POSITION_VALUES[which]);
                        }
                        dialog.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    private static void showQuickSettingsDialog(@NonNull Activity activity) {
        try {
            String currentPos = positionLabel(getPosition(activity));
            String[] actions = new String[]{
                    "Change position (" + currentPos + ")",
                    "Hide Saved tab from tab bar",
            };
            new AlertDialog.Builder(activity)
                    .setTitle("Saved tab on tab bar")
                    .setItems(actions, (dialog, which) -> {
                        if (which == 0) {
                            showPositionPickerDialog(activity, chosen -> setPosition(activity, chosen));
                        } else if (which == 1) {
                            setEnabled(activity, false);
                            Toast.makeText(
                                    activity,
                                    "Saved tab hidden. Re-enable anytime in HushGram Settings > Tab bar.",
                                    Toast.LENGTH_LONG
                            ).show();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Resource ID lookup helper
    // -------------------------------------------------------------------------

    private static int resolveId(@NonNull Context context, @NonNull String name) {
        try {
            Resources res = context.getResources();
            int id = res.getIdentifier(name, "id", context.getPackageName());
            if (id != 0) return id;
            return res.getIdentifier(name, "id", "com.instagram.android");
        } catch (Throwable ignored) {
            return 0;
        }
    }

    // -------------------------------------------------------------------------
    // Vector Bookmark Drawable (24dp x 24dp native Instagram tab icon proportions)
    // -------------------------------------------------------------------------

    private static final class SavedBookmarkDrawable extends Drawable {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int intrinsicPx;

        SavedBookmarkDrawable(float density) {
            this.intrinsicPx = Math.max(1, Math.round(24f * density));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(0xFFF5F5F5);
        }

        void setColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidateSelf();
            }
        }

        @Override
        public int getIntrinsicWidth() {
            return intrinsicPx;
        }

        @Override
        public int getIntrinsicHeight() {
            return intrinsicPx;
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            int bw = bounds.width();
            int bh = bounds.height();
            if (bw <= 0 || bh <= 0) return;

            // Map a crisp 24x24 virtual viewport centered inside bounds.
            float size = Math.min(bw, bh);
            float scale = size / 24f;
            float ox = bounds.left + (bw - size) * 0.5f;
            float oy = bounds.top + (bh - size) * 0.5f;

            paint.setStrokeWidth(1.9f * scale);

            // Clean Instagram bookmark ribbon silhouette on 24x24 grid:
            // width = 15.0 (4.5 -> 19.5), height = 18.0 (3.0 -> 21.0), rounded top corners (r = 1.6),
            // bottom V-notch peaking at (12.0, 15.3).
            float left = ox + 4.5f * scale;
            float right = ox + 19.5f * scale;
            float top = oy + 3.0f * scale;
            float bottom = oy + 20.8f * scale;
            float corner = 1.6f * scale;
            float midX = ox + 12.0f * scale;
            float notchY = oy + 15.2f * scale;

            path.reset();
            path.moveTo(left + corner, top);
            path.lineTo(right - corner, top);
            path.quadTo(right, top, right, top + corner);
            path.lineTo(right, bottom);
            path.lineTo(midX, notchY);
            path.lineTo(left, bottom);
            path.lineTo(left, top + corner);
            path.quadTo(left, top, left + corner, top);
            path.close();

            canvas.drawPath(path, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle watchers
    // -------------------------------------------------------------------------

    private static final class ActivityState {
        final WeakReference<Activity> activity;
        boolean layoutWatcherRegistered;
        boolean fragmentCallbacksRegistered;
        long lastSyncMs;
        boolean trailingPosted;

        ActivityState(Activity activity) {
            this.activity = new WeakReference<>(activity);
        }
    }

    private static final class LifecycleWatcher implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
            attachToActivity(activity);
        }

        @Override
        public void onActivityStarted(@NonNull Activity activity) {
        }

        @Override
        public void onActivityResumed(@NonNull Activity activity) {
            attachToActivity(activity);
            syncActivityTabBar(activity);
        }

        @Override
        public void onActivityPaused(@NonNull Activity activity) {
        }

        @Override
        public void onActivityStopped(@NonNull Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
        }

        @Override
        public void onActivityDestroyed(@NonNull Activity activity) {
            ACTIVITY_STATES.remove(activity);
        }
    }

    private static final class HushgramSettingsFallbackWatcher
            extends FragmentManager.FragmentLifecycleCallbacks {
        @Override
        public void onFragmentCreated(
                @NonNull FragmentManager fm,
                @NonNull Fragment f,
                @Nullable Bundle savedInstanceState
        ) {
            if (HUSHGRAM_PREF_FRAGMENT.equals(f.getClass().getName())) {
                injectIntoHushgramFragmentIfNeeded(f);
            }
        }
    }
}
