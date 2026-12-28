# Rust 連結 MQTT 開源方案評比

> 查核日期：2026-12-28（Asia/Taipei）
>
> 範圍：以「Rust 程式當 client，連既有 MQTT broker」為主；自架 broker 與 codec／sans-I/O 協定層另外列在後段，避免混為一談。
>
> 驗證狀態：本文是依 crates.io、lib.rs、docs.rs 與各專案文件做的桌面查核，尚未實跑連線、斷線重連或跨平台建置。版本、下載量與維護狀態會隨時間變動，正式選型前應再確認一次。

## 一句話結論

- 一般 Desktop／Server／Android／iOS 跨平台專案，先選 **rumqttc 0.25.1 鎖版**。
- 需要離線持久化與最完整的 MQTT 功能，選 **paho-mqtt 0.14.2**，但要接受 C 函式庫的建置成本與 EPL-2.0 授權。
- 新專案且確定只用 MQTT 5、QoS 0/1，**mqtt-glide 0.6.1** 的 API 設計最好，但專案還新，實際採用量低。
- ESP32／`no_std` 看 **rust-mqtt** 或 **minimq**。
- 自架正式 broker 先看 **RMQTT**；rumqttd 只支援 MQTT 3.1.1，適合測試或輕量 edge。

## 評比總表（client）

