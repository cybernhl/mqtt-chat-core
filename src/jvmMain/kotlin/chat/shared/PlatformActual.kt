package chat.shared

import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.*
import java.security.spec.X509EncodedKeySpec
import java.sql.Connection
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

private fun b64e(b: ByteArray) = Base64.getEncoder().encodeToString(b)
private fun b64d(s: String) = Base64.getDecoder().decode(s)

/** Ed25519 via BouncyCastle (same primitives as relay-sdk-core / Python POC). */
class JvmCrypto : Crypto {
    private val keyPair: KeyPair
    init {
        Security.addProvider(BouncyCastleProvider())
        keyPair = KeyPairGenerator.getInstance("Ed25519", "BC").generateKeyPair()
    }
    override val serverEdPubB64: String get() = b64e(keyPair.public.encoded)
    override val serverFp: String get() = sha256Hex(keyPair.public.encoded).take(16)
    override fun sha256Hex(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    override fun sign(canonical: ByteArray): String =
        b64e(Signature.getInstance("Ed25519", "BC").apply {
            initSign(keyPair.private); update(canonical)
        }.sign())
    override fun verify(edPubB64: String, canonical: ByteArray, sigB64: String): Boolean = try {
        val pub = KeyFactory.getInstance("Ed25519", "BC")
            .generatePublic(X509EncodedKeySpec(b64d(edPubB64)))
        Signature.getInstance("Ed25519", "BC").apply {
            initVerify(pub); update(canonical)
        }.verify(b64d(sigB64))
    } catch (e: Exception) { false }
    override fun randomToken(bytes: Int): String =
        b64e(ByteArray(bytes).also { SecureRandom().nextBytes(it) }).replace("=", "")
    override fun randomId(prefix: String) = prefix + UUID.randomUUID().toString().replace("-", "").take(10)
}

actual fun platformCrypto(): Crypto = JvmCrypto()

/** SQLite store (JVM / desktop). Schema mirrors Python prototype server.db. */
class JdbcStore(dbPath: String) : Store {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$dbPath")
    init {
        conn.createStatement().use { st ->
            st.executeUpdate("CREATE TABLE IF NOT EXISTS users(user_id TEXT PRIMARY KEY, nickname TEXT)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS devices(fp TEXT PRIMARY KEY, user_id TEXT, ed_pub TEXT, x_pub TEXT, revoked INT DEFAULT 0)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS invites(code_hash TEXT PRIMARY KEY, expires INT, used INT DEFAULT 0)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rooms(room_id TEXT PRIMARY KEY, name TEXT, creator TEXT, kind TEXT DEFAULT 'group')")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS members(room_id TEXT, user_id TEXT, PRIMARY KEY(room_id,user_id))")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT)")
            runCatching { st.executeUpdate("ALTER TABLE rooms ADD COLUMN kind TEXT DEFAULT 'group'") }
        }
    }
    private fun exec(sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }; ps.executeUpdate()
        }
    }
    private fun query(sql: String, vararg args: Any?): List<List<Any?>> =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            val rs = ps.executeQuery(); val out = mutableListOf<List<Any?>>()
            while (rs.next()) out.add((1..rs.metaData.columnCount).map { rs.getObject(it) })
            out
        }
    override fun putUser(user: User) = exec("INSERT OR REPLACE INTO users VALUES (?,?)", user.userId, user.nickname)
    override fun user(userId: String) = query("SELECT user_id,nickname FROM users WHERE user_id=?", userId)
        .firstOrNull()?.let { User(it[0] as String, it[1] as String) }
    override fun users() = query("SELECT user_id,nickname FROM users").map { User(it[0] as String, it[1] as String) }
    override fun putDevice(d: Device) =
        exec("INSERT OR REPLACE INTO devices VALUES (?,?,?,?,?)", d.fp, d.userId, d.edPubB64, d.xPubB64, if (d.revoked) 1 else 0)
    override fun device(fp: String) = query("SELECT fp,user_id,ed_pub,x_pub,revoked FROM devices WHERE fp=?", fp)
        .firstOrNull()?.let { Device(it[0] as String, it[1] as String, it[2] as String, it[3] as String, (it[4] as Number).toInt() != 0) }
    override fun putInvite(codeHash: String, expires: Long) =
        exec("INSERT INTO invites VALUES (?,?,0)", codeHash, expires)
    override fun invite(codeHash: String) = query("SELECT expires,used FROM invites WHERE code_hash=?", codeHash)
        .firstOrNull()?.let { (it[0] as Number).toLong() to ((it[1] as Number).toInt() != 0) }
    override fun markInviteUsed(codeHash: String) = exec("UPDATE invites SET used=1 WHERE code_hash=?", codeHash)
    override fun putRoom(room: Room) = exec("INSERT OR REPLACE INTO rooms VALUES (?,?,?,?)", room.roomId, room.name, room.creator, room.kind)
    override fun rooms() = query("SELECT room_id,name,creator,kind FROM rooms")
        .map { Room(it[0] as String, it[1] as String, it[2] as String, (it[3] as? String) ?: "group") }
    override fun addMember(roomId: String, userId: String) =
        exec("INSERT OR IGNORE INTO members VALUES (?,?)", roomId, userId)
    override fun isMember(roomId: String, userId: String) =
        query("SELECT 1 FROM members WHERE room_id=? AND user_id=?", roomId, userId).isNotEmpty()
    override fun memberIds(roomId: String) =
        query("SELECT user_id FROM members WHERE room_id=?", roomId).map { it[0] as String }
    override fun deviceByUser(userId: String) =
        query("SELECT fp,user_id,ed_pub,x_pub,revoked FROM devices WHERE user_id=? AND revoked=0", userId)
            .firstOrNull()?.let { Device(it[0] as String, it[1] as String, it[2] as String, it[3] as String) }
    override fun meta(key: String) =
        query("SELECT v FROM meta WHERE k=?", key).firstOrNull()?.get(0) as? String
    override fun putMeta(key: String, value: String) =
        exec("INSERT OR REPLACE INTO meta VALUES (?,?)", key, value)
}

