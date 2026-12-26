package de.schaefer.wandpanel;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Winziger HTTP-Server für die Fernsteuerung aus Home Assistant (rest_command).
 *
 *   GET /status                     Akku, Bildschirm, Helligkeit, URL, IP …
 *   GET /screen/on  | /screen/off   Bildschirm hell / schwarz
 *   GET /brightness?v=0..100        Helligkeit (v=-1 = System), &save=1 dauerhaft
 *   GET /reload                     Seite neu laden
 *   GET /say?text=…                 Ansage vorlesen (&volume=0..100, &wake=0)
 *   GET /url?u=<url-kodiert>        andere Seite laden, &save=1 dauerhaft
 *
 * Jede Anfrage braucht das Token: ?token=… oder Header X-Token.
 */
class PanelServer extends Thread {

    private final MainActivity act;
    private final int port;
    private final String token;
    // volatile: stopServer() läuft im UI-Thread und muss den Socket sehen, den
    // dieser Thread geschrieben hat (Thread.start() gibt nur in die andere
    // Richtung ein happens-before).
    private volatile ServerSocket sock;
    private volatile boolean running = true;

    PanelServer(MainActivity act, Prefs prefs) {
        this.act = act;
        this.port = prefs.serverPort();
        this.token = prefs.serverToken();
        setDaemon(true);
        setName("PanelServer");
    }

    @Override
    public void run() {
        if (port <= 0) return;
        try {
            sock = new ServerSocket();
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(port));
        } catch (IOException e) {
            Log.w(MainActivity.TAG, "Fernsteuerung: Port " + port + " nicht nutzbar: " + e.getMessage());
            return;
        }
        // Wurde in der Zwischenzeit gestoppt? Sonst bliebe der Port belegt und
        // der nächste PanelServer (Einstellungen speichern) bekäme ihn nicht.
        if (!running) {
            try { sock.close(); } catch (IOException ignored) { }
            return;
        }
        Log.i(MainActivity.TAG, "Fernsteuerung lauscht auf Port " + port);
        while (running) {
            try {
                Socket c = sock.accept();
                new Thread(() -> handle(c), "PanelServer-Client").start();
            } catch (IOException e) {
                if (running) Log.w(MainActivity.TAG, "accept: " + e.getMessage());
            }
        }
    }

    void stopServer() {
        running = false;
        try {
            if (sock != null) sock.close();
        } catch (IOException ignored) {
        }
    }

    private void handle(Socket c) {
        try (Socket s = c) {
            s.setSoTimeout(5000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String anfrage = in.readLine();
            if (anfrage == null) return;
            String[] teile = anfrage.split(" ");
            String ziel = teile.length > 1 ? teile[1] : "/";

            String kopfToken = null;
            String zeile;
            while ((zeile = in.readLine()) != null && !zeile.isEmpty()) {
                if (zeile.toLowerCase(Locale.ROOT).startsWith("x-token:")) kopfToken = zeile.substring(8).trim();
            }

            String pfad = ziel, query = "";
            int q = ziel.indexOf('?');
            if (q >= 0) {
                pfad = ziel.substring(0, q);
                query = ziel.substring(q + 1);
            }

            int code = 200;
            JSONObject antwort;
            try {
                // parseQuery wirft bei kaputtem %-Encoding – das muss mit in den
                // try-Block, sonst bleibt die Anfrage ohne jede Antwort hängen.
                Map<String, String> qs = parseQuery(query);
                String gegeben = kopfToken != null ? kopfToken : qs.get("token");
                if (!token.isEmpty() && !token.equals(gegeben)) {
                    code = 401;
                    antwort = new JSONObject().put("error", "Token fehlt oder falsch");
                } else {
                    antwort = dispatch(pfad, qs);
                    if (antwort.has("error")) code = 400;
                }
            } catch (Exception e) {
                code = 500;
                antwort = new JSONObject().put("error", String.valueOf(e.getMessage()));
            }
            schreibe(s.getOutputStream(), code, antwort.toString(2));
        } catch (Exception e) {
            Log.w(MainActivity.TAG, "Fernsteuerung: " + e.getMessage());
        }
    }

    private JSONObject dispatch(String pfad, Map<String, String> qs) throws Exception {
        JSONObject r = new JSONObject();
        switch (pfad) {
            case "/":
            case "/help":
                r.put("endpoints", "/status /screen/on /screen/off /brightness?v=0..100[&save=1] /reload /url?u=…[&save=1] /say?text=…[&volume=0..100][&wake=0]");
                r.put("auth", "?token=… oder Header X-Token");
                return r;
            case "/status":
                return act.statusJson();
            case "/screen/on":
                act.screenOn();
                break;
            case "/screen/off":
                act.screenOff();
                break;
            case "/brightness": {
                int v = parseInt(qs.get("v"), Integer.MIN_VALUE);
                if (v == Integer.MIN_VALUE) return r.put("error", "v fehlt (0..100 oder -1)");
                act.setBrightness(v, "1".equals(qs.get("save")));
                break;
            }
            case "/reload":
                act.reload();
                break;
            case "/say": {
                String text = qs.get("text");
                if (text == null || text.trim().isEmpty()) {
                    return r.put("error", "text fehlt");
                }
                // wake=0 spricht, ohne den Bildschirm zu wecken (z. B. nachts)
                boolean wecken = !"0".equals(qs.get("wake"));
                if (!act.say(text, parseInt(qs.get("volume"), -1), wecken)) {
                    return r.put("error", act.ttsBereit()
                            ? "Ansage konnte nicht abgespielt werden"
                            : "Sprachausgabe noch nicht bereit");
                }
                r.put("gesagt", text);
                break;
            }
            case "/url": {
                String u = qs.get("u");
                if (u == null || u.isEmpty()) return r.put("error", "u fehlt");
                // Nur Webadressen: "javascript:" liefe sonst in der angemeldeten
                // HA-Seite und käme an deren Sitzung.
                u = u.trim();
                String klein = u.toLowerCase(Locale.ROOT);
                if (!klein.startsWith("http://") && !klein.startsWith("https://")) {
                    return r.put("error", "nur http:// und https:// erlaubt");
                }
                act.navigate(u, "1".equals(qs.get("save")));
                break;
            }
            default:
                return r.put("error", "unbekannt: " + pfad);
        }
        r.put("ok", true);
        r.put("screen", act.screenStateNow());
        return r;
    }

    private static Map<String, String> parseQuery(String query) throws Exception {
        Map<String, String> m = new HashMap<>();
        if (query == null || query.isEmpty()) return m;
        for (String paar : query.split("&")) {
            int e = paar.indexOf('=');
            String k = e >= 0 ? paar.substring(0, e) : paar;
            String v = e >= 0 ? paar.substring(e + 1) : "";
            m.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
        }
        return m;
    }

    private static int parseInt(String s, int sonst) {
        if (s == null) return sonst;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return sonst;
        }
    }

    private static void schreibe(OutputStream os, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String status = code == 200 ? "200 OK" : code == 401 ? "401 Unauthorized" : code == 400 ? "400 Bad Request" : "500 Internal Server Error";
        String kopf = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        os.write(kopf.getBytes(StandardCharsets.US_ASCII));
        os.write(b);
        os.flush();
    }
}
