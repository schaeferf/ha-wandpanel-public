package de.schaefer.wandpanel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Startet das Panel nach dem Einschalten.
 *
 * Ab Android 10 blockt das System Activity-Starts aus dem Hintergrund, es
 * sei denn, die App darf "über anderen Apps anzeigen" (Knopf in den
 * Einstellungen des Panels) – oder sie ist als Startbildschirm eingerichtet,
 * dann startet Android sie ohnehin von selbst.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !"android.intent.action.QUICKBOOT_POWERON".equals(a)) return;
        if (!new Prefs(ctx).autostart()) return;
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            ctx.startActivity(i);
        } catch (Exception e) {
            Log.w(MainActivity.TAG, "Autostart nicht möglich: " + e.getMessage());
        }
    }
}
