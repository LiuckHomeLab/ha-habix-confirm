package it.habix.confirm;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Configurazione widget sul telefono: elenca gli shortcut dal
 * bootstrap e salva la scelta per appWidgetId nelle prefs.
 * Singolo: tocco = scelto. Griglia: fino a 4, poi Salva.
 * (Il widget spesa non ha configurazione: lista Smart Basket.)
 */
public class WidgetConfigureActivity extends Activity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private int appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID;
    private boolean gridMode;
    private final List<String> selected = new ArrayList<>();

    private LinearLayout listBox;
    private TextView statusView;
    private Button saveButton;
    private JSONArray shortcuts;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Se l'utente torna indietro senza scegliere, il widget
        // non viene piazzato (comportamento standard Android).
        setResult(RESULT_CANCELED);
        Intent intent = getIntent();
        if (intent != null) {
            appWidgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID);
        }
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish();
            return;
        }
        gridMode = isGridWidget();
        if (gridMode) {
            selected.addAll(Widgets.gridChoice(this, appWidgetId));
        }
        buildUi();
        loadShortcuts();
    }

    private boolean isGridWidget() {
        try {
            android.appwidget.AppWidgetProviderInfo info =
                    AppWidgetManager.getInstance(this)
                            .getAppWidgetInfo(appWidgetId);
            return info != null && info.provider != null
                    && ShortcutGridWidgetProvider.class.getName()
                    .equals(info.provider.getClassName());
        } catch (Exception e) {
            return false;
        }
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(28));

        root.addView(Ui.sectionLabel(this, gridMode
                ? "Griglia shortcut" : "Shortcut singolo"));
        TextView title = Ui.text(this, gridMode
                ? "Scegli fino a 4 shortcut"
                : "Scegli lo shortcut", 22, Ui.TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.setMargins(0, dp(8), 0, 0);
        title.setLayoutParams(titleLp);
        root.addView(title);
        TextView sub = Ui.text(this,
                "Gli shortcut si creano e si modificano in "
                        + "Home Assistant, nel pannello Habix Shortcut.",
                14, Ui.MUTED, false);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.setMargins(0, dp(6), 0, 0);
        sub.setLayoutParams(subLp);
        root.addView(sub);

        statusView = Ui.text(this, "Carico gli shortcut…", 14,
                Ui.MUTED, false);
        LinearLayout.LayoutParams statusLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.setMargins(0, dp(16), 0, 0);
        statusView.setLayoutParams(statusLp);
        root.addView(statusView);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox);

        if (gridMode) {
            saveButton = Ui.primaryButton(this, "Salva griglia");
            saveButton.setOnClickListener(v -> saveGrid());
            root.addView(saveButton);
            refreshSaveButton();
        }
        Button retry = Ui.ghostButton(this, "Ricarica da Home Assistant",
                Ui.TEXT);
        retry.setOnClickListener(v -> loadShortcuts());
        root.addView(retry);
        Button cancel = Ui.ghostButton(this, "Annulla", Ui.MUTED);
        cancel.setOnClickListener(v -> finish());
        root.addView(cancel);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    private void loadShortcuts() {
        if (!HabixApi.isPaired(this)) {
            statusView.setText("Telefono non abbinato: apri Habix "
                    + "Confirm, abbinalo a Home Assistant e riprova.");
            showShortcuts(null);
            return;
        }
        statusView.setText("Carico gli shortcut da Home Assistant…");
        new Thread(() -> {
            try {
                JSONObject boot = HabixApi.bootstrap(this);
                Widgets.storeBootstrap(this, boot);
                JSONArray list = boot.optJSONArray("shortcuts");
                main.post(() -> {
                    statusView.setText(list == null || list.length() == 0
                            ? "Nessuno shortcut ancora: creane uno in "
                            + "Home Assistant, poi ricarica."
                            : gridMode
                            ? "Tocca per aggiungere o togliere "
                            + "(massimo 4)."
                            : "Tocca lo shortcut da mettere nel widget.");
                    showShortcuts(list);
                    Widgets.updateAllViews(this);
                });
            } catch (Exception e) {
                // Ultimi dati in cache, se ci sono, con nota onesta.
                JSONObject boot = Widgets.cachedBootstrap(this);
                JSONArray list = boot == null
                        ? null : boot.optJSONArray("shortcuts");
                main.post(() -> {
                    statusView.setText(list == null || list.length() == 0
                            ? "Non riesco a leggere gli shortcut: "
                            + e.getMessage()
                            : "Home Assistant non raggiungibile ("
                            + e.getMessage() + "): mostro gli ultimi "
                            + "shortcut noti.");
                    showShortcuts(list);
                });
            }
        }).start();
    }

    private void showShortcuts(JSONArray list) {
        shortcuts = list;
        listBox.removeAllViews();
        if (list == null) {
            return;
        }
        String currentSingle = gridMode
                ? null : Widgets.singleChoice(this, appWidgetId);
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String id = item.optString("id", "");
            if (id.isEmpty()) {
                continue;
            }
            boolean isSelected = gridMode
                    ? selected.contains(id) : id.equals(currentSingle);
            listBox.addView(shortcutRow(item, isSelected));
        }
    }

    private View shortcutRow(JSONObject item, boolean isSelected) {
        String id = item.optString("id", "");
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(isSelected
                ? Ui.rounded(this, Ui.TILE, 16, Ui.INFO)
                : Ui.rounded(this, Ui.CARD, 16, Ui.BORDER));
        row.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        row.setLayoutParams(lp);

        ImageView icon = new ImageView(this);
        icon.setImageResource(
                Ui.shortcutIcon(item.optString("icon", "")));
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
        row.addView(icon);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textsLp.setMargins(dp(12), 0, 0, 0);
        texts.setLayoutParams(textsLp);
        texts.addView(Ui.text(this, item.optString("name", "Shortcut"),
                16, Ui.TEXT, true));
        int steps = item.optInt("steps_count", 0);
        StringBuilder sub = new StringBuilder();
        if (steps > 0) {
            sub.append(steps).append(steps == 1 ? " passo" : " passi");
        }
        if (item.optBoolean("requires_fingerprint", false)) {
            if (sub.length() > 0) {
                sub.append(" · ");
            }
            sub.append("conferma identità richiesta");
        }
        if (sub.length() > 0) {
            texts.addView(Ui.text(this, sub.toString(), 13,
                    Ui.MUTED, false));
        }
        row.addView(texts);

        if (item.optBoolean("requires_fingerprint", false)) {
            ImageView badge = new ImageView(this);
            badge.setImageResource(R.drawable.ic_fingerprint);
            badge.setBackground(Ui.rounded(this, Ui.TILE, 999, Ui.BORDER));
            badge.setPadding(dp(4), dp(4), dp(4), dp(4));
            badge.setLayoutParams(
                    new LinearLayout.LayoutParams(dp(28), dp(28)));
            row.addView(badge);
        }
        if (gridMode && isSelected) {
            TextView mark = Ui.text(this,
                    String.valueOf(selected.indexOf(id) + 1),
                    15, Ui.INFO, true);
            LinearLayout.LayoutParams markLp =
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
            markLp.setMargins(dp(10), 0, 0, 0);
            mark.setLayoutParams(markLp);
            row.addView(mark);
        }

        row.setOnClickListener(v -> {
            if (gridMode) {
                if (selected.contains(id)) {
                    selected.remove(id);
                } else if (selected.size() < 4) {
                    selected.add(id);
                } else {
                    statusView.setText("Massimo 4 shortcut nella "
                            + "griglia: toglierne uno per aggiungerne "
                            + "un altro.");
                    return;
                }
                showShortcuts(shortcuts);
                refreshSaveButton();
            } else {
                Widgets.saveSingleChoice(this, appWidgetId, id);
                confirmAndFinish();
            }
        });
        return row;
    }

    private void refreshSaveButton() {
        if (saveButton == null) {
            return;
        }
        boolean enabled = !selected.isEmpty();
        saveButton.setEnabled(enabled);
        saveButton.setAlpha(enabled ? 1f : 0.45f);
        saveButton.setText(selected.isEmpty()
                ? "Salva griglia"
                : "Salva griglia (" + selected.size() + " di 4)");
    }

    private void saveGrid() {
        if (selected.isEmpty()) {
            statusView.setText("Scegli almeno uno shortcut.");
            return;
        }
        Widgets.saveGridChoice(this, appWidgetId,
                new ArrayList<>(selected));
        confirmAndFinish();
    }

    private void confirmAndFinish() {
        Widgets.updateAllViews(this);
        Widgets.refreshAll(this);
        Intent result = new Intent();
        result.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId);
        setResult(RESULT_OK, result);
        finish();
    }
}