| 方案 | 協議與傳輸 | 優點 | 主要風險 | 綜合 |
|---|---|---|---|---|
| [rumqttc](https://lib.rs/crates/rumqttc) 0.25.1 | MQTT 3.1.1／5、QoS 0–2；TCP、TLS、WebSocket、HTTP proxy；Tokio async＋sync API | 純 Rust、不用 C MQTT 函式庫；使用量最大，lib.rs 列約 1.3M 下載量級；跨平台與 FFI 包裝相對容易。TLS 可選 rustls 或 native-tls，WebSocket／proxy 都是 feature | 原專案維護明顯放慢：0.25.1 是 2025-11-21 發布，2026 年 main 幾乎沒動。EventLoop 要自己 poll，慢消費者處理不好會影響 keepalive | **4.5/5** |
| [rumqttc-next](https://crates.io/crates/rumqttc-next)／v4-next／v5-next | 延續 rumqttc，分拆 MQTT 3.1.1 與 5；TLS、WebSocket、proxy、SCRAM、session store 等功能較新 | 是目前活躍維護的 fork，API 大致延續 rumqttc；Apache-2.0 | 最新查到的是 0.35.1-alpha（2026-12-24）；0.34 stable 曾有 broker 已死卻沒偵測到的問題，alpha 版才修好該情境。現在上正式環境要自己做斷線測試 | **3.5/5** |
| [paho-mqtt](https://lib.rs/crates/paho-mqtt) 0.14.2 | MQTT 3.1／3.1.1／5、QoS 0–2；TCP、TLS/ALPN、WebSocket、proxy、Unix socket；async、token、sync 三種 API | 功能最完整：自動重連、offline buffering、檔案／記憶體 persistence、HA；async 不綁 Tokio。2026-12-21 仍有新版 | 本質是 Eclipse Paho C library 的 Rust wrapper，不是純 Rust；建置通常牽涉 CMake、OpenSSL，Android／iOS／交叉編譯最麻煩。授權是 EPL-2.0，要確認是否符合散布方式。官方說純 Rust 重寫版預計 2026 年底，但目前 0.14.2 仍是 C wrapper | **4/5** |
| [mqtt-glide](https://crates.io/crates/mqtt-glide) 0.6.1 | 只支援 MQTT 5、QoS 0/1；TCP、TLS、WebSocket、HTTP proxy | API 最現代：不用自己 poll EventLoop，cloneable handle 直接 publish；QoS 1 訊息進你的 queue 後才送 PUBACK，背壓語意清楚。也有 request/response、shared subscription、enhanced auth、內建測試 broker | 明確不做 MQTT 3.1.1 與 QoS 2；未確認的 QoS 1 只存在記憶體，process 重啟就沒了。版本還在 0.6，實際採用量遠不如 rumqttc | **4/5，潛力最高** |
| [mqtt5](https://lib.rs/crates/mqtt5) | MQTT 5／3.1.1；client＋broker；TCP、TLS、WebSocket、QUIC | 一包全有：client、broker、認證、bridging、自動重連、offline queue | 功能面很大，但採用量低；lib.rs 當時只列 5 個 crate 使用、每月約 3.7K 下載，而且 63 個 release 中有 30 個 breaking。QUIC 也不是一般 broker 都支援的標準接法 | **3/5** |
| [ntex-mqtt](https://docs.ntex.rs/15-mqtt.html) | MQTT 3.1.1／5、QoS 0–2；client＋server；TLS、WebSocket | 如果本來就在用 ntex framework，整合自然；同一個 server 可同時接受 v3/v5 | 被 ntex 的 service／pipeline 模型綁住；只為了連 broker 而引入整套 framework 不划算 | **3/5，ntex 專案限定** |
| [rust-mqtt](https://lib.rs/crates/rust-mqtt) 0.6.0 | `no_std` async、只支援 MQTT 5、QoS 0–2；transport 自己接 `embedded-io-async` | 嵌入式首選之一；宣稱 MQTT 5 feature complete，含 Will、flow control、session recovery、手動 ACK。ESP32 生態已有實際使用 | 沒有 MQTT 3.1.1；TLS、TCP、重連策略要自己組。拿來做一般 Desktop app 是自找麻煩 | **嵌入式 4.5/5** |
| [minimq](https://lib.rs/crates/minimq) 0.13.5 | `no_std`、no-alloc、async MQTT 5、QoS 0–2 | 固定 buffer、記憶體用量可控；keepalive、in-flight replay、session resume 都在 client 內，transport 與重連時機由外部控制 | API 與 buffer 模型較 opinionated；採用量約每月 1.2K，版本仍快速 breaking | **嵌入式 4/5** |
| [mqtt-async-client](https://lib.rs/crates/mqtt-async-client) 0.3.1 | MQTT 3.1.1；Tokio、TLS、WebSocket | API 簡單 | 最後版本是 2021 年，依賴的 rustls 也很舊。新專案直接淘汰 | **1/5** |

## 照場景選

### 跨平台 Rust core＋JNI／C ABI（Kotlin、Android、iOS、Desktop）

先用 **rumqttc 0.25.1 鎖版**，外面自己包一層 trait／driver task 隔離它。等 rumqttc-next 出非 alpha 版，並通過斷線、半開連線、session resume 測試，再評估遷移。

paho-mqtt 的 sync API 雖然好包 FFI，但每個平台都要處理 C library 與 OpenSSL，長期成本最高。

### 只連自己控制的 MQTT 5 broker，QoS 1 足夠

可以認真試 **mqtt-glide**。它的「訊息進 queue 才 ACK」與不用 poll EventLoop，對 relay／API 轉發型程式特別合適。

上線前至少自己測四種情況：

1. broker 直接消失。
2. 網路半開（連線看似存在、實際不通）。
3. 慢消費者塞滿 queue。
4. process 重啟後未確認訊息如何處理。

### 訊息不能掉，process 重啟後也要續傳

選 **paho-mqtt**，因為它有現成的 persistence 與 offline buffering。rumqttc／mqtt-glide 多半要自己補持久化佇列。

### ESP32／MCU

先 **rust-mqtt**；記憶體必須完全固定、不能 alloc，再看 **minimq**。

### 已經在用 ntex framework

才考慮 **ntex-mqtt**；否則不要為了 MQTT 引入整套 framework。

## 不要混進來的：codec／sans-I/O 協定層

以下不是拿來就能連 broker 的完整 client，而是封包編解碼或協定狀態機。除非要自己寫 session、重連與 QoS 狀態機，否則不用選：

- `mqttbytes`：rumqtt 家族的封包 codec。
- [mqttrs](https://crates.io/crates/mqttrs)：MQTT 3.1.1 codec，可 `no_std`，MQTT 5 仍是規劃。
- [mqtt-protocol-core](https://lib.rs/crates/mqtt-protocol-core)：sans-I/O，支援 MQTT 5／3.1.1，可用來做 client 或 broker，但 I/O 與連線管理要自己接。

## 如果要的是 Rust broker

| 方案 | 定位 | 注意事項 |
|---|---|---|
| [RMQTT](https://github.com/rmqtt/rmqtt) | 功能最完整：MQTT 3.1／3.1.1／5、QoS 0–2、cluster、AUTH/ACL、TLS、WebSocket、QUIC，也能以 library mode 嵌入 Rust 程式 | 自架正式 broker 先看它；功能多，部署與設定也相對重 |
| rumqttd | 可嵌入、簡單，適合測試或輕量 edge | broker 只支援 MQTT 3.1.1，不支援 MQTT 5；persistence 與 auth/ACL 偏弱，不適合多租戶正式服務 |
| mqtt5 broker | client＋broker 一包，含認證、bridging | API 變動快、採用量低，正式使用前要自行壓測與做相容性測試 |
| ntex-mqtt server | ntex framework 內的 MQTT server，可同時接受 v3/v5 | 綁 ntex 模型；已有 ntex 架構才優先 |

## 選型前檢查清單

- [ ] broker 只支援 MQTT 3.1.1，還是已支援 MQTT 5？
- [ ] 需要 QoS 2 嗎？需要的話 mqtt-glide 直接出局。
- [ ] 連線方式是 TCP 1883、TLS 8883、WebSocket／WSS 443，還是要走 HTTP proxy？
- [ ] 斷線期間 publish 的訊息要 queue、直接失敗，還是持久化到磁碟？
- [ ] process 重啟後要不要 resume session、重送未確認訊息？
- [ ] 目標平台有哪些：Windows、macOS、Linux、Android、iOS、ESP32／MCU？
- [ ] TLS 用 rustls、native-tls，還是平台憑證庫？自簽 CA／mTLS 怎麼處理？
- [ ] 授權是否可接受：Apache-2.0、MIT/Apache，或 paho-mqtt 的 EPL-2.0？
- [ ] 是否已實測：broker 消失、網路半開、慢消費者、session resume、QoS 1/2 重送？

## 參考連結

- rumqttc：https://lib.rs/crates/rumqttc
- rumqttc-next：https://crates.io/crates/rumqttc-next
- paho-mqtt：https://lib.rs/crates/paho-mqtt
- mqtt-glide：https://crates.io/crates/mqtt-glide
- mqtt5：https://lib.rs/crates/mqtt5
- ntex-mqtt：https://docs.ntex.rs/15-mqtt.html
- rust-mqtt：https://lib.rs/crates/rust-mqtt
- minimq：https://lib.rs/crates/minimq
- mqtt-async-client：https://lib.rs/crates/mqtt-async-client
- RMQTT：https://github.com/rmqtt/rmqtt
- mqttrs：https://crates.io/crates/mqttrs
- mqtt-protocol-core：https://lib.rs/crates/mqtt-protocol-core
