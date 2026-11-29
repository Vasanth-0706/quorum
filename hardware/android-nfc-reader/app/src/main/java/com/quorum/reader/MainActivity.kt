package com.quorum.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/** Reads a card with the phone's NFC and posts its UID to checkin-service, like the ESP readers. */
class MainActivity : Activity(), NfcAdapter.ReaderCallback {

    private val main = Handler(Looper.getMainLooper())
    private val taps = Executors.newSingleThreadExecutor()
    private val link = Executors.newSingleThreadExecutor()
    private var nfc: NfcAdapter? = null
    private var tone: ToneGenerator? = null
    private var nfcOn = false
    private var lastUid = ""
    private var lastReadAt = 0L

    private lateinit var panel: View
    private lateinit var headline: TextView
    private lateinit var name: TextView
    private lateinit var student: TextView
    private lateinit var detail: TextView
    private lateinit var uidText: TextView
    private lateinit var roomText: TextView
    private lateinit var linkText: TextView

    private val showReady = Runnable { ready() }
    private val checkLink = object : Runnable {
        override fun run() {
            if ((nfc?.isEnabled == true) != nfcOn) { // toggled from the quick settings: no onResume
                listen()
                ready()
            }
            link.execute { updateLink() }
            main.postDelayed(this, LINK_CHECK_MS)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        panel = findViewById(R.id.panel)
        headline = findViewById(R.id.headline)
        name = findViewById(R.id.name)
        student = findViewById(R.id.student)
        detail = findViewById(R.id.detail)
        uidText = findViewById(R.id.uid)
        roomText = findViewById(R.id.room)
        linkText = findViewById(R.id.link)
        findViewById<Button>(R.id.settings).setOnClickListener { editServer() }
        nfc = NfcAdapter.getDefaultAdapter(this)
        tone = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME)
        } catch (e: RuntimeException) {
            null // no free audio track: vibration still works
        }
    }

    override fun onResume() {
        super.onResume()
        listen()
        ready()
        main.post(checkLink)
    }

    private fun listen() {
        nfcOn = nfc?.isEnabled == true
        nfc?.enableReaderMode(this, this,
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, null)
    }

    override fun onPause() {
        super.onPause()
        nfc?.disableReaderMode(this)
        main.removeCallbacks(checkLink)
        main.removeCallbacks(showReady)
    }

    override fun onDestroy() {
        super.onDestroy()
        taps.shutdown()
        link.shutdown()
        tone?.release()
    }

    // ---------- card ----------

    override fun onTagDiscovered(tag: Tag) {
        val uid = uidHex(tag.id)
        val now = SystemClock.elapsedRealtime()
        if (uid == lastUid && now - lastReadAt < SAME_CARD_IGNORE_MS) {
            return
        }
        lastUid = uid
        lastReadAt = now
        Log.i(LOG, "card $uid (${tag.id.size} bytes) ${tag.techList.joinToString { it.substringAfterLast('.') }}")
        main.post {
            main.removeCallbacks(showReady)
            uidText.text = uid
            paint(getColor(R.color.page), getColor(R.color.text))
            text("Reading", null, null, "Checking with the server")
        }
        val server = server()
        taps.execute {
            val view = server.tap(uid)
            Log.i(LOG, "result ${view.headline}")
            main.post { show(view) }
        }
    }

    // ---------- screen ----------

    private fun ready() {
        val adapter = nfc
        paint(getColor(R.color.page), getColor(R.color.text))
        panel.setOnClickListener(null)
        panel.isClickable = false
        when {
            adapter == null -> text("No NFC", null, null, "This phone has no NFC reader.")
            !adapter.isEnabled -> {
                text("NFC is off", null, null, "Touch here to open the NFC settings and turn it on.")
                panel.setOnClickListener { startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
            }
            BuildConfig.DEVICE_KEY.isEmpty() -> text("No device key", null, null,
                "Build the app with deviceKey in reader.properties.")
            else -> text("Tap your card", null, null, "Hold it flat against the back of the phone.")
        }
    }

    private fun show(view: TapView) {
        paint(getColor(when (view.verdict) {
            Verdict.MARKED -> R.color.success
            Verdict.ALREADY_MARKED -> R.color.notice
            Verdict.NOT_SHORTLISTED, Verdict.NO_ACTIVE_SESSION -> R.color.warning
            Verdict.UNKNOWN_CARD, Verdict.REFUSED, Verdict.OFFLINE -> R.color.error
        }), Color.WHITE)
        val id = listOfNotNull(view.studentId, view.at?.let(::localTime)).joinToString("   ").ifEmpty { null }
        text(view.headline, view.name, id, view.detail)
        signal(view.verdict)
        main.removeCallbacks(showReady)
        main.postDelayed(showReady, RESULT_SHOWN_MS)
    }

    private fun text(head: String, who: String?, id: String?, more: String?) {
        headline.text = head
        for ((field, value) in listOf(name to who, student to id, detail to more)) {
            field.text = value
            field.visibility = if (value == null) View.GONE else View.VISIBLE
        }
    }

    private fun paint(background: Int, ink: Int) {
        panel.setBackgroundColor(background)
        listOf(headline, name, student, detail).forEach { it.setTextColor(ink) }
    }

    /** One short beep for a recorded tap, two for a rejected card, one long for an error (as on the ESP32). */
    private fun signal(verdict: Verdict) {
        val ok = verdict == Verdict.MARKED || verdict == Verdict.ALREADY_MARKED
        val error = verdict == Verdict.REFUSED || verdict == Verdict.OFFLINE
        tone?.startTone(when {
            ok -> ToneGenerator.TONE_PROP_BEEP
            error -> ToneGenerator.TONE_CDMA_ABBR_ALERT
            else -> ToneGenerator.TONE_PROP_BEEP2
        })
        val pattern = when {
            ok -> longArrayOf(0, 80)
            error -> longArrayOf(0, 500)
            else -> longArrayOf(0, 80, 80, 80)
        }
        @Suppress("DEPRECATION")
        val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
        if (Build.VERSION.SDK_INT >= 26) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, -1)
        }
    }

    /** "2026-11-29T09:12:03.123456Z" → "2:42:03 pm" in the phone's zone (java.time needs API 26). */
    private fun localTime(instant: String): String = try {
        val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)
        utc.timeZone = TimeZone.getTimeZone("UTC")
        SimpleDateFormat("h:mm:ss a", Locale.ENGLISH).format(utc.parse(instant.take(19)) ?: Date())
    } catch (e: ParseException) {
        instant
    }

    // ---------- server ----------

    private fun prefs() = getSharedPreferences("reader", MODE_PRIVATE)

    private fun base(): String = prefs().getString("base", null) ?: DEFAULT_BASE

    private fun server() = Server(base(), BuildConfig.DEVICE_KEY)

    private fun updateLink() {
        val status = try {
            val room = server().room()
            main.post { roomText.text = if (room == null) "Quorum Reader" else "Room $room" }
            if (room == null) "Server reached, but this reader is not registered"
            else "Connected as " + BuildConfig.DEVICE_KEY.substringBefore('.')
        } catch (e: Exception) {
            "Server not reachable"
        }
        main.post {
            linkText.text = status
            linkText.setTextColor(getColor(if (status.startsWith("Connected")) R.color.success else R.color.error))
        }
    }

    private fun editServer() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(base())
            setSelection(text.length)
            contentDescription = "Server address"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 4, pad, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Server address")
            .setMessage("With the USB cable and run.sh, keep $DEFAULT_BASE.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                prefs().edit().putString("base", field.text.toString().trim().ifEmpty { DEFAULT_BASE }).apply()
                link.execute { updateLink() }
            }
            .setNeutralButton("Use default") { _, _ ->
                prefs().edit().remove("base").apply()
                link.execute { updateLink() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private companion object {
        const val LOG = "QuorumReader"
        const val DEFAULT_BASE = "http://localhost:8084"
        const val SAME_CARD_IGNORE_MS = 3000L
        const val RESULT_SHOWN_MS = 8000L
        const val LINK_CHECK_MS = 5000L
    }
}
