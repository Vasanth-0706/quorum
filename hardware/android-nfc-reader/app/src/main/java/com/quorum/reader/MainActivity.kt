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
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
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
    @Volatile private var mode = Mode.ATTENDANCE // never stored: a restart always marks attendance
    @Volatile private var registering = false    // a card is being registered: other taps are ignored
    @Volatile private var askingPin = false      // changing the mode: a tap now must not mark attendance

    private lateinit var panel: View
    private lateinit var headline: TextView
    private lateinit var name: TextView
    private lateinit var student: TextView
    private lateinit var detail: TextView
    private lateinit var uidText: TextView
    private lateinit var roomText: TextView
    private lateinit var linkText: TextView
    private lateinit var modeBar: View
    private lateinit var modeText: TextView
    private lateinit var modeButton: Button
    private lateinit var settingsButton: Button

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
        modeBar = findViewById(R.id.mode_bar)
        modeText = findViewById(R.id.mode)
        modeButton = findViewById(R.id.mode_button)
        settingsButton = findViewById(R.id.settings)
        settingsButton.setOnClickListener { openSettings() }
        modeButton.setOnClickListener { if (mode == Mode.REGISTER) use(Mode.ATTENDANCE) else askPin() }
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
        if (registering || askingPin) return
        val register = mode == Mode.REGISTER
        val uid = uidHex(tag.id)
        val now = SystemClock.elapsedRealtime()
        if (uid == lastUid && now - lastReadAt < SAME_CARD_IGNORE_MS) {
            return
        }
        lastUid = uid
        lastReadAt = now
        Log.i(LOG, "card $uid (${tag.id.size} bytes) ${tag.techList.joinToString { it.substringAfterLast('.') }}")
        val server = server()
        if (register) {
            main.post { startRegistration(server, uid) }
            return
        }
        main.post {
            main.removeCallbacks(showReady)
            uidText.text = uid
            paint(getColor(R.color.page), getColor(R.color.text))
            text("Reading", null, null, "Checking with the server")
        }
        taps.execute {
            val view = server.tap(uid)
            Log.i(LOG, "result ${view.headline}")
            main.post { show(view) }
        }
    }

    // ---------- register mode ----------

    private fun use(next: Mode) {
        mode = next
        Log.i(LOG, "mode $next")
        main.removeCallbacks(showReady)
        ready()
    }

    private fun showBar() {
        val register = mode == Mode.REGISTER
        modeBar.setBackgroundColor(getColor(if (register) R.color.accent else R.color.notice))
        modeText.text = if (register) "REGISTER MODE" else "ATTENDANCE MODE"
        modeButton.text = if (register) "Back to Attendance" else "Register card"
        modeButton.isEnabled = !registering
        settingsButton.isEnabled = !registering
    }

    private fun askPin() {
        val field = numberField(4, secret = true)
        askingPin = true
        AlertDialog.Builder(this)
            .setTitle("Register mode: enter the PIN")
            .setView(padded(field))
            .setPositiveButton("Continue") { _, _ ->
                if (field.text.toString() == pin()) use(Mode.REGISTER)
                else Toast.makeText(this, "Wrong PIN. Still in Attendance mode.", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { askingPin = false }
            .show()
    }

    /** Tap → is the card free? → student ID → name → confirm → POST /cards. Nothing here posts a tap. */
    private fun startRegistration(server: Server, uid: String) {
        if (registering || mode != Mode.REGISTER || isFinishing) return
        uidText.text = uid
        busy("Is this card free?")
        work {
            val owner = server.cardOwner(uid)
            if (owner == null) {
                return@work { askStudent(server, uid) }
            }
            val name = try {
                server.student(owner).name
            } catch (e: IOException) {
                null
            }
            return@work { finish(takenView(owner, name)) }
        }
    }

    private fun askStudent(server: Server, uid: String) {
        if (isFinishing) return
        text("New card", null, null, "Enter the student ID.")
        val field = numberField(10, secret = false)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Card $uid")
            .setMessage("Student ID (10 digits)")
            .setView(padded(field))
            .setCancelable(false)
            .setPositiveButton("Look up") { _, _ ->
                val studentId = field.text.toString()
                busy("Looking up $studentId")
                work {
                    val student = server.student(studentId)
                    return@work { confirm(server, uid, studentId, student) }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> cancelRegistration() }
            .show()
        val lookUp = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        lookUp.isEnabled = false
        field.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) { lookUp.isEnabled = isStudentId(text.toString()) }
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit
        })
    }

    private fun confirm(server: Server, uid: String, studentId: String, student: Student) {
        if (isFinishing) return
        val who = "Card $uid\nStudent $studentId"
        if (student.known) {
            question(student.name ?: "Name not known", "$who\n\nRegister this card to this student?", "Confirm") {
                enrol(server, uid, studentId, student.name)
            }
        } else {
            question("Unknown student", "$who\n\nThis ID is on no shortlist or attendance list in Quorum. " +
                "Check it for a typing mistake.", "Use it anyway") {
                question("Are you sure?", "$who\n\nRegister the card to this unknown student?", "Yes, register") {
                    enrol(server, uid, studentId, null)
                }
            }
        }
    }

    private fun question(title: String, message: String, yes: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(yes) { _, _ -> onYes() }
            .setNegativeButton("Cancel") { _, _ -> cancelRegistration() }
            .show()
    }

    private fun enrol(server: Server, uid: String, studentId: String, name: String?) {
        busy("Registering")
        work {
            var view = server.enrol(uid, studentId, name)
            if (view.verdict == Verdict.REGISTERED) {
                try {
                    openFileOutput(REGISTERED_FILE, MODE_APPEND).use { it.write(csvLine(studentId, uid).toByteArray()) }
                } catch (e: IOException) {
                    view = view.copy(detail = "${view.detail} Not saved for cards.csv (${e.message}): add it by hand.")
                }
            }
            return@work { finish(view) }
        }
    }

    /** Runs off the main thread; the returned step runs on it. A lookup without an answer ends the registration. */
    private fun work(step: () -> () -> Unit) = taps.execute {
        val next = try {
            step()
        } catch (e: IOException) {
            val view = TapView(Verdict.OFFLINE, "NOT REGISTERED",
                detail = "The server could not be asked. Check the USB cable, run run.sh, then tap again. (${e.message})")
            val fail = { finish(view) }
            fail
        }
        main.post(next)
    }

    private fun busy(what: String) {
        registering = true
        main.removeCallbacks(showReady)
        paint(getColor(R.color.page), getColor(R.color.text))
        text("Please wait", null, null, what)
        showBar()
    }

    private fun cancelRegistration() {
        registering = false
        ready()
    }

    /** Success goes back to Attendance; after a refusal or error Register mode stays on for the next card. */
    private fun finish(view: TapView) {
        Log.i(LOG, "result ${view.headline}")
        if (view.verdict == Verdict.REGISTERED) {
            mode = Mode.ATTENDANCE
            lastReadAt = SystemClock.elapsedRealtime() // the card still lying on the phone must not be marked
        }
        registering = false
        show(view)
        showBar()
    }

    private fun numberField(length: Int, secret: Boolean) = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or if (secret) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0
        filters = arrayOf(InputFilter.LengthFilter(length))
        textSize = 24f
        requestFocus()
    }

    private fun padded(field: View) = FrameLayout(this).apply {
        val side = (24 * resources.displayMetrics.density).toInt()
        setPadding(side, 0, side, 0)
        addView(field)
    }

    // ---------- screen ----------

    private fun ready() {
        if (registering) return // keep the registration's screen when the app comes back
        showBar()
        val adapter = nfc
        roomText.text = "Room ${room()}"
        paint(getColor(if (mode == Mode.REGISTER) R.color.register_page else R.color.page), getColor(R.color.text))
        panel.setOnClickListener(null)
        panel.isClickable = false
        when {
            adapter == null -> text("No NFC", null, null, "This phone has no NFC reader.")
            !adapter.isEnabled -> {
                text("NFC is off", null, null, "Touch here to open the NFC settings and turn it on.")
                panel.setOnClickListener { startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
            }
            mode == Mode.REGISTER -> text("Register a card", null, null,
                "Hold the new card flat against the back of the phone. No attendance is marked in this mode.")
            keyOf(deviceIdFor(room())) == null -> text("No device key", null, null,
                "Open Settings, choose the room and press New key.")
            else -> text("Tap your card", "Room ${room()}", null, "Hold it flat against the back of the phone.")
        }
    }

    private fun show(view: TapView) {
        paint(getColor(when (view.verdict) {
            Verdict.MARKED, Verdict.REGISTERED -> R.color.success
            Verdict.ALREADY_MARKED -> R.color.notice
            Verdict.NOT_SHORTLISTED, Verdict.NO_ACTIVE_SESSION -> R.color.warning
            Verdict.UNKNOWN_CARD, Verdict.CARD_TAKEN, Verdict.REFUSED, Verdict.OFFLINE -> R.color.error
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
        val ok = verdict == Verdict.MARKED || verdict == Verdict.ALREADY_MARKED ||
            verdict == Verdict.REGISTERED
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

    private fun base(): String = checkinAddress(prefs().getString("base", null))

    private fun pin(): String = prefs().getString("pin", null) ?: DEFAULT_PIN

    private fun room(): String = prefs().getString("room", null) ?: DEFAULT_ROOM

    /** The key got for this reader in the app, else the one compiled in if it is this reader's. */
    private fun keyOf(deviceId: String): String? = prefs().getString("key.$deviceId", null)
        ?: BuildConfig.DEVICE_KEY.takeIf { it.substringBefore('.') == deviceId }

    private fun server() = Server(base(), keyOf(deviceIdFor(room())).orEmpty())

    private fun updateLink() {
        val room = room()
        val deviceId = deviceIdFor(room)
        val status = try {
            val registered = server().devices()[deviceId]
            when {
                registered == null -> "Server reached, but $deviceId is not registered"
                !sameRoom(registered, room) -> "$deviceId is registered for room $registered"
                else -> "Connected as $deviceId"
            }
        } catch (e: Exception) {
            "Server not reachable"
        }
        main.post {
            linkText.text = status
            linkText.setTextColor(getColor(if (status.startsWith("Connected")) R.color.success else R.color.error))
        }
    }

    /** Fetches the rooms first; without the server the dropdown has the usual rooms only. */
    private fun openSettings() = link.execute {
        val known = try {
            server().devices().values + server().sessionRooms()
        } catch (e: Exception) {
            emptyList()
        }
        main.post { if (!isFinishing) editSettings(roomChoices(known, room())) }
    }

    private fun editSettings(rooms: List<String>) {
        val form = layoutInflater.inflate(R.layout.settings, null)
        val roomField = form.findViewById<Spinner>(R.id.room_field)
        val address = form.findViewById<EditText>(R.id.address_field)
        roomField.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, rooms).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        roomField.setSelection(rooms.indexOfFirst { sameRoom(it, room()) }.coerceAtLeast(0))
        address.setText(base())
        val currentPin = form.findViewById<EditText>(R.id.current_pin_field)
        val newPin = form.findViewById<EditText>(R.id.new_pin_field)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(form)
            .setPositiveButton("Save", null)
            .setNeutralButton("New key", null)
            .setNegativeButton("Cancel", null)
            .show()
        val save = { newKey: Boolean ->
            val typed = address.text.toString().trim().ifEmpty { DEFAULT_BASE }
            val change = pinChange(pin(), currentPin.text.toString(), newPin.text.toString())
            when {
                !isCheckinAddress(typed) -> address.error = "Must be http://<host>:8084 (checkin-service)"
                change == PinChange.WRONG_CURRENT -> currentPin.error = "Wrong PIN"
                change == PinChange.NOT_FOUR_DIGITS -> newPin.error = "4 digits"
                else -> {
                    prefs().edit().putString("base", typed).apply()
                    if (change == PinChange.OK) prefs().edit().putString("pin", newPin.text.toString()).apply()
                    val chosen = rooms[roomField.selectedItemPosition]
                    link.execute { useRoom(chosen, newKey) }
                    dialog.dismiss()
                }
            }
        }
        // set here, not in the builder: a wrong field keeps the dialog open
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save(false) }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { save(true) }
    }

    /** Registers the room's reader when needed. The room changes only when its reader is usable. */
    private fun useRoom(room: String, newKey: Boolean) {
        val deviceId = deviceIdFor(room)
        val problem: String? = try {
            val server = server()
            val step = roomStep(room, server.devices()[deviceId], keyOf(deviceId) != null)
            val key = when {
                step == RoomStep.REGISTER -> server.register(deviceId, room)
                step == RoomStep.NAME_TAKEN -> null
                newKey -> server.newKey(deviceId)
                else -> null
            }
            if (key != null) prefs().edit().putString("key.$deviceId", key).apply()
            when {
                step == RoomStep.NAME_TAKEN -> "$deviceId is already registered for another room."
                step == RoomStep.NEW_KEY_NEEDED && key == null -> "$deviceId is already registered and this phone " +
                    "has no key for it. Press New key to take it over; its old key then stops working."
                else -> null
            }
        } catch (e: Exception) {
            "Could not change the room: ${e.message}"
        }
        if (problem == null) {
            prefs().edit().putString("room", room).apply()
            Log.i(LOG, "room $room as $deviceId")
        }
        updateLink()
        main.post {
            if (isFinishing) return@post
            main.removeCallbacks(showReady)
            ready()
            if (problem != null) {
                AlertDialog.Builder(this).setTitle("Room $room").setMessage(problem)
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    private companion object {
        const val LOG = "QuorumReader"
        const val SAME_CARD_IGNORE_MS = 3000L
        const val RESULT_SHOWN_MS = 8000L
        const val LINK_CHECK_MS = 5000L
    }
}
