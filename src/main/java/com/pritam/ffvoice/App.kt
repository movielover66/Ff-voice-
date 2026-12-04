package com.pritam.ffvoice

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs

// ---------------- VoiceStore ----------------
class VoiceStore(ctx: Context) {
    private val app = ctx.applicationContext
    private val p = app.getSharedPreferences("ffvoice", Context.MODE_PRIVATE)

    var keys: List<String>
        get() = (p.getString("keys", "") ?: "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        set(v) { p.edit().putString("keys", v.joinToString("\n")).apply() }

    var keyIndex: Int
        get() = p.getInt("keyIndex", 0)
        set(v) { p.edit().putInt("keyIndex", v).apply() }

    var voice: String
        get() = p.getString("voice", "Kore") ?: "Kore"
        set(v) { p.edit().putString("voice", v).apply() }

    var model: String
        get() = p.getString("model", "gemini-3.8-flash-tts") ?: "gemini-3.8-flash-tts"
        set(v) { p.edit().putString("model", v).apply() }

    var style: String
        get() = p.getString("style", "") ?: ""
        set(v) { p.edit().putString("style", v).apply() }

    var trim: Float
        get() = p.getFloat("trim", 0.2f)
        set(v) { p.edit().putFloat("trim", v).apply() }

    var cards: List<String>
        get() {
            val a = JSONArray(p.getString("cards", "[]"))
            return List(a.length()) { a.getString(it) }
        }
        set(v) { p.edit().putString("cards", JSONArray(v).toString()).apply() }

    fun cacheFile(text: String): File {
        val raw = "$model|$voice|$style|$text"
        val h = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
        val dir = File(app.cacheDir, "tts").apply { mkdirs() }
        return File(dir, "$h.pcm")
    }
}

// ---------------- Gemini TTS (key rotation) ----------------
object GeminiTts {
    private class RetryKey(msg: String) : Exception(msg)

    fun synth(store: VoiceStore, text: String): ByteArray {
        val keys = store.keys
        if (keys.isEmpty()) throw Exception("Gemini key nai. App-e key add koro.")
        val prompt = if (store.style.isBlank()) text else "${store.style}: $text"
        val start = store.keyIndex % keys.size
        var last = "Unknown error"
        for (i in keys.indices) {
            val idx = (start + i) % keys.size
            try {
                val pcm = call(keys[idx], store.model, store.voice, prompt)
                store.keyIndex = idx
                return pcm
            } catch (e: RetryKey) {
                last = "Key ${idx + 1}: ${e.message}"
            }
        }
        throw Exception("Shob key fail. $last")
    }

    private fun call(key: String, model: String, voice: String, prompt: String): ByteArray {
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().put("voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice))))
            })
        }
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val c = url.openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("x-goog-api-key", key)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 200) {
                val resp = JSONObject(c.inputStream.bufferedReader().readText())
                val parts = resp.optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")
                val data = parts?.optJSONObject(0)?.optJSONObject("inlineData")?.optString("data")
                if (data.isNullOrEmpty()) throw RetryKey("audio ashe nai")
                return Base64.decode(data, Base64.DEFAULT)
            }
            val err = (c.errorStream ?: c.inputStream).bufferedReader().readText().take(200)
            if (code == 429 || code == 403 || code == 401 || code >= 500) throw RetryKey("HTTP $code")
            throw Exception("HTTP $code: $err")
        } catch (e: java.io.IOException) {
            throw RetryKey("network: ${e.message}")
        } finally {
            c.disconnect()
        }
    }
}

// ---------------- Player (speaker, junk-burst + tail trim v4) ----------------
object Player {
    @Volatile private var track: AudioTrack? = null
    private const val RATE = 24000
    private const val TAIL_MS = 60        // kotha-r por koto ms rakhbe
    private const val FADE_OUT_MS = 100
    private const val SILENCE_MS = 60     // shesh-e nissobdho

