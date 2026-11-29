package com.quorum.reader

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Server against a real socket. A null answer drops the connection. */
class RegisterServerTest {

    private val requests = CopyOnWriteArrayList<String>()
    private val answers = HashMap<String, (Int) -> Pair<Int, String>?>()
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val server = Server("http://localhost:${socket.localPort}", "k")

    init {
        System.setProperty("sun.net.http.retryPost", "false")
        thread(isDaemon = true) {
            try {
                while (true) socket.accept().use { s ->
                    val input = s.getInputStream().bufferedReader()
                    val head = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    if (head.isEmpty()) return@use
                    val length = head.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val body = String(CharArray(length) { input.read().toChar() })
                    val line = head.first().removeSuffix(" HTTP/1.1")
                    requests += (listOf(line) + head.drop(1) + body).joinToString("\n")
                    val nth = requests.count { it.startsWith(line + "\n") }
                    val (status, json) = answers[line]?.invoke(nth) ?: return@use
                    s.getOutputStream().write(
                        "HTTP/1.1 $status X\r\nContent-Length: ${json.toByteArray().size}\r\nConnection: close\r\n\r\n$json".toByteArray())
                }
            } catch (e: IOException) {
                // closed by the test
            }
        }
    }

    @After fun close() = socket.close()

    private fun on(line: String, status: Int, body: String) { answers[line] = { status to body } }

    @Test fun enrolsThroughPostCardsAsDirector() {
        on("POST /cards", 201, """{"cardUid":"A1B2C3D4","studentId":"9900000001","enrolledBy":"$APP_USER"}""")
        assertEquals(Verdict.REGISTERED, server.enrol("A1B2C3D4", "9900000001", "Made Up").verdict)
        val sent = requests.single()
        assertTrue(sent.contains("X-User-Role: DIRECTOR"))
        assertTrue(sent.contains("X-User-Id: $APP_USER"))
        assertTrue(sent.contains("\"cardUid\":\"A1B2C3D4\"") && sent.contains("\"studentId\":\"9900000001\""))
    }

    @Test fun lostAnswerIsRetriedAndStillRegistered() {
        answers["POST /cards"] = { nth ->
            if (nth == 1) null else 200 to """{"studentId":"9900000001","enrolledBy":"$APP_USER"}"""
        }
        assertEquals(Verdict.REGISTERED, server.enrol("A1B2C3D4", "9900000001", null).verdict)
    }

    @Test fun noAnswerIsOffline() {
        socket.close()
        assertEquals(Verdict.OFFLINE, server.enrol("A1B2C3D4", "9900000001", null).verdict)
    }

    @Test fun readsTheOwner() {
        on("GET /cards", 200, """[{"cardUid":"A1B2C3D4","studentId":"9900000002"}]""")
        assertEquals("9900000002", server.cardOwner("A1B2C3D4"))
        assertNull(server.cardOwner("FFFFFFFF"))
    }

    private val sessions = """[{"sessionId":1},{"sessionId":2}]"""
    private fun row(id: String, name: String?) =
        """{"students":[{"studentId":"$id","name":${name?.let { "\"$it\"" }},"onShortlist":true,"status":"NOT_MARKED"}]}"""

    @Test fun findsTheNameInAnySheet() {
        on("GET /sessions", 200, sessions)
        on("GET /sessions/1/attendance-sheet", 200, row("9900000002", "Other"))
        on("GET /sessions/2/attendance-sheet", 200, row("9900000001", "Made Up"))
        assertEquals(Student(true, "Made Up"), server.student("9900000001"))
    }

    @Test fun listedWithoutANameIsKnown() {
        on("GET /sessions", 200, sessions)
        on("GET /sessions/1/attendance-sheet", 200, row("9900000001", null))
        on("GET /sessions/2/attendance-sheet", 200, row("9900000002", "Other"))
        assertEquals(Student(true, null), server.student("9900000001"))
        assertEquals(Student(false, null), server.student("9900000003"))
    }

    @Test fun aFailedLookupIsNotAnUnknownStudent() {
        on("GET /sessions", 200, sessions)
        on("GET /sessions/1/attendance-sheet", 500, "{}")
        on("GET /sessions/2/attendance-sheet", 200, row("9900000002", "Other"))
        assertThrows(IOException::class.java) { server.student("9900000001") }
    }

    @Test fun anAnswerThatIsNotCheckinServiceFailsTheLookup() {
        on("GET /cards", 200, "<html>")
        on("GET /sessions", 200, "<html>")
        assertThrows(IOException::class.java) { server.cardOwner("A1B2C3D4") }
        assertThrows(IOException::class.java) { server.student("9900000001") }
    }
}
