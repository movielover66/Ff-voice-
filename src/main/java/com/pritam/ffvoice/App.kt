package com.pritam.ffvoice

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

// =====================================================================
//  DATA
// =====================================================================
data class Snd(val name: String, val file: String)

object Voices {
    val female = listOf(
        "Kore", "Aoede", "Leda", "Zephyr", "Callirrhoe", "Autonoe", "Despina",
        "Erinome", "Laomedeia", "Achernar", "Gacrux", "Pulcherrima", "Vindemiatrix", "Sulafat"
    )
    val male = listOf(
        "Charon", "Puck", "Fenrir", "Orus", "Enceladus", "Iapetus", "Umbriel", "Algenib",
        "Algieba", "Alnilam", "Achird", "Schedar", "Rasalgethi", "Sadachbia", "Sadaltager", "Zubenelgenubi"
    )
}

class VoiceStore(ctx: Context) {
    private val app = ctx.applicationContext
    private val p = app.getSharedPreferences("ffvoice", Context.MODE_PRIVATE)

    var keys: List<String>
        get() = (p.getString("keys", "") ?: "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        set(v) { p.edit().putString("keys", v.joinToString("\n")).apply() }

    var keyIndex: Int
        get() = p.getInt("keyIndex", 0)
        set(v) { p.edit().putInt("keyIndex", v).apply() }

    /** "F" = female, "M" = male (overlay-te toggle kore) */
    var gender: String
        get() = p.getString("gender", "F") ?: "F"
        set(v) { p.edit().putString("gender", v).apply() }

    var femaleVoice: String
        get() = p.getString("femaleVoice", p.getString("voice", "Kore") ?: "Kore") ?: "Kore"
        set(v) { p.edit().putString("femaleVoice", v).apply() }

    var maleVoice: String
        get() = p.getString("maleVoice", "Charon") ?: "Charon"
        set(v) { p.edit().putString("maleVoice", v).apply() }

    val voice: String
        get() = if (gender == "M") maleVoice else femaleVoice

    var model: String
        get() = p.getString("model", "gemini-3.8-flash-tts") ?: "gemini-3.8-flash-tts"
        set(v) { p.edit().putString("model", v).apply() }

    var sttModel: String
        get() = p.getString("sttModel", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
        set(v) { p.edit().putString("sttModel", v).apply() }

    var style: String
        get() = p.getString("style", "") ?: ""
        set(v) { p.edit().putString("style", v).apply() }

    var trim: Float
        get() = p.getFloat("trim", 0.2f)
        set(v) { p.edit().putFloat("trim", v).apply() }

    var volume: Float
        get() = p.getFloat("volume", 1f)
        set(v) { p.edit().putFloat("volume", v).apply() }

    var cards: List<String>
        get() {
            val a = JSONArray(p.getString("cards", "[]"))
            return List(a.length()) { a.getString(it) }
        }
        set(v) { p.edit().putString("cards", JSONArray(v).toString()).apply() }

    var sounds: List<Snd>
        get() {
            val a = JSONArray(p.getString("sounds", "[]"))
            return List(a.length()) {
                val o = a.getJSONObject(it)
                Snd(o.getString("name"), o.getString("file"))
            }
        }
        set(v) {
            val a = JSONArray()
            v.forEach { a.put(JSONObject().put("name", it.name).put("file", it.file)) }
            p.edit().putString("sounds", a.toString()).apply()
        }

    fun soundFile(s: Snd): File = File(File(app.filesDir, "sounds").apply { mkdirs() }, s.file)

    fun cacheFile(text: String, v: String = voice): File {
        val raw = "v2|$model|$v|$style|$text"
        val h = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
        val dir = File(app.cacheDir, "tts").apply { mkdirs() }
        return File(dir, "$h.pcm")
    }
}

// =====================================================================
//  GEMINI TTS  (multi-key rotation + cooldown)
// =====================================================================
object GeminiTts {
    private class RetryKey(msg: String, val coolMs: Long) : Exception(msg)

    private val cooldown = ConcurrentHashMap<String, Long>()

    fun status(key: String): String {
        val t = cooldown["$key|tts"] ?: return "ready"
        val left = (t - System.currentTimeMillis()) / 1000
        return if (left > 0) "limit: ${left}s" else "ready"
    }

    /** key rotation: ekta key fail/limit hole porer key-te jay */
    private fun <T> rotate(store: VoiceStore, tag: String, block: (String) -> T): T {
        val keys = store.keys
        if (keys.isEmpty()) throw Exception("Gemini key nai. Settings-e key add koro.")
        val start = store.keyIndex % keys.size
        var last = "Unknown error"
        var tried = false
        for (i in keys.indices) {
            val idx = (start + i) % keys.size
            val k = keys[idx]
            val ck = "$k|$tag"
            if ((cooldown[ck] ?: 0L) > System.currentTimeMillis()) { last = "Key ${idx + 1}: cooldown"; continue }
            tried = true
            try {
                val r = block(k)
                store.keyIndex = idx
                return r
            } catch (e: RetryKey) {
                if (e.coolMs > 0) cooldown[ck] = System.currentTimeMillis() + e.coolMs
                last = "Key ${idx + 1}: ${e.message}"
            }
        }
        throw Exception(if (!tried) "Shob key limit-e. Kichukkhon por try koro." else "Shob key fail. $last")
    }

    fun synth(store: VoiceStore, text: String, voice: String = store.voice): ByteArray {
        // style ta "director's notes" hishebe jay, tai ota ar kotha-r moto bola hoy na
        val prompt = if (store.style.isBlank()) text
        else "### DIRECTOR'S NOTES\nStyle: ${store.style}\n\n### TRANSCRIPT\n$text"
        return rotate(store, "tts") { k -> callTts(k, store.model, voice, prompt) }
    }

    fun transcribe(store: VoiceStore, wav: ByteArray): String =
        rotate(store, "stt") { k -> callStt(k, store.sttModel, wav) }

    private fun post(key: String, model: String, body: JSONObject): JSONObject {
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
            if (code == 200) return JSONObject(c.inputStream.bufferedReader().readText())
            val err = (c.errorStream ?: c.inputStream).bufferedReader().readText().take(200)
            when {
                code == 429 -> throw RetryKey("HTTP 429 (limit)", 90_000)
                code == 401 || code == 403 -> throw RetryKey("HTTP $code (key thik na?)", 600_000)
                code >= 500 -> throw RetryKey("HTTP $code", 5_000)
            }
            throw Exception("HTTP $code: $err")
        } catch (e: java.io.IOException) {
            throw RetryKey("network: ${e.message}", 0)
        } finally {
            c.disconnect()
        }
    }

    private fun callTts(key: String, model: String, voice: String, prompt: String): ByteArray {
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().put("voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice))))
            })
        }
        val resp = post(key, model, body)
        val parts = resp.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
        val data = parts?.optJSONObject(0)?.optJSONObject("inlineData")?.optString("data")
        if (data.isNullOrEmpty()) throw RetryKey("audio ashe nai", 5_000)
        return Base64.decode(data, Base64.DEFAULT)
    }

    private fun callStt(key: String, model: String, wav: ByteArray): String {
        val prompt = "Transcribe this audio exactly as spoken, with correct spelling and punctuation. " +
            "Write each language in its own native script (Bengali in Bengali script, Hindi in Devanagari, English in English). " +
            "Output ONLY the transcript text, nothing else."
        val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/wav").put("data", b64))))))
        val resp = post(key, model, body)
        val parts = resp.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) for (i in 0 until parts.length()) sb.append(parts.optJSONObject(i)?.optString("text") ?: "")
        val out = sb.toString().trim().trim('"')
        if (out.isEmpty()) throw Exception("Kichu shona jay ni, abar bolo.")
        return out
    }
}

