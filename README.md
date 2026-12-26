# HA Wandpanel

Kleine Android-App, die ein Tablet zum Wandpanel für Home Assistant macht:
Vollbild-WebView, Fernsteuerung, Akku-Meldung und Sprachansagen. Keine
Fremdbibliotheken, keine Werbung, kein Konto. Oberfläche und Ansagen sind
derzeit auf Deutsch.

*A small, dependency-free Android kiosk app for Home Assistant dashboards.
The user interface is currently German only.*

## Funktionen

| | |
|---|---|
| **Vollbild** | keine Systemleisten, Bildschirm bleibt an, Ausrichtung einstellbar |
| **Robust** | bei Verbindungsabbruch neuer Versuch nach 15 s oder sobald das Netz zurück ist; tägliches Neuladen |
| **Bildschirm schwarz** | nach *n* Minuten ohne Berührung; die erste Berührung weckt nur |
| **Akku an HA** | meldet `sensor.wandpanel_akku` mit Lade-, Bildschirm- und Seitenzustand |
| **Fernsteuerung** | kleiner HTTP-Server mit Token |
| **Ansagen** | Text vorlesen über die Android-Sprachausgabe |
| **Kiosk-Ansicht** | klappt die HA-Seitenleiste ein |
| **Helle Darstellung** | auf Wunsch unabhängig vom Nachtmodus |
| **Gegensprechen** | gibt der Seite das Mikrofon frei (WebRTC/SIP), die Kamera nicht |
| **Autostart** | nach dem Einschalten oder als Startbildschirm |

„Bildschirm schwarz" heißt schwarze Fläche und minimale Beleuchtung. Wirklich
abschalten kann eine App den Bildschirm ohne Geräteadministrator-Rechte nicht.

## Voraussetzungen

Android 10 oder neuer. Zum Bauen: JDK 17 und Android-SDK 34.

## Bauen

Pfad zum SDK eintragen (auch unter Windows mit Schrägstrichen):

```bash
echo 'sdk.dir=/pfad/zum/Android/sdk' > android/local.properties
```

```bash
cd android && ./gradlew assembleDebug
```

Die APK liegt danach unter `android/app/build/outputs/apk/debug/app-debug.apk`
und lässt sich mit `adb install` aufspielen.

## Einrichten

1. App starten. Beim ersten Start öffnen sich die Einstellungen, später per
   **drei Finger eine Sekunde aufs Display** oder **Leiser-Taste lang drücken**.
2. **Dashboard-URL** eintragen, speichern und in Home Assistant anmelden.
3. Für die Akku-Meldung **HA-URL** und einen **langlebigen Zugriffstoken**
   eintragen (HA → Profil → Sicherheit). Am besten einen eigenen HA-Benutzer
   ohne Administratorrechte verwenden, solange die Meldung damit klappt.
4. Für den Autostart **Overlay-Recht** erteilen oder die App als
   **Startbildschirm** wählen.
5. In den Android-Einstellungen die Akku-Optimierung für die App ausschalten.

## Fernsteuerung

Port 2323 (einstellbar, 0 = aus). Das Token wird beim ersten Start zufällig
erzeugt und steht in den Einstellungen. Es wird als `?token=…` oder im Header
`X-Token` übergeben.

| Aufruf | Wirkung |
|---|---|
| `/status` | Zustand als JSON |
| `/screen/on`, `/screen/off` | Bildschirm hell / schwarz |
| `/brightness?v=0..100` | Helligkeit, `-1` = System, `&save=1` dauerhaft |
| `/reload` | Seite neu laden |
| `/url?u=…` | andere Seite laden, `&save=1` dauerhaft |
| `/say?text=…` | Ansage, optional `&volume=0..100` und `&wake=0` |

```bash
curl -H "X-Token: TOKEN" "http://TABLET_IP:2323/status"
```

Fertige `rest_command`s und Automationen:
[`homeassistant/wandpanel_beispiel.yaml`](homeassistant/wandpanel_beispiel.yaml)

## Sicherheit

- Die Fernsteuerung spricht **unverschlüsseltes HTTP**. Sie ist nur für das
  eigene Heimnetz gedacht. Den Port nicht ins Internet freigeben.
- Wer das Token kennt, kann das Panel bedienen und beliebige Webadressen
  (http/https) darin öffnen. Es ist wie ein Passwort zu behandeln.
- Web-Debugging ist ab Werk aus. Eingeschaltet kommt jeder mit USB-/adb-Zugang
  an die angemeldete HA-Sitzung.
- Der HA-Zugriffstoken liegt in den App-Einstellungen auf dem Gerät und ist
  von Android-Backups ausgenommen.

## Fehlersuche

Die Werkzeuge brauchen nur Python 3. `tools/cdp.py` führt JavaScript in der
geladenen Seite aus (Web-Debugging in der App einschalten, `adb` im PATH):

```bash
python tools/cdp.py "document.title"
```

`tools/ha_ws.py` schickt WebSocket-Befehle an Home Assistant. `HA_HOST` und
`HA_TOKEN` kommen aus Umgebungsvariablen:

```bash
python tools/ha_ws.py '{"type":"lovelace/dashboards/list"}'
```

Fehler der Seite landen im Logcat unter `WandpanelWeb`. Tut ein Anrufen-Knopf
nichts, fehlt meist das Mikrofonrecht:

```bash
adb shell pm grant de.schaefer.wandpanel android.permission.RECORD_AUDIO
```

## Lizenz

[MIT](LICENSE)

Dies ist ein privates Projekt und steht in keiner Verbindung zu Home Assistant
oder der Open Home Foundation.
