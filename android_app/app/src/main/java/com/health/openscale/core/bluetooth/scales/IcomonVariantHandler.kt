/*
 * openScale
 * Copyright (C) 2025 olie.xdev <olie.xdeveloper@googlemail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.health.openscale.core.bluetooth.scales

import com.health.openscale.R
import com.health.openscale.core.bluetooth.data.ScaleMeasurement
import com.health.openscale.core.bluetooth.data.ScaleUser
import com.health.openscale.core.service.ScannedDeviceInfo
import com.health.openscale.core.utils.LogManager
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Variante "Icomon / SWAN (MGB)" — balance Bluetooth (annoncée "Balance") sur le
 * service 0xFFB0, proche du DrTrust SSW532 / ICOMON, mais avec un FORMAT DE TRAME
 * DIFFÉRENT → ni MGBHandler ni DrTrustSSW532Handler ne la décodent.
 *
 * Reverse-engineering (juin 2026, captures BLE directes via bleak depuis un PC).
 * Connexion + init IDENTIQUES au MGB (UUIDs FFB0/FFB1/FFB2, séquence AC 02 …).
 * DEUX canaux de données :
 *
 * 1) 0xFFB2 (notify) — flux POIDS live, 20 octets :
 *      [seq][07][00][A2][état][00][poids 3o BE]…[chk]
 *      - état : 01 présence/tare, 02 mesure, 04 stabilisé.
 *      - poids [6..8] uint24 BE en grammes ÷1000. Vérifié (01 C4 8A → 115.85 kg).
 *
 * 2) 0xFFB3 (indicate) — trame RÉSULTAT, 20 octets, "<seq> 08 00 <type> …" :
 *      - type 0xA1 : config/statut, CONSTANTE entre pesées → ignorée.
 *      - type 0xA3 : poids + composition partielle :
 *          [5..7]   poids          uint24 BE ÷1000 (kg)
 *          [8..9]   masse grasse   uint16 LE ÷10   (kg)  — 0 tant que non mesurée
 *          [10..11] masse protéique uint16 LE ÷10  (kg)  — validé vs FitDays
 *
 * La balance N'ÉMET PAS l'impédance brute ni les autres métriques (eau, os, muscle,
 * viscéral, BMR) : elles sont calculées par l'app vendor (FitDays). On récupère donc
 * POIDS + MASSE GRASSE, d'où l'on DÉDUIT le taux de graisse (%) et la masse maigre
 * (poids − masse grasse). Validé contre FitDays : 34.9 kg grasse → 30.1 %, maigre 80.9 kg
 * (FitDays : ~30.2 %, ~81.5 kg).
 *
 * Scripts/captures de référence : ble_scan.py, ble_capture2.py, ble_capture2_log.txt (fork).
 */
class IcomonVariantHandler : ScaleDeviceHandler() {

    // -- UUIDs (identiques au MGB) --
    private val SERVICE: UUID = uuid16(0xFFB0)
    private val CHAR_CFG: UUID = uuid16(0xFFB1)    // write
    private val CHAR_CTRL: UUID = uuid16(0xFFB2)   // notify : flux poids live
    private val CHAR_RESULT: UUID = uuid16(0xFFB3) // indicate : résultat (poids + compo)

    // Anti-doublons : la balance répète les trames pendant la stabilisation.
    private var published = false

    override fun supportFor(device: ScannedDeviceInfo): DeviceSupport? {
        // ATTENTION ordre dans ScaleFactory : ce handler ET MGBHandler vivent sur
        // le service 0xFFB0. Restreindre au maximum pour ne pas voler les vraies MGB.
        // Nom annoncé par la balance : "Balance" (confirmé par scan BLE).
        val name = device.name.lowercase(Locale.ROOT)
        val nameMatch = name == "balance" || name.startsWith("icomon")

        if (!nameMatch) return null

        // Poids + composition partielle (masse grasse, masse maigre) sont décodés.
        // La balance n'émet PAS l'impédance brute ni les autres métriques (eau, os,
        // muscle, viscéral) → elles restent calculées côté app vendor uniquement.
        val caps = setOf(
            DeviceCapability.LIVE_WEIGHT_STREAM,
            DeviceCapability.BODY_COMPOSITION,
            DeviceCapability.TIME_SYNC,
            DeviceCapability.USER_SYNC,
            DeviceCapability.UNIT_CONFIG,
        )
        return DeviceSupport(
            displayName = "Icomon variant",
            capabilities = caps,
            implemented = caps,
            linkMode = LinkMode.CONNECT_GATT,
        )
    }

    // -- Session bootstrap : IDENTIQUE au MGB (même handshake observé dans les logs) --
    override fun onConnected(user: ScaleUser) {
        setNotifyOn(SERVICE, CHAR_CTRL)
        setNotifyOn(SERVICE, CHAR_RESULT) // résultat compo (canal indicate)

        writeCfg(0xF7, 0, 0, 0)
        writeCfg(0xFA, 0, 0, 0)

        val sexByte = if (user.gender.isMale()) 1 else 2
        val age = user.age
        val heightCm = user.bodyHeight.toInt().coerceAtLeast(0)
        writeCfg(0xFB, sexByte, age, heightCm)

        val now = java.util.Calendar.getInstance()
        val yy = (now.get(java.util.Calendar.YEAR) - 2000).coerceIn(0, 99)
        val mm = now.get(java.util.Calendar.MONTH) + 1
        val dd = now.get(java.util.Calendar.DAY_OF_MONTH)
        writeCfg(0xFD, yy, mm, dd)

        val HH = now.get(java.util.Calendar.HOUR_OF_DAY)
        val MM = now.get(java.util.Calendar.MINUTE)
        val SS = now.get(java.util.Calendar.SECOND)
        writeCfg(0xFC, HH, MM, SS)

        writeCfg(0xFE, 6, user.scaleUnit.toInt(), 0)

        userInfo(R.string.bt_info_step_on_scale)
    }