    /**
     * 1) shesh-e jodi gap-er por choto, jore (kotha-r cheye beshi loud) "junk burst" thake, seta kete dey
     * 2) tarpor shesh-er halka noise ratio diye kete, fade-out + nissobdho jure dey
     */
    private fun clean(raw: ByteArray, ratio: Float): Pair<ByteArray, Float> {
        val s = ShortArray(raw.size / 2)
        ByteBuffer.wrap(raw, 0, s.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
        val frame = RATE * 20 / 1000
        val nf = s.size / frame
        if (nf < 2) return Pair(ByteArray(0), 0f)
        val rms = DoubleArray(nf) { fr ->
            var sum = 0.0
            for (i in fr * frame until (fr + 1) * frame) { val v = s[i].toDouble(); sum += v * v }
            Math.sqrt(sum / frame)
        }

        // ---- step 1: trailing junk burst remove ----
        val segs = ArrayList<IntArray>()
        var fi = 0
        while (fi < nf) {
            if (rms[fi] > 150) {
                var e = fi
                var g = fi
                while (g < nf && g - e <= 6) { if (rms[g] > 150) e = g; g++ }
                segs.add(intArrayOf(fi, e))
                fi = e + 1
            } else fi++
        }
        var endF = nf - 1
        while (segs.size >= 2) {
            val last = segs[segs.size - 1]
            val prevVals = ArrayList<Double>()
            for (k in 0 until segs.size - 1) for (q in segs[k][0]..segs[k][1]) if (rms[q] > 150) prevVals.add(rms[q])
            prevVals.sort()
            val base = prevVals[prevVals.size / 2]
            var mx = 0.0
            for (q in last[0]..last[1]) mx = maxOf(mx, rms[q])
            val durMs = (last[1] - last[0] + 1) * 20
            if (durMs <= 600 && mx > 1.3 * base) {
                segs.removeAt(segs.size - 1)
                endF = segs[segs.size - 1][1]
            } else break
        }

        // ---- step 2: relative tail trim ----
        val upto = endF + 1
        val speech = rms.copyOfRange(0, upto).sortedArray()[(upto * 0.9).toInt().coerceAtMost(upto - 1)]
        val thr = speech * ratio
        var lastF = endF
        while (lastF > 0 && rms[lastF] < thr) lastF--
        val n = minOf(s.size, (lastF + 1) * frame + RATE * TAIL_MS / 1000)
        val fadeIn = minOf(n, RATE * 10 / 1000)
        val fadeOut = minOf(n, RATE * FADE_OUT_MS / 1000)
        for (i in 0 until fadeIn) s[i] = (s[i] * i / fadeIn).toShort()
        for (i in 0 until fadeOut) s[n - 1 - i] = (s[n - 1 - i] * i / fadeOut).toShort()
        val total = n + RATE * SILENCE_MS / 1000
        val out = ByteArray(total * 2)   // shesh-er extra ongsho nissobdho (zero)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(s, 0, n)
        return Pair(out, (s.size - n).toFloat() / RATE)
    }

    /** returns koto second kata hoyeche */
    @Synchronized
    fun play(raw: ByteArray, ratio: Float): Float {
        stop()
        val (pcm, trimmed) = clean(raw, ratio)
        if (pcm.isEmpty()) return 0f
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(pcm.size)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        t.write(pcm, 0, pcm.size)
        t.setNotificationMarkerPosition(pcm.size / 2)
        t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(a: AudioTrack?) { if (track === a) stop() }
            override fun onPeriodicNotification(a: AudioTrack?) {}
        }, Handler(Looper.getMainLooper()))
        t.play()
        track = t
        return trimmed
    }

    @Synchronized
    fun stop() {
        track?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        track = null
    }
}

// ---------------- Speaker (cache -> Gemini -> play) ----------------
object Speaker {
    private val main = Handler(Looper.getMainLooper())

