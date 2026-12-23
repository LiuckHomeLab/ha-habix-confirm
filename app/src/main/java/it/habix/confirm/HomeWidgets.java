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
 * Widget Casa di Habix Home: Rifiuti 2x2, Promemoria 2x2 e
 * «Casa a colpo d'occhio» 4x2 (allarme, basculante, rifiuti,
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

    /** Apre un pannello HA nel browser/app Companion via base URL. */
    private static PendingIntent openHaPanel(Context ctx,
                                             int requestCode,
                                             String path) {
        String base = HabixApi.baseUrl(ctx);
        if (base.isEmpty()) {
            return openApp(ctx, requestCode);
        }
        Intent intent = new Intent(Intent.ACTION_VIEW,
                Uri.parse(base + path));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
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

    private static void setStatus(RemoteViews views, String note) {
        views.setTextViewText(R.id.widget_status, note);
        views.setViewVisibility(R.id.widget_status,
                note.isEmpty() ? View.GONE : View.VISIBLE);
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
            views.setOnClickPendingIntent(R.id.widget_header,
                    refreshIntent(ctx, WasteWidgetProvider.class, id));
            int[] lines = {R.id.waste_line1, R.id.waste_line2,
                    R.id.waste_line3};
            boolean available = waste != null
                    && waste.optBoolean("available", false);
            if (!available) {
                views.setTextViewText(R.id.waste_headline,
                        !paired ? "Telefono non abbinato"
                                : waste == null ? "Caricamento…"
                                : "Rifiuti non disponibili");
                for (int line : lines) {
                    views.setViewVisibility(line, View.GONE);
                }
                String error = textOf(waste, "error", "message");
                if (note.isEmpty() && !error.isEmpty()) {
                    note = error;
                }
                views.setViewVisibility(R.id.waste_action, View.GONE);
            } else if (wasteNext(waste) != null) {
                JSONObject next = wasteNext(waste);
                List<JSONObject> types = items(
                        arrayOf(next, "types"));
                String label = textOf(next, "label");
                String state = next.optString("state", "");
                boolean diapers = boolOf(next, "diapers");
                String headline;
                if (types.isEmpty()) {
                    headline = label.isEmpty()
                            ? "Nessuna raccolta" : label;
                } else {
                    headline = (label.isEmpty() ? "" : label + ": ")
                            + joinLabels(types)
                            + (diapers ? " · Pannolini" : "");
                }
                if ("fuori".equals(state)) {
                    headline += " · bidone fuori";
                } else if ("ritirato".equals(state)) {
                    headline += " · ritirato";
                }
                views.setTextViewText(R.id.waste_headline, headline);
                for (int i = 0; i < lines.length; i++) {
                    if (i < types.size()) {
                        JSONObject item = types.get(i);
                        views.setViewVisibility(lines[i], View.VISIBLE);
                        views.setTextViewText(lines[i],
                                "● " + wasteItemLabel(item));
                        views.setTextColor(lines[i], wasteColor(item));
                    } else if (i == types.size() && diapers) {
                        views.setViewVisibility(lines[i], View.VISIBLE);
                        views.setTextViewText(lines[i], "● Pannolini");
                        views.setTextColor(lines[i],
                                Color.parseColor("#F472B6"));
                    } else {
                        views.setViewVisibility(lines[i], View.GONE);
                    }
                }
                if (boolOf(next, "can_mark_returned")) {
                    views.setViewVisibility(R.id.waste_action,
                            View.VISIBLE);
                    views.setTextViewText(R.id.waste_action,
                            "Segna ritirato");
                    views.setOnClickPendingIntent(R.id.waste_action,
                            actionIntent(ctx, WasteWidgetProvider.class,
                                    id, 1, "waste_returned", null));
                } else if (boolOf(next, "can_mark_out")) {
                    views.setViewVisibility(R.id.waste_action,
                            View.VISIBLE);
                    views.setTextViewText(R.id.waste_action,
                            "Segna fuori");
                    views.setOnClickPendingIntent(R.id.waste_action,
                            actionIntent(ctx, WasteWidgetProvider.class,
                                    id, 1, "waste_out", null));
                } else {
                    views.setViewVisibility(R.id.waste_action, View.GONE);
                }
            } else {
                List<JSONObject> today = items(arrayOf(waste,
                        "today", "oggi", "today_items"));
                List<JSONObject> tomorrow = items(arrayOf(waste,
                        "tomorrow", "domani", "tomorrow_items"));
                boolean binOut = boolOf(waste, "bin_out", "out",
                        "is_out", "fuori", "exposed");
                String headline = textOf(waste, "headline", "message",
                        "next_label");
                if (headline.isEmpty()) {
                    if (!today.isEmpty()) {
                        headline = "Oggi: " + joinLabels(today);
                    } else if (!tomorrow.isEmpty()) {
                        headline = "Domani: " + joinLabels(tomorrow);
                    } else {
                        headline = "Nessuna raccolta oggi";
                    }
                }
                views.setTextViewText(R.id.waste_headline, headline);
                List<JSONObject> shown = !today.isEmpty()
                        ? today : tomorrow;
                String prefix = today.isEmpty() && !tomorrow.isEmpty()
                        ? "Domani · " : "";
                for (int i = 0; i < lines.length; i++) {
                    if (i < shown.size()) {
                        JSONObject item = shown.get(i);
                        views.setViewVisibility(lines[i], View.VISIBLE);
                        views.setTextViewText(lines[i],
                                "● " + prefix + wasteItemLabel(item));
                        views.setTextColor(lines[i], wasteColor(item));
                    } else {
                        views.setViewVisibility(lines[i], View.GONE);
                    }
                }
                if (binOut) {
                    views.setViewVisibility(R.id.waste_action,
                            View.VISIBLE);
                    views.setTextViewText(R.id.waste_action,
                            "Segna ritirato");
                    views.setOnClickPendingIntent(R.id.waste_action,
                            actionIntent(ctx, WasteWidgetProvider.class,
                                    id, 1, "waste_returned", null));
                } else if (!today.isEmpty()) {
                    views.setViewVisibility(R.id.waste_action,
                            View.VISIBLE);
                    views.setTextViewText(R.id.waste_action,
                            "Segna fuori");
                    views.setOnClickPendingIntent(R.id.waste_action,
                            actionIntent(ctx, WasteWidgetProvider.class,
                                    id, 1, "waste_out", null));
                } else {
                    views.setViewVisibility(R.id.waste_action, View.GONE);
                }
            }
            setStatus(views, note);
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
            views.setOnClickPendingIntent(R.id.widget_header,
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
                views.setTextViewText(R.id.reminder_sub, "");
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
            setStatus(views, note);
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
            views.setOnClickPendingIntent(R.id.widget_header,
                    refreshIntent(ctx,
                            HomeOverviewWidgetProvider.class, id));
            setEntityTile(views, R.id.home_alarm_value,
                    section(homeSection, "alarm"));
            setEntityTile(views, R.id.home_garage_value,
                    section(homeSection, "garage"));
            views.setTextViewText(R.id.home_waste_value,
                    wasteShort(waste));
            views.setTextViewText(R.id.home_reminders_value,
                    remindersShort(reminders));
            views.setOnClickPendingIntent(R.id.home_alarm_tile,
                    openApp(ctx, id * 20 + 5));
            views.setOnClickPendingIntent(R.id.home_garage_tile,
                    openApp(ctx, id * 20 + 6));
            views.setOnClickPendingIntent(R.id.home_waste_tile,
                    openApp(ctx, id * 20 + 7));
            views.setOnClickPendingIntent(R.id.home_reminders_tile,
                    openHaPanel(ctx, id * 20 + 8, "/reminder-hub"));
            setStatus(views, note);
            manager.updateAppWidget(id, views);
        }
    }

    private static void setEntityTile(RemoteViews views, int viewId,
                                      JSONObject entity) {
        if (entity == null) {
            views.setTextViewText(viewId, "Caricamento…");
            views.setTextColor(viewId,
                    Color.parseColor("#A8ADB3"));
            return;
        }
        String label = textOf(entity, "label");
        views.setTextViewText(viewId,
                "● " + (label.isEmpty() ? "—" : label));
        views.setTextColor(viewId,
                toneColor(entity.optString("tone", "neutral")));
    }

    private static String wasteShort(JSONObject waste) {
        if (waste == null) {
            return "Caricamento…";
        }
        if (!waste.optBoolean("available", false)) {
            return "Non disponibile";
        }
        JSONObject next = wasteNext(waste);
        if (next != null) {
            List<JSONObject> types = items(arrayOf(next, "types"));
            if (types.isEmpty()) {
                String label = textOf(next, "label");
                return label.isEmpty() ? "Nessuna raccolta" : label;
            }
            String state = next.optString("state", "");
            String prefix = "fuori".equals(state) ? "Fuori · "
                    : textOf(next, "label").isEmpty() ? ""
                    : textOf(next, "label") + " · ";
            return prefix + joinLabels(types)
                    + (boolOf(next, "diapers") ? " · Pannolini" : "");
        }
        List<JSONObject> today = items(arrayOf(waste, "today", "oggi"));
        List<JSONObject> tomorrow = items(
                arrayOf(waste, "tomorrow", "domani"));
        boolean binOut = boolOf(waste, "bin_out", "out", "is_out",
                "fuori", "exposed");
        if (!today.isEmpty()) {
            return (binOut ? "Fuori · " : "Oggi · ")
                    + joinLabels(today);
        }
        if (!tomorrow.isEmpty()) {
            return "Domani · " + joinLabels(tomorrow);
        }
        return "Nessuna raccolta oggi";
    }

    private static String remindersShort(JSONObject reminders) {
        if (reminders == null) {
            return "Caricamento…";
        }
        if (!reminders.optBoolean("available", false)) {
            return "Non disponibile";
        }
        List<JSONObject> list = reminderItems(reminders);
        int count = reminders.optInt("pending_count",
                reminders.optInt("count", list.size()));
        if (list.isEmpty() || count == 0) {
            List<JSONObject> nextToday = items(
                    arrayOf(reminders, "next_today"));
            if (!nextToday.isEmpty()) {
                return "Prossimo oggi · "
                        + reminderTitle(nextToday.get(0));
            }
            return "Nessuno da gestire";
        }
        return count + (count == 1 ? " da gestire · " : " da gestire · ")
                + reminderTitle(list.get(0));
    }
}
