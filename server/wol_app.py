#!/usr/bin/env python3
"""
Wake-on-LAN + extinction à distance. Aucune dépendance (Python 3.8+).

  python wol_app.py server   -> interface web (à lancer sur un appareil toujours allumé :
                                Raspberry Pi, NAS, autre PC...). Ouvre http://IP:8080 sur ton téléphone.
  python wol_app.py agent    -> à lancer sur le PC à contrôler (permet de l'éteindre).
  python wol_app.py wake     -> envoie juste le paquet magique (test rapide).
"""
import argparse
import datetime
import json
import os
import platform
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# WOL_SERVER : ce fichier ne contient AUCUN secret. PIN, secret, MAC, IP... sont dans ~/wol_config.json
VERSION = 47
UPDATE_BASE = "https://raw.githubusercontent.com/Nagarack/wol/main/server/"
CONFIG_FILE = os.path.expanduser("~/wol_config.json")
# ================= CONFIG (valeurs par défaut, surchargées par ~/wol_config.json) =================
PC_MAC = ""      # adresse MAC du PC
PC_IP = "192.168.1.2"            # IP du PC
BROADCAST = "192.168.1.255"       # broadcast du reseau
AGENT_PORT = 8765                 # port de l'agent sur le PC
SECRET = ""
WEB_PORT = 8080                   # port de l'interface web
PIN = ""
last_wake = 0.0                   # (interne) date du dernier réveil demandé
# --- Compteur de consommation (lit LibreHardwareMonitor sur le PC) ---
LHM_PORT = 8085                   # serveur web de LibreHardwareMonitor
BASE_W = 60                       # watts « de base » : carte mère, RAM, disques, ventilos
PSU_EFF = 0.90                    # rendement de l'alimentation (pertes ~10 %)
METER_FILE = os.path.expanduser("~/wol_energy.json")
# --- Notifications (appli gratuite « ntfy » sur le téléphone, abonne-toi à ce sujet) ---
NTFY_TOPIC = ""   # laisse vide ("") pour désactiver les notifications
# --- Alertes ---
CPU_TEMP_MAX = 95                 # °C (un Ryzen 7000 peut monter à 95 °C normalement : alerte si ça dure)
GPU_TEMP_MAX = 110                # °C (point chaud de la carte graphique)
DISK_USED_MAX = 90                # pourcentage d'un disque utilisé
NIGHT_ALERT_HOUR = 3              # alerte si le PC est allumé à cette heure (None = désactivé)
DISK_TEMP_MAX = 65                # °C : alerte si un disque chauffe trop
DRIVE_LIFE_MIN = 10               # % de vie restante d'un SSD en dessous duquel on alerte
VAC_FILE = os.path.expanduser("~/wol_vacation")   # présent = mode vacances (aucune alerte)
ALERT_COOLDOWN = 6 * 3600         # secondes entre deux alertes du même type
# ==========================================


def load_config():
    """Lit ~/wol_config.json et remplace les valeurs par défaut (PIN, secret, MAC, IP, NTFY_TOPIC...)."""
    try:
        with open(CONFIG_FILE, encoding="utf-8") as f:
            cfg = json.load(f)
    except Exception as e:
        sys.exit(f"Fichier de configuration introuvable ou invalide ({CONFIG_FILE}) : {e}")
    for k, v in cfg.items():
        if k.isupper() and k in globals():
            globals()[k] = v
    for k in ("PC_MAC", "SECRET", "PIN"):
        if not globals()[k]:
            sys.exit(f"{k} manquant dans {CONFIG_FILE}")


def self_update():
    """Télécharge la dernière version depuis GitHub, vérifie la syntaxe, remplace ce fichier (copie .bak)."""
    with urllib.request.urlopen(UPDATE_BASE + "wol_app.py?t=" + str(int(time.time())), timeout=30) as r:
        code = r.read()
    if b"WOL_SERVER" not in code:
        raise ValueError("fichier inattendu")
    compile(code, "wol_app.py", "exec")
    path = os.path.abspath(__file__)
    shutil.copy(path, path + ".bak")
    with open(path + ".new", "wb") as f:
        f.write(code)
    os.replace(path + ".new", path)


def restart_self():
    os.execv(sys.executable, [sys.executable] + sys.argv)


def send_magic_packet(mac: str, broadcast: str) -> None:
    raw = bytes.fromhex(mac.replace(":", "").replace("-", ""))
    if len(raw) != 6:
        raise ValueError("Adresse MAC invalide")
    packet = b"\xff" * 6 + raw * 16
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for port in (9, 7):
            s.sendto(packet, (broadcast, port))


def is_online() -> bool:
    try:
        with socket.create_connection((PC_IP, AGENT_PORT), timeout=1):
            return True
    except OSError:
        return False


def remote_shutdown(path="/shutdown") -> None:
    req = urllib.request.Request(
        f"http://{PC_IP}:{AGENT_PORT}{path}",
        data=b"",
        method="POST",
        headers={"X-Secret": SECRET},
    )
    urllib.request.urlopen(req, timeout=5).read()



# ---------------- Télé Samsung (Tizen) : volume, muet, extinction via l'API réseau de la télé ----------------
TV_FILE = os.path.expanduser("~/wol_tv.json")


def _tv_tokens():
    try:
        with open(TV_FILE) as f:
            return json.load(f)
    except Exception:
        return {}


