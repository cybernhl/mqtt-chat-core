package chat.shared

/** Crypto primitives (Ed25519 sign/verify, SHA-256). Same bottom layer as
 *  relay-sdk-core; actuals per platform. Identity model is replaceable. */
interface Crypto {
    fun sha256Hex(data: ByteArray): String
    fun verify(edPubB64: String, canonical: ByteArray, sigB64: String): Boolean
    fun sign(canonical: ByteArray): String          // server identity key
    val serverEdPubB64: String
    val serverFp: String
    fun randomToken(bytes: Int = 18): String
    fun randomId(prefix: String): String
}

expect fun platformCrypto(): Crypto

/** MQTT transport: init broker (announcement/control) + broker real (control). */
interface MqttTransport {
    suspend fun connectInit(host: String, port: Int)
    suspend fun connectReal(host: String, port: Int, username: String, password: String)
    fun publishInit(topic: String, payload: String, retain: Boolean = false)
    fun publishReal(topic: String, payload: String)
    fun onServerInbox(handler: (payload: String, viaReal: Boolean) -> Unit)
    fun disconnect()
}

/** Persistence. SQLite actuals to be wired per platform; in-memory for now. */
interface Store {
    fun putUser(user: User); fun user(userId: String): User?; fun users(): List<User>
    fun putDevice(device: Device); fun device(fp: String): Device?
    fun putInvite(codeHash: String, expires: Long)
    fun invite(codeHash: String): Pair<Long, Boolean>?   // expires, used
    fun markInviteUsed(codeHash: String)
    fun putRoom(room: Room); fun rooms(): List<Room>
    fun addMember(roomId: String, userId: String)
    fun isMember(roomId: String, userId: String): Boolean
    fun memberIds(roomId: String): List<String>
    fun deviceByUser(userId: String): Device? = null
    fun meta(key: String): String? = null
    fun putMeta(key: String, value: String) {}
}

class InMemoryStore : Store {
    private val users = mutableMapOf<String, User>()
    private val devices = mutableMapOf<String, Device>()
    private val invites = mutableMapOf<String, Pair<Long, Boolean>>()
    private val rooms = mutableMapOf<String, Room>()
    private val members = mutableMapOf<String, MutableSet<String>>()
    override fun putUser(user: User) { users[user.userId] = user }
    override fun user(userId: String) = users[userId]
    override fun users() = users.values.toList()
    override fun putDevice(device: Device) { devices[device.fp] = device }
    override fun device(fp: String) = devices[fp]
    override fun putInvite(codeHash: String, expires: Long) { invites[codeHash] = expires to false }
    override fun invite(codeHash: String) = invites[codeHash]
    override fun markInviteUsed(codeHash: String) { invites[codeHash]?.let { invites[codeHash] = it.first to true } }
    override fun putRoom(room: Room) { rooms[room.roomId] = room }
    override fun rooms() = rooms.values.toList()
    override fun addMember(roomId: String, userId: String) { members.getOrPut(roomId) { mutableSetOf() }.add(userId) }
    override fun isMember(roomId: String, userId: String) = members[roomId]?.contains(userId) == true
    override fun memberIds(roomId: String) = members[roomId]?.toList() ?: emptyList()
    override fun deviceByUser(userId: String) = devices.values.firstOrNull { it.userId == userId && !it.revoked }
    private val metaMap = mutableMapOf<String, String>()
    override fun meta(key: String) = metaMap[key]
    override fun putMeta(key: String, value: String) { metaMap[key] = value }
}

expect fun platformStore(dbPath: String): Store
expect fun platformTransport(): MqttTransport
