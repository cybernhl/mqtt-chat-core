package chat.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope

/**
 * UI <-> transport wiring: init announcement -> register/login -> broker real
 * -> ctl/room subscriptions, with app-layer ack/retry for chat messages
 * (broker QoS1 delivery observed lossy on EMQX Serverless WSS).
 */
class ClientSession(
    val core: ClientCore,
    private val crypto: ClientCrypto,
    private val scope: CoroutineScope,
    private val namespace: String = "",
    private val onStatus: (String) -> Unit = {},
) {
    private var init: ClientTransport? = null
    private var real: ClientTransport? = null
    private val waiters = mutableListOf<Pair<(Map<String, Any?>) -> Boolean, CompletableDeferred<Map<String, Any?>>>>()
    private val pending = mutableMapOf<String, MutableSet<String>>() // msgId -> awaiting ack from
    private val seen = mutableSetOf<String>()
    var currentRoomId: String? = null
        private set

    private fun t(s: String) = namespace + s

    private fun dispatch(obj: Map<String, Any?>) {
        val hit = waiters.firstOrNull { it.first(obj) }
        if (hit != null) { waiters.remove(hit); hit.second.complete(obj) }
    }

    private suspend fun waitFor(pred: (Map<String, Any?>) -> Boolean): Map<String, Any?> {
        val d = CompletableDeferred<Map<String, Any?>>()
        waiters.add(pred to d)
        return withTimeout(30_000) { d.await() }
    }

    suspend fun connectAndAuth(
        initHost: String, initPort: Int, serverEdPubB64: String,
        nickname: String, invite: String,
    ) {
        onStatus("連 init broker…")
        val initT = platformClientTransport(); init = initT
        initT.onMessage { _, payload ->
            val obj = Json.decodeObject(payload)
            if (obj["type"] == null && obj.containsKey("broker_real")) dispatch(obj + ("type" to "announce"))
            else dispatch(obj)
        }
        initT.connect(initHost, initPort, "chat-init-${crypto.fp}", null, null)
        initT.subscribe(t(Topics.ANNOUNCE))
        initT.subscribe(t("chat/v1/ctl/${crypto.fp}/in"))
        val annObj = waitFor { it["type"] == "announce" }
        val br = annObj["broker_real"] as Map<String, Any?>
        val ann = Announcement(
            epoch = (annObj["epoch"] as Number).toLong(),
            brokerRealHost = br["host"] as String, brokerRealPort = (br["port"] as Number).toInt(),
            serverFp = annObj["server_fp"] as String,
            ts = (annObj["ts"] as Number).toLong(), exp = (annObj["exp"] as Number).toLong(),
            sig = annObj["sig"] as String)
        check(core.verifyAnnouncement(ann, serverEdPubB64)) { "announcement signature invalid" }
        onStatus("公告驗證通過，broker real=${ann.brokerRealHost}")

        if (core.userId == null) {
            initT.publish(t(Topics.SERVER_INBOX), Json.encode(core.registerRequest(invite, nickname)))
            val resp = waitFor { it["type"] in listOf("registered", "error") }
            check(resp["type"] == "registered") { resp["error"]?.toString() ?: "register failed" }
            core.onRegistered(resp["user_id"] as String, nickname)
            onStatus("註冊完成 ${core.userId}")
        }
        initT.publish(t(Topics.SERVER_INBOX), Json.encode(core.loginRequest()))
        val chal = waitFor { it["type"] in listOf("challenge", "error") }
        check(chal["type"] == "challenge") { chal["error"]?.toString() ?: "login failed" }
        initT.publish(t(Topics.SERVER_INBOX), Json.encode(core.loginResponse(chal["nonce"] as String)))
        val ok = waitFor { it["type"] in listOf("broker_creds_sealed", "broker_creds", "error") }
        check(ok["type"] != "error") { ok["error"]?.toString() ?: "login failed" }
        val creds = if (ok["type"] == "broker_creds_sealed")
            Json.decodeObject(core.openBrokerCreds((ok["sealed"] as Map<String, Any?>)
                .mapValues { it.value.toString() }))
        else ok
        onStatus("登入完成，連 broker real…")

        val realT = platformClientTransport(); real = realT
        realT.onMessage { _, payload -> onReal(Json.decodeObject(payload)) }
        realT.connect(ann.brokerRealHost, ann.brokerRealPort,
            "chat-${core.userId}-${crypto.fp}", creds["username"] as String, creds["password"] as String)
        realT.subscribe(t(Topics.ctl(core.userId!!)))
        core.rooms().forEach { realT.subscribe(t(Topics.room(it.first))) }
        onStatus("已連線 ${core.userId}")
    }

    private fun onReal(obj: Map<String, Any?>) {
        when (obj["type"]) {
            "room_key" -> {
                val members = (obj["members"] as List<Map<String, Any?>>).map {
                    MemberInfo(it["user_id"] as String, it["nickname"] as String,
                        it["ed_pub"] as String, it["x_pub"] as String)
                }
                core.onRoomKey(obj["room_id"] as String, obj["room_name"] as String,
                    (obj["sealed_key"] as Map<String, Any?>).mapValues { it.value.toString() }, members)
                real?.subscribe(t(Topics.room(obj["room_id"] as String)))
                currentRoomId = obj["room_id"] as String
            }
            "ack" -> pending[obj["msg_id"] as String]?.remove(obj["from"] as String)
            "chat" -> {
                val msgId = obj["msg_id"] as String
                val ack = core.signedRequest(mapOf(
                    "type" to "ack", "msg_id" to msgId,
                    "room_id" to obj["room_id"], "from" to core.userId))
                real?.publish(t(Topics.ctl(obj["sender"] as String)), Json.encode(ack))
                if (seen.add(msgId)) core.onChat(obj)
            }
            else -> dispatch(obj)
        }
    }

    suspend fun createRoom(name: String): String {
        real!!.publish(t(Topics.SERVER_INBOX), Json.encode(core.createRoomRequest(name)))
        val resp = waitFor { it["type"] in listOf("room_created", "error") }
        check(resp["type"] == "room_created") { resp["error"]?.toString() ?: "create room failed" }
        val roomId = resp["room_id"] as String
        core.onRoomCreated(roomId, name)
        real!!.subscribe(t(Topics.room(roomId)))
        currentRoomId = roomId
        return roomId
    }

    suspend fun addMember(roomId: String, targetUserId: String, roomName: String) {
        real!!.publish(t(Topics.SERVER_INBOX), Json.encode(core.addMemberRequest(roomId, targetUserId)))
        val resp = waitFor { it["type"] in listOf("member_added", "error") }
        check(resp["type"] == "member_added") { resp["error"]?.toString() ?: "add member failed" }
        val members = (resp["members"] as List<Map<String, Any?>>).map {
            MemberInfo(it["user_id"] as String, it["nickname"] as String,
                it["ed_pub"] as String, it["x_pub"] as String)
        }
        core.roomKeyPackages(roomId, roomName, members).forEach { (topic, pkg) ->
            real!!.publish(t(topic), Json.encode(pkg))
        }
    }

    suspend fun searchUsers(query: String): List<Pair<String, String>> {
        real!!.publish(t(Topics.SERVER_INBOX), Json.encode(core.searchUsersRequest(query)))
        val resp = waitFor { it["type"] in listOf("search_results", "error") }
        check(resp["type"] == "search_results") { resp["error"]?.toString() ?: "search failed" }
        return (resp["users"] as List<Map<String, Any?>>).map {
            (it["user_id"] as String) to (it["nickname"] as String)
        }
    }

    /** 1-1 chat: server creates/reuses a background two-person room. */
    suspend fun openDm(targetUserId: String): String {
        real!!.publish(t(Topics.SERVER_INBOX), Json.encode(core.openDmRequest(targetUserId)))
        val resp = waitFor { it["type"] in listOf("dm_opened", "error") }
        check(resp["type"] == "dm_opened") { resp["error"]?.toString() ?: "open dm failed" }
        val roomId = resp["room_id"] as String
        val members = (resp["members"] as List<Map<String, Any?>>).map {
            MemberInfo(it["user_id"] as String, it["nickname"] as String,
                it["ed_pub"] as String, it["x_pub"] as String)
        }
        if (core.rooms().none { it.first == roomId }) {
            core.onRoomCreated(roomId, "")
            real!!.subscribe(t(Topics.room(roomId)))
            core.roomKeyPackages(roomId, "", members, kind = "dm").forEach { (topic, pkg) ->
                real!!.publish(t(topic), Json.encode(pkg))
            }
        }
        currentRoomId = roomId
        return roomId
    }

    fun sendText(roomId: String, text: String, nowSeconds: Long) {
        val env = core.encryptChat(roomId, text, nowSeconds)
        val msgId = env["msg_id"] as String
        real!!.publish(t(Topics.room(roomId)), Json.encode(env))
        // ack/retry: resend same msg_id every 3s, up to 5 times, until all peers ack
        scope.launch {
            repeat(5) {
                delay(3_000)
                val awaiting = pending[msgId]
                if (awaiting != null && awaiting.isEmpty()) return@launch
                real?.publish(t(Topics.room(roomId)), Json.encode(env))
            }
        }
    }

    fun disconnect() { init?.disconnect(); real?.disconnect() }
}
