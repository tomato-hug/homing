package dev.agentpush.poc

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import dev.agentpush.poc.protocol.DeviceIdentity
import dev.agentpush.poc.protocol.HomingCrypto
import dev.agentpush.poc.protocol.PairedComputer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudNotificationClientTest {
    private val crypto = HomingCrypto(LazySodiumJava(SodiumJava()))
    private val hostKeys = crypto.keypairFromSeed("homing-test-host-seed-0000000001")
    private val clientKeys = crypto.keypairFromSeed("homing-test-client-seed-00000001")
    private val hostId = crypto.deviceId(hostKeys.publicKey)
    private val clientIdentity = DeviceIdentity(
        publicKey = clientKeys.publicKey,
        secretKey = clientKeys.secretKey,
        deviceId = crypto.deviceId(clientKeys.publicKey),
        fingerprint = crypto.fingerprint(clientKeys.publicKey),
    )

    @Test fun relayErrorAfterHelloActuallyReconnects() = verifyRelayErrorRecovery(true)

    @Test fun relayErrorDuringHelloActuallyReconnects() = verifyRelayErrorRecovery(false)

    private fun verifyRelayErrorRecovery(authenticatedFirst: Boolean) {
        val server = MockWebServer()
        val recovered = CountDownLatch(1)
        val sawError = CountDownLatch(1)
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<WebSocket>()
        val handshakes = java.util.concurrent.atomic.AtomicInteger()
        repeat(2) { attempt ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sockets.add(webSocket)
                    webSocket.send(JSONObject().put("t", "challenge")
                        .put("nonce", crypto.toBase64(ByteArray(32) { 7 })).toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (JSONObject(text).optString("t") != "hello") return
                    handshakes.incrementAndGet()
                    if (attempt == 1 || authenticatedFirst) {
                        webSocket.send("""{"t":"hello.ok"}""")
                    }
                    if (attempt == 0) {
                        // Keep the peer socket open: an error frame alone used to
                        // leave the UI reconnecting forever without another dial.
                        webSocket.send("""{"t":"error","code":"internal_error","message":"demo relay failure"}""")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
        }
        server.start()
        val computer = PairedComputer(
            deviceId = hostId, name = "Demo Mac", server = server.url("/v1/ws").toString(),
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = crypto.fingerprint(hostKeys.publicKey), pairedAt = 1L, lastSeen = 1L,
        )
        val client = CloudNotificationClient(
            identity = clientIdentity, computersProvider = { listOf(computer) }, crypto = crypto,
            listener = object : CloudNotificationClient.Listener {
                override fun onNotification(computer: PairedComputer, payload: NotifyPayload) = true
                override fun onStateChanged(server: String, state: CloudNotificationClient.State, detail: String?) {
                    if (state == CloudNotificationClient.State.RECONNECTING && detail == "demo relay failure") {
                        sawError.countDown()
                    }
                    if (state == CloudNotificationClient.State.CONNECTED && handshakes.get() == 2) {
                        recovered.countDown()
                    }
                }
            },
        )
        try {
            client.start()
            assertTrue("relay error must be observed", sawError.await(5, TimeUnit.SECONDS))
            assertTrue("relay error must start a fresh handshake", recovered.await(5, TimeUnit.SECONDS))
            assertEquals(2, handshakes.get())
        } finally {
            client.stop()
            sockets.forEach { it.close(1000, "demo complete") }
            server.shutdown()
        }
    }

    @Test
    fun decryptsNotifyAndAcknowledgesEnvelope() {
        val server = MockWebServer()
        val serverSocket = AtomicReference<WebSocket>()
        val notifyReceived = CountDownLatch(1)
        val acknowledged = CountDownLatch(1)
        val serverError = AtomicReference<Throwable>()
        val receivedPayload = AtomicReference<NotifyPayload>()
        val nonce = crypto.toBase64(ByteArray(32) { (it + 3).toByte() })
        val eventId = "demo-envelope-1"

        server.enqueue(MockResponse().withWebSocketUpgrade(
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSocket.set(webSocket)
                    webSocket.send(JSONObject()
                        .put("t", "challenge")
                        .put("nonce", nonce)
                        .toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val message = JSONObject(text)
                        when (message.optString("t")) {
                            "hello" -> {
                                val signature = Base64.getDecoder()
                                    .decode(message.getString("sig"))
                                assertTrue(
                                    crypto.verifyHelloSignature(
                                        clientIdentity.publicKey,
                                        nonce,
                                        message.getString("ts"),
                                        signature,
                                    ),
                                )
                                webSocket.send("""{"t":"hello.ok"}""")
                                val envelope = crypto.createEnvelope(
                                    from = hostId,
                                    to = clientIdentity.deviceId,
                                    payloadJson = JSONObject()
                                        .put("type", "event")
                                        .put("name", "notify")
                                        .put(
                                            "data",
                                            JSONObject()
                                                .put("type", "notify")
                                                .put("level", "P0")
                                                .put("source", "codex")
                                                .put("session_id", "demo-session")
                                                .put("event_id", 42)
                                                .put("title", "示例：需要授权")
                                                .put("summary", "示例摘要")
                                                .put("at", "2026-11-09T08:00:00.000Z"),
                                        )
                                        .toString(),
                                    sender = hostKeys,
                                    recipientPublicKey = clientKeys.publicKey,
                                    id = eventId,
                                )
                                webSocket.send(JSONObject()
                                    .put("v", envelope.v)
                                    .put("t", envelope.t)
                                    .put("id", envelope.id)
                                    .put("from", envelope.from)
                                    .put("to", envelope.to)
                                    .put("ts", envelope.ts)
                                    .put("nonce", envelope.nonce)
                                    .put("ct", envelope.ct)
                                    .toString())
                            }
                            "ack" -> {
                                if (message.optString("id") == eventId) {
                                    acknowledged.countDown()
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        serverError.set(error)
                    }
                }
            },
        ))
        server.start()

        val computer = PairedComputer(
            deviceId = hostId,
            name = "演示 Mac",
            server = server.url("/v1/ws").toString(),
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = crypto.fingerprint(hostKeys.publicKey),
            pairedAt = 1L,
            lastSeen = 1L,
        )
        val client = CloudNotificationClient(
            identity = clientIdentity,
            computersProvider = { listOf(computer) },
            listener = object : CloudNotificationClient.Listener {
                override fun onNotification(
                    computer: PairedComputer,
                    payload: NotifyPayload,
                ): Boolean {
                    assertEquals(hostId, computer.deviceId)
                    receivedPayload.set(payload)
                    notifyReceived.countDown()
                    return true
                }
            },
            crypto = crypto,
        )
        try {
            client.start()
            assertTrue(notifyReceived.await(5, TimeUnit.SECONDS))
            assertTrue(acknowledged.await(5, TimeUnit.SECONDS))
            val payload = receivedPayload.get()
            assertEquals("P0", payload.level)
            assertEquals("demo-session", payload.sessionId)
            assertEquals("示例：需要授权", payload.title)
            serverError.get()?.let { throw AssertionError("fake relay failed", it) }
        } finally {
            client.stop()
            serverSocket.get()?.close(1000, "test complete")
            server.shutdown()
        }
    }

    @Test
    fun accountRequiredStopsRapidReconnectLoopAndSurfacesDetail() {
        val server = MockWebServer()
        val sawAuthRequired = CountDownLatch(1)
        val capturedDetail = AtomicReference<String?>()
        val handshakes = java.util.concurrent.atomic.AtomicInteger()
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<WebSocket>()

        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets.add(webSocket)
                webSocket.send(JSONObject().put("t", "challenge")
                    .put("nonce", crypto.toBase64(ByteArray(32) { 5 })).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (JSONObject(text).optString("t") != "hello") return
                handshakes.incrementAndGet()
                webSocket.send("""{"t":"hello.ok"}""")
                webSocket.send("""{"t":"error","code":"account_required","message":"设备尚未关联有效的官方中继账号"}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }))
        server.start()
        val computer = PairedComputer(
            deviceId = hostId, name = "Demo Mac", server = server.url("/v1/ws").toString(),
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = crypto.fingerprint(hostKeys.publicKey), pairedAt = 1L, lastSeen = 1L,
        )
        val client = CloudNotificationClient(
            identity = clientIdentity, computersProvider = { listOf(computer) }, crypto = crypto,
            listener = object : CloudNotificationClient.Listener {
                override fun onNotification(computer: PairedComputer, payload: NotifyPayload) = true
                override fun onStateChanged(server: String, state: CloudNotificationClient.State, detail: String?) {
                    if (state == CloudNotificationClient.State.AUTH_REQUIRED) {
                        capturedDetail.set(detail)
                        sawAuthRequired.countDown()
                    }
                }
            },
        )
        try {
            client.start()
            assertTrue("expected AUTH_REQUIRED state", sawAuthRequired.await(5, TimeUnit.SECONDS))
            assertTrue("expected Relay Key guidance", capturedDetail.get().orEmpty().contains("Relay Key"))
            Thread.sleep(2_000)
            assertEquals("must not reconnect every 1s when account_required", 1, handshakes.get())
        } finally {
            client.stop()
            sockets.forEach { it.close(1000, "test complete") }
            server.shutdown()
        }
    }

    @Test
    fun helloOkUnboundImmediatelyReportsAuthRequired() {
        val server = MockWebServer()
        val sawAuthRequired = CountDownLatch(1)
        val sawConnected = java.util.concurrent.atomic.AtomicBoolean(false)
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<WebSocket>()

        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets.add(webSocket)
                webSocket.send(JSONObject().put("t", "challenge")
                    .put("nonce", crypto.toBase64(ByteArray(32) { 8 })).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (JSONObject(text).optString("t") != "hello") return
                webSocket.send("""{"t":"hello.ok","auth_mode":"managed","bound":false}""")
            }
        }))
        server.start()
        val computer = PairedComputer(
            deviceId = hostId, name = "Demo Mac", server = server.url("/v1/ws").toString(),
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = crypto.fingerprint(hostKeys.publicKey), pairedAt = 1L, lastSeen = 1L,
        )
        val client = CloudNotificationClient(
            identity = clientIdentity, computersProvider = { listOf(computer) }, crypto = crypto,
            listener = object : CloudNotificationClient.Listener {
                override fun onNotification(computer: PairedComputer, payload: NotifyPayload) = true
                override fun onStateChanged(server: String, state: CloudNotificationClient.State, detail: String?) {
                    if (state == CloudNotificationClient.State.CONNECTED) sawConnected.set(true)
                    if (state == CloudNotificationClient.State.AUTH_REQUIRED) sawAuthRequired.countDown()
                }
            },
        )
        try {
            client.start()
            assertTrue("expected AUTH_REQUIRED when bound=false", sawAuthRequired.await(5, TimeUnit.SECONDS))
            assertTrue("must not emit CONNECTED when bound=false", !sawConnected.get())
        } finally {
            client.stop()
            sockets.forEach { it.close(1000, "test complete") }
            server.shutdown()
        }
    }

    @Test
    fun rapidDisconnectAfterHelloEscalatesBackoff() {
        val server = MockWebServer()
        val timestamps = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<WebSocket>()
        val threeHandshakes = CountDownLatch(3)

        repeat(3) {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sockets.add(webSocket)
                    webSocket.send(JSONObject().put("t", "challenge")
                        .put("nonce", crypto.toBase64(ByteArray(32) { 9 })).toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (JSONObject(text).optString("t") != "hello") return
                    timestamps.add(System.currentTimeMillis())
                    threeHandshakes.countDown()
                    webSocket.send("""{"t":"hello.ok"}""")
                    webSocket.close(1011, "transient failure")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
        }
        server.start()
        val computer = PairedComputer(
            deviceId = hostId, name = "Demo Mac", server = server.url("/v1/ws").toString(),
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = crypto.fingerprint(hostKeys.publicKey), pairedAt = 1L, lastSeen = 1L,
        )
        val client = CloudNotificationClient(
            identity = clientIdentity, computersProvider = { listOf(computer) }, crypto = crypto,
            listener = object : CloudNotificationClient.Listener {
                override fun onNotification(computer: PairedComputer, payload: NotifyPayload) = true
            },
        )
        try {
            client.start()
            assertTrue("expected 3 reconnect attempts", threeHandshakes.await(8, TimeUnit.SECONDS))
            val gap1 = timestamps[1] - timestamps[0]
            val gap2 = timestamps[2] - timestamps[1]
            assertTrue("first reconnect gap=${gap1}ms", gap1 >= 800L)
            assertTrue("second reconnect gap=${gap2}ms should escalate (>= 1800ms)", gap2 >= 1_800L)
        } finally {
            client.stop()
            sockets.forEach { it.close(1000, "test complete") }
            server.shutdown()
        }
    }

    @Test
    fun cellularFilterExcludesLoopbackSecondaryComputerAndPrivateLanCandidates() {
        val demoLocal = PairedComputer(
            deviceId = "demo-local",
            name = "本地测试 Mac",
            server = "ws://127.0.0.1:18800/v1/ws",
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = "demo1",
            pairedAt = 1L,
            lastSeen = 1L,
            lanServers = listOf("ws://192.168.1.5:18787/v1/ws"),
        )
        val cloudMac = PairedComputer(
            deviceId = hostId,
            name = "我的 Mac",
            server = "wss://homing.douqu.online/v1/ws",
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = "demo2",
            pairedAt = 2L,
            lastSeen = 2L,
            lanServers = listOf("ws://192.168.207.77:18787/v1/ws"),
        )

        val filtered = filterComputersForCurrentNetwork(
            all = listOf(demoLocal, cloudMac),
            lanAvailable = false,
        )

        assertEquals(1, filtered.size)
        assertEquals(hostId, filtered[0].deviceId)
        assertEquals("wss://homing.douqu.online/v1/ws", filtered[0].server)
        assertTrue(filtered[0].lanServers.isEmpty())
    }

    @Test
    fun requestRpcWaitsForHelloOkInsteadOfSendingPreAuthEnvelope() {
        val server = MockWebServer()
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<WebSocket>()
        val preAuthViolation = java.util.concurrent.atomic.AtomicBoolean(false)
        val authed = java.util.concurrent.atomic.AtomicBoolean(false)
        val nonce = crypto.toBase64(ByteArray(32) { 9 })

        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets.add(webSocket)
                Thread {
                    Thread.sleep(120)
                    webSocket.send(JSONObject().put("t", "challenge").put("nonce", nonce).toString())
                }.start()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = JSONObject(text)
                when (msg.optString("t")) {
                    "hello" -> {
                        authed.set(true)
                        webSocket.send("""{"t":"hello.ok"}""")
                    }
                    "msg" -> {
                        if (!authed.get()) {
                            preAuthViolation.set(true)
                            webSocket.send("""{"t":"error","code":"not_authenticated","message":"请先完成 hello"}""")
                            return
                        }
                        val env = dev.agentpush.poc.protocol.HomingEnvelope(
                            v = msg.getInt("v"),
                            t = msg.getString("t"),
                            id = msg.getString("id"),
                            from = msg.getString("from"),
                            to = msg.getString("to"),
                            ts = msg.getString("ts"),
                            nonce = msg.getString("nonce"),
                            ct = msg.getString("ct"),
                        )
                        val req = JSONObject(crypto.openEnvelope(env, clientIdentity.publicKey, hostKeys.secretKey))
                        val replyEnv = crypto.createEnvelope(
                            from = hostId,
                            to = clientIdentity.deviceId,
                            payloadJson = JSONObject()
                                .put("type", "rpc_result")
                                .put("rid", req.getString("rid"))
                                .put("status", 200)
                                .put("body", JSONObject().put("ok", true))
                                .toString(),
                            sender = hostKeys,
                            recipientPublicKey = clientKeys.publicKey,
                        )
                        webSocket.send(JSONObject()
                            .put("v", replyEnv.v)
                            .put("t", replyEnv.t)
                            .put("id", replyEnv.id)
                            .put("from", replyEnv.from)
                            .put("to", replyEnv.to)
                            .put("ts", replyEnv.ts)
                            .put("nonce", replyEnv.nonce)
                            .put("ct", replyEnv.ct)
                            .toString())
                    }
                }
            }
        }))
        server.start()
        val computer = PairedComputer(
            deviceId = hostId,
            name = "Demo Mac",
            server = server.url("/v1/ws").toString(),
            publicKeyBase64 = crypto.toBase64(hostKeys.publicKey),
            fingerprint = crypto.fingerprint(hostKeys.publicKey),
            pairedAt = 1L,
            lastSeen = 1L,
        )
        val client = CloudNotificationClient(
            identity = clientIdentity,
            computersProvider = { listOf(computer) },
            listener = object : CloudNotificationClient.Listener {
                override fun onNotification(computer: PairedComputer, payload: NotifyPayload) = true
            },
            crypto = crypto,
        )
        try {
            client.start()
            val result = kotlinx.coroutines.runBlocking {
                client.requestRPC(computer, "GET", "/api/home", timeoutMillis = 5_000)
            }
            assertEquals(200, result.status)
            assertTrue("msg must never be sent before hello.ok", !preAuthViolation.get())
        } finally {
            client.stop()
            sockets.forEach { it.close(1000, "done") }
            server.shutdown()
        }
    }
}
