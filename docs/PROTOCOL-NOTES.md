# 无线 CarPlay 发送端协议笔记

> 本文整理 OnceCar（Android 手机作为无线 CarPlay 发送端）的协议分层、关键帧格式、AirPlay 会话规则及别克 E5（B233 / Cinemo）等真车兼容要点，供排查协议与实车问题对照。

---

## 1. 角色与认证模型

| 维度 | 接收端（车机） | 发送端（OnceCar / 手机） |
| --- | --- | --- |
| 承担者 | 支持无线 CarPlay 的车机（如别克 E5 B233） | 本应用 |
| 是否需要 Apple 签名芯片 | 是（车机持 MFi 证书/芯片供手机侧验证） | 否 |
| 是否校验对端身份 | 否（iAP2 认证为单向） | 发送端发起 MFi 挑战并接收车机应答 |

iAP2 认证为单向：手机向车机发挑战（`0xAA00` 段），车机完全信任手机回传的认证结果，因此发送端不需要 Apple 签名材料。

---

## 2. 分层结构（自底向上）

```
┌────────────────────────────────────────────────────────┐
│ AirPlay 主会话：加密 RTSP 控制 + H.264 视频 + UDP 音频 + HID │
│   承载：车机 Wi-Fi 热点 TCP / UDP（端口来自 0x4301 / mDNS） │
├────────────────────────────────────────────────────────┤
│ mDNS / Bonjour：车机广播 _airplay._tcp；手机广播            │
│   _carplay-ctrl._tcp（车机反连邀请）与 _device-info._tcp     │
├────────────────────────────────────────────────────────┤
│ iAP2 控制会话（CSM）：0x4040 分帧 + TLV 参数体               │
├────────────────────────────────────────────────────────┤
│ iAP2 链路层：FF55 检测标记 / FF5A 数据帧 + 双校验和          │
│   承载：蓝牙 RFCOMM（初始握手） / AirPlay 事件隧道（Wi-Fi 后）│
└────────────────────────────────────────────────────────┘
```

---

## 3. iAP2 链路层

数据帧格式（大端，9 字节头 + 载荷 + 1 字节载荷校验和）：

```
FF 5A | u16 总长 | u8 控制 | u8 seq | u8 ack | u8 会话ID | u8 头校验和 | 载荷 | u8 载荷校验和
```

- **握手标记**：双方交换 `FF 55 02 00 EE 10`（DETECT）后进入 SYN 协商（`control=0x80`，携带链路参数与会话描述符表）。
- **会话表回显**：若车机主动发 SYN 声明会话表（例如 `{1:control, 2:EA}` 或 `{10:control, 11:EA, 12:FileTransfer}`），发送端必须 ACK 并原样回显该会话表，后续 CSM 须使用协商出的控制会话 ID。
- **控制位**：`SYNC=0x80`、`ACK=0x40`、`EAK=0x20`、`RST=0x10`。序号 `u8` 回绕，数据帧通常带 `ACK` 捎带确认。
- **校验和**：字节和的补码（含校验和字节在内 `mod 256 == 0`），包头与载荷分别计算。
- **无线参数**：典型无线链路 `maxOutgoing=4`、`controlSessionVersion=2`、保留 ACK；大帧按对端 `maxLength` 分片由 CSM 增量重组。
- **虚拟 iAP2 隧道**：事件通道 `iAPSendMessage.data` 承载完整链路层字节流；收到车机 DETECT 应按状态机应答，不可重复发 DETECT 把对端打回检测态。

对应代码：`iap2/Iap2LinkEngine.kt`。

---

## 4. CSM 分帧与 TLV

```
帧头：0x4040 | u16 总长（含 6 字节头）| u16 消息 ID | 参数体（大端，无额外校验和）
参数：u16 参数总长（含 4 字节头）| u16 参数 ID | 参数值（可嵌套子 TLV）
```

- 字符串为 UTF-8，通常以 NUL 结尾。**注意**：部分车机在地址字段做定长 NUL 填充（例如 IPv4 17 字节、IPv6 47 字节尾部多字节 `\0`），解析时必须剥离**全部尾部 NUL**（`rstrip(0)`），不能只截掉 1 字节。

对应代码：`iap2/Iap2Csm.kt`。

---

## 5. 蓝牙 RFCOMM 与无线控制时序

- **RFCOMM UUID**：
  - 手机（发送端）监听：`00000000-deca-fade-deca-deafdecacafe`
  - 车机（配件端）服务：`00000000-deca-fade-deca-deafdecacaff`
