package app.morphe.extension.maglev.patches.m3nav;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;
import android.view.ViewGroup;

import app.southstar21.extension.shared.bar.BarIcon;

/**
 * Crisp Material Symbols Rounded / Material 3 Expressive vector icons for every Maglev tab
 * and the detached Add button, drawn on a 24x24 grid so they stay razor-sharp at every
 * display density with zero bundled drawable resources. Icons remain consistent across tab switches.
 */
final class MaglevIcons {
    static final int STYLE_M3E = 0;
    static final int STYLE_M3E_BOLD = 1;
    static final int STYLE_ORIGINAL = 2;

    private static final float GRID = 24f;

    private MaglevIcons() {
    }

    static BarIcon forTab(String id, int iconStyle, View sourceFallback) {
        if (iconStyle == STYLE_ORIGINAL && sourceFallback != null) {
            View glyph = findBestIconView(sourceFallback);
            if (glyph != null) return BarIcon.view(glyph);
        }
        boolean bold = iconStyle == STYLE_M3E_BOLD;
        return new M3EIcon(id, bold);
    }

    /** Crisp rounded Material 3 "+" icon for the integrated detached Add button beside the bar. */
    static BarIcon addIcon() {
        return new M3EIcon("add", true);
    }

    /** Header button icon: Material Symbols Rounded "tune" sliders glyph. */
    static void drawTuneIcon(Canvas canvas, float size, int color) {
        float scale = size / GRID;
        canvas.save();
        canvas.scale(scale, scale);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2.0f);
        stroke.setStrokeCap(Paint.Cap.ROUND);

        // Top rail + knob on right
        canvas.drawLine(4f, 7f, 13f, 7f, stroke);
        canvas.drawLine(17f, 7f, 20f, 7f, stroke);
        canvas.drawCircle(15f, 7f, 2.2f, stroke);

        // Middle rail + knob on left
        canvas.drawLine(4f, 12f, 7f, 12f, stroke);
        canvas.drawLine(11f, 12f, 20f, 12f, stroke);
        canvas.drawCircle(9f, 12f, 2.2f, stroke);

        // Bottom rail + knob near right
        canvas.drawLine(4f, 17f, 12.5f, 17f, stroke);
        canvas.drawLine(16.5f, 17f, 20f, 17f, stroke);
        canvas.drawCircle(14.5f, 17f, 2.2f, stroke);

