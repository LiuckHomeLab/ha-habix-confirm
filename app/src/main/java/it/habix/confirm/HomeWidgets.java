package it.habix.confirm;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Widget Casa di Habix Home: Rifiuti, Promemoria e
 * «Casa a colpo d'occhio», tutti 4x2 (allarme, basculante, rifiuti,
 * promemoria).
 *
 * Dati da GET /api/habix_confirm/phone/home (Habix Confirm 0.1.8+ in
 * Home Assistant, con Waste Collection Calendar e Reminder Hub),
 * autenticati con lo stesso token del telefono abbinato. Cache
 * dell'ultimo payload nelle prefs: offline il widget mostra gli
 * ultimi dati dichiarandoli non aggiornati. Backend HA vecchio
 * (404): il widget dice che serve aggiornare Home Assistant.
 * Aggiornamento periodico 30 minuti + tocco sul titolo + dopo ogni
 * azione. Le azioni (Segna fuori/ritirato, Fatto, Rimanda 1h)
 * passano dalle API autenticate e danno feedback immediato.
 */
final class HomeWidgets {

    static final String ACTION_HOME_ACTION =
            "it.habix.confirm.HOME_WIDGET_ACTION";
    static final String EXTRA_KIND = "kind";
    static final String EXTRA_ID = "reminder_id";

    private static final String KEY_HOME = "home_payload";
    private static final String KEY_HOME_AT = "home_payload_at";
    /** "" ok, "backend_old" 404, "stale" rete/altro. */
    private static final String KEY_HOME_ERROR = "home_payload_error";
    private static final String KEY_FEEDBACK = "home_widget_feedback";
    private static final String KEY_FEEDBACK_AT =
            "home_widget_feedback_at";

    private HomeWidgets() {
    }

    // ------------------------------------------------------------ cache

    static void storeHome(Context ctx, JSONObject payload) {
        HabixApi.prefs(ctx).edit()
                .putString(KEY_HOME, payload.toString())
                .putLong(KEY_HOME_AT, System.currentTimeMillis())
                .putString(KEY_HOME_ERROR, "")
                .apply();
    }

