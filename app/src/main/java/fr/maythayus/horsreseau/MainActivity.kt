package fr.maythayus.horsreseau

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import fr.maythayus.horsreseau.ble.BleNode
import fr.maythayus.horsreseau.ble.Capabilities
import fr.maythayus.horsreseau.ble.Link
import fr.maythayus.horsreseau.ble.NodeListener
import fr.maythayus.horsreseau.ble.Peer
import fr.maythayus.horsreseau.crypto.Identity
import fr.maythayus.horsreseau.voice.VoiceFormat
import fr.maythayus.horsreseau.voice.VoicePlayer
import fr.maythayus.horsreseau.voice.VoiceRecorder
import android.view.MotionEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Interface volontairement sans bibliothèque externe : elle tourne de Android 5 à Android 16+. */
class MainActivity : Activity(), NodeListener, SessionListener {
    private lateinit var caps: Capabilities
    private var node: BleNode? = null
    private lateinit var identity: Identity
    private val sessions = HashMap<Link, Session>()
    private var current: Session? = null
    private val peers = LinkedHashMap<String, Peer>()

    private lateinit var capsView: TextView
    private lateinit var nameInput: EditText
    private lateinit var visibleBtn: Button
    private lateinit var scanBtn: Button
    private lateinit var rangeBtn: Button
    private lateinit var peersBox: LinearLayout
    private lateinit var secureView: TextView
    private lateinit var logView: TextView
    private lateinit var input: EditText
    private lateinit var sendBtn: Button
    private lateinit var pttBtn: Button
    private lateinit var voiceView: TextView
    private var recorder: VoiceRecorder? = null
    private var player: VoicePlayer? = null
    private var talkingSession: Session? = null
    private val time = SimpleDateFormat("HH:mm", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        identity = loadIdentity()
        buildUi()
        refreshCaps()
        askPermissions()
    }

    override fun onDestroy() {
        stopTalking()
        player?.release()
        node?.stopScan(); node?.stopVisible()
        super.onDestroy()
    }

    // ───────────── Identité ─────────────

    private fun loadIdentity(): Identity {
        val p = getSharedPreferences("identite", Context.MODE_PRIVATE)
        p.getString("cle", null)?.let { return Identity(Base64.decode(it, Base64.NO_WRAP)) }
        val id = Identity.generate()
        p.edit().putString("cle", Base64.encodeToString(id.privateKey, Base64.NO_WRAP)).apply()
        return id
    }

    private val myName: String
        get() = nameInput.text.toString().trim().ifEmpty { Build.MODEL }

    // ───────────── Permissions ─────────────

