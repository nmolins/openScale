#!/usr/bin/env python3
"""
Capture v2 — exhaustive. Reproduit le handshake openScale MGB, MAIS :
- s'abonne à TOUTES les caractéristiques notifiables (pas seulement 0xFFB2),
- logue TOUTES les trames sans filtrer le format,
- 110 s pour avoir le temps de monter ET de descendre (la compo arrive
  peut-être dans une trame finale au moment où on quitte la balance).

Protocole de test : lance le script → quand "PRÊT", monte pieds nus, reste ~30 s
jusqu'à voir un poids stable, ATTENDS encore (la mesure d'impédance peut prendre
quelques secondes de plus), puis DESCENDS et attends la fin.
"""
import asyncio
import datetime
from bleak import BleakClient

ADDR = "80:F4:16:25:96:71"
CHAR_CFG = "0000ffb1-0000-1000-8000-00805f9b34fb"

SEX = 1
AGE = 43
HEIGHT_CM = 194
UNIT = 1

LOG_PATH = "ble_capture2_log.txt"
logf = open(LOG_PATH, "w")


def log(msg):
    line = f"{datetime.datetime.now().strftime('%H:%M:%S.%f')[:-3]}  {msg}"
    print(line)
    logf.write(line + "\n")
    logf.flush()


def cfg_packet(b2, b3, b4, b5):
    buf = [0xAC, 0x02, b2 & 0xFF, b3 & 0xFF, b4 & 0xFF, b5 & 0xFF, 0xCC, 0]
    buf[7] = (buf[2] + buf[3] + buf[4] + buf[5] + buf[6]) & 0xFF
    return bytes(buf)


_last_ffb2 = None

def make_cb(char_uuid):
    short = char_uuid.split("-")[0][-4:]
    def cb(_c, data: bytearray):
        global _last_ffb2
        h = data.hex(' ')
        if short == "ffb2":
            # Flux poids très répétitif : on ne logue que les changements.
            if h == _last_ffb2:
                return
            _last_ffb2 = h
            log(f"notify[ffb2] {h}")
        else:
            # ffb3 = canal récap/compo : TOUT logger, bien visible.
            log(f"*** [{short}] {h}  <<<<<<")
    return cb


async def main():
    log(f"Connexion à {ADDR} …")
    async with BleakClient(ADDR) as client:
        log("Connecté. Caractéristiques notifiables :")
        notif_chars = []
        for svc in client.services:
            for ch in svc.characteristics:
                props = ch.properties
                if "notify" in props or "indicate" in props:
                    notif_chars.append(ch.uuid)
                    log(f"  - {ch.uuid}  props={props}")

        for uuid in notif_chars:
            try:
                await client.start_notify(uuid, make_cb(uuid))
            except Exception as e:
                log(f"  (notify KO sur {uuid}: {e})")

        # Handshake init (identique à openScale MGBHandler)
        now = datetime.datetime.now()
        seq = [
            cfg_packet(0xF7, 0, 0, 0),
            cfg_packet(0xFA, 0, 0, 0),
            cfg_packet(0xFB, SEX, AGE, HEIGHT_CM),
            cfg_packet(0xFD, now.year - 2000, now.month, now.day),
            cfg_packet(0xFC, now.hour, now.minute, now.second),
            cfg_packet(0xFE, 6, UNIT, 0),
        ]
        for pkt in seq:
            try:
                await client.write_gatt_char(CHAR_CFG, pkt, response=True)
                log(f"WRITE  {pkt.hex(' ')}")
            except Exception as e:
                log(f"WRITE KO {pkt.hex(' ')} : {e}")
            await asyncio.sleep(0.2)

        log("\n>>> PRÊT (140 s).")
        log(">>> 1) Monte (poids seul) puis DESCENDS.")
        log(">>> 2) REMONTE et reste immobile jusqu'à la compo.")
        log(">>> 3) Note la MASSE GRASSE affichée par FitDays pour cette pesée.\n")
        await asyncio.sleep(140)

        for uuid in notif_chars:
            try:
                await client.stop_notify(uuid)
            except Exception:
                pass
    log(f"\nFini. Log complet : {LOG_PATH}")


try:
    asyncio.run(main())
except KeyboardInterrupt:
    log("Interrompu.")
finally:
    logf.close()