- **蓝牙配置文件约束**：部分车机在 HFP/A2DP 处于已连接态时不开放无线 CarPlay iAP2 服务窗口；发起 iAP2 前需先断开音频/通话 Profile，仅保留系统级蓝牙配对与 iAP2 RFCOMM。配对和推流期间禁止中途关闭 RFCOMM 控制会话。
- **典型控制时序**：
  1. 链路层 SYN/ACK 建立 → 手机发 `StartIdentification (0x1D00)` → 车机回 `IdentificationInformation (0x1D01)` → 手机回 `IdentificationAccepted (0x1D02)`。
  2. MFi 认证（`0xAA00` 段）：不同车机接受的挑战长度不同（32B / 20B / 16B），需按 `0x1D01` 车机身份持久化成功/静默/拒绝记录（`MfiLengthMemory`），避免每次固定盲等或触发拆链。
  3. Wi-Fi 凭据：`RequestAccessoryWiFiConfiguration (0x5702)` → `AccessoryWiFiConfiguration (0x5703)`（明文 TLV 含 SSID、密码、信道与安全类型：`0=None, 1=WEP, 2=WPA/WPA2, 3=WPA3过渡, 4=WPA3`）。
  4. 手机通过 `WifiNetworkSpecifier` 加入车机热点，并在绑网后通过 mDNS 发现 `_airplay._tcp`；同时发送 `CarPlayAvailability (0x4300)`、`WirelessCarPlayUpdate (0x4E0D)`、`DeviceTransportIdentifier (0x4E0E)`（其中 `0x4300` / `0x4E0E` 采用发后不强等 ACK 防止车机拆链）。
  5. 车机返回 `CarPlayStartSession (0x4301)`（IP / AirPlay 端口 / 设备标识 / 公钥 / `sourceVersion`）。`0x4301` 可能晚到，必须在保活读取循环中作为生命周期事件实时解析并热更新端点；推流已运行时忽略冗余 `0x5703` / `0x4301`。
  6. 车机发起 `StartHID (0x6800)`、NowPlaying 订阅（`0x5000` / `0x5001`）及专辑封面文件传输（File Transfer v2，会话 12）。

`0x1D01` 常用参数 ID：`0=name`、`1=modelIdentifier`、`2=manufacturer`、`3=serialNumber`、`4=firmwareVersion`、`5=hardwareVersion`、`6=车机发出消息 ID 列表`、`7=车机接收消息 ID 列表`、`17=蓝牙传输组件`、`18=HID 组件`、`24=无线 CarPlay 组件`。读取参数 6 可跳过车机未声明的消息盲等。

---

## 6. mDNS / Bonjour

- **车机广播 `_airplay._tcp`**：TXT 包含 `deviceid`、`features`（低32,高32）、`flags`、`model`、`srcvers`、`protovers`、`pi`、`pk`（部分车机不带 `pk`）。
- **手机广播 `_carplay-ctrl._tcp`**：TXT 携带 `id=<真实蓝牙MAC>` 与发送端 `srcvers`；同时广播 `_device-info._tcp`。
- 手机连接启动阶段即发布 `_carplay-ctrl._tcp`，车机发现后反连 `GET /ctrl-int/1/connect` 发出建链邀请。
- 端点地址优选统一走 `net/EndpointHosts`（IPv4 → 全局 IPv6 → 带 scope 的链路本地 IPv6），不可用 `contains('.')` 粗暴判断地址有效性；视频、音频与事件通道复用配对真正连通的 `activeHost`。

---

## 7. AirPlay 主会话与加密

### 7.1 配对与老车机分代兼容
- **HomeKit 时代车机**（`_airplay._tcp` `features` 含 bit38 `HK_PAIRING_AND_ENCRYPT`）：走 `pair-setup` / `pair-verify`（请求头需带 `Content-Type: application/pairing+tlv8`、`X-Apple-HKP: 2`，`pair-verify` 追加 `X-Apple-PD: 1`），建立 ChaCha20-Poly1305 加密 RTSP 控制通道与事件通道。
- **pre-HomeKit 老车机**（如 CarPlay 210.81，无 bit38）：使用 `et=1`（NONE）明文控制/事件会话，屏幕流采用 **AES-128-CTR 全零会话密钥**派生（密钥流须跨帧连续，不可逐帧重建实例）。TXT 缺失时按未知处理，保持默认配对路径。

### 7.2 RTSP 控制通道与 bplist 约束
- **异步读写**：RTSP 控制连接必须由独立读线程解密并按 `CSeq` 投递响应，防止音频 `SETUP` 等耗时 2 秒以上的请求阻塞 1 秒一次的 `/feedback` 心跳。
- **控制密文帧 MTU**：单帧明文上限为 **1422 字节**（`1440 - 2B AAD - 16B tag`），超过上限会被严格车机判为 `PayloadTooBig`。
- **BinaryPlist 编码硬约束**：
  1. 根对象必须位于字节偏移 8（`makeRootFirst`），兼容不读取 trailer `topObject` 的固件；
  2. 整数必须按**有符号**范围选择字节宽度（避免 `32768..65535` 端口值被误编为 2 字节导致对端读出负数）。
- **会话级 `SETUP`**：初始 URI 使用相对路径 `/setup`；`deviceID` 必须填写本机真实蓝牙 MAC（部分接收端按所选设备 MAC 过滤，不匹配返回 `403`）；`SETUP` 前发送 `modesChanged` 资源声明并启动 TimingServer（RTCP NTP `0xD2`/`0xD3`）。非 `200` 响应须主动关闭控制通道。

