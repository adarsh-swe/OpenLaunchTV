package com.hodor.launcher.widgets;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hodor.launcher.MediaListenerService;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Locale;

/**
 * Now Playing widget — a self-contained bundle in the frosted-glass
 * language of the other widgets. It reads the TV's media sessions
 * (Spotify, YouTube, anything that publishes one) through
 * MediaSessionManager, which Android only opens to apps holding an
 * enabled notification-listener component — see
 * MediaListenerService; access is granted over ADB, no login, no
 * account, no network feed of its own.
 *
 * Shows album art, title, artist and a live progress bar. The
 * glyph at the right mirrors the state (pause bars while playing,
 * a triangle while paused) — it is an indicator, not a button;
 * widgets here are display-only. When no app holds a session with
 * a track loaded, the card hides itself entirely.
 *
 * Layout (2x1 cells, 446x100dp): art left, title/artist/progress
 * stacked beside it, state glyph top-right.
 */
public class NowPlayingWidget extends Widget {

    private static final long TICK_MS = 500L;
    private static final long FROST_MS = 400L;

    private static final int TEXT = Color.rgb(255, 255, 255);
    private static final int TEXT_DIM = Color.rgb(205, 212, 226);
    private static final int TEXT_FAINT = Color.rgb(160, 170, 190);
    private static final int TINT = Color.argb(26, 15, 21, 38);

    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread frostThread;
    private Handler frostWorker;
    private boolean running;
    private volatile boolean frostBusy;

    private FrameLayout cardView;
    private ImageView artView;
    private TextView titleView, artistView, timeView;
    private BarView progressBar;
    private GlyphView glyphView;

    private MediaSessionManager sessions;
    private MediaController controller;
    private String artKey;      // track identity the current art belongs to
    private String artLoading;  // track identity an art fetch is running for

    public NowPlayingWidget(Context ctx) {
        super(ctx);
    }

    @Override public String id() { return "nowplaying"; }
    @Override public String displayName() { return "Now Playing"; }
    @Override public String description() { return "What's playing on the TV"; }
    @Override public int colSpan() { return 2; }
    @Override public int rowSpan() { return 1; }
    // Default home: B1+B2, the row under the clock/system/weather row.
    @Override public int defaultCol() { return 0; }
    @Override public int defaultRow() { return 1; }
    @Override public int placementVersion() { return 1; }

    // ---- view ------------------------------------------------------

    @Override
    protected View buildView() {
        FrameLayout card = new FrameLayout(ctx);
        cardView = card;

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        card.addView(row, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));

