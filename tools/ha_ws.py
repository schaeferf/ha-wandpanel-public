# -*- coding: utf-8 -*-
"""Home-Assistant-WebSocket-Befehle von der Kommandozeile.

Manches gibt es nur ueber WebSocket, nicht ueber die REST-API: Lovelace
speichern, Supervisor-Durchgriff, Config-Entries. Aufruf:

    python tools/ha_ws.py '{"type":"config/auth/list"}'
    python tools/ha_ws.py --datei befehle.json      # Liste von Befehlen

Umgebungsvariablen:
    HA_HOST   Hostname mit gueltigem TLS-Zertifikat, z. B. ha.example.org
    HA_PORT   Port, Vorgabe 443
    HA_TOKEN  langlebiger Zugriffstoken
"""
import base64, json, os, socket, ssl, struct, sys

HOST = os.environ.get("HA_HOST", "")
PORT = int(os.environ.get("HA_PORT", "443"))


def token():
    return os.environ.get("HA_TOKEN", "")


class WS:
    def __init__(self):
        self.s = ssl.create_default_context().wrap_socket(
            socket.create_connection((HOST, PORT), timeout=60), server_hostname=HOST)
        self.s.sendall(
            (f"GET /api/websocket HTTP/1.1\r\nHost: {HOST}\r\nUpgrade: websocket\r\n"
             f"Connection: Upgrade\r\n"
             f"Sec-WebSocket-Key: {base64.b64encode(os.urandom(16)).decode()}\r\n"
             f"Sec-WebSocket-Version: 13\r\nOrigin: https://{HOST}\r\n\r\n").encode())
        h = b""
        while b"\r\n\r\n" not in h:
            h += self.s.recv(1)
        self.id = 0
        tok = token()
        self.empfangen()
        self.senden({"type": "auth", "access_token": tok})
        if self.empfangen().get("type") != "auth_ok":
            sys.exit("Anmeldung abgelehnt")

    def _readn(self, n):
        b = b""
        while len(b) < n:
            teil = self.s.recv(n - len(b))
            if not teil:
                raise ConnectionError("Verbindung zu")
            b += teil
        return b

    def senden(self, o):
        p = json.dumps(o, ensure_ascii=False).encode()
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
        teile = b""
        while True:
            b1, b2 = self._readn(2)
            fin, op = b1 & 0x80, b1 & 0x0F
            n = b2 & 0x7F
            if n == 126:
                n = struct.unpack("!H", self._readn(2))[0]
            elif n == 127:
                n = struct.unpack("!Q", self._readn(8))[0]
            nutz = self._readn(n)
            if op == 0x9:
                self.s.sendall(struct.pack("!BB", 0x8A, 0x80) + os.urandom(4))
                continue
            teile += nutz
            if fin:
                return json.loads(teile.decode("utf-8", "replace"))

    def befehl(self, o):
        self.id += 1
        o = dict(o, id=self.id)
        self.senden(o)
        while True:
            a = self.empfangen()
            if a.get("id") == self.id and a.get("type") == "result":
                return a


def main():
    args = sys.argv[1:]
    if not args:
        sys.exit(__doc__)
    if not HOST or not token():
        sys.exit("HA_HOST und HA_TOKEN setzen")
    if args and args[0] == "--datei":
        befehle = json.load(open(args[1], encoding="utf-8"))
    else:
        befehle = json.loads(args[0])
    if isinstance(befehle, dict):
        befehle = [befehle]
    ws = WS()
    for b in befehle:
        # ungekuerzt: die Ausgabe wird meist weiterverarbeitet, und ein
        # abgeschnittenes JSON ist schlimmer als eine lange Ausgabe
        print(json.dumps(ws.befehl(b), ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
