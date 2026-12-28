package chat.shared

/** Canonical JSON (sorted keys) matching Python POC / web core.js signing. */
object Canon {
    fun of(map: Map<String, Any?>): String =
        map.keys.sorted().joinToString(",", "{", "}") { k -> "\"$k\":${value(map[k])}" }
    private fun value(v: Any?): String = when (v) {
        null -> "null"
        is String -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        is Number, is Boolean -> v.toString()
        is Map<*, *> -> of(v.entries.associate { it.key.toString() to it.value })
        is List<*> -> v.joinToString(",", "[", "]") { value(it) }
        else -> value(v.toString())
    }
}

/** Client-side crypto: Ed25519 identity + X25519 seal + AES-256-GCM room msgs.
 *  Same primitives as Python POC / web libsodium; actuals via BouncyCastle. */
interface ClientCrypto {
    val edPubB64: String
    val xPubB64: String
    val fp: String
    fun sign(canonical: ByteArray): String
    fun verify(edPubB64: String, canonical: ByteArray, sigB64: String): Boolean
    fun sealTo(recipientXPubB64: String, plaintext: ByteArray): Map<String, String>
    fun openSealed(sealed: Map<String, String>): ByteArray
    fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray
    fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray
    fun randomBytes(n: Int): ByteArray
    /** Raw private keys base64 (ed, x) for identity persistence. */
    fun exportPrivateKeys(): Pair<String, String>
    fun sha256Hex(data: ByteArray): String
}

expect fun platformClientCrypto(): ClientCrypto
expect fun platformClientCrypto(edPrivB64: String, xPrivB64: String): ClientCrypto

/** Generic MQTT connection for the client (init + broker real). */
interface ClientTransport {
    suspend fun connect(host: String, port: Int, clientId: String, username: String?, password: String?)
    fun subscribe(topic: String)
    fun publish(topic: String, payload: String)
    fun onMessage(handler: (topic: String, payload: String) -> Unit)
    fun disconnect()
}

expect fun platformClientTransport(): ClientTransport

/** Client SQLite: identity, rooms+keys, peers, message history. */
interface ClientStore {
    fun saveMe(userId: String, nickname: String)
    fun me(): Pair<String, String>?
    fun saveRoom(roomId: String, name: String, roomKeyB64: String)
    fun roomKey(roomId: String): String?
    fun rooms(): List<Pair<String, String>>
    fun savePeer(peer: MemberInfo)
    fun peer(userId: String): MemberInfo?
    fun saveMessage(msgId: String, roomId: String, sender: String, ts: Long, text: String)
    fun history(roomId: String): List<Triple<String, String, Long>>
}

expect fun platformClientStore(dbPath: String): ClientStore

data class ChatMessage(val roomId: String, val sender: String, val text: String, val ts: Long)

/**
 * Client (mqtt client2/3/4...) core: announcement verify, invite register,
 * challenge login, sealed broker creds, group E2EE. JSON encode/decode is
 * injected (kotlinx-serialization in app layer) to keep shared lean.
 * App-layer ack/retry TODO (EMQX Serverless WSS delivery observed lossy).
 */
