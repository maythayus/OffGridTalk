package fr.maythayus.horsreseau.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.ArrayDeque
import java.util.UUID

/** Un tuyau Bluetooth vers un autre téléphone, qui transporte des morceaux de messages. */
interface Link {
    val description: String
    val maxChunk: Int
    /** Morceaux en attente d'envoi : sert à jeter la voix en retard plutôt que d'accumuler du délai. */
    val pending: Int
    fun send(chunk: ByteArray)
    fun close()
    /** Appelé quand l'échange de clés a réussi : on peut alors changer de mode radio sans risque. */
    fun onSecured() {}
}

interface NodeListener {
    fun onLog(text: String)
    fun onPeerFound(peer: Peer)
    fun onLinkReady(link: Link, initiator: Boolean)
    fun onChunk(link: Link, chunk: ByteArray)
    fun onLinkClosed(link: Link)
}

class Peer(val device: BluetoothDevice, val rssi: Int, val longRange: Boolean) {
    val address: String get() = device.address
}

/**
 * Chaque téléphone est à la fois émetteur (on peut le trouver et s'y connecter)
 * et récepteur (il cherche et se connecte aux autres).
 * Tous les rappels Bluetooth sont ramenés sur le fil principal.
 */
@SuppressLint("MissingPermission")
class BleNode(private val ctx: Context, private val caps: Capabilities, private val listener: NodeListener) {
    companion object {
        val SERVICE: UUID = UUID.fromString("7a1c0e52-3f4b-4b6e-9d2a-5c8e1f0a9b31")
        val RX: UUID = UUID.fromString("7a1c0e53-3f4b-4b6e-9d2a-5c8e1f0a9b31") // appelant → appelé
        val TX: UUID = UUID.fromString("7a1c0e54-3f4b-4b6e-9d2a-5c8e1f0a9b31") // appelé → appelant
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val WANTED_MTU = 517
        /** Taille maximale d'une valeur d'attribut GATT (norme Bluetooth), même avec un MTU de 517. */
        private const val MAX_ATTR_LEN = 512
        /** Renvois d'un même paquet refusé par la radio (changement de mode, encombrement) avant abandon. */
        private const val MAX_RESEND = 5

        /** Place utile par paquet : MTU moins 3 octets d'en-tête ATT, plafonnée à 512. */
        fun chunkSize(mtu: Int) = minOf(mtu - 3, MAX_ATTR_LEN)
    }

    private val main = Handler(Looper.getMainLooper())
    private val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter get() = manager.adapter

    /** Portée maximale (S8, ~125 kbit/s) plutôt que S2 (~500 kbit/s). */
    var maxRange = true

    // ───────────────────────────── Émission (être trouvé) ─────────────────────────────

    private var server: BluetoothGattServer? = null
    private val serverLinks = HashMap<String, ServerLink>()
    /** MTU négocié avant que le lien soit créé (Android 14+ l'échange dès la connexion). */
    private val earlyMtu = HashMap<String, Int>()
    /** Écritures longues (« prepared writes ») en cours de réception, par appareil. */
    private val preparedWrites = HashMap<String, java.io.ByteArrayOutputStream>()
    private var legacyAdv: AdvertiseCallback? = null
    private var codedAdv: Any? = null // AdvertisingSetCallback, API 26+

    val visible get() = server != null

