package com.hodor.launcher.widgets;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Weather widget — a self-contained bundle. It queries Open-Meteo
 * itself (no API key), on its own thread, every 30 minutes while the
 * launcher is in the foreground, and renders a frosted card: a
 * pictogram and big temperature, place / condition / feels-like,
 * then three forecast columns. On any fetch failure it simply
 * keeps the last good data on screen.
 *
 * Design (2026-11-16): anchored in the top-right corner itself
 * (the settings gear that used to sit there is now a tile in the
 * overflow section), balancing the clock across the top of the
 * screen. The content follows the iOS Weather widget's clarity
 * (the reference, 2026-11-16): filled white pictograms drawn
 * on canvas instead of unicode glyphs, the condition in a bold
 * sans sentence case, and a Feels-like line. Temperature and
 * place stay Bebas Neue — the launcher's own face — so the card
 * still reads as part of the launcher. The frost is real: the
 * card's background is a blurred, tinted snapshot of the live
 * background video behind it, refreshed ~7 times a second so the
 * scene keeps flowing behind the glass, edges
 * feathered so the card melts into the scene while staying
 * clearly present.
 *
 * Occupies 2x1 cells (446x100dp).
 */
public class WeatherWidget extends Widget {

    // ---- widget configuration -------------------------------------
    // Location comes from the TV itself: IP-geolocated (no key,
    // HTTPS), cached for a day, last-known kept on failure. Nothing
    // is hardcoded to a place — the same build works wherever the
    // TV lives.
    private static final long REFRESH_MS = 30 * 60 * 1000L;
    private static final long GEO_CACHE_MS = 24 * 60 * 60 * 1000L;
    private static final String GEO_PREFS = "weather-location";
    private static final String[] GEO_URLS = {
        "https://ipwho.is/",
        "https://ipapi.co/json/",
    };

    /** A resolved place: label + coordinates + IANA timezone. */
    private static final class Place {
        final String city;
        final double lat, lon;
        final String tz;
        Place(String city, double lat, double lon, String tz) {
            this.city = city;
            this.lat = lat;
            this.lon = lon;
            this.tz = tz;
        }
    }

    private volatile Place place;

    // ---- palette ----------------------------------------------------
    private static final int TEXT = Color.rgb(255, 255, 255);
    private static final int TEXT_DIM = Color.rgb(205, 212, 226);
    private static final int TEXT_FAINT = Color.rgb(160, 170, 190);
    /** The frost tint: a faint dark veil over the blurred scene. */
    private static final int TINT = Color.argb(26, 15, 21, 38);

    private final Typeface bebas;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler worker;
    private boolean running;

    private WeatherIcon iconView;
    private TextView tempView, placeView, condView, hiloView;
    private final TextView[] dayViews = new TextView[3];
    private final WeatherIcon[] dayIcons = new WeatherIcon[3];
    private final TextView[] rangeViews = new TextView[3];

    public WeatherWidget(Context ctx) {
        super(ctx);
        bebas = Typeface.createFromAsset(ctx.getAssets(), "fonts/bebas-neue.ttf");
        place = loadCachedPlace();
    }

    @Override long frostIntervalMs() { return 150L; }
    @Override public String id() { return "weather"; }
    @Override public String description() { return "Local forecast"; }
    @Override public int colSpan() { return 2; }
    @Override public int rowSpan() { return 1; }
    @Override public int anchor() { return ANCHOR_TOP_RIGHT; }

    // The drawn card frames the clock block's measured glyph
    // extent (TV frame, 2026-11-16: time glyphs 40.5dp, date
    // glyphs end 133dp) with ~4dp of air on each side, so the two
    // header blocks read as one uniform band. (An exact-extent
    // 93dp card read as shorter than the clock — the frost's
    // feathered edge eats ~2dp of visible body per side.)
    // Placement stays cell-based. Re-measure if the clock's
    // type sizes change.
    @Override public int topInsetDp() { return 8; }
    @Override public int heightDp() { return 101; }

    // ---- view ------------------------------------------------------

    @Override
    protected View buildView() {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(18), dp(8), dp(18), dp(8));
        // Flat tint until the first frost snapshot lands.
        GradientDrawable flat = new GradientDrawable();
        flat.setColor(TINT);
        flat.setCornerRadius(dp(22));
        card.setBackground(flat);

