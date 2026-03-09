package com.audioproxy.client

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.audioproxy.client.databinding.ActivityMainBinding
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

data class DiscoveredServer(
    val name: String,
    val ip: String,
    val port: Int,
    val codec: String
) {
    override fun toString(): String = "$name ($ip:$port) [$codec]"
}

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var service: AudioStreamService? = null
    private var bound = false
    private var isStreaming = false
    private val discoveredServers = mutableListOf<DiscoveredServer>()
    private lateinit var serverAdapter: ArrayAdapter<DiscoveredServer>

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getStringExtra("type")) {
                "stats" -> {
                    val latency = intent.getFloatExtra("latency", -1f)
                    val bufferLatency = intent.getFloatExtra("bufferLatency", 0f)
                    val bufferLevel = intent.getIntExtra("bufferLevel", 0)
                    val packetsReceived = intent.getLongExtra("packetsReceived", 0)
                    val packetsLost = intent.getLongExtra("packetsLost", 0)
                    val codec = intent.getStringExtra("codec") ?: "pcm"

                    runOnUiThread {
                        binding.tvCodec.text = codec.uppercase()
                        if (latency >= 0) {
                            binding.tvLatency.text = String.format("%.0f ms", latency)
                            val color = when {
                                latency < 50 -> ContextCompat.getColor(this@MainActivity, R.color.accent_green)
                                latency < 150 -> ContextCompat.getColor(this@MainActivity, R.color.accent_yellow)
                                else -> ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                            }
                            binding.tvLatency.setTextColor(color)
                        }

                        // Simple audio level indication based on active packets
                        val level = if (packetsReceived > 0) ((packetsReceived % 100) + 30).coerceAtMost(100).toInt() else 0
                        binding.audioLevelBar.progress = level
                    }
                }
                "connected" -> runOnUiThread {
                    isStreaming = true
                    updateUI()
                    binding.tvStatus.text = "Connected — Streaming"
                }
                "disconnected" -> runOnUiThread {
                    isStreaming = false
                    updateUI()
                    binding.tvStatus.text = intent.getStringExtra("reason") ?: "Disconnected"
                }
                "error" -> runOnUiThread {
                    isStreaming = false
                    updateUI()
                    val msg = intent.getStringExtra("message") ?: "Unknown error"
                    binding.tvStatus.text = "Error: $msg"
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as AudioStreamService.LocalBinder).getService()
            bound = true
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            service = null; bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Notification permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        // Server list adapter
        serverAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, discoveredServers)
        binding.serverList.adapter = serverAdapter
        binding.serverList.setOnItemClickListener { _, _, position, _ ->
            val server = discoveredServers[position]
            binding.etServerIp.setText(server.ip)
            binding.etServerPort.setText(server.port.toString())
            // Auto-hide the list
            binding.serverListContainer.visibility = View.GONE
        }

        binding.btnScan.setOnClickListener { scanForServers() }
        binding.btnConnect.setOnClickListener { connect() }
        binding.btnDisconnect.setOnClickListener { disconnect() }

        updateUI()

        // Auto-scan on launch
        scanForServers()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, AudioStreamService::class.java), serviceConnection, 0)
        val filter = IntentFilter(AudioStreamService.STATUS_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        super.onStop()
        if (bound) { unbindService(serviceConnection); bound = false }
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
    }

    private fun scanForServers() {
        binding.btnScan.isEnabled = false
        binding.btnScan.text = "Scanning..."
        discoveredServers.clear()
        serverAdapter.notifyDataSetChanged()
        binding.serverListContainer.visibility = View.VISIBLE

        Thread {
            try {
                // Bind to discovery port to also receive server beacons
                val socket = DatagramSocket(null)
                socket.reuseAddress = true
                socket.soTimeout = 1000
                socket.broadcast = true
                socket.bind(java.net.InetSocketAddress(AudioStreamService.DISCOVERY_PORT))

                val msg = "DISCOVER".toByteArray()

                // Broadcast DISCOVER to common subnets
                val broadcastAddresses = mutableListOf<InetAddress>()
                try {
                    val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                    val dhcp = wifiManager.dhcpInfo
                    if (dhcp != null && dhcp.ipAddress != 0) {
                        val broadcast = (dhcp.ipAddress and dhcp.netmask) or dhcp.netmask.inv()
                        broadcastAddresses.add(InetAddress.getByAddress(byteArrayOf(
                            (broadcast and 0xFF).toByte(),
                            (broadcast shr 8 and 0xFF).toByte(),
                            (broadcast shr 16 and 0xFF).toByte(),
                            (broadcast shr 24 and 0xFF).toByte()
                        )))
                    }
                } catch (_: Exception) {}

                broadcastAddresses.addAll(listOf(
                    InetAddress.getByName("192.168.137.255"),
                    InetAddress.getByName("192.168.1.255"),
                    InetAddress.getByName("192.168.0.255"),
                    InetAddress.getByName("10.0.0.255"),
                    InetAddress.getByName("255.255.255.255")
                ))

                val port = AudioStreamService.DISCOVERY_PORT
                for (addr in broadcastAddresses.distinct()) {
                    try { socket.send(DatagramPacket(msg, msg.size, addr, port)) } catch (_: Exception) {}
                }

                // Listen for 4 seconds (beacons come every 3s)
                val buf = ByteArray(1024)
                val seenIps = mutableSetOf<String>()
                val deadline = System.currentTimeMillis() + 4000

                while (System.currentTimeMillis() < deadline) {
                    try {
                        val response = DatagramPacket(buf, buf.size)
                        socket.receive(response)
                        var jsonStr = String(response.data, response.offset, response.length)

                        // Handle both direct replies and BEACON messages
                        if (jsonStr.startsWith("BEACON ")) {
                            jsonStr = jsonStr.removePrefix("BEACON ")
                        }
                        if (!jsonStr.startsWith("{")) continue

                        val obj = JSONObject(jsonStr)
                        val ip = response.address.hostAddress ?: continue
                        if (ip in seenIps) continue
                        seenIps.add(ip)

                        val server = DiscoveredServer(
                            name = obj.optString("name", "Unknown"),
                            ip = ip,
                            port = obj.optInt("port", 19981),
                            codec = obj.optString("codec", "pcm")
                        )
                        runOnUiThread {
                            discoveredServers.add(server)
                            serverAdapter.notifyDataSetChanged()
                        }

                        // Re-send DISCOVER to trigger more replies
                        for (addr in broadcastAddresses.distinct()) {
                            try { socket.send(DatagramPacket(msg, msg.size, addr, port)) } catch (_: Exception) {}
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Re-send DISCOVER on each timeout
                        for (addr in broadcastAddresses.distinct()) {
                            try { socket.send(DatagramPacket(msg, msg.size, addr, port)) } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {}
                }
                socket.close()
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Scan failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }

            runOnUiThread {
                binding.btnScan.isEnabled = true
                binding.btnScan.text = "🔍 Scan LAN"
                if (discoveredServers.isEmpty()) {
                    Toast.makeText(this, "No servers found. Enter IP manually.", Toast.LENGTH_SHORT).show()
                    binding.serverListContainer.visibility = View.GONE
                }
            }
        }.start()
    }

    private fun connect() {
        val host = binding.etServerIp.text.toString().trim()
        if (host.isEmpty()) {
            Toast.makeText(this, "Please enter the server IP address", Toast.LENGTH_SHORT).show()
            return
        }
        val portStr = binding.etServerPort.text.toString().trim()
        val port = if (portStr.isEmpty()) 19981 else portStr.toIntOrNull() ?: 19981

        binding.tvStatus.text = "Connecting..."
        binding.btnConnect.isEnabled = false
        binding.statusDot.setBackgroundResource(R.drawable.dot_red)

        val intent = Intent(this, AudioStreamService::class.java).apply {
            putExtra("host", host); putExtra("port", port)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else { startService(intent) }
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun disconnect() {
        service?.disconnect()
        isStreaming = false
        updateUI()
    }

    private fun updateUI() {
        if (isStreaming) {
            binding.btnConnect.visibility = View.GONE
            binding.btnDisconnect.visibility = View.VISIBLE
            binding.etServerIp.isEnabled = false
            binding.etServerPort.isEnabled = false
            binding.btnScan.visibility = View.GONE
            binding.serverListContainer.visibility = View.GONE
            binding.statsContainer.visibility = View.VISIBLE
            binding.statusDot.setBackgroundResource(R.drawable.dot_green)
        } else {
            binding.btnConnect.visibility = View.VISIBLE
            binding.btnConnect.isEnabled = true
            binding.btnDisconnect.visibility = View.GONE
            binding.etServerIp.isEnabled = true
            binding.etServerPort.isEnabled = true
            binding.btnScan.visibility = View.VISIBLE
            binding.statsContainer.visibility = View.GONE
            binding.statusDot.setBackgroundResource(R.drawable.dot_red)
            binding.tvStatus.text = "Not connected"
        }
    }
}
