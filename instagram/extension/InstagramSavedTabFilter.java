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
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.Preference;
import android.preference.PreferenceCategory;
import android.preference.PreferenceFragment;
import android.preference.PreferenceScreen;
import android.preference.SwitchPreference;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RelativeLayout;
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Instagram Tab Bar & Reels Enhancements Extension:
 * <ul>
 *   <li><b>Saved tab on tab bar</b>: Non-destructively adds a Saved bookmark tab to Instagram's
 *       bottom tab bar ({@code tab_bar}) without ever mutating {@code tab_bar}'s child list. Reads
 *       HushGram's exact {@code GlassTabBar} {@code holder}/{@code circle} geometry so Liquid Glass
 *       split-Search stays dead-center in its floating circle and pill tabs align cleanly inside
 *       the pill.</li>
 *   <li><b>Persistent tab bar in Saved</b>: Renders a matching interactive bottom tab bar inside
 *       {@code SavedUrlHandlerActivity} (mirroring the exact Liquid Glass / Glass / flat styling,
 *       tab order, icons, and Search circle) with Saved highlighted, plus edge-to-edge transparent
 *       navigation bar enforcement so no random black bar ever appears at the bottom edge.</li>
 *   <li><b>Profile photo -&gt; profile icon swap</b>: Replaces the profile photo on {@code profile_tab}
 *       with a crisp vector person silhouette (matching the YouTube profile icon style, outlined
 *       when unselected and solid when selected) via {@link ViewOverlay} with zero hierarchy
 *       mutations.</li>
 *   <li><b>Reels creator handle at top</b>: Non-destructively mirrors {@code clips_author_info_component}
 *       from the bottom of each Reel page to the top of the screen with full native touch/tap and
 *       Follow button forwarding.</li>
 * </ul>
 */
@SuppressWarnings({"unused", "deprecation"})
public final class InstagramSavedTabFilter {

    private static final String PREFS_NAME = "morphe_ig_saved_tab_prefs";
    private static final String PREF_ENABLED = "morphe_ig_saved_tab_enabled";
    private static final String PREF_POSITION = "morphe_ig_saved_tab_position";
    private static final String PREF_SWAP_PROFILE_ICON = "morphe_ig_swap_profile_icon";
    private static final String PREF_REELS_HANDLE_TOP = "morphe_ig_reels_handle_top";

    private static final String SAVED_TAB_TAG = "morphe_ig_saved_tab_overlay_button";
    private static final String PERSISTENT_SAVED_BAR_TAG = "morphe_ig_persistent_saved_tab_bar";
    private static final String REELS_TOP_HANDLE_TAG = "morphe_ig_reels_top_handle_proxy";
    private static final String EXTRA_OPENED_BY_SAVED_TAB = "morphe_ig_saved_tab_opened";

    // Instagram native resource ID names (stable across builds).
    private static final String ID_TAB_BAR = "tab_bar";
    private static final String ID_TAB_BAR_SHADOW = "tab_bar_shadow";
    private static final String ID_TAB_ICON = "tab_icon";
    private static final String ID_TAB_AVATAR = "tab_avatar";
    private static final String ID_FEED_TAB = "feed_tab";
    private static final String ID_SEARCH_TAB = "search_tab";
    private static final String ID_CLIPS_TAB = "clips_tab";
    private static final String ID_PROFILE_TAB = "profile_tab";
    private static final String ID_LAYOUT_CONTAINER_MAIN = "layout_container_main";

    // Instagram Reels native resource ID names.
    private static final String ID_CLIPS_PAGER = "clips_viewer_view_pager";
    private static final String ID_CLIPS_ACTION_BAR = "clips_viewer_action_bar";
    private static final String ID_CLIPS_AUTHOR_ROW = "clips_author_info_component";
    private static final String ID_CLIPS_AUTHOR_USERNAME = "clips_author_username";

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

    // Matches HushGram GlassTabBar.INNER_DP = 7.
    private static final float GLASS_INNER_DP = 7f;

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
    private static final Map<ViewGroup, TabBarAttachment> ATTACHED_BARS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Activity, ReelsTopHandleAttachment> REELS_ATTACHMENTS =
            Collections.synchronizedMap(new WeakHashMap<>());

    // Live references for persistent tab bar switching from SavedUrlHandlerActivity -> MainActivity.
    @Nullable
    private static volatile WeakReference<Activity> lastMainActivityRef;
    @Nullable
    private static volatile WeakReference<ViewGroup> lastMainTabBarRef;
    @Nullable
    private static volatile TabBarSnapshot lastTabBarSnapshot;

    // Cached reflection lookups (avoid repeated reflection on draw/layout passes).
    private static volatile boolean accentMethodResolved;
    @Nullable
    private static volatile Method accentBarIconsMethod;
    private static volatile String cachedDiscoveredSavedHandler;

    private static volatile Class<?> cachedPillDrawableClass;
    @Nullable
    private static volatile Field cachedPillOuterField;
    @Nullable
    private static volatile Field cachedBarHolderField;
    @Nullable
    private static volatile Field cachedBarCircleField;
    @Nullable
    private static volatile Field cachedBarCompactField;
    @Nullable
    private static volatile Method cachedBarLiquidNowMethod;

    private static volatile boolean layerPaintFieldResolved;
    @Nullable
    private static volatile Field cachedLayerPaintField;

    private static final float[] MATRIX_VALUES = new float[9];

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
     * Overridden at patch time by {@code InstagramSavedTabPatch} from the Morphe patch option.
     */
    public static boolean defaultSwapProfileIcon() {
        return true;
    }

