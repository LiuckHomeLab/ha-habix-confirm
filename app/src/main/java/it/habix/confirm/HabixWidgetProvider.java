package it.habix.confirm;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;

/**
 * Base dei widget Habix: ogni aggiornamento (periodico 30 minuti o
 * tocco sul titolo) ridisegna dalla cache e ricarica il bootstrap.
 */
abstract class HabixWidgetProvider extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager manager,
                         int[] appWidgetIds) {
        refreshAsync(context);
    }

    private void refreshAsync(Context context) {
        final PendingResult pending = goAsync();
        try {
            Widgets.refreshAll(context, pending::finish);
        } catch (Exception e) {
            pending.finish();
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (Widgets.ACTION_REFRESH.equals(intent.getAction())) {
            refreshAsync(context);
        } else if (HomeWidgets.ACTION_HOME_ACTION
                .equals(intent.getAction())) {
            final PendingResult pending = goAsync();
            try {
                HomeWidgets.performAction(context, intent,
                        pending::finish);
            } catch (Exception e) {
                pending.finish();
            }
        }
    }

    @Override
    public void onDeleted(Context context, int[] appWidgetIds) {
        for (int id : appWidgetIds) {
            Widgets.clearChoice(context, id);
        }
        super.onDeleted(context, appWidgetIds);
    }
}
