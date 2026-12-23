package it.habix.confirm;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Mini finestra trasparente di inserimento spesa, sopra la home:
 * campo focalizzato con tastiera, suggerimenti live dal catalogo,
 * dettatura vocale, quantità e unità. Un errore non cancella mai
 * il testo scritto; Annulla/indietro chiude senza aggiungere.
 */
public class ShoppingAddActivity extends Activity {

    private static final int REQUEST_VOICE = 41;
    private static final String[] UNITS = {"pz", "kg", "conf."};

    private final Handler main = new Handler(Looper.getMainLooper());
    private EditText nameField;
    private LinearLayout suggestionsBox;
    private TextView errorView;
    private TextView quantityView;
    private Button addButton;
    private final Button[] unitButtons = new Button[UNITS.length];
    private int quantity = 1;
    private int unitIndex = 0;
    private boolean adding;
    private int suggestionsSeq;

    private final Runnable suggestionsRunnable = () ->
            fetchSuggestions(nameField.getText().toString().trim());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(
                new ColorDrawable(Color.TRANSPARENT));
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                        | WindowManager.LayoutParams
                        .SOFT_INPUT_ADJUST_RESIZE);
        buildUi();
        nameField.requestFocus();
        // Suggerimenti dal catalogo anche a campo vuoto.
        main.postDelayed(suggestionsRunnable, 250);
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }

    private void buildUi() {
        // Velo scuro sopra la home; tocco fuori dalla card = chiudi.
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
        ImageView cart = new ImageView(this);
        cart.setImageResource(R.drawable.ic_cart);
        cart.setLayoutParams(new LinearLayout.LayoutParams(dp(26), dp(26)));
        header.addView(cart);
        TextView title = Ui.text(this, "Aggiungi alla lista", 19,
                Ui.TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(10), 0, 0, 0);
        title.setLayoutParams(titleLp);
        header.addView(title);
        card.addView(header);

        // Campo + dettatura vocale
        LinearLayout fieldRow = new LinearLayout(this);
        fieldRow.setOrientation(LinearLayout.HORIZONTAL);
        fieldRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(14), 0, 0);
        fieldRow.setLayoutParams(rowLp);
        nameField = new EditText(this);
        nameField.setHint("Cosa aggiungere?");
        nameField.setTextColor(Ui.TEXT);
        nameField.setHintTextColor(Ui.FAINT);
        nameField.setTextSize(17);
        nameField.setSingleLine(true);
        nameField.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        nameField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        nameField.setBackground(Ui.rounded(this, Ui.INPUT, 12, Ui.BORDER));
        nameField.setPadding(dp(16), dp(14), dp(16), dp(14));
        nameField.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        nameField.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                add();
                return true;
            }
            return false;
        });
        nameField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start,
                                          int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start,
                                      int before, int count) {
                main.removeCallbacks(suggestionsRunnable);
                main.postDelayed(suggestionsRunnable, 300);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        fieldRow.addView(nameField);

        LinearLayout voice = new LinearLayout(this);
        voice.setOrientation(LinearLayout.VERTICAL);
        voice.setGravity(Gravity.CENTER);
        voice.setBackground(Ui.rounded(this, Ui.TILE, 12, Ui.BORDER));
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                dp(58), dp(54));
        voiceLp.setMargins(dp(10), 0, 0, 0);
        voice.setLayoutParams(voiceLp);
        ImageView mic = new ImageView(this);
        mic.setImageResource(R.drawable.ic_mic);
        mic.setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(24)));
        voice.addView(mic);
        voice.addView(Ui.text(this, "Detta", 11, Ui.MUTED, false));
        voice.setOnClickListener(v -> startVoice());
        fieldRow.addView(voice);
        card.addView(fieldRow);

        // Suggerimenti live (massimo 5 righe, scorrevoli se serve)
        suggestionsBox = new LinearLayout(this);
        suggestionsBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView suggestionsScroll = new ScrollView(this);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollLp.setMargins(0, dp(6), 0, 0);
        suggestionsScroll.setLayoutParams(scrollLp);
        suggestionsScroll.addView(suggestionsBox);
        card.addView(suggestionsScroll);

        // Quantità stepper + unità
        LinearLayout qtyRow = new LinearLayout(this);
        qtyRow.setOrientation(LinearLayout.HORIZONTAL);
        qtyRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams qtyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        qtyLp.setMargins(0, dp(14), 0, 0);
        qtyRow.setLayoutParams(qtyLp);
        TextView qtyLabel = Ui.text(this, "Quantità", 14, Ui.MUTED, false);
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
        card.addView(qtyRow);

        LinearLayout unitRow = new LinearLayout(this);
        unitRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams unitLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        unitLp.setMargins(0, dp(10), 0, 0);
        unitRow.setLayoutParams(unitLp);
        for (int i = 0; i < UNITS.length; i++) {
            final int index = i;
            Button b = new Button(this);
            b.setText(UNITS[i]);
            b.setAllCaps(false);
            b.setTextSize(15);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, dp(44), 1f);
            if (i > 0) {
                lp.setMargins(dp(8), 0, 0, 0);
            }
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                unitIndex = index;
                refreshUnits();
            });
            unitButtons[i] = b;
            unitRow.addView(b);
        }
        card.addView(unitRow);
        refreshUnits();

        errorView = Ui.text(this, "", 14, Ui.WARN, false);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        errLp.setMargins(0, dp(12), 0, 0);
        errorView.setLayoutParams(errLp);
        errorView.setVisibility(View.GONE);
        card.addView(errorView);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.setMargins(0, dp(6), 0, 0);
        actions.setLayoutParams(actLp);
        Button cancel = Ui.ghostButton(this, "Annulla", Ui.TEXT);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                0, dp(54), 1f);
        cancelLp.setMargins(0, dp(10), 0, 0);
        cancel.setLayoutParams(cancelLp);
        cancel.setOnClickListener(v -> finish());
        actions.addView(cancel);
        addButton = Ui.primaryButton(this, "Aggiungi");
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                0, dp(54), 1.4f);
        addLp.setMargins(dp(10), dp(10), 0, 0);
        addButton.setLayoutParams(addLp);
        addButton.setOnClickListener(v -> add());
        actions.addView(addButton);
        card.addView(actions);

        veil.addView(card);
        setContentView(veil);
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

    private void showError(String message) {
        main.post(() -> {
            errorView.setText(message);
            errorView.setVisibility(message == null || message.isEmpty()
                    ? View.GONE : View.VISIBLE);
        });
    }

    // ---------------------------------------------------------- suggerimenti

    private void fetchSuggestions(String query) {
        if (!HabixApi.isPaired(this)) {
            return;
        }
        final int seq = ++suggestionsSeq;
        new Thread(() -> {
            try {
                JSONObject res = HabixApi.suggestions(this, query);
                JSONArray list = res.optJSONArray("suggestions");
                main.post(() -> {
                    if (seq == suggestionsSeq && !isFinishing()) {
                        showSuggestions(list);
                    }
                });
            } catch (Exception e) {
                // I suggerimenti sono un aiuto: se il backend non
                // risponde si scrive a mano, senza bloccare la finestra.
                main.post(() -> {
                    if (seq == suggestionsSeq && !isFinishing()) {
                        showSuggestions(null);
                    }
                });
            }
        }).start();
    }

    private void showSuggestions(JSONArray list) {
        suggestionsBox.removeAllViews();
        if (list == null || list.length() == 0) {
            return;
        }
        suggestionsBox.addView(Ui.sectionLabel(this,
                "Suggerimenti dal catalogo"));
        int shown = 0;
        for (int i = 0; i < list.length() && shown < 5; i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String name = item.optString("name", "");
            if (name.isEmpty()) {
                continue;
            }
            shown++;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(Ui.rounded(this, Ui.TILE, 12, Ui.BORDER));
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(6), 0, 0);
            row.setLayoutParams(lp);
            TextView nameView = Ui.text(this, name, 15, Ui.TEXT, false);
            nameView.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(nameView);
            String meta = item.optString("category", "");
            if (!meta.isEmpty()) {
                row.addView(Ui.text(this, meta, 12, Ui.FAINT, false));
            }
            row.setOnClickListener(v -> {
                nameField.setText(name);
                nameField.setSelection(name.length());
                nameField.requestFocus();
            });
            suggestionsBox.addView(row);
        }
    }

    // ---------------------------------------------------------------- voce

    private void startVoice() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                Locale.ITALIAN.toLanguageTag());
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT,
                "Di' cosa aggiungere");
        if (intent.resolveActivity(getPackageManager()) == null) {
            showError("Dettatura vocale non disponibile su questo "
                    + "telefono: scrivi il nome qui sopra.");
            return;
        }
        try {
            startActivityForResult(intent, REQUEST_VOICE);
        } catch (Exception e) {
            showError("Dettatura vocale non disponibile su questo "
                    + "telefono: scrivi il nome qui sopra.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_VOICE || resultCode != RESULT_OK
                || data == null) {
            return;
        }
        ArrayList<String> results = data.getStringArrayListExtra(
                RecognizerIntent.EXTRA_RESULTS);
        if (results != null && !results.isEmpty()
                && !results.get(0).trim().isEmpty()) {
            String spoken = results.get(0).trim();
            nameField.setText(spoken);
            nameField.setSelection(spoken.length());
            showError("");
        }
        nameField.requestFocus();
    }

    // ------------------------------------------------------------ aggiunta

    private void add() {
        if (adding) {
            return;
        }
        String name = nameField.getText().toString().trim();
        if (name.isEmpty()) {
            showError("Scrivi cosa aggiungere alla lista.");
            nameField.requestFocus();
            return;
        }
        if (!HabixApi.isPaired(this)) {
            showError("Telefono non abbinato: apri Habix Home Suite "
                    + "e abbinalo a Home Assistant.");
            return;
        }
        adding = true;
        addButton.setEnabled(false);
        addButton.setAlpha(0.55f);
        addButton.setText("Aggiungo…");
        showError("");
        final int qty = quantity;
        final String unit = UNITS[unitIndex];
        new Thread(() -> {
            try {
                JSONObject res = HabixApi.addShopping(this, name, qty, unit);
                // Aggiorna subito la cache spesa del widget con la
                // risposta, poi ricarica tutto dal bootstrap.
                JSONObject shopping = res.optJSONObject("shopping");
                JSONObject boot = Widgets.cachedBootstrap(this);
                if (shopping != null && boot != null) {
                    JSONObject cached = boot.optJSONObject("shopping");
                    if (cached == null) {
                        cached = new JSONObject();
                        boot.put("shopping", cached);
                    }
                    cached.put("available", true);
                    if (shopping.has("count")) {
                        cached.put("count", shopping.optInt("count"));
                    }
                    if (shopping.has("recent")) {
                        cached.put("recent",
                                shopping.optJSONArray("recent"));
                    }
                    Widgets.storeBootstrap(this, boot);
                }
                Widgets.refreshAll(this);
                main.post(() -> {
                    addButton.setText("Aggiunto ✓");
                    main.postDelayed(this::finish, 650);
                });
            } catch (Exception e) {
                // Testo mai cancellato: si corregge e si riprova.
                adding = false;
                main.post(() -> {
                    addButton.setEnabled(true);
                    addButton.setAlpha(1f);
                    addButton.setText("Aggiungi");
                });
                showError("Non aggiunto: " + e.getMessage());
            }
        }).start();
    }
}
