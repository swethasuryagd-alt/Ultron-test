package com.ultron.companion

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Local HMAC-authenticated companion service for Phone 2 & Phone 3.
 * - Binds to loopback 127.0.0.1 (for adb forward tcp:8765 tcp:8765) so random devices on Wi-Fi cannot hit it.
 * - Requires valid X-Ultron-Timestamp (within 120s) + HMAC-SHA256 signature matching owner's pairing token.
 * - Strictly allow-lists actions; NO arbitrary shell execution.
 * - NEVER records or sends call audio.
 */
class CompanionServerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var muted = false

    @Volatile
    private var pairingToken = ""

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("en", "IN")
                tts?.setPitch(0.88f)
                tts?.setSpeechRate(0.96f)
            }
        }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        pairingToken = intent?.getStringExtra("token").orEmpty()
        val port = intent?.getIntExtra("port", 8765) ?: 8765

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle("Ultron Companion Active")
            .setContentText("Paired loopback listener on port $port")
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        startServer(port)
        return START_STICKY
    }

    private fun startServer(port: Int) {
        scope.launch {
            try {
                serverSocket?.close()
                // Bind to loopback only for security (reach via adb forward tcp:8765 tcp:8765)
                val ss = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch { handleClient(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                if (!requestLine.startsWith("POST /command")) {
                    writeResponse(s, 404, "Not found")
                    return
                }
                val headers = HashMap<String, String>()
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                        val v = line.substring(idx + 1).trim()
                        headers[k] = v
                        if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                    }
                }
                val buf = CharArray(contentLength.coerceIn(0, 8192))
                var readTotal = 0
                while (readTotal < buf.size) {
                    val n = reader.read(buf, readTotal, buf.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                val body = String(buf, 0, readTotal)

                val ts = headers["x-ultron-timestamp"]?.toLongOrNull() ?: 0L
                val sig = headers["x-ultron-signature"].orEmpty()
                val nowSec = System.currentTimeMillis() / 1000L
                if (pairingToken.isBlank() || abs(nowSec - ts) > 120L || !verifyHmac(pairingToken, body, sig)) {
                    writeResponse(s, 401, "Unauthorized companion request")
                    return
                }

                val json = JSONObject(body)
                val action = json.optString("action")
                val text = json.optString("text")
                val (code, msg) = executeAction(action, text)
                writeResponse(s, code, msg)
            } catch (_: Exception) {
                try {
                    writeResponse(s, 400, "Malformed request")
                } catch (_: Exception) {
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun executeAction(action: String, text: String): Pair<Int, String> {
        return when (action) {
            "ping", "status" -> 200 to "Companion online and paired."
            "mute" -> {
                muted = true
                tts?.stop()
                200 to "Companion speech muted."
            }
            "unmute" -> {
                muted = false
                200 to "Companion speech unmuted."
            }
            "speak" -> {
                if (!muted && text.isNotBlank()) {
                    tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "relay_${System.currentTimeMillis()}")
                }
                200 to "Spoke owner text."
            }
            "attend_call" -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    return 403 to "ANSWER_PHONE_CALLS permission missing on companion phone."
                }
                try {
                    val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    tm.acceptRingingCall()
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    am.isSpeakerphoneOn = true
                    if (!muted) {
                        tts?.speak(
                            "This is Surya's assistant. Surya is busy at the moment. Please call later.",
                            TextToSpeech.QUEUE_FLUSH,
                            null,
                            "busy_greet"
                        )
                    }
                    200 to "Call answered on companion phone."
                } catch (e: Exception) {
                    500 to "Phone did not allow answering call: ${e.message}"
                }
            }
            "end_call" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return 400 to "Requires Android 9+."
                try {
                    val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    val ok = tm.endCall()
                    200 to if (ok) "Call ended on companion phone." else "No active call to end."
                } catch (e: Exception) {
                    500 to "Could not end call: ${e.message}"
                }
            }
            "volume_up", "volume_down" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val dir = if (action == "volume_up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                val before = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                val after = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                200 to if (after != before) "Volume changed to $after." else "Volume already at limit ($after)."
            }
            "screen_wake" -> {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "ultron_companion:wake"
                )
                wl.acquire(2000L)
                wl.release()
                200 to "Screen woken (stopping at lock screen)."
            }
            "screen_sleep" -> {
                501 to "Remote screen sleep requires Shizuku on the companion phone or pressing the power button."
            }
            else -> 403 to "Action not allowed."
        }
    }

    private fun verifyHmac(secret: String, payload: String, providedHex: String): Boolean {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return constantTimeEquals(expected, providedHex.lowercase(Locale.ROOT))
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun writeResponse(s: Socket, code: Int, message: String) {
        val json = JSONObject().put("message", message).toString()
        val bytes = json.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $code $status\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Ultron Companion", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        scope.cancel()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "ultron_companion_channel"
        private const val NOTIF_ID = 8001

        @Volatile
        var isRunning = false
    }
}