        canvas.restore();
    }

    private static View findBestIconView(View root) {
        if (!(root instanceof ViewGroup)) return root;
        ViewGroup vg = (ViewGroup) root;
        View best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            int w = c.getWidth(), h = c.getHeight();
            if (w > 0 && h > 0 && Math.abs(w - h) <= 8) {
                if (w < bestScore && w >= 24) {
                    bestScore = w;
                    best = c;
                }
            }
            if (c instanceof ViewGroup) {
                View inner = findBestIconView(c);
                if (inner != null && inner != c) {
                    int iw = inner.getWidth();
                    if (iw >= 24 && iw < bestScore) {
                        bestScore = iw;
                        best = inner;
                    }
                }
            }
        }
        return best != null ? best : root;
    }

    private static final class M3EIcon extends BarIcon {
        private final String id;
        private final boolean boldStyle;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        M3EIcon(String id, boolean boldStyle) {
            this.id = id;
            this.boldStyle = boldStyle;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            fill.setStyle(Paint.Style.FILL);
        }

        @Override
        public void draw(Canvas canvas, int size, int ink, boolean selected) {
            float scale = size / GRID;
            // Consistent stroke weight and shape regardless of tab selection state.
            float baseW = boldStyle ? 2.25f : 1.85f;
            stroke.setColor(ink);
            stroke.setStrokeWidth(baseW);
            fill.setColor(ink);

            canvas.save();
            canvas.scale(scale, scale);

            switch (id) {
                case "index":
                case "transfers":
                    drawTransfers(canvas);
                    break;
                case "search":
                    drawSearch(canvas);
                    break;
                case "browse":
                case "browser":
                    drawBrowser(canvas);
                    break;
                case "settings":
                    drawSettings(canvas);
                    break;
                case "assistant":
                    drawAssistant(canvas);
                    break;
                case "feeds":
                    drawFeeds(canvas);
                    break;
                case "add":
                    drawAdd(canvas);
                    break;
                default:
                    drawFallbackDot(canvas);
                    break;
            }

            canvas.restore();
        }

        /** Rounded Material 3 swap-vert arrows (Transfers). */
        private void drawTransfers(Canvas canvas) {
            canvas.drawLine(8.2f, 16.2f, 8.2f, 5.2f, stroke);
            path.rewind();
            path.moveTo(4.8f, 8.6f);
            path.lineTo(8.2f, 5.0f);
            path.lineTo(11.6f, 8.6f);
            canvas.drawPath(path, stroke);

            canvas.drawLine(15.8f, 7.8f, 15.8f, 18.8f, stroke);
            path.rewind();
            path.moveTo(12.4f, 15.4f);
            path.lineTo(15.8f, 19.0f);
            path.lineTo(19.2f, 15.4f);
            canvas.drawPath(path, stroke);
        }

        /** Rounded Material 3 magnifying glass (Search). */
        private void drawSearch(Canvas canvas) {
            canvas.drawCircle(10.6f, 10.6f, 6.3f, stroke);
            canvas.drawLine(15.2f, 15.2f, 19.8f, 19.8f, stroke);
        }

        /** Rounded Material 3 globe / language icon (Browser). */
        private void drawBrowser(Canvas canvas) {
            float cx = 12f, cy = 12f, r = 8.8f;
            canvas.drawCircle(cx, cy, r, stroke);
            canvas.drawLine(cx - r + 0.3f, cy, cx + r - 0.3f, cy, stroke);
            rect.set(cx - 3.8f, cy - r + 0.3f, cx + 3.8f, cy + r - 0.3f);
            canvas.drawOval(rect, stroke);
        }

        /** Rounded Material 3 8-lobed gear/cog (Settings). */
        private void drawSettings(Canvas canvas) {
            float cx = 12f, cy = 12f;
            buildGearPath(cx, cy, 8.9f, 6.95f, 8);
            canvas.drawPath(path, stroke);
            canvas.drawCircle(cx, cy, 3.0f, stroke);
        }

        private void buildGearPath(float cx, float cy, float outerR, float innerR, int teeth) {
            path.rewind();
            int steps = teeth * 4;
            for (int i = 0; i < steps; i++) {
                double a = (2.0 * Math.PI * i) / steps - Math.PI / 2.0;
                int mod = i % 4;
                float r = (mod == 0 || mod == 1) ? outerR : innerR;
                float x = cx + r * (float) Math.cos(a);
                float y = cy + r * (float) Math.sin(a);
                if (i == 0) {
                    path.moveTo(x, y);
                } else {
                    double prevA = (2.0 * Math.PI * (i - 0.5)) / steps - Math.PI / 2.0;
                    float midR = (mod == 1) ? outerR + 0.35f : (mod == 3) ? innerR - 0.15f : (outerR + innerR) * 0.5f;
                    float qx = cx + midR * (float) Math.cos(prevA);
                    float qy = cy + midR * (float) Math.sin(prevA);
                    path.quadTo(qx, qy, x, y);
                }
            }
            path.close();
        }

        /** Material 3 Expressive 4-point Gemini/AI sparkle (Assistant). */
        private void drawAssistant(Canvas canvas) {
            buildSparklePath(10.8f, 12.6f, 7.6f, 2.05f);
            canvas.drawPath(path, stroke);
            buildSparklePath(18.6f, 6.2f, 2.7f, 0.78f);
            canvas.drawPath(path, stroke);
        }

        private void buildSparklePath(float cx, float cy, float outer, float waist) {
            path.rewind();
            path.moveTo(cx, cy - outer);
            path.quadTo(cx + waist, cy - waist, cx + outer, cy);
            path.quadTo(cx + waist, cy + waist, cx, cy + outer);
            path.quadTo(cx - waist, cy + waist, cx - outer, cy);
            path.quadTo(cx - waist, cy - waist, cx, cy - outer);
            path.close();
        }

        /** Rounded Material 3 RSS/broadcast waves (Feeds). */
        private void drawFeeds(Canvas canvas) {
            float ox = 5.6f, oy = 18.4f;
            canvas.drawCircle(ox + 0.4f, oy - 0.4f, 1.9f, fill);
            rect.set(ox - 6.8f, oy - 6.8f, ox + 6.8f, oy + 6.8f);
            canvas.drawArc(rect, -90f, 90f, false, stroke);
            rect.set(ox - 12.6f, oy - 12.6f, ox + 12.6f, oy + 12.6f);
            canvas.drawArc(rect, -90f, 90f, false, stroke);
        }

        /** Rounded Material 3 plus icon (detached Add a link button). */
        private void drawAdd(Canvas canvas) {
            float prev = stroke.getStrokeWidth();
            stroke.setStrokeWidth(2.4f);
            canvas.drawLine(12f, 5.2f, 12f, 18.8f, stroke);
            canvas.drawLine(5.2f, 12f, 18.8f, 12f, stroke);
            stroke.setStrokeWidth(prev);
        }

        private void drawFallbackDot(Canvas canvas) {
            canvas.drawCircle(12f, 12f, 6.2f, stroke);
        }
    }
}
