package chat.shared

// TODO iOS actuals: CryptoKit Ed25519, SQLite via cinterop, MQTT client.
actual fun platformCrypto(): Crypto = TODO("iOS crypto not wired yet")
actual fun platformStore(dbPath: String): Store = TODO("iOS store not wired yet")
actual fun platformTransport(): MqttTransport = TODO("iOS transport not wired yet")

actual fun platformClientCrypto(): ClientCrypto = TODO("iOS client crypto not wired yet")
actual fun platformClientTransport(): ClientTransport = TODO("iOS client transport not wired yet")
actual fun platformClientStore(dbPath: String): ClientStore = TODO("iOS client store not wired yet")

actual fun nowSeconds(): Long = 0 // TODO iOS NSDate

actual fun platformClientCrypto(edPrivB64: String, xPrivB64: String): ClientCrypto = TODO("iOS client crypto not wired yet")