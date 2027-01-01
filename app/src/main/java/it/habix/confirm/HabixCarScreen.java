package it.habix.confirm;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.MessageTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.SectionedItemList;
import androidx.car.app.model.Template;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Schermata Android Auto Habix: shortcut scelti sul telefono
 * (sezione Auto, max 6) e stato casa.
 *
 * Dati veri, niente segnaposto: una riga di stato compare solo se
 * l'utente l'ha lasciata attiva nella sezione Auto E Home
 * Assistant la dichiara available (sorgente configurata e stato
 * noto). Elemento senza sorgente = nessuna riga. Errori di rete o
 * backend dichiarati in chiaro, con gli ultimi dati noti se ci
 * sono.
 *
 * Aggiornamento: all'apertura/ritorno in primo piano (onResume) e
 * poll leggero ogni 30 secondi finché la schermata è visibile.
 * Tocco shortcut = schermata di conferma, poi esecuzione con
 * esito (ShortcutConfirmScreen).
 */
final class HabixCarScreen extends Screen
        implements DefaultLifecycleObserver {

    private static final long POLL_MS = 30000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean resumed;
    private boolean refreshInFlight;
    private boolean loadedOnce;
    private JSONObject homePayload;
    private JSONObject bootstrap;
    private String homeError = "";
    private String bootstrapError = "";

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!resumed) {
                return;
            }
            refresh();
            main.postDelayed(this, POLL_MS);
        }
    };

    HabixCarScreen(@NonNull CarContext carContext) {
        super(carContext);
        homePayload = HomeWidgets.cachedHome(carContext);
        bootstrap = Widgets.cachedBootstrap(carContext);
        getLifecycle().addObserver(this);
    }

    @Override
    public void onResume(@NonNull LifecycleOwner owner) {
        resumed = true;
        refresh();
        main.removeCallbacks(pollRunnable);
        main.postDelayed(pollRunnable, POLL_MS);
    }

    @Override
    public void onPause(@NonNull LifecycleOwner owner) {
        resumed = false;
        main.removeCallbacks(pollRunnable);
    }

    // ------------------------------------------------------------ dati

    private void refresh() {
        Context ctx = getCarContext();
        if (refreshInFlight || !HabixApi.isPaired(ctx)) {
            return;
        }
        refreshInFlight = true;
        new Thread(() -> {
            String newHomeError = "";
            String newBootstrapError = "";
            JSONObject newHome = null;
            JSONObject newBootstrap = null;
            try {
                newHome = HabixApi.home(ctx);
                HomeWidgets.storeHome(ctx, newHome);
            } catch (Exception e) {
                newHomeError = messageOf(e);
                if (e instanceof HabixApi.ApiException) {
                    HomeWidgets.storeHomeError(
                            ctx, ((HabixApi.ApiException) e).code);
                }
            }
            try {
                newBootstrap = HabixApi.bootstrap(ctx);
                Widgets.storeBootstrap(ctx, newBootstrap);
            } catch (Exception e) {
                newBootstrapError = e instanceof HabixApi.ApiException
                        && ((HabixApi.ApiException) e).code == 404
                        ? "Habix Shortcuts non disponibile in "
                                + "Home Assistant."
                        : messageOf(e);
            }
            JSONObject finalHome = newHome;
            JSONObject finalBootstrap = newBootstrap;
            String finalHomeError = newHomeError;
            String finalBootstrapError = newBootstrapError;
            main.post(() -> {
                refreshInFlight = false;
                loadedOnce = true;
                if (finalHome != null) {
                    homePayload = finalHome;
                }
                if (finalBootstrap != null) {
                    bootstrap = finalBootstrap;
                }
                homeError = finalHomeError;
                bootstrapError = finalBootstrapError;
                invalidate();
            });
        }).start();
    }

    private static String messageOf(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty()
                ? "Home Assistant non raggiungibile." : message;
    }

    // -------------------------------------------------------- template

    @NonNull
    @Override
    public Template onGetTemplate() {
        Context ctx = getCarContext();
        if (!HabixApi.isPaired(ctx)) {
            return new MessageTemplate.Builder(
                    "Telefono non abbinato: apri Habix Home sul "
                            + "telefono e abbinalo in Impostazioni, "
                            + "poi torna qui.")
                    .setTitle("Habix")
                    .setHeaderAction(Action.APP_ICON)
                    .build();
        }
        ListTemplate.Builder builder = new ListTemplate.Builder()
                .setTitle("Habix")
                .setHeaderAction(Action.APP_ICON)
                .addAction(new Action.Builder()
                        .setTitle("Aggiorna")
                        .setIcon(icon(R.drawable.ic_refresh))
                        .setOnClickListener(() -> {
                            refresh();
                            CarToast.makeText(getCarContext(),
                                    "Aggiornamento…",
                                    CarToast.LENGTH_SHORT).show();
                        })
                        .build());
        if (!loadedOnce && homePayload == null && bootstrap == null) {
            return builder.setLoading(true).build();
        }
        boolean anySection = false;
        ItemList shortcuts = shortcutItems(ctx);
        if (shortcuts != null) {
            builder.addSectionedList(
                    SectionedItemList.create(shortcuts, "Shortcut"));
            anySection = true;
        }
        ItemList home = homeItems(ctx);
        if (home != null) {
            builder.addSectionedList(
                    SectionedItemList.create(home, "Casa"));
            anySection = true;
        }
        if (!anySection) {
            // Niente da mostrare davvero: lo si dice, senza righe
            // finte per elementi senza sorgente.
            ItemList.Builder empty = new ItemList.Builder();
            empty.addItem(new Row.Builder()
                    .setTitle("Niente da mostrare")
                    .addText("Scegli shortcut ed elementi nella "
                            + "sezione Auto dell'app sul telefono. "
                            + "Gli elementi senza sorgente in Home "
                            + "Assistant non vengono mostrati.")
                    .setImage(icon(R.drawable.ic_car))
                    .build());
            builder.setSingleList(empty.build());
        }
        return builder.build();
    }

    private CarIcon icon(int drawableRes) {
        return new CarIcon.Builder(IconCompat.createWithResource(
                getCarContext(), drawableRes)).build();
    }

    private Row row(String title, String text, int drawableRes) {
        Row.Builder builder = new Row.Builder()
                .setTitle(title)
                .setImage(icon(drawableRes));
        if (text != null && !text.isEmpty()) {
            builder.addText(text);
        }
        return builder.build();
    }

    // -------------------------------------------------------- shortcut

    private ItemList shortcutItems(Context ctx) {
        JSONArray shortcuts = bootstrap == null ? null
                : bootstrap.optJSONArray("shortcuts");
        List<JSONObject> selected = new ArrayList<>();
        if (shortcuts != null) {
            List<String> ids = CarPrefs.selectedShortcutIds(
                    ctx, shortcuts);
            for (String id : ids) {
                for (int i = 0; i < shortcuts.length(); i++) {
                    JSONObject item = shortcuts.optJSONObject(i);
                    if (item != null && id.equals(
                            item.optString("id", ""))) {
                        selected.add(item);
                        break;
                    }
                }
            }
        }
        if (selected.isEmpty() && bootstrapError.isEmpty()
                && (shortcuts == null || shortcuts.length() == 0)) {
            // Nessuno shortcut in HA: sezione assente, non vuota.
            return null;
        }
        ItemList.Builder list = new ItemList.Builder();
        for (JSONObject item : selected) {
            String name = item.optString("name", "Shortcut");
            StringBuilder text = new StringBuilder();
            int steps = item.optInt("steps_count", 0);
            if (steps > 0) {
                text.append(steps)
                        .append(steps == 1 ? " passo" : " passi");
            }
            if (item.optBoolean("requires_fingerprint", false)) {
                if (text.length() > 0) {
                    text.append(" · ");
                }
                text.append("conferma identità sul telefono");
            }
            list.addItem(new Row.Builder()
                    .setTitle(name)
                    .addText(text.length() == 0
                            ? "Tocca per eseguire" : text.toString())
                    .setImage(icon(R.drawable.ic_shortcut))
                    .setBrowsable(true)
                    .setOnClickListener(() -> getScreenManager().push(
                            new ShortcutConfirmScreen(
                                    getCarContext(), item)))
                    .build());
        }
        if (selected.isEmpty()) {
            if (!bootstrapError.isEmpty()) {
                list.addItem(row("Shortcut non disponibili",
                        bootstrapError, R.drawable.ic_shortcut));
            } else {
                list.addItem(row("Nessuno shortcut scelto",
                        "Scegline fino a " + CarPrefs.MAX_SHORTCUTS
                                + " nella sezione Auto sul telefono.",
                        R.drawable.ic_shortcut));
            }
        }
        return list.build();
    }

    // ------------------------------------------------------------ casa

    private JSONObject carSection() {
        if (homePayload == null) {
            return null;
        }
        JSONObject car = homePayload.optJSONObject("car");
        if (car != null) {
            return car;
        }
        // Backend precedente ad Android Auto: home con allarme e
        // basculante, rifiuti a parte. Le sorgenti nuove restano
        // assenti (nessuna riga), senza inventarle.
        JSONObject home = homePayload.optJSONObject("home");
        if (home == null) {
            return null;
        }
        try {
            JSONObject merged = new JSONObject(home.toString());
            JSONObject waste = homePayload.optJSONObject("waste");
            if (waste != null) {
                merged.put("waste", waste);
            }
            return merged;
        } catch (Exception e) {
            return home;
        }
    }

    private static JSONObject availableSection(JSONObject car,
                                               String key) {
        JSONObject section = car == null ? null
                : car.optJSONObject(key);
        return section != null
                && section.optBoolean("available", false)
                ? section : null;
    }

    private ItemList homeItems(Context ctx) {
        JSONObject car = carSection();
        ItemList.Builder list = new ItemList.Builder();
        int rows = 0;
        if (!homeError.isEmpty()) {
            list.addItem(row(
                    car == null ? "Casa non raggiungibile"
                            : "Dati non aggiornati",
                    homeError, R.drawable.ic_home));
            rows++;
        }
        if (car == null) {
            return rows > 0 ? list.build() : null;
        }
        JSONObject alarm = availableSection(car, "alarm");
        if (alarm != null && CarPrefs.showState(ctx, CarPrefs.ALARM)) {
            list.addItem(row("Allarme",
                    alarm.optString("label", ""), R.drawable.ic_lock));
            rows++;
        }
        JSONObject lights = availableSection(car, "lights");
        if (lights != null
                && CarPrefs.showState(ctx, CarPrefs.LIGHTS)) {
            String text = lights.optString("label", "");
            JSONArray names = lights.optJSONArray("on_names");
            if (names != null && names.length() > 0) {
                StringBuilder joined = new StringBuilder();
                for (int i = 0; i < names.length(); i++) {
                    if (joined.length() > 0) {
                        joined.append(", ");
                    }
                    joined.append(names.optString(i, ""));
                }
                text = text + " · " + joined;
            }
            list.addItem(row("Luci", text, R.drawable.ic_light));
            rows++;
        }
        JSONObject power = availableSection(car, "power");
        if (power != null && CarPrefs.showState(ctx, CarPrefs.POWER)) {
            list.addItem(row("Consumo",
                    power.optString("label", ""),
                    R.drawable.ic_power));
            rows++;
        }
        JSONObject garage = availableSection(car, "garage");
        if (garage != null
                && CarPrefs.showState(ctx, CarPrefs.GARAGE)) {
            list.addItem(row("Basculante",
                    garage.optString("label", ""),
                    R.drawable.ic_garage));
            rows++;
        }
        JSONObject gate = availableSection(car, "gate");
        if (gate != null && CarPrefs.showState(ctx, CarPrefs.GATE)) {
            list.addItem(row("Cancelletto",
                    gate.optString("label", ""), R.drawable.ic_gate));
            rows++;
        }
        JSONObject temperatures = availableSection(
                car, "temperatures");
        if (temperatures != null && CarPrefs.showState(
                ctx, CarPrefs.TEMPERATURES)) {
            JSONArray items = temperatures.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null || !item.optBoolean(
                            "available", false)) {
                        continue;
                    }
                    list.addItem(row(
                            item.optString("name", "Temperatura"),
                            item.optString("label", ""),
                            R.drawable.ic_thermostat));
                    rows++;
                }
            }
        }
        JSONObject waste = availableSection(car, "waste");
        if (waste != null && CarPrefs.showState(ctx, CarPrefs.WASTE)) {
            String text = wasteText(waste);
            if (!text.isEmpty()) {
                list.addItem(row("Rifiuti", text,
                        R.drawable.ic_trash));
                rows++;
            }
        }
        return rows > 0 ? list.build() : null;
    }

    /** "Domani · umido · carta", dalla forma Waste Collection. */
    private static String wasteText(JSONObject waste) {
        JSONObject next = waste.optJSONObject("next");
        if (next == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        String label = next.optString("label", "");
        if (!label.isEmpty()) {
            text.append(label);
        }
        JSONArray types = next.optJSONArray("types");
        boolean diapers = next.optBoolean("diapers", false);
        if (types != null) {
            for (int i = 0; i < types.length(); i++) {
                JSONObject type = types.optJSONObject(i);
                String name = type == null ? ""
                        : type.optString("label",
                                type.optString("name",
                                        type.optString("type", "")));
                if (name.isEmpty()) {
                    continue;
                }
                if (name.toLowerCase(Locale.ITALIAN)
                        .contains("pannolin")) {
                    diapers = false;
                }
                if (text.length() > 0) {
                    text.append(" · ");
                }
                text.append(name.toLowerCase(Locale.ITALIAN));
            }
        }
        if (diapers) {
            if (text.length() > 0) {
                text.append(" · ");
            }
            text.append("pannolini");
        }
        String state = next.optString("state", "");
        if ("fuori".equals(state)) {
            text.append(" · bidone fuori");
        } else if ("ritirato".equals(state)) {
            text.append(" · ritirato");
        }
        return text.toString();
    }

    // ------------------------------------------------- conferma/esito

    /**
     * Conferma prima di eseguire: MessageTemplate con Esegui /
     * indietro, poi esito reale da runShortcut + poll runStatus,
     * come la card shortcut sul telefono. Shortcut con conferma
     * identità: la richiesta arriva sul telefono (qui si dichiara
     * l'attesa, niente prompt improvvisati in auto).
     */
    static final class ShortcutConfirmScreen extends Screen
            implements DefaultLifecycleObserver {

        private static final long RUN_POLL_MS = 1500;
        private static final long RUN_MAX_MS = 120000;

        private final Handler main =
                new Handler(Looper.getMainLooper());
        private final String shortcutId;
        private final String shortcutName;
        private final boolean requiresFingerprint;
        private boolean started;
        private boolean finished;
        private boolean resumed;
        private String runId = "";
        private long startedAt;
        private String message;

        private final Runnable pollRunnable = new Runnable() {
            @Override
            public void run() {
                poll();
            }
        };

        ShortcutConfirmScreen(@NonNull CarContext carContext,
                              JSONObject shortcut) {
            super(carContext);
            shortcutId = shortcut.optString("id", "");
            shortcutName = shortcut.optString("name", "Shortcut");
            requiresFingerprint = shortcut.optBoolean(
                    "requires_fingerprint", false);
            message = "Eseguire «" + shortcutName + "»?"
                    + (requiresFingerprint
                            ? "\nRichiede la conferma identità sul "
                                    + "telefono: confermala solo "
                                    + "quando puoi farlo in sicurezza."
                            : "");
            getLifecycle().addObserver(this);
        }

        @Override
        public void onResume(@NonNull LifecycleOwner owner) {
            resumed = true;
            if (started && !finished) {
                main.removeCallbacks(pollRunnable);
                main.postDelayed(pollRunnable, RUN_POLL_MS);
            }
        }

        @Override
        public void onPause(@NonNull LifecycleOwner owner) {
            resumed = false;
            main.removeCallbacks(pollRunnable);
        }

        @NonNull
        @Override
        public Template onGetTemplate() {
            MessageTemplate.Builder builder =
                    new MessageTemplate.Builder(message)
                            .setTitle(shortcutName)
                            .setHeaderAction(Action.BACK)
                            .setIcon(new CarIcon.Builder(
                                    IconCompat.createWithResource(
                                            getCarContext(),
                                            R.drawable.ic_shortcut))
                                    .build());
            if (!started) {
                builder.addAction(new Action.Builder()
                        .setTitle("Esegui")
                        .setOnClickListener(this::startRun)
                        .build());
            } else if (finished) {
                builder.addAction(new Action.Builder()
                        .setTitle("Torna")
                        .setOnClickListener(
                                () -> getScreenManager().pop())
                        .build());
            }
            return builder.build();
        }

        private void setMessage(String text) {
            message = text;
            main.post(this::invalidate);
        }

        private void startRun() {
            if (started) {
                return;
            }
            started = true;
            startedAt = System.currentTimeMillis();
            setMessage("Avvio in Home Assistant…");
            Context ctx = getCarContext();
            new Thread(() -> {
                try {
                    JSONObject result =
                            HabixApi.runShortcut(ctx, shortcutId);
                    runId = result.optString("run_id", "");
                    boolean awaiting = result.optBoolean(
                            "requires_fingerprint", false)
                            || "awaiting_fingerprint".equals(
                                    result.optString("state", ""));
                    setMessage(awaiting
                            ? "In attesa della conferma identità "
                                    + "sul telefono. Se annulli, "
                                    + "non parte niente."
                            : "In esecuzione…");
                    main.postDelayed(pollRunnable, 600);
                } catch (Exception e) {
                    finished = true;
                    setMessage("Non avviato: " + messageOf(e));
                }
            }).start();
        }

        private void poll() {
            if (finished || !resumed) {
                return;
            }
            if (System.currentTimeMillis() - startedAt > RUN_MAX_MS) {
                finished = true;
                setMessage("Ancora in corso in Home Assistant: "
                        + "l'esecuzione continua in casa.");
                return;
            }
            if (runId.isEmpty()) {
                main.postDelayed(pollRunnable, RUN_POLL_MS);
                return;
            }
            Context ctx = getCarContext();
            new Thread(() -> {
                try {
                    JSONObject run = HabixApi.runStatus(ctx, runId);
                    main.post(() -> applyRun(run));
                } catch (HabixApi.ApiException e) {
                    if (e.code == 404) {
                        finished = true;
                        setMessage("Esecuzione non trovata in "
                                + "Home Assistant.");
                    } else {
                        main.postDelayed(pollRunnable, RUN_POLL_MS);
                    }
                } catch (Exception e) {
                    main.postDelayed(pollRunnable, RUN_POLL_MS);
                }
            }).start();
        }

        private void applyRun(JSONObject run) {
            if (finished) {
                return;
            }
            String state = run.optString("state", "");
            String runMessage = run.optString("message", "");
            if ("awaiting_fingerprint".equals(state)) {
                setMessage("In attesa della conferma identità sul "
                        + "telefono. Se annulli, non parte niente.");
                main.postDelayed(pollRunnable, RUN_POLL_MS);
                return;
            }
            if ("running".equals(state)) {
                setMessage(runMessage.isEmpty()
                        ? "In esecuzione…" : runMessage);
                main.postDelayed(pollRunnable, RUN_POLL_MS);
                return;
            }
            finished = true;
            Widgets.refreshAll(getCarContext());
            if ("completed".equals(state)) {
                setMessage(runMessage.isEmpty()
                        ? shortcutName + ": fatto ✓" : runMessage);
            } else if ("completed_with_errors".equals(state)) {
                setMessage(runMessage.isEmpty()
                        ? shortcutName + ": completato con errori. "
                                + "Controlla sul telefono."
                        : runMessage);
            } else if ("denied".equals(state)) {
                setMessage(runMessage.isEmpty()
                        ? "Conferma annullata: nessuno passo "
                                + "eseguito." : runMessage);
            } else if ("expired".equals(state)) {
                setMessage(runMessage.isEmpty()
                        ? "Richiesta scaduta: nessuno passo "
                                + "eseguito." : runMessage);
            } else {
                setMessage(runMessage.isEmpty()
                        ? shortcutName + ": non riuscito. "
                                + "Controlla sul telefono."
                        : runMessage);
            }
        }
    }
}
