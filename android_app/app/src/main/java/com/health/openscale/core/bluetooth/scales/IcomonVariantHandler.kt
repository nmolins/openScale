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
 * Variante "Icomon / SWAN (MGB)" — balance Bluetooth annonçant le service 0xFFB0
 * mais utilisant un FORMAT DE TRAME DE DONNÉES DIFFÉRENT du MGBHandler standard.
 *
 * Contexte (reverse-engineering, juin 2026) :
 * Cette balance se connecte exactement comme une MGB (mêmes UUIDs FFB0/FFB1/FFB2,
 * même séquence d'init AC 02 ...), mais le MGBHandler standard n'enregistre AUCUNE
 * mesure car ses trames de données ont une autre structure :
 *   - MGB standard : trames commençant par "AC 02|03 FF ..." puis "01 00 ...".
 *   - Cette variante : trames de 20 octets "<seq> 07 00 A2 <état> 00 <données> ...".
 *
 * Format observé (notify sur 0xFFB2, 20 octets) :
 *   index:  0    1  2  3   4     5   6  7  8   9 ...
 *   octet: [seq][07][00][A2][état][00][P2 P1 P0][... compo ? ...][checksum]
 *   - [0] seq    : compteur de séquence qui s'incrémente (E9, EA, EB, ... F0, F1 ...).
 *   - [1..2]     : 07 00 (constant).
 *   - [3]        : A2 (constant, type de trame ?).
 *   - [4] état   : 01 = présence/tare, 02 = mesure en cours, 04 = stabilisé (hypothèse).
 *   - [5]        : 00 (constant).
 *   - [6..8]     : POIDS sur 3 octets BIG-ENDIAN, en grammes (÷1000 = kg). VÉRIFIÉ.
 *                  ex. 01 C5 52 = 0x01C552 = 116050 → 116.05 kg (poids réel confirmé).
 *   - [9..18]    : ZÉRO dans la capture disponible (compo NON mesurée — message
 *                  "pieds nus"/contact électrodes absent). >>> À DÉCODER <<< quand on
 *                  disposera d'une capture où la composition est effectivement mesurée.
 *   - [19]       : probablement un checksum (= somme des octets significatifs ? À confirmer).
 *
 * ÉTAT ACTUEL : ce handler ne décode QUE LE POIDS, et de façon prudente
 * (uniquement quand la valeur est non nulle et stable). La composition corporelle
 * (graisse, muscle, eau, os) reste TODO faute de trames de référence — voir plus bas.
 *
 * POUR FINIR LE DÉCODAGE (session future) :
 *   1) Faire une pesée avec bon contact électrodes (compo affichée dans FitDays).
 *   2) Activer le log openScale (mode dev) OU capturer un btsnoop_hci.log pendant
 *      que FitDays lit la balance.
 *   3) Repérer dans les trames "07 00 A2 ..." les octets [9..18] désormais non nuls
 *      → identifier graisse %, muscle %, eau %, masse osseuse (probablement uint16,
 *        échelle ×0.1, little- ou big-endian — tester les deux contre les valeurs FitDays).
 *   4) Remplir parseBodyComposition() ci-dessous et activer DeviceCapability.BODY_COMPOSITION.
 *
 * NOTE : il se peut que la composition NE soit PAS calculée par la balance elle-même
 * (algorithme propriétaire côté app FitDays à partir de l'impédance brute). Dans ce cas
 * la trame ne contiendra que poids + impédance, et la compo restera hors de portée.
 */
class IcomonVariantHandler : ScaleDeviceHandler() {

    // -- UUIDs (identiques au MGB) --
    private val SERVICE: UUID = uuid16(0xFFB0)
    private val CHAR_CFG: UUID = uuid16(0xFFB1)   // write
    private val CHAR_CTRL: UUID = uuid16(0xFFB2)  // notify

    // Dernier poids publié pour cette session (anti-doublons : la balance répète
    // la même trame des dizaines de fois pendant la stabilisation).
    private var lastPublishedWeight: Float = -1f
    private var published = false

    override fun supportFor(device: ScannedDeviceInfo): DeviceSupport? {
        // ATTENTION ordre dans ScaleFactory : ce handler ET MGBHandler vivent sur
        // le service 0xFFB0. Restreindre au maximum pour ne pas voler les vraies MGB.
        // Ajuster le nom annoncé par ta balance ici (vu "Balance" / "Debug" dans les logs).
        val name = device.name.lowercase(Locale.ROOT)
        val nameMatch = name == "balance" || name.startsWith("icomon")

        if (!nameMatch) return null

        // On déclare le poids comme implémenté ; la compo est "supportée" par la balance
        // mais pas encore décodée → on ne la met PAS dans `implemented`.
        val caps = setOf(
            DeviceCapability.LIVE_WEIGHT_STREAM,
            DeviceCapability.TIME_SYNC,
            DeviceCapability.USER_SYNC,
            DeviceCapability.UNIT_CONFIG,
        )
        return DeviceSupport(
            displayName = "Icomon variant (poids only)",
            capabilities = caps,
            implemented = caps,
            linkMode = LinkMode.CONNECT_GATT,
        )
    }

    // -- Session bootstrap : IDENTIQUE au MGB (même handshake observé dans les logs) --
    override fun onConnected(user: ScaleUser) {
        setNotifyOn(SERVICE, CHAR_CTRL)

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
        if (characteristic != CHAR_CTRL) return
        if (data.size != 20) return

        // Format attendu : <seq> 07 00 A2 <état> 00 <poids 3o BE> ...
        val b1 = data[1].toUByte().toInt()
        val b2 = data[2].toUByte().toInt()
        val b3 = data[3].toUByte().toInt()
        if (b1 != 0x07 || b2 != 0x00 || b3 != 0xA2) return

        val state = data[4].toUByte().toInt()

        // Poids : 3 octets big-endian (index 6,7,8) en grammes.
        val weightKg = readU24BE(data, 6) / 1000.0f
        if (weightKg <= 0f) {
            // Trame de présence/tare (poids nul) → on ré-arme pour la prochaine pesée.
            published = false
            return
        }

        // La balance répète la trame stabilisée en boucle. On publie une fois la
        // valeur stable. Heuristique simple : publier quand l'état indique "stabilisé"
        // (à confirmer : 0x04 ?) OU, à défaut, à la première valeur de poids non nulle.
        val looksStable = state == 0x04 || state == 0x02
        if (!published && looksStable) {
            val m = ScaleMeasurement().apply {
                dateTime = Date()
                weight = weightKg
                // TODO compo : parseBodyComposition(data, this) quand décodé.
            }
            publish(m)
            lastPublishedWeight = weightKg
            published = true
            LogManager.d(
                "IcomonVariant",
                "published weight=$weightKg (state=0x%02X)".format(state),
            )
        }
    }

    /**
     * TODO — Décodage de la composition corporelle.
     * Les octets [9..18] sont à 0 dans la capture disponible (compo non mesurée).
     * Quand une capture AVEC compo sera disponible, identifier ici les champs et
     * remplir la mesure. Pistes : graisse/muscle/eau en uint16 ×0.1 (LE ou BE).
     *
     * private fun parseBodyComposition(d: ByteArray, m: ScaleMeasurement) {
     *     // m.fat    = readDeciLE(d, 9)
     *     // m.muscle = readDeciLE(d, 11)
     *     // m.water  = readDeciLE(d, 13)
     *     // m.bone   = readDeciLE(d, 15)
     * }
     */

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

    /** Lit uint16 little-endian, échelle ×0.1 (utilitaire pour la compo future). */
    @Suppress("unused")
    private fun readDeciLE(d: ByteArray, off: Int): Float {
        val lo = d[off].toUByte().toInt()
        val hi = d[off + 1].toUByte().toInt()
        return ((hi shl 8) or lo) / 10.0f
    }
}
