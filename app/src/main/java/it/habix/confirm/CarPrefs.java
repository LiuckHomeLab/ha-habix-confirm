package it.habix.confirm;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Preferenze Android Auto, locali sul telefono (sezione Auto).
 *
 * Elementi di stato: tutti attivi di default, ma in auto viene
 * mostrato solo ciò che Home Assistant dichiara disponibile
 * (available): senza sorgente configurata niente riga, mai un
 * segnaposto. Shortcut: finché l'utente non sceglie, in auto vanno
 * i primi {@link #MAX_SHORTCUTS} dal bootstrap Habix Shortcuts;
 * dopo la prima scelta vale la lista salvata (anche vuota).
 */
final class CarPrefs {

    static final int MAX_SHORTCUTS = 6;

    static final String ALARM = "alarm";
    static final String LIGHTS = "lights";
    static final String POWER = "power";
    static final String GARAGE = "garage";
    static final String GATE = "gate";
    static final String TEMPERATURES = "temperatures";
    static final String WASTE = "waste";

    /** Chiavi elemento stato, in ordine di presentazione. */
    static final String[] STATE_KEYS = {
            ALARM, LIGHTS, POWER, GARAGE, GATE, TEMPERATURES, WASTE,
    };

    private static final String KEY_STATE_PREFIX = "car_show_";
    private static final String KEY_SHORTCUT_IDS = "car_shortcut_ids";
    private static final String KEY_SHORTCUTS_CHOSEN =
            "car_shortcuts_chosen";

    private CarPrefs() {
    }

    static boolean showState(Context ctx, String key) {
        return HabixApi.prefs(ctx).getBoolean(
                KEY_STATE_PREFIX + key, true);
    }

    static void setShowState(Context ctx, String key, boolean show) {
        HabixApi.prefs(ctx).edit()
                .putBoolean(KEY_STATE_PREFIX + key, show).apply();
    }

    /** Id shortcut esistenti nel bootstrap, in ordine. */
    static List<String> bootstrapIds(JSONArray shortcuts) {
        List<String> ids = new ArrayList<>();
        if (shortcuts == null) {
            return ids;
        }
        for (int i = 0; i < shortcuts.length(); i++) {
            JSONObject item = shortcuts.optJSONObject(i);
            String id = item == null ? "" : item.optString("id", "");
            if (!id.isEmpty() && !ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * Shortcut da mostrare in auto: scelta salvata filtrata sugli
     * esistenti, oppure (mai scelto) i primi MAX_SHORTCUTS.
     */
    static List<String> selectedShortcutIds(Context ctx,
                                            JSONArray shortcuts) {
        List<String> existing = bootstrapIds(shortcuts);
        SharedPreferences prefs = HabixApi.prefs(ctx);
        if (!prefs.getBoolean(KEY_SHORTCUTS_CHOSEN, false)) {
            return new ArrayList<>(existing.subList(
                    0, Math.min(MAX_SHORTCUTS, existing.size())));
        }
        List<String> selected = new ArrayList<>();
        for (String id : storedIds(prefs)) {
            if (existing.contains(id)
                    && selected.size() < MAX_SHORTCUTS) {
                selected.add(id);
            }
        }
        return selected;
    }

    static boolean isShortcutSelected(Context ctx, String id,
                                      JSONArray shortcuts) {
        return selectedShortcutIds(ctx, shortcuts).contains(id);
    }

    /**
     * Attiva/disattiva uno shortcut per l'auto.
     *
     * @return false se si tenta di superare MAX_SHORTCUTS
     */
    static boolean toggleShortcut(Context ctx, String id,
                                  JSONArray shortcuts) {
        List<String> selected = selectedShortcutIds(ctx, shortcuts);
        if (selected.contains(id)) {
            selected.remove(id);
        } else {
            if (selected.size() >= MAX_SHORTCUTS) {
                return false;
            }
            selected.add(id);
        }
        JSONArray stored = new JSONArray();
        for (String selectedId : selected) {
            stored.put(selectedId);
        }
        HabixApi.prefs(ctx).edit()
                .putBoolean(KEY_SHORTCUTS_CHOSEN, true)
                .putString(KEY_SHORTCUT_IDS, stored.toString())
                .apply();
        return true;
    }

    private static List<String> storedIds(SharedPreferences prefs) {
        List<String> ids = new ArrayList<>();
        String raw = prefs.getString(KEY_SHORTCUT_IDS, null);
        if (raw == null) {
            return ids;
        }
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                String id = array.optString(i, "");
                if (!id.isEmpty() && !ids.contains(id)) {
                    ids.add(id);
                }
            }
        } catch (Exception ignored) {
            // Preferenza corrotta: nessuna selezione, mai crash.
        }
        return ids;
    }
}