actual fun platformStore(dbPath: String): Store = JdbcStore(dbPath)

/** MQTT transport via HiveMQ client (TLS when port 8883). */
class HiveMqTransport : MqttTransport {
    private var init: Mqtt3AsyncClient? = null
    private var real: Mqtt3AsyncClient? = null
    private var handler: ((String, Boolean) -> Unit)? = null

    private fun build(host: String, port: Int, user: String?, pass: String?): Mqtt3AsyncClient {
        val b = MqttClient.builder().useMqttVersion3().identifier("chat-server-" + UUID.randomUUID())
            .serverHost(host).serverPort(port)
        if (port == 8883) b.sslWithDefaultConfig()
        val client = b.buildAsync()
        val connect = client.connectWith().cleanSession(true)
        if (user != null) connect.simpleAuth().username(user).password(pass!!.encodeToByteArray()).applySimpleAuth()
        connect.send().join()
        return client
    }
    override suspend fun connectInit(host: String, port: Int) {
        init = build(host, port, null, null)
        init!!.subscribeWith().topicFilter(Topics.SERVER_INBOX).qos(MqttQos.AT_LEAST_ONCE)
            .callback { handler?.invoke(String(it.payloadAsBytes), false) }.send().join()
    }
    override suspend fun connectReal(host: String, port: Int, username: String, password: String) {
        real = build(host, port, username, password)
        real!!.subscribeWith().topicFilter(Topics.SERVER_INBOX).qos(MqttQos.AT_LEAST_ONCE)
            .callback { handler?.invoke(String(it.payloadAsBytes), true) }.send().join()
    }
    override fun publishInit(topic: String, payload: String, retain: Boolean) {
        init?.publishWith()?.topic(topic)?.payload(payload.encodeToByteArray())
            ?.qos(MqttQos.AT_LEAST_ONCE)?.retain(retain)?.send()
    }
    override fun publishReal(topic: String, payload: String) {
        real?.publishWith()?.topic(topic)?.payload(payload.encodeToByteArray())
            ?.qos(MqttQos.AT_LEAST_ONCE)?.send()
    }
    override fun onServerInbox(handler: (String, Boolean) -> Unit) { this.handler = handler }
    override fun disconnect() { init?.disconnect(); real?.disconnect() }
}

actual fun platformTransport(): MqttTransport = HiveMqTransport()

