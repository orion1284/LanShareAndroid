package com.local.lanshare

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap

data class Peer(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int,
    var lastSeen: Long
)

class MainActivity : AppCompatActivity() {

    private val udpPort = 45678
    private val httpPort = 8080
    private val magicHeader = "LANSHARE_V1"

    private val selfId = "${Build.MODEL}-${System.currentTimeMillis() % 10000}"
    private val devName = "${Build.MANUFACTURER} ${Build.MODEL}".replace("|", "-")

    private val peers = ConcurrentHashMap<String, Peer>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var multicastLock: WifiManager.MulticastLock? = null
    private var serverSocket: ServerSocket? = null

    private lateinit var statusText: TextView
    private lateinit var fileInfoText: TextView
    private lateinit var peersContainer: LinearLayout
    private val pendingUris = mutableListOf<Uri>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        acquireMulticastLock()
        buildUI()
        handleIncomingIntent(intent)

        startHttpServer()
        startUdpBroadcaster()
        startUdpListener()
        startPeerCleanup()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIncomingIntent(it) }
    }

    private fun acquireMulticastLock() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("lanshare_lock").apply {
            setReferenceCounted(true)
            acquire()
        }
    }

    private fun buildUI() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }

        val title = TextView(this).apply {
            text = "LanShare ($devName)"
            textSize = 20f
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        fileInfoText = TextView(this).apply {
            text = "Файл не выбран. Нажмите «Поделиться» в другом приложении или выберите файл ниже."
            setTextColor(Color.parseColor("#BBBBBB"))
            setPadding(0, 20, 0, 20)
        }
        root.addView(fileInfoText)

        val pickBtn = Button(this).apply {
            text = "Выбрать файл"
            setOnClickListener {
                val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                startActivityForResult(Intent.createChooser(pickIntent, "Выберите файл"), 101)
            }
        }
        root.addView(pickBtn)

        val peersHeader = TextView(this).apply {
            text = "Устройства в сети:"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 32, 0, 12)
        }
        root.addView(peersHeader)

        peersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(peersContainer)

        statusText = TextView(this).apply {
            text = "Ожидание..."
            setTextColor(Color.parseColor("#4CAF50"))
            setPadding(0, 24, 0, 0)
        }
        root.addView(statusText)

        scroll.addView(root)
        setContentView(scroll)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 101 && resultCode == RESULT_OK && data != null) {
            pendingUris.clear()
            if (data.clipData != null) {
                val count = data.clipData!!.itemCount
                for (i in 0 until count) {
                    pendingUris.add(data.clipData!!.getItemAt(i).uri)
                }
            } else if (data.data != null) {
                pendingUris.add(data.data!!)
            }
            updateFileInfoLabel()
        }
    }

    private fun handleIncomingIntent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    pendingUris.clear()
                    pendingUris.add(uri)
                    updateFileInfoLabel()
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!list.isNullOrEmpty()) {
                    pendingUris.clear()
                    pendingUris.addAll(list)
                    updateFileInfoLabel()
                }
            }
        }
    }

    private fun updateFileInfoLabel() {
        if (pendingUris.isEmpty()) {
            fileInfoText.text = "Файл не выбран."
            return
        }
        if (pendingUris.size == 1) {
            fileInfoText.text = "Готово к отправке: ${getFileName(pendingUris[0])}"
        } else {
            fileInfoText.text = "Готово к отправке файлов: ${pendingUris.size}"
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "file_${System.currentTimeMillis()}"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                val n = cursor.getString(idx)
                if (!n.isNullOrBlank()) name = n
            }
        }
        return name
    }

    private fun refreshPeersUI() {
        runOnUiThread {
            peersContainer.removeAllViews()
            if (peers.isEmpty()) {
                val empty = TextView(this).apply {
                    text = "Поиск устройств в Wi-Fi..."
                    setTextColor(Color.parseColor("#888888"))
                }
                peersContainer.addView(empty)
                return@runOnUiThread
            }

            peers.values.sortedBy { it.name }.forEach { peer ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(Color.parseColor("#1E1E1E"))
                    setPadding(24, 20, 24, 20)
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    lp.setMargins(0, 0, 0, 16)
                    layoutParams = lp
                }

                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(this).apply {
                    text = peer.name
                    textSize = 16f
                    setTextColor(Color.WHITE)
                })
                info.addView(TextView(this).apply {
                    text = "${peer.ip}:${peer.port}"
                    textSize = 12f
                    setTextColor(Color.parseColor("#AAAAAA"))
                })

                val sendBtn = Button(this).apply {
                    text = "Отправить"
                    setOnClickListener { sendFilesToPeer(peer) }
                }

                row.addView(info)
                row.addView(sendBtn)
                peersContainer.addView(row)
            }
        }
    }

    private fun sendFilesToPeer(peer: Peer) {
        if (pendingUris.isEmpty()) {
            Toast.makeText(this, "Сначала выберите файл", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            runOnUiThread {
                statusText.setTextColor(Color.parseColor("#FFA726"))
                statusText.text = "Отправка на ${peer.name}..."
            }
            try {
                for (uri in pendingUris) {
                    val fileName = getFileName(uri)
                    val encodedName = URLEncoder.encode(fileName, "UTF-8")
                    val url = URL("http://${peer.ip}:${peer.port}/api/upload")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("X-File-Name", encodedName)
                        setChunkedStreamingMode(64 * 1024)
                    }
                    contentResolver.openInputStream(uri)?.use { input ->
                        conn.outputStream.use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    val code = conn.responseCode
                    conn.disconnect()
                    if (code !in 200..299) {
                        throw IOException("HTTP код $code")
                    }
                }
                runOnUiThread {
                    statusText.setTextColor(Color.parseColor("#4CAF50"))
                    statusText.text = "Успешно отправлено на ${peer.name}!"
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.setTextColor(Color.parseColor("#EF5350"))
                    statusText.text = "Ошибка: ${e.message}"
                }
            }
        }
    }

    private fun startUdpBroadcaster() {
        scope.launch {
            val socket = DatagramSocket().apply { broadcast = true }
            val msg = "$magicHeader|$selfId|$devName|$httpPort".toByteArray(Charsets.UTF_8)
            val target = InetAddress.getByName("255.255.255.255")
            while (isActive) {
                try {
                    val packet = DatagramPacket(msg, msg.size, target, udpPort)
                    socket.send(packet)
                } catch (_: Exception) {}
                delay(2000)
            }
        }
    }

    private fun startUdpListener() {
        scope.launch {
            val socket = DatagramSocket(udpPort).apply { broadcast = true }
            val buf = ByteArray(1024)
            while (isActive) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val parts = text.split("|")
                    if (parts.size == 4 && parts[0] == magicHeader) {
                        val id = parts[1]
                        val name = parts[2]
                        val port = parts[3].toIntOrNull() ?: httpPort
                        if (id != selfId) {
                            val ip = packet.address.hostAddress ?: continue
                            peers[id] = Peer(id, name, ip, port, System.currentTimeMillis())
                            refreshPeersUI()
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun startPeerCleanup() {
        scope.launch {
            while (isActive) {
                delay(3000)
                val now = System.currentTimeMillis()
                val before = peers.size
                peers.entries.removeIf { now - it.value.lastSeen > 6000 }
                if (peers.size != before) refreshPeersUI()
            }
        }
    }

    private fun startHttpServer() {
        scope.launch {
            try {
                serverSocket = ServerSocket(httpPort)
                while (isActive) {
                    val client = serverSocket?.accept() ?: break
                    launch { handleClient(client) }
                }
            } catch (_: Exception) {}
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            val input = BufferedInputStream(sock.getInputStream())
            val firstLine = readLineAscii(input) ?: return
            if (!firstLine.startsWith("POST /api/upload")) {
                sendHttpResponse(sock.getOutputStream(), 404, "Not Found")
                return
            }

            var rawFileName = "received_${System.currentTimeMillis()}"
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                if (line.lowercase().startsWith("x-file-name:")) {
                    rawFileName = line.substringAfter(":").trim()
                }
            }

            val decodedName = try {
                URLDecoder.decode(rawFileName, "UTF-8").substringAfterLast("/").substringAfterLast("\\")
            } catch (_: Exception) {
                rawFileName
            }

            saveIncomingFile(decodedName, input)
            sendHttpResponse(sock.getOutputStream(), 200, "OK")
            runOnUiThread {
                statusText.setTextColor(Color.parseColor("#4CAF50"))
                statusText.text = "Получен файл: $decodedName (в Загрузках)"
            }
        }
    }

    private fun saveIncomingFile(fileName: String, bodyStream: InputStream) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LanShare")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out ->
            bodyStream.copyTo(out, bufferSize = 64 * 1024)
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun sendHttpResponse(out: OutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $code $body\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { multicastLock?.release() } catch (_: Exception) {}
    }
}