// =====================================================================
//  PLAYERS
// =====================================================================
object Player {
    @Volatile private var track: AudioTrack? = null
    private const val RATE = 24000
    private const val TAIL_MS = 60
    private const val FADE_OUT_MS = 100
    private const val SILENCE_MS = 60

    /** 1) shesh-er junk burst kete  2) shesh-er halka noise kete, fade-out + nissobdho */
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
        val out = ByteArray(total * 2)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(s, 0, n)
        return Pair(out, (s.size - n).toFloat() / RATE)
    }

    /** returns koto second kata hoyeche */
    @Synchronized
    fun play(raw: ByteArray, ratio: Float, vol: Float): Float {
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
        t.setVolume(vol.coerceIn(0f, 1f))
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

/** uploaded audio file (mp3/wav/ogg/m4a) player */
object SoundPlayer {
    @Volatile private var mp: MediaPlayer? = null

    @Synchronized
    fun play(file: File, vol: Float) {
        stop()
        val m = MediaPlayer()
        try {
            m.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            m.setDataSource(file.absolutePath)
            val v = vol.coerceIn(0f, 1f)
            m.setVolume(v, v)
            m.setOnCompletionListener { x ->
                try { x.release() } catch (_: Exception) {}
                if (mp === x) mp = null
            }
            m.prepare()
            m.start()
            mp = m
        } catch (e: Exception) {
            try { m.release() } catch (_: Exception) {}
            throw e
        }
    }

    @Synchronized
    fun stop() {
        mp?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        mp = null
    }
}

object Speaker {
    private val main = Handler(Looper.getMainLooper())

    fun say(ctx: Context, text: String, voice: String? = null) {
        val app = ctx.applicationContext
        Thread {
            try {
                val s = VoiceStore(app)
                val vv = voice ?: s.voice
                val f = s.cacheFile(text, vv)
                val pcm = if (f.exists()) f.readBytes()
                else GeminiTts.synth(s, text, vv).also { f.writeBytes(it) }
                SoundPlayer.stop()
                val trimmed = Player.play(pcm, s.trim, s.volume)
                main.post {
                    Toast.makeText(app, "kata: ${"%.1f".format(trimmed)}s", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                main.post { Toast.makeText(app, e.message ?: "Error", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    fun playSound(ctx: Context, snd: Snd) {
        val app = ctx.applicationContext
        Thread {
            try {
                val s = VoiceStore(app)
                Player.stop()
                SoundPlayer.play(s.soundFile(snd), s.volume)
            } catch (e: Exception) {
                main.post { Toast.makeText(app, "Audio bajano gelo na", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    fun stopAll() {
        Player.stop()
        SoundPlayer.stop()
    }
}

// =====================================================================
//  VOICE TYPING  (mic -> WAV -> Gemini transcribe)
// =====================================================================
object Mic {
    private const val RATE = 16000
    @Volatile private var recording = false
    @Volatile private var rec: AudioRecord? = null
    private var thread: Thread? = null
    private var buf = java.io.ByteArrayOutputStream()

    val isRecording: Boolean get() = recording

    // game mic dhorle ek source silent hoy, tai silent hole porer bar onno source try kora hoy
    private val sources = intArrayOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.CAMCORDER
    )
    @Volatile private var srcIdx = 0
    fun nextSource() { srcIdx = (srcIdx + 1) % sources.size }

    @Synchronized
    fun start(): Boolean {
        if (recording) return true
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try {
            AudioRecord(sources[srcIdx], RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192))
        } catch (e: Exception) { return false }
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
        val b = java.io.ByteArrayOutputStream()
        buf = b
        rec = r
        recording = true
        r.startRecording()
        thread = Thread {
            val tmp = ByteArray(4096)
            while (recording && b.size() < 1_920_000) {   // max ~60 second
                val n = r.read(tmp, 0, tmp.size)
                if (n > 0) b.write(tmp, 0, n) else if (n < 0) break
            }
        }.also { it.start() }
        return true
    }

    /** raw PCM 16kHz mono 16-bit */
    @Synchronized
    fun stop(): ByteArray {
        recording = false
        try { thread?.join(800) } catch (_: Exception) {}
        rec?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        rec = null
        return buf.toByteArray()
    }

    fun toWav(pcm: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + pcm.size); bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()); bb.putInt(16); bb.putShort(1); bb.putShort(1)
        bb.putInt(RATE); bb.putInt(RATE * 2); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray()); bb.putInt(pcm.size); bb.put(pcm)
        return bb.array()
    }
}

object Dictation {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var busy = false

    private fun toast(app: Context, s: String) = Toast.makeText(app, s, Toast.LENGTH_LONG).show()

    /** 1st tap = recording shuru, 2nd tap = shesh + text banano. onState: "rec" / "busy" / "idle" */
    fun toggle(ctx: Context, onState: (String) -> Unit, onText: (String) -> Unit) {
        val app = ctx.applicationContext
        if (busy) return
        if (!Mic.isRecording) {
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                toast(app, "Age app-e Bolo tab-e giye mic permission dao")
                return
            }
            if (!Mic.start()) { toast(app, "Mic chalu hoy ni (onno app mic use korche?)"); return }
            onState("rec")
            return
        }
        val pcm = Mic.stop()
        if (pcm.size < 16000) { onState("idle"); toast(app, "Onek chhoto, abar bolo"); return }
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val v = abs(((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt())
            if (v > peak) peak = v
            i += 2
        }
        if (peak < 150) {
            onState("idle")
            Mic.nextSource()
            toast(app, "Mic-e awaj ashe ni. Abar mic chap-o (onno mic mode try korbe). Na hole keyboard-er mic use koro.")
            return
        }
        busy = true
        onState("busy")
        Thread {
            try {
                val text = GeminiTts.transcribe(VoiceStore(app), Mic.toWav(pcm))
                main.post { onText(text) }
            } catch (e: Exception) {
                main.post { toast(app, e.message ?: "Error") }
            } finally {
                busy = false
                main.post { onState("idle") }
            }
        }.start()
    }
}

// =====================================================================
//  UI KIT  (dark theme, rounded cards)
// =====================================================================
object UI {
    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    val BG = Color.parseColor("#0E1015")
    val CARD = Color.parseColor("#181B22")
    val CARD2 = Color.parseColor("#252A36")
    val ACCENT = Color.parseColor("#B05CFF")
    val TEXT = Color.parseColor("#EDEFF5")
    val MUTED = Color.parseColor("#8A90A2")
    val DANGER = Color.parseColor("#FF5C6C")
    val OK = Color.parseColor("#3DDC97")
    val WARN = Color.parseColor("#FFB020")

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun bg(color: Int, radiusDp: Int, c: Context): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(c, radiusDp).toFloat()
    }

    fun ripple(base: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, null)

    fun lp(c: Context, w: Int = MATCH, h: Int = WRAP, weight: Float = 0f,
           t: Int = 0, s: Int = 0, e: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(c, s), dp(c, t), dp(c, e), dp(c, b)) }

    fun text(c: Context, s: String, size: Float = 14f, color: Int = TEXT, bold: Boolean = false) =
        TextView(c).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    fun button(c: Context, label: String, filled: Boolean = true, color: Int = ACCENT, onClick: () -> Unit) =
        TextView(c).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (filled) Color.WHITE else color)
            setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12))
            background = ripple(bg(if (filled) color else CARD2, 14, c))
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun setMic(tv: TextView, st: String) {
        val c = tv.context
        when (st) {
            "rec" -> {
                tv.text = "\u23FA  Shesh koro (sunchi...)"
                tv.setTextColor(Color.WHITE)
                tv.background = ripple(bg(DANGER, 14, c))
            }
            "busy" -> {
                tv.text = "\u2026  Likhchi"
                tv.setTextColor(MUTED)
                tv.background = ripple(bg(CARD2, 14, c))
            }
            else -> {
                tv.text = "\uD83C\uDFA4  Voice-e likho"
                tv.setTextColor(ACCENT)
                tv.background = ripple(bg(CARD2, 14, c))
            }
        }
    }

    fun chip(c: Context, label: String, selected: Boolean, onClick: () -> Unit) =
        TextView(c).apply {
            text = label
            textSize = 13f
            setTextColor(if (selected) Color.WHITE else MUTED)
            setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8))
            background = ripple(bg(if (selected) ACCENT else CARD2, 20, c))
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun iconBtn(c: Context, label: String, color: Int = TEXT, onClick: () -> Unit) =
        TextView(c).apply {
            text = label
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(color)
            background = ripple(bg(CARD2, 12, c))
            layoutParams = LinearLayout.LayoutParams(dp(c, 40), dp(c, 40)).apply { setMargins(dp(c, 6), 0, 0, 0) }
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun edit(c: Context, hint: String, multi: Boolean = false) =
        EditText(c).apply {
            this.hint = hint
            setHintTextColor(MUTED)
            setTextColor(TEXT)
            textSize = 15f
            background = bg(CARD2, 12, c)
            setPadding(dp(c, 12), dp(c, 10), dp(c, 12), dp(c, 10))
            if (multi) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 2
                gravity = Gravity.TOP
            } else setSingleLine()
        }

    fun card(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = bg(CARD, 18, c)
        setPadding(dp(c, 14), dp(c, 14), dp(c, 14), dp(c, 14))
    }

    fun row(c: Context, title: String, sub: String?, onTap: () -> Unit) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ripple(bg(CARD, 14, c))
        setPadding(dp(c, 14), dp(c, 10), dp(c, 8), dp(c, 10))
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(c, title, 14f, TEXT).apply { maxLines = 2 })
        if (sub != null) col.addView(text(c, sub, 11f, MUTED))
        addView(col, LinearLayout.LayoutParams(0, WRAP, 1f))
        isClickable = true
        setOnClickListener { onTap() }
    }

    fun seek(c: Context, progress: Int, onChange: (Int) -> Unit) = SeekBar(c).apply {
        max = 100
        this.progress = progress
        progressTintList = ColorStateList.valueOf(ACCENT)
        thumbTintList = ColorStateList.valueOf(ACCENT)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }
}

