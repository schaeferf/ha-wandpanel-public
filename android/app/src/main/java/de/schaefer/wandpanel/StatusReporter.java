package de.schaefer.wandpanel;

import android.util.Log;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Meldet Akkustand & Zustand regelmäßig an Home Assistant – direkt über die
 * REST-API als Entität sensor.&lt;name&gt; (Zustand = Akku in %, alles Weitere
 * als Attribute). Kein MQTT, keine Integration nötig, nur ein langlebiger
 * Zugriffstoken.
 *
 * Nach einem HA-Neustart ist die Entität bis zur nächsten Meldung
 * "unavailable" – dafür meldet die App standardmäßig jede Minute.
 */
class StatusReporter extends Thread {

    private final MainActivity act;
    private final Prefs prefs;
    private final Object lock = new Object();
    private volatile boolean running = true;
    private volatile boolean sofort = false;
    private volatile String letztesErgebnis = "noch keine Meldung";

    StatusReporter(MainActivity act, Prefs prefs) {
        this.act = act;
        this.prefs = prefs;
        setDaemon(true);
        setName("StatusReporter");
    }

    /** Nächste Meldung sofort auslösen (Akku- oder Bildschirmwechsel). */
    void requestNow() {
        synchronized (lock) {
            sofort = true;
            lock.notifyAll();
        }
    }

    void stopReporter() {
        running = false;
        requestNow();
    }

    String lastResult() {
        return letztesErgebnis;
    }

    @Override
    public void run() {
        while (running) {
            int alle = prefs.reportSeconds();
            if (alle > 0 && !prefs.haUrl().isEmpty() && !prefs.haToken().isEmpty()) melden();
            synchronized (lock) {
                try {
                    if (!sofort) lock.wait(alle > 0 ? alle * 1000L : 60_000L);
                } catch (InterruptedException e) {
                    return;
                }
                sofort = false;
            }
        }
    }

    private void melden() {
        HttpURLConnection c = null;
        try {
            JSONObject st = act.statusJson();
            JSONObject attr = new JSONObject();
            attr.put("unit_of_measurement", "%");
            attr.put("device_class", "battery");
            attr.put("state_class", "measurement");
            attr.put("friendly_name", "Wandpanel Akku");
            attr.put("charging", st.optBoolean("charging"));
            attr.put("plugged", st.optString("plugged"));
            attr.put("screen", st.optString("screen"));
            attr.put("brightness", st.optInt("brightness", -1));
            attr.put("page_ok", st.optBoolean("page_ok"));
            attr.put("url", st.optString("url"));
            attr.put("ip", st.optString("ip"));
            attr.put("uptime_s", st.optLong("uptime_s"));
            attr.put("app_version", st.optString("version"));
            attr.put("last_report", jetzt());

            JSONObject body = new JSONObject();
            int akku = st.optInt("battery", -1);
            body.put("state", akku >= 0 ? String.valueOf(akku) : "unknown");
            body.put("attributes", attr);

            String basis = prefs.haUrl().replaceAll("/+$", "");
            URL u = new URL(basis + "/api/states/sensor." + prefs.sensorName());
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod("POST");
            c.setRequestProperty("Authorization", "Bearer " + prefs.haToken());
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            letztesErgebnis = (code == 200 || code == 201 ? "ok" : "HTTP " + code) + " " + jetzt();
        } catch (Exception e) {
            letztesErgebnis = "Fehler: " + e.getMessage() + " " + jetzt();
            Log.w(MainActivity.TAG, "Meldung an HA: " + e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String jetzt() {
        return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.GERMANY).format(new Date());
    }
}
