package de.schaefer.wandpanel;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import java.util.Locale;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * HA Wandpanel – Vollbild-Kiosk für ein Home-Assistant-Dashboard.
 *
 * Was die App gegenüber einem nackten Browser leistet:
 *  - Vollbild ohne Systemleisten, Bildschirm bleibt an, Querformat
 *  - lädt bei Verbindungsabbruch selbst nach, lädt die Seite täglich neu
 *  - schaltet den Bildschirm nach n Minuten ohne Berührung schwarz,
 *    erste Berührung weckt nur
 *  - meldet Akku/Ladezustand/Bildschirm als sensor.wandpanel_akku an HA
 *  - lässt sich aus HA fernsteuern (PanelServer, Port 2323)
 *  - startet nach dem Einschalten von selbst (BootReceiver bzw. als Startbildschirm)
 *
 * Einstellungen: drei Finger eine Sekunde aufs Display legen – oder die
 * Leiser-Taste lang drücken.
 */
public class MainActivity extends Activity {

    static final String TAG = "Wandpanel";
    static final String TAG_WEB = "WandpanelWeb";
    static final String VERSION = "1.1.0";

    private static final String EINRICHTEN = "Noch keine Dashboard-URL eingetragen.\n"
            + "Drei Finger eine Sekunde aufs Display legen, um die Einstellungen zu öffnen.";

    private Prefs prefs;
    private FrameLayout root;
    private WebView web;
    private View dimmer;
    private TextView hinweis;
    private final Handler h = new Handler(Looper.getMainLooper());

    private PanelServer server;
    private StatusReporter reporter;
    private TextToSpeech tts;
    private volatile boolean ttsBereit = false;
    private ConnectivityManager.NetworkCallback netzCallback;

    private volatile String screenState = "on";      // "on" | "off"
    private volatile int brightnessPct = -1;          // -1 = Systemwert
    private volatile long lastTouch = SystemClock.elapsedRealtime();
    private volatile boolean pageFailed = false;
    private volatile String lastUrl = "";
    private final long startedAt = System.currentTimeMillis();
    private long lastReload = SystemClock.elapsedRealtime();
    private boolean volumeDownLong = false;
    private boolean weckGeste = false;
    private int letzterAkku = -1;
    private String letzterStecker = "";

    private final Runnable settingsGeste = this::openSettings;
    private final Runnable erneutLaden = () -> {
        if (pageFailed && web != null) web.reload();
    };

    /** Kiosk-Feinschliff in der geladenen HA-Seite (siehe kioskJs()). */
    private final Runnable kioskAnwenden = () -> {
        if (web == null) return;
        if (prefs.kiosk()) web.evaluateJavascript(kioskJs(), null);
        if (prefs.hell()) web.evaluateJavascript(hellJs(), null);
    };
    private final Runnable takt = new Runnable() {
        @Override
        public void run() {
            onTakt();
            h.postDelayed(this, 10_000);
        }
    };