class _WS:
    """Client WebSocket minimal (stdlib uniquement)."""

    def __init__(self, ip, port, path, use_ssl, timeout):
        import base64
        import ssl
        raw = socket.create_connection((ip, port), timeout=timeout)
        try:
            raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)   # pas d'attente avant l'envoi d'une touche
        except Exception:
            pass
        if use_ssl:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            raw = ctx.wrap_socket(raw, server_hostname=ip)
        self.s = raw
        self.buf = b""
        key = base64.b64encode(os.urandom(16)).decode()
        raw.sendall((f"GET {path} HTTP/1.1\r\nHost: {ip}:{port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                     f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        while b"\r\n\r\n" not in self.buf:
            self.buf += self._recv()
        head, self.buf = self.buf.split(b"\r\n\r\n", 1)
        if b" 101 " not in head.split(b"\r\n")[0]:
            raise Exception("la télé a refusé la connexion")

    def _recv(self):
        d = self.s.recv(4096)
        if not d:
            raise Exception("connexion fermée par la télé")
        return d

    def _need(self, n):
        while len(self.buf) < n:
            self.buf += self._recv()
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def read(self):
        b0, b1 = self._need(2)
        n = b1 & 127
        if n == 126:
            n = int.from_bytes(self._need(2), "big")
        elif n == 127:
            n = int.from_bytes(self._need(8), "big")
        return b0 & 15, self._need(n)

    def send(self, text):
        p = text.encode()
        mask = os.urandom(4)
        n = len(p)
        head = bytes([0x81]) + (bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + n.to_bytes(2, "big"))
        self.s.sendall(head + mask + bytes(c ^ mask[i % 4] for i, c in enumerate(p)))

    def close(self):
        try:
            self.s.close()
        except Exception:
            pass


def tv_info(ip):
    """Infos publiques de la télé (répond seulement si elle est allumée) : adresse MAC, nom…"""
    try:
        with urllib.request.urlopen(f"http://{ip}:8001/api/v2/", timeout=3) as r:
            return json.loads(r.read()).get("device") or {}
    except Exception:
        return None


def tv_wake(ip, mac=""):
    """Rallume la télé : Wake-on-LAN (sur toutes les adresses MAC connues), puis touche POWER si elle répond en veille réseau."""
    if tv_info(ip) is not None:
        return True, "La télé est déjà allumée"
    toks = _tv_tokens()
    macs = [mac.strip()] if mac.strip() else []
    macs += [m for m in toks.get("macs_" + ip, []) if m not in macs]
    if toks.get("mac_" + ip) and toks["mac_" + ip] not in macs:
        macs.append(toks["mac_" + ip])
    if not macs:
        return False, "Adresse MAC inconnue : saisis-la dans Réglages (Télévision Samsung) ou allume la télé une fois et envoie une commande de volume"
    for _ in range(3):
        for m in macs:
            try:
                send_magic_packet(m, BROADCAST)
            except Exception:
                pass
        time.sleep(0.3)
    time.sleep(4)
    if tv_info(ip) is not None:
        return True, "La télé s'allume"
    try:   # certaines télés en veille réseau répondent à la télécommande réseau
        tv_keys(ip, ["KEY_POWER"], timeout=6)
        time.sleep(4)
        if tv_info(ip) is not None:
            return True, "La télé s'allume"
    except Exception:
        pass
    return False, "Signal envoyé à " + ", ".join(macs) + " mais la télé ne répond pas. Active « Mise sous tension via réseau » sur la télé (ou « Allumer avec mobile »)"


def _arp_mac(ip):
    """Adresse MAC réellement utilisée par la télé (filaire ou Wi-Fi), lue dans la table ARP de la tablette."""
    try:
        socket.create_connection((ip, 8001), timeout=2).close()   # remplit la table ARP
    except Exception:
        pass
    for src in ("/proc/net/arp",):
        try:
            with open(src) as f:
                for line in f.read().splitlines()[1:]:
                    p = line.split()
                    if len(p) >= 4 and p[0] == ip and p[3] != "00:00:00:00:00:00":
                        return p[3]
        except Exception:
            pass
    try:
        out = subprocess.run(["ip", "neigh", "show", ip], capture_output=True, text=True, timeout=3).stdout.split()
        if "lladdr" in out:
            return out[out.index("lladdr") + 1]
    except Exception:
        pass
    return ""


def _remember_macs(ip):
    macs = []
    for m in (_arp_mac(ip), (tv_info(ip) or {}).get("wifiMac", "")):
        if m and m.lower() not in [x.lower() for x in macs]:
            macs.append(m)
    toks = _tv_tokens()
    if macs and toks.get("macs_" + ip) != macs:
        toks["macs_" + ip] = macs
        with open(TV_FILE, "w") as f:
            json.dump(toks, f)


def _tv_connect(ip, port, use_ssl, timeout):
    import base64
    toks = _tv_tokens()
    token = toks.get(ip, "")
    name = base64.b64encode(b"Mon PC").decode()
    path = "/api/v2/channels/samsung.remote.control?name=" + name + ("&token=" + token if token else "")
    ws = _WS(ip, port, path, use_ssl, timeout or (35 if not token else 10))
    try:
        while True:
            op, data = ws.read()
            if op != 1:
                continue
            m = json.loads(data.decode("utf-8", "ignore"))
            ev = m.get("event", "")
            if ev == "ms.channel.connect":
                t = (m.get("data") or {}).get("token")
                if t and t != token:
                    toks[ip] = t
                    with open(TV_FILE, "w") as f:
                        json.dump(toks, f)
                break
            if ev in ("ms.channel.timeOut", "ms.error"):
                raise Exception("connexion refusée : accepte la demande sur la télé")
    except Exception:
        ws.close()
        raise
    if port == 8002:   # en arrière-plan : ne ralentit pas la première touche
        threading.Thread(target=lambda: _remember_macs(ip), daemon=True).start()
    ws.t = time.time()
    return ws


_tv_conn = {}
_tv_lock = threading.Lock()


def tv_keys(ip, keys, port=8002, use_ssl=True, timeout=None):
    """Envoie des touches de télécommande à une télé Samsung (connexion gardée ouverte 2 min : navigation réactive).
    Premier usage : accepter la demande qui s'affiche sur la télé."""
    with _tv_lock:
        for attempt in (0, 1):
            ws = _tv_conn.get(ip)
            if ws is not None and time.time() - ws.t > 900:
                ws.close()
                ws = None
            try:
                if ws is None:
                    ws = _tv_connect(ip, port, use_ssl, timeout)
                    _tv_conn[ip] = ws
                for k in keys:
                    if k.endswith(":hold"):   # appui long (ex. Retour long = quitter l'appli)
                        k = k[:-5]
                        for cmd, d in (("Press", 1.8), ("Release", 0.1)):
                            ws.send(json.dumps({"method": "ms.remote.control", "params": {"Cmd": cmd, "DataOfCmd": k, "Option": "false", "TypeOfRemote": "SendRemoteKey"}}))
                            time.sleep(d)
                        continue
                    ws.send(json.dumps({"method": "ms.remote.control", "params": {"Cmd": "Click", "DataOfCmd": k, "Option": "false", "TypeOfRemote": "SendRemoteKey"}}))
                    time.sleep(0.12 if len(keys) > 1 else 0.02)
                ws.t = time.time()
                return
            except Exception:
                if ws is not None:
                    ws.close()
                _tv_conn.pop(ip, None)
                if attempt == 1:
                    raise


SEEN_FILE = os.path.expanduser("~/wol_seen.json")


def seen_load():
    try:
        with open(SEEN_FILE, encoding="utf-8") as f:
            return set(json.load(f))
    except Exception:
        return set()


def seen_save(s):
    with open(SEEN_FILE, "w", encoding="utf-8") as f:
        json.dump(sorted(s), f)


PROG_FILE = os.path.expanduser("~/wol_programs.json")


def prog_load():
    try:
        with open(PROG_FILE, encoding="utf-8") as f:
            d = json.load(f)
            return d if isinstance(d, list) else []
    except Exception:
        return []


LIST_FILE = os.path.expanduser("~/wol_list.json")


def list_load():
    try:
        with open(LIST_FILE, encoding="utf-8") as f:
            d = json.load(f)
            return d if isinstance(d, list) else []
    except Exception:
        return []


def list_save(items):
    tmp = LIST_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(items, f, ensure_ascii=False)
    os.replace(tmp, LIST_FILE)


def tv_close_app(ip):
    """Ferme vraiment l'appli en cours sur la télé : API applications (DELETE) si la télé l'accepte, sinon Retour long puis Exit."""
    ids = []
    try:
        with urllib.request.urlopen(f"http://{ip}:8001/api/v2/applications", timeout=4) as r:
            for a in json.loads(r.read()).get("data", {}).get("applications", []) or []:
                if "jellyfin" in json.dumps(a).lower():
                    ids.append(a.get("appId") or a.get("id"))
    except Exception:
        pass
    ids += ["AprZAARz4r.Jellyfin"]
    for i in [x for x in ids if x]:
        try:
            req = urllib.request.Request(f"http://{ip}:8001/api/v2/applications/{i}", method="DELETE")
            with urllib.request.urlopen(req, timeout=4) as r:
                if r.status < 300 and json.loads(r.read() or b"{}").get("result", True) is not False:
                    return "Jellyfin fermé"
        except Exception:
            pass
    tv_keys(ip, ["KEY_RETURN:hold"])
    tv_keys(ip, ["KEY_EXIT"])
    return "Fermeture envoyée (Retour long + Exit)"


def tv_open_app(ip):
    """Lance Jellyfin sur la télé : allume la télé si besoin, puis API applications (POST), sinon commande WebSocket de lancement."""
    msg = []
    if tv_info(ip) is None:
        ok, m = tv_wake(ip)
        for _ in range(25):   # la télé met quelques secondes à répondre
            if tv_info(ip) is not None:
                break
            time.sleep(1)
        if tv_info(ip) is None:
            return False, "La télé ne répond pas après l'allumage"
        time.sleep(4)   # laisse le temps à l'interface de démarrer
        msg.append("télé allumée")
    ids = []
    try:
        with urllib.request.urlopen(f"http://{ip}:8001/api/v2/applications", timeout=4) as r:
            for a in json.loads(r.read()).get("data", {}).get("applications", []) or []:
                if "jellyfin" in json.dumps(a).lower():
                    ids.append(a.get("appId") or a.get("id"))
    except Exception:
        pass
    ids = [x for x in ids if x] + ["AprZAARz4r.Jellyfin"]
    for i in ids:
        try:
            req = urllib.request.Request(f"http://{ip}:8001/api/v2/applications/{i}", method="POST", data=b"")
            with urllib.request.urlopen(req, timeout=6) as r:
                if r.status < 300:
                    return True, "Jellyfin lancé" + (" (" + ", ".join(msg) + ")" if msg else "")
        except Exception:
            pass
    # Repli : commande de lancement par la connexion de télécommande
    try:
        with _tv_lock:
            ws = _tv_conn.get(ip)
            if ws is None:
                ws = _tv_connect(ip, 8002, True, None)
                _tv_conn[ip] = ws
            for i in ids:
                ws.send(json.dumps({"method": "ms.channel.emit", "params": {"event": "ed.apps.launch", "to": "host",
                                    "data": {"action_type": "NATIVE_LAUNCH", "appId": i}}}))
                time.sleep(0.3)
            ws.t = time.time()
        return True, "Lancement envoyé (si rien ne s'ouvre, ouvre Jellyfin une fois à la main)"
    except Exception as e:
        return False, f"Télé injoignable ou refus : {e}"


# ---------------- Minuteur d'arrêt : télé / PC (tourne sur la tablette, même appli fermée) ----------------
SLEEP_FILE = os.path.expanduser("~/wol_sleep.json")
sleep_plan = None          # plan actif (ou None)
SLEEP_GRACE = 60           # secondes de préavis (notification) avant l'exécution


def _jf(path, key, method="GET"):
    req = urllib.request.Request(f"http://{PC_IP}:8096{path}", method=method, data=(b"" if method == "POST" else None),
                                 headers={"X-Emby-Token": key, "Authorization": f'MediaBrowser Token="{key}"'})
    raw = urllib.request.urlopen(req, timeout=6).read()
    return json.loads(raw) if raw else None


def jf_playing(key):
    out = []
    for x in _jf("/Sessions", key) or []:
        it = x.get("NowPlayingItem")
        if it:
            out.append({"sid": x.get("Id"), "item": it.get("Id"), "paused": bool((x.get("PlayState") or {}).get("IsPaused"))})
    return out


def sleep_save():
    try:
        with open(SLEEP_FILE, "w") as f:
            json.dump(sleep_plan, f)
    except Exception:
        pass


def sleep_load():
    global sleep_plan
    try:
        with open(SLEEP_FILE) as f:
            sleep_plan = json.load(f)
    except Exception:
        sleep_plan = None


def sleep_start(d):
    global sleep_plan
    mode = d.get("mode")
    val = int(d.get("value") or 0)
    now = time.time()
    p = {"mode": mode, "value": val, "actions": [a for a in d.get("actions", []) if a in ("stop", "screens", "shutdown", "tv")],
         "key": d.get("jf_key", ""), "tv_ip": d.get("tv_ip", ""), "created": now, "seen": [], "idle_since": None, "armed": False, "countdown": None}
    if mode == "timer":
        p["deadline"] = now + val * 60
    sleep_plan = p
    sleep_save()


def sleep_status():
    p = sleep_plan
    if not p:
        return {"active": False, "last": sleep_last.get("steps", []), "last_at": int(sleep_last.get("at", 0))}
    now = time.time()
    r = {"active": True, "mode": p["mode"], "value": p["value"], "actions": p["actions"], "seen": len(p.get("seen", []))}
    if p["mode"] == "timer":
        r["remaining"] = max(0, int(p["deadline"] - now))
    if p.get("countdown"):
        r["countdown"] = max(0, int(p["countdown"] - now))
    return r


sleep_last = {}


def _slog(step, ok, msg=""):
    sleep_last.setdefault("steps", []).append(f"{step} : {'OK' if ok else 'échec'}" + (f" ({msg})" if msg else ""))
    sleep_last["at"] = time.time()


def sleep_run(p):
    """Ordre fixe : 1) arrêt de la lecture  2) fermeture de l'appli Jellyfin de la télé  3) extinction de la télé  4) écrans / extinction du PC."""
    sleep_last.clear()
    sleep_last["steps"] = []
    key = p.get("key", "")
    acts = p["actions"]
    tvip = p.get("tv_ip", "")
    if "stop" in acts:
        try:
            n = 0
            if key:
                for x in jf_playing(key):
                    _jf(f"/Sessions/{x['sid']}/Playing/Stop", key, "POST")
                    n += 1
            _slog("Arrêt de la lecture", bool(key), f"{n} session(s)" if key else "clé Jellyfin manquante")
        except Exception as e:
            _slog("Arrêt de la lecture", False, str(e)[:60])
    if tvip and ("stop" in acts or "tv" in acts):
        try:
            time.sleep(2)
            m = tv_close_app(tvip)
            _slog("Fermeture de Jellyfin", True, m)
            time.sleep(3)
        except Exception as e:
            _slog("Fermeture de Jellyfin", False, str(e)[:60])
    if "tv" in acts and tvip:
        try:
            tv_keys(tvip, ["KEY_POWER"])
            _slog("Extinction de la télé", True)
            time.sleep(4)
        except Exception as e:
            _slog("Extinction de la télé", False, str(e)[:60])
    if "screens" in acts and "shutdown" not in acts:
        try:
            req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/screens/off", data=b"", method="POST", headers={"X-Secret": SECRET})
            urllib.request.urlopen(req, timeout=10).read()
            _slog("Écrans du PC", True)
        except Exception as e:
            _slog("Écrans du PC", False, str(e)[:60])
    if "shutdown" in acts:
        try:
            remote_shutdown()
            _slog("Extinction du PC", True)
        except Exception as e:
            _slog("Extinction du PC", False, str(e)[:60])


def sleep_loop():
    global sleep_plan
    sleep_load()
    while True:
        time.sleep(10)
        p = sleep_plan
        if not p:
            continue
        now = time.time()
        try:
            if p.get("countdown"):
                if now >= p["countdown"]:
                    sleep_plan = None
                    sleep_save()
                    sleep_run(p)
                continue
            if not is_online():
                p["off_n"] = p.get("off_n", 0) + 1
                if p["off_n"] >= 6:     # PC injoignable pendant ~1 min : déjà éteint, rien à programmer
                    sleep_plan = None
                    sleep_save()
                continue
            p["off_n"] = 0
            trigger = False
            mode = p["mode"]
            if mode == "timer":
                trigger = now >= p["deadline"]
            else:
                try:
                    play = jf_playing(p["key"]) if p.get("key") else []
                except Exception:
                    continue
                active = [x for x in play if not x["paused"]]
                if mode == "end":
                    if play:
                        p["armed"] = True
                        p["idle_since"] = None
                    elif p.get("armed"):
                        p["idle_since"] = p.get("idle_since") or now
                        trigger = now - p["idle_since"] >= 60
                elif mode == "episodes":
                    for x in play:
                        if x["item"] not in p["seen"]:
                            p["seen"].append(x["item"])
                            if len(p["seen"]) > p["value"]:
                                try:
                                    _jf(f"/Sessions/{x['sid']}/Playing/Stop", p["key"], "POST")
                                except Exception:
                                    pass
                                trigger = True
                    if not play and len(p["seen"]) >= p["value"]:
                        p["idle_since"] = p.get("idle_since") or now
                        trigger = trigger or now - p["idle_since"] >= 60
                    elif play:
                        p["idle_since"] = None
                elif mode == "idle":
                    if active:
                        p["idle_since"] = None
                    else:
                        p["idle_since"] = p.get("idle_since") or now
                        trigger = now - p["idle_since"] >= p["value"] * 60
                sleep_save()
            if trigger:
                p["countdown"] = now + SLEEP_GRACE
                sleep_save()
                notify("sleep", "Extinction programmée", f"Le PC va s'éteindre dans {SLEEP_GRACE} s. Ouvre l'appli pour annuler.", "zzz", cooldown=0)
        except Exception:
            pass


# ---------------- Compteur de consommation + alertes (tourne en continu sur la tablette) ----------------
power_state = {"ok": False, "online": False}
energy = {"days": {}}
_lock = threading.Lock()
ALERT_FILE = os.path.expanduser("~/wol_alerts.json")
try:
    with open(ALERT_FILE, encoding="utf-8") as _f:
        _last_alert = {k: float(v) for k, v in json.load(_f).items()}
except Exception:
    _last_alert = {}
_hot = {"cpu": 0, "gpu": 0}
vacation = os.path.exists(VAC_FILE)
GROUPS = {"Temperatures", "Load", "Powers", "Clocks", "Voltages", "Fans", "Data", "Throughput", "Factors", "Levels", "Controls"}
HW_KEYS = ("ryzen", "radeon", "nvidia", "geforce", "intel")


def notify(kind, title, msg, tags="warning", cooldown=None):
    """Envoie une notification ntfy (au plus une fois par « cooldown » pour chaque type)."""
    if not NTFY_TOPIC or vacation:
        return
    now = time.time()
    if now - _last_alert.get(kind, 0) < (ALERT_COOLDOWN if cooldown is None else cooldown):
        return
    _last_alert[kind] = now
    try:   # mémorisé sur disque : un redémarrage de la tablette ne redéclenche plus les mêmes alertes
        with open(ALERT_FILE, "w", encoding="utf-8") as _f:
            json.dump(_last_alert, _f)
    except Exception:
        pass

    def _send():
        try:
            req = urllib.request.Request(f"https://ntfy.sh/{NTFY_TOPIC}", data=msg.encode("utf-8"),
                                         method="POST", headers={"Title": title, "Tags": tags})
            urllib.request.urlopen(req, timeout=10).read()
        except Exception:
            pass
    threading.Thread(target=_send, daemon=True).start()


def _num(v, unit):
    v = str(v).strip()
    if not v.endswith(unit) or (unit == "W" and v.endswith("kW")):
        return None
    try:
        return float(v[:-len(unit)].strip().replace(",", "."))
    except ValueError:
        return None


def _walk(n, depth, hw, hw2, grp, out):
    text = n.get("Text", "")
    if depth == 2:
        hw2 = text
    if any(k in text.lower() for k in HW_KEYS):
        hw = text
    if text in GROUPS:
        grp = text
    kids = n.get("Children") or []
    if not kids and str(n.get("Value", "")).strip():
        out.append((hw or hw2, grp, text, n.get("Value", "")))
    for c in kids:
        _walk(c, depth + 1, hw, hw2, grp, out)


def read_sensors():
    with urllib.request.urlopen(f"http://{PC_IP}:{LHM_PORT}/data.json", timeout=3) as r:
        tree = json.loads(r.read())
    out = []
    _walk(tree, 0, "", "", "", out)
    cpu_hw = lambda h: any(k in h.lower() for k in ("ryzen", "intel"))
    gpu_hw = lambda h: any(k in h.lower() for k in ("radeon", "nvidia", "geforce")) and "radeon(tm)" not in h.lower()
    cpu = next((_num(v, "W") for h, g, t, v in out if cpu_hw(h) and t.lower() == "package" and _num(v, "W") is not None), None)
    gp = [(t, _num(v, "W")) for h, g, t, v in out if gpu_hw(h) and g == "Powers" and _num(v, "W") is not None]
    gpu = next((w for t, w in gp if "package" in t.lower() or "board" in t.lower()), None)
    if gpu is None and gp:
        gpu = max(w for t, w in gp)
    if cpu is None and gpu is None:
        raise ValueError("aucun capteur de puissance")
    thr = lambda t: any(k in t.lower() for k in ("warning", "critical", "limit", "tjmax", "distance"))   # seuils du constructeur, pas des mesures
    cts = [_num(v, "°C") for h, g, t, v in out if cpu_hw(h) and g == "Temperatures" and not thr(t)]
    cts = [x for x in cts if x is not None]
    gts = [_num(v, "°C") for h, g, t, v in out if gpu_hw(h) and g == "Temperatures" and not thr(t)]
    gts = [x for x in gts if x is not None]
    disks = [(h, _num(v, "%")) for h, g, t, v in out if g == "Load" and t == "Used Space" and _num(v, "%") is not None]
    drives = []
    for n in sorted({h for h, _ in disks}):
        ts = [x for x in (_num(v, "°C") for h, g, t, v in out if h == n and g == "Temperatures" and not thr(t)) if x is not None]
        life = None
        for h, g, t, v in out:
            x = _num(v, "%") if (h == n and g == "Levels") else None
            if x is None:
                continue
            if "remaining life" in t.lower():
                life = x
            elif "percentage used" in t.lower() and life is None:
                life = 100 - x
        drives.append({"name": n, "temp": max(ts) if ts else None, "life": life})
    return {"cpu": cpu or 0.0, "gpu": gpu or 0.0, "cpu_t": max(cts) if cts else None,
            "gpu_t": max(gts) if gts else None, "disks": disks, "drives": drives}


def check_alerts(s):
    # Températures : alerte seulement si ça dure (~3 min)
    for key, val, lim, name in (("cpu", s["cpu_t"], CPU_TEMP_MAX, "processeur"), ("gpu", s["gpu_t"], GPU_TEMP_MAX, "carte graphique")):
        if val is not None and val >= lim:
            _hot[key] += 1
            if _hot[key] >= 36:
                notify("temp_" + key, "PC : temperature elevee", f"Le {name} est a {val:.0f} °C depuis plusieurs minutes.", "fire")
        else:
            _hot[key] = 0
    for name, pct in s["disks"]:
        if pct >= DISK_USED_MAX:
            notify("disk_" + name, "PC : disque presque plein", f"{name} est rempli a {pct:.0f} %.", "floppy_disk")
    for d in s.get("drives", []):
        if d["temp"] is not None and d["temp"] >= DISK_TEMP_MAX:
            notify("dtemp_" + d["name"], "PC : disque trop chaud", f"{d['name']} est a {d['temp']:.0f} °C.", "fire")
        if d["life"] is not None and d["life"] <= DRIVE_LIFE_MIN:
            notify("dlife_" + d["name"], "PC : disque usé", f"{d['name']} : il reste {d['life']:.0f} % de vie. Pense à sauvegarder.", "floppy_disk", cooldown=7 * 86400)
    if NIGHT_ALERT_HOUR is not None and datetime.datetime.now().hour == NIGHT_ALERT_HOUR:
        notify("night", "PC allume en pleine nuit", "Le PC est toujours allume. Pense a l'eteindre depuis l'appli.", "crescent_moon", cooldown=20 * 3600)


def meter_loop():
    global power_state
    try:
        with open(METER_FILE) as f:
            energy.update(json.load(f))
    except Exception:
        pass
    last = 0.0
    saved = time.time()
    tick = time.time()
    while True:
        time.sleep(5)
        # Durée des sessions : début à l'allumage, fin à l'extinction (conservé dans le fichier du compteur)
        nowt = time.time()
        dt = nowt - tick
        tick = nowt
        up = is_online()
        with _lock:
            if up:
                if not energy.get("sess_start"):
                    energy["sess_start"] = nowt
                if dt <= 30:
                    hd = energy.setdefault("hours", {})
                    dk = datetime.date.today().isoformat()
                    hd[dk] = hd.get(dk, 0.0) + dt / 3600.0
            elif energy.get("sess_start"):
                rec = {"start": energy["sess_start"], "end": nowt, "secs": max(0, nowt - energy["sess_start"]), "wh": round(energy.get("sess_wh", 0.0), 1)}
                energy["last_sess"] = rec
                energy.setdefault("sessions", []).append(rec)
                energy["sessions"] = energy["sessions"][-40:]
                energy["sess_start"] = None
                energy["sess_wh"] = 0.0
        if time.time() - saved > 60:
            try:
                with _lock, open(METER_FILE, "w") as f:
                    json.dump(energy, f)
            except Exception:
                pass
            saved = time.time()
        if not is_online():
            last = 0.0
            power_state = {"ok": False, "online": False}
            continue
        try:
            s = read_sensors()
            total = (s["cpu"] + s["gpu"] + BASE_W) / PSU_EFF
            now = time.time()
            if last and now - last <= 30:
                day = datetime.date.today().isoformat()
                with _lock:
                    energy["days"][day] = energy["days"].get(day, 0.0) + total * (now - last) / 3600.0
                    if energy.get("sess_start"):
                        energy["sess_wh"] = energy.get("sess_wh", 0.0) + total * (now - last) / 3600.0
            last = now
            disk = max(s["disks"], key=lambda x: x[1]) if s["disks"] else None
            power_state = {"ok": True, "online": True, "watts": round(total), "cpu": round(s["cpu"]),
                           "gpu": round(s["gpu"]), "base": BASE_W,
                           "cpu_t": None if s["cpu_t"] is None else round(s["cpu_t"]),
                           "gpu_t": None if s["gpu_t"] is None else round(s["gpu_t"]),
                           "disk_used": None if disk is None else round(disk[1]),
                           "disk_name": None if disk is None else disk[0],
                           "drives": s["drives"]}
            check_alerts(s)
        except Exception:
            last = 0.0
            power_state = {"ok": False, "online": True}


def power_report():
    today = datetime.date.today()
    with _lock:
        days = dict(energy["days"])
    month = today.strftime("%Y-%m")
    r = dict(power_state)
    r["vacation"] = vacation
    r["today_wh"] = round(days.get(today.isoformat(), 0.0), 1)
    r["month_wh"] = round(sum(v for k, v in days.items() if k.startswith(month)), 1)
    r["total_wh"] = round(sum(days.values()), 1)
    with _lock:
        ss = energy.get("sess_start")
        ls = energy.get("last_sess")
        hrs = dict(energy.get("hours", {}))
        swh = energy.get("sess_wh", 0.0)
        slist = list(energy.get("sessions", []))[-12:]
    r["session_s"] = int(time.time() - ss) if ss else None
    r["last_sess_s"] = int(ls["secs"]) if ls else None
    r["session_wh"] = round(swh, 1) if ss else None
    r["last_sess_wh"] = ls.get("wh") if ls else None
    r["sessions"] = [[int(x["start"]), int(x["secs"]), x.get("wh", 0.0)] for x in reversed(slist)]
    r["hours_today"] = round(hrs.get(today.isoformat(), 0.0), 2)
    r["hours_month"] = round(sum(v for k, v in hrs.items() if k.startswith(month)), 1)
    hist = []
    for i in range(29, -1, -1):
        d = (today - datetime.timedelta(days=i)).isoformat()
        hist.append([d, round(days.get(d, 0.0), 1)])
    r["history"] = hist
    return r


# ---------------- Agent (sur le PC) ----------------
class AgentHandler(BaseHTTPRequestHandler):
    def _reply(self, code, text):
        self.send_response(code)
        self.end_headers()
        self.wfile.write(text.encode())

    def do_GET(self):
        self._reply(200, "ok")

    def do_POST(self):
        if self.headers.get("X-Secret") != SECRET:
            return self._reply(403, "interdit")
        if self.path != "/shutdown":
            return self._reply(404, "inconnu")
        system = platform.system()
        if system == "Windows":
            cmd = ["shutdown", "/s", "/t", "5"]
        else:  # Linux / macOS (lancer l'agent avec sudo)
            cmd = ["shutdown", "-h", "now"]
        self._reply(200, "extinction")
        subprocess.Popen(cmd)

    def log_message(self, *a):
        pass


# ---------------- Serveur web ----------------
HTML = """<!doctype html>
<html lang="fr"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Mon PC</title>
<style>
  :root { --bg:#f5f5f4; --fg:#1c1917; --card:#fff; --muted:#78716c; }
  @media (prefers-color-scheme: dark) {
    :root { --bg:#1c1917; --fg:#fafaf9; --card:#292524; --muted:#a8a29e; }
  }
  body { margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
         font-family:system-ui,sans-serif; background:var(--bg); color:var(--fg); }
  .card { background:var(--card); padding:28px; border-radius:20px; width:min(340px,90vw);
          box-shadow:0 4px 24px rgba(0,0,0,.1); text-align:center; }
  h1 { margin:0 0 6px; font-size:22px; }
  .status { color:var(--muted); margin-bottom:22px; display:flex; gap:8px;
            align-items:center; justify-content:center; }
  .dot { width:12px; height:12px; border-radius:50%; background:#a8a29e; }
  .dot.on { background:#16a34a; } .dot.off { background:#dc2626; }
  input { width:100%; box-sizing:border-box; padding:12px; margin-bottom:14px; font-size:16px;
          border-radius:12px; border:1px solid var(--muted); background:transparent; color:var(--fg);
          text-align:center; }
  button { width:100%; padding:16px; margin-bottom:10px; font-size:17px; border:0;
           border-radius:14px; color:#fff; font-weight:600; }
  .wake { background:#16a34a; } .off { background:#dc2626; }
  button:active { opacity:.7; }
  #msg { color:var(--muted); min-height:20px; font-size:14px; }
</style></head><body>
<div class="card">
  <h1>Mon PC</h1>
  <div class="status"><span id="dot" class="dot"></span><span id="st">Vérification…</span></div>
  <input id="pin" type="password" inputmode="numeric" placeholder="Code PIN">
  <button class="wake" onclick="act('wake')">⏻ Allumer</button>
  <button class="off" onclick="act('shutdown')">Éteindre</button>
  <div id="msg"></div>
</div>
<script>
async function refresh(){
  try{
    const r = await (await fetch('/status')).json();
    document.getElementById('dot').className = 'dot ' + (r.online ? 'on' : 'off');
    document.getElementById('st').textContent = r.online ? 'Allumé' : 'Éteint';
  }catch(e){ document.getElementById('st').textContent = 'Serveur injoignable'; }
}
async function act(a){
  if(a==='shutdown' && !confirm('Éteindre le PC ?')) return;
  const msg = document.getElementById('msg');
  msg.textContent = '…';
  try{
    const r = await fetch('/'+a, {method:'POST',
      body: JSON.stringify({pin: document.getElementById('pin').value})});
    const j = await r.json();
    msg.textContent = j.message;
  }catch(e){ msg.textContent = 'Erreur réseau'; }
  setTimeout(refresh, 2000);
}
refresh(); setInterval(refresh, 4000);
</script></body></html>"""


# ---------- Suivi des calories (analyse photo / description par Claude, clé API stockée uniquement sur la tablette) ----------
CAL_FILE = os.path.expanduser("~/wol_cal.json")
def cal_load():
    try:
        with open(CAL_FILE, encoding="utf-8") as f:
            d = json.load(f)
            if isinstance(d, dict):
                return d
    except Exception:
        pass
    return {}


def cal_save(d):
    tmp = CAL_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False)
    os.replace(tmp, CAL_FILE)


def alc_day_items(date):
    """Boissons alcoolisées du jour, présentées comme des lignes de calories (liées à l'onglet Alcool)."""
    out = []
    for x in alc_load().get("drinks", []):
        try:
            if datetime.date.fromtimestamp(x.get("ts", 0) / 1000.0).isoformat() != date:
                continue
        except Exception:
            continue
        q = int(x.get("qty", 1))
        k = int(x.get("kcal") or round(x.get("ml", 0) * q * x.get("abv", 0) * 0.8 * 7 / 100.0))
        out.append({"id": 10 ** 13 + int(x.get("id", 0)), "alc": True, "alcId": x.get("id"), "name": x.get("name", ""),
                    "qty": (str(q) + " × " if q > 1 else "") + ("%g" % (x.get("ml", 0) / 10.0)) + " cl · " + ("%g" % x.get("abv", 0)) + " %",
                    "kcal": k, "p": 0.0, "c": 0.0, "f": 0.0})
    return out


def cal_report(date):
    d = cal_load()
    cfg = d.get("cfg", {})
    days = d.get("days", {})
    byday = {k: int(sum(i.get("kcal", 0) for i in v)) for k, v in days.items()}
    for x in alc_load().get("drinks", []):
        try:
            k = datetime.date.fromtimestamp(x.get("ts", 0) / 1000.0).isoformat()
        except Exception:
            continue
        byday[k] = byday.get(k, 0) + int(x.get("kcal") or round(x.get("ml", 0) * x.get("qty", 1) * x.get("abv", 0) * 0.8 * 7 / 100.0))
    tot = sorted(byday.items())[-14:]
    plan = weight_plan()
    goal = plan["goal"] if plan else int(cfg.get("goal", 2000))
    return {"date": date, "items": days.get(date, []) + alc_day_items(date), "goal": goal, "auto": bool(plan), "plan": plan,
            "recent": [{"date": k, "kcal": v} for k, v in tot]}


def alc_search(q):
    """Recherche de boissons alcoolisées par marque dans Open Food Facts (degré et calories pour 100 ml)."""
    out, seen = [], set()
    for p in off_products(q, 40):
        n = p.get("nutriments", {})
        name = (p.get("product_name") or "").strip()
        try:
            abv = float(n.get("alcohol_100g") or n.get("alcohol_value") or n.get("alcohol") or 0)
        except Exception:
            abv = 0
        if not name or abv <= 0 or abv > 96:
            continue
        brand = str(p.get("brands") or "").split(",")[0].strip()[:30]
        key = (name.lower(), brand.lower(), round(abv, 1))
        if key in seen:
            continue
        seen.add(key)
        kcal = n.get("energy-kcal_100g")
        if kcal is None and n.get("energy_100g") is not None:
            kcal = float(n["energy_100g"]) / 4.184
        out.append({"name": name[:60], "brand": brand, "abv": round(abv, 1), "kcal": round(float(kcal)) if kcal is not None else None})
        if len(out) >= 15:
            break
    return {"items": out}


_off_cache = {}


def off_products(q, size=20):
    """Recherche Open Food Facts : moteur récent (search-a-licious) puis ancienne recherche, avec nouvel essai si le serveur est surchargé."""
    key = (q.strip().lower(), size)
    hit = _off_cache.get(key)
    if hit and time.time() - hit[0] < 3600:
        return hit[1]
    hdr = {"User-Agent": "MonPC-Wol/1.0 (usage personnel)"}
    fields = "code,product_name,brands,nutriments,serving_quantity"
    urls = [("https://search.openfoodfacts.org/search?" + urllib.parse.urlencode({"q": q, "page_size": size, "fields": fields, "langs": "fr"}), "hits"),
            ("https://world.openfoodfacts.org/cgi/search.pl?" + urllib.parse.urlencode({"search_terms": q, "search_simple": 1, "action": "process", "json": 1,
                                                                                         "page_size": size, "lc": "fr", "fields": fields}), "products"),
            ("https://world.openfoodfacts.org/cgi/search.pl?" + urllib.parse.urlencode({"search_terms": q, "search_simple": 1, "action": "process", "json": 1,
                                                                                         "page_size": size, "lc": "fr", "fields": fields}), "products")]
    last = None
    for i, (url, k) in enumerate(urls):
        try:
            if i == 2:
                time.sleep(2)
            res = json.loads(urllib.request.urlopen(urllib.request.Request(url, headers=hdr), timeout=14).read())
            prods = res.get(k) or res.get("products") or res.get("hits") or []
            out = []
            for p in prods:
                if not isinstance(p, dict):
                    continue
                b = p.get("brands")
                if isinstance(b, list):
                    b = b[0] if b else ""
                out.append({"product_name": p.get("product_name") or "", "brands": b or "", "nutriments": p.get("nutriments") or {},
                            "serving_quantity": p.get("serving_quantity")})
            if out:
                _off_cache[key] = (time.time(), out)
                return out
            last = None
        except Exception as e:
            last = e
    if last is not None:
        raise RuntimeError("La base Open Food Facts est surchargée, réessaie dans quelques minutes (ou utilise « Décrire mon repas »).")
    return []


def cal_search(q):
    """Recherche gratuite d'aliments dans Open Food Facts (valeurs pour 100 g)."""
    out = []
    for p in off_products(q, 20):
        n = p.get("nutriments", {})
        name = (p.get("product_name") or "").strip()
        kcal = n.get("energy-kcal_100g")
        if kcal is None and n.get("energy_100g") is not None:
            kcal = float(n["energy_100g"]) / 4.184
        if not name or kcal is None:
            continue
        try:
            serv = float(p.get("serving_quantity") or 0)
        except Exception:
            serv = 0
        out.append({"name": name[:70], "brand": str(p.get("brands") or "").split(",")[0][:30], "kcal": round(float(kcal)),
                    "p": round(float(n.get("proteins_100g") or 0), 1), "c": round(float(n.get("carbohydrates_100g") or 0), 1),
                    "f": round(float(n.get("fat_100g") or 0), 1), "serving": serv})
        if len(out) >= 12:
            break
    return {"items": out}


def cal_foods(q):
    """Aliments de la table locale (instantané, sans internet), valeurs pour 100 g."""
    words = [_stem(w) for w in re.findall(r"[a-z']+", _norm(q))]
    out = []
    for f in FOODS:
        txt = " ".join(_stem(w) for w in re.findall(r"[a-z']+", _norm(" ".join(f[0]) + " " + f[6])))
        toks = txt.split()
        if all(any(t.startswith(w) for t in toks) for w in words):
            out.append({"name": f[6], "brand": "", "kcal": round(f[1]), "p": f[2], "c": f[3], "f": f[4], "serving": f[5]})
    out.sort(key=lambda x: x["name"].lower())
    return {"items": out[:120]}


# ---------- Saisie en langage naturel : "2 oeufs, 150 g de riz, 1 pomme" ----------
# (alias, kcal/100g, protéines, glucides, lipides, grammes par unité, nom affiché)
FOODS = [
    (["oeuf", "oeuf dur", "oeuf au plat", "omelette"], 143, 12.6, 0.7, 9.5, 60, "Œuf"),
    (["blanc d'oeuf"], 52, 11, 0.7, 0.2, 33, "Blanc d'œuf"),
    (["jaune d'oeuf"], 322, 16, 3.6, 27, 17, "Jaune d'œuf"),
    (["baguette"], 270, 9, 55, 1.2, 250, "Baguette"),
    (["pain complet"], 250, 9, 45, 3, 30, "Pain complet"),
    (["pain de mie"], 265, 8, 49, 3.5, 25, "Pain de mie"),
    (["pain", "tartine"], 270, 9, 55, 1.2, 30, "Pain"),
    (["pates", "spaghetti", "macaroni", "tagliatelle", "penne", "coquillette"], 158, 5.8, 31, 0.9, 180, "Pâtes cuites"),
    (["gnocchi", "gnocchis"], 150, 3.5, 32, 0.6, 200, "Gnocchis (pomme de terre)"),
    (["semoule", "couscous"], 112, 3.8, 23, 0.2, 150, "Semoule / couscous cuit"),
    (["boulgour", "boulghour"], 83, 3.1, 18.6, 0.2, 150, "Boulgour cuit"),
    (["nouille", "nouilles"], 138, 4.5, 25, 2.1, 180, "Nouilles cuites"),
    (["polenta"], 70, 1.6, 15, 0.3, 200, "Polenta cuite"),
    (["ravioli", "raviolis"], 95, 3.5, 14, 2.5, 250, "Ravioli en sauce"),
    (["lasagne", "lasagnes"], 150, 8, 13, 7, 300, "Lasagnes bolognaise"),
    (["croque-monsieur", "croque monsieur", "croque"], 260, 13, 22, 13, 150, "Croque-monsieur"),
    (["champignon", "champignons"], 22, 3.1, 3.3, 0.3, 80, "Champignons"),
    (["porc", "roti de porc", "roti de porc", "filet mignon"], 190, 27, 0, 9, 120, "Porc cuit"),
    (["kebab"], 215, 12, 20, 9, 350, "Kebab (sandwich)"),
    (["tacos"], 235, 11, 21, 11, 400, "Tacos"),
    (["creme fraiche", "creme"], 292, 2.2, 2.9, 30, 15, "Crème fraîche"),
    (["riz"], 130, 2.7, 28, 0.3, 150, "Riz cuit"),
    (["quinoa"], 120, 4.4, 21, 1.9, 150, "Quinoa cuit"),
    (["lentille"], 116, 9, 20, 0.4, 150, "Lentilles cuites"),
    (["pois chiche"], 164, 8.9, 27, 2.6, 150, "Pois chiches cuits"),
    (["pomme de terre", "patate"], 86, 1.8, 20, 0.1, 150, "Pommes de terre cuites"),
    (["puree"], 90, 2, 14, 3, 200, "Purée"),
    (["frite"], 312, 3.4, 41, 15, 150, "Frites"),
    (["blanc de poulet", "poulet", "escalope de poulet"], 165, 31, 0, 3.6, 120, "Poulet cuit"),
    (["dinde", "escalope de dinde"], 135, 29, 0, 1.5, 120, "Dinde cuite"),
    (["steak hache", "steak", "boeuf", "viande hachee"], 215, 20, 0, 15, 125, "Bœuf haché cuit"),
    (["saucisse"], 300, 13, 2, 27, 75, "Saucisse"),
    (["jambon blanc", "jambon"], 110, 19, 0.5, 3.5, 40, "Jambon blanc"),
    (["jambon cru"], 230, 26, 0, 14, 25, "Jambon cru"),
    (["saumon"], 208, 20, 0, 13, 130, "Saumon"),
    (["thon"], 116, 26, 0, 1, 100, "Thon au naturel"),
    (["crevette"], 99, 24, 0, 0.3, 100, "Crevettes"),
    (["poisson"], 120, 22, 0, 3, 130, "Poisson"),
    (["lait"], 46, 3.2, 4.8, 1.6, 250, "Lait demi-écrémé"),
    (["yaourt", "yogourt", "yaourt nature"], 55, 4, 6, 1.5, 125, "Yaourt nature"),
    (["fromage blanc"], 45, 7, 4, 0.2, 100, "Fromage blanc 0 %"),
    (["camembert"], 300, 20, 0.5, 24, 30, "Camembert"),
    (["emmental", "gruyere", "comte"], 380, 28, 0, 29, 30, "Emmental"),
    (["fromage"], 350, 24, 1, 28, 30, "Fromage"),
    (["beurre"], 740, 0.7, 0.6, 82, 10, "Beurre"),
    (["huile d'olive", "huile"], 900, 0, 0, 100, 13, "Huile"),
    (["mayonnaise", "mayo"], 680, 1, 1, 75, 15, "Mayonnaise"),
    (["ketchup"], 100, 1, 24, 0.1, 15, "Ketchup"),
    (["pomme"], 52, 0.3, 14, 0.2, 150, "Pomme"),
    (["banane"], 90, 1.1, 20, 0.3, 120, "Banane"),
    (["orange"], 47, 0.9, 12, 0.1, 150, "Orange"),
    (["clementine", "mandarine"], 47, 0.8, 12, 0.2, 70, "Clémentine"),
    (["raisin"], 70, 0.7, 17, 0.2, 100, "Raisin"),
    (["fraise"], 33, 0.7, 7.7, 0.3, 100, "Fraises"),
    (["poire"], 57, 0.4, 15, 0.1, 150, "Poire"),
    (["kiwi"], 60, 1.1, 14, 0.5, 80, "Kiwi"),
    (["avocat"], 160, 2, 9, 15, 150, "Avocat"),
    (["compote"], 70, 0.3, 16, 0.2, 100, "Compote"),
    (["tomate"], 18, 0.9, 3.9, 0.2, 120, "Tomate"),
    (["carotte"], 41, 0.9, 10, 0.2, 80, "Carotte"),
    (["salade", "laitue"], 15, 1.4, 2.9, 0.2, 50, "Salade verte"),
    (["haricot vert"], 31, 1.8, 7, 0.2, 150, "Haricots verts"),
    (["brocoli"], 34, 2.8, 7, 0.4, 150, "Brocoli"),
    (["courgette"], 17, 1.2, 3, 0.3, 150, "Courgette"),
    (["concombre"], 15, 0.7, 3.6, 0.1, 100, "Concombre"),
    (["soupe"], 40, 1, 6, 1, 300, "Soupe de légumes"),
    (["croissant"], 406, 8, 45, 21, 60, "Croissant"),
    (["pain au chocolat"], 420, 7, 46, 23, 70, "Pain au chocolat"),
    (["cereale", "muesli"], 380, 8, 78, 2, 40, "Céréales"),
    (["flocon d'avoine", "avoine"], 370, 13, 60, 7, 40, "Flocons d'avoine"),
    (["chocolat noir"], 540, 6, 50, 35, 6, "Chocolat noir"),
    (["chocolat"], 535, 7.5, 57, 30, 6, "Chocolat au lait"),
    (["nutella", "pate a tartiner"], 540, 6, 58, 31, 15, "Pâte à tartiner"),
    (["confiture"], 250, 0.4, 60, 0.1, 20, "Confiture"),
    (["miel"], 300, 0.3, 82, 0, 20, "Miel"),
    (["sucre"], 400, 0, 100, 0, 5, "Sucre"),
    (["biscuit", "gateau sec"], 450, 6, 70, 16, 10, "Biscuit"),
    (["gateau", "cake"], 400, 5, 50, 20, 80, "Gâteau"),
    (["glace"], 200, 3.5, 24, 11, 70, "Glace"),
    (["chips"], 540, 6, 50, 35, 30, "Chips"),
    (["amande"], 580, 21, 22, 50, 25, "Amandes"),
    (["cacahuete"], 600, 26, 16, 49, 25, "Cacahuètes"),
    (["noix"], 650, 15, 14, 65, 25, "Noix"),
    (["pizza"], 250, 11, 33, 9, 350, "Pizza"),
    (["burger", "hamburger"], 250, 13, 24, 11, 200, "Burger"),
    (["sandwich", "sandwich jambon beurre"], 235, 10, 28, 9, 190, "Sandwich jambon-beurre"),
    (["wrap", "tortilla"], 300, 8, 50, 7, 60, "Wrap"),
    (["jus d'orange", "jus de fruit", "jus"], 45, 0.7, 10, 0.2, 200, "Jus d'orange"),
    (["coca", "soda", "limonade", "boisson sucree"], 42, 0, 10.6, 0, 330, "Soda"),
    (["cafe"], 2, 0.1, 0, 0, 150, "Café (sans sucre)"),
    (["the"], 1, 0, 0.2, 0, 200, "Thé (sans sucre)"),
]
_SP = {"cuillere a soupe": 15, "cuilleres a soupe": 15, "cas": 15, "cuillere a cafe": 5, "cuilleres a cafe": 5, "cac": 5}
_ML = {"g": 1, "gr": 1, "gramme": 1, "grammes": 1, "kg": 1000, "ml": 1, "cl": 10, "l": 1000, "litre": 1000, "litres": 1000}
_NUM = {"un": 1, "une": 1, "deux": 2, "trois": 3, "quatre": 4, "cinq": 5, "six": 6, "demi": 0.5, "demie": 0.5}


def _norm(s):
    import unicodedata
    s = s.lower().replace("œ", "oe").replace("’", "'")
    s = "".join(c for c in unicodedata.normalize("NFD", s) if unicodedata.category(c) != "Mn")
    return s


def _stem(w):
    return w[:-1] if len(w) > 3 and w[-1] in "sx" else w


def _find_food(txt):
    words = [_stem(w) for w in re.findall(r"[a-z']+", txt)]
    joined = " " + " ".join(words) + " "
    best = None
    for f in FOODS:
        for al in f[0]:
            a = " ".join(_stem(w) for w in re.findall(r"[a-z']+", al))
            if (" " + a + " ") in joined or (a in words):
                if best is None or len(a) > best[0]:
                    best = (len(a), f)
    return best[1] if best else None


def cal_parse(text):
    items, unknown = [], []
    parts = re.split(r"[,;+\n]| et | avec ", _norm(text))
    for part in parts:
        part = part.strip()
        if not part:
            continue
        part = part.replace("1/2", "0.5")
        m = re.match(r"^(\d+(?:[.,]\d+)?|un|une|deux|trois|quatre|cinq|six|demi|demie)?\s*"
                     r"(cuilleres? a soupe|cuilleres? a cafe|cas|cac|kg|gr|g|gramme|grammes|ml|cl|litres?|l|verres?|bols?|tranches?|parts?|portions?|boules?|carres?|morceaux?|pieces?|poignees?)?(?=\s|$|\d)\s*(?:de |d'|du |des )?(.*)$", part)
        n_s, unit, rest = (m.group(1), m.group(2), m.group(3)) if m else (None, None, part)
        n = None
        if n_s:
            n = _NUM.get(n_s) if n_s in _NUM else float(n_s.replace(",", "."))
        if n is None:
            m2 = re.search(r"(\d+(?:[.,]\d+)?)\s*(kg|gr|g|ml|cl|l)\b", rest)
            if m2:
                n, unit = float(m2.group(1).replace(",", ".")), m2.group(2)
                rest = (rest[:m2.start()] + " " + rest[m2.end():]).strip()
        f = _find_food(rest)
        if not f:
            unknown.append(part)
            continue
        alias, kcal, p, c, fat, unit_g, name = f
        n = 1 if n is None else n
        if unit in _ML:
            g = n * _ML[unit]
        elif unit and unit.startswith("cuiller") or unit in ("cas", "cac"):
            g = n * (13 if "huile" in name.lower() else _SP.get(unit if unit in _SP else ("cuillere a cafe" if "cafe" in unit else "cuillere a soupe"), 15))
        elif unit and unit.startswith("verre"):
            g = n * 200
        elif unit and unit.startswith("bol"):
            g = n * 250
        else:
            g = n * unit_g
        k = g / 100.0
        items.append({"name": name, "qty": (("%g" % n) + " × " + str(unit_g) + " g" if (not unit and n != 1) else str(int(round(g))) + " g"),
                      "kcal": int(round(kcal * k)), "p": round(p * k, 1), "c": round(c * k, 1), "f": round(fat * k, 1)})
    return {"items": items, "unknown": unknown}


# ---------- Poids et déficit calorique ----------
WEIGHT_FILE = os.path.expanduser("~/wol_weight.json")


def weight_load():
    try:
        with open(WEIGHT_FILE, encoding="utf-8") as f:
            d = json.load(f)
            if isinstance(d, dict):
                return d
    except Exception:
        pass
    return {}


def weight_save(d):
    tmp = WEIGHT_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False)
    os.replace(tmp, WEIGHT_FILE)