// =====================================================================
//  MAIN SCREEN
// =====================================================================
class MainActivity : Activity() {
    private lateinit var store: VoiceStore
    private lateinit var content: FrameLayout
    private val tabViews = ArrayList<TextView>()
    private var tab = 0
    private var draft = ""
    private var homeEt: EditText? = null
    private val handler = Handler(Looper.getMainLooper())

    private val femaleVoices = Voices.female
    private val maleVoices = Voices.male
    private val styles = listOf(
        "Normal" to "",
        "Casual" to "Say naturally and casually, like chatting with a friend",
        "Sweet" to "Say sweetly in a soft voice",
        "Hashi" to "Say with a soft laugh",
        "Fisfis" to "Whisper softly",
        "Raag" to "Say angrily"
    )

    private fun dp(v: Int) = UI.dp(this, v)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        store = VoiceStore(this)
        actionBar?.hide()
        window.statusBarColor = UI.BG
        window.navigationBarColor = UI.BG
        window.decorView.systemUiVisibility =
            window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        if (Build.VERSION.SDK_INT >= 33)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UI.BG)
            fitsSystemWindows = true
        }
        content = FrameLayout(this)
        root.addView(content, UI.lp(this, h = 0, weight = 1f))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UI.CARD)
            setPadding(0, dp(6), 0, dp(6))
        }
        listOf("\uD83C\uDF99  Bolo", "\uD83C\uDFB5  Sounds", "\u2699  Settings").forEachIndexed { i, label ->
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(12), 0, dp(12))
                setOnClickListener { showTab(i) }
            }
            tabViews.add(tv)
            bar.addView(tv, UI.lp(this, w = 0, weight = 1f))
        }
        root.addView(bar, UI.lp(this))
        setContentView(root)
        showTab(0)
    }

    override fun onResume() {
        super.onResume()
        if (::content.isInitialized && tab == 0) showTab(0)
    }

    private fun showTab(i: Int) {
        homeEt?.let { draft = it.text.toString() }
        homeEt = null
        tab = i
        for (k in tabViews.indices) tabViews[k].setTextColor(if (k == i) UI.ACCENT else UI.MUTED)
        content.removeAllViews()
        content.addView(when (i) { 0 -> homeTab(); 1 -> soundsTab(); else -> settingsTab() })
    }

    private fun page(block: LinearLayout.() -> Unit): ScrollView {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(24))
        }
        col.block()
        return ScrollView(this).apply { addView(col) }
    }

    // ---------------- TAB 1: BOLO ----------------
    private fun homeTab(): View {
        val c = this
        return page {
            addView(UI.text(c, "FF Voice", 26f, UI.TEXT, true))
            addView(UI.text(c, "${store.voice}  \u2022  ${store.keys.size} key", 13f, UI.MUTED), UI.lp(c, t = 2))

            // overlay card
            val oc = UI.card(c)
            oc.addView(UI.text(c, "Game overlay", 16f, UI.TEXT, true))
            oc.addView(UI.text(c, "Game-er upor floating mic bubble. Tap kore bolo, card ba sound chalo.", 12f, UI.MUTED), UI.lp(c, t = 4))
            val label = when {
                !Settings.canDrawOverlays(c) -> "Permission dao"
                OverlayService.running -> "Bondho koro"
                else -> "Chalu koro"
            }
            oc.addView(
                UI.button(c, label, !OverlayService.running, if (OverlayService.running) UI.DANGER else UI.ACCENT) { toggleOverlay() },
                UI.lp(c, t = 12)
            )
            addView(oc, UI.lp(c, t = 16))

            // speak card
            val sc = UI.card(c)
            sc.addView(UI.text(c, "Ki bolbe?", 16f, UI.TEXT, true))
            val et = UI.edit(c, "Ekhane likho...", true)
            et.setText(draft)
            homeEt = et
            sc.addView(et, UI.lp(c, t = 10))

            var micRef: TextView? = null
            val mic = UI.button(c, "\uD83C\uDFA4  Voice-e likho", false) {
                if (c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    c.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
                } else {
                    Dictation.toggle(c, { st -> micRef?.let { UI.setMic(it, st) } },
                        { t -> et.setText(t); et.setSelection(et.text.length) })
                }
            }
            micRef = mic
            UI.setMic(mic, if (Mic.isRecording) "rec" else if (Dictation.busy) "busy" else "idle")
            sc.addView(mic, UI.lp(c, t = 10))

            val gr = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
            gr.addView(UI.chip(c, "\uD83D\uDC69 Female", store.gender == "F") { store.gender = "F"; showTab(0) }, UI.lp(c, w = UI.WRAP, e = 6))
            gr.addView(UI.chip(c, "\uD83D\uDC68 Male", store.gender == "M") { store.gender = "M"; showTab(0) }, UI.lp(c, w = UI.WRAP))
            sc.addView(gr, UI.lp(c, t = 10))

            val hs = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false }
            val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
            styles.forEach { (name, preset) ->
                chips.addView(UI.chip(c, name, store.style == preset) {
                    store.style = preset
                    showTab(0)
                }, UI.lp(c, w = UI.WRAP, e = 6))
            }
            hs.addView(chips)
            sc.addView(hs, UI.lp(c, t = 10))

            val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
            r.addView(UI.button(c, "\u25B6  Play") {
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) Speaker.say(c, t)
            }, UI.lp(c, w = 0, weight = 1f, e = 6))
            r.addView(UI.button(c, "\uFF0B Card", false) {
                val t = et.text.toString().trim()
                if (t.isNotEmpty() && t !in store.cards) {
                    store.cards = store.cards + t
                    Speaker.say(c, t)
                    showTab(0)
                }
            }, UI.lp(c, w = 0, weight = 1f, e = 6))
            r.addView(UI.button(c, "\u25A0", false, UI.DANGER) { Speaker.stopAll() }, UI.lp(c, w = UI.WRAP))
            sc.addView(r, UI.lp(c, t = 12))
            addView(sc, UI.lp(c, t = 14))

            // cards
            addView(UI.text(c, "Sound cards", 16f, UI.TEXT, true), UI.lp(c, t = 22))
            addView(UI.text(c, "Tap = bajbe. Ekbar bananor por cache hoy, tai API-r request lage na.", 11f, UI.MUTED), UI.lp(c, t = 2, b = 4))
            if (store.cards.isEmpty()) {
                addView(UI.text(c, "Kono card nai. Upore likhe \"\uFF0B Card\" chapo.", 13f, UI.MUTED), UI.lp(c, t = 10))
            }
            store.cards.forEachIndexed { i, t ->
                val rw = UI.row(c, t, null) { Speaker.say(c, t) }
                rw.addView(UI.iconBtn(c, "\u25B6", UI.ACCENT) { Speaker.say(c, t) })
                rw.addView(UI.iconBtn(c, "\u2715", UI.DANGER) {
                    store.cards = store.cards.filterIndexed { j, _ -> j != i }
                    showTab(0)
                })
                addView(rw, UI.lp(c, t = 8))
            }
        }
    }

    private fun toggleOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (OverlayService.running) stopService(Intent(this, OverlayService::class.java))
        else startForegroundService(Intent(this, OverlayService::class.java))
        handler.postDelayed({ if (tab == 0) showTab(0) }, 700)
    }

    // ---------------- TAB 2: SOUNDS ----------------
    private fun soundsTab(): View {
        val c = this
        return page {
            addView(UI.text(c, "Sounds", 26f, UI.TEXT, true))
            addView(UI.text(c, "Phone theke audio upload koro (mp3, wav, ogg, m4a). List-e ashbe, tap kore bajao.", 12f, UI.MUTED), UI.lp(c, t = 2))
            addView(UI.button(c, "\uFF0B  Audio upload koro") { pickAudio() }, UI.lp(c, t = 16))
            if (store.sounds.isEmpty()) {
                addView(UI.text(c, "Ekhono kono audio nai.", 13f, UI.MUTED), UI.lp(c, t = 20))
            }
            store.sounds.forEachIndexed { i, snd ->
                val rw = UI.row(c, snd.name, null) { Speaker.playSound(c, snd) }
                rw.addView(UI.iconBtn(c, "\u25B6", UI.ACCENT) { Speaker.playSound(c, snd) })
                rw.addView(UI.iconBtn(c, "\u25A0", UI.MUTED) { Speaker.stopAll() })
                rw.addView(UI.iconBtn(c, "\u2715", UI.DANGER) {
                    store.soundFile(snd).delete()
                    store.sounds = store.sounds.filterIndexed { j, _ -> j != i }
                    showTab(1)
                })
                addView(rw, UI.lp(c, t = 8))
            }
        }
    }

    private fun pickAudio() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(i, 77)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 77 || res != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (k in 0 until cd.itemCount) uris.add(cd.getItemAt(k).uri) }
        data.data?.let { if (uris.isEmpty()) uris.add(it) }
        Thread {
            var added = 0
            val list = store.sounds.toMutableList()
            for (u in uris) {
                try { list.add(importOne(u)); added++ } catch (_: Exception) {}
            }
            store.sounds = list
            runOnUiThread {
                toast("$added ta audio add holo")
                if (tab == 1) showTab(1)
            }
        }.start()
    }

    private fun importOne(u: Uri): Snd {
        var name = "audio"
        contentResolver.query(u, null, null, null, null)?.use { cur ->
            if (cur.moveToFirst()) {
                val ix = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (ix >= 0) name = cur.getString(ix)
            }
        }
        val ext = name.substringAfterLast('.', "mp3")
        val fname = "${System.currentTimeMillis()}_${(0..9999).random()}.$ext"
        val dir = File(filesDir, "sounds").apply { mkdirs() }
        contentResolver.openInputStream(u)!!.use { inp ->
            File(dir, fname).outputStream().use { out -> inp.copyTo(out) }
        }
        return Snd(name.substringBeforeLast('.'), fname)
    }

    // ---------------- TAB 3: SETTINGS ----------------
    private fun settingsTab(): View {
        val c = this
        return page {
            addView(UI.text(c, "Settings", 26f, UI.TEXT, true))

            // volume
            val vc = UI.card(c)
            val vl = UI.text(c, "Volume ${(store.volume * 100).toInt()}%", 15f, UI.TEXT, true)
            vc.addView(vl)
            vc.addView(UI.seek(c, (store.volume * 100).toInt()) { p ->
                store.volume = p / 100f
                vl.text = "Volume $p%"
            }, UI.lp(c, t = 8))
            vc.addView(UI.text(c, "Volume komale tomar kane kom shunabe, kintu game-er mic-o kom dhorbe. Speaker method-e duto alada kora jay na.", 11f, UI.MUTED), UI.lp(c, t = 6))
            addView(vc, UI.lp(c, t = 14))

            // voices
            val voc = UI.card(c)
            fun voiceRow(title: String, list: List<String>, current: String, g: String) {
                voc.addView(UI.text(c, title, 15f, UI.TEXT, true), UI.lp(c, t = if (g == "F") 0 else 16))
                val hs = HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false }
                val chips = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
                list.forEach { v ->
                    chips.addView(UI.chip(c, v, current == v) {
                        if (g == "F") store.femaleVoice = v else store.maleVoice = v
                        showTab(2)
                    }, UI.lp(c, w = UI.WRAP, e = 6))
                }
                hs.addView(chips)
                voc.addView(hs, UI.lp(c, t = 10))
                voc.addView(UI.button(c, "\u25B6  $current test koro", false) {
                    Speaker.say(c, "Hello, ami $current. Ei amar voice.", current)
                }, UI.lp(c, t = 10))
            }
            voiceRow("\uD83D\uDC69 Female voice", femaleVoices, store.femaleVoice, "F")
            voiceRow("\uD83D\uDC68 Male voice", maleVoices, store.maleVoice, "M")
            addView(voc, UI.lp(c, t = 14))

            // keys
            val kc = UI.card(c)
            kc.addView(UI.text(c, "Gemini keys (auto rotation)", 15f, UI.TEXT, true))
            kc.addView(UI.text(c, "Prottek key alada Google project-er hote hobe, na hole rotation-e labh nai. Limit-e gele nijei porer key-te jabe.", 11f, UI.MUTED), UI.lp(c, t = 4))
            val ke = UI.edit(c, "Key paste koro (ek-ek line-e ekta)", true)
            kc.addView(ke, UI.lp(c, t = 10))
            kc.addView(UI.button(c, "\uFF0B  Key add koro") {
                val add = ke.text.toString().split(Regex("\\s+")).map { it.trim() }.filter { it.length >= 20 }
                if (add.isEmpty()) toast("Key paoa jay ni")
                else {
                    store.keys = (store.keys + add).distinct()
                    showTab(2)
                }
            }, UI.lp(c, t = 10))
            val ks = store.keys
            ks.forEachIndexed { i, k ->
                val masked = if (k.length > 12) k.take(6) + "\u2026" + k.takeLast(4) else k
                val st = GeminiTts.status(k)
                val cur = store.keyIndex % ks.size == i
                val rw = UI.row(c, "Key ${i + 1}   $masked", st + if (cur) "  \u2022  current" else "") {}
                rw.background = UI.ripple(UI.bg(UI.CARD2, 14, c))
                rw.addView(UI.iconBtn(c, "\u2715", UI.DANGER) {
                    store.keys = store.keys.filterIndexed { j, _ -> j != i }
                    showTab(2)
                })
                kc.addView(rw, UI.lp(c, t = 8))
            }
            addView(kc, UI.lp(c, t = 14))

            // advanced
            val ac = UI.card(c)
            ac.addView(UI.text(c, "Advanced", 15f, UI.TEXT, true))
            ac.addView(UI.text(c, "Style (optional) - describe koro, e.g. soft young girl voice, calm", 11f, UI.MUTED), UI.lp(c, t = 10))
            val se = UI.edit(c, "e.g. Say sweetly in a soft voice"); se.setText(store.style)
            ac.addView(se, UI.lp(c, t = 4))
            ac.addView(UI.text(c, "Model", 11f, UI.MUTED), UI.lp(c, t = 10))
            val me = UI.edit(c, "gemini-3.8-flash-tts"); me.setText(store.model)
            ac.addView(me, UI.lp(c, t = 4))
            ac.addView(UI.text(c, "Voice typing model", 11f, UI.MUTED), UI.lp(c, t = 10))
            val sme = UI.edit(c, "gemini-3.5-flash-lite"); sme.setText(store.sttModel)
            ac.addView(sme, UI.lp(c, t = 4))
            ac.addView(UI.text(c, "Trim level (noise ashle barao 0.3-0.4, kotha kete gele komao 0.1)", 11f, UI.MUTED), UI.lp(c, t = 10))
            val te = UI.edit(c, "0.2")
            te.setText(store.trim.toString())
            te.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            ac.addView(te, UI.lp(c, t = 4))
            ac.addView(UI.button(c, "Save") {
                store.style = se.text.toString().trim()
                store.model = me.text.toString().trim().ifEmpty { "gemini-3.8-flash-tts" }
                store.sttModel = sme.text.toString().trim().ifEmpty { "gemini-3.5-flash-lite" }
                store.trim = (te.text.toString().toFloatOrNull() ?: 0.2f).coerceIn(0.02f, 0.9f)
                toast("Saved")
            }, UI.lp(c, t = 14))
            addView(ac, UI.lp(c, t = 14))
        }
    }
}