### 7.3 三条独立存活心跳（缺一不可）
1. **UDP keepAlive**：每 **5s** 向车机 `keepAlivePort` 发 4 字节 ping（必须明显短于车机 10s 看门狗，避免调度抖动压线超时）。
2. **RTSP `/feedback`**：每 **1s** 在加密控制通道发送 `POST /feedback`（同时返回音频播放时间戳 `rxTs`）。
3. **屏幕数据口 keepAlive 帧**：每 **1s** 在视频 TCP 通道发送 128B 明文头（`opcode=2` 空体，或 `/info.keepAliveSendStatsAsBody=true` 时 `opcode=5` 统计体）。**持续推流期间也必须发送**，且不加密、不消耗 ChaCha 帧 nonce。

---

## 8. 视频流、音频流与 HID

### 8.1 屏幕视频流（`type=110`）
- **帧头格式**（128 字节明文头 + 载荷）：
  - `VideoConfig`（发送 avcC/SPS/PPS）：偏移 6 `small_param[1]` 须置 `ScreenFlag::Encrypted (0x04)`；偏移 8..16 `params[0]` 置 0；偏移 16 `params[1]` 写入 `(width, height)` 两个 **`f32 LE`**（严格解码器依赖该字段初始化画布，缺失会导致会话正常但整屏黑）。
  - `VideoFrame`：仅对 `opcode=VideoFrame` 加密载荷（已配对走 ChaCha20-Poly1305，未配对走连续 AES-128-CTR）。
- 流宽高必须对齐偶数（H.264 4:2:0）。

### 8.2 音频通道（`type=100`）
- **建立顺序**：必须严格按 `屏幕 SETUP → 连数据口 → RECORD → 视频起流 → 音频 SETUP → 补发 RECORD` 执行。音频 `SETUP` 在车机侧常耗时 2 秒以上，若排在首次 `RECORD` 前会触发屏幕流激活看门狗导致整轮拆链。
- **通路与格式选择**：全量解析 `/info` 的 `audioFormats`，优先选 `audioType="media"`（避免选到不接播放通路的 `compatibility`），格式优先 PCM 48kHz 立体声（`1<<15`），回落 44.1kHz（`1<<11`），延迟取同档 `outputLatencyMicros`。
- **RTP 线格式（UDP）**：
  ```
  [RTP 头 12B][ChaCha20-Poly1305 密文 + 16B tag][8B 小端 nonce]
  PT=100 | SSRC=0 | 每包 352 样本帧（大端 s16）| AAD=头字节 4..12 | nonce=4B零+8B小端递增
  ```
  流密钥由 `HKDF(shared, "DataStream-Salt<音频 connId>", "DataStream-Output-Encryption-Key")` 派生。
- **长途时钟漂移控制**：利用 `/feedback` 64 位 `rxTs` 去锯齿估算车机端真实缓冲水位，结合 `±300 ppm` 流式微重采样、节拍器晶振微差吸收、`-1.4 dB` 防削波余量与欠载应急快追维持长途音质稳定。

### 8.3 双向事件通道与 HID
- 事件通道为双向 RTSP：车机来向请求须立即加密回 `200 OK`；手机发往车机的 `POST /command`（如 `hidSetInputMode`）必须走事件通道连接。
- 武装 HID 时按 `/info` `hidDevices[].uuid` 保留原始类型（字符串或整数）。
- **描述符驱动解析**：触摸设备以 Digitizer (`0x0D`) + X/Y 16-bit 判定，按 Contact Identifier (`0x09 0x22`) 出现次数区分单指与多槽格式；方向盘媒体键（Consumer Control）的 1 字节报告值为 Usage 数组下标（HID Array 语义），非 Usage ID。禁止按车机型号或报文长度硬编码。

---

## 9. 别克 E5（B233 / SA8155 / Cinemo）实车要点

- **HID 触摸归一化**：B233 上报逻辑触摸坐标需结合屏幕与视口比例归一化，详见 [`BUICK-E5-T57-TOUCH-HID-NORMALIZATION.md`](BUICK-E5-T57-TOUCH-HID-NORMALIZATION.md)。
- **切屏 / 360 环视单流重建禁忌**：当车机因 360 环视或切回原车菜单借走屏幕（`BORROW` / `TAKE`）后再次归还（`UNBORROW` / `requestUI`）时，仅拆建 `type=110` 屏幕流（`TEARDOWN(110)` → `SETUP(110)` → `VideoConfig` → 延迟 400ms 二次补发关键帧），**绝不能重发会话级 `RTSP RECORD`**。B233（Cinemo `srcvers=450.14`）在已活跃会话中收到重复 `RECORD` 会立即触发 `changeModes req=[screen:TAKE]` + `StopHID` + `DETECT`，把 CarPlay 踢回原车界面。
- **连接退避与 DETECT 恢复**：连续无响应握手时采用指数退避防止蓝牙/iAP2 死循环；收到车机侧 `DETECT` 复位时按状态机干净重协商。
- **VPN 共存**：手机运行 `sing-box` 时开启「允许绕过 VPN（Allow Bypass）」即可在开启 VPN 状态下正常绑定车机热点建链。