        artView = new ImageView(ctx);
        artView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artView.setClipToOutline(true);
        artView.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(9));
            }
        });
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(68), dp(68));
        artView.setLayoutParams(artLp);
        row.addView(artView);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colLp.setMargins(dp(14), 0, 0, 0);
        col.setLayoutParams(colLp);
        row.addView(col);

        titleView = new TextView(ctx);
        titleView.setTextSize(17);
        titleView.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        titleView.setTextColor(TEXT);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setIncludeFontPadding(false);
        col.addView(titleView);

        artistView = new TextView(ctx);
        artistView.setTextSize(13);
        artistView.setTextColor(TEXT_DIM);
        artistView.setSingleLine(true);
        artistView.setEllipsize(TextUtils.TruncateAt.END);
        artistView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.setMargins(0, dp(4), 0, 0);
        artistView.setLayoutParams(arLp);
        col.addView(artistView);

        LinearLayout prog = new LinearLayout(ctx);
        prog.setOrientation(LinearLayout.HORIZONTAL);
        prog.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        progLp.setMargins(0, dp(11), 0, 0);
        prog.setLayoutParams(progLp);
        progressBar = new BarView(ctx);
        progressBar.setLayoutParams(new LinearLayout.LayoutParams(0, dp(4), 1f));
        prog.addView(progressBar);
        timeView = new TextView(ctx);
        timeView.setTextSize(11);
        timeView.setTextColor(TEXT_FAINT);
        timeView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.setMargins(dp(10), 0, 0, 0);
        timeView.setLayoutParams(tLp);
        prog.addView(timeView);
        col.addView(prog);

        glyphView = new GlyphView(ctx);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        gLp.gravity = Gravity.TOP;
        gLp.setMargins(dp(12), dp(2), 0, 0);
        glyphView.setLayoutParams(gLp);
        row.addView(glyphView);

        card.setVisibility(View.GONE); // until a session shows up
        return card;
    }

    /** Thin rounded bar: translucent track, white fill. */
    private class BarView extends View {
        private float fraction = 0f;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        BarView(Context c) { super(c); }

        void setFraction(float f) {
            float nf = Math.max(0f, Math.min(1f, f));
            if (Math.abs(nf - fraction) > 0.001f) {
                fraction = nf;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float h = getHeight(), w = getWidth(), r = h / 2f;
            paint.setColor(Color.argb(55, 255, 255, 255));
            canvas.drawRoundRect(new RectF(0, 0, w, h), r, r, paint);
            if (fraction > 0.01f) {
                paint.setColor(Color.argb(235, 255, 255, 255));
                canvas.drawRoundRect(new RectF(0, 0, Math.max(h, w * fraction), h), r, r, paint);
            }
        }
    }

    /** Pause bars while playing, a play triangle while paused. */
    private class GlyphView extends View {
        private boolean playing;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        GlyphView(Context c) { super(c); }

        void setPlaying(boolean p) {
            if (p != playing) {
                playing = p;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            paint.setColor(Color.argb(210, 255, 255, 255));
            if (playing) {
                float bw = w * 0.26f, gap = w * 0.16f;
                float x0 = (w - 2 * bw - gap) / 2f;
                canvas.drawRoundRect(new RectF(x0, 0, x0 + bw, h), bw / 2, bw / 2, paint);
                canvas.drawRoundRect(new RectF(x0 + bw + gap, 0, x0 + 2 * bw + gap, h),
                    bw / 2, bw / 2, paint);
            } else {
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(w * 0.28f, h * 0.12f);
                path.lineTo(w * 0.28f, h * 0.88f);
                path.lineTo(w * 0.82f, h * 0.5f);
                path.close();
                canvas.drawPath(path, paint);
            }
        }
    }

    // ---- lifecycle ---------------------------------------------------

    @Override
    public void onStart() {
        running = true;
        if (frostThread == null) {
            frostThread = new HandlerThread("nowplaying-widget");
            frostThread.start();
            frostWorker = new Handler(frostThread.getLooper());
        }
        try {
            sessions = (MediaSessionManager)
                ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            sessions.addOnActiveSessionsChangedListener(sessionsChanged, listenerName());
        } catch (Exception ignored) {
            sessions = null; // listener not enabled (yet): stay hidden
        }
        refreshSessions();
        main.removeCallbacks(tickLoop);
        main.post(tickLoop);
        main.removeCallbacks(frostLoop);
        main.postDelayed(frostLoop, 600);
    }

    @Override
    public void onStop() {
        running = false;
        main.removeCallbacks(tickLoop);
        main.removeCallbacks(frostLoop);
        if (sessions != null) {
            try {
                sessions.removeOnActiveSessionsChangedListener(sessionsChanged);
            } catch (Exception ignored) {
            }
        }
        setController(null);
    }

    private ComponentName listenerName() {
        return new ComponentName(ctx, MediaListenerService.class);
    }

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChanged =
        new MediaSessionManager.OnActiveSessionsChangedListener() {
            @Override
            public void onActiveSessionsChanged(List<MediaController> controllers) {
                refreshSessions();
            }
        };

    private final MediaController.Callback controllerCallback =
        new MediaController.Callback() {
            @Override public void onMetadataChanged(MediaMetadata metadata) {
                updateUi();
            }

            @Override public void onPlaybackStateChanged(PlaybackState state) {
                updateUi();
            }

            @Override public void onSessionDestroyed() {
                refreshSessions();
            }
        };

    private final Runnable tickLoop = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (controller == null) {
                refreshSessions(); // covers the grant landing after start
            } else {
                updateProgress();
            }
            main.postDelayed(this, TICK_MS);
        }
    };

    // ---- session picking ----------------------------------------------

    private void refreshSessions() {
        if (sessions == null) return;
        List<MediaController> all;
        try {
            all = sessions.getActiveSessions(listenerName());
        } catch (Exception e) {
            return; // listener access not granted: nothing to show
        }
        MediaController best = null;
        long bestScore = Long.MIN_VALUE;
        if (all != null) {
            for (MediaController c : all) {
                MediaMetadata md = c.getMetadata();
                if (md == null) continue;
                String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null || title.isEmpty()) continue;
                PlaybackState st = c.getPlaybackState();
                int state = st != null ? st.getState() : PlaybackState.STATE_NONE;
                if (state == PlaybackState.STATE_STOPPED
                        || state == PlaybackState.STATE_ERROR) {
                    continue;
                }
                // Spotify's TV app idles in STATE_NONE with a track
                // still loaded — that is a paused track, not an empty
                // session. Accept it when a real duration backs it;
                // a bare NONE with no track stays hidden.
                if (state == PlaybackState.STATE_NONE
                        && md.getLong(MediaMetadata.METADATA_KEY_DURATION) <= 0) {
                    continue;
                }
                long score = st != null ? st.getLastPositionUpdateTime() : 0;
                if (state == PlaybackState.STATE_PLAYING
                        || state == PlaybackState.STATE_BUFFERING) {
                    score += 1L << 50; // a playing session always wins
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = c;
                }
            }
        }
        setController(best);
        updateUi();
    }

    private void setController(MediaController next) {
        if (controller == next) return;
        if (controller != null) {
            try {
                controller.unregisterCallback(controllerCallback);
            } catch (Exception ignored) {
            }
        }
        controller = next;
        artKey = null;
        if (controller != null) {
            try {
                controller.registerCallback(controllerCallback, main);
            } catch (Exception ignored) {
            }
        }
    }

    // ---- UI update ------------------------------------------------------

    private void updateUi() {
        if (cardView == null) return;
        if (controller == null) {
            cardView.setVisibility(View.GONE);
            return;
        }
        MediaMetadata md = controller.getMetadata();
        if (md == null) {
            cardView.setVisibility(View.GONE);
            return;
        }
        String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        if (title == null || title.isEmpty()) {
            cardView.setVisibility(View.GONE);
            return;
        }
        cardView.setVisibility(View.VISIBLE);
        titleView.setText(title);
        String artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        if (artist == null) artist = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        artistView.setText(artist != null ? artist : "");
        updateArt(md, title + "|" + (artist != null ? artist : ""));
        updateProgress();
    }

    private void updateProgress() {
        if (controller == null || cardView.getVisibility() != View.VISIBLE) return;
        PlaybackState st = controller.getPlaybackState();
        MediaMetadata md = controller.getMetadata();
        if (st == null || md == null) return;
        boolean playing = st.getState() == PlaybackState.STATE_PLAYING
            || st.getState() == PlaybackState.STATE_BUFFERING;
        glyphView.setPlaying(playing);
        long duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
        long pos = st.getPosition();
        if (playing && st.getPlaybackSpeed() != 0) {
            long since = SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime();
            pos += (long) (since * st.getPlaybackSpeed());
        }
        if (duration > 0) {
            pos = Math.max(0, Math.min(pos, duration));
            progressBar.setFraction(pos / (float) duration);
            timeView.setText(formatTime(pos) + " / " + formatTime(duration));
        } else {
            progressBar.setFraction(0f);
            timeView.setText("");
        }
    }

    private static String formatTime(long ms) {
        long secs = ms / 1000;
        return String.format(Locale.US, "%d:%02d", secs / 60, secs % 60);
    }

    // ---- album art -------------------------------------------------------

    private void updateArt(MediaMetadata md, String key) {
        if (key.equals(artKey) || key.equals(artLoading)) return;
        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        if (art != null) {
            artKey = key;
            artView.setImageBitmap(art);
            return;
        }
        String uri = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
        if (uri == null) uri = md.getString(MediaMetadata.METADATA_KEY_ART_URI);
        if (uri == null) uri = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
        if (uri != null && uri.startsWith("http")) {
            artLoading = key;
            final String url = uri;
            new Thread(() -> {
                Bitmap fetched = fetchBitmap(url);
                main.post(() -> {
                    if (key.equals(artLoading)) artLoading = null;
                    if (fetched != null && controller != null) {
                        MediaMetadata cur = controller.getMetadata();
                        if (cur != null) {
                            String curTitle = cur.getString(MediaMetadata.METADATA_KEY_TITLE);
                            if (curTitle != null && key.startsWith(curTitle + "|")) {
                                artKey = key;
                                artView.setImageBitmap(fetched);
                                return;
                            }
                        }
                    }
                    if (fetched != null) fetched.recycle();
                });
            }, "nowplaying-art").start();
            return;
        }
        artKey = key;
        artView.setImageBitmap(placeholderArt());
    }

    private Bitmap fetchBitmap(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            try (InputStream in = conn.getInputStream()) {
                return BitmapFactory.decodeStream(in);
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Mock-matching stand-in: dark tile, white ring, centre dot. */
    private Bitmap placeholderArt() {
        int s = dp(68);
        Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.rgb(38, 34, 62));
        c.drawRect(0, 0, s, s, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(3));
        p.setColor(Color.argb(200, 255, 255, 255));
        c.drawCircle(s / 2f, s / 2f, s * 0.24f, p);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(s / 2f, s / 2f, s * 0.06f, p);
        return b;
    }

    // ---- frost ------------------------------------------------------
    // Same recipe as the system/weather widgets: a blurred, tinted
    // snapshot of the live background behind the card, retaken
    // ~2.5x/second on a worker thread. Kept inside this bundle —
    // widgets own their rendering end to end.

    private Bitmap frostMask;
    private int frostMaskW, frostMaskH;
    private Bitmap frostBitmap;

    private final Runnable frostLoop = new Runnable() {
        @Override public void run() {
            if (!running) return;
            // The capture + blur run on the worker thread, never
            // the main thread: at the old 150 ms on-main cadence
            // they starved gallery scrolling (audit, 2026-11-25).
            if (frostWorker != null && !frostQueued.get()) {
                frostWorker.post(frostTask);
            }
            main.postDelayed(this, FROST_MS);
        }
    };

    private final java.util.concurrent.atomic.AtomicBoolean frostQueued =
        new java.util.concurrent.atomic.AtomicBoolean();

    private final Runnable frostTask = new Runnable() {
        @Override public void run() {
            if (!frostQueued.compareAndSet(false, true)) return;
            try {
                if (running && cardView != null
                        && cardView.getVisibility() == View.VISIBLE) {
                    refreshFrost();
                }
            } finally {
                frostQueued.set(false);
            }
        }
    };

    private void refreshFrost() {
        if (frostBusy || cardView == null || backgroundView == null) return;
        final int w = cardView.getWidth(), h = cardView.getHeight();
        final int vw = backgroundView.getWidth(), vh = backgroundView.getHeight();
        if (w == 0 || h == 0 || vw == 0 || vh == 0) return;
        // While the app gallery is open the host fades the widget
        // layer to near-invisible; refreshing frost then is pure
        // cost during gallery scrolling (audit, 2026-11-25).
        if (ancestorAlpha() < 0.5f) return;
        final Bitmap frame;
        try {
            frame = backgroundView.getBitmap(
                Math.max(2, vw / 3), Math.max(2, vh / 3));
        } catch (Exception e) {
            return;
        }
        if (frame == null) return;
        int[] loc = new int[2];
        cardView.getLocationOnScreen(loc);
        float sx = frame.getWidth() / (float) vw;
        float sy = frame.getHeight() / (float) vh;
        final int cx = Math.round(loc[0] * sx), cy = Math.round(loc[1] * sy);
        final int cw = Math.round(w * sx), ch = Math.round(h * sy);
        if (cx < 0 || cy < 0 || cx + cw > frame.getWidth()
                || cy + ch > frame.getHeight()
                || isDark(frame, cx, cy, cw, ch)) {
            frame.recycle();
            return;
        }
        frostBusy = true;
        // Already on the widget's worker thread (see frostLoop):
        // run the crop/blur inline instead of spawning a thread
        // per cycle; only the background swap touches the UI.
        Bitmap result = null;
        try {
            result = makeFrost(frame, cx, cy, cw, ch, w, h);
        } catch (Exception ignored) {
        }
        frame.recycle();
        final Bitmap out = result;
        main.post(() -> {
            frostBusy = false;
            if (out == null) return;
            if (running && cardView != null) {
                Bitmap prev = frostBitmap;
                cardView.setBackground(
                    new BitmapDrawable(ctx.getResources(), out));
                frostBitmap = out;
                if (prev != null && prev != out) prev.recycle();
            } else {
                out.recycle();
            }
        });
    }

    /** Combined alpha of this card and its ancestors: the host
     *  fades the whole widget layer while the gallery is open. */
    private float ancestorAlpha() {
        float a = 1f;
        View v = cardView;
        while (v != null) {
            a *= v.getAlpha();
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return a;
    }

    private Bitmap makeFrost(Bitmap frame, int cx, int cy, int cw, int ch,
                             int w, int h) {
        Bitmap crop = Bitmap.createBitmap(frame, cx, cy, cw, ch);
        Bitmap small = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
        Canvas smallCanvas = new Canvas(small);
        Paint satPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        ColorMatrix cm = new ColorMatrix();
        cm.setSaturation(1.25f);
        satPaint.setColorFilter(new ColorMatrixColorFilter(cm));
        smallCanvas.drawBitmap(crop, 0, 0, satPaint);
        crop.recycle();
        boxBlur(small, 5);
        Bitmap big = Bitmap.createScaledBitmap(small, w, h, true);
        small.recycle();

        Canvas canvas = new Canvas(big);
        canvas.drawColor(TINT);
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
        float r = dp(22);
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
