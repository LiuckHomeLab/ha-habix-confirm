package it.habix.confirm;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Widget Habix: lista spesa, shortcut singolo, griglia shortcut.
 *
 * I dati arrivano dal bootstrap di Habix Shortcuts e restano in cache
 * nelle prefs "habix_confirm": offline il widget mostra gli ultimi
 * dati con l'indicazione che non sono aggiornati. Senza abbinamento
 * o senza backend lo dice onestamente, senza crash.
 *
 * Aggiornamenti: periodico 30 minuti (updatePeriodMillis), tocco sul
 * titolo del widget, avvio app, dopo inserimento spesa/esecuzione.
 */
final class Widgets {

    static final String ACTION_REFRESH =
            "it.habix.confirm.WIDGET_REFRESH";

    private static final String KEY_BOOTSTRAP = "shortcuts_bootstrap";
    private static final String KEY_BOOTSTRAP_AT =
            "shortcuts_bootstrap_at";
    /** "" ok, "unavailable" backend assente, "stale" rete/altro. */
    private static final String KEY_BOOTSTRAP_ERROR =
            "shortcuts_bootstrap_error";
    private static final String KEY_SINGLE = "widget_shortcut_";
    private static final String KEY_GRID = "widget_grid_";

    private Widgets() {
    }

    // ------------------------------------------------------------ cache

    static void storeBootstrap(Context ctx, JSONObject bootstrap) {
        HabixApi.prefs(ctx).edit()
                .putString(KEY_BOOTSTRAP, bootstrap.toString())
                .putLong(KEY_BOOTSTRAP_AT, System.currentTimeMillis())
                .putString(KEY_BOOTSTRAP_ERROR, "")
                .apply();
    }

    static JSONObject cachedBootstrap(Context ctx) {
        String raw = HabixApi.prefs(ctx).getString(KEY_BOOTSTRAP, null);
        if (raw == null) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /** Nota di stato per widget/pannello: vuota se tutto aggiornato. */
    static String statusNote(Context ctx) {
        if (!HabixApi.isPaired(ctx)) {
            return "Apri Habix Home e abbina il telefono.";
        }
        String error = HabixApi.prefs(ctx)
                .getString(KEY_BOOTSTRAP_ERROR, "");
        if ("unavailable".equals(error)) {
            return "Habix Shortcuts non disponibile in Home Assistant.";
        }
        if ("stale".equals(error)) {
            long at = HabixApi.prefs(ctx).getLong(KEY_BOOTSTRAP_AT, 0);
            if (at > 0) {
                String when = new SimpleDateFormat("HH:mm",
                        Locale.ITALIAN).format(new Date(at));
                return "Non aggiornato · ultimi dati delle " + when + ".";
            }
            return "Non aggiornato: Home Assistant non raggiungibile.";
        }
        if (cachedBootstrap(ctx) == null) {
            return "Tocca il titolo per aggiornare.";
        }
        return "";
    }

    static JSONObject findShortcut(Context ctx, String shortcutId) {
        JSONObject boot = cachedBootstrap(ctx);
        if (boot == null || shortcutId == null) {
            return null;
        }
        JSONArray list = boot.optJSONArray("shortcuts");
        if (list == null) {
            return null;
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item != null && shortcutId.equals(
                    item.optString("id", ""))) {
                return item;
            }
        }
        return null;
    }

    // ------------------------------------------------- scelta per widget

    static void saveSingleChoice(Context ctx, int appWidgetId,
                                 String shortcutId) {
        HabixApi.prefs(ctx).edit()
                .putString(KEY_SINGLE + appWidgetId, shortcutId).apply();
    }

    static String singleChoice(Context ctx, int appWidgetId) {
        return HabixApi.prefs(ctx)
                .getString(KEY_SINGLE + appWidgetId, null);
    }

    static void saveGridChoice(Context ctx, int appWidgetId,
                               List<String> shortcutIds) {
        HabixApi.prefs(ctx).edit().putString(KEY_GRID + appWidgetId,
                new JSONArray(shortcutIds).toString()).apply();
    }

