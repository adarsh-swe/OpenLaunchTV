package com.hodor.launcher.widgets;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Clock widget — one grid cell (218x100dp), movable and removable
 * like every other widget. The look (variant A, picked by Adarsh
 * 2026-11-17 over the split-flap tiles): big bare text — the time
 * oversized in Bebas with AM/PM small at its baseline, the date
 * underneath in letterspaced bold sans caps. No card, no tiles.
 * Ticks every 15 seconds while the launcher is in the foreground.
 */
public class ClockWidget extends Widget {

    private final Typeface bebas;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView timeView;
    private TextView dateView;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            update();
            handler.postDelayed(this, 15_000);
        }
    };

    public ClockWidget(Context ctx) {
        super(ctx);
        bebas = Typeface.createFromAsset(ctx.getAssets(), "fonts/bebas-neue.ttf");
    }

    @Override public String id() { return "clock"; }
    @Override public String description() { return "Time and date"; }
    @Override public int colSpan() { return 1; }
    @Override public int rowSpan() { return 1; }
    // Default home: A1, the top-left cell it has always lived in.
    @Override public int defaultCol() { return 0; }
    @Override public int defaultRow() { return 0; }

    @Override
    protected View buildView() {
        LinearLayout block = new LinearLayout(ctx);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(dp(3), dp(1), dp(3), dp(1));
        block.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));

        // Row height must fit the text's layout height: with font
        // padding off, Bebas lays out at ~1.0em, so an 86sp time in
        // the old 64dp row was centred into a too-short box and
        // Android clipped the glyph tops and bottoms — the digits
        // rendered sliced (Adarsh, 2026-11-24: "the clock is
        // fucked"). 74sp in an 82dp row fits whole, and time +
        // date still fit the 100dp cell.
        LinearLayout timeRow = new LinearLayout(ctx);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setGravity(Gravity.CENTER_VERTICAL);
        timeRow.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(82)));
        block.addView(timeRow);

        // Time and AM/PM are ONE TextView: the AM/PM is a
        // relative-size span on the same baseline, so it sits on
        // the digits' baseline exactly (Adarsh, 2026-11-24 23:23:
        // the vertically-centred PM "is floating" — align it to
        // the bottom). A separate PM view can only centre or
        // bottom-align its box, never the baseline. Letter
        // spacing stays small: at 0.14 the widest time ("11:19",
        // five glyphs) plus AM/PM overflowed the 218dp cell and
        // the PM was clipped off the right edge (verified on TV,
        // 2026-11-24 23:20).
        timeView = new TextView(ctx);
        timeView.setTextColor(Color.WHITE);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 74);
        timeView.setTypeface(bebas);
        timeView.setIncludeFontPadding(false);
        timeView.setSingleLine(true);
        timeView.setGravity(Gravity.CENTER_VERTICAL);
        timeView.setLetterSpacing(0.05f);
        timeView.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.MATCH_PARENT));
        timeRow.addView(timeView);

        dateView = new TextView(ctx);
        dateView.setTextColor(Color.rgb(205, 212, 226));
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dateView.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        dateView.setLetterSpacing(0.18f);
        dateView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        dLp.setMargins(dp(2), dp(1), 0, 0);
        dateView.setLayoutParams(dLp);
        block.addView(dateView);

        update();
        return block;
    }

    private void update() {
        if (timeView == null) return;
        Date now = new Date();
        String time = new SimpleDateFormat("h:mm", Locale.US).format(now);
        String amPm = new SimpleDateFormat("a", Locale.US).format(now);
        // AM/PM at ~24sp (0.33x of 74sp), slightly dimmer, sharing
        // the digits' baseline; the separating space is inside the
        // span so it shrinks with the AM/PM.
        SpannableString ss = new SpannableString(time + " " + amPm);
        ss.setSpan(new RelativeSizeSpan(0.33f), time.length(), ss.length(),
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(Color.argb(210, 255, 255, 255)),
            time.length(), ss.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        timeView.setText(ss);
        dateView.setText(new SimpleDateFormat("EEEE, MMMM d", Locale.US)
            .format(now).toUpperCase(Locale.US));
    }

    @Override
    public void onStart() {
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override
    public void onStop() {
        handler.removeCallbacks(tick);
    }
}
