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
import android.media.MediaRecorder
import android.media.MediaPlayer
import java.io.File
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
    private lateinit var chatTransport: ChatTransport
    private lateinit var chatMessages: LinearLayout
    private lateinit var chatStatus: TextView
    private lateinit var chatInput: EditText
    private lateinit var replyPreview: LinearLayout
    private var replyingTo: ChatTransport.Message? = null
    private var voiceRecorder: MediaRecorder? = null
    private var voiceFile: File? = null
    private val discoveredMeshPeers = LinkedHashMap<String, MeshPeerDiscovery.DiscoveredPeer>()
    private val roomName = "OPEN CHANNEL"
    private var hostingRoom = false
    @Volatile private var pendingChatHostIp = ""
    @Volatile private var chatSessionStarted = false
    private val discovered = LinkedHashMap<String, LanDiscovery.DiscoveredRoom>()
    private val memberNicknames = LinkedHashMap<String, String>()
    private val nicknamePrefs by lazy { getSharedPreferences("member_nicknames", MODE_PRIVATE) }
    private var expandedHowCard: android.view.View? = null
    private var expandedHowBody: android.view.View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discovery = LanDiscovery(
            onRoomFound = { room -> runOnUiThread { addDiscoveredRoom(room) } },
            onStatus = { message -> runOnUiThread { if (!node.isReady()) status.text = message } }
        )
        node = WalkieTalkieService.currentNode() ?: LocalVoiceNode()
        chatTransport = ChatTransport(onMessage = { message -> runOnUiThread { showChatMessage(message) } }, onStatus = { message -> runOnUiThread { if (::chatStatus.isInitialized) chatStatus.text = message } })
        meshDiscovery = MeshPeerDiscovery(
            onPeerFound = { peer -> runOnUiThread { addDiscoveredMeshPeer(peer) } },
            onStatus = { message -> runOnUiThread { if (::meshStatusText.isInitialized) meshStatusText.text = message } }
        )
        hostingRoom = node.isHostingRoom()
        nicknamePrefs.all.forEach { (key, value) -> if (value is String) memberNicknames[key] = value }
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
        discovery.startScanning()
    }


    private fun bindNodeCallbacks() {
        node.updateCallbacks(
            onStatus = { message ->
                if (message.startsWith("Hosting ")) discovery.startAdvertising(roomName)
                if (node.isReady()) {
                    meshDiscovery.startAdvertising(node.meshNodeId())
                    syncChatWithChannel()
                } else if (message.startsWith("Connection failed:") || message.contains(" left ·")) {
                    chatTransport.stop()
                    chatSessionStarted = false
                    pendingChatHostIp = ""
                }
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
                chatTransport.updateMembers(names + if (hostingRoom) listOf("Host") else emptyList())
                runOnUiThread {
                    if (names.isNotEmpty()) {
                        rosterText.text = names.joinToString("   •   ") { displayMemberName(it) }
                        memberActions.removeAllViews()
                        names.filter { it != "Host" && (hostingRoom || it != nameInput.text.toString().trim()) }
                            .forEach { member ->
                                val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                                val edit = actionButton("EDIT NICKNAME · ${displayMemberName(member)}")
                                edit.setOnClickListener { editMemberNickname(member) }
                                row.addView(edit, LinearLayout.LayoutParams(0, -2, 1f))
                                val call = actionButton("CALL", R.drawable.ic_call)
                                call.setOnClickListener { node.requestPrivateCall(member) }
                                row.addView(call, LinearLayout.LayoutParams(104.toDp(), -2).apply { leftMargin = 6.toDp() })
                                memberActions.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 5.toDp() })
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
        val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(bg) }
        val header = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL; setPadding(18,12,18,10) }
        header.addView(ImageView(this).apply { setImageResource(R.drawable.ic_walkie_launcher); contentDescription="Walkie Talkie" },LinearLayout.LayoutParams(38,38))
        header.addView(LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; setPadding(10,0,0,0)
            addView(TextView(this@MainActivity).apply { text="WALKIE TALKIE"; textSize=12f; letterSpacing=.18f; setTextColor(accent); typeface=Typeface.DEFAULT_BOLD })
            addView(TextView(this@MainActivity).apply { text="LOCAL VOICE NETWORK"; textSize=9f; letterSpacing=.08f; setTextColor(Color.LTGRAY) })
        })
        root.addView(header)
        val pages=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(16,4,16,14) }
        val scroll=android.widget.ScrollView(this).apply { isFillViewport=true; addView(pages) }
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))

        fun page(title:String,subtitle:String)=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply { text=title; textSize=24f; setTextColor(Color.WHITE); typeface=Typeface.DEFAULT_BOLD; setPadding(2,10,2,2) })
            addView(TextView(this@MainActivity).apply { text=subtitle; textSize=13f; setTextColor(Color.rgb(165,184,201)); setPadding(2,0,2,14) })
        }
        fun card(parent:LinearLayout,title:String,description:String) {
            val box=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL
                setPadding(14,11,14,11)
                isClickable=true
                background=android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius=15f*resources.displayMetrics.density
                    setColor(Color.rgb(17,28,43))
                    setStroke(1,Color.rgb(34,54,72))
                }
            }
            val row=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
            val label=TextView(this).apply {
                text=title.replace("HOW IT WORKS · ","")
                textSize=12f
                letterSpacing=.015f
                setTextColor(accent)
                typeface=Typeface.DEFAULT_BOLD
            }
            row.addView(label,LinearLayout.LayoutParams(0,-2,1f))
            val hint=TextView(this).apply { text="How it works  ⌄"; textSize=11f; setTextColor(Color.rgb(165,185,199)) }
            row.addView(hint)
            box.addView(row)
            val body=TextView(this).apply {
                text=description
                textSize=14f
                setTextColor(Color.rgb(211,221,231))
                setLineSpacing(2f,1.08f)
                setPadding(0,9,0,3)
                visibility=android.view.View.GONE
            }
            box.addView(body)
            box.setOnClickListener {
                if (expandedHowCard === box) {
                    body.visibility=android.view.View.GONE
                    hint.text="How it works  ⌄"
                    expandedHowCard=null
                    expandedHowBody=null
                } else {
                    expandedHowBody?.visibility=android.view.View.GONE
                    (expandedHowCard?.findViewWithTag<TextView>("how_hint"))?.text="How it works  ⌄"
                    expandedHowCard=box
                    expandedHowBody=body
                    body.visibility=android.view.View.VISIBLE
                    hint.text="Close  ⌃"
                    hint.tag="how_hint"
                }
            }
            hint.tag="how_hint"
            parent.addView(box,LinearLayout.LayoutParams(-1,-2).apply { topMargin=4.toDp(); bottomMargin=4.toDp() })
        }
        fun section(parent:LinearLayout,label:String) { parent.addView(sectionTitle(label)) }
        fun action(parent:LinearLayout,label:String,icon:Int,handler:()->Unit) {
            val button=actionButton(label,icon); button.setOnClickListener { handler() }
            parent.addView(button,LinearLayout.LayoutParams(-1,-2).apply { topMargin=5.toDp() })
        }
        fun field(hintText:String,defaultText:String?=null)=EditText(this).apply {
            hint=hintText; setHintTextColor(Color.rgb(117,137,156)); setTextColor(Color.WHITE); textSize=14f
            setSingleLine(true); setPadding(15,13,15,13); defaultText?.let { setText(it) }
            background=android.graphics.drawable.GradientDrawable().apply {
                cornerRadius=13f*resources.displayMetrics.density; setColor(Color.rgb(16,27,42)); setStroke(1,Color.rgb(39,59,77))
            }
        }

        val home=page("Your channel","Your live room, members and push-to-talk.")
        status=TextView(this).apply { text="Ready · connect to a channel"; textSize=13f; setTextColor(accent); setPadding(15,15,15,15)
            background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=16f*resources.displayMetrics.density; setColor(Color.rgb(18,43,53)); setStroke(1,Color.rgb(36,110,110)) }
            setTextIsSelectable(true)
            setOnLongClickListener { val code=node.currentInviteCode(); if(code.isNotBlank()) { val cb=getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager; cb.setPrimaryClip(android.content.ClipData.newPlainText("Invite code",code)); Toast.makeText(this@MainActivity,"Invite code copied",Toast.LENGTH_SHORT).show(); true } else false }
        }
        home.addView(status)
        section(home,"CHANNEL MEMBERS")
        rosterText=TextView(this).apply { text="No members connected"; textSize=14f; setTextColor(Color.WHITE); setPadding(14,15,14,15)
            background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=15f*resources.displayMetrics.density; setColor(Color.rgb(17,28,43)); setStroke(1,Color.rgb(34,54,72)) } }
        home.addView(rosterText)
        speakerText=TextView(this).apply { text="●  Channel is free"; textSize=12f; setTextColor(accent); setPadding(4,10,4,10) }
        home.addView(speakerText)
        card(home,"HOW IT WORKS · CHANNEL","এখানে সংযুক্ত সদস্যদের নাম এবং কে কথা বলছে দেখা যাবে। সবুজ স্ট্যাটাস মানে চ্যানেল প্রস্তুত।")
        section(home,"PUSH TO TALK")
        talkButton=Button(this).apply {
            text="TAP TO TALK"; textSize=15f; letterSpacing=.04f; setTextColor(Color.rgb(5,25,30)); isAllCaps=false; minHeight=68
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_mic,0,0,0); compoundDrawablePadding=12
            background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=18f*resources.displayMetrics.density; setColor(accent) }
            isEnabled=false; alpha=.45f
            setOnClickListener {
                if (!node.isReady() || !hasAudioPermission()) {
                    Toast.makeText(this@MainActivity,"আগে একটি চ্যানেলে যুক্ত হন",Toast.LENGTH_SHORT).show()
                } else if (talkButton.tag != true) {
                    talkButton.tag = true
                    text = "TRANSMITTING · TAP TO STOP"
                    node.startTalking()
                } else {
                    talkButton.tag = false
                    node.stopTalking()
                    text = "TAP TO TALK"
                }
            }
        }
        home.addView(talkButton,LinearLayout.LayoutParams(-1,-2).apply { topMargin=6.toDp() })
        card(home,"HOW IT WORKS · TALK","একবার চাপলে মাইক চালু হবে এবং কথা পাঠাবে। কথা শেষ হলে আবার চাপুন—মাইক বন্ধ হবে। এক সময়ে একজন কথা বলতে পারবেন।")
        action(home,"DISCONNECT FROM CHANNEL",R.drawable.ic_call_end) {
            node.stop(); chatTransport.stop(); WalkieTalkieService.stop(this); wifiDirect.removeGroup(); discovery.stopAdvertising()
            status.text="Disconnected"; talkButton.tag=false; talkButton.isEnabled=false; talkButton.alpha=.45f; talkButton.text="TAP TO TALK"
            rosterText.text="No members connected"; speakerText.text="●  Channel is free"
        }
        pages.addView(home)

        val connect=page("Connect","Choose the easiest way to connect nearby phones.")
        section(connect,"WI-FI DIRECT")
        action(connect,"CREATE WI-FI DIRECT GROUP",R.drawable.ic_wifi_direct) { if(hasAudioPermission() && hasWifiDirectPermission()) wifiDirect.createGroup() else requestAudioPermission() }
        card(connect,"HOW IT WORKS · CREATE","একটি ফোনে Create চাপুন। অন্য ফোনে Find Wi-Fi Direct Devices চাপুন এবং প্রথম ফোনটি নির্বাচন করুন। রাউটার লাগে না; Wi-Fi চালু থাকতে হবে।")
        action(connect,"FIND WI-FI DIRECT DEVICES",R.drawable.ic_search) { wifiDirectContainer.removeAllViews(); if(hasWifiDirectPermission()) wifiDirect.discover() else requestAudioPermission() }
        wifiDirectContainer=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; connect.addView(wifiDirectContainer)
        card(connect,"HOW IT WORKS · FIND","অন্য ফোনে অ্যাপ খোলা রাখুন। তালিকায় ডিভাইস এলে নামের ওপর চাপ দিয়ে যুক্ত হন।")
        section(connect,"WI-FI / MOBILE HOTSPOT")
        action(connect,"START A CHANNEL · HOST",R.drawable.ic_radio) {
            if(hasAudioPermission()) { discovered.clear(); discoveredContainer.removeAllViews(); hostingRoom=true; WalkieTalkieService.start(this,node); node.startHost(roomName); status.text="Starting open channel · nearby phones can join" } else requestAudioPermission()
        }
        card(connect,"HOW IT WORKS · HOST","সব ফোন একই Wi-Fi বা একটি ফোনের হটস্পটে যুক্ত করুন। একটি ফোন Host হবে। অন্য ফোনে Nearby Channels খুলে চ্যানেলের নাম চাপলেই যুক্ত হবে—IP বা invite code লাগবে না।")
        card(connect,"OPEN CHANNEL","চ্যানেল সবসময় উন্মুক্ত থাকবে। একই স্থানীয় Wi-Fi বা হটস্পটে থাকা ফোন Nearby Channels থেকে IP বা invite code ছাড়াই যুক্ত হতে পারবে।")

        section(connect,"DISPLAY NAME PRIVACY")
        val displayNamePublicSwitch = Switch(this).apply {
            text = "Show my display name to channel members"
            textSize = 13f
            setTextColor(Color.WHITE)
            isChecked = getSharedPreferences("channel_settings", MODE_PRIVATE).getBoolean("display_name_public", true)
            setPadding(3, 10, 3, 10)
            setOnCheckedChangeListener { _, isPublic ->
                getSharedPreferences("channel_settings", MODE_PRIVATE).edit().putBoolean("display_name_public", isPublic).apply()
                status.text = if (isPublic) "Your chosen display name will be shared when joining" else "Your identity will appear as Private member when joining"
            }
        }
        connect.addView(displayNamePublicSwitch)
        card(connect,"HOW IT WORKS · DISPLAY NAME","এটি শুধু তুমি অন্যের চ্যানেলে JOIN করলে প্রযোজ্য। Public থাকলে তোমার দেওয়া নাম সদস্যরা দেখবে; Private থাকলে তারা “Private member” দেখবে। তুমি অন্যদের যে নিকনেইম দাও, সেগুলো আগের মতো শুধু তোমার ফোনেই থাকবে।")

        nameInput=field("Your display name","Guest")
        connect.addView(nameInput,LinearLayout.LayoutParams(-1,-2).apply { topMargin=7.toDp() })
        card(connect,"HOW IT WORKS · JOIN","নিচের Nearby Channels তালিকা থেকে একটি উন্মুক্ত চ্যানেলে চাপুন। সংযোগ নিজে থেকেই হবে।")
        action(connect,"FIND NEARBY CHANNELS",R.drawable.ic_search) { discovered.clear(); discoveredContainer.removeAllViews(); discovery.startScanning() }
        discoveredContainer=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; connect.addView(discoveredContainer)
        card(connect,"TIP","চ্যানেল না দেখালে দুই ফোন একই Wi-Fi/হটস্পটে আছে কি না দেখুন। কিছু ফোনের হটস্পট ডিভাইস-টু-ডিভাইস সংযোগ আটকে দিতে পারে।")
        inviteCodeText=TextView(this).apply { textSize=12f; setTextColor(accent); visibility=android.view.View.GONE }
        connect.addView(inviteCodeText)
        pages.addView(connect)

        val mesh=page("Mesh relay","Link nearby phones to relay channel audio.")
        card(mesh,"WHAT IS MESH?","Mesh relay একটি উন্নত সংযোগ পদ্ধতি। সাধারণ উন্মুক্ত চ্যানেলে যুক্ত হতে Mesh বা invite code প্রয়োজন নেই; Nearby Channels ব্যবহার করুন।")
        meshPeerInput=field("Nearby mesh peer IP address")
        mesh.addView(meshPeerInput)
        action(mesh,"FIND NEARBY MESH PEERS",R.drawable.ic_search) { discoveredMeshPeers.clear(); meshDiscoveredContainer.removeAllViews(); meshDiscovery.startScanning(node.meshNodeId()); meshStatusText.text="Searching nearby mesh peers…" }
        meshDiscoveredContainer=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; mesh.addView(meshDiscoveredContainer)
        action(mesh,"CONNECT TO MESH PEER",R.drawable.ic_link) { node.connectMeshPeer(meshPeerInput.text.toString()); meshStatusText.text="Connecting · port 47892" }
        card(mesh,"HOW IT WORKS · PEERS","প্রতিটি ফোনে Find Nearby Mesh Peers চাপুন। পাওয়া ডিভাইস নির্বাচন করুন। না পেলে তার local IP লিখে Connect চাপুন।")
        val meshToggle=Switch(this).apply { text="Use mesh for channel audio"; setTextColor(Color.WHITE); textSize=13f; setPadding(3,10,3,10)
            setOnCheckedChangeListener { _,enabled -> node.setMeshAudioEnabled(enabled); if(enabled) Toast.makeText(this@MainActivity,"সব কথা বলা ও শোনা ফোনকে mesh-এ যুক্ত করুন",Toast.LENGTH_LONG).show() } }
        meshToggle.isChecked=node.isMeshAudioEnabled(); meshToggle.isEnabled=!node.isMeshOnly(); mesh.addView(meshToggle)
        meshStatusText=TextView(this).apply { text="Mesh relay idle · join a channel first"; textSize=12f; setTextColor(accent); setPadding(3,7,3,7) }; mesh.addView(meshStatusText)
        card(mesh,"HOW IT WORKS · AUDIO","Host mesh audio চালু করবে। কথা বলা ও শোনার সব সদস্যকে mesh-এ যুক্ত থাকতে হবে। Host-ই কথা বলার পালা নিয়ন্ত্রণ করে।")
        action(mesh,"JOIN OPEN MESH CHANNEL",R.drawable.ic_link) {
            if(!hasAudioPermission()) requestAudioPermission() else {
                hostingRoom=false
                WalkieTalkieService.start(this,node)
                node.joinMeshRoom(nameInput.text.toString(),"")
                meshToggle.isChecked=true
                meshToggle.isEnabled=false
                status.text="Open mesh channel · connect to a nearby mesh peer"
            }
        }
        card(mesh,"HOW IT WORKS · MESH JOIN","ইনভাইট কোড লাগবে না। Nearby mesh peer খুঁজে তার সঙ্গে যুক্ত হন। Mesh relay চালু রাখতে অংশগ্রহণকারী ফোনগুলোকে কাছাকাছি ও একই স্থানীয় নেটওয়ার্কে থাকতে হবে। Mesh-only সদস্যদের private call এখনো সমর্থিত নয়।")
        pages.addView(mesh)


        val chat=page("Channel chat","Send messages, photos and voice notes over the local network.")
        chatStatus=TextView(this).apply { text="Chat connects automatically with the channel"; textSize=12f; setTextColor(accent); setPadding(2,5,2,10) }
        chat.addView(chatStatus)
        chatMessages=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        chat.addView(chatMessages)
        replyPreview=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER_VERTICAL; visibility=android.view.View.GONE; setPadding(10,7,10,7); setBackgroundColor(Color.rgb(31,48,64)) }
        chat.addView(replyPreview)
        chatInput=field("Write a message…")
        chat.addView(chatInput,LinearLayout.LayoutParams(-1,-2).apply { topMargin=8.toDp() })
        action(chat,"SEND MESSAGE",R.drawable.ic_link) {
            val value=chatInput.text.toString().trim()
            if(value.isNotEmpty()) {
                if(chatTransport.send(ChatTransport.TEXT,"",value.toByteArray(Charsets.UTF_8),replyingTo)) { chatInput.setText(""); clearReplyTarget() }
                else Toast.makeText(this,"Chat is not connected yet",Toast.LENGTH_SHORT).show()
            }
        }
        action(chat,"SEND PHOTO",R.drawable.ic_link) {
            val intent=android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply { type="image/*"; addCategory(android.content.Intent.CATEGORY_OPENABLE) }
            startActivityForResult(android.content.Intent.createChooser(intent,"Choose a photo"),52)
        }
        action(chat,"RECORD / SEND VOICE NOTE",R.drawable.ic_mic) { toggleVoiceRecording() }
        card(chat,"HOW IT WORKS · CHAT","টেক্সট, ছবি ও ভয়েস নোট একই স্থানীয় Wi-Fi বা হটস্পটে থাকা এই চ্যানেলের সদস্যদের কাছে পাঠানো হবে। ইন্টারনেট সার্ভার ব্যবহার হবে না।")
        pages.addView(chat)

        val calls=page("Private calls","Have a one-to-one conversation inside your channel.")
        memberActions=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; calls.addView(memberActions)
        card(calls,"HOW IT WORKS · CALL","চ্যানেলের সদস্যদের তালিকা এখানে আসবে। যাকে কল করতে চান তার Private Call চাপুন। অপর ফোনে Accept করলে দুজন কথা বলতে পারবেন।")
        endCallButton=actionButton("END PRIVATE CALL",R.drawable.ic_call_end); endCallButton.visibility=android.view.View.GONE
        endCallButton.setOnClickListener { node.endPrivateCall(); endCallButton.visibility=android.view.View.GONE }; calls.addView(endCallButton)
        card(calls,"IMPORTANT","এটি একই স্থানীয় চ্যানেলের সদস্যদের মধ্যে অ্যাপের কল; সাধারণ SIM/mobile-network কল নয়। Mesh-only সদস্যদের private call এখনো নেই।")
        pages.addView(calls)

        val nav=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER; setPadding(4,5,4,7); setBackgroundColor(Color.rgb(12,20,32)) }
        val pageViews=listOf(home,connect,mesh,chat,calls)
        val labels=listOf("HOME","CONNECT","MESH","CHAT","CALLS")
        val icons=listOf(R.drawable.ic_radio,R.drawable.ic_link,R.drawable.ic_wifi_direct,R.drawable.ic_link,R.drawable.ic_call)
        fun showPage(index:Int) {
            pageViews.forEachIndexed { i,v -> v.visibility=if(i==index) android.view.View.VISIBLE else android.view.View.GONE }
            scroll.scrollTo(0,0)
            for(i in 0 until nav.childCount) (nav.getChildAt(i) as? TextView)?.apply {
                setTextColor(if(i==index) accent else Color.rgb(142,160,178))
                background=if(i==index) android.graphics.drawable.GradientDrawable().apply { cornerRadius=13f*resources.displayMetrics.density; setColor(Color.rgb(20,42,53)) } else android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            }
        }
        labels.forEachIndexed { i,label ->
            nav.addView(TextView(this).apply {
                text=label; textSize=9f; gravity=Gravity.CENTER; setTextColor(if(i==0) accent else Color.rgb(142,160,178)); setPadding(2,8,2,7)
                setCompoundDrawablesWithIntrinsicBounds(0,icons[i],0,0); compoundDrawablePadding=4
                setOnClickListener { showPage(i) }
            },LinearLayout.LayoutParams(0,-2,1f))
        }
        root.addView(nav,LinearLayout.LayoutParams(-1,-2))
        showPage(0)
        setContentView(root)
    }



    private fun showChatMessage(message: ChatTransport.Message) {
        if (!::chatMessages.isInitialized) return
        val row=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(12,9,12,9); background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=12f*resources.displayMetrics.density; setColor(Color.rgb(20,34,49)) } }
        row.addView(TextView(this).apply { text=message.sender; textSize=11f; setTextColor(accent); typeface=Typeface.DEFAULT_BOLD })
        if(message.replyToSender.isNotBlank()) {
            row.addView(TextView(this).apply { text="↪ ${message.replyToSender}  ·  ${message.replyToText}"; textSize=12f; setTextColor(Color.LTGRAY); setPadding(8,6,8,6); setBackgroundColor(Color.rgb(38,52,67)) })
        }
        if(message.kind==ChatTransport.TEXT) {
            row.addView(TextView(this).apply { text=String(message.payload,Charsets.UTF_8); textSize=14f; setTextColor(Color.WHITE) })
        } else {
            val fallback=if(message.kind==ChatTransport.IMAGE) "photo.jpg" else "voice.m4a"
            val file=File(cacheDir,"chat_"+message.receivedAt+"_"+message.fileName.ifBlank { fallback })
            try { file.writeBytes(message.payload) } catch (_:Exception) {}
            if(message.kind==ChatTransport.IMAGE) {
                val preview=ImageView(this).apply {
                    adjustViewBounds=true
                    scaleType=ImageView.ScaleType.FIT_CENTER
                    try { setImageBitmap(android.graphics.BitmapFactory.decodeByteArray(message.payload,0,message.payload.size)) } catch (_:Exception) {}
                    contentDescription="Photo from "+message.sender
                }
                row.addView(preview,LinearLayout.LayoutParams(-1,190.toDp()))
            } else {
                row.addView(TextView(this).apply { text="Voice note received"; textSize=13f; setTextColor(Color.WHITE) })
            }
            if(message.kind==ChatTransport.VOICE) {
                val play=actionButton("PLAY VOICE NOTE")
                play.setOnClickListener { try { MediaPlayer().apply { setDataSource(file.absolutePath); setOnPreparedListener { it.start() }; setOnCompletionListener { it.release() }; prepareAsync() } } catch (_:Exception) { Toast.makeText(this@MainActivity,"Cannot play voice note",Toast.LENGTH_SHORT).show() } }
                row.addView(play)
            }
        }
        var downX=0f
        row.setOnTouchListener { view, event ->
            when(event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX=event.x; false }
                android.view.MotionEvent.ACTION_UP -> {
                    val delta=event.x-downX
                    if(kotlin.math.abs(delta)>72.toDp()) { setReplyTarget(message); true } else false
                }
                else -> false
            }
        }
        chatMessages.addView(row,LinearLayout.LayoutParams(-1,-2).apply { topMargin=5.toDp() })
    }

    private fun setReplyTarget(message: ChatTransport.Message) {
        replyingTo = message
        replyPreview.removeAllViews()
        replyPreview.addView(LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply { text="Replying to ${message.sender}"; textSize=12f; setTextColor(accent); typeface=Typeface.DEFAULT_BOLD })
            addView(TextView(this@MainActivity).apply {
                text=when(message.kind) { ChatTransport.TEXT -> String(message.payload,Charsets.UTF_8).take(90); ChatTransport.IMAGE -> "Photo"; ChatTransport.VOICE -> "Voice note"; else -> "Message" }
                textSize=13f; setTextColor(Color.WHITE); maxLines=1
            })
        },LinearLayout.LayoutParams(0,-2,1f))
        val cancel=TextView(this).apply { text="✕"; textSize=20f; setTextColor(Color.WHITE); setPadding(12,4,8,4); setOnClickListener { clearReplyTarget() } }
        replyPreview.addView(cancel)
        replyPreview.visibility=android.view.View.VISIBLE
        chatInput.requestFocus()
    }

    private fun clearReplyTarget() {
        replyingTo=null
        if(::replyPreview.isInitialized) replyPreview.visibility=android.view.View.GONE
    }

    private fun toggleVoiceRecording() {
        if(voiceRecorder==null) {
            val file=File(cacheDir,"voice_"+System.currentTimeMillis()+".m4a")
            try {
                val recorder=if(Build.VERSION.SDK_INT>=31) MediaRecorder(this) else MediaRecorder()
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC); recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); recorder.setOutputFile(file.absolutePath)
                recorder.prepare(); recorder.start(); voiceRecorder=recorder; voiceFile=file
                Toast.makeText(this,"Recording… tap again to send",Toast.LENGTH_LONG).show()
            } catch(e:Exception) { try { voiceRecorder?.release() } catch (_:Exception) {}; voiceRecorder=null; Toast.makeText(this,"Recording failed",Toast.LENGTH_SHORT).show() }
        } else {
            try {
                voiceRecorder?.stop(); voiceRecorder?.release()
                val file=voiceFile; voiceRecorder=null; voiceFile=null
                if(file!=null && file.exists() && file.length() in 1..ChatTransport.MAX_PAYLOAD.toLong()) {
                    val sent=chatTransport.send(ChatTransport.VOICE,file.name,file.readBytes(),replyingTo).also { if(it) clearReplyTarget() }
                    Toast.makeText(this,if(sent) "Voice note sent" else "Chat is not connected",Toast.LENGTH_SHORT).show()
                } else Toast.makeText(this,"Voice note too large or empty",Toast.LENGTH_SHORT).show()
            } catch (_:Exception) { try { voiceRecorder?.release() } catch (_:Exception) {}; voiceRecorder=null; voiceFile=null; Toast.makeText(this,"Could not send voice note",Toast.LENGTH_SHORT).show() }
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:android.content.Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==52 && resultCode==RESULT_OK) {
            val uri=data?.data ?: return
            try {
                val bytes=contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
                if(bytes.size>ChatTransport.MAX_PAYLOAD) { Toast.makeText(this,"Photo exceeds 4 MB",Toast.LENGTH_LONG).show(); return }
                val sent=chatTransport.send(ChatTransport.IMAGE,"photo.jpg",bytes,replyingTo).also { if(it) clearReplyTarget() }
                Toast.makeText(this,if(sent) "Photo sent" else "Chat is not connected",Toast.LENGTH_SHORT).show()
            } catch (_:Exception) { Toast.makeText(this,"Photo could not be read",Toast.LENGTH_SHORT).show() }
        }
    }

    private fun displayMemberName(original: String): String =
        memberNicknames[original]?.takeIf { it.isNotBlank() } ?: original

    private fun editMemberNickname(original: String) {
        val input = EditText(this).apply {
            setSingleLine(true)
            hint = "এই সদস্যের জন্য নিকনেইম"
            setText(memberNicknames[original].orEmpty())
            setSelection(text.length)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("নিকনেইম পরিবর্তন")
            .setMessage("এই নামটি শুধু তোমার ফোনে দেখা যাবে।")
            .setView(input)
            .setPositiveButton("SAVE") { _, _ ->
                val value = input.text.toString().trim().take(24)
                if (value.isBlank()) memberNicknames.remove(original) else memberNicknames[original] = value
                nicknamePrefs.edit().putString(original, value).apply()
                Toast.makeText(this, "Nickname saved on this phone", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("REMOVE") { _, _ ->
                memberNicknames.remove(original)
                nicknamePrefs.edit().remove(original).apply()
                Toast.makeText(this, "Nickname removed", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }
    private fun Int.toDp(): Int = (this * resources.displayMetrics.density).toInt()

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
        val item = actionButton("${room.roomName}  ·  TAP TO JOIN")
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
        val code = ""
        val displayNameIsPublic = getSharedPreferences("channel_settings", MODE_PRIVATE).getBoolean("display_name_public", true)
        val networkDisplayName = if (displayNameIsPublic) nameInput.text.toString().trim().ifBlank { "Guest" } else "Private member"
        pendingChatHostIp = ip
        chatSessionStarted = false
        chatTransport.stop()
        node.joinHost(ip, port, networkDisplayName, code)
        status.text = "Joining open channel…"
    }

    private fun syncChatWithChannel() {
        if (!node.isReady() || chatSessionStarted || node.isMeshOnly()) return
        if (hostingRoom || node.isHostingRoom()) {
            chatSessionStarted = true
            chatTransport.updateMembers(listOf("Host"))
            chatTransport.startHost("Host")
        } else {
            val host = pendingChatHostIp
            if (host.isBlank()) return
            chatSessionStarted = true
            chatTransport.connect(host, node.currentDisplayName())
        }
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
        setPadding(0, 16, 0, 7)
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

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            val card = expandedHowCard
            if (card != null) {
                val rect = android.graphics.Rect()
                card.getGlobalVisibleRect(rect)
                val x = event.rawX.toInt()
                val y = event.rawY.toInt()
                if (!rect.contains(x, y)) {
                    expandedHowBody?.visibility = android.view.View.GONE
                    (card.findViewWithTag<TextView>("how_hint"))?.text = "How it works  ⌄"
                    expandedHowCard = null
                    expandedHowBody = null
                }
            }
        }
        return super.dispatchTouchEvent(event)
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
        try { voiceRecorder?.stop() } catch (_:Exception) {}
        try { voiceRecorder?.release() } catch (_:Exception) {}
        voiceRecorder = null
        if (::chatTransport.isInitialized) chatTransport.stop()
        if (::discovery.isInitialized) discovery.stop()
        if (::meshDiscovery.isInitialized) meshDiscovery.stop()
        super.onDestroy()
    }
}
