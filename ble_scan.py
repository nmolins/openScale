#!/usr/bin/env python3
"""Scan BLE : liste les appareils proches + leurs services annoncés.
Cherche la balance (service 0xFFB0 ou nom Balance/Icomon/SWAN)."""
import asyncio
from bleak import BleakScanner

TARGET_UUID = "0000ffb0-0000-1000-8000-00805f9b34fb"


async def main():
    print("Scan 12 s — monte/tape sur la balance pour la réveiller…\n")
    devices = await BleakScanner.discover(timeout=12.0, return_adv=True)
    found = []
    for addr, (dev, adv) in devices.items():
        name = dev.name or adv.local_name or "?"
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        has_ffb0 = any("ffb0" in u for u in uuids)
        line = f"{addr}  rssi={adv.rssi:>4}  name={name!r}"
        if has_ffb0:
            line += "   <<< service 0xFFB0 (candidat balance)"
        print(line)
        if uuids:
            print(f"        services: {uuids}")
        if has_ffb0 or name.lower() in ("balance", "icomon", "swan") or "icomon" in name.lower():
            found.append((addr, name, uuids))

    print("\n=== Candidats balance ===")
    if found:
        for addr, name, uuids in found:
            print(f"  {addr}  name={name!r}")
    else:
        print("  Aucun candidat évident. Si la balance n'apparaît pas, relance en montant")
        print("  dessus juste avant (elle n'émet que quelques secondes).")


asyncio.run(main())