        iconView = new WeatherIcon(ctx);
        iconView.setLayoutParams(new LinearLayout.LayoutParams(dp(54), dp(54)));
        card.addView(iconView);

        tempView = text("––°", 59, bebas, TEXT);
        LinearLayout.LayoutParams tempLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tempLp.setMargins(dp(6), 0, 0, 0);
        tempView.setLayoutParams(tempLp);
        card.addView(tempView);

        LinearLayout stack = new LinearLayout(ctx);
        stack.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams stackLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stackLp.setMargins(dp(16), 0, 0, 0);
        stack.setLayoutParams(stackLp);
        placeView = text(place != null
            ? place.city.toUpperCase(Locale.US) : "LOCATING", 18, bebas, TEXT);
        placeView.setLetterSpacing(0.06f);
        condView = text(" ", 15, Typeface.SANS_SERIF, TEXT);
        condView.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        hiloView = text(" ", 11, Typeface.SANS_SERIF, TEXT_DIM);
        stack.addView(placeView);
        stack.addView(condView);
        stack.addView(hiloView);
        card.addView(stack);

        View spacer = new View(ctx);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        card.addView(spacer);

        for (int i = 0; i < 3; i++) {
            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                dp(52), LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) colLp.setMargins(dp(10), 0, 0, 0);
            col.setLayoutParams(colLp);
            dayViews[i] = text(" ", 13, bebas, TEXT_DIM);
            dayViews[i].setGravity(Gravity.CENTER);
            dayViews[i].setLetterSpacing(0.06f);
            dayIcons[i] = new WeatherIcon(ctx);
            dayIcons[i].setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(24)));
            rangeViews[i] = text(" ", 13, bebas, TEXT_FAINT);
            rangeViews[i].setGravity(Gravity.CENTER);
            rangeViews[i].setLetterSpacing(0.06f);
            col.addView(dayViews[i]);
            col.addView(dayIcons[i]);
            col.addView(rangeViews[i]);
            card.addView(col);
        }
        return card;
    }

    private TextView text(String s, int sp, Typeface face, int color) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTypeface(face);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---- lifecycle / fetching --------------------------------------

    @Override
    public void onStart() {
        if (thread == null) {
            thread = new HandlerThread("weather-widget");
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        running = true;
        worker.post(fetchLoop);
    }

    @Override
    public void onStop() {
        running = false;
        if (worker != null) worker.removeCallbacksAndMessages(null);
    }

    private final Runnable fetchLoop = new Runnable() {
        @Override public void run() {
            if (!running) return;
            fetchOnce();
            if (worker != null) worker.postDelayed(this, REFRESH_MS);
        }
    };

    private Place loadCachedPlace() {
        try {
            SharedPreferences p = ctx.getSharedPreferences(GEO_PREFS, Context.MODE_PRIVATE);
            String city = p.getString("city", null);
            if (city == null || city.isEmpty() || !p.contains("lat")) return null;
            return new Place(city,
                Double.longBitsToDouble(p.getLong("lat", 0L)),
                Double.longBitsToDouble(p.getLong("lon", 0L)),
                p.getString("tz", null));
        } catch (Exception e) {
            return null;
        }
    }

    private boolean geoCacheFresh() {
        try {
            long at = ctx.getSharedPreferences(GEO_PREFS, Context.MODE_PRIVATE)
                .getLong("at", 0L);
            return at > 0 && System.currentTimeMillis() - at < GEO_CACHE_MS;
        } catch (Exception e) {
            return false;
        }
    }

    private void savePlace(Place pl) {
        try {
            ctx.getSharedPreferences(GEO_PREFS, Context.MODE_PRIVATE).edit()
                .putString("city", pl.city)
                .putLong("lat", Double.doubleToLongBits(pl.lat))
                .putLong("lon", Double.doubleToLongBits(pl.lon))
                .putString("tz", pl.tz)
                .putLong("at", System.currentTimeMillis())
                .apply();
        } catch (Exception ignored) {
        }
    }

    private static String fetchJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "OpenLaunchTV weather widget");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    /** IP-geolocate the TV. Null on any failure (caller keeps last known). */
    private Place geolocate() {
        for (String url : GEO_URLS) {
            try {
                JSONObject o = new JSONObject(fetchJson(url));
                if (o.optBoolean("error", false)) continue;
                if (o.has("success") && !o.optBoolean("success", false)) continue;
                String city = o.optString("city", "");
                if (city.isEmpty() || !o.has("latitude") || !o.has("longitude")) continue;
                String tz = null;
                Object tzObj = o.opt("timezone");
                if (tzObj instanceof JSONObject) {
                    tz = ((JSONObject) tzObj).optString("id", null);
                } else if (tzObj instanceof String) {
                    tz = (String) tzObj;
                }
                return new Place(city, o.getDouble("latitude"),
                    o.getDouble("longitude"), tz);
            } catch (Exception ignored) {
                // Try the next provider.
            }
        }
        return null;
    }

    private void fetchOnce() {
        try {
            if (place == null || !geoCacheFresh()) {
                Place found = geolocate();
                if (found != null) {
                    place = found;
                    savePlace(found);
                }
            }
            Place pl = place;
            if (pl == null) return; // No location yet; retry next cycle.
            String tzParam = (pl.tz != null && !pl.tz.isEmpty())
                ? URLEncoder.encode(pl.tz, "UTF-8") : "auto";
            String api = "https://api.open-meteo.com/v1/forecast?latitude=" + pl.lat
                + "&longitude=" + pl.lon
                + "&current=temperature_2m,apparent_temperature,weather_code"
                + "&daily=temperature_2m_max,temperature_2m_min,weather_code"
                + "&forecast_days=3&timezone=" + tzParam;
            JSONObject root = new JSONObject(fetchJson(api));
            JSONObject cur = root.getJSONObject("current");
            JSONObject daily = root.getJSONObject("daily");
            JSONArray dates = daily.getJSONArray("time");
            JSONArray max = daily.getJSONArray("temperature_2m_max");
            JSONArray min = daily.getJSONArray("temperature_2m_min");
            JSONArray codes = daily.getJSONArray("weather_code");
            final int temp = (int) Math.round(cur.getDouble("temperature_2m"));
            final int feels = (int) Math.round(cur.getDouble("apparent_temperature"));
            final int code = cur.getInt("weather_code");
            final String[] days = new String[3];
            final int[] his = new int[3], los = new int[3], dayCodes = new int[3];
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            SimpleDateFormat out = new SimpleDateFormat("EEE", Locale.US);
            for (int i = 0; i < 3; i++) {
                Date d = in.parse(dates.getString(i));
                days[i] = out.format(d).toUpperCase(Locale.US);
                his[i] = (int) Math.round(max.getDouble(i));
                los[i] = (int) Math.round(min.getDouble(i));
                dayCodes[i] = codes.getInt(i);
            }
            main.post(() -> {
                placeView.setText(pl.city.toUpperCase(Locale.US));
                iconView.setCode(code);
                tempView.setText(temp + "°");
                condView.setText(sentence(condition(code)));
                hiloView.setText("Feels " + feels + "° · H:" + his[0] + "° L:" + los[0] + "°");
                for (int i = 0; i < 3; i++) {
                    dayViews[i].setText(days[i]);
                    dayIcons[i].setCode(dayCodes[i]);
                    rangeViews[i].setText(his[i] + "° " + los[i] + "°");
                }
            });
        } catch (Exception ignored) {
            // Keep the last good data on screen.
        }
    }

    // ---- WMO weather-code mapping -----------------------------------

    private static String condition(int code) {
        switch (code) {
            case 0: return "Clear";
            case 1: return "Mainly Clear";
            case 2: return "Partly Cloudy";
            case 3: return "Overcast";
            case 45: case 48: return "Fog";
            case 51: case 53: case 55: return "Drizzle";
            case 56: case 57: return "Freezing Drizzle";
            case 61: case 63: case 65: return "Rain";
            case 66: case 67: return "Freezing Rain";
            case 71: case 73: case 75: case 77: return "Snow";
            case 80: case 81: case 82: return "Rain Showers";
            case 85: case 86: return "Snow Showers";
            case 95: return "Thunderstorm";
            case 96: case 99: return "Thunderstorm, Hail";
            default: return " ";
        }
    }

    /** "Mainly Clear" -> "Mainly clear" (iOS-widget sentence case). */
    private static String sentence(String s) {
        if (s == null || s.length() < 2) return s;
        return s.substring(0, 1) + s.substring(1).toLowerCase(Locale.US);
    }

    /**
     * Filled white weather pictogram, drawn on canvas — the iOS
     * Weather widget's icon language (sun, cloud, rain, snow,
     * thunder, fog) instead of unicode glyphs, which rendered thin
     * and inconsistent at TV distance. Same shapes as the preview
     * harness's draw_icon.
     */
    static class WeatherIcon extends View {
        private int code = -1;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);

        WeatherIcon(Context ctx) {
            super(ctx);
            fill.setColor(Color.WHITE);
            fill.setStyle(Paint.Style.FILL);
            stroke.setColor(Color.WHITE);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
        }

        void setCode(int c) {
            if (c != code) {
                code = c;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (code < 0) return;
            float s = Math.min(getWidth(), getHeight());
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            switch (code) {
                case 0:
                    sun(canvas, cx, cy, s * 0.30f);
                    break;
                case 1: case 2:
                    sun(canvas, cx - s * 0.20f, cy - s * 0.20f, s * 0.20f);
                    cloud(canvas, cx + s * 0.06f, cy + s * 0.14f, s * 0.78f);
                    break;
                case 45: case 48:
                    cloud(canvas, cx, cy - s * 0.12f, s * 0.92f);
                    stroke.setStrokeWidth(Math.max(2f, s * 0.07f));
                    canvas.drawLine(cx - s * 0.30f, cy + s * 0.30f,
                        cx + s * 0.30f, cy + s * 0.30f, stroke);
                    canvas.drawLine(cx - s * 0.30f, cy + s * 0.46f,
                        cx + s * 0.30f, cy + s * 0.46f, stroke);
                    break;
                case 71: case 73: case 75: case 77: case 85: case 86:
                    cloud(canvas, cx, cy - s * 0.16f, s * 0.92f);
                    for (float dx : new float[]{-0.24f, 0f, 0.24f}) {
                        canvas.drawCircle(cx + s * dx, cy + s * 0.36f, s * 0.055f, fill);
                    }
                    break;
                case 95: case 96: case 99: {
                    cloud(canvas, cx, cy - s * 0.18f, s * 0.92f);
                    float bx = cx + s * 0.02f, by = cy + s * 0.16f;
                    android.graphics.Path bolt = new android.graphics.Path();
                    bolt.moveTo(bx + s * 0.10f, by);
                    bolt.lineTo(bx - s * 0.12f, by + s * 0.30f);
                    bolt.lineTo(bx - s * 0.01f, by + s * 0.30f);
                    bolt.lineTo(bx - s * 0.10f, by + s * 0.52f);
                    bolt.lineTo(bx + s * 0.14f, by + s * 0.20f);
                    bolt.lineTo(bx + s * 0.03f, by + s * 0.20f);
                    bolt.close();
                    canvas.drawPath(bolt, fill);
                    break;
                }
                case 51: case 53: case 55: case 56: case 57:
                case 61: case 63: case 65: case 66: case 67:
                case 80: case 81: case 82:
                    cloud(canvas, cx, cy - s * 0.16f, s * 0.92f);
                    stroke.setStrokeWidth(Math.max(2f, s * 0.075f));
                    for (float dx : new float[]{-0.24f, 0f, 0.24f}) {
                        canvas.drawLine(cx + s * dx + s * 0.05f, cy + s * 0.26f,
                            cx + s * dx - s * 0.03f, cy + s * 0.46f, stroke);
                    }
                    break;
                default:
                    cloud(canvas, cx, cy, s * 0.98f);
            }
        }

        private void sun(Canvas canvas, float cx, float cy, float r) {
            stroke.setStrokeWidth(Math.max(2f, r * 0.34f));
            for (int k = 0; k < 8; k++) {
                double a = Math.toRadians(k * 45);
                canvas.drawLine(
                    cx + (float) Math.cos(a) * r * 1.3f, cy + (float) Math.sin(a) * r * 1.3f,
                    cx + (float) Math.cos(a) * r * 1.78f, cy + (float) Math.sin(a) * r * 1.78f,
                    stroke);
            }
            canvas.drawCircle(cx, cy, r, fill);
        }

        private void cloud(Canvas canvas, float cx, float cy, float w) {
            float h = w * 0.62f;
            canvas.drawCircle(cx - w * 0.12f, cy - h * 0.16f, w * 0.20f, fill);
            canvas.drawCircle(cx + w * 0.19f, cy - h * 0.30f, w * 0.24f, fill);
            RectF base = new RectF(cx - w * 0.5f, cy - h * 0.10f,
                cx + w * 0.5f, cy + h * 0.42f);
            canvas.drawRoundRect(base, h * 0.30f, h * 0.30f, fill);
        }
    }
}