def weight_plan(d=None):
    """Calories maximales par jour pour perdre le poids visé au rythme choisi (Mifflin-St Jeor)."""
    d = d if d is not None else weight_load()
    pr = d.get("profile") or {}
    ents = sorted(d.get("entries", []), key=lambda e: e["date"])
    if not ents or not all(pr.get(k) for k in ("age", "cm", "act", "sex")):
        return None
    kg = float(ents[-1]["kg"])
    bmr = 10 * kg + 6.25 * float(pr["cm"]) - 5 * float(pr["age"]) + (5 if pr["sex"] == "m" else -161)
    tdee = bmr * float(pr["act"])
    pace = float(pr.get("pace", 0.5))
    goal = tdee - pace * 7700 / 7
    floor = 1500 if pr["sex"] == "m" else 1200
    limited = goal < floor
    goal = max(goal, floor)
    real_def = max(0.0, tdee - goal)
    target = float(pr.get("target") or 0)
    weeks = None
    if target and kg > target and real_def > 0:
        weeks = round((kg - target) / (real_def * 7 / 7700), 1)
    return {"kg": kg, "bmr": round(bmr), "tdee": round(tdee), "goal": int(round(goal)), "deficit": int(round(real_def)), "limited": limited, "weeks": weeks}


def weight_report():
    d = weight_load()
    return {"profile": d.get("profile") or {}, "entries": sorted(d.get("entries", []), key=lambda e: e["date"])[-400:], "plan": weight_plan(d)}