// =====================================================================
//  FLOATING OVERLAY
// =====================================================================
class OverlayService : Service() {
    companion object {
        @Volatile var running = false
    }

    private lateinit var wm: WindowManager
    private var bubble: View? = null
    private var panel: View? = null

    override fun onBind(i: Intent?): IBinder? = null

    private fun dp(v: Int) = UI.dp(this, v)

    private fun params(w: Int, h: Int, focusable: Boolean) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        if (focusable) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    override fun onCreate() {
        super.onCreate()
        running = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ov", "Overlay", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "ov")
            .setContentTitle("FF Voice chalu ache")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
        if (Build.VERSION.SDK_INT >= 30) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(1, n, type)
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else startForeground(1, n)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        showBubble()
    }

    private fun showBubble() {
        val p = params(dp(54), dp(54), false).apply { x = dp(8); y = dp(200) }
        val v = ImageView(this).apply {
            setImageResource(R.drawable.face)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF121419.toInt())
                setStroke(dp(2), 0xFFB05CFF.toInt())
            }
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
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

    private fun fillList(holder: LinearLayout, items: List<Pair<String, () -> Unit>>) {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (items.isEmpty()) list.addView(UI.text(this, "Kichu nai. App-e giye add koro.", 12f, UI.MUTED))
        items.forEach { (label, action) ->
            list.addView(UI.button(this, label, false) { action() }, UI.lp(this, t = 6))
        }
        holder.addView(ScrollView(this).apply { addView(list) }, UI.lp(this, h = dp(190), t = 8))
    }

