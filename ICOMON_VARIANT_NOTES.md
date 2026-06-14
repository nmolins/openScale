# Notes — handler balance Icomon variant (Nico)

Fork perso d'openScale pour supporter une balance connectée (utilisée avec l'app **FitDays**)
qui se connecte comme une MGB mais dont le **format de trame de données diffère** → le
`MGBHandler` standard n'enregistre aucune mesure.

But final : sortir de FitDays (cloud) pour openScale (local, privacy), à terme alimenter l'app
perso **Amann** (suivi nutrition) via openScale-sync (MQTT ou fork HTTP).

## Ce qui est fait dans ce fork

- `…/scales/IcomonVariantHandler.kt` : nouveau handler.
  - Connexion + init **identiques** au MGB (UUIDs FFB0/FFB1/FFB2, handshake `AC 02 …`).
  - `onNotification` décode le format observé : `<seq> 07 00 A2 <état> 00 <poids 3o BE> …`.
  - **Poids décodé et VÉRIFIÉ** : octets [6..8] big-endian, en grammes, ÷1000.
    Ex. `01 C5 52` = 0x01C552 = 116050 → 116.05 kg (poids réel de Nico confirmé).
  - Compo (gras/muscle/eau/os) = **TODO** : octets [9..18] étaient à 0 dans la capture
    (compo non mesurée, message "pieds nus"). Voir `parseBodyComposition()` (stub commenté).
- `…/bluetooth/ScaleFactory.kt` : handler enregistré **avant** `MGBHandler()` (même service,
  `supportFor` plus restrictif sur le nom).

## ⚠️ À vérifier / ajuster avant que ça marche

1. **Nom annoncé par la balance** dans `supportFor()` : actuellement `name == "balance"` ou
   commence par `icomon`. Dans les logs openScale on voyait deviceName="Balance". CONFIRMER le
   vrai nom (sinon le handler ne matchera pas, ou matchera trop large). Adresse MAC vue :
   `80:F4:16:25:96:71`.
2. **Indicateur d'état** (octet [4]) : on suppose 0x02=mesure, 0x04=stabilisé, 0x01=tare.
   La logique de publication (`looksStable`) publie sur 0x02/0x04 — à valider sur une vraie
   pesée (sinon ajuster pour publier au bon moment, p.ex. uniquement 0x04).
3. **Compilation** : non testée (faite hors environnement Android). Vérifier que
   `ScaleDeviceHandler`, `DeviceSupport`, `DeviceCapability`, `LinkMode`, `uuid16`, `setNotifyOn`,
   `writeTo`, `publish`, `userInfo`, `ScaleUser.gender.isMale()/age/bodyHeight/scaleUnit`
   correspondent bien aux signatures actuelles (copiées sur MGBHandler, donc a priori OK).

## Pour finir le décodage de la composition (prochaine session)

1. Pesée avec bon contact électrodes → compo réellement mesurée.
2. Activer le log openScale (mode dev) OU capturer `btsnoop_hci.log` pendant que **FitDays**
   lit la balance (process officiel : wiki openScale "How to support a new scale").
3. Repérer les octets [9..18] désormais non nuls dans les trames `07 00 A2 …`.
4. Décoder gras/muscle/eau/os (tester uint16 ×0.1 little- et big-endian contre les valeurs
   affichées par FitDays) → remplir `parseBodyComposition()` + ajouter
   `DeviceCapability.BODY_COMPOSITION` à `implemented`.

RISQUE : la compo peut être calculée par FitDays (algo propriétaire) à partir de l'impédance
brute, et donc absente de la trame BLE. Dans ce cas seul le poids sera récupérable via openScale.

## Build / test (côté Nico, machine avec Android SDK)

```
cd android_app
./gradlew assembleOssDebug      # ou la variante voulue
# installer l'APK, activer le mode dev, connecter la balance, regarder le log
```
