package chat.shared

/** Wire protocol shared by server / web client / Android client.
 *  Mirrors the verified Python prototype (mqtt-chat-prototype). */
object Topics {
    const val ANNOUNCE = "chat/v1/announce"
    const val SERVER_INBOX = "chat/v1/server/inbox"
    fun ctl(userOrFp: String) = "chat/v1/ctl/$userOrFp/in"
    fun room(roomId: String) = "chat/v1/room/$roomId"
    fun presence(userId: String) = "chat/v1/presence/$userId"
}

data class Announcement(
    val epoch: Long,
    val brokerRealHost: String,
    val brokerRealPort: Int,
    val serverFp: String,
    val ts: Long,
    val exp: Long,
    val sig: String,
)

data class User(val userId: String, val nickname: String)
data class Device(val fp: String, val userId: String, val edPubB64: String, val xPubB64: String, val revoked: Boolean = false)
data class Room(val roomId: String, val name: String, val creator: String, val kind: String = "group")
data class MemberInfo(val userId: String, val nickname: String, val edPubB64: String, val xPubB64: String)
data class BrokerCreds(val host: String, val port: Int, val username: String, val password: String, val expires: Long)

sealed interface ServerResult {
    data class Registered(val userId: String) : ServerResult
    data class Challenge(val nonce: String) : ServerResult
    data class Creds(val creds: BrokerCreds) : ServerResult
    data class RoomCreated(val roomId: String, val name: String) : ServerResult
    data class Members(val roomId: String, val members: List<MemberInfo>) : ServerResult
    data class Error(val message: String) : ServerResult
}
