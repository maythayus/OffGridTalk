# Hors Réseau

Messagerie **chiffrée de bout en bout**, **sans réseau, sans SIM, sans compte**, de téléphone à téléphone en Bluetooth basse énergie.

## Compatibilité
| Génération | Android | Mode utilisé |
|---|---|---|
| Bluetooth 4 (2014 →) | 5.0 → 7.1 | Annonce + connexion BLE classique |
| Bluetooth 5 (2017 →) | 8.0 → | 2M PHY, annonces étendues |
| Bluetooth 5 longue portée | 8.0 → 16+ | **Coded PHY S8** (portée ×2 à ×4) |

Un téléphone récent émet **en même temps** en classique (pour les anciens) et en longue portée (pour les récents) : tout le monde se voit.

## Chiffrement (protocole v1)
- Échange de clés **hybride** : X25519 (3 Diffie-Hellman) + **ML-KEM-1024** (post-quantique, FIPS 203, niveau NIST 5)
- Dérivation **HKDF-SHA-512**, salée par l'empreinte SHA-512 de toute la poignée de main
- Messages **ChaCha20-Poly1305** (clé 256 bits), compteur anti-rejeu
- **Code de sécurité** de 30 chiffres à comparer de vive voix (protège contre l'interception)

## Talkie-walkie
Bouton « Appuyer pour parler » : on parle chacun son tour, comme avec un vrai talkie-walkie.
- Codec **AMR-NB** (celui des appels GSM), présent sur tous les Android sans bibliothèque native
- 12,2 kbit/s en mode normal, **4,75 kbit/s** en portée maximale (Coded S8)
- Paquets de 200 ms, chiffrés comme les messages ; un paquet en retard est jeté pour rester en direct

## Build
```
source ../env.sh && ./gradlew testDebugUnitTest assembleDebug
```

## Limites v0.1
- Application au premier plan uniquement
- Non compatible avec « Xiaomi Offline Communication » (protocole fermé)

## Télécharger
Dernière version : [Releases](https://github.com/maythayus/HorsReseau/releases). Installer l'APK sur **deux** téléphones.

## Créateur
maythayus — [YouTube](https://www.youtube.com/@maythayus1) · [SoundCloud](https://soundcloud.com/user-807863479-448305626)

Licence MIT.