    fun startVisible() {
        if (server != null) return
        val s = manager.openGattServer(ctx, serverCallback) ?: run { listener.onLog("GATT server unavailable"); return }
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            ),
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                TX,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    ),
                )
            },
        )
        s.addService(service)
        server = s
        startAdvertising()
    }

    private fun startAdvertising() {
        val advertiser = adapter.bluetoothLeAdvertiser ?: run { listener.onLog("This phone cannot advertise"); return }
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).setIncludeDeviceName(false).build()

        // 1) Annonce classique : vue par TOUS les téléphones BLE, même de 2014.
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) =
                main.post { listener.onLog("Visible (standard Bluetooth)") }.let { }
            override fun onStartFailure(errorCode: Int) =
                main.post { listener.onLog("Standard advertising refused (code $errorCode)") }.let { }
        }
        advertiser.startAdvertising(
            AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build(),
            data, cb,
        )
        legacyAdv = cb

        // 2) Annonce longue portée en plus, si le téléphone sait le faire (Bluetooth 5, Android 8+).
        if (Build.VERSION.SDK_INT >= 26 && caps.coded && caps.extendedAdv) {
            val setCb = object : AdvertisingSetCallback() {
                override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
                    main.post {
                        listener.onLog(
                            if (status == ADVERTISE_SUCCESS) "Visible in long range (Coded PHY, $txPower dBm)"
                            else "Long range refused (code $status), standard mode only",
                        )
                    }
                }
            }
            advertiser.startAdvertisingSet(
                AdvertisingSetParameters.Builder()
                    .setLegacyMode(false)
                    .setConnectable(true)
                    .setScannable(false)
                    .setPrimaryPhy(android.bluetooth.BluetoothDevice.PHY_LE_CODED)
                    .setSecondaryPhy(android.bluetooth.BluetoothDevice.PHY_LE_CODED)
                    .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                    .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                    .build(),
                data, null, null, null, setCb,
            )
            codedAdv = setCb
        }
    }

    fun stopVisible() {
        val advertiser = adapter?.bluetoothLeAdvertiser
        legacyAdv?.let { advertiser?.stopAdvertising(it) }
        if (Build.VERSION.SDK_INT >= 26) (codedAdv as? AdvertisingSetCallback)?.let { advertiser?.stopAdvertisingSet(it) }
        legacyAdv = null; codedAdv = null
        serverLinks.values.toList().forEach { it.close() }
        serverLinks.clear()
        server?.close(); server = null
    }

    private inner class ServerLink(val device: BluetoothDevice) : Link {
        var mtu = 23
        var subscribed = false
        private val queue = ArrayDeque<ByteArray>()
        private var busy = false
        /** Paquet en cours d'envoi, gardé pour le renvoyer si la radio signale un échec. */
        private var inFlight: ByteArray? = null
        private var resends = 0

        override val description get() = "${device.address} (called me)"
        override val maxChunk get() = chunkSize(mtu)
        override val pending get() = queue.size

        override fun send(chunk: ByteArray) { queue.add(chunk); pump() }

        fun pump() {
            if (busy || !subscribed || closed) return
            val next = queue.poll() ?: return
            val s = server ?: return
            val ch = s.getService(SERVICE)?.getCharacteristic(TX) ?: return
            busy = true
            inFlight = next
            val ok = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    s.notifyCharacteristicChanged(device, ch, false, next) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = next
                    @Suppress("DEPRECATION")
                    s.notifyCharacteristicChanged(device, ch, false)
                }
            } catch (e: Exception) {
                // Un paquet refusé par Android ne doit jamais faire planter l'appli : on le jette.
                listener.onLog("Bluetooth packet refused (${e.message}), dropped")
                busy = false; pump(); return
            }
            if (!ok) {
                busy = false
                if (closed) { queue.clear(); return }
                main.postDelayed({ if (!closed) { queue.addFirst(next); pump() } }, 20)
            }
        }

        fun sent(status: Int) {
            busy = false
            val last = inFlight
            inFlight = null
            if (status != BluetoothGatt.GATT_SUCCESS && last != null && !closed) {
                // Échec signalé après coup (souvent pendant un changement de mode radio) :
                // sans renvoi, le message entier arriverait abîmé.
                if (resends++ < MAX_RESEND) queue.addFirst(last)
                else { resends = 0; listener.onLog("Bluetooth packet lost after $MAX_RESEND retries (status $status)") }
            } else resends = 0
            pump()
        }

        /** Mis à vrai à la déconnexion : arrête les nouvelles tentatives d'envoi. */
        var closed = false

        override fun close() { server?.cancelConnection(device) }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = main.post {
            // Android prévient le serveur de TOUTES les connexions, même celles que nous avons ouvertes
            // nous-mêmes en appelant : ce n'est pas un appel entrant.
            if (clientLinks.containsKey(device.address)) return@post
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Un nouvel appel du même téléphone remplace l'ancien : jamais deux conversations
                // qui mélangent leurs morceaux sur la même adresse.
                serverLinks.remove(device.address)?.let { it.closed = true; listener.onLinkClosed(it) }
                preparedWrites.remove(device.address)
                serverLinks[device.address] = ServerLink(device).apply {
                    earlyMtu.remove(device.address)?.let { mtu = it }
                }
                listener.onLog("Incoming call from ${device.address}")
            } else {
                earlyMtu.remove(device.address)
                preparedWrites.remove(device.address)
                serverLinks.remove(device.address)?.let { it.closed = true; listener.onLinkClosed(it) }
            }
        }.let { }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = main.post {
            val link = serverLinks[device.address]
            if (link != null) link.mtu = mtu else earlyMtu[device.address] = mtu
            if (!clientLinks.containsKey(device.address)) listener.onLog("MTU $mtu with ${device.address} (packets of ${chunkSize(mtu)} bytes)")
        }.let { }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val v = value ?: ByteArray(0)
            if (preparedWrite) {
                // Écriture longue : le téléphone appelant envoie la valeur en plusieurs morceaux
                // (offset croissant) puis demande de l'exécuter. On renvoie la valeur reçue, comme
                // l'exige le protocole, et on ne livre le morceau qu'à l'exécution.
                if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v)
                if (characteristic.uuid != RX) return
                main.post {
                    val buf = preparedWrites.getOrPut(device.address) { java.io.ByteArrayOutputStream() }
                    if (offset == buf.size()) buf.write(v) else preparedWrites.remove(device.address)
                }
                return
            }
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (value == null || offset != 0) return
            if (characteristic.uuid == RX) main.post { serverLinks[device.address]?.let { listener.onChunk(it, v) } }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            main.post {
                val buf = preparedWrites.remove(device.address) ?: return@post
                if (execute) serverLinks[device.address]?.let { listener.onChunk(it, buf.toByteArray()) }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (descriptor.uuid != CCCD) return
            val on = value != null && value.isNotEmpty() && value[0].toInt() != 0
            main.post {
                val link = serverLinks[device.address] ?: return@post
                if (on && !link.subscribed) {
                    link.subscribed = true
                    listener.onLinkReady(link, initiator = false)
                    link.pump()
                }
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = main.post {
            serverLinks[device.address]?.sent(status)
        }.let { }
    }

    // ───────────────────────────── Recherche ─────────────────────────────

    private var scanCb: ScanCallback? = null
    val scanning get() = scanCb != null

    fun startScan() {
        val scanner = adapter.bluetoothLeScanner ?: return
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
        val sb = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        if (Build.VERSION.SDK_INT >= 26 && caps.extendedAdv) {
            // Écoute à la fois les annonces classiques et longue portée.
            sb.setLegacy(false).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        }
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val longRange = Build.VERSION.SDK_INT >= 26 && result.primaryPhy == BluetoothDevice.PHY_LE_CODED
                main.post { listener.onPeerFound(Peer(result.device, result.rssi, longRange)) }
            }
            override fun onScanFailed(errorCode: Int) {
                main.post { listener.onLog("Search failed (code $errorCode)"); scanCb = null }
            }
        }
        scanner.startScan(filters, sb.build(), cb)
        scanCb = cb
        listener.onLog("Searching…")
    }

    fun stopScan() {
        scanCb?.let { adapter?.bluetoothLeScanner?.stopScan(it) }
        scanCb = null
    }

    // ───────────────────────────── Appel sortant ─────────────────────────────

    /** Appels sortants en cours ou établis, par adresse : un seul à la fois vers un même téléphone. */
    private val clientLinks = HashMap<String, ClientLink>()

    fun connect(peer: Peer) {
        stopScan()
        if (clientLinks.containsKey(peer.address)) {
            listener.onLog("Already calling ${peer.address}…")
            return
        }
        ClientLink(peer).also { clientLinks[peer.address] = it }.start()
    }

    private inner class ClientLink(val peer: Peer) : Link {
        private var gatt: BluetoothGatt? = null
        private var rx: BluetoothGattCharacteristic? = null
        private var mtu = 23
        private val queue = ArrayDeque<ByteArray>()
        private var busy = false
        private var ready = false
        /** Paquet en cours d'envoi, gardé pour le renvoyer si la radio signale un échec. */
        private var inFlight: ByteArray? = null
        private var resends = 0
        var phyLabel = "1M"

        override val description get() = "${peer.address} (I called · PHY $phyLabel)"
        override val maxChunk get() = chunkSize(mtu)
        override val pending get() = queue.size

        /** Nouvelles tentatives restantes après une erreur 133 avant la connexion. */
        private var retries = 2

        fun start() {
            listener.onLog("Connecting to ${peer.address}…")
            open()
            if (gatt == null) {
                clientLinks.remove(peer.address)
                listener.onLog("Could not call ${peer.address}")
                return
            }
            // Sans réponse au bout de 20 s, on abandonne pour pouvoir rappeler proprement.
            main.postDelayed({
                if (!ready && clientLinks[peer.address] === this) {
                    clientLinks.remove(peer.address)
                    gatt?.disconnect(); gatt?.close()
                    listener.onLog("No answer from ${peer.address}, call cancelled")
                }
            }, 20_000)
        }

        /**
         * On se connecte sur le PHY où l'annonce a été vue : demander 1M + 2M + Coded d'un coup
         * fait échouer beaucoup de puces (erreur 133, vu sur Samsung A14). La longue portée est
         * demandée après la connexion (preferRange).
         */
        private fun open() {
            gatt = when {
                Build.VERSION.SDK_INT >= 26 -> {
                    val mask = if (peer.longRange) BluetoothDevice.PHY_LE_CODED_MASK else BluetoothDevice.PHY_LE_1M_MASK
                    peer.device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE, mask)
                }
                Build.VERSION.SDK_INT >= 23 -> peer.device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
                else -> peer.device.connectGatt(ctx, false, callback)
            }
        }

        override fun send(chunk: ByteArray) { queue.add(chunk); pump() }

        private fun pump() {
            if (busy || !ready) return
            val g = gatt ?: return
            val ch = rx ?: return
            val next = queue.poll() ?: return
            busy = true
            inFlight = next
            val ok = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(ch, next, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    ch.value = next
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(ch)
                }
            } catch (e: Exception) {
                // Un paquet refusé par Android ne doit jamais faire planter l'appli : on le jette.
                listener.onLog("Bluetooth packet refused (${e.message}), dropped")
                busy = false; pump(); return
            }
            if (!ok) { busy = false; main.postDelayed({ queue.addFirst(next); pump() }, 20) }
        }

        override fun close() { gatt?.disconnect() }

        override fun onSecured() { gatt?.let { preferRange(it) } }

        private fun preferRange(g: BluetoothGatt) {
            if (Build.VERSION.SDK_INT >= 26 && caps.coded) {
                val opt = if (maxRange) BluetoothDevice.PHY_OPTION_S8 else BluetoothDevice.PHY_OPTION_S2
                g.setPreferredPhy(BluetoothDevice.PHY_LE_CODED_MASK, BluetoothDevice.PHY_LE_CODED_MASK, opt)
            }
        }

        private fun handleIncoming(value: ByteArray) = main.post { listener.onChunk(this, value) }

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(WANTED_MTU)) g.discoverServices()
                } else {
                    g.close()
                    // Erreur 133 avant d'être prêt : très fréquente sur Android, une nouvelle tentative suffit souvent.
                    if (!ready && status == 133 && retries > 0 && clientLinks[peer.address] === this@ClientLink) {
                        retries--
                        listener.onLog("Connection error 133, retrying…")
                        main.postDelayed({ if (clientLinks[peer.address] === this@ClientLink) open() }, 600)
                        return@post
                    }
                    ready = false
                    if (clientLinks[peer.address] === this@ClientLink) clientLinks.remove(peer.address)
                    listener.onLog("Disconnected from ${peer.address} (status $status)")
                    listener.onLinkClosed(this@ClientLink)
                }
            }.let { }

            override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) = main.post {
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                listener.onLog("MTU $mtu (packets of ${chunkSize(mtu)} bytes)")
                g.discoverServices()
            }.let { }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = main.post {
                val svc = g.getService(SERVICE)
                val tx = svc?.getCharacteristic(TX)
                rx = svc?.getCharacteristic(RX)
                if (tx == null || rx == null) { listener.onLog("Not an OffGrid Talk phone"); g.disconnect(); return@post }
                g.setCharacteristicNotification(tx, true)
                val d = tx.getDescriptor(CCCD)
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(d)
                }
            }.let { }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = main.post {
                if (ready) return@post
                ready = true
                // Intervalle de connexion court : indispensable pour le débit de la voix.
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                // La longue portée est demandée après l'échange de clés (onSecured) : changer de mode
                // radio pendant l'envoi des premiers messages coupait la liaison.
                listener.onLinkReady(this@ClientLink, initiator = true)
                pump()
            }.let { }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = main.post {
                busy = false
                val last = inFlight
                inFlight = null
                if (status != BluetoothGatt.GATT_SUCCESS && last != null && ready) {
                    // Échec signalé après coup (souvent pendant un changement de mode radio) :
                    // sans renvoi, le message entier arriverait abîmé.
                    if (resends++ < MAX_RESEND) queue.addFirst(last)
                    else { resends = 0; listener.onLog("Bluetooth packet lost after $MAX_RESEND retries (status $status)") }
                } else resends = 0
                pump()
            }.let { }

            override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) = main.post {
                phyLabel = when (txPhy) {
                    BluetoothDevice.PHY_LE_CODED -> if (maxRange) "Coded S8 (max range)" else "Coded S2"
                    BluetoothDevice.PHY_LE_2M -> "2M"
                    else -> "1M"
                }
                listener.onLog("Radio mode: $phyLabel")
            }.let { }

            // Android 13+ : la valeur arrive en paramètre.
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                if (c.uuid == TX) handleIncoming(value)
            }

            // Android 5 à 12.
            @Deprecated("Replaced in API 33")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < 33 && c.uuid == TX) {
                    @Suppress("DEPRECATION")
                    c.value?.copyOf()?.let { handleIncoming(it) }
                }
            }
        }
    }
}