    fun say(ctx: Context, text: String) {
        val app = ctx.applicationContext
        Thread {
            try {
                val s = VoiceStore(app)
                val f = s.cacheFile(text)
                val pcm = if (f.exists()) f.readBytes()
                else GeminiTts.synth(s, text).also { f.writeBytes(it) }
                val trimmed = Player.play(pcm, s.trim)
                main.post {
                    Toast.makeText(app, "kata: ${"%.1f".format(trimmed)}s", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                main.post { Toast.makeText(app, e.message ?: "Error", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
}

// ---------------- Main screen ----------------
class MainActivity : Activity() {
    private lateinit var store: VoiceStore
    private lateinit var cardsBox: LinearLayout
    private lateinit var keysEt: EditText
    private lateinit var styleEt: EditText
    private lateinit var modelEt: EditText
    private lateinit var trimEt: EditText
    private lateinit var voiceSp: Spinner
    private val voices = listOf(
        "Kore", "Aoede", "Leda", "Zephyr", "Callirrhoe", "Autonoe", "Despina",
        "Erinome", "Laomedeia", "Achernar", "Gacrux", "Pulcherrima", "Vindemiatrix", "Sulafat"
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        store = VoiceStore(this)
        if (Build.VERSION.SDK_INT >= 33)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        fun label(t: String) = root.addView(TextView(this).apply {
            text = t; textSize = 15f; setPadding(0, dp(14), 0, dp(4))
        })
        fun button(t: String, f: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; setOnClickListener { f() }
        }

        label("Gemini API keys (ek line-e ekta)")
        keysEt = EditText(this).apply {
            setText(store.keys.joinToString("\n")); minLines = 3; gravity = Gravity.TOP
            hint = "AIza..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        root.addView(keysEt)

        label("Female voice")
        voiceSp = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, voices)
            setSelection(voices.indexOf(store.voice).coerceAtLeast(0))
        }
        root.addView(voiceSp)

        label("Style (optional), e.g. Say sweetly in a soft female voice")
        styleEt = EditText(this).apply { setText(store.style); setSingleLine() }
        root.addView(styleEt)

        label("Model")
        modelEt = EditText(this).apply { setText(store.model); setSingleLine() }
        root.addView(modelEt)

        label("Trim level: noise ashle barao (0.3, 0.4), kotha kete gele komao (0.1)")
        trimEt = EditText(this).apply {
            setText(store.trim.toString()); setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        root.addView(trimEt)

        root.addView(button("Save settings") { saveSettings(); toast("Saved") })

        label("Test / new line")
        val testEt = EditText(this).apply { hint = "Ki bolbe..." }
        root.addView(testEt)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(button("Play") {
            val t = testEt.text.toString().trim()
            if (t.isNotEmpty()) { saveSettings(); Speaker.say(this, t) }
        }, lp)
        row.addView(button("Save card") {
            val t = testEt.text.toString().trim()
            if (t.isNotEmpty() && t !in store.cards) {
                saveSettings()
                store.cards = store.cards + t
                Speaker.say(this, t)
                refreshCards()
            }
        }, lp)
        row.addView(button("Stop") { Player.stop() }, lp)
        root.addView(row)

        label("Sound cards (tap = play)")
        cardsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(cardsBox)
        refreshCards()

        label("Overlay (game-er upor)")
        root.addView(button("1. Overlay permission dao") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        root.addView(button("2. Overlay chalu koro") {
            if (!Settings.canDrawOverlays(this)) toast("Age permission dao")
            else { saveSettings(); startForegroundService(Intent(this, OverlayService::class.java)) }
        })
        root.addView(button("3. Overlay bondho koro") { stopService(Intent(this, OverlayService::class.java)) })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun saveSettings() {
        store.keys = keysEt.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
        store.voice = voiceSp.selectedItem as String
        store.style = styleEt.text.toString().trim()
        store.model = modelEt.text.toString().trim().ifEmpty { "gemini-3.8-flash-tts" }
        store.trim = (trimEt.text.toString().toFloatOrNull() ?: 0.2f).coerceIn(0.02f, 0.9f)
    }

    private fun refreshCards() {
        cardsBox.removeAllViews()
        store.cards.forEachIndexed { i, t ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            r.addView(Button(this).apply {
                text = t; isAllCaps = false
                setOnClickListener { Speaker.say(this@MainActivity, t) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(Button(this).apply {
                text = "X"
                setOnClickListener {
                    store.cards = store.cards.filterIndexed { j, _ -> j != i }
                    refreshCards()
                }
            })
            cardsBox.addView(r)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

// ---------------- Floating overlay ----------------
class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var panel: View? = null

    override fun onBind(i: Intent?): IBinder? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun params(w: Int, h: Int, focusable: Boolean) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        if (focusable) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ov", "Overlay", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "ov")
            .setContentTitle("FF Voice chalu ache")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, n)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        showBubble()
    }

    private fun showBubble() {
        val p = params(dp(52), dp(52), false).apply { x = dp(8); y = dp(200) }
        val v = TextView(this).apply {
            text = "\uD83C\uDF99"; textSize = 22f; gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xCC6A1B9A.toInt())
            }
        }
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = p.x; sy = p.y; dx = e.rawX; dy = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val mx = (e.rawX - dx).toInt(); val my = (e.rawY - dy).toInt()
                    if (abs(mx) > 10 || abs(my) > 10) moved = true
                    p.x = sx + mx; p.y = sy + my
                    wm.updateViewLayout(v, p)
                }
                MotionEvent.ACTION_UP -> if (!moved) togglePanel()
            }
            true
        }
        wm.addView(v, p)
        bubble = v
    }

    private fun togglePanel() {
        val cur = panel
        if (cur != null) { wm.removeView(cur); panel = null } else showPanel()
    }

    private fun showPanel() {
        val store = VoiceStore(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0xEE222222.toInt())
        }
        val et = EditText(this).apply {
            hint = "Ki bolbe..."; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
        }
        box.addView(et)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Send"
            setOnClickListener {
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) Speaker.say(this@OverlayService, t)
            }
        }, lp)
        row.addView(Button(this).apply { text = "Stop"; setOnClickListener { Player.stop() } }, lp)
        row.addView(Button(this).apply { text = "Close"; setOnClickListener { togglePanel() } }, lp)
        box.addView(row)

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        store.cards.forEach { t ->
            list.addView(Button(this).apply {
                text = t; isAllCaps = false
                setOnClickListener { Speaker.say(this@OverlayService, t) }
            })
        }
        box.addView(ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)))

        val p = params(dp(300), WindowManager.LayoutParams.WRAP_CONTENT, true).apply {
            x = dp(8); y = dp(80)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        wm.addView(box, p)
        panel = box
    }

    override fun onDestroy() {
        bubble?.let { wm.removeView(it) }
        panel?.let { wm.removeView(it) }
        Player.stop()
        super.onDestroy()
    }
}