# ---------- Budget : relevés bancaires importés (CSV / OFX / QIF), stockés uniquement sur la tablette ----------
BUDGET_FILE = os.path.expanduser("~/wol_budget.json")
_CATS = [
    ("Courses", ["carrefour", "leclerc", "auchan", "lidl", "intermarche", "monoprix", "franprix", "casino", "aldi", "picard", "biocoop", "supermarche", "super u", "u express", "cora", "netto"]),
    ("Restaurants", ["restaurant", "resto", "mcdo", "mcdonald", "burger", "kfc", "uber eats", "ubereats", "deliveroo", "just eat", "kebab", "pizza", "boulang", "brasserie", "cafe ", "sushi", "subway", "quick"]),
    ("Transport", ["sncf", "ratp", "navigo", "uber ", "bolt", "total", "esso", "bp ", "shell", "peage", "autoroute", "vinci", "essence", "carburant", "blablacar", "parking", "flixbus"]),
    ("Abonnements", ["netflix", "spotify", "disney", "prime video", "amazon prime", "canal", "youtube", "apple.com", "google ", "free mobile", "freebox", "orange", "sfr", "bouygues", "edf", "engie", "assurance", "mutuelle", "navigo", "deezer", "openai", "anthropic", "icloud"]),
    ("Logement", ["loyer", "syndic", "foncia", "ikea", "leroy merlin", "castorama", "bricorama"]),
    ("Santé", ["pharmacie", "docteur", "medecin", "dentiste", "opticien", "hopital", "doctolib", "kine"]),
    ("Loisirs", ["steam", "fnac", "cinema", "cine", "playstation", "xbox", "nintendo", "decathlon", "bar ", "pub ", "concert", "billetterie", "ticketmaster", "twitch"]),
    ("Shopping", ["amazon", "zalando", "cdiscount", "vinted", "aliexpress", "shein", "h&m", "zara", "kiabi", "action ", "darty", "boulanger", "temu"]),
    ("Retraits", ["retrait", "dab ", "distributeur"]),
]