    private fun showPanel() {
        val store = VoiceStore(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UI.bg(Color.parseColor("#F2121419"), 18, this@OverlayService)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val tabsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val genderRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val voiceChips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val voiceScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(voiceChips)
        }
        fun renderVoices() {
            voiceChips.removeAllViews()
            val female = store.gender != "M"
            val list = if (female) Voices.female else Voices.male
            val cur = if (female) store.femaleVoice else store.maleVoice
            list.forEach { v ->
                voiceChips.addView(UI.chip(this, v, v == cur) {
                    if (female) store.femaleVoice = v else store.maleVoice = v
                    renderVoices()
                }, UI.lp(this, w = UI.WRAP, e = 6))
            }
        }
        fun renderGender() {
            genderRow.removeAllViews()
            genderRow.addView(UI.chip(this, "\uD83D\uDC69 Female", store.gender == "F") {
                store.gender = "F"; renderGender()
            }, UI.lp(this, w = UI.WRAP, e = 6))
            genderRow.addView(UI.chip(this, "\uD83D\uDC68 Male", store.gender == "M") {
                store.gender = "M"; renderGender()
            }, UI.lp(this, w = UI.WRAP))
            renderVoices()
        }
        renderGender()

        fun render(i: Int) {
            tabsRow.removeAllViews()
            listOf("Bolo", "Cards", "Sounds").forEachIndexed { j, name ->
                tabsRow.addView(UI.chip(this, name, j == i) { render(j) }, UI.lp(this, w = UI.WRAP, e = 6))
            }
            holder.removeAllViews()
            when (i) {
                0 -> {
                    val et = UI.edit(this, "Ki bolbe...", true)
                    holder.addView(et, UI.lp(this, t = 8))
                    var micRef: TextView? = null
                    val mic = UI.button(this, "\uD83C\uDFA4  Voice-e likho", false) {
                        Dictation.toggle(this, { st -> micRef?.let { UI.setMic(it, st) } },
                            { t -> et.setText(t); et.setSelection(et.text.length) })
                    }
                    micRef = mic
                    UI.setMic(mic, if (Mic.isRecording) "rec" else if (Dictation.busy) "busy" else "idle")
                    holder.addView(mic, UI.lp(this, t = 8))
                    holder.addView(UI.button(this, "\u25B6  Send") {
                        val t = et.text.toString().trim()
                        if (t.isNotEmpty()) Speaker.say(this, t)
                    }, UI.lp(this, t = 8))
                }
                1 -> fillList(holder, store.cards.map { txt -> Pair(txt, { Speaker.say(this, txt) }) })
                else -> fillList(holder, store.sounds.map { snd -> Pair(snd.name, { Speaker.playSound(this, snd) }) })
            }
        }

        box.addView(genderRow)
        box.addView(voiceScroll, UI.lp(this, t = 8))
        box.addView(tabsRow, UI.lp(this, t = 8))
        box.addView(holder)
        val vl = UI.text(this, "Volume ${(store.volume * 100).toInt()}%", 12f, UI.MUTED)
        box.addView(vl, UI.lp(this, t = 10))
        box.addView(UI.seek(this, (store.volume * 100).toInt()) { p ->
            store.volume = p / 100f
            vl.text = "Volume $p%"
        })
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        r.addView(UI.button(this, "\u25A0  Stop", false, UI.DANGER) { Speaker.stopAll() }, UI.lp(this, w = 0, weight = 1f, e = 6))
        r.addView(UI.button(this, "Close", false) { togglePanel() }, UI.lp(this, w = 0, weight = 1f))
        box.addView(r, UI.lp(this, t = 8))
        render(0)

        val p = params(dp(320), WindowManager.LayoutParams.WRAP_CONTENT, true).apply {
            x = dp(8); y = dp(70)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        wm.addView(box, p)
        panel = box
    }

    override fun onDestroy() {
        running = false
        bubble?.let { wm.removeView(it) }
        panel?.let { wm.removeView(it) }
        Speaker.stopAll()
        super.onDestroy()
    }
}