/** Client crypto actual (JVM): Ed25519 + X25519 + HKDF + AES-GCM via BC/JCE. */
class JvmClientCrypto(edPrivB64: String? = null, xPrivB64: String? = null) : ClientCrypto {
    private val ed: KeyPair
    private val x: KeyPair
    init {
        Security.addProvider(BouncyCastleProvider())
        fun restore(alg: String, privB64: String?, pkcs8Prefix: ByteArray, x509Prefix: ByteArray): KeyPair {
            if (privB64 == null) return KeyPairGenerator.getInstance(alg, "BC").generateKeyPair()
            val priv = KeyFactory.getInstance(alg, "BC").generatePrivate(
                java.security.spec.PKCS8EncodedKeySpec(pkcs8Prefix + b64d(privB64)))
            // derive public via BC lightweight API from raw private seed
            val pubRaw = if (alg == "Ed25519") {
                val p = org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(b64d(privB64), 0)
                p.generatePublicKey().encoded
            } else {
                val p = org.bouncycastle.crypto.params.X25519PrivateKeyParameters(b64d(privB64), 0)
                p.generatePublicKey().encoded
            }
            val pub = KeyFactory.getInstance(alg, "BC")
                .generatePublic(X509EncodedKeySpec(x509Prefix + pubRaw))
            return KeyPair(pub, priv)
        }
        ed = restore("Ed25519", edPrivB64,
            byteArrayOf(0x30,0x2e,0x02,0x01,0x00,0x30,0x05,0x06,0x03,0x2b,0x65,0x70,0x04,0x22,0x04,0x20),
            byteArrayOf(0x30,0x2a,0x30,0x05,0x06,0x03,0x2b,0x65,0x70,0x03,0x21,0x00))
        x = restore("X25519", xPrivB64,
            byteArrayOf(0x30,0x2e,0x02,0x01,0x00,0x30,0x05,0x06,0x03,0x2b,0x65,0x6e,0x04,0x22,0x04,0x20),
            byteArrayOf(0x30,0x2a,0x30,0x05,0x06,0x03,0x2b,0x65,0x6e,0x03,0x21,0x00))
    }
    override fun exportPrivateKeys(): Pair<String, String> =
        b64e(ed.private.encoded.takeLast(32).toByteArray()) to
        b64e(x.private.encoded.takeLast(32).toByteArray())
    override val edPubB64 get() = b64e(ed.public.encoded.takeLast(32).toByteArray())
    override val xPubB64 get() = b64e(x.public.encoded.takeLast(32).toByteArray())
    override val fp get() = sha256Hex(ed.public.encoded.takeLast(32).toByteArray()).take(16)
    override fun sha256Hex(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    override fun sign(canonical: ByteArray): String =
        b64e(Signature.getInstance("Ed25519", "BC").apply { initSign(ed.private); update(canonical) }.sign())
    override fun verify(edPubB64: String, canonical: ByteArray, sigB64: String): Boolean = try {
        // raw 32-byte pubkey -> X509 wrapper for Ed25519
        val x509 = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + b64d(edPubB64)
        val pub = KeyFactory.getInstance("Ed25519", "BC").generatePublic(X509EncodedKeySpec(x509))
        Signature.getInstance("Ed25519", "BC").apply { initVerify(pub); update(canonical) }.verify(b64d(sigB64))
    } catch (e: Exception) { false }
    private fun hkdf(shared: ByteArray, info: String): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(shared)
        mac.init(javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"))
        return mac.doFinal(info.encodeToByteArray() + byteArrayOf(1))
    }
    private fun x25519(priv: PrivateKey, pubRaw: ByteArray): ByteArray {
        val x509 = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00) + pubRaw
        val pub = KeyFactory.getInstance("X25519", "BC").generatePublic(X509EncodedKeySpec(x509))
        return javax.crypto.KeyAgreement.getInstance("X25519", "BC").apply {
            init(priv); doPhase(pub, true)
        }.generateSecret()
    }
    override fun sealTo(recipientXPubB64: String, plaintext: ByteArray): Map<String, String> {
        val eph = KeyPairGenerator.getInstance("X25519", "BC").generateKeyPair()
        val key = hkdf(x25519(eph.private, b64d(recipientXPubB64)), "mqtt-chat-seal-v1")
        val nonce = randomBytes(12)
        return mapOf("eph" to b64e(eph.public.encoded.takeLast(32).toByteArray()),
            "nonce" to b64e(nonce), "ct" to b64e(aesGcmEncrypt(key, nonce, ByteArray(0), plaintext)))
    }
    override fun openSealed(sealed: Map<String, String>): ByteArray {
        val key = hkdf(x25519(x.private, b64d(sealed["eph"]!!)), "mqtt-chat-seal-v1")
        return aesGcmDecrypt(key, b64d(sealed["nonce"]!!), ByteArray(0), b64d(sealed["ct"]!!))
    }
    override fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.GCMParameterSpec(128, nonce))
            if (aad.isNotEmpty()) updateAAD(aad)
        }.doFinal(plaintext)
    override fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray =
        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.GCMParameterSpec(128, nonce))
            if (aad.isNotEmpty()) updateAAD(aad)
        }.doFinal(ciphertext)
    override fun randomBytes(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
}