def _cat_of(label, amount):
    l = _norm(label)
    if amount > 0:
        if any(k in l for k in ("salaire", "paie", "virement de", "vir sepa recu", "caf ", "pole emploi", "france travail", "remboursement", "cpam")):
            return "Revenus"
        return "Entrées"
    for name, keys in _CATS:
        if any(k in l for k in keys):
            return name
    if "virement" in l or "vir " in l:
        return "Virements"
    return "Autres"


def _num(s):
    s = str(s).strip().replace("\u2212", "-").replace("\xa0", "").replace(" ", "").replace("€", "").replace("EUR", "")
    if not s:
        return None
    neg = s.startswith("(") and s.endswith(")")
    s = s.strip("()")
    if "," in s and "." in s:
        s = s.replace(".", "").replace(",", ".") if s.rfind(",") > s.rfind(".") else s.replace(",", "")
    else:
        s = s.replace(",", ".")
    try:
        v = float(s)
    except Exception:
        return None
    return -v if neg else v


def _date(s):
    s = str(s).strip()
    m = re.match(r"^(\d{4})[-/.]?(\d{2})[-/.]?(\d{2})", s)
    if m and (len(s) == 8 or not re.match(r"^\d{2}[-/.]", s)):
        y, mo, d = m.groups()
    else:
        m = re.match(r"^(\d{1,2})[-/.](\d{1,2})[-/.](\d{2,4})", s)
        if not m:
            return None
        d, mo, y = m.groups()
        if len(y) == 2:
            y = "20" + y
    try:
        return datetime.date(int(y), int(mo), int(d)).isoformat()
    except Exception:
        return None


