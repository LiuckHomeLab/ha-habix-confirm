package it.habix.confirm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Al riavvio del telefono riprogramma il controllo aggiornamenti
 * giornaliero e ridisegna i widget dalla cache (i dati si
 * rinfrescano al primo aggiornamento periodico o al tocco).
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || Intent.ACTION_MY_PACKAGE_REPLACED
                        .equals(intent.getAction())) {
            try {
                UpdateCheckJobService.schedule(context);
            } catch (Exception ignored) {
            }
            try {
                // Citofono: token FCM registrato anche dopo boot
                // (no-op nelle build senza Firebase).
                DoorbellPush.registerTokenIfPaired(context);
            } catch (Exception ignored) {
            }
            try {
                Widgets.updateAllViews(
                        context.getApplicationContext());
            } catch (Exception ignored) {
            }
        }
    }
}