class ClientCore(
    private val crypto: ClientCrypto,
    private val store: ClientStore,
    private val namespace: String = "",
    private val onMessage: (ChatMessage) -> Unit = {},
    private val onRoomJoined: (roomId: String, name: String) -> Unit = { _, _ -> },
) {
    var userId: String? = store.me()?.first
        private set
    var announcement: Announcement? = null
        private set
    private var init: ClientTransport? = null
    private var real: ClientTransport? = null

    private fun t(s: String) = namespace + s
    fun signedRequest(fields: Map<String, Any?>): Map<String, Any?> =
        fields + ("sig" to crypto.sign(Canon.of(fields).encodeToByteArray()))

    fun registerRequest(invite: String, nickname: String) = signedRequest(mapOf(
        "type" to "register", "invite" to invite, "nickname" to nickname,
        "ed_pub" to crypto.edPubB64, "x_pub" to crypto.xPubB64))

    fun loginRequest() = signedRequest(mapOf(
        "type" to "login_req", "user_id" to userId, "fp" to crypto.fp))

    fun loginResponse(nonce: String) = signedRequest(mapOf(
        "type" to "login_resp", "user_id" to userId, "fp" to crypto.fp, "nonce" to nonce))

    fun verifyAnnouncement(ann: Announcement, serverEdPubB64: String): Boolean {
        val core = mapOf<String, Any?>(
            "epoch" to ann.epoch, "broker_real" to mapOf("host" to ann.brokerRealHost, "port" to ann.brokerRealPort),
            "server_fp" to ann.serverFp, "ts" to ann.ts, "exp" to ann.exp)
        val ok = crypto.verify(serverEdPubB64, Canon.of(core).encodeToByteArray(), ann.sig)
        if (ok) announcement = ann
        return ok
    }

    fun onRegistered(newUserId: String, nickname: String) {
        userId = newUserId; store.saveMe(newUserId, nickname)
    }

    /** Decrypt sealed broker creds JSON (external broker mode). */
    fun openBrokerCreds(sealed: Map<String, String>): String =
        crypto.openSealed(sealed).decodeToString()

    fun createRoomRequest(name: String) = signedRequest(mapOf(
        "type" to "create_room", "user_id" to userId, "fp" to crypto.fp, "name" to name))

    fun onRoomCreated(roomId: String, name: String): ByteArray {
        val key = crypto.randomBytes(32)
        store.saveRoom(roomId, name, b64(key))
        return key
    }

    fun searchUsersRequest(query: String) = signedRequest(mapOf(
        "type" to "search_users", "user_id" to userId, "fp" to crypto.fp, "query" to query))

    fun openDmRequest(targetUserId: String) = signedRequest(mapOf(
        "type" to "open_dm", "user_id" to userId, "fp" to crypto.fp,
        "target_user_id" to targetUserId))

    fun nicknameOf(userId: String): String = store.peer(userId)?.nickname ?: userId

    fun addMemberRequest(roomId: String, targetUserId: String) = signedRequest(mapOf(
        "type" to "add_member", "user_id" to userId, "fp" to crypto.fp,
        "room_id" to roomId, "target_user_id" to targetUserId))

    /** Wrap room key for each member (room_key packages via ctl topics). */
    fun roomKeyPackages(roomId: String, roomName: String, members: List<MemberInfo>, kind: String = "group"): List<Pair<String, Map<String, Any?>>> {
        val key = unb64(store.roomKey(roomId) ?: error("no room key"))
        members.forEach { store.savePeer(it) }
        return members.filter { it.userId != userId }.map { m ->
            val pkg = mapOf<String, Any?>(
                "type" to "room_key", "room_id" to roomId, "room_name" to roomName, "kind" to kind,
                "from" to userId, "sealed_key" to crypto.sealTo(m.xPubB64, key),
                "members" to members.map { memberMap(it) })
            Topics.ctl(m.userId) to signedRequest(pkg)
        }
    }

    fun onRoomKey(roomId: String, roomName: String, sealed: Map<String, String>, members: List<MemberInfo>) {
        val key = crypto.openSealed(sealed)
        store.saveRoom(roomId, roomName, b64(key))
        members.forEach { store.savePeer(it) }
        onRoomJoined(roomId, roomName)
    }

    fun encryptChat(roomId: String, text: String, nowSeconds: Long): Map<String, Any?> {
        val key = unb64(store.roomKey(roomId) ?: error("no room key"))
        val nonce = crypto.randomBytes(12)
        val ct = crypto.aesGcmEncrypt(key, nonce, roomId.encodeToByteArray(), text.encodeToByteArray())
        val env = mapOf<String, Any?>(
            "type" to "chat", "msg_id" to crypto.sha256Hex(crypto.randomBytes(16)).take(32),
            "room_id" to roomId, "sender" to userId, "ts" to nowSeconds,
            "nonce" to b64(nonce), "ct" to b64(ct))
        store.saveMessage(env["msg_id"] as String, roomId, userId ?: "", nowSeconds, text)
        return signedRequest(env)
    }

    /** Returns decrypted message or null (own echo / bad sig / unknown peer). */
    fun onChat(env: Map<String, Any?>): ChatMessage? {
        val sender = env["sender"] as? String ?: return null
        if (sender == userId) return null
        val roomId = env["room_id"] as? String ?: return null
        val peer = store.peer(sender) ?: return null
        val core = env - "sig"
        if (!crypto.verify(peer.edPubB64, Canon.of(core).encodeToByteArray(), env["sig"] as? String ?: "")) return null
        val key = unb64(store.roomKey(roomId) ?: return null)
        val text = crypto.aesGcmDecrypt(key, unb64(env["nonce"] as String),
            roomId.encodeToByteArray(), unb64(env["ct"] as String)).decodeToString()
        val ts = (env["ts"] as Number).toLong()
        store.saveMessage(env["msg_id"] as String, roomId, sender, ts, text)
        return ChatMessage(roomId, sender, text, ts).also(onMessage)
    }

    fun history(roomId: String) = store.history(roomId)
    fun rooms() = store.rooms()

    private fun memberMap(m: MemberInfo) = mapOf<String, Any?>(
        "user_id" to m.userId, "nickname" to m.nickname, "ed_pub" to m.edPubB64, "x_pub" to m.xPubB64)
}

// Base64 (standard alphabet, matches Python/web)
private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
fun b64(data: ByteArray): String {
    val out = StringBuilder()
    var i = 0
    while (i < data.size) {
        val b0 = data[i].toInt() and 0xff
        val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xff else 0
        val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xff else 0
        out.append(B64[b0 shr 2]).append(B64[((b0 and 3) shl 4) or (b1 shr 4)])
        out.append(if (i + 1 < data.size) B64[((b1 and 15) shl 2) or (b2 shr 6)] else '=')
        out.append(if (i + 2 < data.size) B64[b2 and 63] else '=')
        i += 3
    }
    return out.toString()
}
fun unb64(s: String): ByteArray {
    val clean = s.trimEnd('=')
    val out = mutableListOf<Byte>()
    var acc = 0; var bits = 0
    for (c in clean) {
        acc = (acc shl 6) or B64.indexOf(c); bits += 6
        if (bits >= 8) { bits -= 8; out.add(((acc shr bits) and 0xff).toByte()) }
    }
    return out.toByteArray()
}

expect fun nowSeconds(): Long
