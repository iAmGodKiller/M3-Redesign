package app.morphe.extension.youtube.patches.fullscreen;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.theme.ThemeUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Native YouTube-styled bottom sheet presenting the unified watch action-bar menu,
 * player settings menu, and flattened "More" submenu in a single clean list.
 */
final class YouTubeUnifiedMenusSheet {

    static final int SOURCE_ACTION_BAR = 1;
    static final int SOURCE_PLAYER_MAIN = 2;
    static final int SOURCE_PLAYER_MORE = 3;

    static final class MenuEntry {
        final int source;
        final String title;
        final String valueText;
        final String normalizedKey;
        final int rowIndex;
        final boolean isSwitch;
        boolean isChecked;
        final boolean isEnabled;
        final boolean hasChevron;
        boolean dividerBefore;
        @Nullable
        Bitmap iconBitmap;
        @Nullable
        final Object tapHandler;

        MenuEntry(
                int source,
                @NonNull String title,
                @Nullable String valueText,
                @NonNull String normalizedKey,
                int rowIndex,
                boolean isSwitch,
                boolean isChecked,
                boolean isEnabled,
                boolean hasChevron,
                boolean dividerBefore,
                @Nullable Bitmap iconBitmap,
                @Nullable Object tapHandler
        ) {
            this.source = source;
            this.title = title;
            this.valueText = valueText != null ? valueText : "";
            this.normalizedKey = normalizedKey;
            this.rowIndex = rowIndex;
            this.isSwitch = isSwitch;
            this.isChecked = isChecked;
            this.isEnabled = isEnabled;
            this.hasChevron = hasChevron;
            this.dividerBefore = dividerBefore;
            this.iconBitmap = iconBitmap;
            this.tapHandler = tapHandler;
        }
    }

    interface EntryClickListener {
        void onEntryClicked(@NonNull MenuEntry entry, @Nullable Dialog sheetDialog);
    }

    private YouTubeUnifiedMenusSheet() {
    }