    /**
     * Overridden at patch time by {@code InstagramSavedTabPatch} from the Morphe patch option.
     */
    public static boolean defaultReelsHandleOnTop() {
        return true;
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

    public static boolean isSwapProfileIconEnabled(@Nullable Context context) {
        if (context == null) return defaultSwapProfileIcon();
        try {
            return prefs(context).getBoolean(PREF_SWAP_PROFILE_ICON, defaultSwapProfileIcon());
        } catch (Throwable ignored) {
            return defaultSwapProfileIcon();
        }
    }

    public static void setSwapProfileIconEnabled(@Nullable Context context, boolean enabled) {
        if (context == null) return;
        try {
            prefs(context).edit().putBoolean(PREF_SWAP_PROFILE_ICON, enabled).apply();
            refreshAllActivities();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isReelsHandleOnTopEnabled(@Nullable Context context) {
        if (context == null) return defaultReelsHandleOnTop();
        try {
            return prefs(context).getBoolean(PREF_REELS_HANDLE_TOP, defaultReelsHandleOnTop());
        } catch (Throwable ignored) {
            return defaultReelsHandleOnTop();
        }
    }

    public static void setReelsHandleOnTopEnabled(@Nullable Context context, boolean enabled) {
        if (context == null) return;
        try {
            prefs(context).edit().putBoolean(PREF_REELS_HANDLE_TOP, enabled).apply();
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

    private static boolean isSavedScreenActivity(@NonNull Activity activity) {
        try {
            String cls = activity.getClass().getName();
            if (cls.endsWith("SavedUrlHandlerActivity")) return true;
            Intent intent = activity.getIntent();
            if (intent != null && intent.getBooleanExtra(EXTRA_OPENED_BY_SAVED_TAB, false)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void attachToActivity(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        if (isSavedScreenActivity(activity)) {
            attachSavedScreenEnhancements(activity);
            return;
        }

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

        ensureReelsHandleAttached(activity);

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
                                                ensureTabBarAttached(a);
                                                syncReelsHandleForActivity(a);
                                            }
                                        }, LAYOUT_SYNC_THROTTLE_MS);
                                    }
                                    return;
                                }
                                capturedState.lastSyncMs = now;
                                ensureTabBarAttached(act);
                                syncReelsHandleForActivity(act);
                            }
                        }
                );
            }
        }

        MAIN_HANDLER.post(() -> {
            ensureTabBarAttached(activity);
            syncReelsHandleForActivity(activity);
        });
    }

    private static void refreshAllActivities() {
        Runnable task = () -> {
            List<Activity> snapshot = new ArrayList<>();
            synchronized (ACTIVITY_STATES) {
                snapshot.addAll(ACTIVITY_STATES.keySet());
            }
            for (Activity activity : snapshot) {
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                    if (isSavedScreenActivity(activity)) {
                        syncSavedScreenEnhancements(activity);
                    } else {
                        ensureTabBarAttached(activity);
                        syncReelsHandleForActivity(activity);
                    }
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
    // Saved screen: Persistent Tab Bar + Edge-to-Edge Zero Black Bar Fix
    // -------------------------------------------------------------------------

    private static void attachSavedScreenEnhancements(@NonNull Activity activity) {
        ActivityState state;
        synchronized (ACTIVITY_STATES) {
            state = ACTIVITY_STATES.get(activity);
            if (state == null) {
                state = new ActivityState(activity);
                ACTIVITY_STATES.put(activity, state);
            }
        }

        syncSavedScreenEnhancements(activity);

        if (!state.savedEdgeWatcherRegistered && activity.getWindow() != null) {
            final View decor = activity.getWindow().getDecorView();
            if (decor != null) {
                state.savedEdgeWatcherRegistered = true;
                final WeakReference<Activity> actRef = new WeakReference<>(activity);
                final ActivityState capturedState = state;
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
                                if (now - capturedState.lastSyncMs < 120L) {
                                    if (!capturedState.trailingPosted) {
                                        capturedState.trailingPosted = true;
                                        decor.postDelayed(() -> {
                                            capturedState.trailingPosted = false;
                                            Activity a = actRef.get();
                                            if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                                                capturedState.lastSyncMs = SystemClock.uptimeMillis();
                                                syncSavedScreenEnhancements(a);
                                            }
                                        }, 140L);
                                    }
                                    return;
                                }
                                capturedState.lastSyncMs = now;
                                syncSavedScreenEnhancements(act);
                            }
                        }
                );
                // Re-apply after fragment inflation settles so Instagram never restores a black nav bar.
                long[] delays = new long[]{80L, 260L, 650L};
                for (long delay : delays) {
                    decor.postDelayed(() -> {
                        Activity a = actRef.get();
                        if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                            syncSavedScreenEnhancements(a);
                        }
                    }, delay);
                }
            }
        }
    }

    private static void syncSavedScreenEnhancements(@NonNull Activity activity) {
        try {
            Window window = activity.getWindow();
            if (window == null) return;
            View decor = window.getDecorView();
            if (decor == null) return;

            boolean isNight = (activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;

            // 1. Force full edge-to-edge layout + transparent navigation bar (kills intermittent black bar).
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                window.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    int lightNav = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    controller.setSystemBarsAppearance(isNight ? 0 : lightNav, lightNav);
                }
            } else {
                int flags = decor.getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (isNight) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                } else {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                decor.setSystemUiVisibility(flags);
            }

            View navBg = decor.findViewById(android.R.id.navigationBarBackground);
            if (navBg != null) {
                navBg.setBackgroundColor(Color.TRANSPARENT);
                navBg.setAlpha(0f);
                if (navBg.getVisibility() != View.INVISIBLE) {
                    navBg.setVisibility(View.INVISIBLE);
                }
            }

            // 2. Match window background to Saved's actual deepest surface color (never stray black).
            View content = decor.findViewById(android.R.id.content);
            int decorH = decor.getHeight();
            int navInsetBottom = getNavBarInsetBottom(decor);
            Integer surfaceColor = findSurfaceBackgroundColor(content, isNight, decorH);
            if (surfaceColor == null) {
                surfaceColor = isNight ? 0xFF0C1014 : Color.WHITE;
            }
            ActivityState state = ACTIVITY_STATES.get(activity);
            if (state == null || state.lastSavedSurfaceColor != surfaceColor) {
                window.setBackgroundDrawable(new ColorDrawable(surfaceColor));
                if (state != null) {
                    state.lastSavedSurfaceColor = surfaceColor;
                }
            }

            // 3. Determine whether to show the persistent tab bar inside Saved.
            int tabBarId = resolveId(activity, ID_TAB_BAR);
            View nativeTabBar = tabBarId != 0 ? decor.findViewById(tabBarId) : null;
            boolean hasVisibleNativeTabBar = nativeTabBar != null
                    && nativeTabBar.getVisibility() == View.VISIBLE
                    && nativeTabBar.getHeight() > 0;

            int persistentBarReservePx = 0;
            if (!hasVisibleNativeTabBar && content instanceof FrameLayout) {
                FrameLayout contentFrame = (FrameLayout) content;
                if (isEnabled(activity)) {
                    PersistentSavedTabBarView bar = ensurePersistentSavedTabBar(
                            activity,
                            contentFrame,
                            surfaceColor,
                            isNight,
                            navInsetBottom
                    );
                    if (bar != null) {
                        persistentBarReservePx = bar.getDesiredBarHeightPx();
                    }
                } else {
                    View existing = contentFrame.findViewWithTag(PERSISTENT_SAVED_BAR_TAG);
                    if (existing != null) {
                        contentFrame.removeView(existing);
                    }
                }
            }

            // 4. Clear stray bottom margins/shadows/black bars & pad Saved scrolling grids cleanly.
            if (!hasVisibleNativeTabBar) {
                int shadowId = resolveId(activity, ID_TAB_BAR_SHADOW);
                View shadow = shadowId != 0 ? decor.findViewById(shadowId) : null;
                if (shadow != null && shadow.getVisibility() != View.GONE) {
                    shadow.setVisibility(View.GONE);
                }

                // Clear bottom padding/margin on decor's top wrapper (fixes Android non-edge-to-edge inset bar).
                if (decor instanceof ViewGroup && ((ViewGroup) decor).getChildCount() > 0) {
                    View firstChild = ((ViewGroup) decor).getChildAt(0);
                    if (firstChild != null && firstChild != navBg) {
                        if (firstChild.getPaddingBottom() > 0) {
                            firstChild.setPadding(
                                    firstChild.getPaddingLeft(),
                                    firstChild.getPaddingTop(),
                                    firstChild.getPaddingRight(),
                                    0
                            );
                        }
                        if (firstChild.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                            ViewGroup.MarginLayoutParams lp =
                                    (ViewGroup.MarginLayoutParams) firstChild.getLayoutParams();
                            if (lp.bottomMargin > 0) {
                                lp.bottomMargin = 0;
                                firstChild.setLayoutParams(lp);
                            }
                        }
                    }
                }

                if (content != null && content.getPaddingBottom() > 0) {
                    content.setPadding(
                            content.getPaddingLeft(),
                            content.getPaddingTop(),
                            content.getPaddingRight(),
                            0
                    );
                }

                int mainId = resolveId(activity, ID_LAYOUT_CONTAINER_MAIN);
                View mainContainer = mainId != 0 ? decor.findViewById(mainId) : null;
                if (mainContainer != null) {
                    if (mainContainer.getPaddingBottom() > 0) {
                        mainContainer.setPadding(
                                mainContainer.getPaddingLeft(),
                                mainContainer.getPaddingTop(),
                                mainContainer.getPaddingRight(),
                                0
                        );
                    }
                    if (mainContainer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams mlp =
                                (ViewGroup.MarginLayoutParams) mainContainer.getLayoutParams();
                        if (mlp.bottomMargin > 0) {
                            mlp.bottomMargin = 0;
                            mainContainer.setLayoutParams(mlp);
                        }
                    }
                }

                if (content instanceof ViewGroup) {
                    int minScrollPad = persistentBarReservePx > 0
                            ? persistentBarReservePx + Math.round(8f * activity.getResources().getDisplayMetrics().density)
                            : navInsetBottom;
                    cleanStrayBottomBarInSavedTree(
                            (ViewGroup) content,
                            decorH,
                            navInsetBottom,
                            minScrollPad,
                            surfaceColor,
                            0
                    );
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private static PersistentSavedTabBarView ensurePersistentSavedTabBar(
            @NonNull Activity savedActivity,
            @NonNull FrameLayout contentFrame,
            int surfaceColor,
            boolean isNight,
            int navInsetBottom
    ) {
        TabBarSnapshot snap = lastTabBarSnapshot;
        if (snap == null || snap.pillEntries.isEmpty()) {
            return null;
        }
        View existing = contentFrame.findViewWithTag(PERSISTENT_SAVED_BAR_TAG);
        PersistentSavedTabBarView bar;
        if (existing instanceof PersistentSavedTabBarView) {
            bar = (PersistentSavedTabBarView) existing;
            bar.syncSnapshot(snap, surfaceColor, isNight, navInsetBottom);
            // Keep bar above Saved content so scrolling posts pass cleanly behind it.
            int idx = contentFrame.indexOfChild(bar);
            if (idx >= 0 && idx < contentFrame.getChildCount() - 1) {
                bar.bringToFront();
            }
            return bar;
        }

        bar = new PersistentSavedTabBarView(savedActivity, snap, surfaceColor, isNight, navInsetBottom);
        bar.setTag(PERSISTENT_SAVED_BAR_TAG);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                bar.getDesiredBarHeightPx(),
                Gravity.BOTTOM
        );
        contentFrame.addView(bar, lp);
        return bar;
    }

    @Nullable
    private static Integer findSurfaceBackgroundColor(
            @Nullable View root,
            boolean isNight,
            int decorHeight
    ) {
        if (root == null) return null;
        int minHeight = decorHeight > 0 ? (decorHeight / 2) : 0;
        int[] best = new int[]{0, -1, 0}; // [found(0/1), depth, color]
        findDeepestSurfaceColor(root, isNight, minHeight, 0, best);
        return best[0] == 1 ? best[2] : null;
    }

    private static void findDeepestSurfaceColor(
            @NonNull View view,
            boolean isNight,
            int minHeight,
            int depth,
            @NonNull int[] best
    ) {
        if (depth > 8 || view.getVisibility() != View.VISIBLE) return;
        if (PERSISTENT_SAVED_BAR_TAG.equals(view.getTag())) return;
        if (minHeight > 0 && view.getHeight() > 0 && view.getHeight() < minHeight) return;

        Integer c = extractOpaqueBackgroundColor(view);
        if (c != null) {
            double lum = (0.299 * Color.red(c)
                    + 0.587 * Color.green(c)
                    + 0.114 * Color.blue(c)) / 255.0;
            boolean matchesTheme = isNight ? lum < 0.35 : lum > 0.65;
            if (matchesTheme && depth >= best[1]) {
                best[0] = 1;
                best[1] = depth;
                best[2] = c;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                findDeepestSurfaceColor(vg.getChildAt(i), isNight, minHeight, depth + 1, best);
            }
        }
    }

    private static void cleanStrayBottomBarInSavedTree(
            @NonNull ViewGroup group,
            int decorHeight,
            int navInsetBottom,
            int minScrollBottomPad,
            int surfaceColor,
            int depth
    ) {
        if (depth > 10 || decorHeight <= 0) return;
        float density = group.getResources().getDisplayMetrics().density;
        int maxBarH = Math.max(navInsetBottom, Math.round(56f * density)) + Math.round(16f * density);

        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            if (PERSISTENT_SAVED_BAR_TAG.equals(child.getTag())) continue;

            // Allow RecyclerView/scrolling grids to draw behind the transparent bottom bar / gesture pill.
            String clsName = child.getClass().getName();
            if (child instanceof ViewGroup
                    && (clsName.contains("RecyclerView") || clsName.contains("ListView"))) {
                ViewGroup vg = (ViewGroup) child;
                if (vg.getClipToPadding()) {
                    vg.setClipToPadding(false);
                }
                if (minScrollBottomPad > 0 && vg.getPaddingBottom() < minScrollBottomPad) {
                    vg.setPadding(
                            vg.getPaddingLeft(),
                            vg.getPaddingTop(),
                            vg.getPaddingRight(),
                            minScrollBottomPad
                    );
                }
            }

            // Neutralize any non-interactive solid black spacer strip pinned to the bottom edge
            // when the Saved surface itself is not pure black.
            if (surfaceColor != Color.BLACK
                    && !(child instanceof ViewGroup && ((ViewGroup) child).getChildCount() > 0)
                    && !child.isClickable()
                    && child.getHeight() > 0
                    && child.getHeight() <= maxBarH
                    && child.getWidth() >= group.getWidth() - Math.round(8f * density)) {
                int[] loc = new int[2];
                child.getLocationInWindow(loc);
                int bottom = loc[1] + child.getHeight();
                if (bottom >= decorHeight - Math.round(4f * density)) {
                    Integer bg = extractOpaqueBackgroundColor(child);
                    if (bg != null && Color.red(bg) <= 12 && Color.green(bg) <= 12 && Color.blue(bg) <= 12) {
                        child.setBackgroundColor(Color.TRANSPARENT);
                    }
                }
            }

            if (child instanceof ViewGroup) {
                cleanStrayBottomBarInSavedTree(
                        (ViewGroup) child,
                        decorHeight,
                        navInsetBottom,
                        minScrollBottomPad,
                        surfaceColor,
                        depth + 1
                );
            }
        }
    }

    private static void scrollSavedToTop(@NonNull Activity savedActivity) {
        try {
            if (savedActivity.getWindow() == null) return;
            View content = savedActivity.getWindow().getDecorView().findViewById(android.R.id.content);
            if (!(content instanceof ViewGroup)) return;
            View scrollView = findFirstVisibleRecycler((ViewGroup) content, 0);
            if (scrollView == null) return;
            try {
                Method smooth = scrollView.getClass().getMethod("smoothScrollToPosition", int.class);
                smooth.invoke(scrollView, 0);
            } catch (Throwable ignored) {
                scrollView.scrollTo(0, 0);
            }
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private static View findFirstVisibleRecycler(@NonNull ViewGroup group, int depth) {
        if (depth > 10) return null;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            if (PERSISTENT_SAVED_BAR_TAG.equals(child.getTag())) continue;
            String name = child.getClass().getName();
            if ((name.contains("RecyclerView") || name.contains("ListView"))
                    && child.getHeight() > group.getHeight() / 3) {
                return child;
            }
            if (child instanceof ViewGroup) {
                View found = findFirstVisibleRecycler((ViewGroup) child, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static int getNavBarInsetBottom(@NonNull View decor) {
        try {
            WindowInsets insets = decor.getRootWindowInsets();
            if (insets == null) return 0;
            if (Build.VERSION.SDK_INT >= 30) {
                return insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            }
            return Math.min(insets.getStableInsetBottom(), insets.getSystemWindowInsetBottom());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int getStatusBarInsetTop(@NonNull View decor) {
        try {
            WindowInsets insets = decor.getRootWindowInsets();
            if (insets == null) return 0;
            if (Build.VERSION.SDK_INT >= 30) {
                return insets.getInsets(WindowInsets.Type.statusBars()).top;
            }
            return insets.getSystemWindowInsetTop();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    // -------------------------------------------------------------------------
    // HushGram GlassTabBar exact geometry inspection (cached reflection)
    // -------------------------------------------------------------------------

    private static final class GlassGeometry {
        boolean isGlassBar;
        boolean isLiquid;
        boolean hasSplitSearch;
        float compact;
        final RectF holder = new RectF();
        final RectF circle = new RectF();
    }

    private static void readGlassGeometry(@NonNull ViewGroup tabBar, @NonNull GlassGeometry out) {
        out.isGlassBar = false;
        out.isLiquid = false;
        out.hasSplitSearch = false;
        out.compact = 0f;
        out.holder.setEmpty();
        out.circle.setEmpty();

        try {
            Drawable bg = tabBar.getBackground();
            if (bg == null) return;
            Class<?> bgCls = bg.getClass();
            String bgName = bgCls.getName();
            if (!bgName.contains("GlassTabBar")) return;
            out.isGlassBar = true;

            if (cachedPillDrawableClass != bgCls) {
                resolveGlassReflection(bgCls);
            }
            Field outerField = cachedPillOuterField;
            if (outerField == null) return;
            Object barObj = outerField.get(bg);
            if (barObj == null) return;

            Method liquidMethod = cachedBarLiquidNowMethod;
            if (liquidMethod != null) {
                Object res = liquidMethod.invoke(barObj);
                out.isLiquid = Boolean.TRUE.equals(res);
            }

            Field holderField = cachedBarHolderField;
            if (holderField != null) {
                Object h = holderField.get(barObj);
                if (h instanceof RectF) {
                    out.holder.set((RectF) h);
                }
            }

            Field circleField = cachedBarCircleField;
            if (circleField != null) {
                Object c = circleField.get(barObj);
                if (c instanceof RectF) {
                    out.circle.set((RectF) c);
                }
            }

            Field compactField = cachedBarCompactField;
            if (compactField != null) {
                out.compact = compactField.getFloat(barObj);
            }

            out.hasSplitSearch = out.isLiquid && !out.circle.isEmpty() && !out.holder.isEmpty();
        } catch (Throwable ignored) {
        }
    }

    private static void resolveGlassReflection(@NonNull Class<?> pillCls) {
        cachedPillDrawableClass = pillCls;
        cachedPillOuterField = null;
        cachedBarHolderField = null;
        cachedBarCircleField = null;
        cachedBarCompactField = null;
        cachedBarLiquidNowMethod = null;

        try {
            Field outer = null;
            for (Field f : pillCls.getDeclaredFields()) {
                if ("this$0".equals(f.getName()) || f.getType().getName().contains("GlassTabBar")) {
                    f.setAccessible(true);
                    outer = f;
                    break;
                }
            }
            if (outer == null) return;
            cachedPillOuterField = outer;

            Class<?> barCls = outer.getType();
            for (Field f : barCls.getDeclaredFields()) {
                String name = f.getName();
                if ("holder".equals(name) && f.getType() == RectF.class) {
                    f.setAccessible(true);
                    cachedBarHolderField = f;
                } else if ("circle".equals(name) && f.getType() == RectF.class) {
                    f.setAccessible(true);
                    cachedBarCircleField = f;
                } else if ("compact".equals(name) && f.getType() == float.class) {
                    f.setAccessible(true);
                    cachedBarCompactField = f;
                }
            }
            try {
                Method m = barCls.getDeclaredMethod("liquidNow");
                m.setAccessible(true);
                cachedBarLiquidNowMethod = m;
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Non-destructive tab bar attachment (ZERO tabBar.addView mutations!)
    // -------------------------------------------------------------------------

    private static void ensureTabBarAttached(@Nullable Activity activity) {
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

            lastMainActivityRef = new WeakReference<>(activity);
            lastMainTabBarRef = new WeakReference<>(tabBar);

            TabBarAttachment attachment;
            synchronized (ATTACHED_BARS) {
                attachment = ATTACHED_BARS.get(tabBar);
                if (attachment == null) {
                    attachment = new TabBarAttachment(activity, tabBar);
                    ATTACHED_BARS.put(tabBar, attachment);
                    attachment.registerListeners();
                }
            }
            attachment.syncFrame();
        } catch (Throwable ignored) {
        }
    }

    private static final class TabBarAttachment {
        final WeakReference<Activity> activityRef;
        final WeakReference<ViewGroup> tabBarRef;
        final Map<View, Float> appliedShifts = new WeakHashMap<>();
        final Map<View, Float> hiddenAvatarAlphas = new WeakHashMap<>();
        final GlassGeometry glass = new GlassGeometry();

        @Nullable
        View overlayButton;
        @Nullable
        ImageView iconView;
        @Nullable
        SavedBookmarkDrawable bookmarkDrawable;

        @Nullable
        WeakReference<View> swappedProfileTabRef;
        @Nullable
        ProfilePersonDrawable profileIconDrawable;

        @Nullable
        Drawable lastObservedBarBg;
        boolean reorderedListener;

        final ViewTreeObserver.OnPreDrawListener preDrawListener = () -> {
            syncFrame();
            return true;
        };

        TabBarAttachment(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
            this.activityRef = new WeakReference<>(activity);
            this.tabBarRef = new WeakReference<>(tabBar);
        }

        void registerListeners() {
            ViewGroup tabBar = tabBarRef.get();
            if (tabBar == null) return;
            ViewTreeObserver vto = tabBar.getViewTreeObserver();
            if (vto.isAlive()) {
                vto.addOnPreDrawListener(preDrawListener);
            }
            // Re-register once after initial layout so our OnPreDrawListener runs AFTER
            // HushGram's GlassTabBar OnPreDrawListener and BEFORE GlassTabBar draws its capsule.
            tabBar.post(this::movePreDrawListenerToEnd);
        }

        void movePreDrawListenerToEnd() {
            ViewGroup tabBar = tabBarRef.get();
            if (tabBar == null || !tabBar.isAttachedToWindow()) return;
            try {
                ViewTreeObserver vto = tabBar.getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.removeOnPreDrawListener(preDrawListener);
                    vto.addOnPreDrawListener(preDrawListener);
                }
            } catch (Throwable ignored) {
            }
        }

        void syncFrame() {
            try {
                Activity activity = activityRef.get();
                ViewGroup tabBar = tabBarRef.get();
                if (activity == null || activity.isFinishing() || activity.isDestroyed() || tabBar == null) {
                    cleanup();
                    return;
                }

                // If GlassTabBar just replaced tabBar's background drawable, ensure our
                // OnPreDrawListener sits at the end so it runs right after GlassTabBar.
                Drawable currentBg = tabBar.getBackground();
                if (currentBg != lastObservedBarBg) {
                    lastObservedBarBg = currentBg;
                    if (!reorderedListener) {
                        reorderedListener = true;
                        tabBar.post(() -> {
                            reorderedListener = false;
                            movePreDrawListenerToEnd();
                        });
                    }
                }

                if (!tabBar.isShown() || tabBar.getWidth() <= 0 || tabBar.getHeight() <= 0) {
                    hideOverlayButton();
                    return;
                }

                // Collect visible native tabs (tabBar contains ONLY native Instagram children!).
                List<View> visibleNative = new ArrayList<>();
                List<View> allNative = new ArrayList<>();
                for (int i = 0; i < tabBar.getChildCount(); i++) {
                    View child = tabBar.getChildAt(i);
                    allNative.add(child);
                    if (child.getVisibility() == View.VISIBLE && child.getWidth() > 0) {
                        visibleNative.add(child);
                    }
                }
                if (visibleNative.isEmpty()) {
                    hideOverlayButton();
                    return;
                }

                // Always sort by native layout X coordinate (exact same order as GlassTabBar.arrangeTabs).
                Collections.sort(visibleNative, Comparator.comparingInt(View::getLeft));

                // Sync profile photo -> crisp vector profile icon swap (independent of Saved tab toggle).
                int resolvedIconPx = computeTargetIconPx(activity, visibleNative);
                int resolvedIconColor = resolveIconColor(activity, tabBar);
                Paint siblingLayerPaint = findSiblingLayerPaint(activity, visibleNative);
                syncProfileIconSwap(activity, tabBar, resolvedIconPx, resolvedIconColor, siblingLayerPaint);

                if (!isEnabled(activity)) {
                    restoreNativeShifts();
                    removeOverlayButton();
                    return;
                }

                // Read HushGram GlassTabBar's exact holder / circle / compact state.
                readGlassGeometry(tabBar, glass);

                // If Liquid Glass is active but GlassTabBar hasn't populated holder yet on frame 1,
                // wait one frame so we never shift search_tab out of its circle even briefly.
                if (glass.isGlassBar && glass.isLiquid && glass.holder.isEmpty()) {
                    tabBar.postInvalidateOnAnimation();
                    return;
                }

                // Check if HushGram's Liquid Glass compact-scroll mode is fading/tucking unselected tabs.
                float peerAlpha = 1f;
                int unselectedCount = 0;
                for (View tab : allNative) {
                    if (tab.getVisibility() == View.GONE || tab.isSelected()) continue;
                    unselectedCount++;
                    if (tab.getVisibility() == View.INVISIBLE) {
                        peerAlpha = 0f;
                        break;
                    }
                    if (tab.getAlpha() < peerAlpha) {
                        peerAlpha = tab.getAlpha();
                    }
                }

                boolean compacting = glass.compact > 0.01f || (unselectedCount > 0 && peerAlpha < 0.99f);
                if (compacting) {
                    float fade = glass.compact > 0.01f ? Math.max(0f, 1f - glass.compact) : peerAlpha;
                    if (overlayButton != null) {
                        overlayButton.setAlpha(fade * tabBar.getAlpha());
                        overlayButton.setClickable(fade > 0.5f && tabBar.getAlpha() > 0.25f);
                        overlayButton.setVisibility(fade <= 0.02f ? View.INVISIBLE : View.VISIBLE);
                    }
                    return;
                }

                // Identify split Search tab cleanly from GlassTabBar's exact circle RectF.
                int searchId = resolveId(activity, ID_SEARCH_TAB);
                View splitSearch = null;
                if (glass.hasSplitSearch && searchId != 0) {
                    for (View tab : visibleNative) {
                        if (tab.getId() == searchId) {
                            splitSearch = tab;
                            break;
                        }
                    }
                }
                if (splitSearch != null) {
                    // GlassTabBar owns the floating Search circle; NEVER shift or touch it!
                    appliedShifts.remove(splitSearch);
                }

                List<View> pillTabs = new ArrayList<>(visibleNative.size());
                for (View tab : visibleNative) {
                    if (tab != splitSearch) {
                        pillTabs.add(tab);
                    }
                }
                if (pillTabs.isEmpty()) {
                    hideOverlayButton();
                    return;
                }

                float density = tabBar.getResources().getDisplayMetrics().density;
                float innerPx = GLASS_INNER_DP * density;

                // Compute exact horizontal & vertical span of the pill holding pillTabs.
                float spanLeft;
                float spanRight;
                float slotTop;
                float slotH;

                if (glass.isLiquid && !glass.holder.isEmpty()) {
                    spanLeft = glass.holder.left + innerPx;
                    spanRight = glass.holder.right - innerPx;
                    slotTop = glass.holder.top;
                    slotH = glass.holder.height();
                } else {
                    spanLeft = tabBar.getPaddingLeft();
                    spanRight = tabBar.getWidth() - tabBar.getPaddingRight();
                    View refTab = pillTabs.get(0);
                    int refH = refTab.getHeight();
                    if (refH > 0) {
                        slotTop = refTab.getTop();
                        slotH = refH;
                    } else {
                        slotTop = tabBar.getPaddingTop();
                        slotH = Math.max(1f, tabBar.getHeight() - tabBar.getPaddingTop() - tabBar.getPaddingBottom());
                    }
                }

                float spanW = spanRight - spanLeft;
                if (spanW <= 0f || slotH <= 0f) {
                    hideOverlayButton();
                    return;
                }

                int n = pillTabs.size();
                int totalSlots = n + 1;
                float slotW = spanW / totalSlots;
                String position = getPosition(activity);
                int targetSlot = computeTargetSlot(activity, pillTabs, position);

                // Shift ONLY native pillTabs via translationX (NEVER touch splitSearch or tabBar children!).
                for (int k = 0; k < n; k++) {
                    View tab = pillTabs.get(k);
                    int slot = k < targetSlot ? k : k + 1;
                    float desiredCenter = spanLeft + (slot + 0.5f) * slotW;
                    float rawCenter = (tab.getLeft() + tab.getRight()) * 0.5f;
                    float shift = Math.round(desiredCenter - rawCenter);
                    if (Math.abs(tab.getTranslationX() - shift) > 0.5f) {
                        tab.setTranslationX(shift);
                    }
                    appliedShifts.put(tab, shift);
                }

                int btnW = Math.max(1, Math.round(slotW));
                int btnH = Math.max(1, Math.round(slotH));

                View button = ensureOverlayButton(activity, tabBar, btnW, btnH);
                if (button == null) return;

                ViewGroup.LayoutParams lp = button.getLayoutParams();
                if (lp != null && (lp.width != btnW || lp.height != btnH)) {
                    lp.width = btnW;
                    lp.height = btnH;
                    button.setLayoutParams(lp);
                }

                float localLeft = spanLeft + targetSlot * slotW;
                float localTop = slotTop;

                // Mirror tabBar's exact position and scale (e.g. GlassTabBar scroll hide/shrink).
                float scaleX = tabBar.getScaleX();
                float scaleY = tabBar.getScaleY();
                float pivotX = tabBar.getPivotX();
                float pivotY = tabBar.getPivotY();

                float localCenterX = localLeft + btnW * 0.5f;
                float localCenterY = localTop + btnH * 0.5f;

                ViewParent buttonParent = button.getParent();
                float targetX;
                float targetY;
                if (buttonParent == tabBar.getParent()) {
                    float scaledCenterX = pivotX + (localCenterX - pivotX) * scaleX;
                    float scaledCenterY = pivotY + (localCenterY - pivotY) * scaleY;
                    targetX = tabBar.getX() + scaledCenterX - btnW * 0.5f;
                    targetY = tabBar.getY() + scaledCenterY - btnH * 0.5f;
                } else {
                    int[] barLoc = new int[2];
                    int[] parentLoc = new int[2];
                    tabBar.getLocationInWindow(barLoc);
                    if (buttonParent instanceof View) {
                        ((View) buttonParent).getLocationInWindow(parentLoc);
                    }
                    targetX = (barLoc[0] - parentLoc[0]) + localCenterX * scaleX - btnW * 0.5f;
                    targetY = (barLoc[1] - parentLoc[1]) + localCenterY * scaleY - btnH * 0.5f;
                }

                if (Math.abs(button.getX() - targetX) > 0.5f) button.setX(targetX);
                if (Math.abs(button.getY() - targetY) > 0.5f) button.setY(targetY);
                if (button.getScaleX() != scaleX) button.setScaleX(scaleX);
                if (button.getScaleY() != scaleY) button.setScaleY(scaleY);

                float alpha = tabBar.getAlpha();
                if (button.getAlpha() != alpha) button.setAlpha(alpha);
                if (button.getVisibility() != View.VISIBLE) button.setVisibility(View.VISIBLE);
                button.setClickable(alpha > 0.25f);
                button.setElevation(tabBar.getElevation());
                button.setTranslationZ(tabBar.getTranslationZ() + 0.5f);

                syncOverlayIconStyle(resolvedIconPx, resolvedIconColor, siblingLayerPaint);
            } catch (Throwable ignored) {
            }
        }

        private void syncProfileIconSwap(
                @NonNull Activity activity,
                @NonNull ViewGroup tabBar,
                int iconPx,
                int iconColor,
                @Nullable Paint siblingLayerPaint
        ) {
            int profileId = resolveId(activity, ID_PROFILE_TAB);
            View profileTab = profileId != 0 ? tabBar.findViewById(profileId) : null;

            if (!isSwapProfileIconEnabled(activity) || profileTab == null) {
                restoreProfileAvatar();
                return;
            }

            View prevProfile = swappedProfileTabRef != null ? swappedProfileTabRef.get() : null;
            if (prevProfile != null && prevProfile != profileTab) {
                restoreProfileAvatar();
            }

            float density = activity.getResources().getDisplayMetrics().density;
            int avatarId = resolveId(activity, ID_TAB_AVATAR);
            int iconId = resolveId(activity, ID_TAB_ICON);

            // Hide original profile photo/ring inside profile_tab while preserving tiny notification dots.
            hideProfileAvatarChildren(profileTab, avatarId, iconId, density);

            if (profileIconDrawable == null) {
                profileIconDrawable = new ProfilePersonDrawable(density);
            }
            if (prevProfile != profileTab) {
                try {
                    profileTab.getOverlay().add(profileIconDrawable);
                    swappedProfileTabRef = new WeakReference<>(profileTab);
                } catch (Throwable ignored) {
                }
            }

            int pw = profileTab.getWidth();
            int ph = profileTab.getHeight();
            if (pw > 0 && ph > 0) {
                int half = iconPx / 2;
                int cx = pw / 2;
                int cy = ph / 2;
                Rect bounds = profileIconDrawable.getBounds();
                if (bounds.left != cx - half || bounds.top != cy - half
                        || bounds.right != cx - half + iconPx || bounds.bottom != cy - half + iconPx) {
                    profileIconDrawable.setBounds(cx - half, cy - half, cx - half + iconPx, cy - half + iconPx);
                }
            }
            profileIconDrawable.setColor(iconColor);
            profileIconDrawable.setSelectedState(profileTab.isSelected());
            ColorFilter cf = siblingLayerPaint != null ? siblingLayerPaint.getColorFilter() : null;
            profileIconDrawable.setColorFilter(cf);
        }

        private void hideProfileAvatarChildren(
                @NonNull View root,
                int avatarId,
                int iconId,
                float density
        ) {
            if (!(root instanceof ViewGroup)) return;
            ViewGroup vg = (ViewGroup) root;
            int badgeMaxPx = Math.round(12f * density);
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                int cid = child.getId();
                boolean isExplicitAvatar = (avatarId != 0 && cid == avatarId)
                        || (iconId != 0 && cid == iconId);
                if (!isExplicitAvatar && isLikelyBadgeView(child, badgeMaxPx)) {
                    continue;
                }
                if (isExplicitAvatar || child instanceof ImageView) {
                    if (!hiddenAvatarAlphas.containsKey(child)) {
                        hiddenAvatarAlphas.put(child, child.getAlpha());
                    }
                    if (child.getAlpha() != 0f) {
                        child.setAlpha(0f);
                    }
                } else if (child instanceof ViewGroup) {
                    hideProfileAvatarChildren(child, avatarId, iconId, density);
                }
            }
        }

        private boolean isLikelyBadgeView(@NonNull View view, int badgeMaxPx) {
            try {
                int id = view.getId();
                if (id != View.NO_ID && id != 0) {
                    String name = view.getResources().getResourceEntryName(id);
                    if (name != null) {
                        String lower = name.toLowerCase();
                        if (lower.contains("badge") || lower.contains("notification") || lower.contains("dot")) {
                            return true;
                        }
                    }
                }
                int w = view.getWidth();
                int h = view.getHeight();
                if (w > 0 && h > 0 && w <= badgeMaxPx && h <= badgeMaxPx) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        void restoreProfileAvatar() {
            View prev = swappedProfileTabRef != null ? swappedProfileTabRef.get() : null;
            if (prev != null && profileIconDrawable != null) {
                try {
                    prev.getOverlay().remove(profileIconDrawable);
                } catch (Throwable ignored) {
                }
            }
            swappedProfileTabRef = null;
            for (Map.Entry<View, Float> e : new ArrayList<>(hiddenAvatarAlphas.entrySet())) {
                View v = e.getKey();
                Float orig = e.getValue();
                if (v != null && orig != null) {
                    v.setAlpha(orig);
                }
            }
            hiddenAvatarAlphas.clear();
        }

        private int computeTargetSlot(
                @NonNull Activity activity,
                @NonNull List<View> pillTabs,
                @NonNull String position
        ) {
            int n = pillTabs.size();
            if (n == 0) return 0;

            if (POS_START.equals(position)) return 0;
            if (POS_END.equals(position)) return n;
            if (POS_MIDDLE.equals(position)) return n / 2;

            if (POS_AFTER_HOME.equals(position)) {
                int homeId = resolveId(activity, ID_FEED_TAB);
                int idx = indexOfId(pillTabs, homeId);
                return idx >= 0 ? idx + 1 : Math.min(1, n);
            }
            if (POS_AFTER_SEARCH.equals(position)) {
                int searchId = resolveId(activity, ID_SEARCH_TAB);
                int idx = indexOfId(pillTabs, searchId);
                return idx >= 0 ? idx + 1 : Math.min(2, n);
            }

            // Default: POS_BEFORE_PROFILE
            int profileId = resolveId(activity, ID_PROFILE_TAB);
            int profileIdx = indexOfId(pillTabs, profileId);
            if (profileIdx >= 0) return profileIdx;
            return Math.max(0, n - 1);
        }

        @Nullable
        private View ensureOverlayButton(
                @NonNull Activity activity,
                @NonNull ViewGroup tabBar,
                int btnW,
                int btnH
        ) {
            ViewGroup host = resolveOverlayHost(activity, tabBar);
            if (host == null) return null;

            if (overlayButton != null && overlayButton.getParent() == host) {
                // Keep our overlay button right after tabBar (above tabBar, below bottom sheets).
                if (host == tabBar.getParent()) {
                    int barIdx = host.indexOfChild(tabBar);
                    int btnIdx = host.indexOfChild(overlayButton);
                    if (barIdx >= 0 && btnIdx < barIdx) {
                        host.removeView(overlayButton);
                        host.addView(overlayButton, Math.min(barIdx + 1, host.getChildCount()));
                    }
                }
                return overlayButton;
            }

            removeOverlayButton();

            FrameLayout container = new FrameLayout(activity);
            container.setTag(SAVED_TAB_TAG);
            container.setClickable(true);
            container.setFocusable(true);
            container.setContentDescription("Saved");
            // Explicitly null background: zero edge artifacts, zero black bar, zero ripple clipping.
            container.setBackground(null);
            container.setClipChildren(false);
            container.setClipToPadding(false);

            float density = activity.getResources().getDisplayMetrics().density;
            int defaultIconPx = Math.round(24f * density);

            ImageView iv = new ImageView(activity);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            iv.setLayoutParams(new FrameLayout.LayoutParams(
                    defaultIconPx,
                    defaultIconPx,
                    Gravity.CENTER
            ));

            SavedBookmarkDrawable drawable = new SavedBookmarkDrawable(density);
            drawable.setColor(resolveIconColor(activity, tabBar));
            iv.setImageDrawable(drawable);
            container.addView(iv);

            container.setOnTouchListener((v, event) -> {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    iv.animate().scaleX(0.86f).scaleY(0.86f).setDuration(80L).start();
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    iv.animate().scaleX(1f).scaleY(1f).setDuration(120L).start();
                }
                return false;
            });

            final WeakReference<Activity> actRef = new WeakReference<>(activity);
            final WeakReference<ViewGroup> barRef = new WeakReference<>(tabBar);
            container.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                Activity act = actRef.get();
                ViewGroup bar = barRef.get();
                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                    if (bar != null) {
                        captureTabBarSnapshot(act, bar);
                    }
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

            int insertIdx = host.getChildCount();
            if (host == tabBar.getParent()) {
                int barIdx = host.indexOfChild(tabBar);
                if (barIdx >= 0) {
                    insertIdx = Math.min(barIdx + 1, host.getChildCount());
                }
            }
            host.addView(container, insertIdx, new ViewGroup.LayoutParams(btnW, btnH));

            overlayButton = container;
            iconView = iv;
            bookmarkDrawable = drawable;
            return container;
        }

        @Nullable
        private ViewGroup resolveOverlayHost(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
            ViewParent p = tabBar.getParent();
            if (p instanceof FrameLayout
                    || p instanceof RelativeLayout
                    || (p instanceof ViewGroup && p.getClass().getName().contains("CoordinatorLayout"))) {
                return (ViewGroup) p;
            }
            if (activity.getWindow() != null && activity.getWindow().getDecorView() instanceof ViewGroup) {
                return (ViewGroup) activity.getWindow().getDecorView();
            }
            return null;
        }

        private int computeTargetIconPx(@NonNull Activity activity, @NonNull List<View> tabs) {
            float density = activity.getResources().getDisplayMetrics().density;
            int minPx = Math.round(20f * density);
            int maxPx = Math.round(32f * density);
            int targetPx = Math.round(24f * density);

            int tabIconId = resolveId(activity, ID_TAB_ICON);
            if (tabIconId == 0) return targetPx;

            ImageView siblingIcon = null;
            for (View tab : tabs) {
                View found = tab.findViewById(tabIconId);
                if (found instanceof ImageView && found.isShown()) {
                    siblingIcon = (ImageView) found;
                    break;
                }
            }
            if (siblingIcon == null) return targetPx;

            int baseSize = Math.max(siblingIcon.getWidth(), siblingIcon.getHeight());
            float extraScale = Math.abs(siblingIcon.getScaleX());
            if (extraScale <= 0.1f) extraScale = 1f;

            if (siblingIcon.getScaleType() == ImageView.ScaleType.MATRIX
                    && siblingIcon.getDrawable() != null
                    && siblingIcon.getDrawable().getIntrinsicWidth() > 0) {
                Matrix m = siblingIcon.getImageMatrix();
                m.getValues(MATRIX_VALUES);
                float mx = Math.abs(MATRIX_VALUES[Matrix.MSCALE_X]);
                if (mx > 0.1f) {
                    int renderedW = Math.round(siblingIcon.getDrawable().getIntrinsicWidth() * mx);
                    if (renderedW >= minPx && renderedW <= maxPx) {
                        return renderedW;
                    }
                }
            } else if (baseSize >= minPx && baseSize <= maxPx) {
                return Math.max(minPx, Math.min(maxPx, Math.round(baseSize * extraScale)));
            }
            return targetPx;
        }

        @Nullable
        private Paint findSiblingLayerPaint(@NonNull Activity activity, @NonNull List<View> tabs) {
            int tabIconId = resolveId(activity, ID_TAB_ICON);
            if (tabIconId == 0) return null;
            for (View tab : tabs) {
                View found = tab.findViewById(tabIconId);
                if (found instanceof ImageView && found.isShown()
                        && found.getLayerType() == View.LAYER_TYPE_HARDWARE) {
                    Paint p = extractLayerPaint(found);
                    if (p != null && p.getColorFilter() != null) {
                        return p;
                    }
                }
            }
            return null;
        }

        private void syncOverlayIconStyle(
                int targetPx,
                int iconColor,
                @Nullable Paint siblingLayerPaint
        ) {
            if (iconView == null || bookmarkDrawable == null) return;
            ViewGroup.LayoutParams lp = iconView.getLayoutParams();
            if (lp != null && (lp.width != targetPx || lp.height != targetPx)) {
                lp.width = targetPx;
                lp.height = targetPx;
                iconView.setLayoutParams(lp);
            }

            if (siblingLayerPaint != null && siblingLayerPaint.getColorFilter() != null) {
                iconView.setLayerType(View.LAYER_TYPE_HARDWARE, siblingLayerPaint);
            } else if (iconView.getLayerType() != View.LAYER_TYPE_NONE) {
                iconView.setLayerPaint(null);
                iconView.setLayerType(View.LAYER_TYPE_NONE, null);
            }

            bookmarkDrawable.setColor(iconColor);
        }

        void restoreNativeShifts() {
            for (Map.Entry<View, Float> entry : new ArrayList<>(appliedShifts.entrySet())) {
                View tab = entry.getKey();
                Float ours = entry.getValue();
                if (tab != null && ours != null && Math.abs(tab.getTranslationX() - ours) < 0.5f) {
                    tab.setTranslationX(0f);
                }
            }
            appliedShifts.clear();
        }

        void hideOverlayButton() {
            if (overlayButton != null && overlayButton.getVisibility() != View.GONE) {
                overlayButton.setVisibility(View.GONE);
            }
        }

        void removeOverlayButton() {
            if (overlayButton != null) {
                ViewParent p = overlayButton.getParent();
                if (p instanceof ViewGroup) {
                    ((ViewGroup) p).removeView(overlayButton);
                }
                overlayButton = null;
                iconView = null;
                bookmarkDrawable = null;
            }
        }

        void cleanup() {
            ViewGroup tabBar = tabBarRef.get();
            if (tabBar != null) {
                try {
                    if (tabBar.getViewTreeObserver().isAlive()) {
                        tabBar.getViewTreeObserver().removeOnPreDrawListener(preDrawListener);
                    }
                } catch (Throwable ignored) {
                }
            }
            restoreNativeShifts();
            restoreProfileAvatar();
            removeOverlayButton();
        }
    }

    // -------------------------------------------------------------------------
    // Tab Bar Snapshot & Persistent Saved Tab Bar View
    // -------------------------------------------------------------------------

    private static final class TabSnapshotEntry {
        final int tabId;
        final boolean isSaved;
        final boolean isProfile;
        @Nullable
        final CharSequence contentDescription;
        @Nullable
        final Drawable.ConstantState iconState;

        TabSnapshotEntry(
                int tabId,
                boolean isSaved,
                boolean isProfile,
                @Nullable CharSequence contentDescription,
                @Nullable Drawable.ConstantState iconState
        ) {
            this.tabId = tabId;
            this.isSaved = isSaved;
            this.isProfile = isProfile;
            this.contentDescription = contentDescription;
            this.iconState = iconState;
        }
    }

    private static final class TabBarSnapshot {
        final int barWidth;
        final int barHeight;
        final int padLeft;
        final int padTop;
        final int padRight;
        final int padBottom;
        final boolean isGlassBar;
        final boolean isLiquid;
        final boolean hasSplitSearch;
        final RectF holderRect = new RectF();
        final RectF circleRect = new RectF();
        final boolean darkSurface;
        final int iconColor;
        final int iconSizePx;
        final int savedSlotIndex;
        final List<TabSnapshotEntry> pillEntries = new ArrayList<>();
        @Nullable
        TabSnapshotEntry splitSearchEntry;

        TabBarSnapshot(
                int barWidth,
                int barHeight,
                int padLeft,
                int padTop,
                int padRight,
                int padBottom,
                boolean isGlassBar,
                boolean isLiquid,
                boolean hasSplitSearch,
                boolean darkSurface,
                int iconColor,
                int iconSizePx,
                int savedSlotIndex
        ) {
            this.barWidth = barWidth;
            this.barHeight = barHeight;
            this.padLeft = padLeft;
            this.padTop = padTop;
            this.padRight = padRight;
            this.padBottom = padBottom;
            this.isGlassBar = isGlassBar;
            this.isLiquid = isLiquid;
            this.hasSplitSearch = hasSplitSearch;
            this.darkSurface = darkSurface;
            this.iconColor = iconColor;
            this.iconSizePx = iconSizePx;
            this.savedSlotIndex = savedSlotIndex;
        }
    }

    private static void captureTabBarSnapshot(@NonNull Activity activity, @NonNull ViewGroup tabBar) {
        try {
            if (tabBar.getWidth() <= 0 || tabBar.getHeight() <= 0) return;
            GlassGeometry g = new GlassGeometry();
            readGlassGeometry(tabBar, g);

            List<View> visible = new ArrayList<>();
            for (int i = 0; i < tabBar.getChildCount(); i++) {
                View child = tabBar.getChildAt(i);
                if (child.getVisibility() == View.VISIBLE && child.getWidth() > 0) {
                    visible.add(child);
                }
            }
            if (visible.isEmpty()) return;
            Collections.sort(visible, Comparator.comparingInt(View::getLeft));

            int searchId = resolveId(activity, ID_SEARCH_TAB);
            int profileId = resolveId(activity, ID_PROFILE_TAB);
            int iconId = resolveId(activity, ID_TAB_ICON);
            int avatarId = resolveId(activity, ID_TAB_AVATAR);

            View splitSearch = null;
            if (g.hasSplitSearch && searchId != 0) {
                for (View v : visible) {
                    if (v.getId() == searchId) {
                        splitSearch = v;
                        break;
                    }
                }
            }

            List<View> pillTabs = new ArrayList<>();
            for (View v : visible) {
                if (v != splitSearch) pillTabs.add(v);
            }

            String position = getPosition(activity);
            int savedSlot = computeStaticTargetSlot(activity, pillTabs, position);

            boolean dark = isDarkTabBarSurface(activity, tabBar);
            int iconColor = resolveIconColor(activity, tabBar);
            float density = activity.getResources().getDisplayMetrics().density;
            int iconPx = Math.round(24f * density);
            if (iconId != 0) {
                for (View v : pillTabs) {
                    View iv = v.findViewById(iconId);
                    if (iv instanceof ImageView && iv.getWidth() > 0) {
                        int sz = Math.max(iv.getWidth(), iv.getHeight());
                        if (sz >= Math.round(20f * density) && sz <= Math.round(32f * density)) {
                            iconPx = sz;
                            break;
                        }
                    }
                }
            }

            TabBarSnapshot snap = new TabBarSnapshot(
                    tabBar.getWidth(),
                    tabBar.getHeight(),
                    tabBar.getPaddingLeft(),
                    tabBar.getPaddingTop(),
                    tabBar.getPaddingRight(),
                    tabBar.getPaddingBottom(),
                    g.isGlassBar,
                    g.isLiquid,
                    splitSearch != null,
                    dark,
                    iconColor,
                    iconPx,
                    savedSlot
            );
            snap.holderRect.set(g.holder);
            snap.circleRect.set(g.circle);

            for (int k = 0; k <= pillTabs.size(); k++) {
                if (k == savedSlot) {
                    snap.pillEntries.add(new TabSnapshotEntry(0, true, false, "Saved", null));
                }
                if (k < pillTabs.size()) {
                    View tab = pillTabs.get(k);
                    boolean isProf = profileId != 0 && tab.getId() == profileId;
                    Drawable.ConstantState cs = extractTabIconState(tab, iconId, avatarId);
                    snap.pillEntries.add(new TabSnapshotEntry(
                            tab.getId(),
                            false,
                            isProf,
                            tab.getContentDescription(),
                            cs
                    ));
                }
            }

            if (splitSearch != null) {
                Drawable.ConstantState cs = extractTabIconState(splitSearch, iconId, avatarId);
                snap.splitSearchEntry = new TabSnapshotEntry(
                        splitSearch.getId(),
                        false,
                        false,
                        splitSearch.getContentDescription(),
                        cs
                );
            }

            lastTabBarSnapshot = snap;
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private static Drawable.ConstantState extractTabIconState(@NonNull View tab, int iconId, int avatarId) {
        try {
            View v = iconId != 0 ? tab.findViewById(iconId) : null;
            if (v == null && avatarId != 0) v = tab.findViewById(avatarId);
            if (v instanceof ImageView) {
                Drawable d = ((ImageView) v).getDrawable();
                if (d != null) return d.getConstantState();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int computeStaticTargetSlot(
            @NonNull Activity activity,
            @NonNull List<View> pillTabs,
            @NonNull String position
    ) {
        int n = pillTabs.size();
        if (n == 0) return 0;
        if (POS_START.equals(position)) return 0;
        if (POS_END.equals(position)) return n;
        if (POS_MIDDLE.equals(position)) return n / 2;
        if (POS_AFTER_HOME.equals(position)) {
            int homeId = resolveId(activity, ID_FEED_TAB);
            int idx = indexOfId(pillTabs, homeId);
            return idx >= 0 ? idx + 1 : Math.min(1, n);
        }
        if (POS_AFTER_SEARCH.equals(position)) {
            int searchId = resolveId(activity, ID_SEARCH_TAB);
            int idx = indexOfId(pillTabs, searchId);
            return idx >= 0 ? idx + 1 : Math.min(2, n);
        }
        int profileId = resolveId(activity, ID_PROFILE_TAB);
        int profileIdx = indexOfId(pillTabs, profileId);
        return profileIdx >= 0 ? profileIdx : Math.max(0, n - 1);
    }

    /**
     * Persistent bottom tab bar hosted inside {@code SavedUrlHandlerActivity} so switching to Saved
     * keeps the exact same bottom navigation bar (Liquid Glass / Glass / flat) visible and lets
     * tapping any tab switch right back to that tab in {@code InstagramMainActivity}.
     */
    private static final class PersistentSavedTabBarView extends FrameLayout {

        private final WeakReference<Activity> savedActivityRef;
        private TabBarSnapshot snap;
        private int surfaceColor;
        private boolean isNight;
        private int navInsetBottom;

        private final Paint pillFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint capsuleFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint capsuleStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final RectF pillRect = new RectF();
        private final RectF circleRect = new RectF();
        private final RectF capsuleRect = new RectF();
        private final RectF tmpStrokeRect = new RectF();
        private float lastSheenTop = Float.NaN;
        private float lastSheenBottom = Float.NaN;
        private boolean lastSheenDark;
        private final List<View> pillItemViews = new ArrayList<>();
        @Nullable
        private View searchCircleView;

        PersistentSavedTabBarView(
                @NonNull Activity savedActivity,
                @NonNull TabBarSnapshot snap,
                int surfaceColor,
                boolean isNight,
                int navInsetBottom
        ) {
            super(savedActivity);
            this.savedActivityRef = new WeakReference<>(savedActivity);
            this.snap = snap;
            this.surfaceColor = surfaceColor;
            this.isNight = isNight;
            this.navInsetBottom = navInsetBottom;

            setWillNotDraw(false);
            setClipChildren(false);
            setClipToPadding(false);
            setElevation(10f * getResources().getDisplayMetrics().density);

            pillStrokePaint.setStyle(Paint.Style.STROKE);
            capsuleStrokePaint.setStyle(Paint.Style.STROKE);

            rebuildChildren();
            updatePaints();
        }

        int getDesiredBarHeightPx() {
            float density = getResources().getDisplayMetrics().density;
            if (snap.barHeight > 0) {
                return snap.barHeight;
            }
            return Math.round(56f * density) + navInsetBottom;
        }

        void syncSnapshot(
                @NonNull TabBarSnapshot newSnap,
                int newSurfaceColor,
                boolean newIsNight,
                int newNavInsetBottom
        ) {
            boolean needRebuild = this.snap != newSnap;
            this.snap = newSnap;
            this.surfaceColor = newSurfaceColor;
            this.isNight = newIsNight;
            this.navInsetBottom = newNavInsetBottom;

            ViewGroup.LayoutParams lp = getLayoutParams();
            int wantedH = getDesiredBarHeightPx();
            if (lp != null && lp.height != wantedH) {
                lp.height = wantedH;
                setLayoutParams(lp);
            }
            if (needRebuild) {
                rebuildChildren();
            }
            updatePaints();
            requestLayout();
            invalidate();
        }

        private void updatePaints() {
            float density = getResources().getDisplayMetrics().density;
            boolean dark = isNight || snap.darkSurface;

            if (snap.isGlassBar) {
                pillFillPaint.setColor(dark ? 0xD9181B20 : 0xE8F3F4F7);
                pillStrokePaint.setColor(dark ? 0x30FFFFFF : 0x24000000);
                pillStrokePaint.setStrokeWidth(Math.max(1f, density));

                capsuleFillPaint.setColor(dark ? 0x3DFFFFFF : 0x22000000);
                capsuleStrokePaint.setColor(dark ? 0x38FFFFFF : 0x1F000000);
                capsuleStrokePaint.setStrokeWidth(Math.max(1f, density * 0.9f));
            } else {
                pillFillPaint.setColor(surfaceColor);
                dividerPaint.setColor(dark ? 0x22FFFFFF : 0x1A000000);
                dividerPaint.setStrokeWidth(Math.max(1f, density * 0.75f));
            }
        }

        private void rebuildChildren() {
            removeAllViews();
            pillItemViews.clear();
            searchCircleView = null;

            Context ctx = getContext();
            float density = ctx.getResources().getDisplayMetrics().density;
            int iconColor = isNight ? 0xFFF5F5F5 : 0xFF0C1014;
            iconColor = applyHushgramAccentIfPresent(iconColor);
            boolean swapProfile = isSwapProfileIconEnabled(ctx);

            for (TabSnapshotEntry entry : snap.pillEntries) {
                View btn = createTabButton(ctx, entry, iconColor, density, swapProfile);
                pillItemViews.add(btn);
                addView(btn, new LayoutParams(1, 1));
            }

            if (snap.hasSplitSearch && snap.splitSearchEntry != null) {
                searchCircleView = createTabButton(ctx, snap.splitSearchEntry, iconColor, density, swapProfile);
                addView(searchCircleView, new LayoutParams(1, 1));
            }
        }

        private View createTabButton(
                @NonNull Context ctx,
                @NonNull TabSnapshotEntry entry,
                int iconColor,
                float density,
                boolean swapProfile
        ) {
            FrameLayout holder = new FrameLayout(ctx);
            holder.setClickable(true);
            holder.setFocusable(true);
            holder.setBackground(null);
            if (entry.contentDescription != null) {
                holder.setContentDescription(entry.contentDescription);
            }

            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            int iconPx = Math.max(Math.round(20f * density), snap.iconSizePx);
            iv.setLayoutParams(new FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER));

            if (entry.isSaved) {
                SavedBookmarkDrawable d = new SavedBookmarkDrawable(density);
                d.setColor(iconColor);
                d.setSelectedState(true);
                iv.setImageDrawable(d);
            } else if (entry.isProfile && swapProfile) {
                ProfilePersonDrawable d = new ProfilePersonDrawable(density);
                d.setColor(iconColor);
                d.setSelectedState(false);
                iv.setImageDrawable(d);
            } else if (entry.iconState != null) {
                Drawable cloned = entry.iconState.newDrawable(ctx.getResources()).mutate();
                cloned.setState(new int[]{android.R.attr.state_enabled});
                if (!entry.isProfile) {
                    cloned.setColorFilter(new PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN));
                }
                iv.setImageDrawable(cloned);
            } else {
                // Clean fallback glyph if a drawable state wasn't clonable.
                ProfilePersonDrawable d = new ProfilePersonDrawable(density);
                d.setColor(iconColor);
                iv.setImageDrawable(d);
            }
            holder.addView(iv);

            holder.setOnTouchListener((v, event) -> {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    iv.animate().scaleX(0.86f).scaleY(0.86f).setDuration(80L).start();
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    iv.animate().scaleX(1f).scaleY(1f).setDuration(120L).start();
                }
                return false;
            });

            holder.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                Activity savedAct = savedActivityRef.get();
                if (savedAct == null || savedAct.isFinishing() || savedAct.isDestroyed()) return;
                if (entry.isSaved) {
                    scrollSavedToTop(savedAct);
                } else {
                    switchBackToMainTab(savedAct, entry.tabId);
                }
            });

            if (entry.isSaved) {
                holder.setOnLongClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    Activity savedAct = savedActivityRef.get();
                    if (savedAct != null && !savedAct.isFinishing() && !savedAct.isDestroyed()) {
                        showQuickSettingsDialog(savedAct);
                    }
                    return true;
                });
            }

            return holder;
        }

        private void computeGeometry(int w, int h) {
            float density = getResources().getDisplayMetrics().density;
            float sx = snap.barWidth > 0 ? (w / (float) snap.barWidth) : 1f;
            float sy = snap.barHeight > 0 ? (h / (float) snap.barHeight) : 1f;

            if (snap.isGlassBar && !snap.holderRect.isEmpty()) {
                pillRect.set(
                        snap.holderRect.left * sx,
                        snap.holderRect.top * sy,
                        snap.holderRect.right * sx,
                        snap.holderRect.bottom * sy
                );
            } else if (snap.isGlassBar) {
                float outer = Math.max(12f * density, snap.padLeft - GLASS_INNER_DP * density);
                float bottomPad = Math.max(navInsetBottom + 8f * density, snap.padBottom);
                float pillH = Math.min(Math.round(56f * density), Math.max(Math.round(44f * density), h - bottomPad - 4f * density));
                float top = Math.max(2f * density, h - bottomPad - pillH);
                pillRect.set(outer, top, w - outer, top + pillH);
            } else {
                pillRect.set(0f, 0f, w, h);
            }

            if (snap.hasSplitSearch && !snap.circleRect.isEmpty()) {
                circleRect.set(
                        snap.circleRect.left * sx,
                        snap.circleRect.top * sy,
                        snap.circleRect.right * sx,
                        snap.circleRect.bottom * sy
                );
            } else {
                circleRect.setEmpty();
            }

            // Compute active capsule around the Saved slot.
            int count = pillItemViews.size();
            if (snap.isGlassBar && count > 0 && snap.savedSlotIndex >= 0 && snap.savedSlotIndex < count) {
                float inner = GLASS_INNER_DP * density;
                float spanLeft = pillRect.left + inner;
                float spanRight = pillRect.right - inner;
                float slotW = (spanRight - spanLeft) / count;
                float inset = 4f * density;
                float cLeft = Math.max(pillRect.left + inset, spanLeft + snap.savedSlotIndex * slotW - 2f * density);
                float cRight = Math.min(pillRect.right - inset, spanLeft + (snap.savedSlotIndex + 1) * slotW + 2f * density);
                capsuleRect.set(cLeft, pillRect.top + inset, cRight, pillRect.bottom - inset);
            } else {
                capsuleRect.setEmpty();
            }
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) return;

            computeGeometry(w, h);
            float density = getResources().getDisplayMetrics().density;

            int count = pillItemViews.size();
            if (count > 0) {
                float inner = snap.isGlassBar ? GLASS_INNER_DP * density : 0f;
                float spanLeft = snap.isGlassBar ? (pillRect.left + inner) : snap.padLeft;
                float spanRight = snap.isGlassBar ? (pillRect.right - inner) : (w - snap.padRight);
                float itemTop = snap.isGlassBar ? pillRect.top : 0f;
                float itemBottom = snap.isGlassBar ? pillRect.bottom : Math.max(1f, h - navInsetBottom);
                float slotW = Math.max(1f, (spanRight - spanLeft) / count);

                int childH = Math.max(1, Math.round(itemBottom - itemTop));
                int childW = Math.max(1, Math.round(slotW));

                for (int i = 0; i < count; i++) {
                    View v = pillItemViews.get(i);
                    int cl = Math.round(spanLeft + i * slotW);
                    int ct = Math.round(itemTop);
                    v.measure(
                            MeasureSpec.makeMeasureSpec(childW, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(childH, MeasureSpec.EXACTLY)
                    );
                    v.layout(cl, ct, cl + childW, ct + childH);
                }
            }

            if (searchCircleView != null && !circleRect.isEmpty()) {
                int cw = Math.max(1, Math.round(circleRect.width()));
                int ch = Math.max(1, Math.round(circleRect.height()));
                int cl = Math.round(circleRect.left);
                int ct = Math.round(circleRect.top);
                searchCircleView.measure(
                        MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY)
                );
                searchCircleView.layout(cl, ct, cl + cw, ct + ch);
            }
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            computeGeometry(w, h);
            float density = getResources().getDisplayMetrics().density;

            if (snap.isGlassBar) {
                float radius = pillRect.height() * 0.5f;
                boolean dark = isNight || snap.darkSurface;

                if (lastSheenTop != pillRect.top || lastSheenBottom != pillRect.bottom || lastSheenDark != dark) {
                    lastSheenTop = pillRect.top;
                    lastSheenBottom = pillRect.bottom;
                    lastSheenDark = dark;
                    pillSheenPaint.setShader(new LinearGradient(
                            0f, pillRect.top, 0f, pillRect.bottom,
                            dark ? 0x22FFFFFF : 0x55FFFFFF,
                            dark ? 0x05FFFFFF : 0x10FFFFFF,
                            Shader.TileMode.CLAMP
                    ));
                }

                canvas.drawRoundRect(pillRect, radius, radius, pillFillPaint);
                canvas.drawRoundRect(pillRect, radius, radius, pillSheenPaint);

                if (!capsuleRect.isEmpty()) {
                    float cRad = capsuleRect.height() * 0.5f;
                    canvas.drawRoundRect(capsuleRect, cRad, cRad, capsuleFillPaint);
                    canvas.drawRoundRect(capsuleRect, cRad, cRad, capsuleStrokePaint);
                }

                float halfStroke = pillStrokePaint.getStrokeWidth() * 0.5f;
                tmpStrokeRect.set(pillRect);
                tmpStrokeRect.inset(halfStroke, halfStroke);
                canvas.drawRoundRect(tmpStrokeRect, radius, radius, pillStrokePaint);

                if (!circleRect.isEmpty()) {
                    float cr = circleRect.height() * 0.5f;
                    canvas.drawRoundRect(circleRect, cr, cr, pillFillPaint);
                    canvas.drawRoundRect(circleRect, cr, cr, pillSheenPaint);
                    tmpStrokeRect.set(circleRect);
                    tmpStrokeRect.inset(halfStroke, halfStroke);
                    canvas.drawRoundRect(tmpStrokeRect, cr, cr, pillStrokePaint);
                }
            } else {
                canvas.drawRect(0f, 0f, w, h, pillFillPaint);
                canvas.drawLine(0f, 0.5f * density, w, 0.5f * density, dividerPaint);
            }
        }
    }

    private static void switchBackToMainTab(@NonNull Activity savedActivity, int targetTabId) {
        try {
            Activity mainAct = lastMainActivityRef != null ? lastMainActivityRef.get() : null;
            ViewGroup mainBar = lastMainTabBarRef != null ? lastMainTabBarRef.get() : null;

            if (targetTabId != 0 && mainAct != null && !mainAct.isFinishing() && !mainAct.isDestroyed()) {
                View target = mainBar != null ? mainBar.findViewById(targetTabId) : null;
                if (target == null && mainAct.getWindow() != null) {
                    target = mainAct.getWindow().getDecorView().findViewById(targetTabId);
                }
                final View clickTarget = target;
                if (clickTarget != null) {
                    clickTarget.performClick();
                    // Re-invoke shortly after finish() resumes mainAct in case Instagram defers paused tab clicks.
                    MAIN_HANDLER.postDelayed(() -> {
                        try {
                            if (clickTarget.isAttachedToWindow() && !clickTarget.isSelected()) {
                                clickTarget.performClick();
                            }
                        } catch (Throwable ignored) {
                        }
                    }, 90L);
                }
            }

            savedActivity.finish();
            savedActivity.overridePendingTransition(0, 0);
        } catch (Throwable ignored) {
            try {
                savedActivity.finish();
            } catch (Throwable ignored2) {
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reels creator handle at top (non-destructive Stand-In Proxy per Reel page)
    // -------------------------------------------------------------------------

    private static void ensureReelsHandleAttached(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed() || activity.getWindow() == null) return;
        synchronized (REELS_ATTACHMENTS) {
            if (REELS_ATTACHMENTS.containsKey(activity)) return;
            ReelsTopHandleAttachment attachment = new ReelsTopHandleAttachment(activity);
            REELS_ATTACHMENTS.put(activity, attachment);
            attachment.register();
        }
    }

    private static void syncReelsHandleForActivity(@NonNull Activity activity) {
        ReelsTopHandleAttachment attachment;
        synchronized (REELS_ATTACHMENTS) {
            attachment = REELS_ATTACHMENTS.get(activity);
        }
        if (attachment != null) {
            attachment.syncFrame();
        }
    }

    private static final class ReelsTopHandleAttachment {
        final WeakReference<Activity> activityRef;
        final Map<View, Boolean> hiddenOriginals = new WeakHashMap<>();
        final Map<ViewGroup, ReelsTopHandleProxyView> pageProxies = new WeakHashMap<>();
        final int[] tmpLocA = new int[2];
        final int[] tmpLocB = new int[2];

        int pagerId;
        int actionBarId;
        int authorRowId;
        int authorUsernameId;
        boolean idsResolved;

        final ViewTreeObserver.OnPreDrawListener preDrawListener = () -> {
            syncFrame();
            return true;
        };

        ReelsTopHandleAttachment(@NonNull Activity activity) {
            this.activityRef = new WeakReference<>(activity);
        }

        void register() {
            Activity act = activityRef.get();
            if (act == null || act.getWindow() == null) return;
            View decor = act.getWindow().getDecorView();
            if (decor == null) return;
            ViewTreeObserver vto = decor.getViewTreeObserver();
            if (vto.isAlive()) {
                vto.addOnPreDrawListener(preDrawListener);
            }
        }

        void syncFrame() {
            try {
                Activity act = activityRef.get();
                if (act == null || act.isFinishing() || act.isDestroyed() || act.getWindow() == null) {
                    cleanup();
                    return;
                }
                if (!isReelsHandleOnTopEnabled(act)) {
                    if (!hiddenOriginals.isEmpty() || !pageProxies.isEmpty()) {
                        restoreAll();
                    }
                    return;
                }

                if (!idsResolved) {
                    idsResolved = true;
                    pagerId = resolveId(act, ID_CLIPS_PAGER);
                    actionBarId = resolveId(act, ID_CLIPS_ACTION_BAR);
                    authorRowId = resolveId(act, ID_CLIPS_AUTHOR_ROW);
                    authorUsernameId = resolveId(act, ID_CLIPS_AUTHOR_USERNAME);
                }
                if (pagerId == 0 || (authorRowId == 0 && authorUsernameId == 0)) return;

                View decor = act.getWindow().getDecorView();
                if (decor == null) return;

                View pagerView = decor.findViewById(pagerId);
                if (!(pagerView instanceof ViewGroup) || !pagerView.isShown()) {
                    return;
                }
                ViewGroup pager = (ViewGroup) pagerView;

                // Determine Reels pager's internal list (ViewPager2 holds RecyclerViewImpl as child 0).
                ViewGroup pagesHost = pager;
                if (pager.getChildCount() > 0 && pager.getChildAt(0) instanceof ViewGroup) {
                    View first = pager.getChildAt(0);
                    if (first.getClass().getName().contains("RecyclerView") || pager.getChildCount() == 1) {
                        pagesHost = (ViewGroup) first;
                    }
                }

                int statusTop = getStatusBarInsetTop(decor);
                View actionBar = actionBarId != 0 ? decor.findViewById(actionBarId) : null;
                boolean hasVisibleActionBar = actionBar != null && actionBar.isShown()
                        && actionBar.getHeight() > 0 && actionBar.getAlpha() > 0.05f;
                int actionBarBottomInWindow = -1;
                if (hasVisibleActionBar) {
                    actionBar.getLocationInWindow(tmpLocA);
                    actionBarBottomInWindow = tmpLocA[1] + actionBar.getHeight();
                }

                float density = act.getResources().getDisplayMetrics().density;
                int pageCount = Math.min(pagesHost.getChildCount(), 8);
                for (int i = 0; i < pageCount; i++) {
                    View child = pagesHost.getChildAt(i);
                    if (!(child instanceof ViewGroup) || child.getVisibility() != View.VISIBLE
                            || child.getWidth() <= 0 || child.getHeight() <= 0) {
                        continue;
                    }
                    syncReelPage(
                            act,
                            (ViewGroup) child,
                            statusTop,
                            actionBarBottomInWindow,
                            density
                    );
                }
            } catch (Throwable ignored) {
            }
        }

        private void syncReelPage(
                @NonNull Activity act,
                @NonNull ViewGroup page,
                int statusTop,
                int actionBarBottomInWindow,
                float density
        ) {
            View authorRow = authorRowId != 0 ? page.findViewById(authorRowId) : null;
            if (authorRow == null && authorUsernameId != 0) {
                View uname = page.findViewById(authorUsernameId);
                if (uname != null && uname.getParent() instanceof View) {
                    authorRow = (View) uname.getParent();
                }
            }

            if (authorRow == null || authorRow.getWidth() <= 0 || authorRow.getHeight() <= 0) {
                ReelsTopHandleProxyView stale = pageProxies.get(page);
                if (stale != null && stale.getVisibility() != View.GONE) {
                    stale.setVisibility(View.GONE);
                }
                return;
            }

            // Do not move if authorRow is already near the top (e.g. a special layout).
            page.getLocationInWindow(tmpLocA);
            authorRow.getLocationInWindow(tmpLocB);
            int authorRelTop = tmpLocB[1] - tmpLocA[1];
            if (authorRelTop < page.getHeight() * 0.25f) {
                return;
            }

            // Compute effective opacity through ancestors (respects Clear Mode & Burn-in Guard).
            float effectiveAlpha = computeEffectiveAlpha(authorRow, page);

            // Only attach proxy into overlay-capable Reel page containers (FrameLayout / RelativeLayout).
            if (!(page instanceof FrameLayout || page instanceof RelativeLayout)) {
                return;
            }

            // Hide original at the bottom cleanly via INVISIBLE (preserves Litho layout & blocks bottom taps).
            hiddenOriginals.put(authorRow, Boolean.TRUE);
            if (authorRow.getVisibility() == View.VISIBLE) {
                authorRow.setVisibility(View.INVISIBLE);
            }

            boolean needsInvalidate = false;
            ReelsTopHandleProxyView proxy = pageProxies.get(page);
            if (proxy == null || proxy.getParent() != page) {
                if (proxy != null && proxy.getParent() instanceof ViewGroup) {
                    ((ViewGroup) proxy.getParent()).removeView(proxy);
                }
                proxy = new ReelsTopHandleProxyView(act, authorRow);
                proxy.setTag(REELS_TOP_HANDLE_TAG);
                proxy.setElevation(8f * density);
                page.addView(proxy, new ViewGroup.LayoutParams(authorRow.getWidth(), authorRow.getHeight()));
                pageProxies.put(page, proxy);
                needsInvalidate = true;
            } else if (proxy.bindOriginal(authorRow)) {
                needsInvalidate = true;
            }

            int aw = authorRow.getWidth();
            int ah = authorRow.getHeight();
            ViewGroup.LayoutParams lp = proxy.getLayoutParams();
            if (lp != null && (lp.width != aw || lp.height != ah)) {
                lp.width = aw;
                lp.height = ah;
                proxy.setLayoutParams(lp);
                needsInvalidate = true;
            }

            // Compute clean top Y: right below Reels top bar if visible, else neatly below status bar.
            float topY = statusTop + Math.round(10f * density);
            if (actionBarBottomInWindow > 0) {
                float relBarBottom = actionBarBottomInWindow - tmpLocA[1];
                if (relBarBottom > statusTop && relBarBottom < page.getHeight() * 0.32f) {
                    topY = relBarBottom + Math.round(6f * density);
                }
            }

            float minSide = Math.round(12f * density);
            float rawLeft = tmpLocB[0] - tmpLocA[0];
            float maxLeft = Math.max(minSide, page.getWidth() - aw - minSide);
            float leftX = Math.max(minSide, Math.min(maxLeft, rawLeft));

            if (Math.abs(proxy.getX() - leftX) > 0.5f) proxy.setX(leftX);
            if (Math.abs(proxy.getY() - topY) > 0.5f) proxy.setY(topY);
            if (proxy.getAlpha() != effectiveAlpha) proxy.setAlpha(effectiveAlpha);
            boolean visible = effectiveAlpha > 0.02f;
            int wantedVis = visible ? View.VISIBLE : View.INVISIBLE;
            if (proxy.getVisibility() != wantedVis) {
                proxy.setVisibility(wantedVis);
                needsInvalidate = true;
            }
            proxy.setClickable(effectiveAlpha > 0.25f);
            if (needsInvalidate || authorRow.isDirty()) {
                proxy.invalidate();
            }
        }

        private float computeEffectiveAlpha(@NonNull View view, @NonNull View stopAt) {
            float alpha = 1f;
            View cur = view;
            int guard = 0;
            while (cur != null && cur != stopAt && guard++ < 20) {
                if (cur != view && cur.getVisibility() != View.VISIBLE) {
                    return 0f;
                }
                alpha *= cur.getAlpha();
                ViewParent p = cur.getParent();
                cur = p instanceof View ? (View) p : null;
            }
            return Math.max(0f, Math.min(1f, alpha));
        }

        void restoreAll() {
            for (View orig : new ArrayList<>(hiddenOriginals.keySet())) {
                if (orig != null && orig.getVisibility() == View.INVISIBLE) {
                    orig.setVisibility(View.VISIBLE);
                }
            }
            hiddenOriginals.clear();
            for (ReelsTopHandleProxyView proxy : new ArrayList<>(pageProxies.values())) {
                if (proxy != null && proxy.getParent() instanceof ViewGroup) {
                    ((ViewGroup) proxy.getParent()).removeView(proxy);
                }
            }
            pageProxies.clear();
        }

        void cleanup() {
            Activity act = activityRef.get();
            if (act != null && act.getWindow() != null) {
                View decor = act.getWindow().getDecorView();
                if (decor != null) {
                    try {
                        if (decor.getViewTreeObserver().isAlive()) {
                            decor.getViewTreeObserver().removeOnPreDrawListener(preDrawListener);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            restoreAll();
        }
    }

    /**
     * Lightweight stand-in proxy that renders Instagram's native {@code clips_author_info_component}
     * at the top of each Reel and forwards every touch (avatar tap, @handle tap, Follow button)
     * directly to the native view.
     */
    private static final class ReelsTopHandleProxyView extends View {
        @NonNull
        private WeakReference<View> originalRef;

        ReelsTopHandleProxyView(@NonNull Context context, @NonNull View original) {
            super(context);
            this.originalRef = new WeakReference<>(original);
            setContentDescription(original.getContentDescription());
        }

        boolean bindOriginal(@NonNull View original) {
            if (originalRef.get() != original) {
                originalRef = new WeakReference<>(original);
                setContentDescription(original.getContentDescription());
                return true;
            }
            return false;
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            View orig = originalRef.get();
            if (orig == null || orig.getWidth() <= 0 || orig.getHeight() <= 0) return;
            try {
                orig.draw(canvas);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (getAlpha() <= 0.25f || getVisibility() != VISIBLE) return false;
            View orig = originalRef.get();
            if (orig == null || !orig.isAttachedToWindow()) return false;

            int prevVis = orig.getVisibility();
            MotionEvent copy = MotionEvent.obtain(event);
            try {
                if (prevVis != VISIBLE) {
                    orig.setVisibility(VISIBLE);
                }
                boolean handled = orig.dispatchTouchEvent(copy);
                invalidate();
                return handled || event.getActionMasked() == MotionEvent.ACTION_DOWN;
            } catch (Throwable ignored) {
                return false;
            } finally {
                copy.recycle();
                if (prevVis != VISIBLE) {
                    try {
                        orig.setVisibility(prevVis);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Shared styling & reflection utilities
    // -------------------------------------------------------------------------

    @Nullable
    private static Paint extractLayerPaint(@NonNull View view) {
        try {
            if (!layerPaintFieldResolved) {
                layerPaintFieldResolved = true;
                Field f = View.class.getDeclaredField("mLayerPaint");
                f.setAccessible(true);
                cachedLayerPaintField = f;
            }
            Field f = cachedLayerPaintField;
            if (f != null) {
                Object val = f.get(view);
                if (val instanceof Paint) return (Paint) val;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int indexOfId(List<View> views, int id) {
        if (id == 0) return -1;
        for (int i = 0; i < views.size(); i++) {
            if (views.get(i).getId() == id) return i;
        }
        return -1;
    }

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
                    activity.overridePendingTransition(0, 0);
                    return;
                }
            }

            // 2. Future-proof discovery: scan package activities for any *SavedUrlHandlerActivity.
            String discovered = discoverSavedHandlerActivity(activity);
            if (discovered != null) {
                Intent intent = buildSavedIntent(pkg, discovered, linkBundle);
                if (pm.resolveActivity(intent, 0) != null) {
                    activity.startActivity(intent);
                    activity.overridePendingTransition(0, 0);
                    return;
                }
            }

            // 3. Final fallback: implicit instagram://saved URI scoped to Instagram's package.
            Intent fallback = new Intent(Intent.ACTION_VIEW, Uri.parse(SAVED_LINK))
                    .setPackage(pkg)
                    .putExtra(LINK_BUNDLE_EXTRA, linkBundle)
                    .putExtra(EXTRA_OPENED_BY_SAVED_TAB, true);
            if (pm.resolveActivity(fallback, 0) != null) {
                activity.startActivity(fallback);
                activity.overridePendingTransition(0, 0);
                return;
            }

            Toast.makeText(activity, "Could not open Saved screen", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static Intent buildSavedIntent(String pkg, String handlerClass, Bundle linkBundle) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(SAVED_LINK))
                .setClassName(pkg, handlerClass)
                .putExtra(LINK_BUNDLE_EXTRA, linkBundle)
                .putExtra(EXTRA_OPENED_BY_SAVED_TAB, true);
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
        List<Preference> added = new ArrayList<>(4);

        SwitchPreference enabledToggle = createStyledToggle(context);
        enabledToggle.setKey(PREF_ENABLED);
        enabledToggle.setTitle("Show Saved tab on tab bar");
        enabledToggle.setSummary(
                "Adds a Saved bookmark button to the bottom tab bar and keeps the tab bar persistent inside Saved."
        );
        enabledToggle.setPersistent(false);
        enabledToggle.setChecked(isEnabled(context));

        Preference positionRow = createStyledRow(context);
        positionRow.setKey(PREF_POSITION);
        positionRow.setTitle("Saved tab position");
        positionRow.setSummary(positionLabel(getPosition(context)));
        positionRow.setPersistent(false);
        positionRow.setEnabled(isEnabled(context));

        SwitchPreference profileIconToggle = createStyledToggle(context);
        profileIconToggle.setKey(PREF_SWAP_PROFILE_ICON);
        profileIconToggle.setTitle("Replace profile photo with icon");
        profileIconToggle.setSummary(
                "Swaps your profile picture on the tab bar with a clean vector profile icon."
        );
        profileIconToggle.setPersistent(false);
        profileIconToggle.setChecked(isSwapProfileIconEnabled(context));

        SwitchPreference reelsHandleTopToggle = createStyledToggle(context);
        reelsHandleTopToggle.setKey(PREF_REELS_HANDLE_TOP);
        reelsHandleTopToggle.setTitle("Move Reels handle to top");
        reelsHandleTopToggle.setSummary(
                "Moves the creator @handle row from the bottom of Reels to the top of the screen."
        );
        reelsHandleTopToggle.setPersistent(false);
        reelsHandleTopToggle.setChecked(isReelsHandleOnTopEnabled(context));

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

        profileIconToggle.setOnPreferenceChangeListener((pref, newValue) -> {
            setSwapProfileIconEnabled(context, Boolean.TRUE.equals(newValue));
            return true;
        });

        reelsHandleTopToggle.setOnPreferenceChangeListener((pref, newValue) -> {
            setReelsHandleOnTopEnabled(context, Boolean.TRUE.equals(newValue));
            return true;
        });

        category.addPreference(enabledToggle);
        category.addPreference(positionRow);
        category.addPreference(profileIconToggle);
        category.addPreference(reelsHandleTopToggle);
        added.add(enabledToggle);
        added.add(positionRow);
        added.add(profileIconToggle);
        added.add(reelsHandleTopToggle);
        return added;
    }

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

    @SuppressWarnings("unchecked")
    private static void injectIntoHushgramFragmentIfNeeded(@NonNull Fragment fragment) {
        try {
            if (!(fragment instanceof PreferenceFragment)) return;
            PreferenceFragment pf = (PreferenceFragment) fragment;
            PreferenceScreen screen = pf.getPreferenceScreen();
            Context context = fragment.getContext();
            if (screen == null || context == null) return;
            if (screen.findPreference(PREF_ENABLED) != null) return;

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
                        aliases.put(p, "saved bookmark profile icon reels handle top tab bar " + p.getTitle());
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
            boolean swapProfile = isSwapProfileIconEnabled(activity);
            boolean reelsTop = isReelsHandleOnTopEnabled(activity);
            String[] actions = new String[]{
                    "Saved position (" + currentPos + ")",
                    "Profile icon instead of photo: " + (swapProfile ? "ON" : "OFF"),
                    "Reels handle on top: " + (reelsTop ? "ON" : "OFF"),
                    "Hide Saved tab from tab bar",
            };
            new AlertDialog.Builder(activity)
                    .setTitle("Tab bar & Reels options")
                    .setItems(actions, (dialog, which) -> {
                        if (which == 0) {
                            showPositionPickerDialog(activity, chosen -> setPosition(activity, chosen));
                        } else if (which == 1) {
                            setSwapProfileIconEnabled(activity, !swapProfile);
                        } else if (which == 2) {
                            setReelsHandleOnTopEnabled(activity, !reelsTop);
                        } else if (which == 3) {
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
        private boolean selectedState;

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

        void setSelectedState(boolean selected) {
            if (this.selectedState != selected) {
                this.selectedState = selected;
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

            float size = Math.min(bw, bh);
            float scale = size / 24f;
            float ox = bounds.left + (bw - size) * 0.5f;
            float oy = bounds.top + (bh - size) * 0.5f;

            paint.setStyle(selectedState ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
            paint.setStrokeWidth(2.1f * scale);

            float left = ox + 4.4f * scale;
            float right = ox + 19.6f * scale;
            float top = oy + 3.0f * scale;
            float bottom = oy + 20.8f * scale;
            float corner = 1.8f * scale;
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
    // Vector Profile Person Drawable (matches our YouTube profile icon geometry)
    // -------------------------------------------------------------------------

    private static final class ProfilePersonDrawable extends Drawable {

        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path torsoPath = new Path();
        private final int intrinsicPx;
        private boolean selectedState;
        private int color = 0xFFF5F5F5;

        ProfilePersonDrawable(float density) {
            this.intrinsicPx = Math.max(1, Math.round(24f * density));
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setColor(color);
            fillPaint.setColor(color);
        }

        void setColor(int newColor) {
            if (this.color != newColor) {
                this.color = newColor;
                strokePaint.setColor(newColor);
                fillPaint.setColor(newColor);
                invalidateSelf();
            }
        }

        void setSelectedState(boolean selected) {
            if (this.selectedState != selected) {
                this.selectedState = selected;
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

        private static void buildTorsoBowlPath(
                Path path,
                float left,
                float top,
                float right,
                float bottom,
                float scale
        ) {
            float w = right - left;
            float h = bottom - top;
            float cx = (left + right) * 0.5f;
            float shoulderR = Math.min(w * 0.215f, h * 0.39f);
            float sideMidY = top + shoulderR;

            path.reset();
            path.moveTo((left + shoulderR) * scale, top * scale);
            path.lineTo((right - shoulderR) * scale, top * scale);
            path.cubicTo(
                    (right - shoulderR * 0.38f) * scale, top * scale,
                    right * scale, (top + shoulderR * 0.40f) * scale,
                    right * scale, sideMidY * scale
            );
            path.cubicTo(
                    right * scale, (sideMidY + (bottom - sideMidY) * 0.62f) * scale,
                    (cx + (right - cx) * 0.56f) * scale, bottom * scale,
                    cx * scale, bottom * scale
            );
            path.cubicTo(
                    (cx - (cx - left) * 0.56f) * scale, bottom * scale,
                    left * scale, (sideMidY + (bottom - sideMidY) * 0.62f) * scale,
                    left * scale, sideMidY * scale
            );
            path.cubicTo(
                    left * scale, (top + shoulderR * 0.40f) * scale,
                    (left + shoulderR * 0.38f) * scale, top * scale,
                    (left + shoulderR) * scale, top * scale
            );
            path.close();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            int bw = bounds.width();
            int bh = bounds.height();
            if (bw <= 0 || bh <= 0) return;

            float size = Math.min(bw, bh);
            float scale = size / 24f;
            float ox = bounds.left + (bw - size) * 0.5f;
            float oy = bounds.top + (bh - size) * 0.5f;

            canvas.save();
            canvas.translate(ox, oy);

            // Identical outer silhouette to our YouTube profile icon (24x24 grid):
            final float cx = 12.0f;
            final float headCy = 6.90f;
            final float headR = 4.10f;
            final float tLeft = 3.50f;
            final float tTop = 12.85f;
            final float tRight = 20.50f;
            final float tBottom = 21.20f;

            if (selectedState) {
                canvas.drawCircle(cx * scale, headCy * scale, headR * scale, fillPaint);
                buildTorsoBowlPath(torsoPath, tLeft, tTop, tRight, tBottom, scale);
                canvas.drawPath(torsoPath, fillPaint);
            } else {
                // Calibrated to Instagram's bolder ~2.0dp nav-bar stroke weight while keeping exact outer bounds.
                final float strokeDp = 2.0f;
                final float half = strokeDp * 0.5f;
                strokePaint.setStrokeWidth(strokeDp * scale);

                canvas.drawCircle(cx * scale, headCy * scale, (headR - half) * scale, strokePaint);
                buildTorsoBowlPath(
                        torsoPath,
                        tLeft + half,
                        tTop + half,
                        tRight - half,
                        tBottom - half,
                        scale
                );
                canvas.drawPath(torsoPath, strokePaint);
            }

            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            strokePaint.setAlpha(alpha);
            fillPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            strokePaint.setColorFilter(colorFilter);
            fillPaint.setColorFilter(colorFilter);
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
        boolean savedEdgeWatcherRegistered;
        int lastSavedSurfaceColor = Integer.MIN_VALUE;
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
            if (isSavedScreenActivity(activity)) {
                syncSavedScreenEnhancements(activity);
            } else {
                ensureTabBarAttached(activity);
                syncReelsHandleForActivity(activity);
            }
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
            ReelsTopHandleAttachment reels = REELS_ATTACHMENTS.remove(activity);
            if (reels != null) {
                reels.cleanup();
            }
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