    static JSONObject cachedHome(Context ctx) {
        String raw = HabixApi.prefs(ctx).getString(KEY_HOME, null);
        if (raw == null) {
            return null;
        }
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    static void storeHomeError(Context ctx, int code) {
        HabixApi.prefs(ctx).edit().putString(KEY_HOME_ERROR,
                code == 404 ? "backend_old" : "stale").apply();
    }

    /** Nota onesta per i widget Casa; vuota se tutto aggiornato. */
    static String homeNote(Context ctx) {
        if (!HabixApi.isPaired(ctx)) {
            return "Apri Habix Home e abbina il telefono.";
        }
        String feedback = HabixApi.prefs(ctx)
                .getString(KEY_FEEDBACK, "");
        long feedbackAt = HabixApi.prefs(ctx)
                .getLong(KEY_FEEDBACK_AT, 0);
        if (!feedback.isEmpty()
                && System.currentTimeMillis() - feedbackAt < 120000) {
            return feedback;
        }
        String error = HabixApi.prefs(ctx)
                .getString(KEY_HOME_ERROR, "");
        if ("backend_old".equals(error)) {
            return "Aggiorna Home Assistant: serve Habix Confirm "
                    + "0.1.8 con Rifiuti e Promemoria.";
        }
        if ("stale".equals(error)) {
            long at = HabixApi.prefs(ctx).getLong(KEY_HOME_AT, 0);
            if (at > 0) {
                String when = new SimpleDateFormat("HH:mm",
                        Locale.ITALIAN).format(new Date(at));
                return "Non aggiornato · ultimi dati delle " + when + ".";
            }
            return "Non aggiornato: Home Assistant non raggiungibile.";
        }
        if (cachedHome(ctx) == null) {
            return "Caricamento… tocca il titolo per aggiornare.";
        }
        return "";
    }

    // ------------------------------------------------------------ azioni

    /**
     * Esegue un'azione widget in background, poi ricarica i dati e
     * ridisegna. Feedback con toast e nota nel widget.
     */
    static void performAction(Context ctx, Intent intent,
                              Runnable onDone) {
        Context app = ctx.getApplicationContext();
        String kind = intent.getStringExtra(EXTRA_KIND);
        String reminderId = intent.getStringExtra(EXTRA_ID);
        new Thread(() -> {
            String message;
            try {
                if ("waste_out".equals(kind)) {
                    HabixApi.wasteOut(app);
                    message = "Bidone segnato fuori.";
                } else if ("waste_returned".equals(kind)) {
                    HabixApi.wasteReturned(app);
                    message = "Bidone segnato ritirato.";
                } else if ("reminder_done".equals(kind)) {
                    HabixApi.reminderDone(app,
                            reminderId == null ? "" : reminderId);
                    message = "Promemoria segnato fatto.";
                } else if ("reminder_snooze".equals(kind)) {
                    HabixApi.reminderSnooze(app,
                            reminderId == null ? "" : reminderId, 60);
                    message = "Promemoria rimandato di 1 ora.";
                } else {
                    message = "";
                }
                if (!message.isEmpty()) {
                    storeHome(app, HabixApi.home(app));
                }
            } catch (HabixApi.ApiException e) {
                storeHomeError(app, e.code);
                message = e.getMessage();
            } catch (Exception e) {
                storeHomeError(app, 0);
                message = "Home Assistant non raggiungibile.";
            }
            if (!message.isEmpty()) {
                HabixApi.prefs(app).edit()
                        .putString(KEY_FEEDBACK, message)
                        .putLong(KEY_FEEDBACK_AT,
                                System.currentTimeMillis())
                        .apply();
                String toastText = message;
                new Handler(Looper.getMainLooper()).post(() ->
                        Toast.makeText(app, toastText,
                                Toast.LENGTH_SHORT).show());
            }
            Widgets.updateAllViews(app);
            if (onDone != null) {
                onDone.run();
            }
        }).start();
    }

    // ------------------------------------------------------------ intents

    private static PendingIntent refreshIntent(Context ctx,
                                               Class<?> provider,
                                               int appWidgetId) {
        Intent intent = new Intent(ctx, provider);
        intent.setAction(Widgets.ACTION_REFRESH);
        intent.setData(Uri.parse("habixwidget://home-refresh/"
                + appWidgetId + "/" + provider.getSimpleName()));
        return PendingIntent.getBroadcast(ctx,
                appWidgetId * 20 + 19, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent actionIntent(Context ctx,
                                              Class<?> provider,
                                              int appWidgetId,
                                              int slot, String kind,
                                              String reminderId) {
        Intent intent = new Intent(ctx, provider);
        intent.setAction(ACTION_HOME_ACTION);
        intent.setData(Uri.parse("habixwidget://home-action/" + kind
                + "/" + HabixApi.encode(
                        reminderId == null ? "" : reminderId)));
        intent.putExtra(EXTRA_KIND, kind);
        intent.putExtra(EXTRA_ID, reminderId);
        return PendingIntent.getBroadcast(ctx,
                appWidgetId * 20 + slot, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent openApp(Context ctx, int requestCode) {
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.setData(Uri.parse("habixwidget://app/" + requestCode));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Apre Home Assistant Companion sul percorso HA richiesto. */
    private static PendingIntent openHaPanel(Context ctx,
                                             int requestCode,
                                             String path) {
        Intent intent = new Intent(ctx, OpenHaActivity.class);
        intent.setData(Uri.parse("habixwidget://ha/" + requestCode
                + HabixApi.encode(path)));
        intent.putExtra(OpenHaActivity.EXTRA_PATH, path);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    // ------------------------------------------------------------ parsing
    // Forme tolleranti: i moduli Habix possono nominare i campi in
    // modi equivalenti; qui si leggono gli alias noti.

    private static JSONObject section(JSONObject home, String key) {
        return home == null ? null : home.optJSONObject(key);
    }

    private static JSONArray arrayOf(JSONObject obj, String... keys) {
        if (obj == null) {
            return null;
        }
        for (String key : keys) {
            JSONArray arr = obj.optJSONArray(key);
            if (arr != null) {
                return arr;
            }
        }
        return null;
    }

    private static String textOf(JSONObject obj, String... keys) {
        if (obj == null) {
            return "";
        }
        for (String key : keys) {
            String value = obj.optString(key, "");
            if (!value.isEmpty() && !"null".equals(value)) {
                return value;
            }
        }
        return "";
    }

    private static boolean boolOf(JSONObject obj, String... keys) {
        if (obj == null) {
            return false;
        }
        for (String key : keys) {
            if (obj.has(key)) {
                return obj.optBoolean(key, false);
            }
        }
        return false;
    }

    private static List<JSONObject> items(JSONArray arr) {
        List<JSONObject> out = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    out.add(item);
                } else {
                    String text = arr.optString(i, "");
                    if (!text.isEmpty()) {
                        try {
                            out.add(new JSONObject().put("label", text));
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        return out;
    }

    private static String wasteItemLabel(JSONObject item) {
        String label = textOf(item, "label", "name", "title", "type");
        if (boolOf(item, "diapers", "pannolini", "is_diapers")
                && !label.toLowerCase(Locale.ITALIAN)
                        .contains("pannolin")) {
            label = label.isEmpty() ? "Pannolini"
                    : label + " · Pannolini";
        }
        return label;
    }

    private static int wasteColor(JSONObject item) {
        String color = textOf(item, "color", "colour", "hex");
        if (!color.isEmpty()) {
            try {
                return Color.parseColor(
                        color.startsWith("#") ? color : "#" + color);
            } catch (Exception ignored) {
            }
        }
        String label = wasteItemLabel(item)
                .toLowerCase(Locale.ITALIAN);
        if (label.contains("pannolin")) {
            return Color.parseColor("#F472B6");
        }
        if (label.contains("umido") || label.contains("organico")) {
            return Color.parseColor("#B07D4F");
        }
        if (label.contains("carta")) {
            return Color.parseColor("#60A5FA");
        }
        if (label.contains("plastica")) {
            return Color.parseColor("#FACC15");
        }
        if (label.contains("vetro")) {
            return Color.parseColor("#34D399");
        }
        if (label.contains("secco") || label.contains("indifferenz")) {
            return Color.parseColor("#9CA3AF");
        }
        if (label.contains("verde") || label.contains("sfalci")) {
            return Color.parseColor("#4ADE80");
        }
        return Color.parseColor("#6FA8BB");
    }

    private static String joinLabels(List<JSONObject> list) {
        StringBuilder sb = new StringBuilder();
        for (JSONObject item : list) {
            String label = wasteItemLabel(item);
            if (label.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(label);
        }
        return sb.toString();
    }

    /** Forma Waste Collection Calendar: next{label,types,diapers,
     *  state,can_mark_out,can_mark_returned}. */
    private static JSONObject wasteNext(JSONObject waste) {
        return waste == null ? null : waste.optJSONObject("next");
    }

    private static List<JSONObject> reminderItems(JSONObject reminders) {
        return items(arrayOf(reminders, "pending", "items",
                "reminders", "upcoming", "due", "da_gestire"));
    }

    private static String reminderId(JSONObject item) {
        return textOf(item, "id", "occurrence_id", "occ_id",
                "reminder_id");
    }

    private static String reminderTitle(JSONObject item) {
        String title = textOf(item, "title", "name", "text", "label");
        return title.isEmpty() ? "Promemoria" : title;
    }

    private static String reminderWhen(JSONObject item) {
        return textOf(item, "due_label", "when", "time_label",
                "due_text", "label_when");
    }

    private static int toneColor(String tone) {
        if ("ok".equals(tone)) {
            return Color.parseColor("#34D399");
        }
        if ("warn".equals(tone)) {
            return Color.parseColor("#FBBF24");
        }
        if ("alert".equals(tone)) {
            return Color.parseColor("#F87171");
        }
        return Color.parseColor("#A8ADB3");
    }

    private static void setStatus(RemoteViews views, String note,
                                  int fallbackTextId) {
        // Nessuna riga extra: in 4x2 MIUI (~135dp) spingeva pulsante
        // e stati fuori dal widget. La nota sostituisce sottotitolo
        // o titolo, già visibili nel layout compatto.
        if (!note.isEmpty()) {
            views.setTextViewText(fallbackTextId, note);
        }
    }


    private static int chipBackground(JSONObject item) {
        String label = wasteItemLabel(item).toLowerCase(Locale.ITALIAN);
        if (label.contains("pannolin")) return R.drawable.widget_chip_pink_bg;
        if (label.contains("umido") || label.contains("organico")) return R.drawable.widget_chip_brown_bg;
        if (label.contains("carta")) return R.drawable.widget_chip_blue_bg;
        if (label.contains("plastica")) return R.drawable.widget_chip_yellow_bg;
        if (label.contains("vetro") || label.contains("verde") || label.contains("sfalci")) return R.drawable.widget_chip_green_bg;
        return R.drawable.widget_chip_grey_bg;
    }

    private static String wasteIcon(JSONObject item) {
        String icon = textOf(item, "icon");
        if (!icon.isEmpty()) return icon;
        String label = wasteItemLabel(item).toLowerCase(Locale.ITALIAN);
        if (label.contains("pannolin")) return "👶";
        if (label.contains("umido")) return "🟤";
        if (label.contains("vetro")) return "🟢";
        if (label.contains("carta")) return "🔵";
        if (label.contains("plastica")) return "🟡";
        return "⚪";
    }

    private static List<JSONObject> wasteDisplayTypes(JSONObject next) {
        List<JSONObject> out = new ArrayList<>(items(arrayOf(next, "types")));
        if (boolOf(next, "diapers")) {
            boolean present = false;
            for (JSONObject item : out) {
                if (wasteItemLabel(item).toLowerCase(Locale.ITALIAN).contains("pannolin")) present = true;
            }
            if (!present) {
                try { out.add(new JSONObject().put("name", "Pannolini").put("diapers", true)); }
                catch (Exception ignored) { }
            }
        }
        return out;
    }

    // ------------------------------------------------------------ viste

    static void updateAll(Context ctx, AppWidgetManager manager) {
        try {
            updateWaste(ctx, manager, manager.getAppWidgetIds(
                    new ComponentName(ctx,
                            WasteWidgetProvider.class)));
        } catch (Exception ignored) {
        }
        try {
            updateReminders(ctx, manager, manager.getAppWidgetIds(
                    new ComponentName(ctx,
                            ReminderWidgetProvider.class)));
        } catch (Exception ignored) {
        }
        try {
            updateHome(ctx, manager, manager.getAppWidgetIds(
                    new ComponentName(ctx,
                            HomeOverviewWidgetProvider.class)));
        } catch (Exception ignored) {
        }
    }

    private static void updateWaste(Context ctx,
                                    AppWidgetManager manager,
                                    int[] ids) {
        JSONObject home = cachedHome(ctx);
        JSONObject waste = section(home, "waste");
        boolean paired = HabixApi.isPaired(ctx);
        String note = homeNote(ctx);
        for (int id : ids) {
            RemoteViews views = new RemoteViews(ctx.getPackageName(),
                    R.layout.widget_waste);
            PendingIntent details = openHaPanel(ctx, id * 20 + 9,
                    "/dashboard-home-ui");
            views.setOnClickPendingIntent(R.id.widget_root, details);
            views.setOnClickPendingIntent(R.id.waste_refresh,
                    refreshIntent(ctx, WasteWidgetProvider.class, id));
            int[] chips = {R.id.waste_chip1, R.id.waste_chip2,
                    R.id.waste_chip3, R.id.waste_chip4};
            boolean available = waste != null
                    && waste.optBoolean("available", false);
            JSONObject next = available ? wasteNext(waste) : null;
            if (next == null) {
                views.setTextViewText(R.id.waste_badge, "Rifiuti");
                views.setTextViewText(R.id.waste_headline,
                        !paired ? "Telefono non abbinato"
                                : waste == null ? "Caricamento…"
                                : "Rifiuti non disponibili");
                views.setTextViewText(R.id.waste_sub,
                        "Tocca per aprire Home Assistant.");
                for (int chip : chips) views.setViewVisibility(chip, View.GONE);
                String error = textOf(waste, "error", "message");
                if (note.isEmpty() && !error.isEmpty()) note = error;
                views.setTextViewText(R.id.waste_action, "Apri Home Assistant");
                views.setOnClickPendingIntent(R.id.waste_action, details);
            } else {
                List<JSONObject> types = wasteDisplayTypes(next);
                String label = textOf(next, "label");
                String state = next.optString("state", "");
                String badge = label.isEmpty() ? "Raccolta" : label;
                String headline;
                String sub;
                if ("ritirato".equals(state)) {
                    badge += " · ritirato";
                    headline = "Raccolta completata";
                    sub = (label.isEmpty() ? "Raccolta" : label) + ": "
                            + joinLabels(types).toLowerCase(Locale.ITALIAN);
                } else if ("fuori".equals(state)) {
                    badge += " · fuori";
                    headline = "Bidone fuori";
                    sub = "Raccolta " + label.toLowerCase(Locale.ITALIAN)
                            + ": " + joinLabels(types).toLowerCase(Locale.ITALIAN);
                } else if ("da_mettere_fuori".equals(state)
                        && boolOf(next, "can_mark_out")) {
                    headline = "Domani".equals(label)
                            ? "Metti fuori stasera" : "Metti fuori";
                    sub = "Raccolta " + label.toLowerCase(Locale.ITALIAN)
                            + ": " + joinLabels(types).toLowerCase(Locale.ITALIAN);
                } else if (types.isEmpty()) {
                    headline = "Nessuna raccolta";
                    sub = label;
                } else {
                    headline = "Prossima raccolta";
                    sub = label + ": " + joinLabels(types).toLowerCase(Locale.ITALIAN);
                }
                views.setTextViewText(R.id.waste_badge, badge);
                views.setTextViewText(R.id.waste_headline, headline);
                views.setTextViewText(R.id.waste_sub, sub);
                for (int i = 0; i < chips.length; i++) {
                    if (i < types.size()) {
                        JSONObject item = types.get(i);
                        views.setViewVisibility(chips[i], View.VISIBLE);
                        views.setTextViewText(chips[i],
                                wasteIcon(item) + " " + wasteItemLabel(item));
                        views.setTextColor(chips[i], wasteColor(item));
                        views.setInt(chips[i], "setBackgroundResource",
                                chipBackground(item));
                    } else {
                        views.setViewVisibility(chips[i], View.GONE);
                    }
                }
                if (boolOf(next, "can_mark_returned")) {
                    views.setTextViewText(R.id.waste_action, "Segna ritirato");
                    views.setOnClickPendingIntent(R.id.waste_action,
                            actionIntent(ctx, WasteWidgetProvider.class,
                                    id, 1, "waste_returned", null));
                } else if (boolOf(next, "can_mark_out")) {
                    views.setTextViewText(R.id.waste_action, "Segna fuori");
                    views.setOnClickPendingIntent(R.id.waste_action,
                            actionIntent(ctx, WasteWidgetProvider.class,
                                    id, 1, "waste_out", null));
                } else {
                    views.setTextViewText(R.id.waste_action, "Dettagli raccolta");
                    views.setOnClickPendingIntent(R.id.waste_action, details);
                }
            }
            setStatus(views, note, R.id.waste_sub);
            manager.updateAppWidget(id, views);
        }
    }

    private static void updateReminders(Context ctx,
                                        AppWidgetManager manager,
                                        int[] ids) {
        JSONObject home = cachedHome(ctx);
        JSONObject reminders = section(home, "reminders");
        boolean paired = HabixApi.isPaired(ctx);
        String note = homeNote(ctx);
        for (int id : ids) {
            RemoteViews views = new RemoteViews(ctx.getPackageName(),
                    R.layout.widget_reminders);
            views.setOnClickPendingIntent(R.id.widget_root,
                    openHaPanel(ctx, id * 20 + 10, "/plancia-notifiche/notifiche"));
            views.setOnClickPendingIntent(R.id.reminder_refresh,
                    refreshIntent(ctx, ReminderWidgetProvider.class, id));
            views.setOnClickPendingIntent(R.id.reminder_new,
                    openHaPanel(ctx, id * 20 + 4, "/reminder-hub"));
            boolean available = reminders != null
                    && reminders.optBoolean("available", false);
            if (!available) {
                views.setTextViewText(R.id.reminder_headline,
                        !paired ? "Telefono non abbinato"
                                : reminders == null ? "Caricamento…"
                                : "Promemoria non disponibili");
                views.setTextViewText(R.id.reminder_badge, "Promemoria");
                views.setTextViewText(R.id.reminder_sub, "Tocca per aprire Home Assistant.");
                String error = textOf(reminders, "error", "message");
                if (note.isEmpty() && !error.isEmpty()) {
                    note = error;
                }
                views.setViewVisibility(R.id.reminder_done, View.GONE);
                views.setViewVisibility(R.id.reminder_snooze, View.GONE);
            } else {
                List<JSONObject> list = reminderItems(reminders);
                int count = reminders.optInt("pending_count",
                        reminders.optInt("count", list.size()));
                if (list.isEmpty()) {
                    List<JSONObject> nextToday = items(arrayOf(
                            reminders, "next_today"));
                    views.setTextViewText(R.id.reminder_badge, "Oggi");
                    if (!nextToday.isEmpty()) {
                        JSONObject upcoming = nextToday.get(0);
                        views.setTextViewText(
                                R.id.reminder_headline,
                                reminderTitle(upcoming));
                        String when = reminderWhen(upcoming);
                        views.setTextViewText(R.id.reminder_sub,
                                "Prossimo oggi"
                                        + (when.isEmpty() ? ""
                                                : " · " + when));
                    } else {
                        views.setTextViewText(
                                R.id.reminder_headline,
                                "Nessun promemoria");
                        views.setTextViewText(R.id.reminder_sub,
                                "Tocca + per crearne uno.");
                    }
                    views.setViewVisibility(R.id.reminder_done,
                            View.GONE);
                    views.setViewVisibility(R.id.reminder_snooze,
                            View.GONE);
                } else {
                    views.setTextViewText(R.id.reminder_badge,
                            count + (count == 1 ? " da gestire" : " da gestire"));
                    JSONObject first = list.get(0);
                    views.setTextViewText(R.id.reminder_headline,
                            reminderTitle(first));
                    String when = reminderWhen(first);
                    String sub = when;
                    if (count > 1) {
                        sub = (sub.isEmpty() ? "" : sub + " · ")
                                + count + " da gestire";
                    } else if (sub.isEmpty()) {
                        sub = "Da gestire";
                    }
                    views.setTextViewText(R.id.reminder_sub, sub);
                    String rid = reminderId(first);
                    views.setViewVisibility(R.id.reminder_done,
                            View.VISIBLE);
                    views.setViewVisibility(R.id.reminder_snooze,
                            View.VISIBLE);
                    views.setOnClickPendingIntent(R.id.reminder_done,
                            actionIntent(ctx,
                                    ReminderWidgetProvider.class, id, 2,
                                    "reminder_done", rid));
                    views.setOnClickPendingIntent(R.id.reminder_snooze,
                            actionIntent(ctx,
                                    ReminderWidgetProvider.class, id, 3,
                                    "reminder_snooze", rid));
                }
            }
            setStatus(views, note, R.id.reminder_sub);
            manager.updateAppWidget(id, views);
        }
    }

    private static void updateHome(Context ctx,
                                   AppWidgetManager manager,
                                   int[] ids) {
        JSONObject home = cachedHome(ctx);
        JSONObject homeSection = section(home, "home");
        JSONObject waste = section(home, "waste");
        JSONObject reminders = section(home, "reminders");
        String note = homeNote(ctx);
        for (int id : ids) {
            RemoteViews views = new RemoteViews(ctx.getPackageName(),
                    R.layout.widget_home);
            views.setOnClickPendingIntent(R.id.widget_root,
                    openHaPanel(ctx, id * 20 + 11, "/dashboard-home-ui"));
            views.setOnClickPendingIntent(R.id.home_refresh,
                    refreshIntent(ctx,
                            HomeOverviewWidgetProvider.class, id));
            setEntityTile(views, R.id.home_alarm_value,
                    R.id.home_alarm_detail,
                    section(homeSection, "alarm"), true);
            setEntityTile(views, R.id.home_garage_value,
                    R.id.home_garage_detail,
                    section(homeSection, "garage"), false);
            String[] wasteText = wasteTileText(waste);
            views.setTextViewText(R.id.home_waste_value, wasteText[0]);
            views.setTextViewText(R.id.home_waste_detail, wasteText[1]);
            views.setTextColor(R.id.home_waste_value,
                    Color.parseColor(wasteText[2]));
            String[] reminderText = remindersTileText(reminders);
            views.setTextViewText(R.id.home_reminders_value, reminderText[0]);
            views.setTextViewText(R.id.home_reminders_detail, reminderText[1]);
            views.setTextColor(R.id.home_reminders_value,
                    Color.parseColor(reminderText[2]));
            views.setOnClickPendingIntent(R.id.home_alarm_tile,
                    openHaPanel(ctx, id * 20 + 5, "/dashboard-home-ui"));
            views.setOnClickPendingIntent(R.id.home_garage_tile,
                    openHaPanel(ctx, id * 20 + 6, "/dashboard-home-ui"));
            views.setOnClickPendingIntent(R.id.home_waste_tile,
                    openHaPanel(ctx, id * 20 + 7, "/dashboard-home-ui"));
            views.setOnClickPendingIntent(R.id.home_reminders_tile,
                    openHaPanel(ctx, id * 20 + 8,
                            "/plancia-notifiche/notifiche"));
            setStatus(views, note, R.id.home_title);
            manager.updateAppWidget(id, views);
        }
    }

    private static void setEntityTile(RemoteViews views, int valueId,
                                      int detailId, JSONObject entity,
                                      boolean alarm) {
        if (entity == null) {
            views.setTextViewText(valueId, "Caricamento…");
            views.setTextViewText(detailId, alarm ? "Stato allarme" : "Garage");
            views.setTextColor(valueId, Color.parseColor("#A8ADB3"));
            return;
        }
        String state = entity.optString("state", "");
        String label = textOf(entity, "label");
        String value;
        String detail;
        if (alarm) {
            if ("disarmed".equals(state)) {
                value = "Allarme spento"; detail = "Disarmato";
            } else if (state.startsWith("armed")) {
                value = "Allarme attivo"; detail = label;
            } else {
                value = label.isEmpty() ? "Allarme" : label;
                detail = entity.optBoolean("configured", false)
                        ? label : "Da configurare";
            }
        } else {
            if ("closed".equals(state)) {
                value = "Basculante chiusa"; detail = "Garage";
            } else if ("open".equals(state)) {
                value = "Basculante aperta"; detail = "Garage";
            } else {
                value = label.isEmpty() ? "Basculante" : label;
                detail = entity.optBoolean("configured", false)
                        ? "Garage" : "Da configurare";
            }
        }
        views.setTextViewText(valueId, value);
        views.setTextViewText(detailId, detail);
        views.setTextColor(valueId,
                toneColor(entity.optString("tone", "neutral")));
    }

    private static String[] wasteTileText(JSONObject waste) {
        if (waste == null) return new String[]{"Caricamento…", "", "#A8ADB3"};
        if (!waste.optBoolean("available", false)) {
            return new String[]{"Non disponibile", "Rifiuti", "#A8ADB3"};
        }
        JSONObject next = wasteNext(waste);
        if (next == null) return new String[]{"Nessuna raccolta", "", "#A8ADB3"};
        List<JSONObject> types = wasteDisplayTypes(next);
        String label = textOf(next, "label");
        String state = next.optString("state", "");
        String detail = (label.isEmpty() ? "" : label + " · ")
                + joinLabels(types).toLowerCase(Locale.ITALIAN);
        if ("ritirato".equals(state)) {
            return new String[]{"Rifiuti ritirati", detail, "#8FD19A"};
        }
        if ("fuori".equals(state)) {
            return new String[]{"Bidone fuori", detail, "#FBBF24"};
        }
        if ("da_mettere_fuori".equals(state)
                && boolOf(next, "can_mark_out")) {
            return new String[]{"Da mettere fuori", detail, "#FBBF24"};
        }
        return new String[]{"Prossima raccolta", detail, "#F5F5F5"};
    }

    private static String[] remindersTileText(JSONObject reminders) {
        if (reminders == null) return new String[]{"Caricamento…", "", "#A8ADB3"};
        if (!reminders.optBoolean("available", false)) {
            return new String[]{"Non disponibile", "Promemoria", "#A8ADB3"};
        }
        List<JSONObject> list = reminderItems(reminders);
        int count = reminders.optInt("pending_count",
                reminders.optInt("count", list.size()));
        if (list.isEmpty() || count == 0) {
            List<JSONObject> nextToday = items(
                    arrayOf(reminders, "next_today"));
            if (!nextToday.isEmpty()) {
                return new String[]{"Prossimo oggi",
                        reminderTitle(nextToday.get(0)), "#F5F5F5"};
            }
            return new String[]{"Nessuno da gestire", "Tutto fatto", "#8FD19A"};
        }
        return new String[]{count + " da gestire",
                reminderTitle(list.get(0)), "#FBBF24"};
    }
}
