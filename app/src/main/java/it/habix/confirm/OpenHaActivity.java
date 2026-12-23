package it.habix.confirm;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Tocco widget: apre Home Assistant Companion (non il browser) sul
 * percorso richiesto tramite deep link ufficiale
 * homeassistant://navigate/... Solo se Companion non è installata
 * si ripiega sulla pagina web della stessa istanza.
 */
public class OpenHaActivity extends Activity {

    static final String EXTRA_PATH = "ha_path";
    private static final String COMPANION_PACKAGE =
            "io.homeassistant.companion.android";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String path = getIntent().getStringExtra(EXTRA_PATH);
        if (path == null || !path.startsWith("/")) {
            path = "/dashboard-home-ui";
        }
        Intent companion = new Intent(Intent.ACTION_VIEW,
                Uri.parse("homeassistant://navigate" + path
                        + "?server=default"));
        companion.setPackage(COMPANION_PACKAGE);
        companion.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(companion);
        } catch (ActivityNotFoundException | SecurityException e) {
            String base = HabixApi.baseUrl(this);
            if (!base.isEmpty()) {
                try {
                    Intent web = new Intent(Intent.ACTION_VIEW,
                            Uri.parse(base + path));
                    web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(web);
                    Toast.makeText(this,
                            "App Home Assistant non trovata: "
                                    + "apro la pagina web.",
                            Toast.LENGTH_LONG).show();
                } catch (Exception ignored) {
                    openHabixHome();
                }
            } else {
                openHabixHome();
            }
        }
        finish();
    }

    private void openHabixHome() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(intent);
    }
}