    private fun neededPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 31 -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
        )
        Build.VERSION.SDK_INT >= 23 -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> emptyArray()
    }

    private fun hasMic() = Build.VERSION.SDK_INT < 23 ||
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasPermissions() = Build.VERSION.SDK_INT < 23 ||
        neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askPermissions() {
        if (!hasPermissions() && Build.VERSION.SDK_INT >= 23) {
            requestPermissions(neededPermissions() + Manifest.permission.RECORD_AUDIO, 1)
        }
        else ensureBluetoothOn()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (hasPermissions()) ensureBluetoothOn() else log("Without Bluetooth permission, the app cannot do anything.")
    }

    @Suppress("MissingPermission")
    private fun ensureBluetoothOn() {
        val a = Capabilities.adapter(this) ?: return log("This phone has no Bluetooth.")
        if (!a.isEnabled) startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2) else refreshCaps()
    }

    @Deprecated("Activity without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) = refreshCaps()

    private fun refreshCaps() {
        caps = Capabilities.detect(this)
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        capsView.text = "OffGrid Talk v$version\n" + caps.report()
        if (node == null && caps.enabled && hasPermissions()) node = BleNode(this, caps, this)
        if (needsLocationForScan() && !locationEnabled()) {
            log("Android ${Build.VERSION.RELEASE}: turn on Location (in the quick settings) to find other phones.")
        }
        updateButtons()
    }

    /** Android 6 à 11 ne renvoient aucun résultat de recherche Bluetooth si la Localisation est coupée. */
    private fun needsLocationForScan() = Build.VERSION.SDK_INT in 23..30

    @Suppress("DEPRECATION")
    private fun locationEnabled(): Boolean = if (Build.VERSION.SDK_INT >= 28) {
        (getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager).isLocationEnabled
    } else {
        android.provider.Settings.Secure.getInt(
            contentResolver, android.provider.Settings.Secure.LOCATION_MODE,
            android.provider.Settings.Secure.LOCATION_MODE_OFF,
        ) != android.provider.Settings.Secure.LOCATION_MODE_OFF
    }

    /** Renvoie false (et ouvre les réglages) si la recherche ne peut rien trouver faute de Localisation. */
    private fun checkLocationBeforeScan(): Boolean {
        if (!needsLocationForScan() || locationEnabled()) return true
        log("Location is off: Android ${Build.VERSION.RELEASE} cannot find Bluetooth phones without it. Turn it on, then tap Search again.")
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        return false
    }

    // ───────────── Bluetooth → écran ─────────────

    override fun onLog(text: String) = log(text)

    override fun onPeerFound(peer: Peer) {
        val known = peers[peer.address]
        if (known != null && known.longRange && !peer.longRange) return
        peers[peer.address] = peer
        peersBox.removeAllViews()
        peers.values.forEach { p ->
            peersBox.addView(Button(this).apply {
                isAllCaps = false
                text = "Call ${p.address} · ${p.rssi} dBm" + if (p.longRange) " · long range" else ""
                setOnClickListener { node?.connect(p) }
            })
        }
    }

    override fun onLinkReady(link: Link, initiator: Boolean) {
        val s = Session(link, initiator, identity, myName, this)
        sessions[link] = s
        current = s
        secureView.text = "Link open with ${link.description}\nEncrypted handshake in progress…"
        s.start()
    }

    override fun onChunk(link: Link, chunk: ByteArray) {
        sessions[link]?.onChunk(chunk)
    }

    override fun onLinkClosed(link: Link) {
        val s = sessions.remove(link) ?: return
        if (s == talkingSession) stopTalking()
        if (s == current) {
            current = null
            secureView.text = "No conversation"
            updateButtons()
        }
    }

    // ───────────── Session → écran ─────────────

    override fun onSecured(session: Session) {
        current = session
        val k = session.channel!!.keys
        secureView.text = "🔒 ${k.peerName} — end-to-end encrypted\n" +
            "X25519 + ML-KEM-1024 · HKDF-SHA-512 · ChaCha20-Poly1305\n" +
            "Safety code (must match on both screens):\n${k.safetyCode}"
        log("Secure channel with ${k.peerName}")
        session.link.onSecured()
        updateButtons()
    }

    override fun onText(session: Session, text: String) = log("${session.channel!!.keys.peerName}: $text")

    override fun onError(session: Session, reason: String) = log("⚠ $reason")

    override fun onInfo(session: Session, text: String) = log(text)

    override fun onVoice(session: Session, packet: ByteArray) {
        if (talkingSession != null) return // à l'alternat : on n'écoute pas pendant qu'on parle
        voiceView.text = "🔊 ${session.channel!!.keys.peerName} is talking…"
        (player ?: VoicePlayer().also { player = it }).play(packet)
    }

    override fun onVoiceEnd(session: Session) {
        voiceView.text = "Hold the button to talk"
    }

    // ───────────── Talkie-walkie ─────────────

    private fun startTalking() {
        val s = current?.takeIf { it.confirmed } ?: return
        if (!hasMic()) {
            if (Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3)
            return
        }
        talkingSession = s
        val longRange = caps.coded && node?.maxRange != false
        val bitrate = VoiceFormat.bitrate(longRange)
        voiceView.text = "🎙 You are talking… (AMR ${bitrate / 1000.0} kbit/s, encrypted)"
        recorder = VoiceRecorder(bitrate) { packet -> pttBtn.post { s.sendVoice(packet) } }
            .also { it.start() }
    }

    private fun stopTalking() {
        val s = talkingSession ?: return
        recorder?.stop()
        recorder = null
        // Les derniers paquets sont dans la file du fil principal : on signale la fin après eux.
        pttBtn.post {
            s.endVoice()
            if (s.droppedVoice > 0) log("Voice: ${s.droppedVoice} packet(s) lost, the link is too slow or too far.")
            talkingSession = null
            voiceView.text = "Hold the button to talk"
        }
    }

    // ───────────── Écran ─────────────

    private fun log(text: String) {
        logView.append("[${time.format(Date())}] $text\n")
    }

    private fun updateButtons() {
        val n = node
        visibleBtn.isEnabled = n != null && caps.canAdvertise
        visibleBtn.text = if (n?.visible == true) "Stop being visible" else "Be visible"
        scanBtn.isEnabled = n != null
        scanBtn.text = if (n?.scanning == true) "Stop searching" else "Search"
        rangeBtn.visibility = if (caps.coded) View.VISIBLE else View.GONE
        rangeBtn.text = if (n?.maxRange != false) "Range: maximum (S8)" else "Range: fast (S2)"
        sendBtn.isEnabled = current?.confirmed == true
        pttBtn.isEnabled = current?.confirmed == true
    }

    private fun buildUi() {
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        root.addView(TextView(this).apply { text = getString(R.string.app_name); textSize = 22f; setTypeface(null, Typeface.BOLD) })
        capsView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }
        root.addView(capsView)

        nameInput = EditText(this).apply {
            hint = "Your nickname (default: ${Build.MODEL})"
            setSingleLine()
            setText(getSharedPreferences("identite", MODE_PRIVATE).getString("pseudo", ""))
        }
        root.addView(nameInput)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        visibleBtn = Button(this).apply {
            setOnClickListener {
                savePseudo()
                node?.let { if (it.visible) it.stopVisible() else it.startVisible() }
                updateButtons()
            }
        }
        scanBtn = Button(this).apply {
            setOnClickListener {
                node?.let {
                    if (it.scanning) it.stopScan()
                    else if (checkLocationBeforeScan()) { peers.clear(); peersBox.removeAllViews(); it.startScan() }
                }
                updateButtons()
            }
        }
        row.addView(visibleBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(scanBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row)

        rangeBtn = Button(this).apply {
            setOnClickListener { node?.let { it.maxRange = !it.maxRange }; updateButtons() }
        }
        root.addView(rangeBtn)

        peersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(peersBox)

        secureView = TextView(this).apply { text = "No conversation"; setPadding(0, pad, 0, pad); textSize = 13f }
        root.addView(secureView)

        logView = TextView(this).apply { textSize = 13f; setTextIsSelectable(true) }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply { hint = "Encrypted message" }
        sendBtn = Button(this).apply {
            text = "Send"
            setOnClickListener {
                val t = input.text.toString().trim()
                if (t.isNotEmpty() && current?.sendText(t) == true) {
                    log("Me: $t"); input.setText("")
                    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        voiceView = TextView(this).apply { text = "Hold the button to talk"; gravity = Gravity.CENTER }
        root.addView(voiceView)
        pttBtn = Button(this).apply {
            text = "🎙 PUSH TO TALK"
            textSize = 18f
            minHeight = (72 * resources.displayMetrics.density).toInt()
            @Suppress("ClickableViewAccessibility")
            setOnTouchListener { v, e ->
                if (!v.isEnabled) return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.isPressed = true; startTalking() }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; stopTalking() }
                }
                true
            }
        }
        root.addView(pttBtn, LinearLayout.LayoutParams(-1, -2))

        bottom.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(sendBtn)
        root.addView(bottom)

        setContentView(root)
    }

    private fun savePseudo() =
        getSharedPreferences("identite", MODE_PRIVATE).edit().putString("pseudo", nameInput.text.toString().trim()).apply()
}
