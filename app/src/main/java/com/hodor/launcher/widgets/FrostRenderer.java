package com.hodor.launcher.widgets;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;

/** Worker-only rendering state for one card. The source frame is shared. */
final class FrostRenderer {
    private final int radius;
    private Bitmap frostMask;
    private int frostMaskW, frostMaskH;

    FrostRenderer(int radius) {
        this.radius = radius;
    }

    Bitmap render(Bitmap frame, Rect area, int w, int h) {
        int x = area.left, y = area.top, cw = area.width(), ch = area.height();
        if (isDark(frame, x, y, cw, ch)) return null;
        return makeFrost(frame, x, y, cw, ch, w, h);
    }

    private Bitmap makeFrost(Bitmap frame, int cx, int cy, int cw, int ch,
                             int w, int h) {
        Bitmap small = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
        Canvas smallCanvas = new Canvas(small);
        Paint satPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        ColorMatrix cm = new ColorMatrix();
        cm.setSaturation(1.25f);
        satPaint.setColorFilter(new ColorMatrixColorFilter(cm));
        smallCanvas.drawBitmap(frame, new Rect(cx, cy, cx + cw, cy + ch),
            new Rect(0, 0, cw, ch), satPaint);
        boxBlur(small, 5);
        Bitmap big = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(big);
        canvas.drawBitmap(small, null, new Rect(0, 0, w, h),
            new Paint(Paint.FILTER_BITMAP_FLAG));
        small.recycle();
        canvas.drawColor(Color.argb(26, 15, 21, 38));
        Paint maskPaint = new Paint();
        maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        canvas.drawBitmap(frostMask(w, h), 0, 0, maskPaint);
        return big;
    }

    private Bitmap frostMask(int w, int h) {
        if (frostMask != null && frostMaskW == w && frostMaskH == h) {
            return frostMask;
        }
        if (frostMask != null) frostMask.recycle();
        Bitmap mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas maskCanvas = new Canvas(mask);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        float r = radius;
        maskCanvas.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
        boxBlur(mask, 4);
        frostMask = mask;
        frostMaskW = w;
        frostMaskH = h;
        return mask;
    }

    private static boolean isDark(Bitmap bmp, int x, int y, int w, int h) {
        int[][] pts = {
            {x + w / 2, y + h / 2},
            {x + w / 4, y + h / 2},
            {x + 3 * w / 4, y + h / 2},
            {x + w / 2, y + h / 4},
            {x + w / 2, y + 3 * h / 4},
        };
        for (int[] pt : pts) {
            int px = bmp.getPixel(pt[0], pt[1]);
            if (Color.red(px) > 12 || Color.green(px) > 12 || Color.blue(px) > 12) {
                return false;
            }
        }
        return true;
    }

    private static void boxBlur(Bitmap bmp, int radius) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (radius <= 0 || w < 2 || h < 2) return;
        int[] src = new int[w * h];
        int[] dst = new int[w * h];
        bmp.getPixels(src, 0, w, 0, 0, w, h);
        blurPass(src, dst, w, h, radius, true);
        blurPass(dst, src, w, h, radius, false);
        bmp.setPixels(src, 0, w, 0, 0, w, h);
    }

    private static void blurPass(int[] src, int[] dst, int w, int h,
                                 int radius, boolean horizontal) {
        int n = 2 * radius + 1;
        int outer = horizontal ? h : w;
        int inner = horizontal ? w : h;
        for (int o = 0; o < outer; o++) {
            long a = 0, r = 0, g = 0, b = 0;
            for (int i = -radius; i <= radius; i++) {
                int p = src[pixIdx(o, clamp(i, inner), w, horizontal)];
                a += p >>> 24;
                r += (p >> 16) & 0xFF;
                g += (p >> 8) & 0xFF;
                b += p & 0xFF;
            }
            for (int i = 0; i < inner; i++) {
                dst[pixIdx(o, i, w, horizontal)] = ((int) (a / n) << 24)
                    | ((int) (r / n) << 16) | ((int) (g / n) << 8) | (int) (b / n);
                int outP = src[pixIdx(o, clamp(i - radius, inner), w, horizontal)];
                int inP = src[pixIdx(o, clamp(i + radius + 1, inner), w, horizontal)];
                a += (inP >>> 24) - (outP >>> 24);
                r += ((inP >> 16) & 0xFF) - ((outP >> 16) & 0xFF);
                g += ((inP >> 8) & 0xFF) - ((outP >> 8) & 0xFF);
                b += (inP & 0xFF) - (outP & 0xFF);
            }
        }
    }

    private static int pixIdx(int outer, int inner, int w, boolean horizontal) {
        return horizontal ? outer * w + inner : inner * w + outer;
    }

    private static int clamp(int v, int size) {
        return v < 0 ? 0 : (v >= size ? size - 1 : v);
    }
}
