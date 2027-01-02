package app.morphe.extension.maglev.patches.m3nav;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;
import android.view.ViewGroup;

import app.southstar21.extension.shared.bar.BarIcon;

/**
 * Crisp Material Symbols Rounded / Material 3 Expressive dual-state vector icons for every
 * Maglev tab (outlined when unselected, filled/bold when selected), drawn on a 24x24 grid so
 * they stay razor-sharp at every display density with zero bundled drawable resources.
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

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        fill.setStyle(Paint.Style.FILL);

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
            float baseW = boldStyle ? (selected ? 2.65f : 2.15f) : (selected ? 2.35f : 1.75f);
            stroke.setColor(ink);
            stroke.setStrokeWidth(baseW);
            fill.setColor(ink);

            canvas.save();
            canvas.scale(scale, scale);

            switch (id) {
                case "index":
                case "transfers":
                    drawTransfers(canvas, selected);
                    break;
                case "search":
                    drawSearch(canvas, selected);
                    break;
                case "browse":
                case "browser":
                    drawBrowser(canvas, selected);
                    break;
                case "settings":
                    drawSettings(canvas, selected);
                    break;
                case "assistant":
                    drawAssistant(canvas, selected);
                    break;
                case "feeds":
                    drawFeeds(canvas, selected);
                    break;
                default:
                    drawFallbackDot(canvas, selected);
                    break;
            }

            canvas.restore();
        }

        /** Rounded Material 3 swap-vert arrows (Transfers). */
        private void drawTransfers(Canvas canvas, boolean selected) {
            if (selected) {
                // Expressive rounded filled arrow pills
                path.rewind();
                // Up arrow on left
                path.moveTo(8.2f, 3.6f);
                path.lineTo(12.2f, 8.0f);
                path.lineTo(9.8f, 8.0f);
                path.lineTo(9.8f, 15.2f);
                path.quadTo(9.8f, 16.5f, 8.2f, 16.5f);
                path.quadTo(6.6f, 16.5f, 6.6f, 15.2f);
                path.lineTo(6.6f, 8.0f);
                path.lineTo(4.2f, 8.0f);
                path.close();
                canvas.drawPath(path, fill);

                // Down arrow on right
                path.rewind();
                path.moveTo(15.8f, 20.4f);
                path.lineTo(11.8f, 16.0f);
                path.lineTo(14.2f, 16.0f);
                path.lineTo(14.2f, 8.8f);
                path.quadTo(14.2f, 7.5f, 15.8f, 7.5f);
                path.quadTo(17.4f, 7.5f, 17.4f, 8.8f);
                path.lineTo(17.4f, 16.0f);
                path.lineTo(19.8f, 16.0f);
                path.close();
                canvas.drawPath(path, fill);
                return;
            }

            // Outlined rounded arrows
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
        private void drawSearch(Canvas canvas, boolean selected) {
            if (selected) {
                Paint thick = new Paint(stroke);
                thick.setStrokeWidth(boldStyle ? 3.2f : 2.85f);
                canvas.drawCircle(10.6f, 10.6f, 6.2f, thick);
                // Soft inner lens wash
                Paint tint = new Paint(fill);
                tint.setAlpha(46);
                canvas.drawCircle(10.6f, 10.6f, 5.0f, tint);
                // Bold rounded handle
                thick.setStrokeWidth(boldStyle ? 3.4f : 3.0f);
                canvas.drawLine(15.4f, 15.4f, 19.8f, 19.8f, thick);
                return;
            }
            canvas.drawCircle(10.6f, 10.6f, 6.3f, stroke);
            canvas.drawLine(15.2f, 15.2f, 19.8f, 19.8f, stroke);
        }

        /** Rounded Material 3 globe / language icon (Browser). */
        private void drawBrowser(Canvas canvas, boolean selected) {
            float cx = 12f, cy = 12f, r = 8.8f;
            if (selected) {
                canvas.drawCircle(cx, cy, r, fill);
                // Punch translucent/clear latitude & longitude curves using stroke tint difference via even-odd paths
                Paint cut = new Paint(stroke);
                cut.setColor(0x00000000);
                cut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
                cut.setStrokeWidth(1.55f);
                int layer = canvas.saveLayer(0f, 0f, GRID, GRID, null);
                canvas.drawCircle(cx, cy, r, fill);
                canvas.drawLine(cx - r, cy, cx + r, cy, cut);
                rect.set(cx - 3.9f, cy - r, cx + 3.9f, cy + r);
                canvas.drawOval(rect, cut);
                canvas.drawArc(cx - r * 1.15f, cy - 11.4f, cx + r * 1.15f, cy - 3.3f, 20f, 140f, false, cut);
                canvas.drawArc(cx - r * 1.15f, cy + 3.3f, cx + r * 1.15f, cy + 11.4f, 200f, 140f, false, cut);
                canvas.restoreToCount(layer);
                return;
            }
            canvas.drawCircle(cx, cy, r, stroke);
            canvas.drawLine(cx - r + 0.3f, cy, cx + r - 0.3f, cy, stroke);
            rect.set(cx - 3.8f, cy - r + 0.3f, cx + 3.8f, cy + r - 0.3f);
            canvas.drawOval(rect, stroke);
        }

        /** Rounded Material 3 8-lobed gear/cog (Settings). */
        private void drawSettings(Canvas canvas, boolean selected) {
            float cx = 12f, cy = 12f;
            buildGearPath(cx, cy, 8.9f, 6.95f, 8);
            if (selected) {
                int layer = canvas.saveLayer(0f, 0f, GRID, GRID, null);
                canvas.drawPath(path, fill);
                Paint punch = new Paint(fill);
                punch.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
                canvas.drawCircle(cx, cy, 3.3f, punch);
                canvas.restoreToCount(layer);
                return;
            }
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
        private void drawAssistant(Canvas canvas, boolean selected) {
            // Main star
            buildSparklePath(10.8f, 12.6f, 7.6f, 2.05f);
            if (selected) {
                canvas.drawPath(path, fill);
                // Accent micro sparkle top-right
                buildSparklePath(18.6f, 6.2f, 3.1f, 0.9f);
                canvas.drawPath(path, fill);
            } else {
                canvas.drawPath(path, stroke);
                buildSparklePath(18.6f, 6.2f, 2.7f, 0.78f);
                canvas.drawPath(path, stroke);
            }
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
        private void drawFeeds(Canvas canvas, boolean selected) {
            float ox = 5.6f, oy = 18.4f;
            if (selected) {
                Paint wave = new Paint(stroke);
                wave.setStrokeWidth(boldStyle ? 3.1f : 2.7f);
                canvas.drawCircle(ox + 0.4f, oy - 0.4f, 2.3f, fill);
                rect.set(ox - 6.8f, oy - 6.8f, ox + 6.8f, oy + 6.8f);
                canvas.drawArc(rect, -90f, 90f, false, wave);
                rect.set(ox - 12.6f, oy - 12.6f, ox + 12.6f, oy + 12.6f);
                canvas.drawArc(rect, -90f, 90f, false, wave);
                return;
            }
            canvas.drawCircle(ox + 0.4f, oy - 0.4f, 1.9f, fill);
            rect.set(ox - 6.8f, oy - 6.8f, ox + 6.8f, oy + 6.8f);
            canvas.drawArc(rect, -90f, 90f, false, stroke);
            rect.set(ox - 12.6f, oy - 12.6f, ox + 12.6f, oy + 12.6f);
            canvas.drawArc(rect, -90f, 90f, false, stroke);
        }

        private void drawFallbackDot(Canvas canvas, boolean selected) {
            if (selected) canvas.drawCircle(12f, 12f, 6.2f, fill);
            else canvas.drawCircle(12f, 12f, 6.2f, stroke);
        }
    }
}