actual fun platformClientCrypto(): ClientCrypto = JvmClientCrypto()
actual fun platformClientCrypto(edPrivB64: String, xPrivB64: String): ClientCrypto =
    JvmClientCrypto(edPrivB64, xPrivB64)

class HiveMqClientTransport : ClientTransport {
    private var client: Mqtt3AsyncClient? = null
    private var handler: ((String, String) -> Unit)? = null
    override suspend fun connect(host: String, port: Int, clientId: String, username: String?, password: String?) {
        val b = MqttClient.builder().useMqttVersion3().identifier(clientId).serverHost(host).serverPort(port)
        if (port == 8883) b.sslWithDefaultConfig()
        client = b.buildAsync()
        client!!.toAsync().subscribeWith() // no-op keep type
        val connect = client!!.connectWith().cleanSession(true)
        if (username != null) connect.simpleAuth().username(username)
            .password(password!!.encodeToByteArray()).applySimpleAuth()
        connect.send().join()
    }
    override fun subscribe(topic: String) {
        client?.subscribeWith()?.topicFilter(topic)?.qos(MqttQos.AT_LEAST_ONCE)
            ?.callback { handler?.invoke(it.topic.toString(), String(it.payloadAsBytes)) }?.send()
    }
    override fun publish(topic: String, payload: String) {
        client?.publishWith()?.topic(topic)?.payload(payload.encodeToByteArray())
            ?.qos(MqttQos.AT_LEAST_ONCE)?.send()
    }
    override fun onMessage(handler: (String, String) -> Unit) { this.handler = handler }
    override fun disconnect() { client?.disconnect() }
}

actual fun platformClientTransport(): ClientTransport = HiveMqClientTransport()

/** Client SQLite (JVM). Schema mirrors Python client db. */
class JdbcClientStore(dbPath: String) : ClientStore {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$dbPath")
    init {
        conn.createStatement().use { st ->
            st.executeUpdate("CREATE TABLE IF NOT EXISTS me(user_id TEXT, nickname TEXT)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS rooms(room_id TEXT PRIMARY KEY, name TEXT, room_key TEXT)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS peers(user_id TEXT PRIMARY KEY, nickname TEXT, ed_pub TEXT, x_pub TEXT)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS messages(msg_id TEXT PRIMARY KEY, room_id TEXT, sender TEXT, ts INT, text TEXT)")
        }
    }
    private fun exec(sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }; ps.executeUpdate()
        }
    }
    private fun query(sql: String, vararg args: Any?): List<List<Any?>> =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            val rs = ps.executeQuery(); val out = mutableListOf<List<Any?>>()
            while (rs.next()) out.add((1..rs.metaData.columnCount).map { rs.getObject(it) })
            out
        }
    override fun saveMe(userId: String, nickname: String) { exec("DELETE FROM me"); exec("INSERT INTO me VALUES (?,?)", userId, nickname) }
    override fun me() = query("SELECT user_id,nickname FROM me").firstOrNull()
        ?.let { (it[0] as String) to (it[1] as String) }
    override fun saveRoom(roomId: String, name: String, roomKeyB64: String) =
        exec("INSERT OR REPLACE INTO rooms VALUES (?,?,?,?)", roomId, name, roomKeyB64)
    override fun roomKey(roomId: String) =
        query("SELECT room_key FROM rooms WHERE room_id=?", roomId).firstOrNull()?.get(0) as? String
    override fun rooms() = query("SELECT room_id,name FROM rooms").map { (it[0] as String) to (it[1] as String) }
    override fun savePeer(peer: MemberInfo) =
        exec("INSERT OR REPLACE INTO peers VALUES (?,?,?,?)", peer.userId, peer.nickname, peer.edPubB64, peer.xPubB64)
    override fun peer(userId: String) = query("SELECT user_id,nickname,ed_pub,x_pub FROM peers WHERE user_id=?", userId)
        .firstOrNull()?.let { MemberInfo(it[0] as String, it[1] as String, it[2] as String, it[3] as String) }
    override fun saveMessage(msgId: String, roomId: String, sender: String, ts: Long, text: String) =
        exec("INSERT OR IGNORE INTO messages VALUES (?,?,?,?,?)", msgId, roomId, sender, ts, text)
    override fun history(roomId: String) =
        query("SELECT sender,text,ts FROM messages WHERE room_id=? ORDER BY ts,rowid", roomId)
            .map { Triple(it[0] as String, it[1] as String, (it[2] as Number).toLong()) }
}

actual fun platformClientStore(dbPath: String): ClientStore = JdbcClientStore(dbPath)

actual fun nowSeconds(): Long = System.currentTimeMillis() / 1000