def _parse_ofx(text):
    tx, bal = [], None
    acc = re.search(r"<ACCTID>([^<\r\n]*)", text, re.I)
    suf = acc.group(1).strip()[-4:] if acc else ""
    for blk in re.findall(r"<STMTTRN>(.*?)(?:</STMTTRN>|(?=<STMTTRN>)|$)", text, re.S | re.I):
        g = lambda tag: (re.search(r"<" + tag + r">([^<\r\n]*)", blk, re.I) or [None, ""])[1].strip()
        dt, amt = _date(g("DTPOSTED")), _num(g("TRNAMT"))
        if dt and amt is not None:
            tx.append({"date": dt, "label": (g("NAME") + " " + g("MEMO")).strip()[:90] or "Opération", "amount": amt, "suf": suf})
    m = re.search(r"<LEDGERBAL>.*?<BALAMT>([^<\r\n]*).*?<DTASOF>([^<\r\n]*)", text, re.S | re.I)
    if m and _num(m.group(1)) is not None and _date(m.group(2)):
        bal = {"date": _date(m.group(2)), "amount": _num(m.group(1))}
    return tx, ({suf: bal} if bal else {})


def _parse_qif(text):
    tx, cur = [], {}
    for ln in text.splitlines():
        ln = ln.strip()
        if not ln:
            continue
        c, v = ln[0], ln[1:].strip()
        if c == "^":
            if cur.get("date") and cur.get("amount") is not None:
                tx.append({"date": cur["date"], "label": (cur.get("label") or "Opération")[:90], "amount": cur["amount"], "suf": ""})
            cur = {}
        elif c == "D":
            cur["date"] = _date(v.replace("'", "/"))
        elif c == "T" or c == "U":
            cur["amount"] = _num(v)
        elif c in "PM" and not cur.get("label"):
            cur["label"] = v
    return tx, {}


def _parse_csv(text):
    import csv
    import io
    lines = [l for l in text.splitlines() if l.strip()]
    if not lines:
        return [], {}
    # entête = première ligne contenant un mot-clé de date ET de montant/débit
    hi = 0
    for i, l in enumerate(lines[:30]):
        n = _norm(l)
        if "date" in n and any(k in n for k in ("montant", "debit", "credit", "amount")):
            hi = i
            break
    sample = "\n".join(lines[hi:hi + 5])
    delim = max(";,\t|", key=lambda d: sample.count(d))
    rows = list(csv.reader(io.StringIO("\n".join(lines[hi:])), delimiter=delim))
    head = [_norm(h).strip() for h in rows[0]]

    def col(*keys, excl=()):
        for i, h in enumerate(head):
            if any(k in h for k in keys) and not any(e in h for e in excl):
                return i
        return None
    c_date = col("date operation", "date d'operation", "date de l'operation", "date comptab", "date")
    c_val = col("montant", "amount")
    c_deb = col("debit")
    c_cre = col("credit")
    c_lab = col("libelle", "detail", "description", "label", "objet", "intitule", "nom")
    c_bal = col("solde", "balance")
    c_det = col("detail", "complement")
    c_acc = col("accountnum", "numero de compte", "num compte")
    c_cat = col("categoryparent", "categorie parent") if col("categoryparent", "categorie parent") is not None else col("category")
    if c_det == c_lab:
        c_det = None
    if c_date is None or (c_val is None and c_deb is None and c_cre is None):
        return [], {}
    tx, bals = [], {}
    for r in rows[1:]:
        if len(r) <= c_date:
            continue
        d = _date(r[c_date])
        if not d:
            continue
        if c_val is not None and len(r) > c_val and _num(r[c_val]) is not None:
            a = _num(r[c_val])
        else:
            deb = _num(r[c_deb]) if c_deb is not None and len(r) > c_deb else None
            cre = _num(r[c_cre]) if c_cre is not None and len(r) > c_cre else None
            if deb is None and cre is None:
                continue
            a = (cre or 0) - abs(deb or 0)
        lab = r[c_lab].strip() if c_lab is not None and len(r) > c_lab else ""
        if c_det is not None and len(r) > c_det and r[c_det].strip() and r[c_det].strip() not in lab:
            lab = (lab + " " + r[c_det].strip()).strip()
        suf = r[c_acc].strip()[-4:] if c_acc is not None and len(r) > c_acc else ""
        item = {"date": d, "label": re.sub(r"\s+", " ", lab or "Opération")[:90], "amount": round(a, 2), "suf": suf}
        if c_cat is not None and len(r) > c_cat and r[c_cat].strip():
            item["bank_cat"] = r[c_cat].strip()[:30]
        tx.append(item)
        if c_bal is not None and len(r) > c_bal and _num(r[c_bal]) is not None:
            cur = bals.get(suf)
            if cur is None or d >= cur["date"]:
                bals[suf] = {"date": d, "amount": _num(r[c_bal])}
    return tx, bals

def budget_load():
    try:
        with open(BUDGET_FILE, encoding="utf-8") as f:
            d = json.load(f)
            if isinstance(d, dict):
                return d
    except Exception:
        pass
    return {}


def budget_save(d):
    tmp = BUDGET_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False)
    os.replace(tmp, BUDGET_FILE)
    try:
        os.chmod(BUDGET_FILE, 0o600)
    except Exception:
        pass


def budget_import(text, acct="Compte"):
    acct = (acct or "Compte").strip()[:30] or "Compte"
    t = text.lstrip(chr(0xFEFF))
    if re.search(r"<OFX>|<STMTTRN>", t, re.I):
        tx, bals = _parse_ofx(t)
    elif re.search(r"^!Type", t, re.M | re.I):
        tx, bals = _parse_qif(t)
    else:
        tx, bals = _parse_csv(t)
    multi = len({x.get("suf", "") for x in tx}) > 1
    name = lambda suf: (acct + " ·" + suf if (multi and suf) else acct)
    d = budget_load()
    old = d.setdefault("tx", [])
    seen = {}
    for x in old:
        k = (x.get("acct", ""), x["date"], x["label"], x["amount"])
        seen[k] = seen.get(k, 0) + 1
    new_seen, added = {}, 0
    for x in tx:
        ac = name(x.get("suf", ""))
        k = (ac, x["date"], x["label"], round(x["amount"], 2))
        new_seen[k] = new_seen.get(k, 0) + 1
        if new_seen[k] > seen.get(k, 0):
            cat = _cat_of(x["label"], x["amount"])
            if x.get("bank_cat") and x["amount"] < 0:
                cat = x["bank_cat"]
            old.append({"id": int(time.time() * 1000) * 100 + added % 100, "acct": ac, "date": x["date"], "label": x["label"], "amount": round(x["amount"], 2), "cat": cat})
            added += 1
    old.sort(key=lambda x: (x["date"], x["id"]))
    d["tx"] = old[-8000:]
    anchors = d.setdefault("anchors", {})
    for suf, bal in bals.items():
        anchors[name(suf)] = bal
    budget_save(d)
    return {"read": len(tx), "added": added, "balance": bool(bals), "account": acct}


def budget_report():
    d = budget_load()
    tx = d.get("tx", [])
    cfg = d.get("cfg", {})
    today = datetime.date.today()
    last = tx[-1]["date"] if tx else None
    anchors = d.get("anchors", {})
    names = sorted({x.get("acct", "Compte") for x in tx} | set(anchors))
    accounts, balance, missing = [], None, []
    for n in names:
        an = anchors.get(n)
        mine = [x for x in tx if x.get("acct", "Compte") == n]
        bal_n = (an["amount"] + sum(x["amount"] for x in mine if x["date"] > an["date"])) if an else None
        accounts.append({"name": n, "balance": None if bal_n is None else round(bal_n, 2), "count": len(mine), "last": mine[-1]["date"] if mine else None})
        if bal_n is None:
            missing.append(n)
        else:
            balance = (balance or 0.0) + bal_n
    # mois civils complets
    months = {}
    for x in tx:
        m = x["date"][:7]
        e = months.setdefault(m, {"in": 0.0, "out": 0.0})
        if x["amount"] >= 0:
            e["in"] += x["amount"]
        else:
            e["out"] += -x["amount"]
    cur_m = today.isoformat()[:7]
    full = sorted(m for m in months if m < cur_m)[-3:]
    save = None
    if full:
        save = sum(months[m]["in"] - months[m]["out"] for m in full) / len(full)
    mlist = [{"month": m, "in": round(months[m]["in"]), "out": round(months[m]["out"]), "net": round(months[m]["in"] - months[m]["out"])} for m in sorted(months)[-6:]]
    # dépenses des 30 derniers jours par catégorie
    since = (today - datetime.timedelta(days=30)).isoformat()
    cats = {}
    for x in tx:
        if x["date"] >= since and x["amount"] < 0:
            cats[x["cat"]] = cats.get(x["cat"], 0.0) - x["amount"]
    cat_list = sorted(({"cat": k, "amount": round(v)} for k, v in cats.items()), key=lambda c: -c["amount"])
    # liste d'achats : ordre (objectif prioritaire d'abord), achats cumulés, date estimée
    reserve = float(cfg.get("reserve", 0) or 0)
    avail = (balance - reserve) if balance is not None else None
    items = [i for i in list_load() if not i.get("done") and float(i.get("price") or 0) > 0]
    prio = cfg.get("prio")
    items.sort(key=lambda i: (0 if i.get("id") == prio else 1))
    wish, cum = [], 0.0
    for i in items:
        price = float(i["price"])
        cum += price
        st, when = "unknown", None
        if avail is not None:
            if avail >= cum:
                st = "now"
            elif save is not None and save > 0:
                months_needed = (cum - avail) / save
                when = (today + datetime.timedelta(days=int(months_needed * 30.44) + 1)).isoformat()
                st = "later"
            else:
                st = "never"
        wish.append({"id": i.get("id"), "name": i.get("name", ""), "price": price, "status": st, "when": when,
                     "prio": i.get("id") == prio, "progress": (max(0.0, min(1.0, (avail or 0) / price)) if avail is not None else 0)})
    return {"balance": None if balance is None else round(balance, 2), "reserve": reserve, "available": None if avail is None else round(avail, 2),
            "save": None if save is None else round(save), "months": mlist, "cats": cat_list[:8], "wish": wish, "last": last, "count": len(tx),
            "accounts": accounts, "missing": missing}


# ---------- Alcool : consommations et profil (le calcul de l'alcoolémie est fait dans l'appli) ----------
ALC_FILE = os.path.expanduser("~/wol_alc.json")


def alc_load():
    try:
        with open(ALC_FILE, encoding="utf-8") as f:
            d = json.load(f)
            if isinstance(d, dict):
                return d
    except Exception:
        pass
    return {}


def alc_save(d):
    tmp = ALC_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False)
    os.replace(tmp, ALC_FILE)


def alc_report():
    d = alc_load()
    cut = (time.time() - 30 * 86400) * 1000
    drinks = sorted((x for x in d.get("drinks", []) if x.get("ts", 0) >= cut), key=lambda x: x["ts"])
    prof = dict(d.get("profile", {}))
    w = weight_load()
    ents = sorted(w.get("entries", []), key=lambda e: e["date"])
    if ents:   # le poids (et le sexe) viennent de l'onglet Poids : dernière pesée
        prof["kg"] = float(ents[-1]["kg"])
        if (w.get("profile") or {}).get("sex") in ("m", "f"):
            prof["sex"] = w["profile"]["sex"]
        prof["fromWeight"] = True
    return {"profile": prof, "drinks": drinks, "now": int(time.time() * 1000)}