    // -- Notifications --
    override fun onNotification(characteristic: UUID, data: ByteArray, user: ScaleUser) {
        if (data.size != 20) return
        when (characteristic) {
            CHAR_CTRL -> onLiveFrame(data)
            CHAR_RESULT -> onResultFrame(data)
        }
    }

    /**
     * FFB2 (notify) — flux poids live : <seq> 07 00 A2 <état> 00 <poids 3o BE> …
     * Sert seulement à ré-armer la publication quand on quitte la balance (poids = 0).
     * La publication finale (poids + compo) se fait sur la trame résultat FFB3.
     */
    private fun onLiveFrame(d: ByteArray) {
        if (d[1].toUByte().toInt() != 0x07 ||
            d[2].toUByte().toInt() != 0x00 ||
            d[3].toUByte().toInt() != 0xA2
        ) return

        val weightKg = readU24BE(d, 6) / 1000.0f
        if (weightKg <= 0f) {
            published = false // tare/présence : prêt pour la prochaine pesée
        }
    }

    /**
     * FFB3 (indicate) — trame résultat : <seq> 08 00 <type> …
     *   type 0xA1 : trame de config/statut (constante) → ignorée.
     *   type 0xA3 : poids + composition partielle :
     *     [5..7]   poids          (uint24 BE, grammes ÷1000)
     *     [8..9]   masse grasse   (uint16 LE, kg ÷10)   — 0 tant que compo non mesurée
     *     [10..11] masse protéique (uint16 LE, kg ÷10)  — validé vs FitDays "masse protéique"
     *   La balance n'émet PAS l'impédance ni les autres métriques (eau, os, muscle, viscéral).
     *   Déductions : taux de graisse % = grasse/poids ; masse maigre = poids − grasse ;
     *   protéines % (champ openScale) = masse protéique / poids (validé : 19.3/116.8 = 16.5 %
     *   = FitDays).
     */
    private fun onResultFrame(d: ByteArray) {
        if (d[1].toUByte().toInt() != 0x08 || d[2].toUByte().toInt() != 0x00) return
        if (d[3].toUByte().toInt() != 0xA3) return
        if (published) return

        val weightKg = readU24BE(d, 5) / 1000.0f
        if (weightKg <= 0f) return

        val fatMassKg = readU16LE(d, 8) / 10.0f
        val proteinMassKg = readU16LE(d, 10) / 10.0f

        val m = ScaleMeasurement().apply {
            dateTime = Date()
            weight = weightKg
            if (fatMassKg > 0f && fatMassKg < weightKg) {
                fat = (fatMassKg / weightKg * 100f).coerceIn(0f, 75f)
                lbm = (weightKg - fatMassKg).coerceIn(0f, 200f)
            }
            if (proteinMassKg > 0f && proteinMassKg < weightKg) {
                protein = (proteinMassKg / weightKg * 100f).coerceIn(0f, 40f)
            }
        }
        publish(m)
        published = true
        LogManager.d(
            "IcomonVariant",
            "published w=$weightKg fatKg=$fatMassKg fat%=${m.fat} lbm=${m.lbm} protKg=$proteinMassKg prot%=${m.protein}",
        )
    }

    /**
     * Écrit un paquet de config 8 octets sur 0xFFB1 (identique au MGB) :
     * [AC, 02, b2, b3, b4, b5, CC, checksum]
     * checksum = (b2 + b3 + b4 + b5 + 0xCC) & 0xFF
     */
    private fun writeCfg(b2: Int, b3: Int, b4: Int, b5: Int) {
        val buf = ByteArray(8)
        buf[0] = 0xAC.toByte()
        buf[1] = 0x02.toByte()
        buf[2] = (b2 and 0xFF).toByte()
        buf[3] = (b3 and 0xFF).toByte()
        buf[4] = (b4 and 0xFF).toByte()
        buf[5] = (b5 and 0xFF).toByte()
        buf[6] = 0xCC.toByte()
        val sum = (buf[2].toUByte().toInt() +
                buf[3].toUByte().toInt() +
                buf[4].toUByte().toInt() +
                buf[5].toUByte().toInt() +
                buf[6].toUByte().toInt()) and 0xFF
        buf[7] = sum.toByte()
        writeTo(SERVICE, CHAR_CFG, buf, withResponse = true)
    }

    /** Lit un entier non signé 24 bits big-endian à l'offset donné. */
    private fun readU24BE(d: ByteArray, off: Int): Int {
        val b0 = d[off].toUByte().toInt()
        val b1 = d[off + 1].toUByte().toInt()
        val b2 = d[off + 2].toUByte().toInt()
        return (b0 shl 16) or (b1 shl 8) or b2
    }

    /** Lit un entier non signé 16 bits little-endian à l'offset donné. */
    private fun readU16LE(d: ByteArray, off: Int): Int {
        val lo = d[off].toUByte().toInt()
        val hi = d[off + 1].toUByte().toInt()
        return (hi shl 8) or lo
    }
}
