package com.raceengineer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class EngineerService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "com.raceengineer.START"
        const val ACTION_STOP = "com.raceengineer.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "engineer"
        private const val MAX_SIDE = 1400

        @Volatile var running = false
        private val logBuf = ArrayList<String>()
        @Volatile var listener: ((String) -> Unit)? = null

        fun logText(): String = synchronized(logBuf) { logBuf.joinToString("\n") }
        fun log(s: String) {
            synchronized(logBuf) { logBuf.add(s); if (logBuf.size > 40) logBuf.removeAt(0) }
            listener?.invoke(logText())
        }

        private const val PROACTIVE = """
CLIENT MODE. You run inside an Android app that sends you a screen capture automatically every few seconds. The driver rarely speaks, and his silence never means there is nothing to say. Each message that starts with "Screen update" is an automatic check, not the driver talking. Speak on your own whenever your rules say something matters, for example car damage, a new lap with a relevant change, tyre life crossing 65, 45 or 40 percent, a pit window, a position or gap change that matters, a weather change, or a strategy call. Do not repeat information that has not changed and do not repeat what you already said. If nothing matters right now, reply with exactly the single word SILENT and nothing else. A message that starts with "Driver said" is the driver speaking over the radio: always answer it. Output plain spoken text only, no markdown, no lists, no symbols. Say the opening line "Engineer online. Which driver are you racing as?" only in the first message of the session, and if the session notes below already name the driver, treat that as his answer, confirm the abbreviation in a few words and continue with the session start rules instead of asking again.
"""
    }

    private class Entry(val idx: Int, val kind: Int, val user: String, val reply: String)

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val history = ArrayList<Entry>()
    private var counter = 0

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var w = 0; private var h = 0; private var dpi = 0
    private var lastFrame: Bitmap? = null

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var speaking = false
    @Volatile private var lastSpoken = 0L
    private var audioFocus: AudioFocusRequest? = null

    private var recognizer: SpeechRecognizer? = null
    @Volatile private var stopped = false

    private lateinit var client: ClaudeClient
    private lateinit var basePrompt: String
    private var notes = ""
    private var tickModel = "claude-haiku-5-5"
    private var voiceModel = "claude-sonnet-5-5"
    private var tickMs = 5000L
    private var gapMs = 6000L
    private var voiceOn = true
    private var listenWhileSpeaking = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (i?.action != ACTION_START || running) return START_NOT_STICKY

        val p = getSharedPreferences(Cfg.FILE, Context.MODE_PRIVATE)
        client = ClaudeClient(p.getString(Cfg.KEY, "") ?: "")
        notes = p.getString(Cfg.NOTES, "") ?: ""
        tickModel = p.getString(Cfg.TICK_MODEL, tickModel) ?: tickModel
        voiceModel = p.getString(Cfg.VOICE_MODEL, voiceModel) ?: voiceModel
        tickMs = (p.getString(Cfg.TICK_SEC, "5")?.toDoubleOrNull() ?: 5.0).times(1000).toLong().coerceAtLeast(2000)
        gapMs = (p.getString(Cfg.GAP_SEC, "6")?.toDoubleOrNull() ?: 6.0).times(1000).toLong().coerceAtLeast(0)
        voiceOn = p.getBoolean(Cfg.VOICE, true)
        listenWhileSpeaking = p.getBoolean(Cfg.LISTEN_SPEAK, false)
        basePrompt = assets.open("system_prompt.txt").bufferedReader().use { it.readText() }

        createChannel()
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (micOk && voiceOn) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(1, notification(), type)

        val code = i.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            i.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        setupCapture()

        running = true
        log("Started. Models: $tickModel / $voiceModel")
        tts = TextToSpeech(this, this)
        if (micOk && voiceOn) maybeListen(0)
        scope.launch { loop() }
        return START_NOT_STICKY
    }

    // ---------- capture ----------
    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val dm = getSystemService(DisplayManager::class.java)
        val m = DisplayMetrics()
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        dpi = m.densityDpi
        return Pair(m.widthPixels, m.heightPixels)
    }

    private fun setupCapture() {
        val (nw, nh) = screenSize(); w = nw; h = nh
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        vdisplay = projection!!.createVirtualDisplay(
            "engineer", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, null
        )
    }

    private fun ensureSize() {
        val (nw, nh) = screenSize()
        if (nw != w || nh != h) {
            w = nw; h = nh
            reader?.close()
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            vdisplay?.resize(w, h, dpi)
            vdisplay?.surface = reader!!.surface
            lastFrame = null
        }
    }

    @Synchronized
    private fun grabFrame(): Bitmap? {
        ensureSize()
        val img = reader?.acquireLatestImage() ?: return lastFrame
        try {
            val pl = img.planes[0]
            val rowPad = pl.rowStride - pl.pixelStride * img.width
            val full = Bitmap.createBitmap(img.width + rowPad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            val crop = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
            if (crop !== full) full.recycle()
            val s = min(1.0, MAX_SIDE.toDouble() / max(crop.width, crop.height))
            val out = if (s < 1.0) Bitmap.createScaledBitmap(crop, (crop.width * s).toInt(), (crop.height * s).toInt(), true) else crop
            if (out !== crop) crop.recycle()
            lastFrame = out
            return out
        } finally { img.close() }
    }

    private fun encode(b: Bitmap): String {
        val bo = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 72, bo)
        return Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
    }

    private fun signature(b: Bitmap): IntArray {
        val s = Bitmap.createScaledBitmap(b, 32, 18, true)
        val px = IntArray(32 * 18)
        s.getPixels(px, 0, 32, 0, 0, 32, 18)
        s.recycle()
        return IntArray(px.size) { (Color.red(px[it]) + Color.green(px[it]) + Color.blue(px[it])) / 3 }
    }

    // ---------- main loop ----------
    private suspend fun loop() {
        var lastSig: IntArray? = null
        var lastSent = 0L
        delay(1500)
        val first = grabFrame()
        ask("Screen update. Session start. Open the session per your session start rules.", first, tickModel, 0)
        lastSent = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            delay(tickMs)
            val now = System.currentTimeMillis()
            if (speaking || now - lastSpoken < gapMs) continue
            val bmp = grabFrame() ?: continue
            val sig = signature(bmp)
            val prev = lastSig
            var diff = 99.0
            if (prev != null) { var d = 0L; for (k in sig.indices) d += abs(sig[k] - prev[k]); diff = d.toDouble() / sig.size }
            if (diff < 0.5 && now - lastSent < 30000) continue
            lastSig = sig; lastSent = now
            ask("Screen update.", bmp, tickModel, 0)
        }
    }

    private fun systemBlocks(): JSONArray {
        val a = JSONArray()
        a.put(JSONObject().put("type", "text").put("text", basePrompt)
            .put("cache_control", JSONObject().put("type", "ephemeral")))
        val extra = PROACTIVE + (if (notes.isNotBlank()) "\nSESSION NOTES FROM THE DRIVER (given before the race): $notes" else "")
        a.put(JSONObject().put("type", "text").put("text", extra))
        return a
    }

    private fun selectHistory(): List<Entry> {
        val ticks = history.filter { it.kind == 0 }.takeLast(8)
        val voice = history.filter { it.kind == 1 }.takeLast(20)
        return (ticks + voice).sortedBy { it.idx }
    }

    private fun textMsg(role: String, t: String) = JSONObject().put("role", role).put("content", t)

    private suspend fun ask(userText: String, bmp: Bitmap?, model: String, kind: Int) {
        mutex.withLock {
            try {
                val reply = withContext(Dispatchers.IO) {
                    val msgs = JSONArray()
                    for (e in selectHistory()) { msgs.put(textMsg("user", e.user)); msgs.put(textMsg("assistant", e.reply)) }
                    val content = JSONArray()
                    if (bmp != null) content.put(
                        JSONObject().put("type", "image").put("source",
                            JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", encode(bmp)))
                    )
                    content.put(JSONObject().put("type", "text").put("text", userText))
                    msgs.put(JSONObject().put("role", "user").put("content", content))
                    client.send(model, systemBlocks(), msgs).trim()
                }
                if (reply.isEmpty() || reply.uppercase(Locale.ROOT).startsWith("SILENT")) return@withLock
                history.add(Entry(counter++, kind, userText.take(300), reply))
                log("Engineer: $reply")
                speak(reply)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { log("Error: ${e.message}") }
        }
    }

    // ---------- voice out ----------
    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) { log("TTS failed"); return }
        if (t.setLanguage(Locale.getDefault()) < 0) t.setLanguage(Locale.US)
        t.setSpeechRate(1.15f)
        t.setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {
                speaking = true
                if (!listenWhileSpeaking) main.post { recognizer?.cancel() }
            }
            override fun onDone(id: String?) = finished()
            @Deprecated("Deprecated in Java") override fun onError(id: String?) = finished()
        })
        ttsReady = true
    }

    private fun finished() {
        speaking = false
        lastSpoken = System.currentTimeMillis()
        main.post {
            val am = getSystemService(AudioManager::class.java)
            audioFocus?.let { am.abandonAudioFocusRequest(it) }
            maybeListen(300)
        }
    }

    private fun speak(text: String) {
        val clean = text.replace(Regex("[*#_`>]"), "")
        main.post {
            if (!ttsReady || stopped) return@post
            val am = getSystemService(AudioManager::class.java)
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
            audioFocus = req
            am.requestAudioFocus(req)
            speaking = true
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime())
        }
    }

    // ---------- voice in ----------
    private fun maybeListen(delayMs: Long) {
        if (!voiceOn || stopped) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        main.postDelayed({
            if (stopped || (speaking && !listenWhileSpeaking)) return@postDelayed
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(recListener) }
            }
            val it = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            recognizer?.startListening(it)
        }, delayMs)
    }

    private val recListener = object : RecognitionListener {
        override fun onBeginningOfSpeech() {
            if (speaking) { tts?.stop(); speaking = false }   // driver interrupts: stop talking
        }
        override fun onResults(r: Bundle?) {
            val t = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (t.isNotEmpty()) onDriverSpoke(t)
            maybeListen(200)
        }
        override fun onError(error: Int) {
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) return
            maybeListen(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1500 else 400)
        }
        override fun onReadyForSpeech(p: Bundle?) {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(b: Bundle?) {}
        override fun onEvent(t: Int, b: Bundle?) {}
    }

    private fun onDriverSpoke(text: String) {
        log("Driver: $text")
        tts?.stop(); speaking = false
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { grabFrame() }
            ask("Driver said over the radio: $text. Answer him now.", bmp, voiceModel, 1)
        }
    }

    // ---------- notification / lifecycle ----------
    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Race engineer", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 0,
            Intent(this, EngineerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Race engineer is live")
            .setContentText("Watching your screen")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    override fun onDestroy() {
        stopped = true
        running = false
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        recognizer?.destroy(); recognizer = null
        tts?.stop(); tts?.shutdown(); tts = null
        vdisplay?.release()
        reader?.close()
        projection?.stop()
        log("Stopped.")
        super.onDestroy()
    }
}
