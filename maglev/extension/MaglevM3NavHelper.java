package app.morphe.extension.maglev.patches.m3nav;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runtime Material You / Material 3 Expressive floating navigation bar controller for Maglev.
 *
 * Designed specifically for React Native New Architecture (Fabric): instead of injecting extra
 * child views into Yoga-managed ViewGroups (which can conflict with Fabric child mounting), the
 * detached capsule container, tonal outline, soft drop shadow, and elastically stretching active
 * indicator pill are rendered directly through a custom Drawable background on the tab bar host.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class MaglevM3NavHelper {

    private static final String LOG_TAG = "MaglevM3Nav";

    private static final String STYLE_TONAL = "tonal";
    private static final String STYLE_VIBRANT = "vibrant";
    private static final String STYLE_GLASS = "glass";

    private static final String ANIM_SPRING = "spring";
    private static final String ANIM_SMOOTH = "smooth";
    private static final String ANIM_NONE = "none";

    private static final Set<String> KNOWN_TAB_PREFIXES = new HashSet<>(Arrays.asList(
            "transfers", "search", "browser", "settings", "assistant", "feeds"
    ));

    private static final int BAR_INNER_PAD_DP = 6;
    private static final int MIN_BAR_HEIGHT_DP = 44;
    private static final int MAX_BAR_HEIGHT_DP = 140;
    private static final int BOTTOM_SNAP_TOLERANCE_DP = 28;
    private static final long SCAN_THROTTLE_MS = 180L;
    private static final long[] BOOT_SCAN_DELAYS_MS = {350L, 900L, 1800L, 3200L};

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Activity, Controller> CONTROLLERS = new WeakHashMap<>();

    private MaglevM3NavHelper() {
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static boolean defaultEnabled() {
        return true;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String pillStyle() {
        return STYLE_TONAL;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static boolean useDynamicColor() {
        return true;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String bottomMarginDpValue() {
        return "12";
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String horizontalMarginDpValue() {
        return "16";
    }

    private static int bottomMarginDp() {
        return parseDp(bottomMarginDpValue(), 12);
    }

    private static int horizontalMarginDp() {
        return parseDp(horizontalMarginDpValue(), 16);
    }

    private static int parseDp(String raw, int fallback) {
        if (raw == null) return fallback;
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String animationMode() {
        return ANIM_SPRING;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static boolean hideOnKeyboard() {
        return true;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static boolean pressSquash() {
        return true;
    }

    public static void install(@Nullable Context context) {
        if (!defaultEnabled() || context == null) return;
        Context appCtx = context.getApplicationContext();
        if (!(appCtx instanceof Application)) return;
        if (!INSTALLED.compareAndSet(false, true)) return;

        Application app = (Application) appCtx;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                attachIfMaglevActivity(activity);
            }

            @Override
            public void onActivityStarted(@NonNull Activity activity) {
            }

            @Override
            public void onActivityResumed(@NonNull Activity activity) {
                Controller c = attachIfMaglevActivity(activity);
                if (c != null) c.scheduleScan(120L);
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
                Controller c = CONTROLLERS.remove(activity);
                if (c != null) c.detach();
            }
        });
    }

    public static void onActivityReady(@Nullable Activity activity) {
        if (!defaultEnabled() || activity == null) return;
        Controller c = attachIfMaglevActivity(activity);
        if (c != null) {
            for (long delay : BOOT_SCAN_DELAYS_MS) {
                c.scheduleScan(delay);
            }
        }
    }

    @Nullable
    private static Controller attachIfMaglevActivity(@NonNull Activity activity) {
        String name = activity.getClass().getName();
        if (!name.startsWith("com.maglev")) return null;
        Controller existing = CONTROLLERS.get(activity);
        if (existing != null) return existing;
        Controller created = new Controller(activity);
        CONTROLLERS.put(activity, created);
        created.attach();
        return created;
    }

    private static int dpToPx(Context ctx, int dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }

    private static float dpToPxF(Context ctx, float dp) {
        return dp * ctx.getResources().getDisplayMetrics().density;
    }

    private static double luminance(int color) {
        double r = Color.red(color) / 255.0;
        double g = Color.green(color) / 255.0;
        double b = Color.blue(color) / 255.0;
        r = r <= 0.03928 ? r / 12.92 : Math.pow((r + 0.055) / 1.055, 2.4);
        g = g <= 0.03928 ? g / 12.92 : Math.pow((g + 0.055) / 1.055, 2.4);
        b = b <= 0.03928 ? b / 12.92 : Math.pow((b + 0.055) / 1.055, 2.4);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static int blend(int fg, int bg, float ratio) {
        float inv = 1f - ratio;
        int r = Math.round(Color.red(fg) * ratio + Color.red(bg) * inv);
        int g = Math.round(Color.green(fg) * ratio + Color.green(bg) * inv);
        int b = Math.round(Color.blue(fg) * ratio + Color.blue(bg) * inv);
        return Color.argb(255, clampByte(r), clampByte(g), clampByte(b));
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(clampByte(alpha), Color.red(color), Color.green(color), Color.blue(color));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    @Nullable
    private static Integer readSystemColor(Context ctx, String name) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        try {
            Resources res = ctx.getResources();
            int id = res.getIdentifier(name, "color", "android");
            if (id == 0) return null;
            return res.getColor(id, ctx.getTheme());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Palette resolvePalette(Context ctx, boolean isDark) {
        String style = pillStyle();
        boolean dynamic = useDynamicColor() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;

        int accent = isDark ? Color.parseColor("#CCFF00") : Color.parseColor("#4D7C0F");
        int surfaceBase = isDark ? Color.parseColor("#161B22") : Color.parseColor("#F5F5F0");
        int borderBase = isDark ? Color.parseColor("#2A3340") : Color.parseColor("#D4D4CC");
        int containerBase = isDark ? blend(accent, surfaceBase, 0.24f) : blend(accent, surfaceBase, 0.22f);

        if (dynamic) {
            Integer dynAccent = readSystemColor(ctx, isDark ? "system_accent1_200" : "system_accent1_600");
            Integer dynContainer = readSystemColor(ctx, isDark ? "system_accent1_700" : "system_accent1_100");
            Integer dynSurface = readSystemColor(ctx, isDark ? "system_neutral1_900" : "system_neutral1_50");
            Integer dynBorder = readSystemColor(ctx, isDark ? "system_neutral2_700" : "system_neutral2_200");
            if (dynAccent != null) accent = dynAccent;
            if (dynContainer != null) containerBase = dynContainer;
            if (dynSurface != null) surfaceBase = dynSurface;
            if (dynBorder != null) borderBase = dynBorder;
        }

        int pillBg;
        int pillBorder;
        int activeFill;
        int activeStroke;
        int shadowColor;

        if (STYLE_GLASS.equals(style)) {
            pillBg = withAlpha(blend(accent, surfaceBase, isDark ? 0.08f : 0.05f), isDark ? 210 : 222);
            pillBorder = withAlpha(isDark ? Color.WHITE : Color.BLACK, isDark ? 42 : 28);
            activeFill = withAlpha(containerBase, isDark ? 205 : 220);
            activeStroke = withAlpha(accent, isDark ? 110 : 95);
            shadowColor = withAlpha(Color.BLACK, isDark ? 105 : 34);
        } else if (STYLE_VIBRANT.equals(style)) {
            pillBg = blend(accent, surfaceBase, isDark ? 0.10f : 0.08f);
            pillBorder = blend(accent, borderBase, isDark ? 0.28f : 0.34f);
            activeFill = withAlpha(accent, isDark ? 215 : 225);
            activeStroke = Color.TRANSPARENT;
            shadowColor = withAlpha(Color.BLACK, isDark ? 120 : 42);
        } else {
            // Default: Material You Tonal
            pillBg = blend(accent, surfaceBase, isDark ? 0.09f : 0.07f);
            pillBorder = blend(accent, borderBase, isDark ? 0.24f : 0.30f);
            activeFill = containerBase;
            activeStroke = withAlpha(accent, isDark ? 70 : 60);
            shadowColor = withAlpha(Color.BLACK, isDark ? 115 : 36);
        }

        return new Palette(pillBg, pillBorder, activeFill, activeStroke, shadowColor, isDark);
    }

    private static final class Palette {
        final int pillBg;
        final int pillBorder;
        final int activeFill;
        final int activeStroke;
        final int shadowColor;
        final boolean isDark;

        Palette(int pillBg, int pillBorder, int activeFill, int activeStroke, int shadowColor, boolean isDark) {
            this.pillBg = pillBg;
            this.pillBorder = pillBorder;
            this.activeFill = activeFill;
            this.activeStroke = activeStroke;
            this.shadowColor = shadowColor;
            this.isDark = isDark;
        }
    }

    private static final class FloatingCapsuleDrawable extends Drawable {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint activeStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF outerRect = new RectF();
        private final RectF shadowRect = new RectF();
        private final RectF activeRect = new RectF();

        private final float innerPadPx;
        private final float strokePx;
        private final float shadowOffsetPx;
        private final float shadowBlurPx;

        private float capsuleLeft;
        private float capsuleTop;
        private float capsuleRight;
        private float capsuleBottom;

        private float activeLeft;
        private float activeRight;
        private float activeAlpha;
        private boolean hasActive;
        private Palette palette;

        private ValueAnimator leftAnim;
        private ValueAnimator rightAnim;
        private int lastSelectedIndex = -1;

        FloatingCapsuleDrawable(Context ctx, Palette palette) {
            this.palette = palette;
            this.innerPadPx = dpToPxF(ctx, BAR_INNER_PAD_DP);
            this.strokePx = Math.max(1f, dpToPxF(ctx, 1f));
            this.shadowOffsetPx = dpToPxF(ctx, 3f);
            this.shadowBlurPx = dpToPxF(ctx, 6f);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(strokePx);
            activeStrokePaint.setStyle(Paint.Style.STROKE);
            activeStrokePaint.setStrokeWidth(strokePx);
            applyPalette(palette);
        }

        void applyPalette(Palette p) {
            this.palette = p;
            fillPaint.setColor(p.pillBg);
            borderPaint.setColor(p.pillBorder);
            shadowPaint.setColor(p.shadowColor);
            activePaint.setColor(p.activeFill);
            activeStrokePaint.setColor(p.activeStroke);
            invalidateSelf();
        }

        void setCapsuleBounds(float left, float top, float right, float bottom) {
            if (Math.abs(left - capsuleLeft) < 0.5f
                    && Math.abs(top - capsuleTop) < 0.5f
                    && Math.abs(right - capsuleRight) < 0.5f
                    && Math.abs(bottom - capsuleBottom) < 0.5f) {
                return;
            }
            capsuleLeft = left;
            capsuleTop = top;
            capsuleRight = right;
            capsuleBottom = bottom;
            invalidateSelf();
        }

        void animateActiveSlot(int index, float targetLeft, float targetRight, boolean animate) {
            if (targetRight <= targetLeft) {
                hasActive = false;
                activeAlpha = 0f;
                invalidateSelf();
                return;
            }
            boolean first = !hasActive || lastSelectedIndex < 0;
            hasActive = true;
            activeAlpha = 1f;
            String mode = animationMode();
            if (first || !animate || ANIM_NONE.equals(mode)) {
                cancelAnims();
                activeLeft = targetLeft;
                activeRight = targetRight;
                lastSelectedIndex = index;
                invalidateSelf();
                return;
            }
            if (index == lastSelectedIndex && Math.abs(activeLeft - targetLeft) < 1f && Math.abs(activeRight - targetRight) < 1f) {
                return;
            }
            boolean movingRight = targetLeft > activeLeft;
            lastSelectedIndex = index;
            cancelAnims();

            long leadMs;
            long trailMs;
            Interpolator leadInterp;
            Interpolator trailInterp;
            if (ANIM_SMOOTH.equals(mode)) {
                leadMs = 200L;
                trailMs = 240L;
                leadInterp = new DecelerateInterpolator(2.0f);
                trailInterp = new DecelerateInterpolator(1.6f);
            } else {
                // Material 3 Expressive staggered elastic glide
                leadMs = 240L;
                trailMs = 340L;
                leadInterp = new OvershootInterpolator(1.35f);
                trailInterp = new DecelerateInterpolator(2.2f);
            }

            leftAnim = ValueAnimator.ofFloat(activeLeft, targetLeft);
            leftAnim.setDuration(movingRight ? trailMs : leadMs);
            leftAnim.setInterpolator(movingRight ? trailInterp : leadInterp);
            leftAnim.addUpdateListener(a -> {
                activeLeft = (float) a.getAnimatedValue();
                invalidateSelf();
            });

            rightAnim = ValueAnimator.ofFloat(activeRight, targetRight);
            rightAnim.setDuration(movingRight ? leadMs : trailMs);
            rightAnim.setInterpolator(movingRight ? leadInterp : trailInterp);
            rightAnim.addUpdateListener(a -> {
                activeRight = (float) a.getAnimatedValue();
                invalidateSelf();
            });

            leftAnim.start();
            rightAnim.start();
        }

        private void cancelAnims() {
            if (leftAnim != null) {
                leftAnim.cancel();
                leftAnim = null;
            }
            if (rightAnim != null) {
                rightAnim.cancel();
                rightAnim = null;
            }
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            if (capsuleRight <= capsuleLeft || capsuleBottom <= capsuleTop) return;

            float halfStroke = strokePx * 0.5f;
            outerRect.set(
                    capsuleLeft + halfStroke,
                    capsuleTop + halfStroke,
                    capsuleRight - halfStroke,
                    capsuleBottom - halfStroke
            );
            float outerRadius = outerRect.height() * 0.5f;

            // Soft layered ambient shadow (no hardware layer overhead)
            if (Color.alpha(palette.shadowColor) > 0) {
                int baseAlpha = Color.alpha(palette.shadowColor);
                shadowPaint.setColor(withAlpha(palette.shadowColor, Math.round(baseAlpha * 0.45f)));
                shadowRect.set(
                        outerRect.left - shadowBlurPx * 0.25f,
                        outerRect.top + shadowOffsetPx,
                        outerRect.right + shadowBlurPx * 0.25f,
                        outerRect.bottom + shadowOffsetPx + shadowBlurPx * 0.25f
                );
                canvas.drawRoundRect(shadowRect, outerRadius, outerRadius, shadowPaint);
            }

            // Tonal floating capsule fill
            canvas.drawRoundRect(outerRect, outerRadius, outerRadius, fillPaint);

            // Sliding Material 3 Expressive active pill
            if (hasActive && activeAlpha > 0f && activeRight > activeLeft) {
                float aTop = capsuleTop + innerPadPx;
                float aBottom = capsuleBottom - innerPadPx;
                float aLeft = Math.max(capsuleLeft + innerPadPx, activeLeft + innerPadPx * 0.45f);
                float aRight = Math.min(capsuleRight - innerPadPx, activeRight - innerPadPx * 0.45f);
                if (aRight > aLeft && aBottom > aTop) {
                    activeRect.set(aLeft, aTop, aRight, aBottom);
                    float activeRadius = activeRect.height() * 0.5f;
                    canvas.drawRoundRect(activeRect, activeRadius, activeRadius, activePaint);
                    if (Color.alpha(palette.activeStroke) > 0) {
                        canvas.drawRoundRect(activeRect, activeRadius, activeRadius, activeStrokePaint);
                    }
                }
            }

            // Crisp hairline outline so the pill pops on pure OLED black and busy content alike
            canvas.drawRoundRect(outerRect, outerRadius, outerRadius, borderPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            borderPaint.setAlpha(alpha);
            activePaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
            borderPaint.setColorFilter(colorFilter);
            activePaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static final class Controller implements ViewTreeObserver.OnGlobalLayoutListener {
        private final WeakReference<Activity> activityRef;
        private final Runnable scanTask = this::scanAndApply;
        private final WeakHashMap<View, Boolean> hookedTabs = new WeakHashMap<>();
        private final WeakHashMap<View, Boolean> hiddenOldPills = new WeakHashMap<>();

        private View decorView;
        private WeakReference<ViewGroup> tabBarOuterRef = new WeakReference<>(null);
        private WeakReference<ViewGroup> tabRowRef = new WeakReference<>(null);
        private FloatingCapsuleDrawable capsuleDrawable;
        private boolean lastIsDark;
        private boolean lastKeyboardOpen;
        private boolean attached;
        private long lastScanMs;
        private int lastSelectedIdx = -1;

        Controller(Activity activity) {
            this.activityRef = new WeakReference<>(activity);
        }

        void attach() {
            Activity activity = activityRef.get();
            if (activity == null || attached) return;
            Window window = activity.getWindow();
            if (window == null) return;
            decorView = window.getDecorView();
            if (decorView == null) return;
            attached = true;
            decorView.getViewTreeObserver().addOnGlobalLayoutListener(this);
            scheduleScan(250L);
        }

        void detach() {
            attached = false;
            MAIN_HANDLER.removeCallbacks(scanTask);
            if (decorView != null) {
                try {
                    ViewTreeObserver vto = decorView.getViewTreeObserver();
                    if (vto.isAlive()) {
                        vto.removeOnGlobalLayoutListener(this);
                    }
                } catch (Throwable ignored) {
                }
                decorView = null;
            }
            tabBarOuterRef.clear();
            tabRowRef.clear();
        }

        void scheduleScan(long delayMs) {
            if (!attached) return;
            MAIN_HANDLER.removeCallbacks(scanTask);
            MAIN_HANDLER.postDelayed(scanTask, delayMs);
        }

        @Override
        public void onGlobalLayout() {
            if (!attached) return;
            updateKeyboardVisibility();
            ViewGroup existingOuter = tabBarOuterRef.get();
            ViewGroup existingRow = tabRowRef.get();
            if (existingOuter != null && existingOuter.isAttachedToWindow()
                    && existingRow != null && existingRow.isAttachedToWindow()) {
                styleAttachedBar(existingOuter, existingRow, true);
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastScanMs < SCAN_THROTTLE_MS) return;
            lastScanMs = now;
            scanAndApply();
        }

        private void scanAndApply() {
            Activity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed() || decorView == null) {
                return;
            }
            try {
                updateKeyboardVisibility();
                ViewGroup existingOuter = tabBarOuterRef.get();
                ViewGroup existingRow = tabRowRef.get();
                if (existingOuter != null && existingOuter.isAttachedToWindow()
                        && existingRow != null && existingRow.isAttachedToWindow()
                        && existingRow.getChildCount() >= 2) {
                    styleAttachedBar(existingOuter, existingRow, true);
                    return;
                }

                TabBarMatch match = findBottomTabBar(activity, decorView);
                if (match == null) return;

                tabBarOuterRef = new WeakReference<>(match.outer);
                tabRowRef = new WeakReference<>(match.row);
                lastSelectedIdx = -1;
                styleAttachedBar(match.outer, match.row, false);
            } catch (Throwable t) {
                Log.w(LOG_TAG, "scanAndApply skipped: " + t.getMessage());
            }
        }

        private void updateKeyboardVisibility() {
            if (!hideOnKeyboard() || decorView == null) return;
            ViewGroup outer = tabBarOuterRef.get();
            if (outer == null) return;
            boolean open = isKeyboardVisible(decorView);
            if (open == lastKeyboardOpen) return;
            lastKeyboardOpen = open;
            outer.animate()
                    .alpha(open ? 0f : 1f)
                    .setDuration(140L)
                    .start();
            outer.setVisibility(open ? View.INVISIBLE : View.VISIBLE);
        }

        private boolean isKeyboardVisible(View root) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsets insets = root.getRootWindowInsets();
                if (insets != null) {
                    return insets.isVisible(WindowInsets.Type.ime());
                }
            }
            android.graphics.Rect r = new android.graphics.Rect();
            root.getWindowVisibleDisplayFrame(r);
            int screenH = root.getRootView().getHeight();
            return screenH > 0 && (screenH - r.bottom) > screenH * 0.18f;
        }

        private void styleAttachedBar(ViewGroup outer, ViewGroup row, boolean animate) {
            Activity activity = activityRef.get();
            if (activity == null) return;

            int hMargin = dpToPx(activity, horizontalMarginDp());
            int bMargin = dpToPx(activity, bottomMarginDp());
            int outerW = outer.getWidth();
            int outerH = outer.getHeight();
            if (outerW <= 0 || outerH <= 0) return;

            boolean isDark = detectDarkTheme(activity, outer);
            if (capsuleDrawable == null) {
                capsuleDrawable = new FloatingCapsuleDrawable(activity, resolvePalette(activity, isDark));
                lastIsDark = isDark;
            } else if (isDark != lastIsDark) {
                lastIsDark = isDark;
                capsuleDrawable.applyPalette(resolvePalette(activity, isDark));
            }

            // Allow the floating pill + shadow to draw past original bounds cleanly.
            disableClippingAncestors(outer, 4);

            // Detach visually from the bottom edge while moving hit-testing in sync.
            if (Math.abs(outer.getTranslationY() - (-bMargin)) > 0.5f) {
                outer.setTranslationY(-bMargin);
            }

            // Compute capsule bounds covering only the bar height (excluding system nav inset padding).
            int bottomPad = outer.getPaddingBottom();
            int barTop = outer.getPaddingTop();
            int barBottom = Math.max(barTop + dpToPx(activity, 48), outerH - bottomPad);

            // Clamp width so 2–3 tabs form a compact balanced pill rather than stretching excessively.
            List<View> tabs = collectVisibleTabs(row);
            int tabCount = tabs.size();
            int maxInner = Math.max(0, outerW - hMargin * 2);
            int targetCapsuleW = maxInner;
            if (tabCount > 0 && tabCount <= 3) {
                targetCapsuleW = Math.min(maxInner, dpToPx(activity, tabCount * 84 + BAR_INNER_PAD_DP * 2));
            }
            float capsuleLeft = (outerW - targetCapsuleW) * 0.5f;
            float capsuleRight = capsuleLeft + targetCapsuleW;
            capsuleDrawable.setCapsuleBounds(capsuleLeft, barTop, capsuleRight, barBottom);

            if (outer.getBackground() != capsuleDrawable) {
                outer.setBackground(capsuleDrawable);
            }

            // Inset the tab row horizontally to align icons squarely inside the floating capsule.
            int desiredPadX = Math.round(capsuleLeft) + dpToPx(activity, BAR_INNER_PAD_DP);
            if (row.getPaddingLeft() != desiredPadX || row.getPaddingRight() != desiredPadX) {
                row.setPadding(desiredPadX, row.getPaddingTop(), desiredPadX, row.getPaddingBottom());
            }

            // Suppress original flat rectangular inner pill and attach expressive press squash.
            int selectedIndex = -1;
            View selectedView = null;
            for (int i = 0; i < tabs.size(); i++) {
                View tab = tabs.get(i);
                hideLegacyInnerPill(activity, tab);
                hookTabInteractions(tab);
                if (tab.isSelected()) {
                    selectedIndex = i;
                    selectedView = tab;
                }
            }

            if (selectedIndex >= 0 && selectedView != null) {
                float rowOffsetX = row == outer ? 0f : row.getLeft();
                float slotLeft = rowOffsetX + selectedView.getLeft();
                float slotRight = rowOffsetX + selectedView.getRight();
                boolean shouldAnimate = animate && lastSelectedIdx >= 0 && lastSelectedIdx != selectedIndex;
                capsuleDrawable.animateActiveSlot(selectedIndex, slotLeft, slotRight, shouldAnimate);
                lastSelectedIdx = selectedIndex;
            }
        }

        private void disableClippingAncestors(View view, int levels) {
            ViewParent parent = view.getParent();
            int step = 0;
            while (parent instanceof ViewGroup && step < levels) {
                ViewGroup vg = (ViewGroup) parent;
                if (vg.getClipChildren()) vg.setClipChildren(false);
                if (vg.getClipToPadding()) vg.setClipToPadding(false);
                parent = vg.getParent();
                step++;
            }
            if (view instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) view;
                if (vg.getClipChildren()) vg.setClipChildren(false);
                if (vg.getClipToPadding()) vg.setClipToPadding(false);
            }
        }

        private boolean detectDarkTheme(Activity activity, View outer) {
            // 1. Check original background ColorDrawable before we replace it.
            Drawable bg = outer.getBackground();
            if (bg instanceof ColorDrawable) {
                int color = ((ColorDrawable) bg).getColor();
                if (Color.alpha(color) > 180) {
                    return luminance(color) < 0.45;
                }
            }
            // 2. Walk up to a solid window/root background if our drawable is already installed.
            ViewParent p = outer.getParent();
            int hops = 0;
            while (p instanceof View && hops < 5) {
                Drawable pBg = ((View) p).getBackground();
                if (pBg instanceof ColorDrawable) {
                    int color = ((ColorDrawable) pBg).getColor();
                    if (Color.alpha(color) > 180) {
                        return luminance(color) < 0.45;
                    }
                }
                p = p.getParent();
                hops++;
            }
            // 3. Fallback to Android system night mode.
            int uiMode = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            return uiMode != Configuration.UI_MODE_NIGHT_NO;
        }

        private void hideLegacyInnerPill(Context ctx, View tab) {
            if (!(tab instanceof ViewGroup)) return;
            ViewGroup vg = (ViewGroup) tab;
            int minW = dpToPx(ctx, 40);
            int maxW = dpToPx(ctx, 76);
            int minH = dpToPx(ctx, 18);
            int maxH = dpToPx(ctx, 38);
            hideLegacyInnerPillRecursive(vg, minW, maxW, minH, maxH, 0);
        }

        private void hideLegacyInnerPillRecursive(ViewGroup group, int minW, int maxW, int minH, int maxH, int depth) {
            if (depth > 3) return;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child instanceof TextView) continue;
                int w = child.getWidth();
                int h = child.getHeight();
                if (child instanceof ViewGroup) {
                    ViewGroup cg = (ViewGroup) child;
                    if (cg.getChildCount() == 0 && w >= minW && w <= maxW && h >= minH && h <= maxH) {
                        if (!hiddenOldPills.containsKey(child)) {
                            hiddenOldPills.put(child, Boolean.TRUE);
                        }
                        if (child.getAlpha() != 0f) child.setAlpha(0f);
                    } else {
                        hideLegacyInnerPillRecursive(cg, minW, maxW, minH, maxH, depth + 1);
                    }
                } else if (w >= minW && w <= maxW && h >= minH && h <= maxH && child.getBackground() != null) {
                    hiddenOldPills.put(child, Boolean.TRUE);
                    if (child.getAlpha() != 0f) child.setAlpha(0f);
                }
            }
        }

        private void hookTabInteractions(View tab) {
            if (hookedTabs.containsKey(tab)) return;
            hookedTabs.put(tab, Boolean.TRUE);
            tab.setOnTouchListener((v, event) -> {
                int action = event.getActionMasked();
                if (pressSquash()) {
                    if (action == MotionEvent.ACTION_DOWN) {
                        v.animate().scaleX(0.89f).scaleY(0.89f).setDuration(90L)
                                .setInterpolator(new DecelerateInterpolator()).start();
                    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(220L)
                                .setInterpolator(new OvershootInterpolator(2.0f)).start();
                    }
                }
                if (action == MotionEvent.ACTION_UP) {
                    scheduleScan(24L);
                    MAIN_HANDLER.postDelayed(() -> {
                        ViewGroup outer = tabBarOuterRef.get();
                        ViewGroup row = tabRowRef.get();
                        if (outer != null && row != null && outer.isAttachedToWindow()) {
                            styleAttachedBar(outer, row, true);
                        }
                    }, 80L);
                }
                // Never consume the touch event so React Native Pressable/haptics work natively.
                return false;
            });
        }

        private List<View> collectVisibleTabs(ViewGroup row) {
            List<View> out = new ArrayList<>();
            for (int i = 0; i < row.getChildCount(); i++) {
                View c = row.getChildAt(i);
                if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0) {
                    out.add(c);
                }
            }
            return out;
        }

        @Nullable
        private TabBarMatch findBottomTabBar(Activity activity, View root) {
            int screenH = root.getHeight();
            int screenW = root.getWidth();
            if (screenH <= 0 || screenW <= 0) return null;

            int minH = dpToPx(activity, MIN_BAR_HEIGHT_DP);
            int maxH = dpToPx(activity, MAX_BAR_HEIGHT_DP);
            int bottomTol = dpToPx(activity, BOTTOM_SNAP_TOLERANCE_DP);
            int[] loc = new int[2];

            return searchForTabBar(root, screenW, screenH, minH, maxH, bottomTol, loc, 0);
        }

        @Nullable
        private TabBarMatch searchForTabBar(
                View node,
                int screenW,
                int screenH,
                int minH,
                int maxH,
                int bottomTol,
                int[] loc,
                int depth
        ) {
            if (!(node instanceof ViewGroup) || node.getVisibility() != View.VISIBLE || depth > 18) {
                return null;
            }
            ViewGroup vg = (ViewGroup) node;
            // Recurse deepest first so we match the actual tablist row, not an ancestor screen wrapper.
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                TabBarMatch deeper = searchForTabBar(vg.getChildAt(i), screenW, screenH, minH, maxH, bottomTol, loc, depth + 1);
                if (deeper != null) return deeper;
            }

            int count = vg.getChildCount();
            if (count < 2 || count > 6) return null;

            int w = vg.getWidth();
            int h = vg.getHeight();
            if (w < screenW * 0.80f || h < minH || h > maxH) return null;

            vg.getLocationOnScreen(loc);
            int bottomEdge = loc[1] + h;
            if (bottomEdge < screenH - bottomTol) return null;

            // Verify children form a horizontal row of Maglev tab buttons.
            int knownHits = 0;
            int clickableHits = 0;
            int visibleHits = 0;
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE || child.getWidth() <= 0) continue;
                visibleHits++;
                if (child.isClickable() || child.isFocusable()) clickableHits++;
                CharSequence desc = child.getContentDescription();
                if (desc != null) {
                    String lower = desc.toString().trim().toLowerCase(Locale.ROOT);
                    for (String prefix : KNOWN_TAB_PREFIXES) {
                        if (lower.equals(prefix) || lower.startsWith(prefix + ",")) {
                            knownHits++;
                            break;
                        }
                    }
                }
            }

            if (visibleHits < 2) return null;
            boolean looksLikeMaglevTabs = knownHits >= 2 || (clickableHits == visibleHits && visibleHits >= 2 && isHorizontalRow(vg));
            if (!looksLikeMaglevTabs) return null;

            ViewGroup outer = vg;
            ViewParent p = vg.getParent();
            if (p instanceof ViewGroup) {
                ViewGroup pg = (ViewGroup) p;
                if (pg.getWidth() >= screenW * 0.85f && pg.getHeight() >= minH && pg.getHeight() <= maxH + dpToPx(vg.getContext(), 48)) {
                    outer = pg;
                }
            }
            return new TabBarMatch(outer, vg);
        }

        private boolean isHorizontalRow(ViewGroup vg) {
            int prevCenterX = -1;
            int firstTop = -1;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c.getVisibility() != View.VISIBLE || c.getWidth() <= 0) continue;
                int centerX = c.getLeft() + c.getWidth() / 2;
                if (prevCenterX >= 0 && centerX <= prevCenterX) return false;
                prevCenterX = centerX;
                if (firstTop < 0) firstTop = c.getTop();
                else if (Math.abs(c.getTop() - firstTop) > Math.max(16, c.getHeight() / 2)) return false;
            }
            return true;
        }
    }

    private static final class TabBarMatch {
        final ViewGroup outer;
        final ViewGroup row;

        TabBarMatch(ViewGroup outer, ViewGroup row) {
            this.outer = outer;
            this.row = row;
        }
    }
}
