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
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val bg = Color.rgb(8, 14, 25)
    private val panel = Color.rgb(20, 31, 48)
    private val accent = Color.rgb(42, 211, 190)
    private lateinit var status: TextView
    private lateinit var node: LocalVoiceNode
    private var roomName = "OPEN CHANNEL"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        node = LocalVoiceNode(
            onStatus = { message -> runOnUiThread { status.text = message } },
            onVoice = { samples -> runOnUiThread { /* UI stays responsive; audio is handled by node */ } }
        )
        requestAudioPermission()
        render()
    }

    private fun render() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(bg)
        }
        val brand = TextView(this).apply {
            text = "WALKIE"
            textSize = 13f
            letterSpacing = 0.24f
            setTextColor(accent)
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(brand)

        root.addView(TextView(this).apply {
            text = "Talk without limits."
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, 12, 0, 4)
        })
        root.addView(TextView(this).apply {
            text = "LOCAL • PRIVATE • INTERNET-FREE"
            textSize = 11f
            letterSpacing = 0.12f
            setTextColor(Color.LTGRAY)
        })

        status = TextView(this).apply {
            text = "Ready · connect to the same Wi-Fi / hotspot"
            textSize = 13f
            setTextColor(accent)
            setPadding(16, 16, 16, 16)
            setBackgroundColor(panel)
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 28 })

        root.addView(sectionTitle("YOUR NETWORK"))
        val host = actionButton("START A CHANNEL  ·  HOST")
        host.setOnClickListener {
            if (hasAudioPermission()) node.startHost(roomName)
            else requestAudioPermission()
        }
        root.addView(host)

        val address = EditText(this).apply {
            hint = "Host IP address  (e.g. 192.168.43.1)"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            setPadding(16, 14, 16, 14)
            setBackgroundColor(panel)
        }
        root.addView(address, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 12 })

        val join = actionButton("JOIN CHANNEL")
        join.setOnClickListener {
            val ip = address.text.toString().trim()
            if (ip.isBlank()) {
                Toast.makeText(this, "Enter the host phone's local IP address", Toast.LENGTH_LONG).show()
            } else if (hasAudioPermission()) node.joinHost(ip)
            else requestAudioPermission()
        }
        root.addView(join)

        root.addView(sectionTitle("PUSH TO TALK"))
        val talk = Button(this).apply {
            text = "HOLD TO TRANSMIT"
            textSize = 15f
            letterSpacing = 0.08f
            setTextColor(bg)
            setBackgroundColor(accent)
            isAllCaps = false
            minHeight = 76
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        if (hasAudioPermission()) node.startTalking()
                        text = "TRANSMITTING…"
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
        root.addView(talk, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 10 })

        val stop = TextView(this).apply {
            text = "DISCONNECT"
            gravity = Gravity.CENTER
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(16, 22, 16, 12)
            setOnClickListener { node.stop(); status.text = "Disconnected" }
        }
        root.addView(stop)
        root.addView(TextView(this).apply {
            text = "Nearby devices must be on the same hotspot or Wi-Fi network. Mesh relay and Wi-Fi Direct discovery are planned for the next build."
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(0, 12, 0, 0)
        })
        setContentView(root)
    }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 11f
        letterSpacing = 0.13f
        setTextColor(Color.LTGRAY)
        setPadding(0, 24, 0, 8)
    }

    private fun actionButton(value: String) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 13f
        setTextColor(Color.WHITE)
        setBackgroundColor(panel)
        minHeight = 54
    }

    private fun hasAudioPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestAudioPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !hasAudioPermission()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41)
        }
    }

    override fun onDestroy() {
        node.stop()
        super.onDestroy()
    }
}
