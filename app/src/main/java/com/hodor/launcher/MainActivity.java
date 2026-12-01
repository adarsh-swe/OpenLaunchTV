package com.hodor.launcher;

import android.animation.ValueAnimator;
import android.app.Activity;
import com.hodor.launcher.widgets.ClockWidget;
import com.hodor.launcher.widgets.NowPlayingWidget;
import com.hodor.launcher.widgets.SystemWidget;
import com.hodor.launcher.widgets.WeatherWidget;
import com.hodor.launcher.widgets.WidgetHost;
import com.hodor.launcher.widgets.WidgetPanel;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.SoundPool;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Hodor Launcher — a deliberately minimal Android TV home screen.
 *
 * Design rules (why it's fast):
 *  - One activity, no fragments, no third-party libraries, no network,
 *    no background services, no ads/recommendation rows to fetch or render.
 *  - The home screen is a clock plus ONE horizontal bar of app tiles that
 *    side-scrolls. Nothing else competes for the TV's CPU when you press
 *    Home.
 *  - Focus changes swap a background and scale instantly — no animations
 *    to wait on. Focus is tvOS-style: the tile lifts (scale + soft shadow
 *    + frosted sheen), never an outline or glow.
 *
 * Scrolling is deterministic, not stock: both scrollers override the
 * focus-scroll hook so the focused tile always lands at exactly the same
 * offset it rests at. Scrolling away and coming back returns to precisely
 * the rest position — no drift, no half-cut tiles.
 *
 * Long-press a bar tile for its menu:
 *  - Move: pick the tile up, steer with left/right (it swaps with the
 *    neighbour), OK or long-press again to drop, Back cancels.
 *  - Hide from home screen: the app stays installed and moves to the
 *    overflow section — pressing DOWN in the bar opens a grid below
 *    the bar holding the hidden apps; long-press there to show an
 *    app on the home screen again.
 *  - Change icon: opens the icon picker — the app's own icon, any
 *    designs bundled for that app, and letter monograms rendered
 *    on-device. The pick is stored per package and survives restarts.
 *  - Uninstall: hands off to the system's own confirmation dialog.
 * TV Settings has no bar tile: it lives as a tile in the overflow
 * section (MENU opens it too).
 */
public class MainActivity extends Activity {

    private static final int COLUMNS = 6;
    private static final String PREFS = "launcher";
    private static final String KEY_ORDER = "order";
    private static final String KEY_HIDDEN = "hidden";

    private static final class AppEntry {
        final String label;
        final Drawable icon;
        final ComponentName component;

        AppEntry(String label, Drawable icon, ComponentName component) {
            this.label = label;
            this.icon = icon;
            this.component = component;
        }
    }

    /** Packages pinned to the front of the bar, in this order, when installed. */
    private static final String[] PINNED_ORDER = {
        "com.google.android.youtube.tv",       // YouTube (TV)
        "com.google.android.youtube",          // YouTube
        "com.netflix.mediaclient",             // Netflix
        "com.amazon.amazonvideo.livingroom",   // Prime Video
        "com.disney.disneyplus",               // Disney+
        "com.hbo.hbonow",                      // Max (legacy)
        "com.wbd.stream",                      // Max
        "com.apple.android.music",             // Apple Music
        "com.spotify.tv.android",              // Spotify (TV)
        "com.spotify.music",                   // Spotify
        "com.plexapp.android",                 // Plex
        "tv.twitch.android.app",               // Twitch
    };

    /**
     * A horizontal scroller whose focus scrolling is deterministic: the
     * focused tile always lands at (padding + tile margin) from the left
     * edge — the same offset the first tile rests at — instead of the
     * stock "scroll the minimum to reveal it", which drifts.
     */
    private static class LauncherHorizontalScrollView extends HorizontalScrollView {
        LauncherHorizontalScrollView(Context context) {
            super(context);
        }

        @Override
        public boolean requestChildRectangleOnScreen(View child, Rect rect, boolean immediate) {
            if (getChildCount() == 0) {
                return super.requestChildRectangleOnScreen(child, rect, immediate);
            }
            int left = rect.left;
            View v = child;
            while (v != null && v != this) {
                left += v.getLeft();
                v = (View) v.getParent();
            }
            int rest = getPaddingLeft()
                + Math.round(8 * getResources().getDisplayMetrics().density);
            int range = Math.max(0, getChildAt(0).getWidth()
                - (getWidth() - getPaddingLeft() - getPaddingRight()));
            int target = Math.max(0, Math.min(left - rest, range));
            if (immediate) {
                scrollTo(target, 0);
            } else {
                smoothScrollTo(target, 0);
            }
            return true;
        }
    }

    /** Vertical twin of the above, used by the home column and picker. */
    private static class LauncherScrollView extends ScrollView {
        LauncherScrollView(Context context) {
            super(context);
        }

        @Override
        public boolean requestChildRectangleOnScreen(View child, Rect rect, boolean immediate) {
            if (getChildCount() == 0) {
                return super.requestChildRectangleOnScreen(child, rect, immediate);
            }
            int top = rect.top;
            View v = child;
            while (v != null && v != this) {
                top += v.getTop();
                v = (View) v.getParent();
            }
            int rest = getPaddingTop()
                + Math.round(8 * getResources().getDisplayMetrics().density);
            int range = Math.max(0, getChildAt(0).getHeight()
                - (getHeight() - getPaddingTop() - getPaddingBottom()));
            int target = Math.max(0, Math.min(top - rest, range));
            if (immediate) {
                scrollTo(0, target);
            } else {
                smoothScrollTo(0, target);
            }
            return true;
        }
    }

    private FrameLayout rootFrame;
    private WidgetHost widgetHost;
    private TextureView bgVideo;
    private MediaPlayer bgPlayer;
    private Surface bgSurface;
    private int bgVideoW;
    private int bgVideoH;
    private LinearLayout bar;
    private HorizontalScrollView barScroll;
    private ScrollView homeScroll;
    private LinearLayout allAppsSection;
    private GridLayout allAppsGrid;
    private TextView allAppsEmpty;
    private ScrollView pickerScroll;
    private GridLayout pickerGrid;
    private TextView pickerTitle;

    /** Every launchable app, in saved order. Hidden ones included. */
    private List<AppEntry> currentApps = new ArrayList<>();
    private Set<String> hiddenPkgs = new HashSet<>();
    /** Index into the VISIBLE bar list of the tile being moved, or -1. */
    private int moveIndex = -1;
    /** Order snapshot taken when a move starts, so Back can cancel. */
    private List<AppEntry> moveSnapshot = null;

    /** Whether the bar's overflow section (hidden apps) is expanded. */
    private boolean expanded = false;
    /** The bar glow currently on screen, refitted on scroll. */
    private boolean pickerOpen = false;
    private AppEntry pickerApp;
    private boolean pickerFromGrid = false;
    private FrameLayout menuOverlay;
    private WidgetPanel widgetPanel;
    private View menuReturnFocus;

    // PSP XMB navigation sounds (cursor / decide / cancel) via SoundPool
    // for near-zero latency. Ids stay 0 until each load finishes;
    // playNav() no-ops on 0.
    private SoundPool navPool;
    private int sndCursor;
    private int sndDecide;
    private int sndCancel;

    private volatile boolean appsDirty = true;

    /** The all-apps grid is built once and reused across
     *  expand/collapse cycles; anything that changes the app set,
     *  order or hidden set (every populateBar) marks it stale and
     *  the next expand rebuilds it. Rebuilding on every expand
     *  froze the gallery and reset its scroll (audit, 2026-11-25). */
    private boolean gridDirty = true;
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            appsDirty = true;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hiddenPkgs = new HashSet<>(getSharedPreferences(PREFS, MODE_PRIVATE)
            .getStringSet(KEY_HIDDEN, Collections.emptySet()));
        setContentView(buildUi());
        initNavSounds();
        // PSP-style: tick whenever focus lands on a new view. The first
        // focus after launch has no predecessor and stays silent.
        getWindow().getDecorView().getViewTreeObserver()
            .addOnGlobalFocusChangeListener((oldFocus, newFocus) -> {
                if (oldFocus != null && newFocus != null && oldFocus != newFocus) {
                    playNav(sndCursor);
                }
            });

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addDataScheme("package");
        registerReceiver(packageReceiver, filter);

        reloadApps();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (widgetHost != null) widgetHost.startWidgets();
        if (appsDirty) reloadApps();
        if (bgPlayer != null) {
            try {
                if (!bgPlayer.isPlaying()) bgPlayer.start();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (widgetHost != null) widgetHost.stopWidgets();
        if (bgPlayer != null) {
            try {
                if (bgPlayer.isPlaying()) bgPlayer.pause();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (navPool != null) {
            navPool.release();
            navPool = null;
        }
        if (bgPlayer != null) {
            try {
                bgPlayer.release();
            } catch (Exception ignored) {
            }
            bgPlayer = null;
        }
        if (bgSurface != null) {
            bgSurface.release();
            bgSurface = null;
        }
        try {
            unregisterReceiver(packageReceiver);
        } catch (Exception ignored) {
        }
    }

    /** Back cancels an in-progress move; on a home screen it otherwise does nothing. */
    @Override
    public void onBackPressed() {
        if (moveIndex >= 0) {
            playNav(sndCancel);
            endMove(false);
            return;
        }
        // No-op: you're already home.
    }

    /**
     * Key routing, in priority order: an open app menu (Back closes it),
     * the icon picker (Back closes it), the expanded overflow section
     * (Back collapses it), then move mode.
     * Move steering must be caught here, before any view sees the event:
     * the scroller consumes DPAD keys for scrolling on its own, so by the
     * time onKeyDown would run they are already gone.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            // PSP decide blip on any confirm press (repeat-safe).
            int kc0 = event.getKeyCode();
            if (event.getRepeatCount() == 0
                    && (kc0 == KeyEvent.KEYCODE_DPAD_CENTER
                        || kc0 == KeyEvent.KEYCODE_ENTER
                        || kc0 == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                playNav(sndDecide);
            }
            if (menuOverlay != null) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    playNav(sndCancel);
                    closeMenu(true);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // The Widgets panel owns the keys while it is open: BACK
            // closes it, everything else goes to its rows.
            if (widgetPanel != null) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    playNav(sndCancel);
                    closeWidgetPanel();
                    return true;
                }
                int kcp = event.getKeyCode();
                if (kcp == KeyEvent.KEYCODE_DPAD_LEFT
                        || kcp == KeyEvent.KEYCODE_DPAD_RIGHT
                        || kcp == KeyEvent.KEYCODE_DPAD_UP
                        || kcp == KeyEvent.KEYCODE_DPAD_DOWN) {
                    playNav(sndCursor);
                }
                return super.dispatchKeyEvent(event);
            }
            // Widget edit mode owns the keys: BACK exits, everything
            // else goes to the focused widget or ghost untouched.
            if (widgetHost != null && widgetHost.isEditMode()) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    playNav(sndCancel);
                    widgetHost.exitEditMode();
                    return true;
                }
                int kc1 = event.getKeyCode();
                if (kc1 == KeyEvent.KEYCODE_DPAD_LEFT
                        || kc1 == KeyEvent.KEYCODE_DPAD_RIGHT
                        || kc1 == KeyEvent.KEYCODE_DPAD_UP
                        || kc1 == KeyEvent.KEYCODE_DPAD_DOWN) {
                    playNav(sndCursor);
                }
                return super.dispatchKeyEvent(event);
            }
            if (pickerOpen && moveIndex < 0
                    && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                playNav(sndCancel);
                closeIconPicker();
                return true;
            }
            if (expanded && !pickerOpen && moveIndex < 0
                    && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                playNav(sndCancel);
                setExpanded(false);
                return true;
            }
            // UP from the grid's top row collapses back to the bar —
            // the mirror of DOWN opening the grid (Adarsh, 2026-11-26:
            // he wants to scroll up out of the gallery, not reach for
            // Back or Home). setExpanded(false) rescues focus to the
            // bar tile in the same column. UP from any other row goes
            // through to focus search as usual.
            if (expanded && !pickerOpen && moveIndex < 0
                    && event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP) {
                View focus = getCurrentFocus();
                if (focus != null && isDescendantOf(focus, allAppsSection)
                        && gridFocusIndex(focus) < COLUMNS) {
                    playNav(sndCursor);
                    setExpanded(false);
                    return true;
                }
            }
            // DOWN in the bar opens the all-apps grid and moves focus
            // into it, landing in the same column the bar focus was in
            // (Adarsh, 2026-11-24 — replaces the old chevron tile, and
            // the even older behaviour of swallowing DOWN outright,
            // which the scroller otherwise answers by scrolling
            // sideways). Expanded, the grid IS below, so DOWN goes
            // through to focus search. Nothing is above the bar (the
            // header holds no focusables), so UP is swallowed.
            if (!pickerOpen && moveIndex < 0) {
                View focus = getCurrentFocus();
                if (focus != null && isDescendantOf(focus, barScroll)) {
                    if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN
                            && !expanded) {
                        playNav(sndCursor);
                        setExpanded(true);
                        focusFirstGridTile();
                        return true;
                    }
                    if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP) {
                        return true;
                    }
                }
            }
            if (moveIndex >= 0) {
                switch (event.getKeyCode()) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        moveTile(-1);
                        playNav(sndCursor);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        moveTile(1);
                        playNav(sndCursor);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        return true; // one row: nowhere to steer vertically
                    default:
                        break;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private static boolean isDescendantOf(View view, View ancestor) {
        View v = view;
        while (v != null) {
            if (v == ancestor) return true;
            Object parent = v.getParent();
            v = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // MENU opens Android TV settings — a useful escape hatch that
        // doesn't cost a bar tile.
        if (keyCode == KeyEvent.KEYCODE_MENU && menuOverlay == null
                && widgetPanel == null) {
            playNav(sndDecide);
            startActivity(new Intent(Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------------------ UI

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    /** Load the PSP XMB sounds (ripped from the PSP's system_plugin.rco). */
    private void initNavSounds() {
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();
        navPool = new SoundPool.Builder().setMaxStreams(4)
            .setAudioAttributes(attrs).build();
        sndCursor = navPool.load(this, R.raw.snd_cursor, 1);
        sndDecide = navPool.load(this, R.raw.snd_decide, 1);
        sndCancel = navPool.load(this, R.raw.snd_cancel, 1);
    }

    private void playNav(int soundId) {
        if (navPool != null && soundId != 0) {
            navPool.play(soundId, 0.15f, 0.15f, 1, 0, 1.0f);
        }
    }

    /** Start the live-background player once its surface exists. */
    private void startBgPlayer() {
        if (bgPlayer != null || bgSurface == null) return;
        try {
            bgPlayer = new MediaPlayer();
            AssetFileDescriptor afd = getResources().openRawResourceFd(R.raw.bg_live);
            if (afd == null) return;
            bgPlayer.setDataSource(
                afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
            bgPlayer.setSurface(bgSurface);
            bgPlayer.setLooping(true);
            bgPlayer.setVolume(0f, 0f);
            bgPlayer.setOnPreparedListener(mp -> {
                bgVideoW = mp.getVideoWidth();
                bgVideoH = mp.getVideoHeight();
                adjustBgTransform();
                mp.start();
            });
            bgPlayer.setOnErrorListener((mp, what, extra) -> true);
            bgPlayer.prepareAsync();
        } catch (Exception e) {
            // The still photo underneath stays as the background.
            bgPlayer = null;
        }
    }

    /** Centre-crop the background video to fill the screen, no stretching. */
    private void adjustBgTransform() {
        if (bgVideo == null || bgVideoW == 0 || bgVideoH == 0) return;
        int viewW = bgVideo.getWidth();
        int viewH = bgVideo.getHeight();
        if (viewW == 0 || viewH == 0) return;
        float videoRatio = (float) bgVideoW / bgVideoH;
        float viewRatio = (float) viewW / viewH;
        Matrix matrix = new Matrix();
        if (videoRatio > viewRatio) {
            matrix.setScale(videoRatio / viewRatio, 1f, viewW / 2f, viewH / 2f);
        } else {
            matrix.setScale(1f, viewRatio / videoRatio, viewW / 2f, viewH / 2f);
        }
        bgVideo.setTransform(matrix);
    }


    private View buildUi() {
        rootFrame = new FrameLayout(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // Background layers, back to front: the still photo on rootFrame
        // (fallback + first frame while the video warms up), then the live
        // video — the same dusk mountain-lake scene with the mist drifting,
        // baked as a seamless 8-second loop — then the UI in root.
        Drawable bg = getDrawable(R.drawable.bg_photo);
        if (bg instanceof BitmapDrawable) {
            ((BitmapDrawable) bg).setGravity(Gravity.FILL);
        }
        rootFrame.setBackground(bg);

        bgVideo = new TextureView(this);
        bgVideo.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                bgSurface = new Surface(st);
                startBgPlayer();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                adjustBgTransform();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (bgPlayer != null) {
                    try {
                        bgPlayer.setSurface(null);
                    } catch (Exception ignored) {
                    }
                }
                if (bgSurface != null) {
                    bgSurface.release();
                    bgSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        rootFrame.addView(bgVideo, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));

        root.setPadding(dp(28), dp(28), dp(28), dp(28));
        root.setClipChildren(false);
        rootFrame.addView(root, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));

        // Row A is widget territory now: the clock is a
        // widget (ClockWidget) on the WidgetHost grid below.

        // Widget layer: self-contained widget apps (see widgets/).
        // Each widget owns its data and refresh; placements persist
        // and are the user's to move, remove and re-add in edit mode
        // (the Widgets tile in the overflow section).
        widgetHost = new WidgetHost(this);
        widgetHost.registerWidget(new ClockWidget(this));
        widgetHost.registerWidget(new WeatherWidget(this));
        widgetHost.registerWidget(new SystemWidget(this));
        widgetHost.registerWidget(new NowPlayingWidget(this));
        widgetHost.setBackgroundView(bgVideo);
        widgetHost.setEditModeListener(this::focusBarFirstTile);
        rootFrame.addView(widgetHost, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));

        // Content area: the home column (bar + overflow), or the icon picker.
        FrameLayout content = new FrameLayout(this);
        content.setClipChildren(false);
        content.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(content);

        // The home bar: one horizontal row of tiles, side-scrolling,
        // sitting low on the screen like a dock. When the row is shorter
        // than the screen it centres horizontally instead of hugging left.
        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setClipChildren(false);
        bar.setClipToPadding(false);
        // The row carries the screen inset as padding, while the scroller
        // itself spans the full screen width (negative margins below).
        // That gives a focused edge tile's shadow the whole margin to
        // render into, instead of being sliced at the scroller's edge.
        bar.setPadding(dp(28), 0, dp(28), 0);
        bar.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT));

        barScroll = new LauncherHorizontalScrollView(this);
        barScroll.setFillViewport(true);
        barScroll.setClipChildren(false);
        barScroll.setClipToPadding(false);
        barScroll.setHorizontalScrollBarEnabled(false);
        barScroll.setPadding(0, dp(18), 0, dp(18));
        LinearLayout.LayoutParams barScrollParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        barScrollParams.setMargins(-dp(28), 0, -dp(28), 0);
        barScroll.setLayoutParams(barScrollParams);
        barScroll.addView(bar);

        // Home column: the bar, plus the overflow section under it (the
        // hidden apps), inside a bottom-anchored vertical scroller. The
        // column hugs the bottom of the screen; expanding the section
        // grows it upward and reveals the grid below the bar.
        LinearLayout homeColumn = new LinearLayout(this);
        homeColumn.setOrientation(LinearLayout.VERTICAL);
        homeColumn.setClipChildren(false);
        homeColumn.setClipToPadding(false);
        homeColumn.setPadding(0, 0, 0, 0);
        FrameLayout.LayoutParams columnParams = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT);
        columnParams.gravity = Gravity.BOTTOM;
        homeColumn.setLayoutParams(columnParams);
        homeColumn.addView(barScroll);

        allAppsSection = new LinearLayout(this);
        allAppsSection.setOrientation(LinearLayout.VERTICAL);
        allAppsSection.setClipChildren(false);
        allAppsSection.setClipToPadding(false);
        allAppsSection.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        allAppsSection.setVisibility(View.GONE);

        allAppsGrid = new GridLayout(this);
        allAppsGrid.setColumnCount(COLUMNS);
        allAppsGrid.setClipChildren(false);
        allAppsGrid.setClipToPadding(false);
        allAppsGrid.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        allAppsSection.addView(allAppsGrid);

        allAppsEmpty = new TextView(this);
        allAppsEmpty.setText("Nothing here. Long-press any app in the bar and choose “Hide from home screen” to move it down here.");
        allAppsEmpty.setTextColor(getColor(R.color.text_secondary));
        allAppsEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams emptyParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        emptyParams.setMargins(dp(8), dp(6), 0, dp(10));
        allAppsEmpty.setLayoutParams(emptyParams);
        allAppsEmpty.setVisibility(View.GONE);
        allAppsSection.addView(allAppsEmpty);
        homeColumn.addView(allAppsSection);

        FrameLayout homeAnchor = new FrameLayout(this);
        homeAnchor.setClipChildren(false);
        homeAnchor.setClipToPadding(false);
        homeAnchor.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT));
        homeAnchor.addView(homeColumn);

        homeScroll = new LauncherScrollView(this);
        homeScroll.setFillViewport(true);
        homeScroll.setClipChildren(false);
        homeScroll.setClipToPadding(false);
        homeScroll.setVerticalScrollBarEnabled(false);
        homeScroll.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));
        homeScroll.addView(homeAnchor);
        content.addView(homeScroll);

        // Icon picker page: a title plus a grid of icon options, in its
        // own deterministic scroller. Hidden until a "Change icon" menu
        // item opens it.
        LinearLayout pickerPage = new LinearLayout(this);
        pickerPage.setOrientation(LinearLayout.VERTICAL);
        pickerPage.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT));

        pickerTitle = new TextView(this);
        pickerTitle.setTextColor(getColor(R.color.text_primary));
        pickerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        pickerTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams pickerTitleParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        pickerTitleParams.setMargins(dp(8), 0, 0, dp(18));
        pickerTitle.setLayoutParams(pickerTitleParams);
        pickerPage.addView(pickerTitle);

        pickerGrid = new GridLayout(this);
        pickerGrid.setColumnCount(COLUMNS);
        pickerGrid.setClipChildren(false);
        pickerGrid.setClipToPadding(false);
        pickerGrid.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        pickerPage.addView(pickerGrid);

        pickerScroll = new LauncherScrollView(this);
        pickerScroll.setFillViewport(true);
        pickerScroll.setClipToPadding(false);
        pickerScroll.setVerticalScrollBarEnabled(false);
        pickerScroll.setPadding(0, dp(40), 0, dp(24));
        pickerScroll.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));
        pickerScroll.addView(pickerPage);
        pickerScroll.setVisibility(View.GONE);
        content.addView(pickerScroll);

        return rootFrame;
    }

    // -------------------------------------------------------------- app list

    private void reloadApps() {
        appsDirty = false;
        new Thread(() -> {
            List<AppEntry> apps = loadLaunchableApps();
            runOnUiThread(() -> {
                moveIndex = -1;
                moveSnapshot = null;
                populateBar(apps, 0);
                if (expanded) populateAllApps();
                pregenGridGlows(apps);
            });
        }, "app-scan").start();
    }

    /** Warm the grid glow cache off the UI thread: generating a
     *  dozen blurred bitmaps during the first expand froze the
     *  gallery for a beat (audit, 2026-11-25). The caches are
     *  concurrent maps, so this can race tile creation safely —
     *  worst case a bitmap is generated twice. */
    private void pregenGridGlows(List<AppEntry> apps) {
        new Thread(() -> {
            for (AppEntry app : apps) {
                try {
                    makeGlowBitmap(app.component.getPackageName()
                        + ":grid", cleanIcon(app), 95, 24, false, true);
                } catch (Exception ignored) {
                }
            }
            try {
                makeGlowBitmap("glyph", null, 95, 24, true, true);
            } catch (Exception ignored) {
            }
        }, "glow-pregen").start();
    }

    private List<AppEntry> loadLaunchableApps() {
        PackageManager pm = getPackageManager();

        // Packages that handle HOME are launchers (stock TCL/Google, and us).
        // They don't belong in the app list.
        Set<String> homePackages = new HashSet<>();
        for (ResolveInfo info : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY)) {
            homePackages.add(info.activityInfo.packageName);
        }

        Map<String, ResolveInfo> byPackage = new LinkedHashMap<>();
        String[] categories = {Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER};
        for (String category : categories) {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category);
            for (ResolveInfo info : pm.queryIntentActivities(intent, 0)) {
                String pkg = info.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || homePackages.contains(pkg)) continue;
                // First hit wins; LEANBACK_LAUNCHER is queried first, so a
                // TV-specific activity beats the phone one for the same app.
                byPackage.putIfAbsent(pkg, info);
            }
        }

        List<AppEntry> entries = new ArrayList<>();
        for (ResolveInfo info : byPackage.values()) {
            Drawable icon = null;
            try {
                icon = info.loadIcon(pm);
            } catch (Exception ignored) {
            }
            entries.add(new AppEntry(
                info.loadLabel(pm).toString(),
                icon,
                new ComponentName(info.activityInfo.packageName, info.activityInfo.name)));
        }

        Map<String, Integer> pinRank = new HashMap<>();
        for (int i = 0; i < PINNED_ORDER.length; i++) pinRank.put(PINNED_ORDER[i], i);
        Collections.sort(entries, (a, b) -> {
            int ra = pinRank.getOrDefault(a.component.getPackageName(), Integer.MAX_VALUE);
            int rb = pinRank.getOrDefault(b.component.getPackageName(), Integer.MAX_VALUE);
            if (ra != rb) return Integer.compare(ra, rb);
            return a.label.toLowerCase(Locale.US).compareTo(b.label.toLowerCase(Locale.US));
        });

        applySavedOrder(entries);
        return entries;
    }

    /** A saved custom order wins; anything not in it keeps its default place at the end. */
    private void applySavedOrder(List<AppEntry> entries) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String saved = prefs.getString(KEY_ORDER, null);
        if (saved == null || saved.isEmpty()) return;
        Map<String, Integer> pos = new HashMap<>();
        String[] pkgs = saved.split(",");
        for (int i = 0; i < pkgs.length; i++) pos.put(pkgs[i], i);
        // Collections.sort is stable, so ties keep the pinned/alphabetical order.
        Collections.sort(entries, (a, b) -> {
            int pa = pos.getOrDefault(a.component.getPackageName(), Integer.MAX_VALUE);
            int pb = pos.getOrDefault(b.component.getPackageName(), Integer.MAX_VALUE);
            return Integer.compare(pa, pb);
        });
    }

    private void saveOrder() {
        StringBuilder sb = new StringBuilder();
        for (AppEntry e : currentApps) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.component.getPackageName());
        }
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit().putString(KEY_ORDER, sb.toString()).apply();
    }

    private void saveHidden() {
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit().putStringSet(KEY_HIDDEN, new HashSet<>(hiddenPkgs)).apply();
    }

    /** The apps shown in the home bar: everything except the hidden ones. */
    private List<AppEntry> visibleApps() {
        List<AppEntry> out = new ArrayList<>();
        for (AppEntry e : currentApps) {
            if (!hiddenPkgs.contains(e.component.getPackageName())) out.add(e);
        }
        return out;
    }

    private void populateBar(List<AppEntry> apps, int focusIndex) {
        currentApps = apps;
        List<AppEntry> vis = visibleApps();
        bar.removeAllViews();
        List<View> tiles = new ArrayList<>();

        for (int i = 0; i < vis.size(); i++) {
            FrameLayout shell = makeBarTile(vis.get(i), i);
            bar.addView(shell);
            tiles.add(findFocusable(shell));
        }

        // No expand tile in the bar anymore (Adarsh, 2026-11-24): the
        // chevron is gone — pressing DOWN in the bar opens the all-apps
        // grid below and moves focus into it.

        if (!pickerOpen) {
            View target = (focusIndex >= 0 && focusIndex < tiles.size())
                ? tiles.get(focusIndex) : tiles.get(0);
            target.post(target::requestFocus);
        }
        gridDirty = true;
    }

    // ---------------------------------------------------- overflow section

    private void populateAllApps() {
        allAppsGrid.removeAllViews();
        // Settings lives here now (Adarsh, 2026-11-16): a tile in the
        // overflow section instead of a floating gear — the top-right
        // corner belongs to the weather widget.
        allAppsGrid.addView(makeSettingsTile());
        allAppsGrid.addView(makeWidgetsTile());
        int shown = 0;
        for (AppEntry app : currentApps) {
            if (!hiddenPkgs.contains(app.component.getPackageName())) continue;
            allAppsGrid.addView(makeTile(app));
            shown++;
        }
        allAppsEmpty.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
        gridDirty = false;
    }

    /** Expand/collapse the overflow section under the bar. */
    private void setExpanded(boolean expand) {
        if (expand == expanded) return;
        expanded = expand;
        if (expanded && gridDirty) populateAllApps();
        allAppsSection.setVisibility(expanded ? View.VISIBLE : View.GONE);
        // Widgets recede into the background while the app selector
        // is open: scrolling the grid slides tiles up into their
        // row, and at full strength the widgets sit on top of the
        // tiles like a broken overlay (Adarsh, 2026-11-17).
        if (widgetHost != null) {
            widgetHost.animate()
                .alpha(expanded ? 0.18f : 1f)
                .setDuration(180)
                .start();
            // Z-order follows the fade. widgetHost is added to
            // rootFrame AFTER root, so it draws on top of the
            // content layer — and at 18% alpha the ghosted widgets
            // still drew OVER the grid icons (Adarsh, 2026-11-26:
            // "the app icons should be above the widgets, even
            // though it's fainted"). While expanded, drop the
            // widget layer behind root (above the background
            // video); on collapse, restore it to the front.
            // Overlays (app menu, widget panel) are added to
            // rootFrame when opened, so they land on top either
            // way, and the Widgets tile collapses the grid before
            // opening its panel, so edit mode never runs with
            // the layers swapped.
            if (widgetHost.getParent() instanceof ViewGroup) {
                ViewGroup frame = (ViewGroup) widgetHost.getParent();
                frame.removeView(widgetHost);
                FrameLayout.LayoutParams lp =
                    new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT);
                if (expanded) {
                    frame.addView(widgetHost, 1, lp);
                } else {
                    frame.addView(widgetHost, lp);
                }
            }
        }
        if (!expanded) {
            // If focus was inside the collapsing section, rescue it to
            // the bar tile in the same column.
            View f = getCurrentFocus();
            if (f != null && isDescendantOf(f, allAppsSection)) {
                int col = gridFocusColumn(f);
                int idx = Math.min(col, bar.getChildCount() - 1);
                if (idx >= 0) {
                    View t = findFocusable(bar.getChildAt(idx));
                    if (t != null) t.post(t::requestFocus);
                }
            }
        }
    }


    /** Column (0-based) of the grid tile holding this focused view. */
    private int gridFocusColumn(View focus) {
        int idx = gridFocusIndex(focus);
        return idx >= 0 ? idx % COLUMNS : 0;
    }


    /** Index of the grid tile holding this focused view, or -1. */
    private int gridFocusIndex(View focus) {
        View v = focus;
        while (v != null && v.getParent() != allAppsGrid) {
            Object p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        if (v == null) return -1;
        return allAppsGrid.indexOfChild(v);
    }


    private void focusFirstGridTile() {
        if (allAppsGrid.getChildCount() > 0) {
            View shell = allAppsGrid.getChildAt(0);
            if (shell instanceof FrameLayout) {
                View t = ((FrameLayout) shell).getChildAt(0);
                t.post(t::requestFocus);
            }
        }
    }

    private void focusGridApp(String pkg) {
        for (int i = 0; i < allAppsGrid.getChildCount(); i++) {
            View shell = allAppsGrid.getChildAt(i);
            if (shell instanceof FrameLayout) {
                View t = ((FrameLayout) shell).getChildAt(0);
                Object tag = t.getTag();
                if (tag instanceof AppEntry
                        && ((AppEntry) tag).component.getPackageName().equals(pkg)) {
                    t.post(t::requestFocus);
                    return;
                }
            }
        }
        focusFirstGridTile();
    }

    // --------------------------------------------------------- icon picker

    /** Where a custom icon for a package lives, if the user picked one. */
    private File iconFile(String pkg) {
        return new File(new File(getFilesDir(), "icons"), pkg + ".png");
    }

    /** The icon to show for an app: the user's override, else the app's own. */
    private Drawable displayIcon(AppEntry app) {
        File f = iconFile(app.component.getPackageName());
        if (f.isFile()) {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b != null) return new BitmapDrawable(getResources(), b);
        }
        return app.icon;
    }

    private final Map<String, Drawable> cleanIconCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The tile icon (Adarsh, 2026-11-15): the app's art rendered
     * full-bleed to a uniform square, original colours kept (a
     * filter-based dark mode was tried and dropped the same night —
     * it mangled the art). Corner rounding lives on the VIEW's outline
     * clip, not in the bitmap: baking it in only clipped the fitted
     * art's corners along a shallow arc segment, which read as a
     * chamfer on the panel. Baking the corners
     * (instead of clipping the view) is what fixed the "cut corners"
     * look — view clipping rounded the art a second time on top of the
     * art's own corners and chamfered them. Cached per package
     * (+ custom-icon mtime).
     */
    private Drawable cleanIcon(AppEntry app) {
        String pkg = app.component.getPackageName();
        File f = iconFile(pkg);
        String key = pkg + "@" + (f.isFile() ? f.lastModified() : 0L);
        Drawable cached = cleanIconCache.get(key);
        if (cached != null) return cached;
        Drawable src = displayIcon(app);
        int canvas = 256;
        Bitmap art = Bitmap.createBitmap(canvas, canvas, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(art);
        src.setBounds(0, 0, canvas, canvas);
        src.draw(c);
        Bitmap out = art;
        BitmapDrawable bd = new BitmapDrawable(getResources(), out);
        cleanIconCache.put(key, bd);
        return bd;
    }

    private void openIconPicker(AppEntry app, boolean fromGrid) {
        pickerApp = app;
        pickerFromGrid = fromGrid;
        pickerOpen = true;
        pickerTitle.setText("Icon — " + app.label);
        buildIconOptions(app);
        homeScroll.setVisibility(View.GONE);
        pickerScroll.setVisibility(View.VISIBLE);
        if (pickerGrid.getChildCount() > 0) {
            View shell = pickerGrid.getChildAt(0);
            if (shell instanceof FrameLayout) {
                View t = ((FrameLayout) shell).getChildAt(0);
                t.post(t::requestFocus);
            }
        }
    }

    private void closeIconPicker() {
        pickerOpen = false;
        pickerScroll.setVisibility(View.GONE);
        homeScroll.setVisibility(View.VISIBLE);
        AppEntry app = pickerApp;
        pickerApp = null;
        if (app == null) {
            populateBar(currentApps, 0);
            return;
        }
        String pkg = app.component.getPackageName();
        if (pickerFromGrid) {
            populateBar(currentApps, 0);
            if (expanded) {
                populateAllApps();
                focusGridApp(pkg);
            }
        } else {
            List<AppEntry> vis = visibleApps();
            int idx = -1;
            for (int i = 0; i < vis.size(); i++) {
                if (vis.get(i).component.getPackageName().equals(pkg)) {
                    idx = i;
                    break;
                }
            }
            // Not in the bar (it's in the section): land on the arrow.
            if (idx < 0) idx = vis.size();
            populateBar(currentApps, idx);
        }
    }

    private void buildIconOptions(AppEntry app) {
        pickerGrid.removeAllViews();
        String pkg = app.component.getPackageName();

        // The app's own icon — picking it clears any override.
        pickerGrid.addView(makeIconOption(app.icon, "Original", () -> {
            File f = iconFile(pkg);
            if (f.exists()) f.delete();
            closeIconPicker();
        }));

        // Bundled designs for this app, if any ship with the launcher
        // (assets/icons/<package>/<name>.png — the caption is the name).
        try {
            String[] names = getAssets().list("icons/" + pkg);
            if (names != null) {
                Arrays.sort(names);
                for (String name : names) {
                    if (!name.endsWith(".png")) continue;
                    String assetPath = "icons/" + pkg + "/" + name;
                    Drawable d = null;
                    try (InputStream in = getAssets().open(assetPath)) {
                        d = Drawable.createFromStream(in, null);
                    } catch (Exception ignored) {
                    }
                    if (d == null) continue;
                    String caption = name.substring(0, name.length() - 4);
                    caption = caption.substring(0, 1).toUpperCase() + caption.substring(1);
                    pickerGrid.addView(makeIconOption(d, caption, () -> {
                        try {
                            File f = iconFile(pkg);
                            f.getParentFile().mkdirs();
                            try (InputStream in = getAssets().open(assetPath);
                                 OutputStream out = new FileOutputStream(f)) {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                            }
                        } catch (Exception ignored) {
                        }
                        closeIconPicker();
                    }));
                }
            }
        } catch (Exception ignored) {
        }

        // Monograms: the app's initial on a gradient, rendered on-device —
        // available for every app.
        String[][] styles = {
            {"Indigo", "46598A", "1E2A44"},
            {"Crimson", "8A3B4A", "33161F"},
            {"Forest", "3E7A5C", "173527"},
            {"Amber", "B07C2E", "4A2F0E"},
        };
        for (String[] style : styles) {
            Bitmap bmp = renderMonogram(app.label,
                0xFF000000 | Integer.parseInt(style[1], 16),
                0xFF000000 | Integer.parseInt(style[2], 16));
            pickerGrid.addView(makeIconOption(
                new BitmapDrawable(getResources(), bmp), style[0], () -> {
                    try {
                        File f = iconFile(pkg);
                        f.getParentFile().mkdirs();
                        try (OutputStream out = new FileOutputStream(f)) {
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                        }
                    } catch (Exception ignored) {
                    }
                    closeIconPicker();
                }));
        }
    }

    private FrameLayout makeIconOption(Drawable iconDrawable, String caption,
                                       Runnable onPick) {
        FrameLayout shell = tileShell(false);
        LinearLayout cell = newTileLayout(false);
        cell.setBackground(getDrawable(R.drawable.tile_bg));
        cell.setOnClickListener(v -> onPick.run());
        cell.setOnFocusChangeListener((v, hasFocus) -> {
            v.setElevation(hasFocus ? dp(12) : 0f);
            v.setBackground(getDrawable(
                hasFocus ? R.drawable.tile_bg_focused : R.drawable.tile_bg));
            float scale = hasFocus ? 1.03f : 1.0f;
            shell.setScaleX(scale);
            shell.setScaleY(scale);
        });
        cell.addView(makeIconView(iconDrawable, 77));
        cell.addView(makeLabelView(caption, 15));
        shell.addView(cell);
        return shell;
    }

    /** A letter icon: the app's initial, white on a diagonal gradient. */
    private Bitmap renderMonogram(String label, int colorA, int colorB) {
        int s = 412;
        Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, s, s, colorA, colorB,
            Shader.TileMode.CLAMP));
        float r = s * 0.22f;
        canvas.drawRoundRect(new RectF(0, 0, s, s), r, r, p);
        p.setShader(null);
        p.setColor(0xF2FFFFFF);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(s * 0.46f);
        String letter = (label == null || label.isEmpty())
            ? "?" : label.substring(0, 1).toUpperCase();
        Paint.FontMetrics fm = p.getFontMetrics();
        float y = s / 2f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(letter, s / 2f, y, p);
        return bmp;
    }

    // ------------------------------------------------------------ move mode

    private void startMove(int index) {
        moveIndex = index;
        moveSnapshot = new ArrayList<>(currentApps);
        populateBar(currentApps, index);
    }

    private void endMove(boolean save) {
        int idx = moveIndex;
        if (save) {
            saveOrder();
        } else if (moveSnapshot != null) {
            currentApps = moveSnapshot;
        }
        moveIndex = -1;
        moveSnapshot = null;
        populateBar(currentApps, idx);
    }

    /** Steer the picked-up tile: swap it with the visible neighbour in the master order. */
    private void moveTile(int delta) {
        List<AppEntry> vis = visibleApps();
        int target = moveIndex + delta;
        if (target < 0 || target >= vis.size()) return;
        int ia = currentApps.indexOf(vis.get(moveIndex));
        int ib = currentApps.indexOf(vis.get(target));
        if (ia < 0 || ib < 0) return;
        Collections.swap(currentApps, ia, ib);
        moveIndex = target;
        populateBar(currentApps, target);
    }

    // -------------------------------------------------------------- app menu

    private void showAppMenu(AppEntry app, int visibleIndex, boolean fromGrid) {
        if (menuOverlay != null) return;
        menuReturnFocus = getCurrentFocus();
        boolean hidden = hiddenPkgs.contains(app.component.getPackageName());

        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x8C04070A);
        overlay.setClickable(true);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(getDrawable(R.drawable.menu_bg));
        card.setPadding(dp(10), dp(12), dp(10), dp(12));
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
            dp(320), FrameLayout.LayoutParams.WRAP_CONTENT);
        cardParams.gravity = Gravity.CENTER;
        card.setLayoutParams(cardParams);

        TextView title = new TextView(this);
        title.setText(app.label);
        title.setTextColor(getColor(R.color.text_primary));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(14), dp(4), dp(14), dp(10));
        card.addView(title);

        List<TextView> items = new ArrayList<>();
        if (fromGrid) {
            items.add(menuItem("Show on home screen", () -> doShow(app)));
        } else {
            items.add(menuItem("Move", () -> {
                closeMenu(false);
                startMove(visibleIndex);
            }));
            items.add(menuItem("Hide from home screen",
                () -> doHide(app, visibleIndex, false)));
        }
        items.add(menuItem("Change icon", () -> {
            closeMenu(false);
            openIconPicker(app, fromGrid);
        }));
        items.add(menuItem("Uninstall", () -> doUninstall(app)));
        for (TextView item : items) card.addView(item);

        overlay.addView(card);
        rootFrame.addView(overlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));
        menuOverlay = overlay;
        if (!items.isEmpty()) {
            TextView first = items.get(0);
            first.post(first::requestFocus);
        }
    }

    private TextView menuItem(String text, Runnable action) {
        TextView item = new TextView(this);
        item.setText(text);
        item.setTextColor(getColor(R.color.text_primary));
        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        item.setPadding(dp(14), dp(12), dp(14), dp(12));
        item.setFocusable(true);
        item.setClickable(true);
        item.setOnClickListener(v -> action.run());
        item.setOnFocusChangeListener((v, hasFocus) ->
            v.setBackground(hasFocus ? getDrawable(R.drawable.tile_bg_focused) : null));
        return item;
    }

    private void closeMenu(boolean restoreFocus) {
        if (menuOverlay != null) {
            rootFrame.removeView(menuOverlay);
            menuOverlay = null;
        }
        if (restoreFocus && menuReturnFocus != null) {
            View t = menuReturnFocus;
            t.post(t::requestFocus);
        }
        menuReturnFocus = null;
    }

    private void doHide(AppEntry app, int visibleIndex, boolean fromGrid) {
        closeMenu(false);
        hiddenPkgs.add(app.component.getPackageName());
        saveHidden();
        populateBar(currentApps, Math.max(0, visibleIndex));
    }

    private void doShow(AppEntry app) {
        closeMenu(false);
        hiddenPkgs.remove(app.component.getPackageName());
        saveHidden();
        populateBar(currentApps, 0);
        if (expanded) {
            populateAllApps();
            focusFirstGridTile();
        }
    }

    private void doUninstall(AppEntry app) {
        closeMenu(false);
        String pkg = app.component.getPackageName();
        boolean systemApp = false;
        try {
            ApplicationInfo info = getPackageManager().getApplicationInfo(pkg, 0);
            systemApp = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception ignored) {
        }
        if (!systemApp) {
            try {
                startActivity(new Intent(Intent.ACTION_DELETE,
                    Uri.parse("package:" + pkg))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (Exception ignored) {
                // Fall through to the app info page.
            }
        }
        // System apps can't be uninstalled outright, and some builds
        // swallow the delete intent for them: land on the app's system
        // page instead, which offers Disable / Uninstall updates.
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- tiles

    private void launch(AppEntry app) {
        Intent intent = new Intent(Intent.ACTION_MAIN)
            .setComponent(app.component)
            .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(intent);
        } catch (Exception e) {
            // Some apps only declare the phone LAUNCHER category.
            startActivity(new Intent(Intent.ACTION_MAIN)
                .setComponent(app.component)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    // Focus language for app tiles (Adarsh, 2026-11-21, glow draft 2):
    // a PROPER glow. The Nov 19 glow was a radial-gradient drawable —
    // geometrically a circle — and read as a faint ring around the
    // icon. This glow is the icon's own artwork, blurred hard and
    // placed behind the icon at twice its size, so the light looks
    // emitted by the icon itself and follows its shape and colours
    // (the tvOS ambient-glow idea). There is no drawn edge anywhere:
    // the falloff is the blur itself. At rest every app icon keeps
    // its small dp(3) elevation shadow; on focus the shadow
    // crossfades out while the glow fades in. One rule, shared by
    // the home bar and the overflow grid. (The Dock-magnification
    // draft of the same morning is preserved in hodor-launcher-mag/.)
    private static final long GLOW_IN_MS = 150;
    private static final long GLOW_OUT_MS = 350;
    private static final float GLOW_ALPHA = 0.95f;

    /** Glow bitmaps are generated at half resolution and stretched
     *  by their ImageView: a blur this heavy has no detail to lose,
     *  and the smaller bitmaps cut generation time, cache memory
     *  and per-frame texture sampling by ~4x (audit, 2026-11-25). */
    private static final float GLOW_RES = 0.5f;

    private final java.util.Map<String, Bitmap> glowCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** Per-icon glow strength, set when the bitmap is generated:
     *  bright artwork blooms softer, dark artwork at full strength,
     *  so every icon's perceived glow lands in the same place. */
    private final java.util.Map<String, Float> glowAlphas =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** Fade a glow view in or out, to the icon's own target alpha. */
    private void fadeGlow(View glow, boolean show) {
        float target = GLOW_ALPHA;
        Object tag = glow.getTag();
        if (tag instanceof Float) target = (Float) tag;
        glow.animate().cancel();
        glow.animate()
            .alpha(show ? target : 0f)
            .setDuration(show ? GLOW_IN_MS : GLOW_OUT_MS)
            .setInterpolator(new DecelerateInterpolator())
            .start();
    }


    /** Crossfade a view's elevation shadow instead of snapping it. */
    private void animateElevation(View v, float to) {
        ValueAnimator anim = ValueAnimator.ofFloat(v.getElevation(), to);
        anim.setDuration(200);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(
            a -> v.setElevation((float) a.getAnimatedValue()));
        anim.start();
    }

    /**
     * The glow bitmap for an icon: its artwork drawn centred in a
     * canvas three times its size, then box-blurred (3 iterations ≈
     * Gaussian) until only bloom is left. The wide canvas and blur
     * let the falloff reach zero well inside the bitmap — at twice
     * the size with a tighter blur the bloom was still bright at
     * the bitmap's edge, so the glow read as a hard rectangle (a
     * "slab", worst on square icons in the grid) instead of light.
     * The icon's average luminance sets its fade-in alpha (see
     * glowAlphas): under a flat alpha a bright solid icon blooms
     * far harder than a dark one. With whiteSilhouette the source
     * is a plain white rounded rect in the icon's shape, for glyph
     * tiles whose art has no body to bloom. Cached per key.
     * Generation is NOT cheap (a few hundred ms of blur work at
     * full size on the TV's cores): bitmaps are made at half
     * resolution (GLOW_RES) and grid glows are pre-generated on a
     * background thread after the app scan (see pregenGridGlows),
     * so the UI thread only ever generates the bar's handful.
     */
    private Bitmap makeGlowBitmap(String key, Drawable src,
            int iconDp, int radiusDp, boolean whiteSilhouette,
            boolean wideBlur) {
        Bitmap cached = glowCache.get(key);
        if (cached != null) return cached;
        int iconPx = Math.max(16, Math.round(dp(iconDp) * GLOW_RES));
        int size = iconPx * 3;
        int off = (size - iconPx) / 2;
        float targetAlpha = GLOW_ALPHA;
        Bitmap bmp = Bitmap.createBitmap(size, size,
            Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        // Grid glows draw their source at 0.78x: the first softening
        // round (wider blur + radial mask) still left a squarish
        // plateau on solid icons like Prime Video, because the
        // blurred square's bright core is the size of the icon
        // itself and the mask held full alpha across it. A smaller
        // source shrinks that core well inside the falloff, so what
        // escapes is only the round skirt (Adarsh, 2026-11-24:
        // "I hover on Amazon, the glow still looks fucked").
        float drawPx = wideBlur ? iconPx * 0.78f : iconPx;
        int doff = Math.round((size - drawPx) / 2f);
        if (whiteSilhouette) {
            targetAlpha = 0.45f;  // white blooms read strong already
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(0xFFFFFFFF);
            float rad = dp(radiusDp) * GLOW_RES * (drawPx / iconPx);
            c.drawRoundRect(new RectF(doff, doff,
                doff + drawPx, doff + drawPx), rad, rad, p);
        } else {
            Bitmap iconBmp = Bitmap.createBitmap(iconPx, iconPx,
                Bitmap.Config.ARGB_8888);
            Canvas ic = new Canvas(iconBmp);
            Drawable d = src;
            if (src.getConstantState() != null) {
                d = src.getConstantState().newDrawable().mutate();
            }
            d.setBounds(0, 0, iconPx, iconPx);
            d.draw(ic);
            // Per-icon glow strength from the artwork's average
            // luminance: TizenTube's solid cyan or Downloader's
            // orange fills the whole tile and blooms far harder
            // than Spotify's dark art under the same alpha, so
            // bright icons fade in softer and dark ones keep full
            // strength — perceived brightness evens out.
            int[] ip = new int[iconPx * iconPx];
            iconBmp.getPixels(ip, 0, iconPx, 0, 0, iconPx, iconPx);
            double wSum = 0, lSum = 0;
            for (int p : ip) {
                int a = (p >> 24) & 0xFF;
                if (a == 0) continue;
                double wgt = a / 255.0;
                lSum += wgt * (0.299 * ((p >> 16) & 0xFF)
                    + 0.587 * ((p >> 8) & 0xFF)
                    + 0.114 * (p & 0xFF));
                wSum += wgt;
            }
            double lum = wSum > 0 ? (lSum / wSum) / 255.0 : 0.3;
            targetAlpha = (float) (GLOW_ALPHA
                * Math.pow(0.30 / Math.max(lum, 0.08), 0.7));
            if (targetAlpha > 1f) targetAlpha = 1f;
            if (targetAlpha < 0.45f) targetAlpha = 0.45f;
            // Brighten as it's laid into the glow canvas: a bloom is
            // light, so it has to be brighter than the artwork —
            // a plain blurred copy of a dark icon just looks dirty.
            ColorMatrix boost = new ColorMatrix(new float[] {
                1.7f, 0, 0, 0, 24,
                0, 1.7f, 0, 0, 24,
                0, 0, 1.7f, 0, 24,
                0, 0, 0, 1, 0 });
            boost.postConcat(new ColorMatrix(new float[] {
                0.213f + 0.787f * 1.35f, 0.715f - 0.715f * 1.35f, 0.072f - 0.072f * 1.35f, 0, 0,
                0.213f - 0.213f * 1.35f, 0.715f + 0.285f * 1.35f, 0.072f - 0.072f * 1.35f, 0, 0,
                0.213f - 0.213f * 1.35f, 0.715f - 0.715f * 1.35f, 0.072f + 0.928f * 1.35f, 0, 0,
                0, 0, 0, 1, 0 }));
            Paint gp = new Paint();
            gp.setColorFilter(new ColorMatrixColorFilter(boost));
            if (wideBlur) {
                c.drawBitmap(iconBmp, null,
                    new RectF(doff, doff, doff + drawPx, doff + drawPx),
                    gp);
            } else {
                c.drawBitmap(iconBmp, off, off, gp);
            }
        }
        if (wideBlur) {
            // Round the source BEFORE blurring — and cut it with
            // a disc SMALLER than the source square. cleanIcon()
            // returns the raw artwork unmasked (the icon view's
            // rounded corners come only from its outline clip),
            // so the glow source is a sharp-cornered square. The
            // old radius (0.72 x drawPx) was almost exactly the
            // square's half-diagonal, so the corners survived the
            // cut nearly intact and the blurred result kept a
            // squarish plateau that read as a hard-edged plate
            // behind the tile, its top edge looking sliced flat
            // (Adarsh's photo, 2026-11-24 23:26; still visible in
            // the fix10 hover crop, 2026-11-25 00:33). A disc of
            // 0.44 x iconPx (vs the square's 0.39 half-width)
            // consumes the corners entirely and bites the edges,
            // leaving a soft disc of artwork colour; the Gaussian
            // blur then keeps every contour round.
            Paint preMask = new Paint(Paint.ANTI_ALIAS_FLAG);
            float pc = size / 2f;
            float pr = iconPx * 0.44f;
            preMask.setShader(new RadialGradient(pc, pc, pr,
                new int[] {0xFFFFFFFF, 0xFFFFFFFF, 0x00000000},
                new float[] {0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            preMask.setXfermode(
                new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
            new Canvas(bmp).drawRect(0, 0, size, size, preMask);
        }
        // Grid tiles blur wider than the bar's: a fully opaque
        // square icon blurred tight keeps a flat bright plateau
        // the size of the icon, and around a small grid tile (with
        // a label right below) that plateau reads as a glowing
        // box. The wider blur melts the plateau below the icon's
        // footprint so only the soft skirt shows.
        boxBlur(bmp, Math.max(8, iconPx / (wideBlur ? 2 : 4)));
        if (wideBlur) {
            // Grid glows get NO core pass, and the radial falloff
            // mask now runs the FULL radius with a long smooth
            // ramp, reaching zero only at the bitmap's edge. The
            // previous mask (zero by 0.55 of the radius) was meant
            // to kill a faint tail the panel could sharpen into a
            // plate edge — but the plate was the square source,
            // fixed by the disc window above; what the tight mask
            // actually did was fence the wide blur into a ~78dp
            // disc whose linear-ramp boundary read as a HARD CUT
            // around the hovered icon (Adarsh, 2026-11-26). The
            // bar glow — the approved look — has no mask at all:
            // the blur dies on its own inside the canvas. So here
            // the mask only shepherds the very outside of the
            // falloff and never draws a boundary of its own.
            Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            float r = size / 2f;
            maskPaint.setShader(new RadialGradient(r, r, r,
                new int[] {0xFFFFFFFF, 0xE6FFFFFF, 0x99FFFFFF,
                    0x00000000},
                new float[] {0f, 0.4f, 0.75f, 1f},
                Shader.TileMode.CLAMP));
            maskPaint.setXfermode(
                new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
            new Canvas(bmp).drawRect(0, 0, size, size, maskPaint);
        } else {
            // A second pass of the bloom over itself at ~47%
            // strength (Adarsh, 2026-11-21: "a bit more intense"
            // — twice, in steps): densifies the core so the glow
            // reads as light, without widening the halo. Bar only;
            // in the grid this is what boxed the glow up.
            Bitmap core = bmp.copy(Bitmap.Config.ARGB_8888, false);
            Paint corePaint = new Paint();
            corePaint.setAlpha(120);
            new Canvas(bmp).drawBitmap(core, 0, 0, corePaint);
        }
        if (wideBlur) {
            // The disc window removes glow energy; hand some
            // back at the view so the grid halo stays clearly
            // visible (peak bitmap alpha is unchanged in shape,
            // this only lifts the fade-in target).
            targetAlpha = Math.min(1f, targetAlpha * 1.25f);
        }
        glowAlphas.put(key, targetAlpha);
        glowCache.put(key, bmp);
        return bmp;
    }

    /** Iterative box blur (3 passes ≈ Gaussian), in place.
     *  Premultiplies first so transparent pixels don't bleed dark
     *  fringes into the bloom. */
    private static void boxBlur(Bitmap bmp, int radius) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        for (int i = 0; i < px.length; i++) {
            int p = px[i], a = (p >> 24) & 0xFF;
            if (a == 0) { px[i] = 0; continue; }
            if (a == 255) continue;
            int r = ((p >> 16) & 0xFF) * a / 255;
            int g = ((p >> 8) & 0xFF) * a / 255;
            int b = (p & 0xFF) * a / 255;
            px[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        int[] tmp = new int[w * h];
        for (int i = 0; i < 3; i++) {
            blurPass(px, tmp, w, h, radius, true);
            blurPass(px, tmp, w, h, radius, false);
        }
        for (int i = 0; i < px.length; i++) {
            int p = px[i], a = (p >> 24) & 0xFF;
            if (a == 0 || a == 255) continue;
            int r = Math.min(255, ((p >> 16) & 0xFF) * 255 / a);
            int g = Math.min(255, ((p >> 8) & 0xFF) * 255 / a);
            int b = Math.min(255, (p & 0xFF) * 255 / a);
            px[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
    }

    private static void blurPass(int[] px, int[] tmp, int w, int h,
            int radius, boolean horizontal) {
        int count = radius * 2 + 1;
        if (horizontal) {
            for (int y = 0; y < h; y++) {
                int base = y * w;
                long a = 0, r = 0, g = 0, b = 0;
                for (int i = -radius; i <= radius; i++) {
                    int p = px[base + clampPx(i, 0, w - 1)];
                    a += (p >> 24) & 0xFF; r += (p >> 16) & 0xFF;
                    g += (p >> 8) & 0xFF; b += p & 0xFF;
                }
                for (int x = 0; x < w; x++) {
                    tmp[base + x] = ((int) (a / count) << 24)
                        | ((int) (r / count) << 16)
                        | ((int) (g / count) << 8) | (int) (b / count);
                    int outP = px[base + clampPx(x - radius, 0, w - 1)];
                    int inP = px[base + clampPx(x + radius + 1, 0, w - 1)];
                    a -= (outP >> 24) & 0xFF; r -= (outP >> 16) & 0xFF;
                    g -= (outP >> 8) & 0xFF; b -= outP & 0xFF;
                    a += (inP >> 24) & 0xFF; r += (inP >> 16) & 0xFF;
                    g += (inP >> 8) & 0xFF; b += inP & 0xFF;
                }
            }
        } else {
            for (int x = 0; x < w; x++) {
                long a = 0, r = 0, g = 0, b = 0;
                for (int i = -radius; i <= radius; i++) {
                    int p = px[clampPx(i, 0, h - 1) * w + x];
                    a += (p >> 24) & 0xFF; r += (p >> 16) & 0xFF;
                    g += (p >> 8) & 0xFF; b += p & 0xFF;
                }
                for (int y = 0; y < h; y++) {
                    tmp[y * w + x] = ((int) (a / count) << 24)
                        | ((int) (r / count) << 16)
                        | ((int) (g / count) << 8) | (int) (b / count);
                    int outP = px[clampPx(y - radius, 0, h - 1) * w + x];
                    int inP = px[clampPx(y + radius + 1, 0, h - 1) * w + x];
                    a -= (outP >> 24) & 0xFF; r -= (outP >> 16) & 0xFF;
                    g -= (outP >> 8) & 0xFF; b -= outP & 0xFF;
                    a += (inP >> 24) & 0xFF; r += (inP >> 16) & 0xFF;
                    g += (inP >> 8) & 0xFF; b += inP & 0xFF;
                }
            }
        }
        System.arraycopy(tmp, 0, px, 0, px.length);
    }

    private static int clampPx(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** The full-bleed outline: today's rounded rect + clip. */
    private void setRoundRectOutline(ImageView icon, float radiusPx) {
        icon.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(),
                    view.getHeight(), radiusPx);
            }
        });
        icon.setClipToOutline(true);
    }

    /**
     * Shape the icon view's elevation outline from its artwork.
     * Android casts elevation shadows from the view's OUTLINE, not
     * from the bitmap's alpha, so the old fixed rounded-rect outline
     * gave every icon a rounded-SQUARE shadow. Full-bleed art hides
     * that; art that floats on transparency exposes it — the TCL
     * User Center icon is a light circle with a person glyph, and it
     * sat on a weird dark square blob (Adarsh, 2026-11-30).
     *
     * The artwork is rasterized small (the same constant-state copy
     * makeGlowBitmap draws) and its alpha sampled: if the corners
     * are transparent while the centre is opaque, the art floats —
     * its opaque bounding box becomes an OVAL outline, and clipping
     * is turned OFF so non-elliptical art is never cut by it (the
     * shadow stays approximate, but it is never a square). If the
     * corners are opaque the art is full-bleed and keeps today's
     * rounded-rect outline + clip exactly. Corner/centre tests use
     * the max alpha over a small patch, not a single pixel: a
     * standard rounded-square icon is transparent at the exact
     * corner point, and a single-pixel centre sample could land in
     * a glyph's hole.
     */
    private void applyIconOutline(ImageView icon, Drawable art,
            float radiusPx) {
        final int n = 96;
        Bitmap bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Drawable d = art;
        if (art.getConstantState() != null) {
            d = art.getConstantState().newDrawable().mutate();
        }
        d.setBounds(0, 0, n, n);
        d.draw(c);
        int[] px = new int[n * n];
        bmp.getPixels(px, 0, n, 0, 0, n, n);
        bmp.recycle();

        // Corner patches: from the 4% inset extending inward ~10%.
        int inset = Math.max(2, Math.round(n * 0.04f));
        int span = Math.max(2, Math.round(n * 0.10f));
        int cornerMax = 0;
        int[][] cornerOrigins = {
            {inset, inset}, {n - inset - span, inset},
            {inset, n - inset - span}, {n - inset - span, n - inset - span}};
        for (int[] o : cornerOrigins) {
            for (int y = o[1]; y < o[1] + span; y++) {
                for (int x = o[0]; x < o[0] + span; x++) {
                    int a = (px[y * n + x] >> 24) & 0xFF;
                    if (a > cornerMax) cornerMax = a;
                }
            }
        }
        int centerMax = 0;
        int ch = Math.max(2, Math.round(n * 0.06f));
        for (int y = n / 2 - ch; y < n / 2 + ch; y++) {
            for (int x = n / 2 - ch; x < n / 2 + ch; x++) {
                int a = (px[y * n + x] >> 24) & 0xFF;
                if (a > centerMax) centerMax = a;
            }
        }
        if (cornerMax >= 32 || centerMax <= 128) {
            // Full-bleed art (or nothing solid at the centre to
            // anchor a shape to): keep today's behaviour exactly.
            setRoundRectOutline(icon, radiusPx);
            return;
        }
        // Floating art: opaque bounding box -> oval outline.
        int minX = n, minY = n, maxX = -1, maxY = -1;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (((px[y * n + x] >> 24) & 0xFF) > 32) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < 0) {  // nothing opaque at all: no shape to follow
            setRoundRectOutline(icon, radiusPx);
            return;
        }
        // cleanIcon art is square and the icon views are square, so
        // the raster maps proportionally onto the view (FIT_CENTER).
        final float fx0 = minX / (float) n, fy0 = minY / (float) n;
        final float fx1 = (maxX + 1) / (float) n,
                    fy1 = (maxY + 1) / (float) n;
        icon.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(
                    Math.round(fx0 * view.getWidth()),
                    Math.round(fy0 * view.getHeight()),
                    Math.round(fx1 * view.getWidth()),
                    Math.round(fy1 * view.getHeight()));
            }
        });
        // No clip: the oval only shapes the shadow. Clipping to it
        // would slice any art that isn't itself an ellipse.
        icon.setClipToOutline(false);
    }

    /**
     * A home-bar tile: the bare app icon, no card, no label — a dock.
     * At rest the icon sits on a small elevation shadow; on focus the
     * shadow crossfades out while the icon's own blurred bloom fades
     * in behind it (see makeGlowBitmap), with a 12% scale lift.
     */
    private FrameLayout makeBarTile(AppEntry app, int index) {
        FrameLayout shell = tileShell(true);

        // The proper glow: the icon's own artwork, blurred into a
        // bloom and laid behind the icon at twice its size.
        Drawable iconArt = cleanIcon(app);
        ImageView glow = new ImageView(this);
        glow.setImageBitmap(makeGlowBitmap(
            app.component.getPackageName(), iconArt, 104, 32, false, false));
        glow.setTag(glowAlphas.get(app.component.getPackageName()));
        glow.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams glowParams =
            new FrameLayout.LayoutParams(dp(312), dp(312));
        glowParams.gravity = Gravity.CENTER;
        glow.setLayoutParams(glowParams);
        glow.setAlpha(0f);
        shell.addView(glow);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(iconArt);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams iconParams =
            new FrameLayout.LayoutParams(dp(104), dp(104));
        iconParams.gravity = Gravity.CENTER;
        icon.setLayoutParams(iconParams);
        icon.setFocusable(true);
        icon.setClickable(true);
        icon.setDefaultFocusHighlightEnabled(false);
        icon.setContentDescription(app.label);
        icon.setOutlineAmbientShadowColor(0xFF000000);
        icon.setOutlineSpotShadowColor(0xFF000000);
        icon.setElevation(dp(3));  // resting shadow
        applyIconOutline(icon, iconArt, dp(32));

        icon.setOnClickListener(v -> {
            if (moveIndex >= 0) {
                // Any press while an icon is picked up drops it where it is.
                endMove(true);
                return;
            }
            launch(app);
        });
        icon.setOnLongClickListener(v -> {
            if (moveIndex < 0) {
                showAppMenu(app, index, false);
            } else if (moveIndex == index) {
                endMove(true);
            }
            return true;
        });
        icon.setOnFocusChangeListener((v, hasFocus) -> {
            boolean moving = index == moveIndex;
            // Scale the icon itself, not the shell: scaling a parent
            // wrapper while the child is elevated slices the shadow
            // with a hard edge.
            float scale = moving ? 1.15f : hasFocus ? 1.12f : 1.0f;
            v.setScaleX(scale);
            v.setScaleY(scale);
            // The resting shadow crossfades out as the glow fades in;
            // while an icon is being carried (move mode) the big carry
            // shadow stays and the glow stays off.
            animateElevation(v, moving ? dp(18) : hasFocus ? 0f : dp(3));
            fadeGlow(glow, hasFocus && !moving);
        });

        shell.addView(icon);
        return shell;
    }

    /** An overflow-grid tile: bare icon + name, no card — the bar's language. */
    private FrameLayout makeTile(AppEntry app) {
        FrameLayout shell = tileShell(false);

        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT));
        // Vertical spacing is budgeted so the focused icon (95dp at
        // 1.08 = 102.6dp, growing 3.8dp above its slot) stays inside
        // the tile: 24dp of headroom on top, funded by trimming the
        // under-icon gap (label margin 8->4) and the under-text
        // padding (10->6). Total tile height is unchanged.
        cell.setPadding(dp(6), dp(24), dp(6), dp(6));
        cell.setFocusable(true);
        cell.setClickable(true);
        // No framework focus highlight: it draws a hard rectangle
        // at the cell's bounds (icon + label) behind the bloom,
        // which read as a grey slab on the focused tile.
        cell.setDefaultFocusHighlightEnabled(false);
        cell.setTag(app);

        cell.setClipChildren(false);
        Drawable iconArt = cleanIcon(app);
        FrameLayout iconWrap = new FrameLayout(this);
        iconWrap.setClipChildren(false);
        iconWrap.setClipToPadding(false);
        iconWrap.setLayoutParams(
            new LinearLayout.LayoutParams(dp(95), dp(95)));

        ImageView glow = new ImageView(this);
        glow.setImageBitmap(makeGlowBitmap(
            app.component.getPackageName() + ":grid", iconArt, 95, 24, false, true));
        glow.setTag(glowAlphas.get(
            app.component.getPackageName() + ":grid"));
        glow.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams gridGlowParams =
            new FrameLayout.LayoutParams(dp(285), dp(285));
        gridGlowParams.gravity = Gravity.CENTER;
        glow.setLayoutParams(gridGlowParams);
        glow.setAlpha(0f);
        iconWrap.addView(glow);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(iconArt);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams gridIconParams =
            new FrameLayout.LayoutParams(dp(95), dp(95));
        gridIconParams.gravity = Gravity.CENTER;
        icon.setLayoutParams(gridIconParams);
        icon.setElevation(dp(3));  // resting shadow, same as the bar
        icon.setOutlineAmbientShadowColor(0xFF000000);
        icon.setOutlineSpotShadowColor(0xFF000000);
        applyIconOutline(icon, iconArt, dp(24));
        iconWrap.addView(icon);
        cell.addView(iconWrap);

        View label = makeLabelView(app.label, 15);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        labelParams.setMargins(0, dp(4), 0, 0);
        label.setLayoutParams(labelParams);
        cell.addView(label);

        cell.setOnClickListener(v -> launch(app));
        cell.setOnLongClickListener(v -> {
            showAppMenu(app, -1, true);
            return true;
        });
        cell.setOnFocusChangeListener((v, hasFocus) -> {
            // Same rule as the bar: the icon's resting shadow
            // crossfades out while its blurred bloom fades in behind
            // it, and reverses on blur.
            fadeGlow(glow, hasFocus);
            animateElevation(icon, hasFocus ? 0f : dp(3));
            // Scale the icon wrap (icon + bloom), not the whole
            // shell: the label stays put, like the bar where only
            // the icon lifts. Scaling the shell pulsed the label
            // with the tile and made the hover read as a block.
            float scale = hasFocus ? 1.08f : 1.0f;
            iconWrap.setScaleX(scale);
            iconWrap.setScaleY(scale);
        });

        shell.addView(cell);
        return shell;
    }

    /**
     * The Settings tile in the overflow grid: the gear glyph + label,
     * styled like the app tiles, but it fires the system Settings
     * intent and has no long-press menu — it isn't an app entry. It
     * replaced the floating corner gear (Adarsh, 2026-11-16), which
     * made room for the weather widget in the top-right corner.
     */
    private FrameLayout makeSettingsTile() {
        FrameLayout shell = tileShell(false);

        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT));
        cell.setPadding(dp(6), dp(24), dp(6), dp(6));
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setDefaultFocusHighlightEnabled(false);

        cell.setClipChildren(false);
        FrameLayout iconWrap = new FrameLayout(this);
        iconWrap.setClipChildren(false);
        iconWrap.setClipToPadding(false);
        iconWrap.setLayoutParams(
            new LinearLayout.LayoutParams(dp(95), dp(95)));

        ImageView glow = new ImageView(this);
        glow.setImageBitmap(makeGlowBitmap("glyph", null, 95, 24, true, true));
        glow.setTag(glowAlphas.get("glyph"));
        glow.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams glyphGlowParams =
            new FrameLayout.LayoutParams(dp(285), dp(285));
        glyphGlowParams.gravity = Gravity.CENTER;
        glow.setLayoutParams(glyphGlowParams);
        glow.setAlpha(0f);
        iconWrap.addView(glow);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getDrawable(R.drawable.ic_settings));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(20), dp(20), dp(20), dp(20));
        FrameLayout.LayoutParams glyphIconParams =
            new FrameLayout.LayoutParams(dp(95), dp(95));
        glyphIconParams.gravity = Gravity.CENTER;
        icon.setLayoutParams(glyphIconParams);
        iconWrap.addView(icon);
        cell.addView(iconWrap);

        View label = makeLabelView("Settings", 15);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        labelParams.setMargins(0, dp(4), 0, 0);
        label.setLayoutParams(labelParams);
        cell.addView(label);

        cell.setOnClickListener(v -> startActivity(
            new Intent(Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        cell.setOnFocusChangeListener((v, hasFocus) -> {
            icon.setImageDrawable(getDrawable(hasFocus
                ? R.drawable.ic_settings_glow : R.drawable.ic_settings));
            fadeGlow(glow, hasFocus);
            float scale = hasFocus ? 1.08f : 1.0f;
            iconWrap.setScaleX(scale);
            iconWrap.setScaleY(scale);
        });

        shell.addView(cell);
        return shell;
    }

    /**
     * The Widgets tile in the overflow grid, next to Settings: opens
     * the Widgets panel, where each widget can be switched on or off
     * (off keeps its spot remembered) and edit mode can be entered
     * to rearrange them.
     */
    private FrameLayout makeWidgetsTile() {
        FrameLayout shell = tileShell(false);

        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT));
        cell.setPadding(dp(6), dp(24), dp(6), dp(6));
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setDefaultFocusHighlightEnabled(false);

        cell.setClipChildren(false);
        FrameLayout iconWrap = new FrameLayout(this);
        iconWrap.setClipChildren(false);
        iconWrap.setClipToPadding(false);
        iconWrap.setLayoutParams(
            new LinearLayout.LayoutParams(dp(95), dp(95)));

        ImageView glow = new ImageView(this);
        glow.setImageBitmap(makeGlowBitmap("glyph", null, 95, 24, true, true));
        glow.setTag(glowAlphas.get("glyph"));
        glow.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams glyphGlowParams =
            new FrameLayout.LayoutParams(dp(285), dp(285));
        glyphGlowParams.gravity = Gravity.CENTER;
        glow.setLayoutParams(glyphGlowParams);
        glow.setAlpha(0f);
        iconWrap.addView(glow);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getDrawable(R.drawable.ic_widgets));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(20), dp(20), dp(20), dp(20));
        FrameLayout.LayoutParams glyphIconParams =
            new FrameLayout.LayoutParams(dp(95), dp(95));
        glyphIconParams.gravity = Gravity.CENTER;
        icon.setLayoutParams(glyphIconParams);
        iconWrap.addView(icon);
        cell.addView(iconWrap);

        View label = makeLabelView("Widgets", 15);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        labelParams.setMargins(0, dp(4), 0, 0);
        label.setLayoutParams(labelParams);
        cell.addView(label);

        cell.setOnClickListener(v -> {
            setExpanded(false);
            openWidgetPanel();
        });
        cell.setOnFocusChangeListener((v, hasFocus) -> {
            icon.setImageDrawable(getDrawable(hasFocus
                ? R.drawable.ic_widgets_glow : R.drawable.ic_widgets));
            fadeGlow(glow, hasFocus);
            float scale = hasFocus ? 1.08f : 1.0f;
            iconWrap.setScaleX(scale);
            iconWrap.setScaleY(scale);
        });

        shell.addView(cell);
        return shell;
    }

    /** Open the Widgets panel (enable/disable + rearrange entry). */
    private void openWidgetPanel() {
        if (widgetPanel != null || widgetHost == null) return;
        widgetPanel = new WidgetPanel(this, widgetHost, () -> {
            closeWidgetPanel();
            widgetHost.post(() -> widgetHost.enterEditMode());
        });
        rootFrame.addView(widgetPanel, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT));
        widgetPanel.post(widgetPanel::focusFirstRow);
    }

    private void closeWidgetPanel() {
        if (widgetPanel == null) return;
        rootFrame.removeView(widgetPanel);
        widgetPanel = null;
        focusBarFirstTile();
    }

    /** After widget edit mode ends: d-pad focus back on the bar. */
    private void focusBarFirstTile() {
        View target = findFocusable(bar);
        if (target != null) target.post(target::requestFocus);
    }

    private static View findFocusable(View v) {
        if (v == null) return null;
        if (v.isFocusable() && v.getVisibility() == View.VISIBLE) return v;
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findFocusable(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * A tile's outer shell: just a wrapper so focus scale grows the tile
     * around its centre without disturbing the row's layout. The focus
     * shadow is native elevation on the tile itself — an earlier build
     * used a separate shadow view behind the tile, but a MATCH_PARENT
     * child inflates the shell's measured height (and only while visible,
     * i.e. only for the focused tile), which made the focused tile float
     * above the row and the whole bar ride high. Elevation shadows are
     * drawn by the render thread and never affect measurement.
     */
    private FrameLayout tileShell(boolean inBar) {
        FrameLayout shell = new FrameLayout(this);
        shell.setClipChildren(false);
        shell.setClipToPadding(false);

        if (inBar) {
            // Exactly six slots fit the screen: each shell is one slot
            // wide (content width / 6) with the icon centred in it, so
            // the first six fill the screen evenly and the rest scroll.
            int slotPx = (getResources().getDisplayMetrics().widthPixels
                - dp(56)) / 6;
            // Height is FIXED, never WRAP_CONTENT: the tile's glow
            // child is 312dp tall, and a wrap-height shell measured
            // itself against the glow, tripling the bar row's height
            // and leaving the icons floating in the middle of it
            // (Adarsh, 2026-11-24: "floating in the middle, looks
            // stupid"). The glow overflows the shell visually
            // (clipChildren is off) without sizing it.
            // The fixed height is the headroom budget, not the icon
            // size: the shell is 128dp and the icon 104dp, so the
            // focus scale (1.12 -> 116.5dp) keeps 5.8dp of headroom
            // inside the box and the move-mode scale (1.15 ->
            // 119.6dp) keeps 4.2dp. The old geometry (112dp icon in
            // a 112dp shell) poked the scaled icon 6.7dp above and
            // below the box on hover. The row's total height is
            // unchanged: 128dp shell + 0 margins = the old 112 + 8
            // + 8.
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                slotPx, dp(128));
            params.setMargins(0, 0, 0, 0);
            shell.setLayoutParams(params);
        } else {
            GridLayout.LayoutParams params = new GridLayout.LayoutParams();
            params.width = 0;
            params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            params.setMargins(dp(8), dp(8), dp(8), dp(8));
            shell.setLayoutParams(params);
        }
        return shell;
    }

    private LinearLayout newTileLayout(boolean inBar) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setFocusable(true);
        tile.setClickable(true);
        // The elevation shadow follows this rounded outline (24dp corners,
        // matching the tile backgrounds).
        float corner = dp(24);
        tile.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), corner);
            }
        });
        if (inBar) {
            tile.setPadding(dp(12), dp(16), dp(12), dp(12));
            tile.setLayoutParams(new FrameLayout.LayoutParams(dp(148), dp(152)));
        } else {
            tile.setPadding(dp(12), dp(18), dp(12), dp(14));
            tile.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        }
        return tile;
    }

    private View makeIconView(Drawable icon, int sizeDp) {
        ImageView image = new ImageView(this);
        image.setImageDrawable(icon);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        // Round the icon itself (Apple-style squircle clip, ~22% radius).
        float radius = dp(Math.round(sizeDp * 0.22f));
        image.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        image.setClipToOutline(true);
        return image;
    }

    private View makeLabelView(String label, int sizeSp) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextColor(getColor(R.color.text_primary));
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        text.setGravity(Gravity.CENTER);
        text.setMaxLines(1);
        text.setEllipsize(TextUtils.TruncateAt.END);
        text.setPadding(0, dp(10), 0, 0);
        text.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        return text;
    }
}
