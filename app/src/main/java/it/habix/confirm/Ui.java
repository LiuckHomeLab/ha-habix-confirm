package it.habix.confirm;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Design system Habix condiviso dalle nuove schermate (mini finestra
 * spesa, esecuzione shortcut, configurazione widget): stessa palette
 * di MainActivity, base neutra e gradiente sobrio solo sul primario.
 */
final class Ui {

    static final int BG = Color.parseColor("#101112");
    static final int CARD = Color.parseColor("#1B1C1E");
    static final int TILE = Color.parseColor("#232527");
    static final int INPUT = Color.parseColor("#141516");
    static final int BORDER = Color.parseColor("#17FFFFFF");
    static final int TEXT = Color.parseColor("#F5F5F5");
    static final int MUTED = Color.parseColor("#A8ADB3");
    static final int FAINT = Color.parseColor("#7D838A");
    static final int WARN = Color.parseColor("#FBBF24");
    static final int INFO = Color.parseColor("#6FA8BB");
    static final int GREEN = Color.parseColor("#34D399");
    static final int RED = Color.parseColor("#F87171");
    private static final int GRAD_PETROL = Color.parseColor("#1F4E5F");
    private static final int GRAD_BLUE = Color.parseColor("#2F4F74");
    private static final int GRAD_VIOLET = Color.parseColor("#4B3F6E");

    private Ui() {
    }

    static int dp(Context ctx, int value) {
        return Math.round(value
                * ctx.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable rounded(Context ctx, int bg, int radiusDp,
                                    int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(ctx, radiusDp));
        if (strokeColor != 0) {
            d.setStroke(Math.max(1, dp(ctx, 1)), strokeColor);
        }
        return d;
    }

    static GradientDrawable gradient(Context ctx, int radiusDp) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{GRAD_PETROL, GRAD_BLUE, GRAD_VIOLET});
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    static TextView text(Context ctx, String value, int sizeSp,
                         int color, boolean bold) {
        TextView v = new TextView(ctx);
        v.setText(value);
        v.setTextSize(sizeSp);
        v.setTextColor(color);
        if (bold) {
            v.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return v;
    }

    static TextView sectionLabel(Context ctx, String value) {
        TextView v = text(ctx, value.toUpperCase(), 12, MUTED, true);
        v.setLetterSpacing(0.12f);
        return v;
    }

    static Button primaryButton(Context ctx, String label) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(gradient(ctx, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 54));
        lp.setMargins(0, dp(ctx, 16), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    static Button ghostButton(Context ctx, String label, int fg) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(fg);
        b.setBackground(rounded(ctx, TILE, 14, BORDER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 48));
        lp.setMargins(0, dp(ctx, 10), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    /** Icona drawable per uno shortcut, dal campo icon del backend
     *  (nome libero, es. "mdi:home-night"): parola chiave -> vettore
     *  di suite; sconosciuta -> gesto/pulsante generico. */
    static int shortcutIcon(String icon) {
        String s = icon == null ? "" : icon.toLowerCase();
        if (s.contains("cart") || s.contains("spesa")
                || s.contains("basket")) {
            return R.drawable.ic_cart;
        }
        if (s.contains("moon") || s.contains("night")
                || s.contains("notte") || s.contains("bed")
                || s.contains("sleep")) {
            return R.drawable.ic_moon;
        }
        if (s.contains("film") || s.contains("movie")
                || s.contains("tv") || s.contains("cinema")) {
            return R.drawable.ic_film;
        }
        if (s.contains("door") || s.contains("exit")
                || s.contains("esci") || s.contains("logout")) {
            return R.drawable.ic_exit;
        }
        if (s.contains("lock") || s.contains("alarm")
                || s.contains("shield") || s.contains("allarme")) {
            return R.drawable.ic_lock;
        }
        if (s.contains("light") || s.contains("bulb")
                || s.contains("luce") || s.contains("lamp")) {
            return R.drawable.ic_light;
        }
        if (s.contains("home") || s.contains("casa")
                || s.contains("house")) {
            return R.drawable.ic_home;
        }
        if (s.contains("grid")) {
            return R.drawable.ic_grid;
        }
        return R.drawable.ic_shortcut;
    }
}
