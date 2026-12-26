package de.schaefer.wandpanel;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/** Alle Einstellungen der App, mit neutralen Vorgaben. */
public class Prefs {

    /** Name der SharedPreferences-Datei. Nicht privat, weil die Activity sie
        schon in attachBaseContext liest - dort gibt es noch kein Prefs. */
    public static final String NAME = "wandpanel";
    private static final java.util.List<String> ORIENTIERUNGEN =
            java.util.Arrays.asList("landscape", "portrait", "auto");
    private static final String SENSOR_VORGABE = "wandpanel_akku";
    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE);
        if (serverToken().isEmpty()) {
            // Beim ersten Start ein zufälliges Token vergeben, damit die
            // Fernsteuerung nie ungeschützt im Netz steht.
            sp.edit().putString("server_token", zufall(10)).apply();
        }
    }

    // ---- Anzeige ----------------------------------------------------------
    /** Leer, solange nichts eingerichtet ist – dann öffnet die App die Einstellungen. */
    public String dashboardUrl() { return sp.getString("dashboard_url", ""); }
    public void setDashboardUrl(String v) { sp.edit().putString("dashboard_url", v.trim()).apply(); }

    /** "landscape", "portrait" oder "auto". */
    public String orientation() {
        String o = sp.getString("orientation", "landscape");
        return ORIENTIERUNGEN.contains(o) ? o : "landscape";
    }

    /** HA-Seitenleiste im Panel dauerhaft einklappen. */
    public boolean kiosk() { return sp.getBoolean("kiosk", true); }

    /** Helle Darstellung erzwingen, statt dem Android-Nachtmodus zu folgen. */
    public boolean hell() { return sp.getBoolean("hell", true); }

    /** Web-Debugging per USB/adb (chrome://inspect). Ab Werk aus, weil darüber
        die angemeldete HA-Sitzung zugänglich ist. */
    public boolean webDebug() { return sp.getBoolean("web_debug", false); }

    /** 0..100, -1 = Systemhelligkeit. */
    public int brightness() { return sp.getInt("brightness", -1); }
    public void setBrightness(int v) { sp.edit().putInt("brightness", v).apply(); }

    /** Minuten ohne Berührung bis der Bildschirm schwarz wird, 0 = nie. */
    public int dimMinutes() { return sp.getInt("dim_minutes", 10); }

    /** Seite alle n Stunden neu laden (WebView-Hygiene), 0 = nie. */
    public int reloadHours() { return sp.getInt("reload_hours", 24); }

    public boolean autostart() { return sp.getBoolean("autostart", true); }

    // ---- Home Assistant: Akkustand melden --------------------------------
    public String haUrl() { return sp.getString("ha_url", ""); }
    public String haToken() { return sp.getString("ha_token", ""); }
    public String sensorName() { return sp.getString("sensor_name", SENSOR_VORGABE); }
    public int reportSeconds() { return sp.getInt("report_seconds", 60); }

    // ---- Fernsteuerung (kleiner HTTP-Server) -----------------------------
    public int serverPort() { return sp.getInt("server_port", 2323); }
    public String serverToken() { return sp.getString("server_token", ""); }

    // ---- Sammel-Speichern aus dem Einstellungsdialog ---------------------
    public void save(String dashboardUrl, String haUrl, String haToken, String sensorName,
                     int reportSeconds, int dimMinutes, int brightness, int serverPort,
                     String serverToken, int reloadHours, String orientation, boolean autostart,
                     boolean kiosk, boolean hell, boolean webDebug) {
        // Ein leeres Token würde die Fernsteuerung für jeden im WLAN öffnen –
        // dann lieber ein neues vergeben (steht danach im Einstellungsdialog).
        String tok = serverToken.trim();
        if (tok.isEmpty()) tok = zufall(10);
        // Tippfehler in der Ausrichtung sollen sichtbar werden, nicht still
        // bei "landscape" landen.
        String ori = orientation.trim().toLowerCase(java.util.Locale.ROOT);
        if (!ORIENTIERUNGEN.contains(ori)) ori = orientation();
        sp.edit()
                .putString("dashboard_url", dashboardUrl.trim())
                .putString("ha_url", haUrl.trim())
                .putString("ha_token", haToken.trim())
                .putString("sensor_name", sensorName.trim().isEmpty() ? SENSOR_VORGABE : sensorName.trim())
                .putInt("report_seconds", Math.max(0, reportSeconds))
                .putInt("dim_minutes", Math.max(0, dimMinutes))
                .putInt("brightness", brightness < 0 ? -1 : Math.min(100, brightness))
                .putInt("server_port", Math.max(0, Math.min(65535, serverPort)))
                .putString("server_token", tok)
                .putInt("reload_hours", Math.max(0, reloadHours))
                .putString("orientation", ori)
                .putBoolean("autostart", autostart)
                .putBoolean("kiosk", kiosk)
                .putBoolean("hell", hell)
                .putBoolean("web_debug", webDebug)
                .apply();
    }

    private static String zufall(int n) {
        final String zeichen = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(zeichen.charAt(r.nextInt(zeichen.length())));
        return sb.toString();
    }
}