    @Nullable
    static Dialog show(
            @NonNull Activity activity,
            @NonNull List<MenuEntry> entries,
            @NonNull EntryClickListener listener,
            @Nullable Runnable onDismiss
    ) {
        if (activity.isFinishing() || activity.isDestroyed() || entries.isEmpty()) {
            return null;
        }
        try {
            Palette palette = Palette.of(activity);
            Dialog dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(true);

            FrameLayout overlayRoot = new FrameLayout(activity);
            overlayRoot.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            LinearLayout sheet = new LinearLayout(activity);
            sheet.setOrientation(LinearLayout.VERTICAL);
            sheet.setClipToPadding(false);
            sheet.setBackground(topRoundedBackground(palette.surface, dp(activity, 16)));

            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            int screenHeight = activity.getResources().getDisplayMetrics().heightPixels;
            boolean isLandscape = activity.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            int sheetWidth = isLandscape
                    ? Math.min(screenWidth - dp(activity, 32), dp(activity, 460))
                    : ViewGroup.LayoutParams.MATCH_PARENT;

            FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                    sheetWidth,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
            );
            overlayRoot.addView(sheet, sheetLp);

            // Top drag handle bar (matches YouTube's native 36x4dp pill handle)
            LinearLayout handleContainer = new LinearLayout(activity);
            handleContainer.setOrientation(LinearLayout.VERTICAL);
            handleContainer.setGravity(Gravity.CENTER_HORIZONTAL);
            handleContainer.setPadding(0, dp(activity, 10), 0, dp(activity, 8));

            View handleBar = new View(activity);
            GradientDrawable handleBg = new GradientDrawable();
            handleBg.setShape(GradientDrawable.RECTANGLE);
            handleBg.setCornerRadius(dp(activity, 2));
            handleBg.setColor(palette.handle);
            handleBar.setBackground(handleBg);
            handleContainer.addView(handleBar, new LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4)));
            sheet.addView(handleContainer, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            // Drag-to-dismiss touch listener on top handle bar
            attachDragToDismiss(handleContainer, sheet, dialog);

            // Scrollable menu list capped at 82% of viewport height
            ScrollView scrollView = new ScrollView(activity);
            scrollView.setVerticalScrollBarEnabled(false);
            scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

            LinearLayout listContainer = new LinearLayout(activity);
            listContainer.setOrientation(LinearLayout.VERTICAL);
            listContainer.setPadding(0, 0, 0, dp(activity, 12));

            int maxListHeight = Math.round(screenHeight * 0.78f);

            for (int i = 0; i < entries.size(); i++) {
                MenuEntry entry = entries.get(i);
                if (i > 0 && entry.dividerBefore) {
                    listContainer.addView(createDivider(activity, palette.divider));
                }
                View rowView = createMenuRow(activity, entry, palette, dialog, listener);
                listContainer.addView(rowView);
            }

            scrollView.addView(listContainer, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            // Constrain height neatly so short sheets wrap tightly and tall sheets scroll cleanly.
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            sheet.addView(scrollView, scrollLp);
            scrollView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
                if (v.getHeight() > maxListHeight) {
                    ViewGroup.LayoutParams lp = v.getLayoutParams();
                    if (lp != null && lp.height != maxListHeight) {
                        lp.height = maxListHeight;
                        v.setLayoutParams(lp);
                    }
                }
            });

            // Respect system navigation bar bottom inset so last row never sits under gesture bar.
            final int baseBottomPad = dp(activity, 12);
            sheet.setOnApplyWindowInsetsListener((v, insets) -> {
                int navBottom = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                } else {
                    //noinspection deprecation
                    navBottom = insets.getSystemWindowInsetBottom();
                }
                listContainer.setPadding(0, 0, 0, baseBottomPad + navBottom);
                return insets;
            });

            dialog.setContentView(overlayRoot);

            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                window.setGravity(Gravity.BOTTOM);
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                WindowManager.LayoutParams lp = window.getAttributes();
                if (lp != null) {
                    lp.dimAmount = 0.55f;
                    lp.gravity = Gravity.BOTTOM;
                    window.setAttributes(lp);
                }
                window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                window.setWindowAnimations(0);
            }

            final List<Bitmap> ownedBitmaps = new ArrayList<>();
            for (MenuEntry entry : entries) {
                if (entry.iconBitmap != null) {
                    ownedBitmaps.add(entry.iconBitmap);
                }
            }

            dialog.setOnDismissListener(d -> {
                for (Bitmap bmp : ownedBitmaps) {
                    if (bmp != null && !bmp.isRecycled()) {
                        try {
                            bmp.recycle();
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
                ownedBitmaps.clear();
                if (onDismiss != null) {
                    onDismiss.run();
                }
            });

            dialog.show();

            // Smooth slide-up entrance animation matching YouTube's bottom sheets
            sheet.setAlpha(0.96f);
            sheet.post(() -> {
                float startY = Math.max(sheet.getHeight(), dp(activity, 220));
                sheet.setTranslationY(startY);
                sheet.animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setDuration(200L)
                        .setInterpolator(new DecelerateInterpolator(2.0f))
                        .start();
            });

            return dialog;
        } catch (RuntimeException e) {
            Logger.printException(() -> "Failed showing Unified Menus bottom sheet", e);
            return null;
        }
    }

    private static View createDivider(Context ctx, int color) {
        FrameLayout wrapper = new FrameLayout(ctx);
        wrapper.setPadding(0, dp(ctx, 6), 0, dp(ctx, 6));
        View line = new View(ctx);
        line.setBackgroundColor(color);
        wrapper.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, dp(ctx, 1))
        ));
        return wrapper;
    }

    private static View createMenuRow(
            Context ctx,
            MenuEntry entry,
            Palette palette,
            Dialog dialog,
            EntryClickListener listener
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 50));
        row.setPadding(dp(ctx, 18), dp(ctx, 11), dp(ctx, 18), dp(ctx, 11));
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        if (entry.isEnabled) {
            row.setClickable(true);
            row.setFocusable(true);
            row.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(palette.ripple),
                    null,
                    new ColorDrawable(Color.WHITE)
            ));
        } else {
            row.setClickable(false);
            row.setFocusable(false);
            row.setAlpha(0.42f);
        }

        // Left 24dp icon
        ImageView iconView = new ImageView(ctx);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (entry.iconBitmap != null && !entry.iconBitmap.isRecycled()) {
            iconView.setImageDrawable(new BitmapDrawable(ctx.getResources(), entry.iconBitmap));
        } else {
            iconView.setImageDrawable(new FallbackIconDrawable(
                    entry.normalizedKey,
                    palette.textPrimary,
                    ctx.getResources().getDisplayMetrics().density
            ));
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24));
        iconLp.rightMargin = dp(ctx, 20);
        row.addView(iconView, iconLp);

        // Primary title
        TextView titleView = new TextView(ctx);
        titleView.setText(entry.title);
        titleView.setTextColor(palette.textPrimary);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleView.setTypeface(Typeface.DEFAULT);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        );
        titleLp.rightMargin = dp(ctx, 12);
        row.addView(titleView, titleLp);

        // Right-side accessory: Switch OR (Value text + Chevron)
        if (entry.isSwitch) {
            YouTubeToggleSwitch toggle = new YouTubeToggleSwitch(ctx, palette);
            toggle.setCheckedImmediate(entry.isChecked);
            toggle.setEnabled(entry.isEnabled);
            LinearLayout.LayoutParams switchLp = new LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 26));
            row.addView(toggle, switchLp);

            if (entry.isEnabled) {
                row.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    entry.isChecked = !entry.isChecked;
                    toggle.setCheckedAnimated(entry.isChecked);
                    listener.onEntryClicked(entry, dialog);
                });
            }
        } else {
            if (!entry.valueText.isEmpty()) {
                TextView valueView = new TextView(ctx);
                valueView.setText(entry.valueText);
                valueView.setTextColor(palette.textSecondary);
                valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                valueView.setSingleLine(true);
                valueView.setEllipsize(TextUtils.TruncateAt.END);
                valueView.setMaxWidth(dp(ctx, 130));
                LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                if (entry.hasChevron) {
                    valLp.rightMargin = dp(ctx, 4);
                }
                row.addView(valueView, valLp);
            }

            if (entry.hasChevron) {
                ImageView chevronView = new ImageView(ctx);
                chevronView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                chevronView.setImageDrawable(new ChevronDrawable(
                        palette.textSecondary,
                        ctx.getResources().getDisplayMetrics().density
                ));
                row.addView(chevronView, new LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)));
            }

            if (entry.isEnabled) {
                row.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    listener.onEntryClicked(entry, dialog);
                });
            }
        }

        return row;
    }

    private static void attachDragToDismiss(View dragHandle, View sheet, Dialog dialog) {
        dragHandle.setOnTouchListener(new View.OnTouchListener() {
            private float downRawY = 0f;
            private float currentTranslation = 0f;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY = event.getRawY();
                        currentTranslation = 0f;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = Math.max(0f, event.getRawY() - downRawY);
                        currentTranslation = dy;
                        sheet.setTranslationY(dy);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        float threshold = Math.max(dp(v.getContext(), 72), sheet.getHeight() * 0.25f);
                        if (currentTranslation > threshold) {
                            sheet.animate()
                                    .translationY(Math.max(sheet.getHeight(), dp(v.getContext(), 240)))
                                    .setDuration(150L)
                                    .withEndAction(() -> {
                                        try {
                                            dialog.dismiss();
                                        } catch (RuntimeException ignored) {
                                        }
                                    })
                                    .start();
                        } else {
                            sheet.animate()
                                    .translationY(0f)
                                    .setDuration(140L)
                                    .setInterpolator(new DecelerateInterpolator())
                                    .start();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private static Drawable topRoundedBackground(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadii(new float[]{
                radiusPx, radiusPx,
                radiusPx, radiusPx,
                0f, 0f,
                0f, 0f
        });
        return d;
    }

    private static int dp(Context ctx, float dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }

    // -------------------------------------------------------------------------
    // Adaptive dark / light YouTube theme palette
    // -------------------------------------------------------------------------

    private static final class Palette {
        final int surface;
        final int textPrimary;
        final int textSecondary;
        final int divider;
        final int handle;
        final int ripple;
        final int switchTrackOn;
        final int switchThumbOn;
        final int switchTrackOff;
        final int switchThumbOff;

        private Palette(
                int surface,
                int textPrimary,
                int textSecondary,
                int divider,
                int handle,
                int ripple,
                int switchTrackOn,
                int switchThumbOn,
                int switchTrackOff,
                int switchThumbOff
        ) {
            this.surface = surface;
            this.textPrimary = textPrimary;
            this.textSecondary = textSecondary;
            this.divider = divider;
            this.handle = handle;
            this.ripple = ripple;
            this.switchTrackOn = switchTrackOn;
            this.switchThumbOn = switchThumbOn;
            this.switchTrackOff = switchTrackOff;
            this.switchThumbOff = switchThumbOff;
        }

        static Palette of(Context ctx) {
            boolean dark = isDarkTheme(ctx);
            if (dark) {
                return new Palette(
                        0xFF0F0F0F, // YouTube dark bottom sheet surface
                        0xFFF1F1F1, // Primary white text
                        0xFFAAAAAA, // Secondary value & chevron
                        0xFF282828, // Subtle 1dp divider
                        0xFF555555, // Top pill drag handle
                        0x26FFFFFF, // White ripple
                        0xFFF1F1F1, // Switch ON track (matches YouTube screenshot)
                        0xFF1F1F1F, // Switch ON thumb
                        0xFF606060, // Switch OFF track
                        0xFF282828  // Switch OFF thumb
                );
            }
            return new Palette(
                    0xFFFFFFFF,
                    0xFF0F0F0F,
                    0xFF606060,
                    0xFFE5E5E5,
                    0xFFCCCCCC,
                    0x1A000000,
                    0xFF0F0F0F,
                    0xFFFFFFFF,
                    0xFFCCCCCC,
                    0xFFFFFFFF
            );
        }

        private static boolean isDarkTheme(Context ctx) {
            try {
                int bg = ThemeUtils.getAppBackgroundColor();
                double lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0;
                return lum < 0.5;
            } catch (RuntimeException ignored) {
                int nightMode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                return nightMode == Configuration.UI_MODE_NIGHT_YES;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Native-matching YouTube pill toggle switch (matches Screenshot 2)
    // -------------------------------------------------------------------------

    private static final class YouTubeToggleSwitch extends View {
        private final Palette palette;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private float progress = 0f; // 0 = OFF, 1 = ON
        @Nullable
        private ValueAnimator animator;

        YouTubeToggleSwitch(Context context, Palette palette) {
            super(context);
            this.palette = palette;
            trackPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setStyle(Paint.Style.FILL);
        }

        void setCheckedImmediate(boolean checked) {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
            progress = checked ? 1f : 0f;
            invalidate();
        }

        void setCheckedAnimated(boolean checked) {
            if (animator != null) {
                animator.cancel();
            }
            float target = checked ? 1f : 0f;
            animator = ValueAnimator.ofFloat(progress, target);
            animator.setDuration(160L);
            animator.setInterpolator(new DecelerateInterpolator());
            animator.addUpdateListener(a -> {
                progress = (float) a.getAnimatedValue();
                invalidate();
            });
            animator.start();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float r = h * 0.5f;
            trackRect.set(0f, 0f, w, h);
            trackPaint.setColor(blendColor(palette.switchTrackOff, palette.switchTrackOn, progress));
            canvas.drawRoundRect(trackRect, r, r, trackPaint);

            float inset = h * 0.13f;
            float thumbRadius = (h - inset * 2f) * 0.5f;
            float minCx = inset + thumbRadius;
            float maxCx = w - inset - thumbRadius;
            float cx = minCx + (maxCx - minCx) * progress;
            float cy = h * 0.5f;

            thumbPaint.setColor(blendColor(palette.switchThumbOff, palette.switchThumbOn, progress));
            canvas.drawCircle(cx, cy, thumbRadius, thumbPaint);
        }

        private static int blendColor(int from, int to, float ratio) {
            float inv = 1f - ratio;
            int a = Math.round(Color.alpha(from) * inv + Color.alpha(to) * ratio);
            int r = Math.round(Color.red(from) * inv + Color.red(to) * ratio);
            int g = Math.round(Color.green(from) * inv + Color.green(to) * ratio);
            int b = Math.round(Color.blue(from) * inv + Color.blue(to) * ratio);
            return Color.argb(a, r, g, b);
        }
    }

    // -------------------------------------------------------------------------
    // Crisp vector right chevron (>)
    // -------------------------------------------------------------------------

    private static final class ChevronDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int intrinsicPx;

        ChevronDrawable(int color, float density) {
            this.intrinsicPx = Math.round(18f * density);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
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
            if (b.isEmpty()) return;
            float s = Math.min(b.width(), b.height());
            float ox = b.left + (b.width() - s) * 0.5f;
            float oy = b.top + (b.height() - s) * 0.5f;
            paint.setStrokeWidth(s * 0.105f);
            path.reset();
            path.moveTo(ox + s * 0.36f, oy + s * 0.22f);
            path.lineTo(ox + s * 0.66f, oy + s * 0.50f);
            path.lineTo(ox + s * 0.36f, oy + s * 0.78f);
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
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // -------------------------------------------------------------------------
    // Clean programmatic YouTube-style 24dp outline vector fallback icons
    // -------------------------------------------------------------------------

    private static final class FallbackIconDrawable extends Drawable {
        private final String key;
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private final int intrinsicPx;

        FallbackIconDrawable(String normalizedKey, int color, float density) {
            this.key = normalizedKey != null ? normalizedKey.toLowerCase(Locale.ROOT) : "";
            this.intrinsicPx = Math.round(24f * density);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setColor(color);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);

            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(color);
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
            if (b.isEmpty()) return;
            float size = Math.min(b.width(), b.height());
            float sc = size / 24f;
            float ox = b.left + (b.width() - size) * 0.5f;
            float oy = b.top + (b.height() - size) * 0.5f;
            strokePaint.setStrokeWidth(1.75f * sc);

            if (key.contains("save") || key.contains("bookmark") || key.contains("playlist")) {
                drawBookmark(canvas, ox, oy, sc);
            } else if (key.contains("report") || key.contains("flag")) {
                drawFlag(canvas, ox, oy, sc);
            } else if (key.contains("queue")) {
                drawQueue(canvas, ox, oy, sc);
            } else if (key.contains("effect") || key.contains("sparkle") || key.contains("ask")) {
                drawSparkle(canvas, ox, oy, sc);
            } else if (key.contains("quality")) {
                drawSliders(canvas, ox, oy, sc);
            } else if (key.contains("speed") || key.contains("playback")) {
                drawSpeed(canvas, ox, oy, sc);
            } else if (key.contains("caption") || key.contains("subtitle")) {
                drawCaptions(canvas, ox, oy, sc);
            } else if (key.contains("lock")) {
                drawLock(canvas, ox, oy, sc);
            } else if (key.contains("on-the-go") || key.contains("headphone") || key.contains("audio")) {
                drawHeadphones(canvas, ox, oy, sc);
            } else if (key.contains("loop") || key.contains("repeat")) {
                drawLoop(canvas, ox, oy, sc);
            } else if (key.contains("ambient") || key.contains("cinematic")) {
                drawAmbient(canvas, ox, oy, sc);
            } else if (key.contains("volume") || key.contains("stable") || key.contains("voice")) {
                drawSoundwave(canvas, ox, oy, sc);
            } else if (key.contains("sleep") || key.contains("timer")) {
                drawSleepMoon(canvas, ox, oy, sc);
            } else if (key.contains("download")) {
                drawDownload(canvas, ox, oy, sc);
            } else if (key.contains("help") || key.contains("feedback") || key.contains("info")) {
                drawHelp(canvas, ox, oy, sc);
            } else {
                drawGenericSettings(canvas, ox, oy, sc);
            }
        }

        private void drawBookmark(Canvas c, float ox, float oy, float s) {
            path.reset();
            path.moveTo(ox + 6.5f * s, oy + 4f * s);
            path.lineTo(ox + 17.5f * s, oy + 4f * s);
            path.lineTo(ox + 17.5f * s, oy + 20f * s);
            path.lineTo(ox + 12f * s, oy + 16.2f * s);
            path.lineTo(ox + 6.5f * s, oy + 20f * s);
            path.close();
            c.drawPath(path, strokePaint);
        }

        private void drawFlag(Canvas c, float ox, float oy, float s) {
            path.reset();
            path.moveTo(ox + 6.5f * s, oy + 20.5f * s);
            path.lineTo(ox + 6.5f * s, oy + 4.5f * s);
            path.lineTo(ox + 14.5f * s, oy + 4.5f * s);
            path.lineTo(ox + 15.3f * s, oy + 6.5f * s);
            path.lineTo(ox + 18.5f * s, oy + 6.5f * s);
            path.lineTo(ox + 18.5f * s, oy + 14.2f * s);
            path.lineTo(ox + 13.5f * s, oy + 14.2f * s);
            path.lineTo(ox + 12.7f * s, oy + 12.2f * s);
            path.lineTo(ox + 6.5f * s, oy + 12.2f * s);
            c.drawPath(path, strokePaint);
        }

        private void drawQueue(Canvas c, float ox, float oy, float s) {
            path.reset();
            path.moveTo(ox + 4.5f * s, oy + 5.5f * s);
            path.lineTo(ox + 9.2f * s, oy + 8.3f * s);
            path.lineTo(ox + 4.5f * s, oy + 11.1f * s);
            path.close();
            c.drawPath(path, fillPaint);
            c.drawLine(ox + 11.5f * s, oy + 8.3f * s, ox + 19.5f * s, oy + 8.3f * s, strokePaint);
            c.drawLine(ox + 5.5f * s, oy + 13.3f * s, ox + 19.5f * s, oy + 13.3f * s, strokePaint);
            c.drawLine(ox + 5.5f * s, oy + 17.8f * s, ox + 15.5f * s, oy + 17.8f * s, strokePaint);
        }

        private void drawSparkle(Canvas c, float ox, float oy, float s) {
            path.reset();
            path.moveTo(ox + 11f * s, oy + 4.5f * s);
            path.quadTo(ox + 11.5f * s, oy + 11.5f * s, ox + 18.5f * s, oy + 12f * s);
            path.quadTo(ox + 11.5f * s, oy + 12.5f * s, ox + 11f * s, oy + 19.5f * s);
            path.quadTo(ox + 10.5f * s, oy + 12.5f * s, ox + 3.5f * s, oy + 12f * s);
            path.quadTo(ox + 10.5f * s, oy + 11.5f * s, ox + 11f * s, oy + 4.5f * s);
            path.close();
            c.drawPath(path, fillPaint);
            c.drawCircle(ox + 18.2f * s, oy + 6.4f * s, 1.3f * s, fillPaint);
        }

        private void drawSliders(Canvas c, float ox, float oy, float s) {
            c.drawLine(ox + 4f * s, oy + 8.5f * s, ox + 8f * s, oy + 8.5f * s, strokePaint);
            c.drawCircle(ox + 10.2f * s, oy + 8.5f * s, 2.2f * s, strokePaint);
            c.drawLine(ox + 12.4f * s, oy + 8.5f * s, ox + 20f * s, oy + 8.5f * s, strokePaint);

            c.drawLine(ox + 4f * s, oy + 15.5f * s, ox + 12.2f * s, oy + 15.5f * s, strokePaint);
            c.drawCircle(ox + 14.4f * s, oy + 15.5f * s, 2.2f * s, strokePaint);
            c.drawLine(ox + 16.6f * s, oy + 15.5f * s, ox + 20f * s, oy + 15.5f * s, strokePaint);
        }

        private void drawSpeed(Canvas c, float ox, float oy, float s) {
            c.drawCircle(ox + 12f * s, oy + 12f * s, 8.2f * s, strokePaint);
            path.reset();
            path.moveTo(ox + 10.2f * s, oy + 8.8f * s);
            path.lineTo(ox + 15.6f * s, oy + 12f * s);
            path.lineTo(ox + 10.2f * s, oy + 15.2f * s);
            path.close();
            c.drawPath(path, fillPaint);
        }

        private void drawCaptions(Canvas c, float ox, float oy, float s) {
            rect.set(ox + 4f * s, oy + 6.2f * s, ox + 20f * s, oy + 17.8f * s);
            c.drawRoundRect(rect, 2f * s, 2f * s, strokePaint);
            // Tiny CC arcs
            rect.set(ox + 7.2f * s, oy + 9.6f * s, ox + 11.2f * s, oy + 14.4f * s);
            c.drawArc(rect, 45f, 270f, false, strokePaint);
            rect.set(ox + 12.8f * s, oy + 9.6f * s, ox + 16.8f * s, oy + 14.4f * s);
            c.drawArc(rect, 45f, 270f, false, strokePaint);
        }

        private void drawLock(Canvas c, float ox, float oy, float s) {
            rect.set(ox + 5.5f * s, oy + 10.5f * s, ox + 18.5f * s, oy + 19.8f * s);
            c.drawRoundRect(rect, 2f * s, 2f * s, strokePaint);
            rect.set(ox + 8.3f * s, oy + 4.5f * s, ox + 15.7f * s, oy + 11.8f * s);
            c.drawArc(rect, 180f, 180f, false, strokePaint);
            c.drawCircle(ox + 12f * s, oy + 15f * s, 1.3f * s, fillPaint);
        }

        private void drawHeadphones(Canvas c, float ox, float oy, float s) {
            rect.set(ox + 5f * s, oy + 5f * s, ox + 19f * s, oy + 19f * s);
            c.drawArc(rect, 180f, 180f, false, strokePaint);
            rect.set(ox + 4.8f * s, oy + 12.5f * s, ox + 8.2f * s, oy + 18.8f * s);
            c.drawRoundRect(rect, 1.4f * s, 1.4f * s, strokePaint);
            rect.set(ox + 15.8f * s, oy + 12.5f * s, ox + 19.2f * s, oy + 18.8f * s);
            c.drawRoundRect(rect, 1.4f * s, 1.4f * s, strokePaint);
        }

        private void drawLoop(Canvas c, float ox, float oy, float s) {
            path.reset();
            path.moveTo(ox + 5.5f * s, oy + 11.2f * s);
            path.lineTo(ox + 5.5f * s, oy + 8.2f * s);
            path.lineTo(ox + 18.2f * s, oy + 8.2f * s);
            c.drawPath(path, strokePaint);
            // Top right arrow
            path.reset();
            path.moveTo(ox + 15.8f * s, oy + 5.8f * s);
            path.lineTo(ox + 18.5f * s, oy + 8.2f * s);
            path.lineTo(ox + 15.8f * s, oy + 10.6f * s);
            c.drawPath(path, strokePaint);

            path.reset();
            path.moveTo(ox + 18.5f * s, oy + 12.8f * s);
            path.lineTo(ox + 18.5f * s, oy + 15.8f * s);
            path.lineTo(ox + 5.8f * s, oy + 15.8f * s);
            c.drawPath(path, strokePaint);
            // Bottom left arrow
            path.reset();
            path.moveTo(ox + 8.2f * s, oy + 13.4f * s);
            path.lineTo(ox + 5.5f * s, oy + 15.8f * s);
            path.lineTo(ox + 8.2f * s, oy + 18.2f * s);
            c.drawPath(path, strokePaint);
        }

        private void drawAmbient(Canvas c, float ox, float oy, float s) {
            rect.set(ox + 5.5f * s, oy + 7.5f * s, ox + 18.5f * s, oy + 16.5f * s);
            c.drawRoundRect(rect, 1.6f * s, 1.6f * s, strokePaint);
            c.drawLine(ox + 12f * s, oy + 3.5f * s, ox + 12f * s, oy + 5.2f * s, strokePaint);
            c.drawLine(ox + 12f * s, oy + 18.8f * s, ox + 12f * s, oy + 20.5f * s, strokePaint);
            c.drawLine(ox + 7.2f * s, oy + 4.4f * s, ox + 8.2f * s, oy + 5.6f * s, strokePaint);
            c.drawLine(ox + 16.8f * s, oy + 4.4f * s, ox + 15.8f * s, oy + 5.6f * s, strokePaint);
            c.drawLine(ox + 7.2f * s, oy + 19.6f * s, ox + 8.2f * s, oy + 18.4f * s, strokePaint);
            c.drawLine(ox + 16.8f * s, oy + 19.6f * s, ox + 15.8f * s, oy + 18.4f * s, strokePaint);
        }

        private void drawSoundwave(Canvas c, float ox, float oy, float s) {
            c.drawCircle(ox + 12f * s, oy + 12f * s, 8.2f * s, strokePaint);
            c.drawLine(ox + 8.2f * s, oy + 10.5f * s, ox + 8.2f * s, oy + 13.5f * s, strokePaint);
            c.drawLine(ox + 10.7f * s, oy + 8.2f * s, ox + 10.7f * s, oy + 15.8f * s, strokePaint);
            c.drawLine(ox + 13.3f * s, oy + 9.2f * s, ox + 13.3f * s, oy + 14.8f * s, strokePaint);
            c.drawLine(ox + 15.8f * s, oy + 10.5f * s, ox + 15.8f * s, oy + 13.5f * s, strokePaint);
        }

        private void drawSleepMoon(Canvas c, float ox, float oy, float s) {
            path.reset();
            RectF outer = new RectF(ox + 4.2f * s, oy + 4.8f * s, ox + 19.2f * s, oy + 19.8f * s);
            RectF inner = new RectF(ox + 11.4f * s, oy + 2.6f * s, ox + 23.6f * s, oy + 14.8f * s);
            path.arcTo(outer, 18f, 260f, true);
            path.arcTo(inner, -144f, -136f, false);
            path.close();
            c.drawPath(path, strokePaint);
        }

        private void drawDownload(Canvas c, float ox, float oy, float s) {
            c.drawLine(ox + 12f * s, oy + 4.5f * s, ox + 12f * s, oy + 15.5f * s, strokePaint);
            path.reset();
            path.moveTo(ox + 8f * s, oy + 11.8f * s);
            path.lineTo(ox + 12f * s, oy + 15.8f * s);
            path.lineTo(ox + 16f * s, oy + 11.8f * s);
            c.drawPath(path, strokePaint);
            c.drawLine(ox + 5.5f * s, oy + 19.2f * s, ox + 18.5f * s, oy + 19.2f * s, strokePaint);
        }

        private void drawHelp(Canvas c, float ox, float oy, float s) {
            c.drawCircle(ox + 12f * s, oy + 12f * s, 8.2f * s, strokePaint);
            c.drawCircle(ox + 12f * s, oy + 15.8f * s, 1.0f * s, fillPaint);
            rect.set(ox + 9.8f * s, oy + 7.8f * s, ox + 14.2f * s, oy + 11.8f * s);
            c.drawArc(rect, 190f, 230f, false, strokePaint);
            c.drawLine(ox + 12f * s, oy + 11.8f * s, ox + 12f * s, oy + 13.4f * s, strokePaint);
        }

        private void drawGenericSettings(Canvas c, float ox, float oy, float s) {
            c.drawCircle(ox + 12f * s, oy + 12f * s, 7.6f * s, strokePaint);
            c.drawCircle(ox + 12f * s, oy + 12f * s, 2.5f * s, strokePaint);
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
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