    private final BroadcastReceiver akkuReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int lv = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int akku = sc > 0 ? Math.round(100f * lv / sc) : lv;
            String stecker = steckerName(i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0));
            if (akku != letzterAkku || !stecker.equals(letzterStecker)) {
                letzterAkku = akku;
                letzterStecker = stecker;
                if (reporter != null) reporter.requestNow();
            }
        }
    };

    // ------------------------------------------------------------ Lebenszyklus

    /**
     * Legt den Hell/Dunkel-Modus der Activity fest, bevor irgendetwas
     * gezeichnet wird.
     *
     * Daran hängt mehr als die Optik der App: Die WebView leitet
     * `prefers-color-scheme` aus dem uiMode ihres Kontexts ab. Stand der auf
     * dunkel (das war er, `Theme.DeviceDefault` ist das dunkle Theme), rendert
     * Home Assistant die Seite zunächst dunkel und schlägt erst um, wenn sein
     * eigenes Theme greift - genau das sichtbare Flackern beim Start.
     */
    @Override
    protected void attachBaseContext(Context base) {
        boolean hell = base.getSharedPreferences(Prefs.NAME, MODE_PRIVATE)
                .getBoolean("hell", true);
        Configuration c = new Configuration(base.getResources().getConfiguration());
        c.uiMode = (c.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (hell ? Configuration.UI_MODE_NIGHT_NO : Configuration.UI_MODE_NIGHT_YES);
        super.attachBaseContext(base.createConfigurationContext(c));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        applyOrientation();

        // Der Hintergrund, der vor und zwischen den Seiten zu sehen ist. Bei
        // heller Darstellung muss er weiß sein, sonst blitzt beim Laden
        // trotzdem Schwarz auf.
        final int grund = prefs.hell() ? Color.WHITE : Color.BLACK;
        root = new FrameLayout(this);
        root.setBackgroundColor(grund);

        web = new WebView(this);
        web.setBackgroundColor(grund);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        hinweis = new TextView(this);
        hinweis.setTextColor(prefs.hell() ? Color.DKGRAY : Color.LTGRAY);
        hinweis.setTextSize(18);
        hinweis.setGravity(Gravity.CENTER);
        hinweis.setBackgroundColor(prefs.hell() ? 0xE6FFFFFF : 0xCC000000);
        hinweis.setPadding(48, 36, 48, 36);
        hinweis.setVisibility(View.GONE);
        root.addView(hinweis, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        dimmer = new View(this);
        dimmer.setBackgroundColor(Color.BLACK);
        dimmer.setVisibility(View.GONE);
        root.addView(dimmer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        applyImeInsets();
        setupWebView();

        brightnessPct = prefs.brightness();
        applyBrightness();

        lastUrl = prefs.dashboardUrl();
        if (lastUrl.isEmpty()) {
            // Erster Start: ohne Adresse gibt es nichts zu laden.
            zeigeHinweis(EINRICHTEN);
            h.postDelayed(settingsGeste, 500);
        } else {
            web.loadUrl(lastUrl);
        }

        setupTts();
        mikrofonAnfordern();
        startServices();
        IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(akkuReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(akkuReceiver, f);
        }
        registerNetzCallback();
        h.postDelayed(takt, 10_000);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyFullscreen();
        if (web != null) web.onResume();
    }

    @Override
    protected void onPause() {
        // Die WebView läuft bewusst weiter (Kamera-Streams, Verbindungen), die
        // App ist ohnehin die einzige Anwendung auf dem Panel.
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyFullscreen();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(akkuReceiver);
        } catch (Exception ignored) {
        }
        stopServices();
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm != null && netzCallback != null) {
            try {
                cm.unregisterNetworkCallback(netzCallback);
            } catch (Exception ignored) {
            }
        }
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
            ttsBereit = false;
        }
        if (web != null) {
            // Erst aus dem Layout nehmen, dann zerstören – sonst kann die
            // View-Hierarchie noch auf die tote WebView zugreifen. Referenz
            // löschen, damit reload()/navigate() aus dem Server-Thread nicht
            // mehr auf ihr landen.
            WebView w = web;
            web = null;
            root.removeView(w);
            w.destroy();
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Kiosk: "Zurück" bleibt in der App. Innerhalb des Dashboards darf es
        // aber die Browser-Historie nutzen (z. B. aus einer Unteransicht).
        if (web != null && web.canGoBack()) web.goBack();
    }

    private void startServices() {
        server = new PanelServer(this, prefs);
        server.start();
        reporter = new StatusReporter(this, prefs);
        reporter.start();
    }

    private void stopServices() {
        if (server != null) server.stopServer();
        if (reporter != null) reporter.stopReporter();
        server = null;
        reporter = null;
    }

    private void restartServices() {
        stopServices();
        startServices();
    }

    // ------------------------------------------------------------ WebView

    private void setupWebView() {
        // Remote-Debugging: macht die Seite unter chrome://inspect erreichbar,
        // sobald jemand per USB/adb am Gerät hängt. Nur zur Fehlersuche
        // einschalten (Einstellungen), deshalb ab Werk aus.
        WebView.setWebContentsDebuggingEnabled(prefs.webDebug());

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);            // HA legt seine Tokens im localStorage ab
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);   // Kamera-Livebild ohne Tippen
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                // http(s) bleibt in der App, alles andere (mailto, intent, tel) wird ignoriert.
                return !(scheme == null || scheme.equals("http") || scheme.equals("https"));
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                pageFailed = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!pageFailed && !lastUrl.isEmpty()) zeigeHinweis(null);
                // Die HA-Oberfläche baut sich erst nach dem Laden auf.
                h.removeCallbacks(kioskAnwenden);
                h.postDelayed(kioskAnwenden, 1200);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) fehler("Keine Verbindung: " + error.getDescription());
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse resp) {
                if (request.isForMainFrame() && resp.getStatusCode() >= 500) fehler("Server antwortet HTTP " + resp.getStatusCode());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                // Fehler und Warnungen der Seite nach Logcat durchreichen;
                // Debug-Geplauder (HA und die SIP-Karte sind da gespraechig)
                // bleibt draussen, sonst findet man nichts mehr.
                ConsoleMessage.MessageLevel lvl = m.messageLevel();
                if (lvl == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e(TAG_WEB, m.message() + "  (" + m.sourceId() + ":" + m.lineNumber() + ")");
                } else if (lvl == ConsoleMessage.MessageLevel.WARNING) {
                    Log.w(TAG_WEB, m.message());
                } else {
                    Log.d(TAG_WEB, m.message());
                }
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // Nur gewähren, was die App auch wirklich besitzt - ein
                // grant() ohne die passende Android-Berechtigung lässt die
                // WebView abstürzen. Mikrofon ja (Gegensprechen an der
                // Türsprechanlage), Kamera nein: die Tablet-Kamera wird für
                // die Türstation nicht gebraucht.
                String[] res = request.getResources();
                java.util.List<String> ok = new java.util.ArrayList<>();
                for (String r : res) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)
                            && hatMikrofonRecht()) {
                        ok.add(r);
                    } else if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) {
                        ok.add(r);
                    }
                }
                if (ok.isEmpty()) {
                    request.deny();
                    Log.i(TAG, "Medienfreigabe abgelehnt: " + java.util.Arrays.toString(res));
                } else {
                    request.grant(ok.toArray(new String[0]));
                }
            }
        });
    }

    /**
     * Klappt die HA-Seitenleiste dauerhaft ein.
     *
     * Benutzt bewusst den offiziellen Weg (Rechtsklick aufs HA-Logo ->
     * "Seitenleiste immer ausblenden"), der nichts weiter tut, als diesen
     * localStorage-Schlüssel zu setzen. Das überlebt HA-Updates deutlich
     * besser als CSS-Injektion in fremde Shadow-DOMs. Ohne HACS-"kiosk-mode"
     * bleibt die schmale Kopfzeile stehen – das ist gewollt, dort steckt das
     * Menü, falls man am Panel doch einmal navigieren will.
     */
    private static String kioskJs() {
        // Home Assistant legt den Sidebar-Zustand im localStorage ab, und zwar
        // ueber seinen Storage-Decorator - der Wert ist deshalb JSON-kodiert,
        // also mit Anfuehrungszeichen. Der Schluessel heisst "dockedSidebar";
        // aeltere/neuere Fassungen nutzen zusaetzlich "sidebarDockedState",
        // deshalb setzen wir beide. Das ist derselbe Weg, den auch der
        // Rechtsklick aufs HA-Logo geht ("Seitenleiste immer ausblenden") -
        // deutlich robuster als CSS-Injektion in fremde Shadow-DOMs.
        return "(function(){try{"
                // JSON.stringify erzeugt die Anfuehrungszeichen selbst - spart
                // hier eine Ebene Java-Escaping und damit eine Fehlerquelle.
                + "var soll=JSON.stringify('always_hidden');"
                + "var keys=['dockedSidebar','sidebarDockedState'];"
                + "var neu=false;"
                + "for(var i=0;i<keys.length;i++){"
                + "  if(localStorage.getItem(keys[i])!==soll){"
                + "    localStorage.setItem(keys[i],soll);neu=true;}}"
                + "if(neu){location.reload();}"
                + "}catch(e){}})();";
    }

    /**
     * Helle Darstellung erzwingen.
     *
     * Ohne das folgt Home Assistant dem Android-Nachtmodus und wird abends
     * dunkel - auf einem Wandpanel unerwünscht, weil der Kontrast im
     * beleuchteten Raum dann nicht mehr stimmt. HA merkt sich die Auswahl
     * im localStorage unter "selectedTheme", als JSON mit einem
     * dark-Schalter; genau das schreiben wir hier. `default` ist HAs
     * eingebautes Theme - wer ein eigenes nutzt, schaltet die Option ab.
     *
     * Wichtig ist der Vergleich: HA schreibt den Wert selbst um. Gesetzt wird
     * {"theme":"default","dark":false}, gespeichert landet am Ende nur
     * {"dark":false}. Ein Zeichenketten-Vergleich schlägt deshalb bei jedem
     * Seitenladen fehl - die Folge war ein `location.reload()` pro Aufruf und
     * damit das sichtbare Umschlagen von Dunkel auf Hell. Verglichen wird
     * deshalb der ausgewertete Wert, und neu geladen wird nur, wenn die Seite
     * tatsächlich dunkel steht.
     */
    private static String hellJs() {
        return "(function(){try{"
                + "var a=null;"
                + "try{a=JSON.parse(localStorage.getItem('selectedTheme'));}catch(e){}"
                + "var hell=a&&a.dark===false&&(!a.theme||a.theme==='default');"
                + "if(hell)return;"
                + "localStorage.setItem('selectedTheme',"
                + "JSON.stringify({theme:'default',dark:false}));"
                // Einmal pro Seitenleben: schützt davor, dass eine künftige
                // HA-Fassung mit anderer Normalform eine Schleife auslöst.
                + "if(!window.__wpHellReload){window.__wpHellReload=1;location.reload();}"
                + "}catch(e){}})();";
    }

    private void fehler(String text) {
        pageFailed = true;
        zeigeHinweis(text + "\nNeuer Versuch in 15 s …");
        h.removeCallbacks(erneutLaden);
        h.postDelayed(erneutLaden, 15_000);
    }

    private void zeigeHinweis(String text) {
        runOnUiThread(() -> {
            if (text == null) {
                hinweis.setVisibility(View.GONE);
            } else {
                hinweis.setText(text);
                hinweis.setVisibility(View.VISIBLE);
            }
        });
    }

    private void registerNetzCallback() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return;
        netzCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                // Netz ist zurück: hängende Fehlerseite sofort ersetzen
                if (pageFailed) {
                    h.removeCallbacks(erneutLaden);
                    h.postDelayed(erneutLaden, 1500);
                }
            }
        };
        NetworkRequest req = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
        try {
            cm.registerNetworkCallback(req, netzCallback);
        } catch (Exception e) {
            Log.w(TAG, "Netzwerk-Callback: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ Vollbild & Anzeige

    // -------------------------------------------------------- Gegensprechen

    boolean hatMikrofonRecht() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Mikrofon für das Gegensprechen anfordern.
     *
     * Ohne diese Berechtigung lehnt onPermissionRequest die WebRTC-Anfrage
     * des SIP-Core ab, und der "Anrufen"-Knopf im Dashboard tut schlicht
     * nichts. Per adb lässt sich das auch ohne Dialog erteilen:
     *   adb shell pm grant de.schaefer.wandpanel android.permission.RECORD_AUDIO
     */
    private void mikrofonAnfordern() {
        if (!hatMikrofonRecht()) {
            Log.i(TAG, "Mikrofon-Berechtigung fehlt – frage an");
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 4711);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] rechte, int[] ergebnis) {
        super.onRequestPermissionsResult(code, rechte, ergebnis);
        if (code == 4711) {
            boolean ok = ergebnis.length > 0
                    && ergebnis[0] == PackageManager.PERMISSION_GRANTED;
            Log.i(TAG, ok ? "Mikrofon freigegeben – Gegensprechen möglich"
                    : "Mikrofon abgelehnt – der Anrufen-Knopf bleibt wirkungslos");
            // Die Seite neu laden, damit der SIP-Core die Freigabe mitbekommt
            if (ok && web != null) web.reload();
        }
    }

    // ------------------------------------------------------------ Ansage

    /**
     * Sprachausgabe vorbereiten.
     *
     * Die Initialisierung laeuft asynchron und dauert ein bis zwei
     * Sekunden; bis dahin lehnt say() Anfragen ab, statt sie stumm zu
     * verschlucken. Deutsch ist fest eingestellt - das Panel spricht nichts
     * anderes.
     */
    private void setupTts() {
        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) {
                Log.w(TAG, "Sprachausgabe nicht verfügbar (Status " + status + ")");
                return;
            }
            int r = tts.setLanguage(Locale.GERMAN);
            ttsBereit = r != TextToSpeech.LANG_MISSING_DATA
                    && r != TextToSpeech.LANG_NOT_SUPPORTED;
            Log.i(TAG, ttsBereit ? "Sprachausgabe bereit (Deutsch)"
                    : "Deutsche Stimme fehlt – Sprachdaten nachinstallieren");
        });
    }

    /**
     * Ansage abspielen.
     *
     * @param text   was gesagt werden soll
     * @param lautPct Medienlautstärke in Prozent, oder -1 = so lassen wie sie ist
     * @param wecken  Bildschirm dabei einschalten
     * @return false, wenn die Sprachausgabe (noch) nicht bereit ist
     */
    boolean say(String text, int lautPct, boolean wecken) {
        if (!ttsBereit || tts == null || text == null || text.trim().isEmpty()) {
            return false;
        }
        if (wecken) screenOn();
        if (lautPct >= 0) {
            // Ohne das bleibt die Ansage stumm, wenn die Medienlautstärke des
            // Geräts auf 0 steht - und genau so kommt ein Tablet aus dem Karton.
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int soll = Math.round(max * Math.min(100, lautPct) / 100f);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, soll, 0);
            } catch (Exception e) {
                Log.w(TAG, "Lautstärke: " + e.getMessage());
            }
        }
        Bundle p = new Bundle();
        p.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
        tts.speak(text, TextToSpeech.QUEUE_ADD, p,
                "wandpanel-" + SystemClock.elapsedRealtime());
        Log.i(TAG, "Ansage: " + text);
        return true;
    }

    boolean ttsBereit() {
        return ttsBereit;
    }

    /**
     * Platz für die Bildschirmtastatur schaffen.
     *
     * applyFullscreen() ruft setDecorFitsSystemWindows(false) – damit wertet das
     * Framework android:windowSoftInputMode="adjustResize" nicht mehr aus, und die
     * Tastatur würde die WebView einfach überdecken (HA-Anmeldung, Assist-Eingabe,
     * input_text-Karten). Die IME-Inset muss man deshalb selbst als Padding
     * anwenden.
     */
    private void applyImeInsets() {
        if (Build.VERSION.SDK_INT < 30) return;   // darunter greift adjustResize
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
            v.setPadding(0, 0, 0, ime);
            return insets;
        });
    }

    private void applyFullscreen() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    private void applyOrientation() {
        String o = prefs.orientation();
        if ("portrait".equals(o)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        } else if ("auto".equals(o)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
    }

    private void setWindowBrightness(float v) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = v;
        getWindow().setAttributes(lp);
    }

    private void applyBrightness() {
        setWindowBrightness(brightnessPct < 0
                ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                : Math.max(0.01f, brightnessPct / 100f));
    }

    /** Bildschirm schwarz + Hintergrundbeleuchtung auf Minimum. */
    void screenOff() {
        // Zustand sofort setzen, nicht erst im UI-Thread: sonst antwortet die
        // Fernsteuerung noch mit dem alten Wert, weil runOnUiThread erst nach
        // der HTTP-Antwort läuft.
        screenState = "off";
        runOnUiThread(() -> {
            dimmer.setVisibility(View.VISIBLE);
            setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF);
            if (reporter != null) reporter.requestNow();
        });
    }

    void screenOn() {
        screenState = "on";
        lastTouch = SystemClock.elapsedRealtime();
        runOnUiThread(() -> {
            dimmer.setVisibility(View.GONE);
            applyBrightness();
            if (reporter != null) reporter.requestNow();
        });
    }

    String screenStateNow() {
        return screenState;
    }

    void setBrightness(int pct, boolean speichern) {
        int v = pct < 0 ? -1 : Math.min(100, pct);
        brightnessPct = v;
        if (speichern) prefs.setBrightness(v);
        runOnUiThread(() -> {
            if ("on".equals(screenState)) applyBrightness();
        });
    }

    void reload() {
        runOnUiThread(() -> {
            if (web == null) return;
            lastReload = SystemClock.elapsedRealtime();
            web.reload();
        });
    }

    void navigate(String url, boolean speichern) {
        runOnUiThread(() -> {
            lastUrl = url;
            if (speichern) prefs.setDashboardUrl(url);
            if (web == null) return;
            if (url.isEmpty()) {
                web.loadUrl("about:blank");
                zeigeHinweis(EINRICHTEN);
            } else {
                web.loadUrl(url);
            }
        });
    }

    private void onTakt() {
        long jetzt = SystemClock.elapsedRealtime();
        int dim = prefs.dimMinutes();
        if ("on".equals(screenState) && dim > 0 && jetzt - lastTouch > dim * 60_000L) {
            screenOff();
        }
        int rl = prefs.reloadHours();
        if (rl > 0 && jetzt - lastReload > rl * 3_600_000L) {
            reload();
        }
    }

    // ------------------------------------------------------------ Eingabe

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        lastTouch = SystemClock.elapsedRealtime();
        int action = ev.getActionMasked();

        if (weckGeste) {
            // Die Berührung, die den Bildschirm geweckt hat, komplett schlucken.
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) weckGeste = false;
            return true;
        }
        if (!"on".equals(screenState)) {
            if (action == MotionEvent.ACTION_DOWN) {
                weckGeste = true;
                screenOn();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN && ev.getPointerCount() == 3) {
            h.postDelayed(settingsGeste, 1000);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
                || action == MotionEvent.ACTION_CANCEL) {
            h.removeCallbacks(settingsGeste);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            event.startTracking();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            volumeDownLong = true;
            openSettings();
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (!volumeDownLong) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
            }
            volumeDownLong = false;
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // ------------------------------------------------------------ Status

    private static String steckerName(int plugged) {
        switch (plugged) {
            case BatteryManager.BATTERY_PLUGGED_AC: return "ac";
            case BatteryManager.BATTERY_PLUGGED_USB: return "usb";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS: return "wireless";
            default: return "none";
        }
    }

    /** Zustand für Fernsteuerung und HA-Meldung; darf aus jedem Thread gerufen werden. */
    JSONObject statusJson() {
        JSONObject o = new JSONObject();
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent b = Build.VERSION.SDK_INT >= 33
                    ? registerReceiver(null, f, Context.RECEIVER_EXPORTED)
                    : registerReceiver(null, f);
            int akku = -1;
            boolean laedt = false;
            String stecker = "none";
            if (b != null) {
                int lv = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                akku = sc > 0 ? Math.round(100f * lv / sc) : lv;
                int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                laedt = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
                stecker = steckerName(b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0));
            }
            o.put("battery", akku);
            o.put("charging", laedt);
            o.put("plugged", stecker);
            o.put("screen", screenState);
            o.put("brightness", brightnessPct);
            o.put("url", lastUrl);
            o.put("page_ok", !pageFailed);
            o.put("uptime_s", (System.currentTimeMillis() - startedAt) / 1000);
            o.put("version", VERSION);
            o.put("ip", Netz.eigeneIp());
            StatusReporter r = reporter;
            o.put("last_report", r == null ? "" : r.lastResult());
        } catch (JSONException ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------ Einstellungen

    void openSettings() {
        h.removeCallbacks(settingsGeste);
        runOnUiThread(this::showSettingsDialog);
    }

    private EditText feld(LinearLayout box, String label, String wert, int inputType) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setPadding(0, 20, 0, 0);
        box.addView(t);
        EditText e = new EditText(this);
        e.setText(wert);
        e.setInputType(inputType);
        e.setSingleLine(true);
        box.addView(e);
        return e;
    }

    private Button knopf(LinearLayout row, String text, Runnable aktion) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(v -> {
            try {
                aktion.run();
            } catch (Exception e) {
                Toast.makeText(this, "Nicht möglich: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(b, lp);
        return b;
    }

    private static int zahl(EditText e, int sonst) {
        try {
            String s = e.getText().toString().trim();
            return s.isEmpty() ? sonst : Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            return sonst;
        }
    }

    private String statusText() {
        JSONObject s = statusJson();
        return "Akku " + s.optInt("battery", -1) + " %" + (s.optBoolean("charging") ? " (lädt, " + s.optString("plugged") + ")" : " (" + s.optString("plugged") + ")")
                + "\nIP " + s.optString("ip") + "  ·  Fernsteuerung Port " + prefs.serverPort()
                + "\nLetzte Meldung an HA: " + s.optString("last_report")
                + "\nSeite geladen: " + (s.optBoolean("page_ok") ? "ja" : "nein")
                + "\nÜber anderen Apps anzeigen (Autostart): " + (Settings.canDrawOverlays(this) ? "erlaubt" : "NICHT erlaubt");
    }

    private void showSettingsDialog() {
        final int TEXT = InputType.TYPE_CLASS_TEXT;
        final int URI = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        final int ZAHL = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED;
        final int PASS = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 24, 48, 24);

        TextView info = new TextView(this);
        info.setText(statusText());
        box.addView(info);

        EditText fUrl = feld(box, "Dashboard-URL", prefs.dashboardUrl(), URI);
        EditText fOri = feld(box, "Ausrichtung: landscape / portrait / auto", prefs.orientation(), TEXT);
        EditText fBr = feld(box, "Helligkeit 0–100 (leer = Systemhelligkeit)",
                prefs.brightness() < 0 ? "" : String.valueOf(prefs.brightness()), ZAHL);
        EditText fDim = feld(box, "Bildschirm schwarz nach … Minuten ohne Berührung (0 = nie)",
                String.valueOf(prefs.dimMinutes()), ZAHL);
        EditText fRel = feld(box, "Seite neu laden alle … Stunden (0 = nie)", String.valueOf(prefs.reloadHours()), ZAHL);

        EditText fHa = feld(box, "Home-Assistant-URL (für die Akku-Meldung)", prefs.haUrl(), URI);
        EditText fTok = feld(box, "Langlebiger Zugriffstoken (HA → Profil → Sicherheit)", prefs.haToken(), PASS);
        EditText fSen = feld(box, "Sensorname → sensor.<name>", prefs.sensorName(), TEXT);
        EditText fRep = feld(box, "Meldung alle … Sekunden (0 = aus)", String.valueOf(prefs.reportSeconds()), ZAHL);

        EditText fPort = feld(box, "Fernsteuerung: Port (0 = aus)", String.valueOf(prefs.serverPort()), ZAHL);
        EditText fSTok = feld(box, "Fernsteuerung: Token (?token=…)", prefs.serverToken(), TEXT);

        Switch sw = new Switch(this);
        sw.setText("Nach dem Einschalten automatisch starten");
        sw.setChecked(prefs.autostart());
        sw.setPadding(0, 24, 0, 4);
        box.addView(sw);

        Switch swK = new Switch(this);
        swK.setText("Kiosk-Ansicht: HA-Seitenleiste einklappen");
        swK.setChecked(prefs.kiosk());
        swK.setPadding(0, 4, 0, 4);
        box.addView(swK);

        Switch swH = new Switch(this);
        swH.setText("Helle Darstellung erzwingen");
        swH.setChecked(prefs.hell());
        swH.setPadding(0, 4, 0, 8);
        box.addView(swH);

        Switch swD = new Switch(this);
        swD.setText("Web-Debugging per USB/adb (nur zur Fehlersuche)");
        swD.setChecked(prefs.webDebug());
        swD.setPadding(0, 4, 0, 8);
        box.addView(swD);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        knopf(row1, "Overlay-Recht", () -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()))));
        knopf(row1, "Startbildschirm", () -> startActivity(new Intent(Settings.ACTION_HOME_SETTINGS)));
        knopf(row1, "Android", () -> startActivity(new Intent(Settings.ACTION_SETTINGS)));
        box.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        knopf(row2, "Anheften", this::startLockTask);
        knopf(row2, "Lösen", this::stopLockTask);
        knopf(row2, "Neu laden", () -> web.reload());
        knopf(row2, "Beenden", () -> {
            try {
                stopLockTask();
            } catch (Exception ignored) {
            }
            finishAndRemoveTask();
        });
        box.addView(row2);

        ScrollView sc = new ScrollView(this);
        sc.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("HA Wandpanel " + VERSION)
                .setView(sc)
                .setPositiveButton("Speichern", (d, i) -> {
                    prefs.save(fUrl.getText().toString(), fHa.getText().toString(), fTok.getText().toString(),
                            fSen.getText().toString(), zahl(fRep, 60), zahl(fDim, 10), zahl(fBr, -1),
                            zahl(fPort, 2323), fSTok.getText().toString(), zahl(fRel, 24),
                            fOri.getText().toString(), sw.isChecked(), swK.isChecked(),
                            swH.isChecked(), swD.isChecked());
                    WebView.setWebContentsDebuggingEnabled(prefs.webDebug());
                    brightnessPct = prefs.brightness();
                    applyOrientation();
                    applyBrightness();
                    restartServices();
                    String neu = prefs.dashboardUrl();
                    if (!neu.equals(lastUrl)) navigate(neu, false);
                    h.removeCallbacks(kioskAnwenden);
                    h.postDelayed(kioskAnwenden, 300);
                    Toast.makeText(this, "Gespeichert", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Abbrechen", null)
                .setOnDismissListener(d -> applyFullscreen())
                .show();
    }
}
