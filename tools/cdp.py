# -*- coding: utf-8 -*-
"""JavaScript in der Panel-WebView ausfuehren (Chrome DevTools Protocol).

Die Seite im Kiosk laesst sich sonst nur ueber Screenshots und blinde
Tipp-Koordinaten untersuchen. Mit Web-Debugging (Schalter in den
App-Einstellungen) haengt man sich stattdessen direkt an die Seite und fragt sie.

    python tools/cdp.py "document.title"
    python tools/cdp.py --datei skript.js
    python tools/cdp.py --lauschen 20 "…JS, das console.log ausgibt…"

Voraussetzung: Web-Debugging eingeschaltet, Tablet per adb erreichbar, adb im
PATH (sonst Umgebungsvariable ADB auf die adb-Datei setzen). Die Portweiterleitung richtet das
Skript selbst ein.
"""
import json, os, socket, struct, subprocess, sys, time, urllib.request

ADB = os.environ.get("ADB", "adb")
PAKET = "de.schaefer.wandpanel"
PORT = 9333


def adb(*args):
    return subprocess.run([ADB, *args], capture_output=True, text=True).stdout.strip()


def ziel():
    """Portweiterleitung setzen und die Debug-Adresse der Seite holen."""
    pid = adb("shell", "pidof", PAKET)
    if not pid:
        sys.exit("App laeuft nicht")
    adb("forward", f"tcp:{PORT}", f"localabstract:webview_devtools_remote_{pid}")
    for _ in range(10):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/json/list", timeout=5) as r:
                seiten = json.load(r)
            for p in seiten:
                if p.get("type") == "page" and p.get("webSocketDebuggerUrl"):
                    return p["webSocketDebuggerUrl"]
        except Exception:
            time.sleep(0.5)
    sys.exit("keine Seite gefunden - Web-Debugging in der App eingeschaltet?")


class WS:
    """Gerade so viel WebSocket, wie das DevTools-Protokoll braucht."""

    def __init__(self, url):
        rest = url.split("://", 1)[1]
        hostport, pfad = rest.split("/", 1)
        host, port = hostport.split(":")
        self.s = socket.create_connection((host, int(port)), timeout=30)
        self.s.sendall(
            (f"GET /{pfad} HTTP/1.1\r\nHost: {hostport}\r\nUpgrade: websocket\r\n"
             f"Connection: Upgrade\r\n"
             f"Sec-WebSocket-Key: {__import__('base64').b64encode(os.urandom(16)).decode()}\r\n"
             f"Sec-WebSocket-Version: 13\r\n\r\n").encode())
        h = b""
        while b"\r\n\r\n" not in h:
            h += self.s.recv(1)
        self.id = 0

    def _readn(self, n):
        b = b""
        while len(b) < n:
            teil = self.s.recv(n - len(b))
            if not teil:
                raise ConnectionError("Verbindung zu")
            b += teil
        return b

    def senden(self, o):
        p = json.dumps(o).encode()
        m = os.urandom(4)
        n = len(p)
        if n < 126:
            kopf = struct.pack("!BB", 0x81, 0x80 | n)
        elif n < 65536:
            kopf = struct.pack("!BBH", 0x81, 0x80 | 126, n)
        else:
            kopf = struct.pack("!BBQ", 0x81, 0x80 | 127, n)
        self.s.sendall(kopf + m + bytes(b ^ m[i % 4] for i, b in enumerate(p)))

    def empfangen(self):
        """Ein vollstaendiges Textframe, auch ueber Fortsetzungsframes hinweg."""
        teile = b""
        while True:
            b1, b2 = self._readn(2)
            fin = b1 & 0x80
            opcode = b1 & 0x0F
            n = b2 & 0x7F
            if n == 126:
                n = struct.unpack("!H", self._readn(2))[0]
            elif n == 127:
                n = struct.unpack("!Q", self._readn(8))[0]
            nutz = self._readn(n)
            if opcode == 0x9:            # Ping -> Pong
                self.s.sendall(struct.pack("!BB", 0x8A, 0x80) + os.urandom(4))
                continue
            if opcode == 0x8:
                raise ConnectionError("Gegenseite hat geschlossen")
            teile += nutz
            if fin:
                return json.loads(teile.decode("utf-8", "replace"))

    def befehl(self, methode, **params):
        self.id += 1
        meine = self.id
        self.senden({"id": meine, "method": methode, "params": params})
        while True:
            a = self.empfangen()
            if a.get("id") == meine:
                return a


def auswerten(ws, js, warten=True):
    a = ws.befehl("Runtime.evaluate", expression=js, returnByValue=True,
                  awaitPromise=warten, userGesture=True)
    r = a.get("result", {})
    if "exceptionDetails" in r:
        e = r["exceptionDetails"]
        return {"fehler": e.get("exception", {}).get("description") or e.get("text")}
    return r.get("result", {}).get("value")


def main():
    args = sys.argv[1:]
    lauschen = 0
    if args and args[0] == "--lauschen":
        lauschen = float(args[1])
        args = args[2:]
    if args and args[0] == "--datei":
        js = open(args[1], encoding="utf-8").read()
    elif args:
        js = args[0]
    else:
        js = sys.stdin.read()

    ws = WS(ziel())
    ws.befehl("Runtime.enable")
    if lauschen:
        ws.befehl("Log.enable")
    erg = auswerten(ws, js)
    print(json.dumps(erg, ensure_ascii=False, indent=1))

    if lauschen:
        # console.log der Seite mitschneiden, solange gewuenscht
        ende = time.time() + lauschen
        ws.s.settimeout(1.0)
        while time.time() < ende:
            try:
                e = ws.empfangen()
            except (socket.timeout, TimeoutError):
                continue
            if e.get("method") == "Runtime.consoleAPICalled":
                teile = [a.get("value", a.get("description", "")) 
                         for a in e["params"].get("args", [])]
                print(f"  [{e['params']['type']}] " + " ".join(str(x) for x in teile)[:400])
            elif e.get("method") == "Log.entryAdded":
                z = e["params"]["entry"]
                print(f"  [{z['level']}] {z['text'][:300]}")


if __name__ == "__main__":
    main()
