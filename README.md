# mqtt-chat-core

MQTT 聊天（relay 式）共用核心：KMP 模組。
protocol、ClientCore、ClientSession、crypto/MQTT/SQLite actual
（JVM/Android 已接，iOS stub）。client 以 git submodule 掛在 `core/`。
原語（Ed25519/X25519/HKDF/AES-GCM）與 relay-sdk-core 同規格，長期抽換 depend。