RELAY_PORTS = {7878, 8989, 9696, 8081, 8096, 5055, 6767, 8686, 4533}   # services du PC joignables par le relais
_relay_fail = []


class WebHandler(BaseHTTPRequestHandler):
    # Connexion gardée ouverte entre deux touches (le téléphone évite la poignée de main à chaque appui)
    protocol_version = "HTTP/1.1"
    timeout = 30

    def send_header(self, k, v):
        if k.lower() == "content-length":
            self._has_len = True
        super().send_header(k, v)

    def end_headers(self):
        # Sans Content-Length, le client attendrait la fin de connexion : on la ferme comme avant
        if not getattr(self, "_has_len", False):
            super().send_header("Connection", "close")
            self.close_connection = True
        self._has_len = False
        super().end_headers()

    def _json(self, code, data):
        body = json.dumps(data).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    # Relais vers les services du PC : /r/<PIN>/<port>/<chemin>. Sert quand le téléphone, en 5G, ne peut pas joindre le PC directement.
    def _relay(self):
        import http.client, hmac
        n = int(self.headers.get("Content-Length", 0) or 0)
        body = self.rfile.read(n) if n else None
        now = time.time()
        _relay_fail[:] = [t for t in _relay_fail if now - t < 60]
        parts = self.path[3:].split("/", 2)
        pin = urllib.parse.unquote(parts[0]) if parts else ""
        if len(_relay_fail) >= 10:
            return self._json(429, {"message": "Trop d'essais", "relay": 1})
        if PIN and not hmac.compare_digest(pin.encode(), PIN.encode()):
            _relay_fail.append(now)
            return self._json(403, {"message": "Code PIN incorrect", "relay": 1})
        if len(parts) >= 2 and parts[1] == "ping":
            return self._json(200, {"relay": 1})
        if len(parts) < 2 or not parts[1].isdigit() or int(parts[1]) not in RELAY_PORTS:
            return self._json(403, {"message": "Port non autorisé", "relay": 1})
        rest = "/" + (parts[2] if len(parts) > 2 else "")
        keep = ("content-type", "x-api-key", "authorization", "cookie", "range", "accept", "user-agent",
                "x-emby-authorization", "x-mediabrowser-token", "if-none-match", "if-modified-since")
        h = {k: v for k, v in self.headers.items() if k.lower() in keep}
        try:
            c = http.client.HTTPConnection(PC_IP, int(parts[1]), timeout=60)
            c.request(self.command, rest, body=body, headers=h)
            r = c.getresponse()
        except Exception:
            return self._json(502, {"message": "PC injoignable", "relay": 1})
        self.send_response(r.status)
        ok = ("content-type", "content-length", "content-range", "accept-ranges", "set-cookie", "etag",
              "last-modified", "cache-control", "location", "content-disposition")
        for k, v in r.getheaders():
            if k.lower() in ok:
                self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD" and r.status not in (204, 304):
            try:
                while True:
                    b = r.read(65536)
                    if not b:
                        break
                    self.wfile.write(b)
            except Exception:
                self.close_connection = True
        c.close()

    def do_PUT(self):
        if self.path.startswith("/r/"):
            return self._relay()
        self._json(404, {"message": "inconnu"})

    do_DELETE = do_PUT
    do_HEAD = do_PUT

    def do_GET(self):
        if self.path.startswith("/r/"):
            return self._relay()
        if self.path == "/status":
            return self._json(200, {"online": is_online()})
        if self.path == "/power":
            return self._json(200, power_report())
        if self.path.startswith("/tv/status"):
            ip = self.path.split("ip=", 1)[1].split("&")[0] if "ip=" in self.path else ""
            return self._json(200, {"on": bool(ip) and tv_info(ip) is not None})
        if self.path == "/sleep/status":
            return self._json(200, sleep_status())
        if self.path == "/consume-wake":  # appelé par le PC au démarrage
            global last_wake
            if self.headers.get("X-Secret") != SECRET:
                return self._json(403, {"message": "interdit"})
            pending = time.time() - last_wake < 900   # le PC peut mettre plusieurs minutes à démarrer
            last_wake = 0.0
            return self._json(200, {"pending": pending})
        if self.path == "/version":
            return self._json(200, {"version": VERSION})
        if self.path == "/agent-version":
            try:
                with urllib.request.urlopen(f"http://{PC_IP}:{AGENT_PORT}/version", timeout=4) as r:
                    return self._json(200, json.loads(r.read()))
            except Exception as e:
                return self._json(200, {"version": None, "error": str(e)[:120], "target": f"{PC_IP}:{AGENT_PORT}"})
        if self.path == "/seen":
            return self._json(200, {"items": sorted(seen_load())})
        if self.path == "/list":
            return self._json(200, {"items": list_load()})
        if self.path == "/programs":
            return self._json(200, {"items": prog_load()})
        if self.path == "/vacation":
            return self._json(200, {"on": vacation})
        if self.path == "/docker/status":
            try:
                with urllib.request.urlopen(f"http://{PC_IP}:{AGENT_PORT}/docker/status", timeout=4) as r:
                    return self._json(200, json.loads(r.read()))
            except Exception:
                return self._json(200, {"state": "unreachable"})
        if self.path.startswith("/alc/search"):
            qq = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            try:
                return self._json(200, alc_search((qq.get("q") or [""])[0][:80]))
            except Exception as e:
                return self._json(200, {"items": [], "error": (str(e) if isinstance(e, RuntimeError) else "Recherche impossible : " + str(e)[:100])})
        if self.path.startswith("/alc"):
            return self._json(200, alc_report())
        if self.path.startswith("/weight"):
            return self._json(200, weight_report())
        if self.path.startswith("/cal"):
            u = urllib.parse.urlparse(self.path)
            q = urllib.parse.parse_qs(u.query)
            if u.path == "/cal/parse":
                return self._json(200, cal_parse((q.get("q") or [""])[0][:300]))
            if u.path == "/cal/foods":
                return self._json(200, cal_foods((q.get("q") or [""])[0][:60]))
            if u.path == "/cal/search":
                try:
                    return self._json(200, cal_search((q.get("q") or [""])[0][:80]))
                except Exception as e:
                    return self._json(200, {"items": [], "error": (str(e) if isinstance(e, RuntimeError) else "Recherche impossible : " + str(e)[:100])})
            date = (q.get("date") or [datetime.date.today().isoformat()])[0][:10]
            return self._json(200, cal_report(date))
        if self.path == "/music/status":
            try:
                with urllib.request.urlopen(f"http://{PC_IP}:{AGENT_PORT}/music/status", timeout=10) as r:
                    return self._json(200, json.loads(r.read()))
            except urllib.error.HTTPError as e:
                return self._json(200, {"state": "error", "msg": "Mets à jour l'agent du PC (v46) : Réglages → Serveur" if e.code == 404 else f"Erreur du PC ({e.code})"})
            except Exception:
                return self._json(200, {"state": "error", "msg": "PC injoignable"})
        if self.path == "/torrents/status":
            try:
                with urllib.request.urlopen(f"http://{PC_IP}:{AGENT_PORT}/torrents/status", timeout=10) as r:
                    return self._json(200, json.loads(r.read()))
            except urllib.error.HTTPError as e:
                return self._json(200, {"error": "Mets à jour l'agent du PC (v41) : Réglages → Serveur" if e.code == 404 else f"Erreur du PC ({e.code})"})
            except Exception:
                return self._json(200, {"error": "PC injoignable"})
        if self.path == "/docker/stack":
            try:
                with urllib.request.urlopen(f"http://{PC_IP}:{AGENT_PORT}/docker/stack", timeout=14) as r:
                    return self._json(200, json.loads(r.read()))
            except Exception:
                return self._json(200, {"engine": "unreachable"})
        if self.path == "/game/status":
            try:
                with urllib.request.urlopen(f"http://{PC_IP}:{AGENT_PORT}/game/status", timeout=3) as r:
                    return self._json(200, json.loads(r.read()))
            except Exception:
                return self._json(200, {"running": False})
        body = HTML.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        global last_wake, vacation, sleep_plan
        if self.path.startswith("/r/"):
            return self._relay()
        length = int(self.headers.get("Content-Length", 0))
        try:
            data = json.loads(self.rfile.read(length) or b"{}")
        except ValueError:
            data = {}
        if PIN and data.get("pin") != PIN:
            return self._json(403, {"message": "Code PIN incorrect"})
        try:
            if self.path in ("/game/start", "/game/stop"):
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}{self.path}", data=b"",
                                             method="POST", headers={"X-Secret": SECRET})
                data = json.loads(urllib.request.urlopen(req, timeout=20).read())
                msgs = {"already": "Chroniques est déjà allumé",
                        "started": "Démarrage de Chroniques…",
                        "stopped": "Chroniques arrêté",
                        "nothing": "Chroniques n'était pas allumé"}
                return self._json(200, {"message": msgs.get(data.get("result"), "OK")})
            if self.path == "/self-update":
                try:
                    self_update()
                except Exception as e:
                    return self._json(500, {"message": f"Échec de la mise à jour : {e}"})
                self._json(200, {"message": "Tablette mise à jour, redémarrage…"})
                threading.Timer(1.5, restart_self).start()
                return
            if self.path == "/agent-update":
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/self-update", data=b"",
                                             method="POST", headers={"X-Secret": SECRET})
                res = json.loads(urllib.request.urlopen(req, timeout=60).read())
                msgs = {"updated": "Agent du PC mis à jour, redémarrage dans quelques secondes",
                        "invalid": "Fichier téléchargé invalide, rien n'a changé",
                        "error": "Le PC n'a pas pu télécharger la mise à jour"}
                return self._json(200, {"message": msgs.get(res.get("result"), "OK")})
            if self.path == "/programs":
                items = data.get("items")
                if not isinstance(items, list) or len(items) > 100:
                    return self._json(400, {"message": "Liste invalide"})
                clean = [{"name": str(i.get("name", ""))[:60], "path": str(i.get("path", ""))[:500], "args": str(i.get("args", ""))[:500],
                  "admin": bool(i.get("admin")), "clickx": float(i.get("clickx") or 0), "clicky": float(i.get("clicky") or 0)}
                         for i in items if isinstance(i, dict) and i.get("path")]
                tmp = PROG_FILE + ".tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    json.dump(clean, f, ensure_ascii=False)
                os.replace(tmp, PROG_FILE)
                return self._json(200, {"ok": True, "count": len(clean)})
            if self.path == "/run":
                path_ = str(data.get("path", "")).strip()
                if not path_:
                    return self._json(400, {"message": "Chemin manquant"})
                body_ = json.dumps({"path": path_, "args": str(data.get("args", "")), "admin": bool(data.get("admin")),
                                    "clickx": float(data.get("clickx") or 0), "clicky": float(data.get("clicky") or 0)}).encode()
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/run", data=body_, method="POST",
                                             headers={"X-Secret": SECRET, "Content-Type": "application/json"})
                try:
                    res = json.loads(urllib.request.urlopen(req, timeout=20).read())
                except urllib.error.HTTPError as e:
                    return self._json(200, {"ok": False, "message": "Le PC doit avoir l'agent à jour (v21) : Réglages → Serveur" if e.code == 404 else f"Erreur du PC ({e.code})"})
                except Exception:
                    return self._json(200, {"ok": False, "message": "PC injoignable (éteint ?)"})
                msgs = {"started": "Programme lancé sur le PC", "nosession": "Aucune session ouverte sur le PC",
                        "notfound": "Fichier introuvable sur le PC (vérifie le chemin)", "nopath": "Chemin manquant"}
                r = res.get("result")
                return self._json(200, {"ok": r == "started", "message": msgs.get(r, str(r))})
            if self.path == "/list":
                items = data.get("items")
                if not isinstance(items, list) or len(items) > 5000:
                    return self._json(400, {"message": "Liste invalide"})
                list_save(items)
                return self._json(200, {"ok": True, "count": len(items)})
            if self.path == "/seen":
                k = str(data.get("key", ""))[:40]
                if not k:
                    return self._json(400, {"message": "Titre manquant"})
                s = seen_load()
                if data.get("on", True):
                    s.add(k)
                else:
                    s.discard(k)
                seen_save(s)
                return self._json(200, {"ok": True, "count": len(s)})
            if self.path == "/vacation":
                vacation = bool(data.get("on"))
                if vacation:
                    open(VAC_FILE, "w").close()
                elif os.path.exists(VAC_FILE):
                    os.remove(VAC_FILE)
                return self._json(200, {"message": "Mode vacances " + ("activé" if vacation else "désactivé")})
            if self.path == "/tv/wake":
                ip = str(data.get("ip", "")).strip()
                if not ip:
                    return self._json(400, {"message": "Adresse de la télé manquante"})
                ok, msg = tv_wake(ip, str(data.get("mac", "")))
                return self._json(200, {"ok": ok, "message": msg})
            if self.path == "/tv/key":
                ip = str(data.get("ip", "")).strip()
                keys = [k for k in data.get("keys", []) if isinstance(k, str) and k.startswith("KEY_")][:20]
                if not ip or (not keys and not data.get("warm")):
                    return self._json(400, {"message": "Adresse de la télé manquante"})
                try:
                    tv_keys(ip, keys)
                except Exception as e:
                    return self._json(200, {"ok": False, "message": f"Télé injoignable ou refus : {e}"})
                return self._json(200, {"ok": True, "message": "OK"})
            if self.path == "/tv/openapp":
                ip = str(data.get("ip", "")).strip()
                if not ip:
                    return self._json(400, {"message": "Adresse de la télé manquante"})
                try:
                    ok, m = tv_open_app(ip)
                    return self._json(200, {"ok": ok, "message": m})
                except Exception as e:
                    return self._json(200, {"ok": False, "message": f"Télé injoignable ou refus : {e}"})
            if self.path == "/tv/closeapp":
                ip = str(data.get("ip", "")).strip()
                if not ip:
                    return self._json(400, {"message": "Adresse de la télé manquante"})
                try:
                    return self._json(200, {"ok": True, "message": tv_close_app(ip)})
                except Exception as e:
                    return self._json(200, {"ok": False, "message": f"Télé injoignable ou refus : {e}"})
            if self.path == "/sleep/set":
                if data.get("mode") not in ("timer", "end", "episodes", "idle"):
                    return self._json(400, {"message": "Mode inconnu"})
                sleep_start(data)
                return self._json(200, {"message": "Minuteur programmé"})
            if self.path == "/sleep/cancel":
                sleep_plan = None
                sleep_save()
                return self._json(200, {"message": "Minuteur annulé"})
            if self.path == "/screens/off":
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/screens/off", data=b"",
                                             method="POST", headers={"X-Secret": SECRET})
                res = json.loads(urllib.request.urlopen(req, timeout=10).read())
                if res.get("result") == "notask":
                    return self._json(200, {"message": "Tâche écrans non installée sur le PC (voir AJOUTER_ECRANS.ps1)"})
                return self._json(200, {"message": "Écrans éteints (ils se rallument au moindre mouvement de souris)"})
            if self.path.startswith("/alc/"):
                sub = self.path[5:]
                d = alc_load()
                if sub == "profile":
                    d["profile"] = {"kg": max(30.0, min(250.0, float(data.get("kg", 75)))), "sex": "f" if data.get("sex") == "f" else "m"}
                elif sub == "add":
                    ts = int(data.get("ts") or time.time() * 1000)
                    d.setdefault("drinks", []).append({"id": int(time.time() * 1000), "ts": ts, "name": str(data.get("name", ""))[:80],
                                                       "ml": max(1, min(3000, int(data.get("ml", 0)))), "abv": max(0.0, min(96.0, float(data.get("abv", 0)))),
                                                       "qty": max(1, min(30, int(data.get("qty", 1)))),
                                                       "kcal": max(0, min(20000, int(data.get("kcal", 0))))})
                elif sub == "delete":
                    d["drinks"] = [x for x in d.get("drinks", []) if x.get("id") != data.get("id")]
                elif sub == "clear":
                    d["drinks"] = []
                else:
                    return self._json(404, {"message": "inconnu"})
                alc_save(d)
                return self._json(200, alc_report())
            if self.path.startswith("/budget/"):
                sub = self.path[8:]
                if sub == "get":
                    return self._json(200, budget_report())
                if sub == "import":
                    try:
                        res = budget_import(str(data.get("text", ""))[:3000000], str(data.get("acct", "")))
                    except Exception as e:
                        return self._json(200, {"error": "Lecture impossible : " + str(e)[:100]})
                    out = budget_report(); out["import"] = res
                    return self._json(200, out)
                d = budget_load()
                if sub == "balance":
                    amt = _num(data.get("amount", ""))
                    ac = str(data.get("acct", "")).strip()
                    if amt is None or not ac:
                        return self._json(400, {"message": "montant ou compte invalide"})
                    d.setdefault("anchors", {})[ac] = {"date": datetime.date.today().isoformat(), "amount": amt}
                elif sub == "config":
                    cfg = d.setdefault("cfg", {})
                    if "reserve" in data:
                        cfg["reserve"] = max(0.0, min(10 ** 7, float(data["reserve"] or 0)))
                    if "prio" in data:
                        cfg["prio"] = data["prio"] or None
                elif sub == "clear":
                    d = {"cfg": d.get("cfg", {})}
                else:
                    return self._json(404, {"message": "inconnu"})
                budget_save(d)
                return self._json(200, budget_report())
            if self.path.startswith("/weight/"):
                sub = self.path[8:]
                d = weight_load()
                if sub == "profile":
                    pr = d.setdefault("profile", {})
                    for k, lo, hi in (("age", 14, 100), ("cm", 120, 230), ("act", 1.1, 2.0), ("target", 30, 250), ("pace", 0.1, 1.2)):
                        if data.get(k) not in (None, ""):
                            pr[k] = max(lo, min(hi, float(data[k])))
                    if data.get("sex") in ("m", "f"):
                        pr["sex"] = data["sex"]
                elif sub == "add":
                    day = str(data.get("date", datetime.date.today().isoformat()))[:10]
                    kg = max(25.0, min(300.0, float(data.get("kg", 0))))
                    ents = [e for e in d.get("entries", []) if e["date"] != day]
                    ents.append({"date": day, "kg": round(kg, 1)})
                    d["entries"] = sorted(ents, key=lambda e: e["date"])
                elif sub == "delete":
                    d["entries"] = [e for e in d.get("entries", []) if e["date"] != str(data.get("date", ""))]
                else:
                    return self._json(404, {"message": "inconnu"})
                weight_save(d)
                return self._json(200, weight_report())
            if self.path.startswith("/cal/"):
                sub = self.path[5:]
                d = cal_load()
                date = str(data.get("date", datetime.date.today().isoformat()))[:10]
                if sub == "config":
                    cfg = d.setdefault("cfg", {})
                    if data.get("goal"):
                        cfg["goal"] = max(500, min(10000, int(data["goal"])))
                elif sub == "save":
                    day = d.setdefault("days", {}).setdefault(date, [])
                    base = int(time.time() * 1000)
                    for n, i in enumerate(data.get("items", [])[:30]):
                        day.append({"id": base + n, "name": str(i.get("name", ""))[:80], "qty": str(i.get("qty", ""))[:40], "kcal": int(i.get("kcal", 0)),
                                    "p": float(i.get("p", 0)), "c": float(i.get("c", 0)), "f": float(i.get("f", 0))})
                elif sub == "delete":
                    day = d.setdefault("days", {}).get(date, [])
                    d["days"][date] = [i for i in day if i.get("id") != data.get("id")]
                else:
                    return self._json(404, {"message": "inconnu"})
                cal_save(d)
                return self._json(200, cal_report(date))
            if self.path == "/docker/ctl":
                act = str(data.get("action", ""))
                body_ = json.dumps({"action": act, "mem": int(data.get("mem") or 8)}).encode()
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/docker/ctl", data=body_, method="POST",
                                             headers={"X-Secret": SECRET, "Content-Type": "application/json"})
                try:
                    res = json.loads(urllib.request.urlopen(req, timeout=20).read())
                except urllib.error.HTTPError as e:
                    return self._json(200, {"ok": False, "message": "Mets à jour l'agent du PC (v24) : Réglages → Serveur" if e.code == 404 else f"Erreur du PC ({e.code})"})
                except Exception:
                    return self._json(200, {"ok": False, "message": "PC injoignable"})
                msgs = {"started": "Commande envoyée", "busy": "Une opération Docker est déjà en cours", "nodir": "Dossier docker compose introuvable",
                        "nosession": "Aucune session ouverte sur le PC", "bad": "Action inconnue"}
                r = res.get("result")
                return self._json(200, {"ok": r == "started", "message": msgs.get(r, str(r))})
            if self.path in ("/torrents/sweep", "/torrents/auto"):
                body_ = json.dumps({"dry": bool(data.get("dry")), "on": bool(data.get("on"))}).encode()
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}" + self.path, data=body_, method="POST",
                                             headers={"X-Secret": SECRET, "Content-Type": "application/json"})
                try:
                    res = json.loads(urllib.request.urlopen(req, timeout=20).read())
                except urllib.error.HTTPError as e:
                    return self._json(200, {"ok": False, "message": "Mets à jour l'agent du PC (v41) : Réglages → Serveur" if e.code == 404 else f"Erreur du PC ({e.code})"})
                except Exception:
                    return self._json(200, {"ok": False, "message": "PC injoignable"})
                msgs = {"started": "Nettoyage lancé", "busy": "Un nettoyage est déjà en cours", "on": "Nettoyage automatique activé (toutes les 10 min)", "off": "Nettoyage automatique désactivé"}
                r = res.get("result")
                return self._json(200, {"ok": r in ("started", "on", "off"), "message": msgs.get(r, str(r))})
            if self.path == "/music/install":
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/music/install", data=b"", method="POST",
                                             headers={"X-Secret": SECRET})
                try:
                    res = json.loads(urllib.request.urlopen(req, timeout=20).read())
                except urllib.error.HTTPError as e:
                    return self._json(200, {"ok": False, "message": "Mets à jour l'agent du PC (v46) : Réglages → Serveur" if e.code == 404 else f"Erreur du PC ({e.code})"})
                except Exception:
                    return self._json(200, {"ok": False, "message": "PC injoignable"})
                msgs = {"started": "Installation lancée", "busy": "Une opération Docker est déjà en cours", "nodir": "Dossier docker compose introuvable"}
                r = res.get("result")
                return self._json(200, {"ok": r == "started", "message": msgs.get(r, str(r))})
            if self.path == "/docker/update":
                req = urllib.request.Request(f"http://{PC_IP}:{AGENT_PORT}/docker/update", data=b"",
                                             method="POST", headers={"X-Secret": SECRET})
                res = json.loads(urllib.request.urlopen(req, timeout=20).read())
                msgs = {"started": "Mise à jour lancée", "busy": "Une mise à jour est déjà en cours",
                        "nodir": "Dossier docker compose introuvable"}
                return self._json(200, {"message": msgs.get(res.get("result"), "OK"), "result": res.get("result")})
            if self.path == "/wake":
                send_magic_packet(PC_MAC, BROADCAST)
                last_wake = time.time()
                return self._json(200, {"message": "Paquet envoyé, le PC démarre…"})
            if self.path == "/restart":
                last_wake = time.time()   # pour que le PC se reconnecte tout seul après le redémarrage
                remote_shutdown("/restart")
                return self._json(200, {"message": "Redémarrage en cours…"})
            if self.path == "/shutdown":
                remote_shutdown()
                return self._json(200, {"message": "Extinction en cours…"})
        except Exception as e:
            return self._json(500, {"message": f"Échec : {e}"})
        self._json(404, {"message": "Inconnu"})

    def log_message(self, *a):
        pass


def main():
    p = argparse.ArgumentParser()
    p.add_argument("mode", choices=["server", "agent", "wake"])
    mode = p.parse_args().mode
    load_config()
    if mode == "wake":
        send_magic_packet(PC_MAC, BROADCAST)
        print("Paquet magique envoyé.")
    elif mode == "agent":
        print(f"Agent en écoute sur le port {AGENT_PORT}")
        ThreadingHTTPServer(("0.0.0.0", AGENT_PORT), AgentHandler).serve_forever()
    else:
        threading.Thread(target=meter_loop, daemon=True).start()
        threading.Thread(target=sleep_loop, daemon=True).start()
        print(f"Interface sur http://0.0.0.0:{WEB_PORT}")
        ThreadingHTTPServer(("0.0.0.0", WEB_PORT), WebHandler).serve_forever()


if __name__ == "__main__":
    main()
