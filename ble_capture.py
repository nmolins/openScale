#!/usr/bin/env python3
"""
Capture des trames de la balance (reproduit le handshake openScale MGB) et
décode le poids en direct. Logue tout en hex pour analyser la composition.

Usage : .ble-venv/bin/python ble_capture.py
Monte sur la balance quand le script dit "prêt".
"""
import asyncio
import datetime
from bleak import BleakClient

ADDR = "80:F4:16:25:96:71"
SVC = "0000ffb0-0000-1000-8000-00805f9b34fb"
CHAR_CFG = "0000ffb1-0000-1000-8000-00805f9b34fb"   # write
CHAR_CTRL = "0000ffb2-0000-1000-8000-00805f9b34fb"  # notify

# Profil utilisateur (comme dans openScale) — ajuste si besoin.
SEX = 1          # 1 = homme, 2 = femme
AGE = 43
HEIGHT_CM = 194
UNIT = 1         # 1 = kg

LOG_PATH = "ble_capture_log.txt"
logf = open(LOG_PATH, "w")


def log(msg):
    line = f"{datetime.datetime.now().strftime('%H:%M:%S.%f')[:-3]}  {msg}"
    print(line)
    logf.write(line + "\n")
    logf.flush()


def cfg_packet(b2, b3, b4, b5):
    """Paquet 8 octets : AC 02 b2 b3 b4 b5 CC checksum (comme MGBHandler)."""
    buf = [0xAC, 0x02, b2 & 0xFF, b3 & 0xFF, b4 & 0xFF, b5 & 0xFF, 0xCC, 0]
    buf[7] = (buf[2] + buf[3] + buf[4] + buf[5] + buf[6]) & 0xFF
    return bytes(buf)


def u24be(d, off):
    return (d[off] << 16) | (d[off + 1] << 8) | d[off + 2]


def decode(d):
    """Décodage en direct selon le format supposé."""
    if len(d) != 20 or d[1] != 0x07 or d[2] != 0x00 or d[3] != 0xA2:
        return ""
    state = d[4]
    weight = u24be(d, 6) / 1000.0
    # octets compo candidats (9..18) — on les montre pour repérer quand ils se remplissent
    rest = d[9:19]
    rest_nonzero = any(b != 0 for b in rest)
    s = f"  → état=0x{state:02X} poids={weight:.2f}kg"
    if rest_nonzero:
        s += f"  COMPO?[9..18]={rest.hex(' ')}  <<< NON NUL !"
    return s


def on_notify(_char, data: bytearray):
    log(f"NOTIFY {data.hex(' ')}{decode(data)}")


async def main():
    log(f"Connexion à {ADDR} …")
    async with BleakClient(ADDR) as client:
        log("Connecté. Activation des notifications…")
        await client.start_notify(CHAR_CTRL, on_notify)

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
            await client.write_gatt_char(CHAR_CFG, pkt, response=True)
            log(f"WRITE  {pkt.hex(' ')}")
            await asyncio.sleep(0.2)

        log("\n>>> PRÊT — monte sur la balance, pieds nus, et attends la stabilisation.")
        log(">>> Capture 60 s. Ctrl-C pour arrêter avant.\n")
        await asyncio.sleep(60)

        await client.stop_notify(CHAR_CTRL)
    log(f"\nFini. Log complet : {LOG_PATH}")


try:
    asyncio.run(main())
except KeyboardInterrupt:
    log("Interrompu.")
finally:
    logf.close()