    static List<String> gridChoice(Context ctx, int appWidgetId) {
        List<String> out = new ArrayList<>();
        String raw = HabixApi.prefs(ctx)
                .getString(KEY_GRID + appWidgetId, null);
        if (raw == null) {
            return out;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < 4; i++) {
                String id = arr.optString(i, "");
                if (!id.isEmpty()) {
                    out.add(id);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static void clearChoice(Context ctx, int appWidgetId) {
        HabixApi.prefs(ctx).edit()
                .remove(KEY_SINGLE + appWidgetId)
                .remove(KEY_GRID + appWidgetId)
                .apply();
    }

    // ------------------------------------------------------ aggiornamento

    /**
     * Ridisegna subito tutti i widget dalla cache, poi ricarica il
     * bootstrap in background e ridisegna. Senza abbinamento mostra
     * solo lo stato onesto, nessuna chiamata di rete.
     */
    static void refreshAll(Context ctx) {
        refreshAll(ctx, null);
    }

    /** onDone (se presente) gira a refresh concluso: serve al
     *  provider widget con goAsync(), cosi' il processo non viene
     *  ucciso prima che la rete risponda. */
    static void refreshAll(Context ctx, Runnable onDone) {
        Context app = ctx.getApplicationContext();
        updateAllViews(app);
        boolean paired;
        try {
            paired = HabixApi.isPaired(app);
        } catch (Exception e) {
            paired = false;
        }
        if (!paired) {
            if (onDone != null) {
                onDone.run();
            }
            return;
        }
        new Thread(() -> {
            try {
                storeBootstrap(app, HabixApi.bootstrap(app));
            } catch (HabixApi.ApiException e) {
                HabixApi.prefs(app).edit().putString(
                        KEY_BOOTSTRAP_ERROR,
                        e.code == 404 ? "unavailable" : "stale")
                        .apply();
            } catch (Exception e) {
                HabixApi.prefs(app).edit()
                        .putString(KEY_BOOTSTRAP_ERROR, "stale")
                        .apply();
            }
            // Widget Casa: indipendenti da Shortcuts, un errore qui
            // non deve nascondere spesa/shortcut e viceversa.
            try {
                HomeWidgets.storeHome(app, HabixApi.home(app));
            } catch (HabixApi.ApiException e) {
                HomeWidgets.storeHomeError(app, e.code);
            } catch (Exception e) {
                HomeWidgets.storeHomeError(app, 0);
            }
            updateAllViews(app);
            if (onDone != null) {
                onDone.run();
            }
        }).start();
    }

    static void updateAllViews(Context ctx) {
        // Ogni famiglia widget è isolata: un RemoteViews/provider
        // problematico su un launcher non deve chiudere l'app.
        try {
            AppWidgetManager manager =
                    AppWidgetManager.getInstance(ctx);
            try {
                updateShopping(ctx, manager, manager.getAppWidgetIds(
                        new ComponentName(ctx,
                                ShoppingWidgetProvider.class)));
            } catch (Exception ignored) {
            }
            try {
                updateSingle(ctx, manager, manager.getAppWidgetIds(
                        new ComponentName(ctx,
                                ShortcutWidgetProvider.class)));
            } catch (Exception ignored) {
            }
            try {
                updateGrid(ctx, manager, manager.getAppWidgetIds(
                        new ComponentName(ctx,
                                ShortcutGridWidgetProvider.class)));
            } catch (Exception ignored) {
            }
            try {
                HomeWidgets.updateAll(ctx, manager);
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ intents

    private static PendingIntent openApp(Context ctx, int requestCode) {
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.setData(Uri.parse("habixwidget://app/" + requestCode));
        return PendingIntent.getActivity(ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent refreshIntent(Context ctx,
                                               Class<?> provider,
                                               int appWidgetId) {
        Intent intent = new Intent(ctx, provider);
        intent.setAction(ACTION_REFRESH);
        intent.setData(Uri.parse("habixwidget://refresh/" + appWidgetId
                + "/" + provider.getSimpleName()));
        return PendingIntent.getBroadcast(ctx,
                appWidgetId * 10 + 9, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent addShoppingIntent(Context ctx,
                                                   int appWidgetId) {
        Intent intent = new Intent(ctx, ShoppingAddActivity.class);
        intent.setData(Uri.parse("habixwidget://shopping/add"));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, appWidgetId * 10 + 1,
                intent, PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent runIntent(Context ctx, int appWidgetId,
                                           int slot, JSONObject shortcut) {
        String id = shortcut.optString("id", "");
        Intent intent = new Intent(ctx, ShortcutRunActivity.class);
        // Gli extra non distinguono i PendingIntent: data univoca.
        intent.setData(Uri.parse("habixwidget://run/"
                + HabixApi.encode(id)));
        intent.putExtra(ShortcutRunActivity.EXTRA_SHORTCUT_ID, id);
        intent.putExtra(ShortcutRunActivity.EXTRA_SHORTCUT_NAME,
                shortcut.optString("name", "Shortcut"));
        intent.putExtra(ShortcutRunActivity.EXTRA_FINGERPRINT,
                shortcut.optBoolean("requires_fingerprint", false));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx,
                appWidgetId * 10 + slot, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent configureIntent(Context ctx,
                                                 int appWidgetId) {
        Intent intent = new Intent(ctx, WidgetConfigureActivity.class);
        intent.setAction(
                AppWidgetManager.ACTION_APPWIDGET_CONFIGURE);
        intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                appWidgetId);
        intent.setData(Uri.parse("habixwidget://configure/"
                + appWidgetId));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(ctx, appWidgetId * 10 + 8,
                intent, PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    // ------------------------------------------------------------- viste

    private static void updateShopping(Context ctx,
                                       AppWidgetManager manager,
                                       int[] ids) {
        JSONObject boot = cachedBootstrap(ctx);
        JSONObject shopping = boot == null
                ? null : boot.optJSONObject("shopping");
        boolean paired = HabixApi.isPaired(ctx);
        boolean available = shopping != null
                && shopping.optBoolean("available", false);
        String note = statusNote(ctx);
        for (int id : ids) {
            RemoteViews views = new RemoteViews(ctx.getPackageName(),
                    R.layout.widget_shopping);
            String title = shopping == null ? "Lista spesa"
                    : shopping.optString("title", "Lista spesa");
            views.setTextViewText(R.id.widget_title,
                    title.isEmpty() ? "Lista spesa" : title);
            if (available) {
                views.setTextViewText(R.id.widget_count,
                        String.valueOf(shopping.optInt("count", 0)));
                views.setTextViewText(R.id.widget_count_label,
                        "da prendere");
                JSONArray recent = shopping.optJSONArray("recent");
                int[] lines = {R.id.widget_recent1, R.id.widget_recent2,
                        R.id.widget_recent3};
                for (int i = 0; i < lines.length; i++) {
                    JSONObject item = recent == null
                            ? null : recent.optJSONObject(i);
                    views.setTextViewText(lines[i], item == null ? ""
                            : recentLine(item));
                    views.setViewVisibility(lines[i],
                            item == null ? View.GONE : View.VISIBLE);
                }
            } else {
                views.setTextViewText(R.id.widget_count, "–");
                views.setTextViewText(R.id.widget_count_label,
                        paired ? "lista non disponibile"
                                : "telefono non abbinato");
                views.setViewVisibility(R.id.widget_recent1, View.GONE);
                views.setViewVisibility(R.id.widget_recent2, View.GONE);
                views.setViewVisibility(R.id.widget_recent3, View.GONE);
                if (note.isEmpty() && paired) {
                    note = "Lista spesa non disponibile.";
                }
            }
            views.setTextViewText(R.id.widget_status, note);
            views.setViewVisibility(R.id.widget_status,
                    note.isEmpty() ? View.GONE : View.VISIBLE);
            views.setOnClickPendingIntent(R.id.widget_header,
                    refreshIntent(ctx, ShoppingWidgetProvider.class, id));
            if (paired) {
                views.setOnClickPendingIntent(R.id.widget_add,
                        addShoppingIntent(ctx, id));
                views.setOnClickPendingIntent(R.id.widget_root,
                        addShoppingIntent(ctx, id));
            } else {
                views.setOnClickPendingIntent(R.id.widget_add,
                        openApp(ctx, id * 10 + 2));
                views.setOnClickPendingIntent(R.id.widget_root,
                        openApp(ctx, id * 10 + 2));
            }
            manager.updateAppWidget(id, views);
        }
    }

    private static String recentLine(JSONObject item) {
        String name = item.optString("name", "");
        double qty = item.optDouble("quantity", 0);
        String unit = item.optString("unit", "");
        if (qty <= 0) {
            return name;
        }
        String qtyText = qty == Math.floor(qty)
                ? String.valueOf((long) qty)
                : String.valueOf(qty).replace('.', ',');
        if (unit.isEmpty() || "pz".equals(unit)) {
            return name + "  ×" + qtyText;
        }
        return name + "  " + qtyText + " " + unit;
    }

    private static String shortcutSub(JSONObject shortcut) {
        int steps = shortcut.optInt("steps_count", 0);
        StringBuilder sb = new StringBuilder();
        if (steps > 0) {
            sb.append(steps).append(steps == 1 ? " passo" : " passi");
        }
        if (shortcut.optBoolean("requires_fingerprint", false)) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append("conferma identità richiesta");
        }
        return sb.toString();
    }

    private static void updateSingle(Context ctx,
                                     AppWidgetManager manager,
                                     int[] ids) {
        for (int id : ids) {
            RemoteViews views = new RemoteViews(ctx.getPackageName(),
                    R.layout.widget_shortcut);
            JSONObject shortcut =
                    findShortcut(ctx, singleChoice(ctx, id));
            if (shortcut != null) {
                views.setImageViewResource(R.id.widget_icon,
                        Ui.shortcutIcon(shortcut.optString("icon", "")));
                views.setTextViewText(R.id.widget_name,
                        shortcut.optString("name", "Shortcut"));
                views.setViewVisibility(R.id.widget_badge,
                        shortcut.optBoolean("requires_fingerprint",
                                false) ? View.VISIBLE : View.GONE);
                views.setOnClickPendingIntent(R.id.widget_root,
                        runIntent(ctx, id, 1, shortcut));
            } else {
                views.setImageViewResource(R.id.widget_icon,
                        R.drawable.ic_shortcut);
                views.setTextViewText(R.id.widget_name, "Shortcut");
                views.setViewVisibility(R.id.widget_badge, View.GONE);
                views.setOnClickPendingIntent(R.id.widget_root,
                        HabixApi.isPaired(ctx)
                                ? configureIntent(ctx, id)
                                : openApp(ctx, id * 10 + 2));
            }
            manager.updateAppWidget(id, views);
        }
    }

    private static void updateGrid(Context ctx,
                                   AppWidgetManager manager,
                                   int[] ids) {
        String note = statusNote(ctx);
        int[] cells = {R.id.grid_cell0, R.id.grid_cell1,
                R.id.grid_cell2, R.id.grid_cell3};
        int[] icons = {R.id.grid_icon0, R.id.grid_icon1,
                R.id.grid_icon2, R.id.grid_icon3};
        int[] names = {R.id.grid_name0, R.id.grid_name1,
                R.id.grid_name2, R.id.grid_name3};
        int[] subs = {R.id.grid_sub0, R.id.grid_sub1,
                R.id.grid_sub2, R.id.grid_sub3};
        int[] badges = {R.id.grid_badge0, R.id.grid_badge1,
                R.id.grid_badge2, R.id.grid_badge3};
        for (int id : ids) {
            RemoteViews views = new RemoteViews(ctx.getPackageName(),
                    R.layout.widget_grid);
            List<String> chosen = gridChoice(ctx, id);
            for (int slot = 0; slot < 4; slot++) {
                JSONObject shortcut = slot < chosen.size()
                        ? findShortcut(ctx, chosen.get(slot)) : null;
                if (shortcut != null) {
                    views.setImageViewResource(icons[slot],
                            Ui.shortcutIcon(
                                    shortcut.optString("icon", "")));
                    views.setTextViewText(names[slot],
                            shortcut.optString("name", "Shortcut"));
                    views.setTextViewText(subs[slot],
                            shortcutSub(shortcut));
                    views.setViewVisibility(badges[slot],
                            shortcut.optBoolean("requires_fingerprint",
                                    false)
                                    ? View.VISIBLE : View.GONE);
                    views.setOnClickPendingIntent(cells[slot],
                            runIntent(ctx, id, slot + 1, shortcut));
                } else {
                    views.setImageViewResource(icons[slot],
                            R.drawable.ic_plus);
                    views.setTextViewText(names[slot],
                            slot < chosen.size()
                                    ? "Non disponibile" : "Scegli");
                    views.setTextViewText(subs[slot],
                            HabixApi.isPaired(ctx)
                                    ? "tocca per configurare"
                                    : "Apri Habix Home");
                    views.setViewVisibility(badges[slot], View.GONE);
                    views.setOnClickPendingIntent(cells[slot],
                            HabixApi.isPaired(ctx)
                                    ? configureIntent(ctx, id)
                                    : openApp(ctx, id * 10 + 2));
                }
            }
            views.setOnClickPendingIntent(R.id.widget_header,
                    refreshIntent(ctx,
                            ShortcutGridWidgetProvider.class, id));
            views.setTextViewText(R.id.widget_status, note);
            views.setViewVisibility(R.id.widget_status,
                    note.isEmpty() ? View.GONE : View.VISIBLE);
            manager.updateAppWidget(id, views);
        }
    }
}
