# OffGrid Talk

**End-to-end encrypted** messaging and **walkie-talkie** for Android, **with no network, no SIM card and no account**: phone to phone over Bluetooth Low Energy.

Inspired by the "Offline Communication" feature of recent Xiaomi phones, but open source, encrypted, and working on any Android phone since 2014.

## Compatibility
| Generation | Android | Mode used |
|---|---|---|
| Bluetooth 4 (2014 →) | 5.0 → 7.1 | Standard BLE advertising + connection |
| Bluetooth 5 (2017 →) | 8.0 → | 2M PHY, extended advertising |
| Bluetooth 5 long range | 8.0 → 16+ | **Coded PHY S8** (2× to 4× the range) |

A recent phone advertises in **both** modes at the same time: standard (for older phones) and long range (for newer ones), so every phone can see every other phone. On launch, the app shows a capability report for the phone, from tier A (long range) to tier E (no BLE).

## Encryption (protocol v1)
- **Hybrid** key exchange: X25519 (3 Diffie-Hellman exchanges) + **ML-KEM-1024** (post-quantum, FIPS 203, NIST level 5)
- Key derivation with **HKDF-SHA-512**, salted with the SHA-512 hash of the whole handshake
- Messages encrypted with **ChaCha20-Poly1305** (256-bit keys), with a counter that rejects replayed messages
- A 30-digit **safety code** to compare out loud: if it matches on both screens, nobody is intercepting the conversation

## Walkie-talkie
"Push to talk" button: you take turns speaking, just like a real walkie-talkie.
- **AMR-NB** codec (the one used for GSM calls), built into every Android version with no native library
- 12.2 kbit/s in normal mode, **4.75 kbit/s** in maximum range mode (Coded S8)
- 200 ms packets, encrypted like text messages; a late packet is dropped so the audio stays live

## Download
Latest version: [Releases](https://github.com/maythayus/OffGridTalk/releases). Install the APK on **two** phones.

1. On the first phone, tap "Be visible".
2. On the second phone, tap "Search", then tap the phone that was found.
3. Check that the safety code is the same on both screens, then hold the button and talk.

## Build
```
./gradlew testDebugUnitTest assembleDebug
```

### Signed releases
Pushing a `v*` tag (or publishing a GitHub release with a new `v*` tag) runs
`.github/workflows/release.yml`: tests, release build, signing with the release key, then the
APK is attached to the release. The workflow refuses to publish an APK whose signing
certificate differs from the published one (SHA-256 `249c1cec…afae8e`).

Required repository secrets (Settings → Secrets and variables → Actions):
`KEYSTORE_BASE64` (the `.jks` file in base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

## Limitations (v0.1)
- The app must stay open on screen
- Not compatible with Xiaomi "Offline Communication" (closed protocol)

## Author
maythayus · [YouTube](https://www.youtube.com/@maythayus1) · [SoundCloud](https://soundcloud.com/user-807863479-448305626)

MIT License.
