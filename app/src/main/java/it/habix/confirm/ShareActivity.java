package it.habix.confirm;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Destinazione "Condividi" (ACTION_SEND text/plain): card
 * trasparente sopra l'app di provenienza, stesso stile della mini
 * finestra spesa. Testo condiviso modificabile, scelta esplicita
 * Spesa/Promemoria, quantità e data/ora solo suggerite dal parsing
 * e sempre modificabili: nulla viene salvato senza il tocco sul
 * pulsante di conferma. Un errore non cancella mai quanto scritto.
 */
public class ShareActivity extends Activity {

    private static final String[] UNITS =
            {"", "pz", "kg", "conf.", "g", "l"};
    private static final String[] UNIT_LABELS =
            {"—", "pz", "kg", "conf.", "g", "l"};

    private final Handler main = new Handler(Looper.getMainLooper());

    private boolean reminderMode;
    private boolean saving;
    private int quantity = 1;
    private int unitIndex;
    private long dueMillis;

    private EditText sharedField;
    private EditText nameField;
    private EditText titleField;
    private EditText messageField;
    private TextView hintView;
    private TextView errorView;
    private TextView quantityView;
    private Button shoppingTab;
    private Button reminderTab;
    private Button saveButton;
    private Button dateButton;
    private Button timeButton;
    private LinearLayout shoppingBox;
    private LinearLayout reminderBox;
    private final Button[] unitButtons = new Button[UNITS.length];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(
                new ColorDrawable(Color.TRANSPARENT));
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        String shared = sharedText(getIntent());
        buildUi(shared);
        if (savedInstanceState != null) {
            restoreState(savedInstanceState);
        } else {
            applySuggestions(shared);
        }
        refreshMode();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String shared = sharedText(intent);
        sharedField.setText(shared);
        applySuggestions(shared);
        refreshMode();
        showError("");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("reminderMode", reminderMode);
        out.putString("shared", sharedField.getText().toString());
        out.putString("name", nameField.getText().toString());
        out.putString("title", titleField.getText().toString());
        out.putString("message", messageField.getText().toString());
        out.putInt("quantity", quantity);
        out.putInt("unitIndex", unitIndex);
        out.putLong("dueMillis", dueMillis);
    }

    private void restoreState(Bundle state) {
        reminderMode = state.getBoolean("reminderMode");
        sharedField.setText(state.getString("shared", ""));
        nameField.setText(state.getString("name", ""));
        titleField.setText(state.getString("title", ""));
        messageField.setText(state.getString("message", ""));
        quantity = Math.max(1, Math.min(99,
                state.getInt("quantity", 1)));
        unitIndex = Math.max(0, Math.min(UNITS.length - 1,
                state.getInt("unitIndex", 0)));
        dueMillis = state.getLong("dueMillis",
                System.currentTimeMillis());
        quantityView.setText(String.valueOf(quantity));
        refreshUnits();
        refreshDueButtons();
    }

    private static String sharedText(Intent intent) {
        if (intent == null) {
            return "";
        }
        CharSequence text = intent.getCharSequenceExtra(
                Intent.EXTRA_TEXT);
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (subject == null) {
            subject = intent.getStringExtra(Intent.EXTRA_TITLE);
        }
        return ShareParser.compose(subject,
                text == null ? "" : text.toString());
    }

    /** Riempie i campi dalle proposte del parsing (modificabili). */
    private void applySuggestions(String shared) {
        ShareParser.Shopping shopping =
                ShareParser.parseShopping(shared);
        nameField.setText(shopping.name);
        quantity = shopping.quantity;
        quantityView.setText(String.valueOf(quantity));
        unitIndex = 0;
        for (int i = 0; i < UNITS.length; i++) {
            if (UNITS[i].equals(shopping.unit)) {
                unitIndex = i;
            }
        }
        refreshUnits();

        ShareParser.Reminder reminder = ShareParser.parseReminder(
                shared, System.currentTimeMillis());
        titleField.setText(reminder.title);
        messageField.setText(reminder.message);
        dueMillis = reminder.dueMillis;
        refreshDueButtons();

        StringBuilder hint = new StringBuilder();
        if (shopping.parsedQuantity) {
            hint.append("Quantità letta dal testo: controllala.");
        }
        if (shopping.shortened || reminder.shortened) {
            if (hint.length() > 0) {
                hint.append(" ");
            }
            hint.append("Nome/titolo accorciato a "
                    + ShareParser.MAX_TITLE + " caratteri.");
        }
        if (reminder.parsedDate || reminder.parsedTime) {
            if (hint.length() > 0) {
                hint.append(" ");
            }
            hint.append("Data/ora letta dal testo: confermala.");
        }
        hintView.setText(hint.toString());
        hintView.setVisibility(hint.length() == 0
                ? View.GONE : View.VISIBLE);
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }

    private void buildUi(String shared) {
        LinearLayout veil = new LinearLayout(this);
        veil.setOrientation(LinearLayout.VERTICAL);
        veil.setGravity(Gravity.BOTTOM);
        veil.setBackgroundColor(Color.parseColor("#8C000000"));
        veil.setPadding(dp(16), dp(24), dp(16), dp(16));
        veil.setOnClickListener(v -> finish());

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.rounded(this, Ui.CARD, 22, Ui.BORDER));
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setOnClickListener(v -> {
            // Tocchi sulla card non chiudono la finestra.
        });

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setLayoutParams(
                new LinearLayout.LayoutParams(dp(30), dp(30)));
        header.addView(logo);
        TextView title = Ui.text(this, "Condividi con Habix", 19,
                Ui.TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(10), 0, 0, 0);
        title.setLayoutParams(titleLp);
        header.addView(title);
        card.addView(header);

        if (!HabixApi.isPaired(this)) {
            TextView unpaired = Ui.text(this,
                    "Telefono non abbinato: apri Habix Home e "
                            + "abbinalo a Home Assistant, poi "
                            + "condividi di nuovo.",
                    14, Ui.WARN, false);
            LinearLayout.LayoutParams lp = matchWrap();
            lp.setMargins(0, dp(12), 0, 0);
            unpaired.setLayoutParams(lp);
            card.addView(unpaired);
            Button open = Ui.ghostButton(this, "Apri Habix Home",
                    Ui.TEXT);
            open.setOnClickListener(v -> {
                startActivity(new Intent(this, MainActivity.class));
                finish();
            });
            card.addView(open);
        }

        // Testo condiviso, sempre modificabile.
        TextView sharedLabel = Ui.sectionLabel(this, "Testo condiviso");
        LinearLayout.LayoutParams labelLp = matchWrap();
        labelLp.setMargins(0, dp(16), 0, dp(6));
        sharedLabel.setLayoutParams(labelLp);
        card.addView(sharedLabel);
        sharedField = field("Testo condiviso", true);
        sharedField.setText(shared);
        sharedField.setMaxLines(4);
        card.addView(sharedField);
        Button reread = Ui.ghostButton(this,
                "Rileggi quantità e data dal testo", Ui.MUTED);
        reread.setOnClickListener(v -> {
            applySuggestions(sharedField.getText().toString());
            showError("");
        });
        card.addView(reread);

        // Scelta destinazione.
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabsLp = matchWrap();
        tabsLp.setMargins(0, dp(16), 0, 0);
        tabs.setLayoutParams(tabsLp);
        shoppingTab = tabButton("Aggiungi a spesa", false);
        shoppingTab.setOnClickListener(v -> {
            reminderMode = false;
            refreshMode();
        });
        tabs.addView(shoppingTab);
        reminderTab = tabButton("Crea promemoria", true);
        reminderTab.setOnClickListener(v -> {
            reminderMode = true;
            refreshMode();
        });
        tabs.addView(reminderTab);
        card.addView(tabs);

        shoppingBox = buildShoppingBox();
        card.addView(shoppingBox);
        reminderBox = buildReminderBox();
        card.addView(reminderBox);

        hintView = Ui.text(this, "", 13, Ui.INFO, false);
        LinearLayout.LayoutParams hintLp = matchWrap();
        hintLp.setMargins(0, dp(12), 0, 0);
        hintView.setLayoutParams(hintLp);
        hintView.setVisibility(View.GONE);
        card.addView(hintView);

        errorView = Ui.text(this, "", 14, Ui.WARN, false);
        LinearLayout.LayoutParams errLp = matchWrap();
        errLp.setMargins(0, dp(12), 0, 0);
        errorView.setLayoutParams(errLp);
        errorView.setVisibility(View.GONE);
        card.addView(errorView);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = matchWrap();
        actLp.setMargins(0, dp(6), 0, 0);
        actions.setLayoutParams(actLp);
        Button cancel = Ui.ghostButton(this, "Annulla", Ui.TEXT);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                0, dp(54), 1f);
        cancelLp.setMargins(0, dp(10), 0, 0);
        cancel.setLayoutParams(cancelLp);
        cancel.setOnClickListener(v -> finish());
        actions.addView(cancel);
        saveButton = Ui.primaryButton(this, "Aggiungi a spesa");
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                0, dp(54), 1.4f);
        saveLp.setMargins(dp(10), dp(10), 0, 0);
        saveButton.setLayoutParams(saveLp);
        saveButton.setOnClickListener(v -> save());
        actions.addView(saveButton);
        card.addView(actions);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(card);
        veil.addView(scroll);
        setContentView(veil);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private EditText field(String hint, boolean multiline) {
        EditText f = new EditText(this);
        f.setHint(hint);
        f.setTextColor(Ui.TEXT);
        f.setHintTextColor(Ui.FAINT);
        f.setTextSize(16);
        f.setSingleLine(!multiline);
        f.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | (multiline
                        ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
        f.setBackground(Ui.rounded(this, Ui.INPUT, 12, Ui.BORDER));
        f.setPadding(dp(16), dp(14), dp(16), dp(14));
        f.setLayoutParams(matchWrap());
        return f;
    }

    private Button tabButton(String label, boolean second) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(50), 1f);
        if (second) {
            lp.setMargins(dp(8), 0, 0, 0);
        }
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout buildShoppingBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView label = Ui.sectionLabel(this, "Articolo");
        LinearLayout.LayoutParams labelLp = matchWrap();
        labelLp.setMargins(0, dp(16), 0, dp(6));
        label.setLayoutParams(labelLp);
        box.addView(label);
        nameField = field("Nome articolo", false);
        box.addView(nameField);

        LinearLayout qtyRow = new LinearLayout(this);
        qtyRow.setOrientation(LinearLayout.HORIZONTAL);
        qtyRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams qtyLp = matchWrap();
        qtyLp.setMargins(0, dp(14), 0, 0);
        qtyRow.setLayoutParams(qtyLp);
        TextView qtyLabel = Ui.text(this, "Quantità", 14,
                Ui.MUTED, false);
        qtyLabel.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        qtyRow.addView(qtyLabel);
        qtyRow.addView(stepButton("−", -1));
        quantityView = Ui.text(this, "1", 18, Ui.TEXT, true);
        quantityView.setGravity(Gravity.CENTER);
        quantityView.setLayoutParams(
                new LinearLayout.LayoutParams(dp(44), dp(44)));
        qtyRow.addView(quantityView);
        qtyRow.addView(stepButton("+", 1));
        box.addView(qtyRow);

        LinearLayout unitRow = new LinearLayout(this);
        unitRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams unitLp = matchWrap();
        unitLp.setMargins(0, dp(10), 0, 0);
        unitRow.setLayoutParams(unitLp);
        for (int i = 0; i < UNITS.length; i++) {
            final int index = i;
            Button b = new Button(this);
            b.setText(UNIT_LABELS[i]);
            b.setAllCaps(false);
            b.setTextSize(14);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, dp(44), 1f);
            if (i > 0) {
                lp.setMargins(dp(6), 0, 0, 0);
            }
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                unitIndex = index;
                refreshUnits();
            });
            unitButtons[i] = b;
            unitRow.addView(b);
        }
        box.addView(unitRow);
        return box;
    }

    private LinearLayout buildReminderBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView label = Ui.sectionLabel(this, "Promemoria");
        LinearLayout.LayoutParams labelLp = matchWrap();
        labelLp.setMargins(0, dp(16), 0, dp(6));
        label.setLayoutParams(labelLp);
        box.addView(label);
        titleField = field("Titolo promemoria", false);
        box.addView(titleField);
        messageField = field("Nota o link (facoltativo)", true);
        messageField.setMaxLines(3);
        LinearLayout.LayoutParams msgLp = matchWrap();
        msgLp.setMargins(0, dp(10), 0, 0);
        messageField.setLayoutParams(msgLp);
        box.addView(messageField);

        LinearLayout dueRow = new LinearLayout(this);
        dueRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dueLp = matchWrap();
        dueLp.setMargins(0, dp(12), 0, 0);
        dueRow.setLayoutParams(dueLp);
        dateButton = Ui.ghostButton(this, "Data", Ui.TEXT);
        LinearLayout.LayoutParams dateLp = new LinearLayout.LayoutParams(
                0, dp(50), 1.4f);
        dateLp.setMargins(0, 0, 0, 0);
        dateButton.setLayoutParams(dateLp);
        dateButton.setOnClickListener(v -> pickDate());
        dueRow.addView(dateButton);
        timeButton = Ui.ghostButton(this, "Ora", Ui.TEXT);
        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(
                0, dp(50), 1f);
        timeLp.setMargins(dp(8), 0, 0, 0);
        timeButton.setLayoutParams(timeLp);
        timeButton.setOnClickListener(v -> pickTime());
        dueRow.addView(timeButton);
        box.addView(dueRow);
        return box;
    }

    private Button stepButton(String label, int delta) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(20);
        b.setTextColor(Ui.TEXT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(Ui.rounded(this, Ui.TILE, 12, Ui.BORDER));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(44)));
        b.setOnClickListener(v -> {
            quantity = Math.max(1, Math.min(99, quantity + delta));
            quantityView.setText(String.valueOf(quantity));
        });
        return b;
    }

    private void refreshMode() {
        shoppingBox.setVisibility(reminderMode
                ? View.GONE : View.VISIBLE);
        reminderBox.setVisibility(reminderMode
                ? View.VISIBLE : View.GONE);
        styleTab(shoppingTab, !reminderMode);
        styleTab(reminderTab, reminderMode);
        saveButton.setText(reminderMode
                ? "Crea promemoria" : "Aggiungi a spesa");
    }

    private void styleTab(Button tab, boolean selected) {
        tab.setBackground(selected
                ? Ui.gradient(this, 14)
                : Ui.rounded(this, Ui.TILE, 14, Ui.BORDER));
        tab.setTextColor(selected ? Color.WHITE : Ui.MUTED);
        tab.setTypeface(selected
                ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    private void refreshUnits() {
        for (int i = 0; i < unitButtons.length; i++) {
            boolean selected = i == unitIndex;
            unitButtons[i].setBackground(selected
                    ? Ui.gradient(this, 12)
                    : Ui.rounded(this, Ui.TILE, 12, Ui.BORDER));
            unitButtons[i].setTextColor(
                    selected ? Color.WHITE : Ui.MUTED);
            unitButtons[i].setTypeface(selected
                    ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    private void refreshDueButtons() {
        SimpleDateFormat dateFmt = new SimpleDateFormat(
                "EEE d MMM yyyy", Locale.ITALIAN);
        SimpleDateFormat timeFmt = new SimpleDateFormat(
                "HH:mm", Locale.ITALIAN);
        Date due = new Date(dueMillis);
        dateButton.setText(dateFmt.format(due));
        timeButton.setText(timeFmt.format(due));
    }

    private void pickDate() {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(dueMillis);
        new DatePickerDialog(this, (view, year, month, day) -> {
            Calendar picked = Calendar.getInstance();
            picked.setTimeInMillis(dueMillis);
            picked.set(year, month, day);
            dueMillis = picked.getTimeInMillis();
            refreshDueButtons();
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH),
                c.get(Calendar.DAY_OF_MONTH)).show();
    }

    private void pickTime() {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(dueMillis);
        new TimePickerDialog(this, (view, hour, minute) -> {
            Calendar picked = Calendar.getInstance();
            picked.setTimeInMillis(dueMillis);
            picked.set(Calendar.HOUR_OF_DAY, hour);
            picked.set(Calendar.MINUTE, minute);
            picked.set(Calendar.SECOND, 0);
            dueMillis = picked.getTimeInMillis();
            refreshDueButtons();
        }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE),
                true).show();
    }

    private void showError(String message) {
        main.post(() -> {
            errorView.setText(message);
            errorView.setVisibility(message == null || message.isEmpty()
                    ? View.GONE : View.VISIBLE);
        });
    }

    // ------------------------------------------------------------ salvataggio

    private void save() {
        if (saving) {
            return;
        }
        if (!HabixApi.isPaired(this)) {
            showError("Telefono non abbinato: apri Habix Home e "
                    + "abbinalo a Home Assistant, poi riprova.");
            return;
        }
        if (reminderMode) {
            saveReminder();
        } else {
            saveShopping();
        }
    }

    private void setSaving(boolean value, String label) {
        saving = value;
        main.post(() -> {
            saveButton.setEnabled(!value);
            saveButton.setAlpha(value ? 0.55f : 1f);
            if (label != null) {
                saveButton.setText(label);
            }
        });
    }

    private void saveShopping() {
        String name = nameField.getText().toString().trim();
        if (name.isEmpty()) {
            showError("Scrivi il nome dell'articolo: dal testo "
                    + "condiviso non si capisce cosa aggiungere.");
            nameField.requestFocus();
            return;
        }
        if (name.length() > ShareParser.MAX_TITLE) {
            showError("Nome troppo lungo: massimo "
                    + ShareParser.MAX_TITLE + " caratteri.");
            nameField.requestFocus();
            return;
        }
        setSaving(true, "Aggiungo…");
        showError("");
        final int qty = quantity;
        final String unit = UNITS[unitIndex];
        new Thread(() -> {
            try {
                HabixApi.addShopping(this, name, qty, unit);
                Widgets.refreshAll(this);
                // L'API non duplica: se era già in lista resta una
                // sola voce, quindi "in lista" è vero in entrambi
                // i casi.
                setSaving(true, "In lista ✓");
                main.postDelayed(this::finish, 800);
            } catch (Exception e) {
                setSaving(false, "Aggiungi a spesa");
                showError("Non aggiunto: " + e.getMessage());
            }
        }).start();
    }

    private void saveReminder() {
        String title = titleField.getText().toString().trim();
        String message = messageField.getText().toString().trim();
        if (title.isEmpty()) {
            showError("Scrivi il titolo del promemoria.");
            titleField.requestFocus();
            return;
        }
        if (title.length() > ShareParser.MAX_TITLE) {
            showError("Titolo troppo lungo: massimo "
                    + ShareParser.MAX_TITLE + " caratteri.");
            titleField.requestFocus();
            return;
        }
        if (message.length() > 300) {
            showError("Nota troppo lunga: massimo 300 caratteri.");
            messageField.requestFocus();
            return;
        }
        if (dueMillis <= System.currentTimeMillis()) {
            showError("Data e ora sono già passate: scegli un "
                    + "momento futuro.");
            return;
        }
        setSaving(true, "Creo…");
        showError("");
        SimpleDateFormat iso = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US);
        iso.setTimeZone(TimeZone.getDefault());
        final String dueAt = iso.format(new Date(dueMillis));
        new Thread(() -> {
            try {
                JSONObject res = HabixApi.createReminder(
                        this, title, message, dueAt);
                if (!res.optBoolean("ok", true)) {
                    throw new Exception(res.optString("error",
                            "creazione non riuscita"));
                }
                Widgets.refreshAll(this);
                setSaving(true, "Promemoria creato ✓");
                main.postDelayed(this::finish, 800);
            } catch (Exception e) {
                setSaving(false, "Crea promemoria");
                showError("Non creato: " + e.getMessage());
            }
        }).start();
    }
}
