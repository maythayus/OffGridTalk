package fr.maythayus.horsreseau.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Ce que le téléphone sait faire, de la première génération BLE (Android 5, 2014) à aujourd'hui.
 * L'appli choisit automatiquement le meilleur mode disponible des deux côtés.
 */
class Capabilities(
    val sdk: Int,
    val hasBle: Boolean,
    val enabled: Boolean,
    val canAdvertise: Boolean,
    val coded: Boolean,
    val phy2m: Boolean,
    val extendedAdv: Boolean,
    val maxAdvData: Int,
) {
    enum class Tier(val label: String) {
        LONG_RANGE("A · Long range (Bluetooth 5 Coded PHY)"),
        BLE5("B · Bluetooth 5 standard"),
        BLE4("C · Bluetooth 4 (send + receive)"),
        CENTRAL_ONLY("D · Can call, cannot be found"),
        NONE("E · No Bluetooth Low Energy"),
    }

    val tier: Tier
        get() = when {
            !hasBle -> Tier.NONE
            !canAdvertise -> Tier.CENTRAL_ONLY
            coded && extendedAdv -> Tier.LONG_RANGE
            phy2m || extendedAdv -> Tier.BLE5
            else -> Tier.BLE4
        }

    fun report(): String = buildString {
        appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API $sdk)")
        appendLine("Tier: ${tier.label}")
        appendLine("Bluetooth on: ${yes(enabled)}")
        appendLine("Advertising (can be found): ${yes(canAdvertise)}")
        appendLine("Long range Coded PHY: ${yes(coded)}")
        appendLine("2M PHY speed: ${yes(phy2m)}")
        append("Extended advertising: ${yes(extendedAdv)}")
        if (extendedAdv) append(" ($maxAdvData bytes)")
    }

    private fun yes(b: Boolean) = if (b) "yes" else "no"

    companion object {
        fun adapter(ctx: Context): BluetoothAdapter? =
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        fun detect(ctx: Context): Capabilities {
            val a = adapter(ctx)
            val hasBle = a != null && ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
            val enabled = a?.isEnabled == true
            // Ces informations ne sont fiables que Bluetooth allumé.
            val canAdv = hasBle && enabled && a!!.isMultipleAdvertisementSupported
            val v26 = Build.VERSION.SDK_INT >= 26 && hasBle && enabled
            return Capabilities(
                sdk = Build.VERSION.SDK_INT,
                hasBle = hasBle,
                enabled = enabled,
                canAdvertise = canAdv,
                coded = v26 && a!!.isLeCodedPhySupported,
                phy2m = v26 && a!!.isLe2MPhySupported,
                extendedAdv = v26 && a!!.isLeExtendedAdvertisingSupported,
                maxAdvData = if (v26) a!!.leMaximumAdvertisingDataLength else 31,
            )
        }
    }
}
