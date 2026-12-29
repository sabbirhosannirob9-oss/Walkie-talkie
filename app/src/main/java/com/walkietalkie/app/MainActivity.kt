package com.walkietalkie.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.Switch
import android.net.wifi.p2p.WifiP2pDevice
import java.net.NetworkInterface

class MainActivity : Activity() {
    private val bg = Color.rgb(8, 14, 25)
    private val panel = Color.rgb(20, 31, 48)
    private val accent = Color.rgb(42, 211, 190)
    private lateinit var status: TextView
    private lateinit var node: LocalVoiceNode
    private lateinit var discovery: LanDiscovery
    private lateinit var meshDiscovery: MeshPeerDiscovery
    private lateinit var talkButton: Button
    private lateinit var discoveredContainer: LinearLayout
    private lateinit var wifiDirectContainer: LinearLayout
    private lateinit var wifiDirect: WifiDirectController
    private lateinit var rosterText: TextView
    private lateinit var memberActions: LinearLayout
    private lateinit var nameInput: EditText
    private lateinit var endCallButton: Button
    private lateinit var speakerText: TextView
    private lateinit var addressInput: EditText
    private lateinit var inviteCodeInput: EditText
    private lateinit var inviteCodeText: TextView
    private lateinit var meshPeerInput: EditText
    private lateinit var meshStatusText: TextView
    private lateinit var meshDiscoveredContainer: LinearLayout
    private val discoveredMeshPeers = LinkedHashMap<String, MeshPeerDiscovery.DiscoveredPeer>()
    private val roomName = "OPEN CHANNEL"
    private var hostingRoom = false
    private val discovered = LinkedHashMap<String, LanDiscovery.DiscoveredRoom>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discovery = LanDiscovery(
            onRoomFound = { room -> runOnUiThread { addDiscoveredRoom(room) } },
            onStatus = { message -> runOnUiThread { if (!node.isReady()) status.text = message } }
        )
        node = WalkieTalkieService.currentNode() ?: LocalVoiceNode()
        meshDiscovery = MeshPeerDiscovery(
            onPeerFound = { peer -> runOnUiThread { addDiscoveredMeshPeer(peer) } },
            onStatus = { message -> runOnUiThread { if (::meshStatusText.isInitialized) meshStatusText.text = message } }
        )
        hostingRoom = node.isHostingRoom()
        wifiDirect = WifiDirectController(
            this,
            onPeers = { peers -> runOnUiThread { showWifiDirectPeers(peers) } },
            onConnection = { isOwner, ownerAddress ->
                runOnUiThread {
                    if (!node.isReady()) {
                        if (isOwner) {
                            hostingRoom = true
                            WalkieTalkieService.start(this, node)
                            node.startHost(roomName)
                            status.text = "Wi-Fi Direct group ready · invite ${node.currentInviteCode()}"
                        } else if (ownerAddress.isNotBlank()) {
                            connectToRoom(ownerAddress)
                        } else status.text = "Wi-Fi Direct connected, but host address is unavailable"
                    }
                }
            },
            onStatus = { message -> runOnUiThread { status.text = message } }
        )
        render()
        bindNodeCallbacks()
        requestAudioPermission()
    }


    private fun bindNodeCallbacks() {
        node.updateCallbacks(
            onStatus = { message ->
                if (message.startsWith("Hosting ")) discovery.startAdvertising(roomName)
                if (node.isReady()) meshDiscovery.startAdvertising(node.meshNodeId())
                runOnUiThread {
                    status.text = message
                    if (::meshStatusText.isInitialized) {
                        meshStatusText.text = "$message · ${node.meshPeerCount()} linked mesh peers"
                    }
                    val code = node.currentInviteCode()
                    inviteCodeText.visibility = if (node.isHostingRoom() && code.isNotBlank()) android.view.View.VISIBLE else android.view.View.GONE
                    inviteCodeText.text = if (code.isNotBlank()) "CHANNEL INVITE  ·  $code\nLong-press to copy" else ""
                    talkButton.isEnabled = node.isReady()
                    talkButton.alpha = if (talkButton.isEnabled) 1f else 0.45f
                }
            },
            onVoice = { },
            onPrivateCallEvent = { event, person -> runOnUiThread { handlePrivateCallEvent(event, person) } },
            onRoomUpdate = { names, speaker ->
                runOnUiThread {
                    if (names.isNotEmpty()) {
                        rosterText.text = names.joinToString("   •   ")
                        memberActions.removeAllViews()
                        names.filter { it != "Host" && (hostingRoom || it != nameInput.text.toString().trim()) }
                            .forEach { member ->
                                val call = actionButton("PRIVATE CALL  ·  $member", R.drawable.ic_call)
                                call.setOnClickListener { node.requestPrivateCall(member) }
                                memberActions.addView(call)
                            }
                    } else if (!node.isReady()) {
                        rosterText.text = "No members connected"
                        memberActions.removeAllViews()
                    }
                    speakerText.text = if (speaker.isBlank()) "Channel is free" else "Speaking: $speaker"
                }
            }
        )
    }

    private fun render() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(bg)
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brand.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_walkie_launcher)
            contentDescription = "Walkie Talkie"
        }, LinearLayout.LayoutParams(48, 48))
        brand.addView(TextView(this).apply {
            text = "WALKIE"
            textSize = 13f
            letterSpacing = 0.24f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12, 0, 0, 0)
        })
        root.addView(brand)
        root.addView(TextView(this).apply {
            text = "Talk nearby. Stay connected."
            textSize = 27f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, 12, 0, 4)
        })
        root.addView(TextView(this).apply {
            text = "LOCAL  •  PRIVATE  •  INTERNET-FREE"
            textSize = 11f
            letterSpacing = 0.12f
            setTextColor(Color.LTGRAY)
        })

        status = TextView(this).apply {
            text = "Ready · connect phones to the same Wi-Fi / hotspot"
            textSize = 13f
            setTextColor(accent)
            setPadding(16, 16, 16, 16)
            setBackgroundColor(panel)
        }
        status.setTextIsSelectable(true)
        status.setOnLongClickListener {
            val code = node.currentInviteCode()
            if (code.isNotBlank()) {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Channel invite code", code))
                Toast.makeText(this, "Invite code copied", Toast.LENGTH_SHORT).show()
                true
            } else false
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 28 })
        inviteCodeText = TextView(this).apply {
            textSize = 13f
            setTextColor(accent)
            setPadding(16, 12, 16, 12)
            setBackgroundColor(panel)
            visibility = android.view.View.GONE
            setOnLongClickListener {
                val code = node.currentInviteCode()
                if (code.isNotBlank()) {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Channel invite code", code))
                    Toast.makeText(this@MainActivity, "Invite code copied", Toast.LENGTH_SHORT).show()
                    true
                } else false
            }
        }
        root.addView(inviteCodeText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })
        node.currentInviteCode().takeIf { node.isHostingRoom() && it.isNotBlank() }?.let { code ->
            inviteCodeText.visibility = android.view.View.VISIBLE
            inviteCodeText.text = "CHANNEL INVITE  ·  $code\nLong-press to copy"
        }

        root.addView(sectionTitle("CHANNEL MEMBERS"))
        rosterText = TextView(this).apply {
            text = "No members connected"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(14, 14, 14, 14)
            setBackgroundColor(panel)
        }
        root.addView(rosterText)
        memberActions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(memberActions)
        speakerText = TextView(this).apply {
            text = "Channel is free"
            textSize = 12f
            setTextColor(accent)
            setPadding(4, 10, 4, 4)
        }
        root.addView(speakerText)

        root.addView(sectionTitle("WI-FI DIRECT · NO ROUTER REQUIRED"))
        val p2pHost = actionButton("CREATE WI-FI DIRECT GROUP", R.drawable.ic_wifi_direct)
        p2pHost.setOnClickListener {
            if (hasAudioPermission() && hasWifiDirectPermission()) wifiDirect.createGroup() else requestAudioPermission()
        }
        root.addView(p2pHost)
        val p2pScan = actionButton("FIND WI-FI DIRECT DEVICES", R.drawable.ic_search)
        p2pScan.setOnClickListener {
            wifiDirectContainer.removeAllViews()
            if (hasWifiDirectPermission()) wifiDirect.discover() else requestAudioPermission()
        }
        root.addView(p2pScan, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })
        wifiDirectContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(wifiDirectContainer)

        root.addView(sectionTitle("MULTI-HOP MESH RELAY"))
        val meshInfo = TextView(this).apply {
            text = "Connect nearby phones by local IP. Encrypted voice and PTT requests can cross up to 8 relay hops. A mesh-only member can join with the invite code and connect to any nearby mesh phone; one channel host controls the speaking turn."
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(12, 8, 12, 12)
        }
        root.addView(meshInfo)
        meshPeerInput = EditText(this).apply {
            hint = "Mesh peer IP address"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            setPadding(16, 14, 16, 14)
            setBackgroundColor(panel)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(meshPeerInput)
        val meshScan = actionButton("FIND NEARBY MESH PEERS", R.drawable.ic_search)
        meshScan.setOnClickListener {
            discoveredMeshPeers.clear()
            meshDiscoveredContainer.removeAllViews()
            meshDiscovery.startScanning(node.meshNodeId())
            meshStatusText.text = "Searching nearby mesh peers on local Wi-Fi…"
        }
        root.addView(meshScan, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })
        meshDiscoveredContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(meshDiscoveredContainer)
        val meshConnect = actionButton("CONNECT MESH PEER", R.drawable.ic_link)
        meshConnect.setOnClickListener {
            node.connectMeshPeer(meshPeerInput.text.toString())
            meshStatusText.text = "Connecting · port 47892"
        }
        root.addView(meshConnect, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })
        val meshToggle = Switch(this).apply {
            text = "Use mesh for channel audio"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(4, 10, 4, 10)
            setOnCheckedChangeListener { _, enabled ->
                node.setMeshAudioEnabled(enabled)
                if (enabled) Toast.makeText(this@MainActivity, "Every speaking/listening member must connect to the mesh", Toast.LENGTH_LONG).show()
            }
        }
        meshToggle.isChecked = node.isMeshAudioEnabled()
        meshToggle.isEnabled = !node.isMeshOnly()
        root.addView(meshToggle)
        meshStatusText = TextView(this).apply {
            text = "Mesh relay idle · connect after joining a channel"
            textSize = 12f
            setTextColor(accent)
            setPadding(4, 6, 4, 10)
        }
        root.addView(meshStatusText)

        root.addView(sectionTitle("WI-FI / HOTSPOT NETWORK"))
        val host = actionButton("START A CHANNEL  ·  HOST", R.drawable.ic_radio)
        host.setOnClickListener {
            if (hasAudioPermission()) {
                discovered.clear()
                discoveredContainer.removeAllViews()
                hostingRoom = true
                WalkieTalkieService.start(this, node)
                node.startHost(roomName)
                status.text = "Starting channel… Host IP: ${localIpv4Address()} · Voice 47890 · Mesh 47892 · Invite: ${node.currentInviteCode()}"
            } else requestAudioPermission()
        }
        root.addView(host)

        addressInput = EditText(this).apply {
            hint = "Host IP address  (manual fallback)"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            setPadding(16, 14, 16, 14)
            setBackgroundColor(panel)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(addressInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12 })

        nameInput = EditText(this).apply {
            hint = "Your display name"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setPadding(16, 12, 16, 12)
            setBackgroundColor(panel)
            setText("Guest")
        }
        root.addView(nameInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 })

        inviteCodeInput = EditText(this).apply {
            hint = "32-character channel invite code"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            setPadding(16, 14, 16, 14)
            setBackgroundColor(panel)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        root.addView(inviteCodeInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 })

        val join = actionButton("JOIN BY IP", R.drawable.ic_link)
        join.setOnClickListener {
            val ip = addressInput.text.toString().trim()
            if (ip.isBlank()) Toast.makeText(this, "Enter the host phone's local IP address", Toast.LENGTH_LONG).show()
            else connectToRoom(ip)
        }
        root.addView(join)
        val meshOnlyJoin = actionButton("JOIN THROUGH MESH · INVITE CODE", R.drawable.ic_link)
        meshOnlyJoin.setOnClickListener {
            if (!hasAudioPermission()) {
                requestAudioPermission()
                return@setOnClickListener
            }
            val code = inviteCodeInput.text.toString().trim()
            try {
                RoomCrypto.fromInviteCode(code)
                hostingRoom = false
                WalkieTalkieService.start(this, node)
                node.joinMeshRoom(nameInput.text.toString(), code)
                meshToggle.isChecked = true
                meshToggle.isEnabled = false
                status.text = "Mesh-only joined · your IP: ${localIpv4Address()}:47892 · connect to any mesh peer"
            } catch (e: IllegalArgumentException) {
                Toast.makeText(this, e.message ?: "Invalid invite code", Toast.LENGTH_LONG).show()
            }
        }
        root.addView(meshOnlyJoin, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })

        val scan = actionButton("FIND NEARBY CHANNELS", R.drawable.ic_search)
        scan.setOnClickListener {
            discovered.clear()
            discoveredContainer.removeAllViews()
            discovery.startScanning()
        }
        root.addView(scan, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8 })
        discoveredContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(discoveredContainer)
        root.addView(TextView(this).apply {
            text = "Discovery depends on local Wi-Fi broadcast support. If no room appears, use the host IP."
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(0, 8, 0, 0)
        })

        root.addView(sectionTitle("PUSH TO TALK"))
        talkButton = Button(this).apply {
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_mic, 0, 0, 0)
            compoundDrawablePadding = 12
            text = "HOLD TO TRANSMIT"
            textSize = 15f
            letterSpacing = 0.08f
            setTextColor(bg)
            setBackgroundColor(accent)
            isAllCaps = false
            minHeight = 76
            isEnabled = false
            alpha = 0.45f
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (node.isReady() && hasAudioPermission()) {
                            node.startTalking()
                            text = "REQUESTING CHANNEL…"
                        } else Toast.makeText(this@MainActivity, "Connect to a channel first", Toast.LENGTH_SHORT).show()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        node.stopTalking()
                        text = "HOLD TO TRANSMIT"
                        true
                    }
                    else -> true
                }
            }
        }
        root.addView(talkButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 })
        endCallButton = actionButton("END PRIVATE CALL", R.drawable.ic_call_end)
        endCallButton.visibility = android.view.View.GONE
        endCallButton.setOnClickListener { node.endPrivateCall(); endCallButton.visibility = android.view.View.GONE }
        root.addView(endCallButton)

        root.addView(TextView(this).apply {
            text = "DISCONNECT"
            gravity = Gravity.CENTER
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(16, 22, 16, 12)
            setOnClickListener {
                node.stop()
                WalkieTalkieService.stop(this@MainActivity)
                wifiDirect.removeGroup()
                discovery.stopAdvertising()
                status.text = "Disconnected"
                talkButton.isEnabled = false
                talkButton.alpha = 0.45f
                talkButton.text = "HOLD TO TRANSMIT"
                rosterText.text = "No members connected"
                speakerText.text = "Channel is free"
            }
        })
        root.addView(TextView(this).apply {
            text = "Configured room limit: ${LocalVoiceNode.MAX_ROOM_MEMBERS} devices including host. Real-world capacity still needs testing."
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(0, 12, 0, 0)
        })
        setContentView(root)
    }

    private fun showWifiDirectPeers(peers: List<WifiP2pDevice>) {
        wifiDirectContainer.removeAllViews()
        if (peers.isEmpty()) {
            wifiDirectContainer.addView(TextView(this).apply {
                text = "No Wi-Fi Direct devices found. Keep the other phone's discovery screen open."
                textSize = 12f
                setTextColor(Color.LTGRAY)
                setPadding(8, 10, 8, 10)
            })
            return
        }
        peers.forEach { device ->
            val item = actionButton(device.deviceName + "  ·  CONNECT")
            item.setOnClickListener { wifiDirect.connect(device) }
            wifiDirectContainer.addView(item, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6 })
        }
    }

    private fun addDiscoveredRoom(room: LanDiscovery.DiscoveredRoom) {
        val key = "${room.hostAddress}:${room.tcpPort}"
        if (discovered.containsKey(key)) return
        discovered[key] = room
        val item = actionButton("${room.roomName}  ·  ${room.hostAddress}")
        item.setOnClickListener { connectToRoom(room.hostAddress, room.tcpPort) }
        discoveredContainer.addView(item, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6 })
    }

    private fun addDiscoveredMeshPeer(peer: MeshPeerDiscovery.DiscoveredPeer) {
        if (peer.nodeId == node.meshNodeId()) return
        val existing = discoveredMeshPeers[peer.nodeId]
        discoveredMeshPeers[peer.nodeId] = peer
        if (existing != null) return
        val item = actionButton("MESH PEER  ·  ${peer.address}")
        item.setOnClickListener {
            meshPeerInput.setText(peer.address)
            node.connectMeshPeer(peer.address)
            meshStatusText.text = "Connecting to nearby peer · ${peer.address}:47892"
        }
        meshDiscoveredContainer.addView(item, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6 })
    }

    private fun connectToRoom(ip: String, port: Int = 47890) {
        if (!hasAudioPermission()) {
            requestAudioPermission()
            return
        }
        discovery.stopScanning()
        hostingRoom = false
        WalkieTalkieService.start(this, node)
        val code = inviteCodeInput.text.toString().trim()
        try {
            RoomCrypto.fromInviteCode(code)
        } catch (e: IllegalArgumentException) {
            Toast.makeText(this, e.message ?: "A valid invite code is required", Toast.LENGTH_LONG).show()
            return
        }
        node.joinHost(ip, port, nameInput.text.toString().trim().ifBlank { "Guest" }, code)
        status.text = "Pairing securely with $ip…"
    }

    private fun handlePrivateCallEvent(event: String, person: String) {
        when (event) {
            "incoming" -> {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Incoming private call")
                    .setMessage("$person wants to talk privately.")
                    .setPositiveButton("ACCEPT") { _, _ -> node.respondToPrivateCall(true) }
                    .setNegativeButton("REJECT") { _, _ -> node.respondToPrivateCall(false) }
                    .setOnCancelListener { node.respondToPrivateCall(false) }
                    .show()
            }
            "outgoing" -> status.text = "Calling $person… waiting for acceptance"
            "active" -> {
                status.text = "Private call connected · full duplex"
                talkButton.visibility = android.view.View.GONE
                endCallButton.visibility = android.view.View.VISIBLE
                Toast.makeText(this, "Private call connected with $person", Toast.LENGTH_SHORT).show()
            }
            "rejected" -> {
                status.text = "Private call was rejected"
                talkButton.visibility = android.view.View.VISIBLE
                endCallButton.visibility = android.view.View.GONE
            }
            "ended" -> {
                status.text = "Private call ended"
                talkButton.visibility = android.view.View.VISIBLE
                endCallButton.visibility = android.view.View.GONE
            }
            "error" -> Toast.makeText(this, person, Toast.LENGTH_LONG).show()
        }
    }

    private fun localIpv4Address(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address }
                ?.hostAddress ?: "not available"
        } catch (_: Exception) { "not available" }
    }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 11f
        letterSpacing = 0.13f
        setTextColor(Color.LTGRAY)
        setPadding(0, 24, 0, 8)
    }

    private fun actionButton(value: String, iconRes: Int? = null) = Button(this).apply {
        text = value
        iconRes?.let {
            setCompoundDrawablesWithIntrinsicBounds(it, 0, 0, 0)
            compoundDrawablePadding = 14
        }
        isAllCaps = false
        textSize = 13f
        letterSpacing = 0.015f
        gravity = Gravity.CENTER_VERTICAL
        setTextColor(Color.rgb(235, 244, 250))
        minHeight = 58
        elevation = 0f
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 16f * resources.displayMetrics.density
            setColor(Color.rgb(22, 34, 51))
            setStroke((1f * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.rgb(37, 58, 76))
        }
        setPadding(18, 10, 18, 10)
    }

    private fun hasWifiDirectPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasAudioPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestAudioPermission() {
        if (Build.VERSION.SDK_INT < 23) return
        val missing = mutableListOf<String>()
        if (!hasAudioPermission()) missing.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT in 23..32 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) missing.add(Manifest.permission.POST_NOTIFICATIONS)
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 41)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 41) {
            val granted = hasAudioPermission()
            Toast.makeText(
                this,
                if (granted) "Microphone ready. Active sessions show a notification." else "Microphone permission is required",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::wifiDirect.isInitialized) wifiDirect.register()
        if (::meshDiscovery.isInitialized && node.isReady()) meshDiscovery.startAdvertising(node.meshNodeId())
    }

    override fun onPause() {
        if (::wifiDirect.isInitialized) wifiDirect.unregister()
        if (::meshDiscovery.isInitialized) meshDiscovery.stop()
        super.onPause()
    }

    override fun onDestroy() {
        // The foreground service owns the active node; do not stop it when the UI closes.
        discovery.stop()
        if (::meshDiscovery.isInitialized) meshDiscovery.stop()
        super.onDestroy()
    }
}
