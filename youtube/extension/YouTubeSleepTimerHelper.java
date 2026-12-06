package app.morphe.extension.youtube.patches.fullscreen;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AdapterView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Adds a quick-access Sleep timer button directly onto YouTube's video player overlay.
 *
 * Works across three environments seamlessly:
 * 1. Official Morphe modern Exploder UI (integrates natively with Morphe's PlayerOverlayButton
 *    so spacing, background opacity, ripple, shadow, and chapter-title margins stay in sync).
 * 2. Official Morphe legacy player controls (claims an AddOnApi legacy slot if "Restore old
 *    player buttons" is enabled).
 * 3. Standalone stock YouTube without official Morphe (anchors cleanly beside fullscreen_button).
 *
 * Opening YouTube's native Sleep timer:
 * - First tap opens YouTube's native Settings bottom sheet invisibly (zero visual flash), locates
 *   the localized "Sleep timer" row (or "Additional settings" -> "Sleep timer"), clicks it, and
 *   captures YouTube's native {@code sleep_timer_sheet_content} Command via CommandRouter.
 * - Subsequent taps execute the captured Command directly on CommandRouter in 0ms (self-healing:
 *   automatically falls back to the Settings sheet traversal if a cached command ever fails).
 */
@SuppressWarnings("unused")
public final class YouTubeSleepTimerHelper {

    private static final String DRAWABLE_NAME = "morphe_yt_sleep_timer_button";
    private static final String ADDON_BUTTON_SLOT_PREFIX = "morphe_addon_button_";
    private static final byte[] SLEEP_TIMER_SHEET_TOKEN =
            "sleep_timer_sheet_content".getBytes(StandardCharsets.US_ASCII);

    private static final String[] FALLBACK_SLEEP_TIMER_RES_NAMES = {
            "sleep_timer",
            "sleep_timer_title",
            "sleep_timer_menu_title",
            "sleep_timer_content_title",
            "sleep_timer_label",
            "sleep_timer_sheet_title",
            "overflow_sleep_timer",
            "player_overflow_sleep_timer"
    };

    private static final String[] FALLBACK_ADDITIONAL_SETTINGS_RES_NAMES = {
            "additional_settings",
            "more_settings",
            "overflow_additional_settings",
            "player_overflow_additional_settings",
            "player_additional_settings"
    };

    private static final String[] OVERFLOW_BUTTON_ID_NAMES = {
            "player_overflow_button",
            "settings_button",
            "player_settings_button",
            "overflow_button"
    };

    private static final String[] FALLBACK_SLEEP_TIMER_LABELS = {
            "sleep timer",
            "temporizador de apagado",
            "minuteur de mise en veille",
            "sleep-timer",
            "schlaftimer",
            "timer de suspensão",
            "temporizador",
            "स्लीप टाइमर",
            "スリープ タイマー",
            "スリープタイマー",
            "취침 타이머",
            "таймер сна",
            "timer di spegnimento",
            "timer tidur",
            "uyku zamanlayıcısı",
            "مؤقت النوم",
            "wyłącznik czasowy",
            "slaaptimer",
            "hẹn giờ ngủ",
            "ตัวตั้งเวลาปิด",
            "睡眠定时器",
            "睡眠計時器"
    };

    private static final String[] FALLBACK_ADDITIONAL_SETTINGS_LABELS = {
            "additional settings",
            "more settings",
            "configuración adicional",
            "ajustes adicionales",
            "paramètres supplémentaires",
            "weitere einstellungen",
            "configurações adicionais",
            "अतिरिक्त सेटिंग",
            "その他の設定",
            "추가 설정",
            "дополнительные настройки",
            "altre impostazioni",
            "setelan tambahan",
            "ek ayarlar",
            "إعدادات إضافية",
            "dodatkowe ustawienia",
            "aanvullende instellingen",
            "cài đặt bổ sung",
            "การตั้งค่าเพิ่มเติม",
            "其他设置",
            "其他設定"
    };

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final int STATE_IDLE = 0;
    private static final int STATE_LOOKING_FOR_SLEEP_OR_MORE = 1;
    private static final int STATE_LOOKING_FOR_SLEEP_IN_SUBMENU = 2;
    private static final int STATE_WAITING_FOR_SLEEP_SHEET = 3;

    private static final long NAV_POLL_INTERVAL_MS = 40L;
    private static final long NAV_HARD_TIMEOUT_MS = 1600L;
    private static final long COMMAND_VERIFY_DELAY_MS = 280L;
    private static final long COMMAND_CAPTURE_WINDOW_MS = 700L;

    private static final WeakHashMap<View, Boolean> hookedSourceButtons = new WeakHashMap<>();
    private static final WeakHashMap<View, Boolean> hookedLegacyContainers = new WeakHashMap<>();

    private static volatile boolean patchEnabled = false;
    private static volatile boolean lifecycleRegistered = false;
    private static volatile boolean addOnRegistered = false;
    private static volatile boolean stringsResolved = false;

    private static volatile WeakReference<Activity> currentActivityRef = new WeakReference<>(null);
    private static volatile WeakReference<View> lastPlayerSourceButtonRef = new WeakReference<>(null);

    // Localized label sets (all lowercase, trimmed) resolved from YouTube's own Resources.
    private static final List<String> sleepTimerLabels = new ArrayList<>();
    private static final List<String> additionalSettingsLabels = new ArrayList<>();
    private static String primarySleepTimerContentDesc = "Sleep timer";

    // Cached native sleep_timer_sheet_content Command & router for instant 0ms opens.
    private static volatile boolean captureNextSleepTimerCommand = false;
    private static volatile Object cachedSleepTimerCommand = null;
    private static volatile WeakReference<Object> cachedCommandRouterRef = new WeakReference<>(null);
    private static volatile Method cachedRouterExecuteMethod = null;
    private static volatile Method cachedProtoToByteArrayMethod = null;

    // Auto-navigation state machine for YouTube's native Settings bottom sheet.
    private static int navState = STATE_IDLE;
    private static long navStartMs = 0L;
    private static int navPollCount = 0;
    private static boolean clickedAdditionalSettings = false;
    private static boolean scrolledSheetOnce = false;
    private static long sleepRowClickedAtMs = 0L;
    private static WeakReference<View> clickedSleepRowRef = new WeakReference<>(null);
    private static WeakReference<Dialog> lastBottomSheetDialogRef = new WeakReference<>(null);
    private static long lastBottomSheetCreatedMs = 0L;

    // Cloak state so the intermediate Settings sheet does not flash during auto-traversal.
    private static WeakReference<Dialog> cloakedDialogRef = new WeakReference<>(null);
    private static float savedDimAmount = -1f;
    private static Runnable activePollRunnable = null;
    private static Runnable activeTimeoutRunnable = null;
    private static Runnable activeCaptureDisarmRunnable = null;

    private YouTubeSleepTimerHelper() {
    }

    // -------------------------------------------------------------------------
    // Patch entry points
    // -------------------------------------------------------------------------

    /**
     * Hooked at index 0 of YouTube's MainActivity.onCreate(Bundle).
     */
    public static void onSleepTimerPatchEnabled(Activity activity) {
        patchEnabled = true;
        if (activity == null) {
            return;
        }
        currentActivityRef = new WeakReference<>(activity);
        resolveLocalizedLabelsOnce(activity);
        registerLifecycleOnce(activity);
    }

    /**
     * Optional hook in official Morphe's AddOnManager.registerAddOns().
     */
    public static void registerMorpheAddOn() {
        patchEnabled = true;
        if (addOnRegistered) {
            return;
        }
        addOnRegistered = true;
        try {
            Class<?> addOnApi = Class.forName("app.morphe.extension.youtube.addon.AddOnApi");
            Method addOverlayListener = addOnApi.getMethod(
                    "addPlayerOverlayButtonsListener",
                    Consumer.class
            );
            Consumer<View> overlayConsumer = YouTubeSleepTimerHelper::onFullscreenButtonLoaded;
            addOverlayListener.invoke(null, overlayConsumer);

            Method addLegacyListener = addOnApi.getMethod(
                    "addLegacyPlayerControlsListener",
                    Consumer.class
            );
            Consumer<View> legacyConsumer = YouTubeSleepTimerHelper::onLegacyControlsLoaded;
            addLegacyListener.invoke(null, legacyConsumer);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Hooked when YouTube's Exploder UI resolves @id/fullscreen_button, and also invoked
     * via Morphe's AddOnApi.addPlayerOverlayButtonsListener when official Morphe is present.
     */
    public static void onFullscreenButtonLoaded(@Nullable View sourceButton) {
        if (!patchEnabled || sourceButton == null) {
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final View btn = sourceButton;
            MAIN_HANDLER.post(() -> onFullscreenButtonLoaded(btn));
            return;
        }
        try {
            if (isMorpheLegacyButtonsForced()) {
                return;
            }
            if (hookedSourceButtons.containsKey(sourceButton)) {
                return;
            }
            hookedSourceButtons.put(sourceButton, Boolean.TRUE);
            lastPlayerSourceButtonRef = new WeakReference<>(sourceButton);
            resolveLocalizedLabelsOnce(sourceButton.getContext());

            if (tryAddViaMorphePlayerOverlayButton(sourceButton)) {
                return;
            }
            attachStandaloneOverlayButton(sourceButton);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Hooked right before every return-object in BaseBottomSheetDialogFragment.onCreateDialog(Bundle).
     */
    public static void onBottomSheetDialogCreated(@Nullable Dialog dialog) {
        if (!patchEnabled || dialog == null) {
            return;
        }
        lastBottomSheetDialogRef = new WeakReference<>(dialog);
        lastBottomSheetCreatedMs = SystemClock.uptimeMillis();

        if (navState == STATE_IDLE) {
            return;
        }
        if (navState == STATE_WAITING_FOR_SLEEP_SHEET) {
            // A brand-new Dialog just opened after clicking "Sleep timer" -> reveal cleanly!
            MAIN_HANDLER.post(() -> finishNavigationAndReveal(dialog));
            return;
        }

        // Settings or Additional settings dialog just opened during auto-navigation:
        // cloak it briefly while we immediately locate and tap Sleep timer.
        cloakDialog(dialog);
        scheduleSheetPoll(dialog);
    }

    /**
     * Hooked at index 0 of YouTube's CommandRouter executeCommand(Command, Map).
     * Strictly O(1) no-op unless we are actively capturing the native sleep_timer command.
     */
    public static void onCommandExecuted(
            @Nullable Object router,
            @Nullable Object command,
            @Nullable Map<?, ?> context
    ) {
        if (!captureNextSleepTimerCommand || router == null || command == null) {
            return;
        }
        try {
            byte[] bytes = serializeCommand(command);
            if (bytes == null || !containsAsciiBytes(bytes, SLEEP_TIMER_SHEET_TOKEN)) {
                return;
            }
            Method execMethod = findRouterExecuteMethod(router.getClass(), command.getClass());
            if (execMethod != null) {
                cachedSleepTimerCommand = command;
                cachedCommandRouterRef = new WeakReference<>(router);
                cachedRouterExecuteMethod = execMethod;
                captureNextSleepTimerCommand = false;
            }
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Player overlay button integration (Morphe Exploder, Legacy, and Standalone)
    // -------------------------------------------------------------------------

    private static boolean isMorpheLegacyButtonsForced() {
        try {
            Class<?> legacyClass = Class.forName(
                    "app.morphe.extension.youtube.patches.LegacyPlayerControlsPatch"
            );
            Field field = legacyClass.getField("RESTORE_OLD_PLAYER_BUTTONS");
            return Boolean.TRUE.equals(field.get(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean tryAddViaMorphePlayerOverlayButton(View sourceButton) {
        try {
            Context ctx = sourceButton.getContext();
            int drawableId = ctx.getResources().getIdentifier(
                    DRAWABLE_NAME, "drawable", ctx.getPackageName()
            );
            if (drawableId == 0) {
                return false;
            }
            Class<?> overlayClass = Class.forName(
                    "app.morphe.extension.youtube.videoplayer.PlayerOverlayButton"
            );
            Method addButton = overlayClass.getMethod(
                    "addButton",
                    View.class,
                    String.class,
                    View.OnClickListener.class,
                    View.OnLongClickListener.class
            );
            View.OnClickListener onClick = YouTubeSleepTimerHelper::onSleepTimerButtonClicked;
            View.OnLongClickListener onLongClick = YouTubeSleepTimerHelper::onSleepTimerButtonLongClicked;
            Object result = addButton.invoke(null, sourceButton, DRAWABLE_NAME, onClick, onLongClick);
            if (result instanceof ImageView button) {
                button.setContentDescription(primarySleepTimerContentDesc);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void onLegacyControlsLoaded(@Nullable View controlsView) {
        if (!patchEnabled || controlsView == null) {
            return;
        }
        try {
            if (!isMorpheLegacyButtonsForced()) {
                return;
            }
            if (hookedLegacyContainers.containsKey(controlsView)) {
                return;
            }
            Context ctx = controlsView.getContext();
            Resources res = ctx.getResources();
            String pkg = ctx.getPackageName();
            resolveLocalizedLabelsOnce(ctx);

            for (int slot = 1; slot <= 4; slot++) {
                int slotId = res.getIdentifier(ADDON_BUTTON_SLOT_PREFIX + slot, "id", pkg);
                if (slotId == 0) {
                    continue;
                }
                View slotView = controlsView.findViewById(slotId);
                if (slotView instanceof ImageView imageView && slotView.getTag(slotId) == null) {
                    slotView.setTag(slotId, "m3_sleep_timer");
                    hookedLegacyContainers.put(controlsView, Boolean.TRUE);
                    lastPlayerSourceButtonRef = new WeakReference<>(controlsView);
                    applySleepTimerIcon(imageView);
                    imageView.setContentDescription(primarySleepTimerContentDesc);
                    imageView.setVisibility(View.VISIBLE);
                    imageView.setOnClickListener(v -> {
                        pulseButton(v);
                        onSleepTimerButtonClicked(v);
                    });
                    imageView.setOnLongClickListener(v -> {
                        pulseButton(v);
                        return onSleepTimerButtonLongClicked(v);
                    });
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Standalone fallback when official Morphe's PlayerOverlayButton is not present in the APK.
     * Anchors the button cleanly to the left of fullscreen_button (or mute_toggle_button) and
     * mirrors background, ripple, alpha, visibility, and chapter title end-margin.
     */
    private static void attachStandaloneOverlayButton(final View sourceButton) {
        if (!(sourceButton.getParent() instanceof ViewGroup parent)) {
            return;
        }
        final Context ctx = sourceButton.getContext();
        final ImageView button = new ImageView(ctx);
        button.setId(View.generateViewId());
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setContentDescription(primarySleepTimerContentDesc);
        applySleepTimerIcon(button);

        button.setOnClickListener(v -> {
            pulseButton(v);
            onSleepTimerButtonClicked(v);
        });
        button.setOnLongClickListener(v -> {
            pulseButton(v);
            return onSleepTimerButtonLongClicked(v);
        });

        parent.addView(button);

        final Resources res = ctx.getResources();
        final String pkg = ctx.getPackageName();
        final int muteButtonId = res.getIdentifier("mute_toggle_button", "id", pkg);
        final int chapterContainerId = res.getIdentifier("time_bar_chapter_title_container", "id", pkg);
        final int chapterTitleId = res.getIdentifier("time_bar_chapter_title", "id", pkg);

        final WeakReference<View> sourceRef = new WeakReference<>(sourceButton);
        final WeakReference<ImageView> buttonRef = new WeakReference<>(button);

        button.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Nullable
            private Drawable.ConstantState lastBgState = null;
            private WeakReference<View> chapterContainerRef = new WeakReference<>(null);
            private int lastReservedMargin = -1;

            @Override
            public boolean onPreDraw() {
                View src = sourceRef.get();
                ImageView btn = buttonRef.get();
                if (src == null || btn == null || !src.isAttachedToWindow()) {
                    return true;
                }
                try {
                    int w = src.getWidth();
                    int h = src.getHeight();
                    if (w <= 0 || h <= 0) {
                        return true;
                    }
                    ViewGroup.LayoutParams lp = btn.getLayoutParams();
                    if (lp != null && (lp.width != w || lp.height != h)) {
                        lp.width = w;
                        lp.height = h;
                        btn.setLayoutParams(lp);
                    }

                    View muteBtn = null;
                    if (muteButtonId != 0 && src.getParent() instanceof ViewGroup vg) {
                        View m = vg.findViewById(muteButtonId);
                        if (m != null && m.getVisibility() == View.VISIBLE && m.getWidth() > 0) {
                            muteBtn = m;
                        }
                    }

                    float spacingScale = (muteBtn != null)
                            ? (res.getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 0.90f : 0.85f)
                            : 1.0f;
                    float anchorX = (muteBtn != null) ? muteBtn.getX() : src.getX();
                    float targetX = Math.round(anchorX - w * spacingScale);
                    if (btn.getX() != targetX) {
                        btn.setX(targetX);
                    }
                    float targetY = src.getY();
                    if (btn.getY() != targetY) {
                        btn.setY(targetY);
                    }

                    Drawable srcBg = src.getBackground();
                    Drawable.ConstantState cs = (srcBg != null) ? srcBg.getConstantState() : null;
                    if (cs != lastBgState) {
                        btn.setBackground(cs != null ? cs.newDrawable().mutate() : srcBg);
                        lastBgState = cs;
                    }

                    float srcAlpha = src.getAlpha();
                    if (btn.getAlpha() != srcAlpha) {
                        btn.setAlpha(srcAlpha);
                    }
                    int srcVis = src.getVisibility();
                    if (btn.getVisibility() != srcVis) {
                        btn.setVisibility(srcVis);
                    }

                    // Keep chapter title clear of our button.
                    if (chapterContainerId != 0) {
                        View chapterContainer = chapterContainerRef.get();
                        if (chapterContainer == null || !chapterContainer.isAttachedToWindow()) {
                            chapterContainer = findAncestorDescendantById(src, chapterContainerId);
                            chapterContainerRef = new WeakReference<>(chapterContainer);
                            lastReservedMargin = -1;
                        }
                        if (chapterContainer != null) {
                            if (chapterTitleId != 0) {
                                View titleView = chapterContainer.findViewById(chapterTitleId);
                                if (titleView instanceof TextView tv && tv.getMaxWidth() != Integer.MAX_VALUE) {
                                    tv.setMaxWidth(Integer.MAX_VALUE);
                                }
                            }
                            int slots = (muteBtn != null) ? 2 : 1;
                            int reserved = Math.round(slots * spacingScale * w);
                            if (lastReservedMargin != reserved
                                    && chapterContainer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                                lastReservedMargin = reserved;
                                if (mlp.getMarginEnd() < reserved) {
                                    mlp.setMarginEnd(reserved);
                                    chapterContainer.setLayoutParams(mlp);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                return true;
            }
        });
    }

    private static void applySleepTimerIcon(ImageView imageView) {
        Context ctx = imageView.getContext();
        int drawableId = ctx.getResources().getIdentifier(
                DRAWABLE_NAME, "drawable", ctx.getPackageName()
        );
        if (drawableId != 0) {
            imageView.setImageResource(drawableId);
        } else {
            imageView.setImageDrawable(new SleepTimerIconDrawable(ctx.getResources().getDisplayMetrics().density));
        }
    }

    private static void pulseButton(View view) {
        try {
            view.animate().cancel();
            view.setScaleX(0.88f);
            view.setScaleY(0.88f);
            view.animate().scaleX(1f).scaleY(1f).setDuration(140L).start();
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Click handling: Strategy 1 (instant CommandRouter) + Strategy 2 (native sheet traversal)
    // -------------------------------------------------------------------------

    private static void onSleepTimerButtonClicked(View buttonView) {
        try {
            if (buttonView != null) {
                resolveLocalizedLabelsOnce(buttonView.getContext());
            }
            if (tryExecuteCachedSleepTimerCommand(buttonView)) {
                return;
            }
            openSleepTimerViaSettingsMenu(buttonView);
        } catch (Throwable ignored) {
        }
    }

    private static boolean onSleepTimerButtonLongClicked(View buttonView) {
        try {
            // Long-press clears any cached Command and opens fresh via YouTube's Settings sheet.
            cachedSleepTimerCommand = null;
            openSleepTimerViaSettingsMenu(buttonView);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean tryExecuteCachedSleepTimerCommand(@Nullable View buttonView) {
        Object cmd = cachedSleepTimerCommand;
        Object router = cachedCommandRouterRef.get();
        Method execMethod = cachedRouterExecuteMethod;
        if (cmd == null || router == null || execMethod == null) {
            return false;
        }
        try {
            final long beforeDialogMs = lastBottomSheetCreatedMs;
            execMethod.invoke(router, cmd, new HashMap<String, Object>());
            // Self-healing verification: if YouTube didn't open a sheet (e.g. account switched or
            // router detached), clear cache and seamlessly fall back to Strategy 2.
            final WeakReference<View> btnRef = new WeakReference<>(buttonView);
            MAIN_HANDLER.postDelayed(() -> {
                if (lastBottomSheetCreatedMs == beforeDialogMs) {
                    Dialog existing = lastBottomSheetDialogRef.get();
                    if (existing == null || !existing.isShowing()) {
                        cachedSleepTimerCommand = null;
                        openSleepTimerViaSettingsMenu(btnRef.get());
                    }
                }
            }, COMMAND_VERIFY_DELAY_MS);
            return true;
        } catch (Throwable ignored) {
            cachedSleepTimerCommand = null;
            return false;
        }
    }

    private static void openSleepTimerViaSettingsMenu(@Nullable View buttonView) {
        cancelPendingNavigation(true);

        View overflowBtn = findPlayerOverflowButton(buttonView);
        if (overflowBtn == null) {
            Context ctx = (buttonView != null) ? buttonView.getContext() : currentActivityRef.get();
            if (ctx != null) {
                Toast.makeText(ctx, primarySleepTimerContentDesc, Toast.LENGTH_SHORT).show();
            }
            return;
        }

        navState = STATE_LOOKING_FOR_SLEEP_OR_MORE;
        navStartMs = SystemClock.uptimeMillis();
        navPollCount = 0;
        clickedAdditionalSettings = false;
        scrolledSheetOnce = false;
        sleepRowClickedAtMs = 0L;
        clickedSleepRowRef = new WeakReference<>(null);

        // Hard failsafe timeout: NEVER leave any dialog cloaked.
        activeTimeoutRunnable = () -> {
            if (navState != STATE_IDLE) {
                finishNavigationAndReveal(cloakedDialogRef.get());
            }
        };
        MAIN_HANDLER.postDelayed(activeTimeoutRunnable, NAV_HARD_TIMEOUT_MS);

        final long beforeDialogMs = lastBottomSheetCreatedMs;
        boolean clicked = overflowBtn.performClick();
        if (!clicked) {
            dispatchSyntheticTap(overflowBtn);
        }

        // Fallback in case YouTube reused an already-created Dialog without calling onCreateDialog again.
        MAIN_HANDLER.postDelayed(() -> {
            if (navState == STATE_IDLE) {
                return;
            }
            if (lastBottomSheetCreatedMs == beforeDialogMs) {
                Dialog existing = lastBottomSheetDialogRef.get();
                if (existing != null && existing.isShowing()) {
                    cloakDialog(existing);
                    scheduleSheetPoll(existing);
                }
            }
        }, 90L);
    }

    // -------------------------------------------------------------------------
    // Native Settings BottomSheet seamless auto-traversal
    // -------------------------------------------------------------------------

    private static void cloakDialog(@Nullable Dialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            Dialog prev = cloakedDialogRef.get();
            if (prev != null && prev != dialog) {
                revealDialog(prev);
            }
            cloakedDialogRef = new WeakReference<>(dialog);
            Window w = dialog.getWindow();
            if (w != null) {
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp != null && savedDimAmount < 0f) {
                    savedDimAmount = lp.dimAmount;
                }
                w.setDimAmount(0f);
                View decor = w.getDecorView();
                if (decor != null) {
                    decor.setAlpha(0f);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void revealDialog(@Nullable Dialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            Window w = dialog.getWindow();
            if (w != null) {
                if (savedDimAmount >= 0f) {
                    w.setDimAmount(savedDimAmount);
                } else {
                    w.setDimAmount(0.5f);
                }
                View decor = w.getDecorView();
                if (decor != null && decor.getAlpha() < 1f) {
                    decor.setAlpha(1f);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cloakedDialogRef.get() == dialog) {
                cloakedDialogRef = new WeakReference<>(null);
                savedDimAmount = -1f;
            }
        }
    }

    private static void finishNavigationAndReveal(@Nullable Dialog preferredDialog) {
        Dialog cloaked = cloakedDialogRef.get();
        cancelPendingNavigation(false);
        if (cloaked != null) {
            revealDialog(cloaked);
        }
        if (preferredDialog != null && preferredDialog != cloaked) {
            revealDialog(preferredDialog);
        }
    }

    private static void cancelPendingNavigation(boolean revealCloaked) {
        navState = STATE_IDLE;
        if (activePollRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activePollRunnable);
            activePollRunnable = null;
        }
        if (activeTimeoutRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activeTimeoutRunnable);
            activeTimeoutRunnable = null;
        }
        if (revealCloaked) {
            Dialog cloaked = cloakedDialogRef.get();
            if (cloaked != null) {
                revealDialog(cloaked);
            }
        }
    }

    private static void scheduleSheetPoll(final Dialog dialog) {
        if (activePollRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activePollRunnable);
        }
        final WeakReference<Dialog> dialogRef = new WeakReference<>(dialog);
        activePollRunnable = new Runnable() {
            @Override
            public void run() {
                if (navState == STATE_IDLE) {
                    return;
                }
                if (SystemClock.uptimeMillis() - navStartMs > NAV_HARD_TIMEOUT_MS) {
                    finishNavigationAndReveal(dialogRef.get());
                    return;
                }
                Dialog dlg = dialogRef.get();
                if (dlg == null) {
                    finishNavigationAndReveal(null);
                    return;
                }
                Window w = dlg.getWindow();
                View decor = (w != null) ? w.getDecorView() : null;
                if (decor == null) {
                    MAIN_HANDLER.postDelayed(this, NAV_POLL_INTERVAL_MS);
                    return;
                }

                // Re-enforce alpha 0 on first few frames in case BottomSheetDialog animates alpha in.
                if (navState != STATE_WAITING_FOR_SLEEP_SHEET && decor.getAlpha() > 0f) {
                    decor.setAlpha(0f);
                }

                if (navState == STATE_WAITING_FOR_SLEEP_SHEET) {
                    View clickedRow = clickedSleepRowRef.get();
                    long elapsed = SystemClock.uptimeMillis() - sleepRowClickedAtMs;
                    boolean rowGone = (clickedRow == null || !clickedRow.isAttachedToWindow() || !clickedRow.isShown());
                    if (rowGone || elapsed >= 180L) {
                        finishNavigationAndReveal(dlg);
                        return;
                    }
                    MAIN_HANDLER.postDelayed(this, NAV_POLL_INTERVAL_MS);
                    return;
                }

                navPollCount++;
                List<RowMatch> rows = collectVisibleMenuRows(decor);

                // Priority 1: Look for the "Sleep timer" row across the entire visible sheet.
                View sleepTimerRow = findMatchingRow(rows, sleepTimerLabels);
                if (sleepTimerRow != null) {
                    armSleepTimerCommandCapture();
                    clickedSleepRowRef = new WeakReference<>(sleepTimerRow);
                    sleepRowClickedAtMs = SystemClock.uptimeMillis();
                    navState = STATE_WAITING_FOR_SLEEP_SHEET;
                    clickMenuRow(sleepTimerRow);
                    MAIN_HANDLER.postDelayed(this, 60L);
                    return;
                }

                // Priority 2: Wait until at least 3 menu rows are bound before clicking Additional settings
                // so we never miss a Sleep timer row still binding on frame 1.
                if (navState == STATE_LOOKING_FOR_SLEEP_OR_MORE
                        && !clickedAdditionalSettings
                        && (rows.size() >= 3 || navPollCount >= 4)) {
                    View moreSettingsRow = findMatchingRow(rows, additionalSettingsLabels);
                    if (moreSettingsRow != null) {
                        clickedAdditionalSettings = true;
                        scrolledSheetOnce = false;
                        navPollCount = 0;
                        navState = STATE_LOOKING_FOR_SLEEP_IN_SUBMENU;
                        clickMenuRow(moreSettingsRow);
                        MAIN_HANDLER.postDelayed(this, 70L);
                        return;
                    }
                }

                // Priority 3: If the sheet is scrollable and neither item was visible yet, scroll down once.
                if (!scrolledSheetOnce && navPollCount >= 4 && !rows.isEmpty()) {
                    if (scrollFirstScrollableContainerDown(decor)) {
                        scrolledSheetOnce = true;
                        MAIN_HANDLER.postDelayed(this, 70L);
                        return;
                    }
                }

                MAIN_HANDLER.postDelayed(this, NAV_POLL_INTERVAL_MS);
            }
        };
        MAIN_HANDLER.postDelayed(activePollRunnable, 20L);
    }

    private static void armSleepTimerCommandCapture() {
        captureNextSleepTimerCommand = true;
        if (activeCaptureDisarmRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activeCaptureDisarmRunnable);
        }
        activeCaptureDisarmRunnable = () -> captureNextSleepTimerCommand = false;
        MAIN_HANDLER.postDelayed(activeCaptureDisarmRunnable, COMMAND_CAPTURE_WINDOW_MS);
    }

    private static final class RowMatch {
        final View view;
        final String normalizedText;

        RowMatch(View view, String normalizedText) {
            this.view = view;
            this.normalizedText = normalizedText;
        }
    }

    private static List<RowMatch> collectVisibleMenuRows(View root) {
        List<RowMatch> out = new ArrayList<>(24);
        collectVisibleMenuRowsRecursive(root, out, 0);
        return out;
    }

    private static void collectVisibleMenuRowsRecursive(View view, List<RowMatch> out, int depth) {
        if (view == null || depth > 22 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        String label = extractViewLabel(view);
        if (!label.isEmpty()) {
            out.add(new RowMatch(view, label));
        }
        if (view instanceof ViewGroup vg) {
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                collectVisibleMenuRowsRecursive(vg.getChildAt(i), out, depth + 1);
            }
        }
    }

    /**
     * Extracts text from classic TextViews, View contentDescriptions, AND Litho/Elements
     * ComponentHost AccessibilityNodeInfo (where text is drawn directly via TextDrawable).
     */
    private static String extractViewLabel(View view) {
        StringBuilder sb = null;
        if (view instanceof TextView tv) {
            CharSequence t = tv.getText();
            if (!TextUtils.isEmpty(t)) {
                sb = appendSegment(sb, t);
            }
        }
        CharSequence cd = view.getContentDescription();
        if (!TextUtils.isEmpty(cd)) {
            sb = appendSegment(sb, cd);
        }
        // Only query AccessibilityNodeInfo on leaf/clickable Litho/ComponentHost nodes when needed.
        if (sb == null && (view.isClickable() || isLithoOrHostView(view))) {
            AccessibilityNodeInfo info = null;
            try {
                info = AccessibilityNodeInfo.obtain();
                view.onInitializeAccessibilityNodeInfo(info);
                CharSequence infoText = info.getText();
                if (!TextUtils.isEmpty(infoText)) {
                    sb = appendSegment(sb, infoText);
                }
                CharSequence infoCd = info.getContentDescription();
                if (!TextUtils.isEmpty(infoCd)) {
                    sb = appendSegment(sb, infoCd);
                }
            } catch (Throwable ignored) {
            } finally {
                if (info != null) {
                    try {
                        info.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (sb == null || sb.length() == 0) {
            return "";
        }
        return sb.toString().trim().toLowerCase(Locale.ROOT);
    }

    private static StringBuilder appendSegment(@Nullable StringBuilder sb, CharSequence segment) {
        if (sb == null) {
            sb = new StringBuilder(segment.length() + 16);
        } else if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(segment);
        return sb;
    }

    private static boolean isLithoOrHostView(View view) {
        String name = view.getClass().getSimpleName();
        return name.contains("Litho") || name.contains("ComponentHost") || name.contains("Elements");
    }

    @Nullable
    private static View findMatchingRow(List<RowMatch> rows, List<String> targets) {
        if (rows.isEmpty() || targets.isEmpty()) {
            return null;
        }
        View bestFallback = null;
        for (int i = 0; i < rows.size(); i++) {
            RowMatch row = rows.get(i);
            String text = row.normalizedText;
            for (int t = 0; t < targets.size(); t++) {
                String target = targets.get(t);
                if (matchesMenuLabel(text, target)) {
                    View clickable = findClickableTarget(row.view);
                    if (clickable != null) {
                        return clickable;
                    }
                    if (bestFallback == null) {
                        bestFallback = row.view;
                    }
                }
            }
        }
        return bestFallback;
    }

    private static boolean matchesMenuLabel(String normalizedRowText, String target) {
        if (normalizedRowText.equals(target)) {
            return true;
        }
        // Litho accessibility strings frequently combine title + current value, e.g.
        // "sleep timer, off" or "sleep timer, 15 minutes" or "sleep timer off".
        if (normalizedRowText.startsWith(target)) {
            if (normalizedRowText.length() == target.length()) {
                return true;
            }
            char next = normalizedRowText.charAt(target.length());
            return next == ' ' || next == ',' || next == ':' || next == '\n'
                    || next == '\u00B7' || next == '-' || next == '(' || next == '\u2022';
        }
        return normalizedRowText.contains(target) && normalizedRowText.length() <= target.length() + 40;
    }

    @Nullable
    private static View findClickableTarget(View view) {
        View cur = view;
        for (int hops = 0; hops < 6 && cur != null; hops++) {
            if (cur.isClickable() && cur.isEnabled() && cur.getVisibility() == View.VISIBLE) {
                return cur;
            }
            ViewParent p = cur.getParent();
            if (p instanceof AdapterView<?>) {
                return cur;
            }
            cur = (p instanceof View pv) ? pv : null;
        }
        return null;
    }

    private static void clickMenuRow(View target) {
        if (target == null) {
            return;
        }
        try {
            // Case 1: Classic ListView / AdapterView row.
            View cur = target;
            for (int hops = 0; hops < 5 && cur != null; hops++) {
                ViewParent parent = cur.getParent();
                if (parent instanceof AdapterView<?> adapterView) {
                    int pos = adapterView.getPositionForView(cur);
                    if (pos != AdapterView.INVALID_POSITION) {
                        long id = adapterView.getItemIdAtPosition(pos);
                        if (adapterView.performItemClick(cur, pos, id)) {
                            return;
                        }
                    }
                    break;
                }
                cur = (parent instanceof View pv) ? pv : null;
            }

            // Case 2: Standard clickable View / Litho ComponentClickListener.
            View clickable = findClickableTarget(target);
            if (clickable != null && clickable.performClick()) {
                return;
            }
            if (target.performClick()) {
                return;
            }

            // Case 3: Litho / Elements touch-listener fallback.
            dispatchSyntheticTap(clickable != null ? clickable : target);
        } catch (Throwable ignored) {
        }
    }

    private static void dispatchSyntheticTap(View view) {
        try {
            int w = view.getWidth();
            int h = view.getHeight();
            float x = (w > 0) ? w * 0.5f : 10f;
            float y = (h > 0) ? h * 0.5f : 10f;
            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent up = MotionEvent.obtain(downTime, downTime + 25L, MotionEvent.ACTION_UP, x, y, 0);
            try {
                view.dispatchTouchEvent(down);
                view.dispatchTouchEvent(up);
            } finally {
                down.recycle();
                up.recycle();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean scrollFirstScrollableContainerDown(View root) {
        View scrollable = findScrollableView(root, 0);
        if (scrollable == null) {
            return false;
        }
        try {
            int step = Math.max(scrollable.getHeight(), 400);
            scrollable.scrollBy(0, step);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Nullable
    private static View findScrollableView(View view, int depth) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view.canScrollVertically(1)) {
            return view;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findScrollableView(vg.getChildAt(i), depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Finding YouTube's player Settings gear button (@id/player_overflow_button)
    // -------------------------------------------------------------------------

    @Nullable
    private static View findPlayerOverflowButton(@Nullable View buttonView) {
        View anchor = (buttonView != null) ? buttonView : lastPlayerSourceButtonRef.get();
        Context ctx = (anchor != null) ? anchor.getContext() : currentActivityRef.get();
        if (ctx == null) {
            return null;
        }
        Resources res = ctx.getResources();
        String pkg = ctx.getPackageName();

        for (String idName : OVERFLOW_BUTTON_ID_NAMES) {
            int id = res.getIdentifier(idName, "id", pkg);
            if (id == 0) {
                continue;
            }
            if (anchor != null) {
                View found = findAncestorDescendantById(anchor, id);
                if (found != null) {
                    return found;
                }
            }
            Activity act = currentActivityRef.get();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                View found = act.findViewById(id);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    @Nullable
    private static View findAncestorDescendantById(View start, int id) {
        View cur = start;
        int hops = 0;
        while (cur != null && hops < 12) {
            View found = cur.findViewById(id);
            if (found != null) {
                return found;
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View pv) ? pv : null;
            hops++;
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // CommandRouter serialization & reflection helpers
    // -------------------------------------------------------------------------

    @Nullable
    private static byte[] serializeCommand(Object command) {
        try {
            Method m = cachedProtoToByteArrayMethod;
            if (m == null || !m.getDeclaringClass().isInstance(command)) {
                m = command.getClass().getMethod("toByteArray");
                cachedProtoToByteArrayMethod = m;
            }
            Object result = m.invoke(command);
            return (result instanceof byte[] b) ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static Method findRouterExecuteMethod(Class<?> routerClass, Class<?> commandClass) {
        try {
            Class<?> cur = routerClass;
            while (cur != null && cur != Object.class) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (m.getReturnType() != void.class) {
                        continue;
                    }
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length == 2
                            && params[0].isAssignableFrom(commandClass)
                            && params[1] == Map.class) {
                        m.setAccessible(true);
                        return m;
                    }
                }
                cur = cur.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean containsAsciiBytes(byte[] haystack, byte[] needle) {
        int limit = haystack.length - needle.length;
        if (limit < 0) {
            return false;
        }
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Localized string resolution (patch-time discovered IDs + fallbacks)
    // -------------------------------------------------------------------------

    private static void resolveLocalizedLabelsOnce(@Nullable Context context) {
        if (stringsResolved || context == null) {
            return;
        }
        synchronized (YouTubeSleepTimerHelper.class) {
            if (stringsResolved) {
                return;
            }
            Set<String> sleepSet = new LinkedHashSet<>();
            Set<String> moreSet = new LinkedHashSet<>();
            try {
                Resources res = context.getResources();
                String pkg = context.getPackageName();

                // 1. Exact resource names discovered at patch time from YouTube's res/values/strings.xml
                //    (automatically translates into all 80+ languages YouTube supports).
                addStringsFromCsvRes(res, pkg, "morphe_yt_sleep_timer_res_names", sleepSet, true);
                addStringsFromCsvRes(res, pkg, "morphe_yt_additional_settings_res_names", moreSet, false);

                // 2. Known candidate YouTube resource names.
                for (String resName : FALLBACK_SLEEP_TIMER_RES_NAMES) {
                    addStringByResName(res, pkg, resName, sleepSet, true);
                }
                for (String resName : FALLBACK_ADDITIONAL_SETTINGS_RES_NAMES) {
                    addStringByResName(res, pkg, resName, moreSet, false);
                }
            } catch (Throwable ignored) {
            }

            // 3. Built-in multilingual fallbacks.
            for (String s : FALLBACK_SLEEP_TIMER_LABELS) {
                sleepSet.add(s);
            }
            for (String s : FALLBACK_ADDITIONAL_SETTINGS_LABELS) {
                moreSet.add(s);
            }

            sleepTimerLabels.clear();
            sleepTimerLabels.addAll(sleepSet);
            additionalSettingsLabels.clear();
            additionalSettingsLabels.addAll(moreSet);
            stringsResolved = true;
        }
    }

    private static void addStringsFromCsvRes(
            Resources res,
            String pkg,
            String csvResName,
            Set<String> target,
            boolean updatePrimaryContentDesc
    ) {
        int csvId = res.getIdentifier(csvResName, "string", pkg);
        if (csvId == 0) {
            return;
        }
        String csv = res.getString(csvId);
        if (TextUtils.isEmpty(csv)) {
            return;
        }
        String[] names = csv.split(",");
        for (String name : names) {
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                addStringByResName(res, pkg, trimmed, target, updatePrimaryContentDesc);
            }
        }
    }

    private static void addStringByResName(
            Resources res,
            String pkg,
            String resName,
            Set<String> target,
            boolean updatePrimaryContentDesc
    ) {
        try {
            int id = res.getIdentifier(resName, "string", pkg);
            if (id == 0) {
                return;
            }
            String value = res.getString(id);
            if (TextUtils.isEmpty(value)) {
                return;
            }
            String trimmed = value.trim();
            if (trimmed.isEmpty() || trimmed.length() > 48) {
                return;
            }
            if (updatePrimaryContentDesc && "Sleep timer".equals(primarySleepTimerContentDesc)) {
                primarySleepTimerContentDesc = trimmed;
            }
            target.add(trimmed.toLowerCase(Locale.ROOT));
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle tracking
    // -------------------------------------------------------------------------

    private static void registerLifecycleOnce(Activity activity) {
        if (lifecycleRegistered) {
            return;
        }
        Application app = activity.getApplication();
        if (app == null) {
            return;
        }
        synchronized (YouTubeSleepTimerHelper.class) {
            if (lifecycleRegistered) {
                return;
            }
            lifecycleRegistered = true;
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity act, @Nullable Bundle savedInstanceState) {
                    if (isMainActivity(act)) {
                        currentActivityRef = new WeakReference<>(act);
                    }
                }

                @Override
                public void onActivityStarted(@NonNull Activity act) {
                    if (isMainActivity(act)) {
                        currentActivityRef = new WeakReference<>(act);
                    }
                }

                @Override
                public void onActivityResumed(@NonNull Activity act) {
                    if (isMainActivity(act)) {
                        currentActivityRef = new WeakReference<>(act);
                    }
                }

                @Override
                public void onActivityPaused(@NonNull Activity act) {
                    if (isMainActivity(act) && navState != STATE_IDLE) {
                        cancelPendingNavigation(true);
                    }
                }

                @Override
                public void onActivityStopped(@NonNull Activity act) {
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity act, @NonNull Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(@NonNull Activity act) {
                    if (currentActivityRef.get() == act) {
                        cachedSleepTimerCommand = null;
                        cachedCommandRouterRef = new WeakReference<>(null);
                        cancelPendingNavigation(true);
                    }
                }
            });
        }
    }

    private static boolean isMainActivity(@Nullable Activity activity) {
        if (activity == null) {
            return false;
        }
        String name = activity.getClass().getName();
        return name.endsWith(".MainActivity")
                || name.endsWith(".WatchWhileActivity")
                || name.contains("watchwhile");
    }

    // -------------------------------------------------------------------------
    // Programmatic vector-equivalent fallback icon (crescent moon + Z)
    // -------------------------------------------------------------------------

    private static final class SleepTimerIconDrawable extends Drawable {
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path moonPath = new Path();
        private final Path zPath = new Path();
        private final int intrinsicPx;

        SleepTimerIconDrawable(float density) {
            this.intrinsicPx = Math.round(24f * density);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setColor(Color.WHITE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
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
            Rect b = getBounds();
            if (b.isEmpty()) {
                return;
            }
            float size = Math.min(b.width(), b.height());
            float scale = size / 24f;
            float ox = b.left + (b.width() - size) * 0.5f;
            float oy = b.top + (b.height() - size) * 0.5f;

            strokePaint.setStrokeWidth(1.9f * scale);

            // Crescent moon centered at (11.5, 13.0) with outer R=7.5 and inner cutout R=6.2
            moonPath.reset();
            RectF outer = new RectF(ox + 4.0f * scale, oy + 5.5f * scale, ox + 19.0f * scale, oy + 20.5f * scale);
            RectF inner = new RectF(ox + 11.36f * scale, oy + 3.01f * scale, ox + 23.76f * scale, oy + 15.41f * scale);
            moonPath.arcTo(outer, 18f, 260f, true);
            moonPath.arcTo(inner, -144f, -136f, false);
            moonPath.close();
            canvas.drawPath(moonPath, strokePaint);

            // Crisp "Z" in the upper-right cutout pocket
            zPath.reset();
            zPath.moveTo(ox + 15.0f * scale, oy + 4.2f * scale);
            zPath.lineTo(ox + 20.0f * scale, oy + 4.2f * scale);
            zPath.lineTo(ox + 15.0f * scale, oy + 9.5f * scale);
            zPath.lineTo(ox + 20.0f * scale, oy + 9.5f * scale);
            canvas.drawPath(zPath, strokePaint);
        }

        @Override
        public void setAlpha(int alpha) {
            strokePaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            strokePaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
