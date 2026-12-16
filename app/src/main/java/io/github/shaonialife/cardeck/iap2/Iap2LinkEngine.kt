package io.github.shaonialife.cardeck.iap2

import java.io.ByteArrayOutputStream

/**
 * iAP2 链路引擎（发送端实现；链路层协议对称，本实现按「发起方」工作）。
 *
 * 握手（无线模式，手机为发起方——DiPlay/xcertplay 的 openWireless 以
 * initiateNegotiation=false 等待手机发起）：
 *  1. start() 发送 marker `FF 55 02 00 EE 10`，随即发送同步包（FF5A 帧，
 *     control=0x80，载荷 = SynchronizationPayload）
 *  2. 对端收到 marker 后进入协商并发送自己的同步包；双方收到同步包即回 ACK
 *  3. 协商状态下收到 ACK 即进入 NORMAL（控制会话 10 可用）
 *
 * 数据帧：control=0x40（捎带 ACK），seq=发送序号（u8 回绕，初始 99），
 * ack=已按序收到的最新序号，sessionId=10。对端 marker 会被帧头扫描自然丢弃。
 *
 * 协议语义参照 reference/xcertplay transport/Iap2LinkEngine.kt（独立重写）。
 * 简化项（RFCOMM 为可靠有序流）：不做乱序缓冲与主动 EAK，保留重复帧检测、
 * 发送窗口与重传计时。
 */
class Iap2LinkEngine(
    private val maxOutgoing: Int = 4,
    private val retransmissionTimeoutMillis: Long = 4_000L,
    private val maxRetransmissions: Int = 4,
) {
    enum class State { IDLE, NEGOTIATING, NORMAL, DEAD }

    data class SessionDescriptor(
        val id: Int,
        val kind: Int,
        val version: Int,
    )

    data class SynchronizationPayload(
        val maxOutgoing: Int,
        val maxLength: Int,
        val retransmissionTimeoutMillis: Int,
        val acknowledgementTimeoutMillis: Int,
        val maxRetransmissions: Int,
        val maxAcknowledgements: Int,
        val sessions: List<SessionDescriptor>,
    ) {
        fun encode(): ByteArray {
            val out = ByteArrayOutputStream(10 + sessions.size * 3)
            out.write(SYNCHRONIZATION_VERSION)
            out.write(maxOutgoing)
            writeU16(out, maxLength)
            writeU16(out, retransmissionTimeoutMillis)
            writeU16(out, acknowledgementTimeoutMillis)
            out.write(maxRetransmissions)
            out.write(maxAcknowledgements)
            sessions.forEach {
                out.write(it.id)
                out.write(it.kind)
                out.write(it.version)
            }
            return out.toByteArray()
        }

        companion object {
            fun decode(bytes: ByteArray): SynchronizationPayload? {
                if (bytes.size < 10 || u8(bytes[0]) != SYNCHRONIZATION_VERSION) return null
                val sessions = ArrayList<SessionDescriptor>()
                var offset = 10
                while (offset + 3 <= bytes.size) {
                    sessions +=
                        SessionDescriptor(
                            u8(bytes[offset]),
                            u8(bytes[offset + 1]),
                            u8(bytes[offset + 2]),
                        )
                    offset += 3
                }
                return SynchronizationPayload(
                    maxOutgoing = u8(bytes[1]),
                    maxLength = readU16(bytes, 2),
                    retransmissionTimeoutMillis = readU16(bytes, 4),
                    acknowledgementTimeoutMillis = readU16(bytes, 6),
                    maxRetransmissions = u8(bytes[8]),
                    maxAcknowledgements = u8(bytes[9]),
                    sessions = sessions,
                )
            }
        }
    }

    sealed class Event {
        class Control(
            val bytes: ByteArray,
        ) : Event()

        class Dead(
            val reason: String?,
        ) : Event()
    }

    private class Packet(
        var sequence: Int,
        val payload: ByteArray,
        var retransmissions: Int = 0,
        var deadlineMillis: Long = 0,
        val awaitAck: Boolean = true,
        val isFileTransfer: Boolean = false,
        val fatalOnTimeout: Boolean = true,
    )

    var state: State = State.IDLE
        private set
    var peerSynchronization: SynchronizationPayload? = null
        private set

    private var sentSequence = INITIAL_SEQUENCE
    private var lastSentAcknowledged: Int? = null
    private var lastReceivedInOrder = 0

    /**
     * 采纳的对端控制会话 ID（收到对端 sync 载荷时确定）。
     * Audi 真车字节级实测（2026-10-09）：车机（MIB3）以发起方姿态发 SYN，声明
     * 会话表 {1:control, 2:EA}，手机回显其表后它以 **1 号会话**通信——
     * CSM 发在 10 号会被静默丢弃（链路层照常 ACK，极具迷惑性）。
     * 测试台 DiPlay/xcertplay 声明 10，采纳后与本表默认一致，行为不变。
     */
    private var adoptedPeerControlSessionId: Int? = null

    /** 采纳的对端 File Transfer 会话 ID 与版本号（B233 声明 id=2, kind=1, version=2）。 */
    private var adoptedPeerFileTransferSessionId: Int? = null
    private var adoptedPeerFileTransferVersion: Int = 2

    val fileTransferSessionId: Int? get() = adoptedPeerFileTransferSessionId
    val fileTransferVersion: Int get() = adoptedPeerFileTransferVersion
    val hasPeerFileTransfer: Boolean get() = adoptedPeerFileTransferSessionId != null

    /** 非致命文件传输包重传耗尽时回调（不会杀掉整条虚拟链路）。 */
    var onFileTransferTimeout: ((sequence: Int) -> Unit)? = null

    /** 采纳的对端 sync 载荷（协商回显/诊断用）。 */
    private var adoptedSynchronization: SynchronizationPayload? = null

    /**
     * 隧道（type-130）协商模式。DiPlay 的隧道链路引擎（Iap2LinkEngine.openTunnel，
     * initiateNegotiation=true）有两个硬性期望（2026-08 字节级对照源码）：
     *  1. 收到「ACK 但尚未收到对端 SYN」时立即判链路失败（die）——因此回显必须**先于**
     *     裸 ACK 发出（回显帧 control=SYN|ACK 自带确认位，一帧即可完成对端协商）；
     *  2. 其隧道为零 ACK 模式（maxRetransmissions=0/maxAcknowledgements=0），不会回
     *     任何 ACK——等待「对端 ACK」完成协商会死锁，回显即视为协商完成。
     * 默认 false：蓝牙（RFCOMM/事件通道）路径语义不变（Audi 需 ACK+回显、等最终 ACK）。
     */
    var echoFirst: Boolean = false

    /** 诊断：首次采纳对端会话表时回调（打印对端提议的会话表，便于真车排查）。 */
    var onPeerSynchronizationAdopted: ((SynchronizationPayload) -> Unit)? = null

    /** 诊断：丢弃未知会话 ID 的数据帧时回调（(sessionId, bytes)）。 */
    var onUnknownSessionData: ((Int, Int) -> Unit)? = null

    /**
     * EA 会话（2 号）数据帧回调：设置后 EA 帧不再被当作未知会话丢弃，
     * 而是交由此回调（事件通道虚拟链路上的触摸 HID 载体）。
     */
    var onEaData: ((bytes: ByteArray) -> Unit)? = null

    /** 诊断：每个入向链路帧的摘要（control/seq/ack/sessionId/载荷长度），真车排查用。 */
    var onFrameReceived: ((control: Int, sequence: Int, ack: Int, sessionId: Int, size: Int) -> Unit)? = null

    /** 诊断：每个出向链路帧的摘要（仅链路层帧，用于对照真车协商时序）。 */
    var onFrameSent: ((control: Int, sequence: Int, ack: Int, sessionId: Int, size: Int) -> Unit)? = null

    /** T20-B: ACK 推进与待重传序号快照，不包含控制消息内容。 */
    var onAcknowledgementProgress: ((ack: Int, pendingBefore: String, pendingAfter: String) -> Unit)? = null

    /** T36: 链路层 ACK 诊断；不包含业务载荷或热点凭据。 */
    var onLinkAckDiagnostic: ((String) -> Unit)? = null

    private var unknownSessionDropped = 0

    private val unacknowledged = ArrayList<Packet>()
    private val sendBacklog = ArrayDeque<Packet>()
    private val pendingEvents = ArrayDeque<Event>()
    private val pendingFileTransfers = ArrayDeque<ByteArray>()
    private val output = ByteArrayOutputStream()
    private val receive = ReceiveBuffer()

    private var markerDeadline: Long? = null
    private var syncDeadline: Long? = null
    /** T38: one-shot SYN probe on receiver-specific event links, never retransmitted. */
    private var synchronizationProbeSent = false
    private var retransmitDeadline: Long? = null

    val isDead: Boolean get() = state == State.DEAD

    /** 进入协商：发 marker + 同步包（发送端=发起方，不等待对端 marker）。 */
    fun start(nowMillis: Long) {
        if (state != State.IDLE) return
        state = State.NEGOTIATING
        appendOutput(MARKER)
        markerDeadline = nowMillis + MARKER_RESEND_MILLIS
        sendSynchronization()
        syncDeadline = nowMillis + SYNC_RESEND_MILLIS
    }

    /**
     * 应答者模式：只发 marker，**不发 SYN**——等对端（车机）自己发 SYN 再 ACK+回显。
     * 奥迪事件通道虚拟链路实测（2026-10-11）：车机发 marker 开场后由它发起 SYN；
     * 我们主动发 SYN（且被 500ms 重发洪水放大）会把车机 CarPlay 栈打懵——
     * 表现为事件通道再无响应、连蓝牙链路的 ACK 都停了。
     */
    fun startResponder(nowMillis: Long) {
        if (state != State.IDLE) return
        state = State.NEGOTIATING
        appendOutput(MARKER)
        markerDeadline = nowMillis + MARKER_RESEND_MILLIS
        // syncDeadline 保持 null：不主动发 SYN、不重发 SYN
    }

    /**
     * 静默进入协商（DETECT 语义，对照 catplay LinkLayer server 角色）：
     * 不发任何字节——对端（客户端）每 200ms 重发 DETECT，我们**收到一次回一次**、
     * 绝不主动重发（服务器重发 DETECT 会把客户端状态机打回 Detecting，
     * SYN 永远出不来——2026-10-11 事件通道实测）。
     */
    fun enterNegotiating() {
        if (state != State.IDLE) return
        state = State.NEGOTIATING
    }

    /**
     * T38 Buick experiment: after repeated DETECT with no peer SYN, offer one SYN without
     * starting the 500ms resend timer. The Audi responder path remains passive.
     * This is deliberately one-shot so a receiver rejecting initiator SYN cannot be flooded.
     */
    fun offerSynchronizationOnce(): Boolean {
        if (state != State.NEGOTIATING || peerSynchronization != null || synchronizationProbeSent) return false
        synchronizationProbeSent = true
        sendSynchronization()
        return true
    }

    fun feed(
        bytes: ByteArray,
        nowMillis: Long,
    ) {
        if (state == State.DEAD) return
        var offset = 0
        while (offset < bytes.size && state != State.DEAD) {
            val room = receive.remainingCapacity()
            if (room == 0) {
                die("inbound frame exceeds limit")
                return
            }
            val count = minOf(room, bytes.size - offset)
            receive.append(bytes, offset, count)
            offset += count
            while (parseAvailable(nowMillis) && state != State.DEAD) {
                // 排空所有完整帧
            }
        }
    }

    fun feedEof() = die(null)

    fun takeOutput(): ByteArray {
        val bytes = output.toByteArray()
        output.reset()
        return bytes
    }

    fun pollEvent(): Event? = if (pendingEvents.isEmpty()) null else pendingEvents.removeFirst()

    fun pollFileTransfer(): ByteArray? =
        if (pendingFileTransfers.isEmpty()) null else pendingFileTransfers.removeFirst()

    fun availableSendWindow(): Int {
        if (state != State.NORMAL) return 0
        val window = peerSynchronization?.maxOutgoing ?: maxOutgoing
        val inFlight =
            if (lastSentAcknowledged != null) {
                sequenceDistance(sentSequence, lastSentAcknowledged!!)
            } else {
                0
            }
        return (window - inFlight - sendBacklog.size).coerceAtLeast(0)
    }

    fun nextDeadlineMillis(): Long? = listOfNotNull(markerDeadline, syncDeadline, retransmitDeadline).minOrNull()

    fun advanceTime(nowMillis: Long) {
        if (state == State.DEAD) return
        if (markerDeadline != null && markerDeadline!! <= nowMillis) {
            markerDeadline = null
            if (state == State.NEGOTIATING && appendOutput(MARKER)) {
                markerDeadline = nowMillis + MARKER_RESEND_MILLIS
            }
        }
        if (syncDeadline != null && syncDeadline!! <= nowMillis) {
            syncDeadline = null
            if (state == State.NEGOTIATING) {
                // 已采纳对端表：只补裸 ACK（回显仅首次发一次，避免协商轮次膨胀）；
                // 未采纳：继续重发本表 SYN（测试台时序）
                if (adoptedSynchronization != null) {
                    sendAcknowledgement()
                } else {
                    sendSynchronization()
                }
                syncDeadline = nowMillis + SYNC_RESEND_MILLIS
            }
        }
        if (retransmitDeadline != null && retransmitDeadline!! <= nowMillis) {
            retransmitDeadline = null
            if (state == State.NORMAL) retransmitDue(nowMillis)
        }
    }

    /**
     * T45 Buick B233 controlled experiment: transmit an ACK-only iAP2 link
     * frame while NORMAL, without incrementing the data sequence, adding an
     * unacknowledged packet or altering CSM application messages.
     * Called only by the Buick AirPlay virtual-link idle timer; NOT enabled on
     * Bluetooth or other receivers. This tests the repeatable 30-second
     * receiver-side idle teardown seen in 16/16 real-car sessions.
     */
    fun offerIdleAcknowledgement(): Boolean {
        if (state != State.NORMAL) return false
        sendAcknowledgement()
        return true
    }

    /**
     * 排入一个完整的控制会话载荷。窗口满时进入积压队列，由 ACK 或 pump 驱动重试。
     * 返回 false 仅代表链路已死。
     *
     * [awaitAck]=false：发后不管——不计入未确认清单、不重传，**链路不会因它未被 ACK
     * 而死亡**。用于 Audi 实测中「接受但从不 ACK」的消息（0x4E0E 传输标识：车机对
     * 其他包毫秒级 ACK、唯独不认它，重传看门狗曾据此在 +20s 杀掉整条蓝牙链路）。
     */
    fun sendControl(
        bytes: ByteArray,
        nowMillis: Long,
        awaitAck: Boolean = true,
    ): Boolean {
        if (state == State.DEAD) return false
        val limit = (peerSynchronization?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1
        if (limit <= 0 || bytes.size > limit) {
            die("control payload ${bytes.size} exceeds negotiated limit $limit")
            return false
        }
        sendBacklog += Packet(0, bytes.copyOf(), awaitAck = awaitAck)
        drainSendWindow(nowMillis)
        return true
    }

    /**
     * 排入一条 File Transfer 会话载荷（例如专辑封面 Setup / 数据分片）。
     * 采用非致命重传语义（`fatalOnTimeout=false`）：即使车机拒收或丢包也只放弃本次传图，
     * 绝不触发 20 秒本地看门狗拆掉整条 CarPlay 链路。
     */
    fun sendFileTransfer(
        bytes: ByteArray,
        nowMillis: Long,
    ): Boolean {
        if (state != State.NORMAL) return false
        if (adoptedPeerFileTransferSessionId == null) return false
        val limit = (peerSynchronization?.maxLength ?: 0xFFFF) - HEADER_BYTES - 1
        if (limit <= 0 || bytes.size > limit) return false
        sendBacklog +=
            Packet(
                sequence = 0,
                payload = bytes.copyOf(),
                awaitAck = true,
                isFileTransfer = true,
                fatalOnTimeout = false,
            )
        drainSendWindow(nowMillis)
        return true
    }

    /** T30: 每收到一次完整 6 字节 DETECT 魔数（ff 55 02 00 ee 10）即回调。 */
    var onMarkerReceived: (() -> Unit)? = null

    /** T31: NORMAL 态接纳对端纯 SYN 重同步并收到对端最终确认 ACK 后回调（供上层补发 0x1D00）。 */
    var onNormalResyncConfirmed: (() -> Unit)? = null

    /**
     * T31/T20 别克 B233 专用恢复开关：
     * 为 true 时，NORMAL 态收到连续 DETECT 不立刻判 DEAD，交由上层执行单次 DETECT 回显（T31）
     * 并允许在 NORMAL 态接纳对端重新发起的纯 SYN 以便承接二次 0x1D01（T20）。
     * 默认 false，保持其余车机 2 次 DETECT 快速止损行为不变。
     */
    var deferDetectReset: Boolean = false

    /** P1-1: NORMAL 态收到对端 DETECT 魔数（ff 55 02 00 ee 10）时的诊断回调（(累计次数, 窗口耗时ms)）。 */
    var onPeerDetectInNormal: ((count: Int, elapsedMillis: Long) -> Unit)? = null

    private var normalDetectFirstMillis: Long? = null
    private var normalDetectCount = 0
    private var awaitingNormalResyncAck = false

    // ---- 接收解析 ----

    private fun parseAvailable(nowMillis: Long): Boolean {
        // 扫描帧头前杂字节：显式识别对端发来的 6 字节 DETECT 魔数（FF 55 02 00 EE 10），
        // 避免别克 E5 等 Cinemo 协议栈重置链路后被静默丢弃、白等 20s 重传 seq=109。
        while (receive.size >= 2 &&
            !(receive[0] == 0xFF.toByte() && receive[1] == 0x5A.toByte())
        ) {
            if (matchesPartialMarkerPrefix()) {
                if (receive.size < MARKER.size) return false
                receive.discard(MARKER.size)
                onMarkerReceived?.invoke()
                if (handleNormalStateMarker(nowMillis)) return false
                continue
            }
            receive.discard(1)
        }
        if (receive.size < HEADER_BYTES) return false
        val header = receive.peek(HEADER_BYTES)
        if (!checksumValid(header)) {
            receive.discard(1)
            return true
        }
        val length = readU16(header, 2)
        if (length < HEADER_BYTES) {
            receive.discard(1)
            return true
        }
        if (receive.size < length) return false
        val frame = receive.take(length)
        val payloadWithChecksum = frame.copyOfRange(HEADER_BYTES, length)
        if (payloadWithChecksum.isNotEmpty() && !checksumValid(payloadWithChecksum)) {
            receive.discard(1)
            return true
        }
        val payload =
            if (payloadWithChecksum.isEmpty()) {
                null
            } else {
                payloadWithChecksum.copyOf(payloadWithChecksum.size - 1)
            }
        processFrame(
            control = u8(frame[4]),
            sequence = u8(frame[5]),
            ack = u8(frame[6]),
            sessionId = u8(frame[7]),
            payload = payload,
            nowMillis = nowMillis,
        )
        return true
    }

    private fun matchesPartialMarkerPrefix(): Boolean {
        val checkLen = minOf(receive.size, MARKER.size)
        if (checkLen == 0) return false
        for (i in 0 until checkLen) {
            if (receive[i] != MARKER[i]) return false
        }
        return true
    }

    /** 返回 true 表示已判定对端重置链路并置 DEAD。 */
    private fun handleNormalStateMarker(nowMillis: Long): Boolean {
        if (state != State.NORMAL || echoFirst) return false
        val first = normalDetectFirstMillis
        if (first == null || nowMillis - first > Iap2PeerDetectResetException.DETECT_RESET_WINDOW_MILLIS) {
            normalDetectFirstMillis = nowMillis
            normalDetectCount = 1
            onPeerDetectInNormal?.invoke(1, 0L)
            return false
        }
        normalDetectCount += 1
        val elapsed = (nowMillis - first).coerceAtLeast(0L)
        onPeerDetectInNormal?.invoke(normalDetectCount, elapsed)
        if (!deferDetectReset && normalDetectCount >= Iap2PeerDetectResetException.DETECT_RESET_THRESHOLD) {
            die(Iap2PeerDetectResetException.REASON)
            return true
        }
        return false
    }

    private fun processFrame(
        control: Int,
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray?,
        nowMillis: Long,
    ) {
        if (state == State.NORMAL) {
            normalDetectFirstMillis = null
            normalDetectCount = 0
        }
        onFrameReceived?.invoke(control, sequence, ack, sessionId, payload?.size ?: 0)
        if (control and CONTROL_RESET != 0) {
            die("peer sent reset")
            return
        }
        if (control and CONTROL_SYNCHRONIZE != 0) {
            val sync = SynchronizationPayload.decode(payload ?: ByteArray(0))
            val isPureSyn = (control and CONTROL_ACKNOWLEDGEMENT) == 0
            val resyncInNormal = deferDetectReset && state == State.NORMAL && isPureSyn
            // echoFirst 模式下即使本引擎已 NORMAL 也继续处理对端 SYN 重发；
            // 别克 B233 开启 deferDetectReset 后，同样接纳对端在 T31 回显 DETECT 后重新发来的纯 SYN。
            if (sync != null && (state == State.NEGOTIATING || echoFirst || resyncInNormal)) {
                val firstAdoption = adoptedSynchronization == null || resyncInNormal
                peerSynchronization = sync
                if (firstAdoption) adoptedSynchronization = sync
                // Audi 真车实测（2026-10-09，字节级对照）：车机以发起方姿态发 SYN 声明其会话表
                // {1:control,2:EA}，手机必须「ACK + 原样回显其表（SYN|ACK）」——车机见到回显才发
                // 最终 ACK 完成协商（只回裸 ACK 时它永不回 ACK）。回显即声明「我采纳你的表」，
                // 之后 CSM 走采纳表的控制会话 ID（1）；发 10 会被静默丢弃。
                sync.sessions.firstOrNull { it.kind == CONTROL_KIND }?.let {
                    adoptedPeerControlSessionId = it.id
                }
                val peerFt = sync.sessions.firstOrNull { it.kind == FILE_TRANSFER_KIND }
                adoptedPeerFileTransferSessionId = peerFt?.id
                adoptedPeerFileTransferVersion = peerFt?.version ?: 2
                lastReceivedInOrder = sequence
                if (resyncInNormal) {
                    // 对端已显式重开链路序号，清空旧 seq=109 的未确认重传并等待对端确认重同步 ACK
                    unacknowledged.clear()
                    retransmitDeadline = null
                    lastSentAcknowledged = null
                    awaitingNormalResyncAck = true
                }
                if (echoFirst) {
                    // 隧道模式（DiPlay 对端引擎硬性期望，2026-10-11 对照源码）：
                    //  ① 先收 SYN 再收任何裸 ACK——ACK 先到直接 die；
                    //  ② 零 ACK 模式（maxAcks=0），等对端 ACK 完成协商会死锁。
                    // 因此只发 SYN|ACK 回显（自带确认位，一帧同时完成两件事），不回裸 ACK。
                    sendSynchronizationEcho(sync)
                    if (firstAdoption) onPeerSynchronizationAdopted?.invoke(sync)
                    completeNegotiationIfPending(nowMillis)
                } else {
                    sendAcknowledgement()
                    if (firstAdoption) {
                        sendSynchronizationEcho(sync)
                        onPeerSynchronizationAdopted?.invoke(sync)
                    }
                }
            }
        }
        if (control and CONTROL_ACKNOWLEDGEMENT != 0) {
            handleAcknowledgement(ack, nowMillis)
        }
        val isDataFrame =
            payload != null &&
                (control and CONTROL_ACKNOWLEDGEMENT) != 0 &&
                (control and CONTROL_SYNCHRONIZE) == 0 &&
                (control and CONTROL_EXTENDED_ACKNOWLEDGEMENT) == 0
        if (isDataFrame) {
            // 控制消息的会话 ID：本国表 10 或采纳表（Audi=1；测试台两者一致）
            if (sessionId == SESSION_CONTROL || sessionId == adoptedPeerControlSessionId) {
                // 收到对端的数据即代表对端认为链路可用；ACK 帧若丢失/被跳过，这里兜底进入 NORMAL
                completeNegotiationIfPending(nowMillis)
                handleData(sequence, payload!!)
            } else if (sessionId == SESSION_FILE_TRANSFER || sessionId == adoptedPeerFileTransferSessionId) {
                completeNegotiationIfPending(nowMillis)
                handleFileTransferData(sequence, payload!!)
            } else if (sessionId == SESSION_EA && onEaData != null) {
                // EA 会话数据（含触摸 HID）：对端序号账法与控制会话独立，直接上抛
                onEaData?.invoke(payload!!)
                sendAcknowledgement()
            } else {
                reportUnknownSessionData(sessionId, payload!!.size)
            }
        }
    }

    private fun completeNegotiationIfPending(nowMillis: Long) {
        if (state == State.NEGOTIATING && peerSynchronization != null) {
            state = State.NORMAL
            markerDeadline = null
            syncDeadline = null
            drainSendWindow(nowMillis)
        }
    }

    private fun reportUnknownSessionData(
        sessionId: Int,
        size: Int,
    ) {
        unknownSessionDropped++
        if (unknownSessionDropped <= 5) onUnknownSessionData?.invoke(sessionId, size)
    }

    /** 诊断：出向同步包回显已生成（隧道模式用于「回显已送达后才允许发 CSM」门闸）。 */
    var onSynchronizationEchoSent: (() -> Unit)? = null

    /**
     * 回显对端 sync（SYN|ACK，载荷与对端完全一致）——声明「手机采纳车机会话表」。
     * 不消耗发送序号（Audi 实测可用；extractor 真车客户端同款：ACK 与 echo 都不占序号）。
     */
    private fun sendSynchronizationEcho(sync: SynchronizationPayload) {
        writePacket(sync.encode(), sentSequence, CONTROL_SYNCHRONIZE or CONTROL_ACKNOWLEDGEMENT, 0)
        onSynchronizationEchoSent?.invoke()
    }

    private fun handleAcknowledgement(
        acknowledgement: Int,
        nowMillis: Long,
    ) {
        completeNegotiationIfPending(nowMillis)
        val before = unacknowledged.joinToString(",") { it.sequence.toString() }
        val previousAck = lastSentAcknowledged
        val forward = previousAck?.let { sequenceDistance(acknowledgement, it) }
        val ackClass = when {
            previousAck == null -> "first"
            forward == 0 -> "duplicate"
            forward != null && forward in 1..127 -> "forward"
            else -> "stale-or-backward"
        }
        val window = (peerSynchronization?.maxOutgoing ?: maxOutgoing) + ACK_SLACK
        val confirmed = unacknowledged.filter { sequenceDistance(it.sequence, acknowledgement) !in 1..window }
            .joinToString(",") { it.sequence.toString() }
        if (previousAck == null || (forward != null && forward in 1..127)) {
            lastSentAcknowledged = acknowledgement
        }
        unacknowledged.removeAll { sequenceDistance(it.sequence, acknowledgement) !in 1..window }
        if (before.isNotEmpty() || ackClass != "duplicate") {
            onLinkAckDiagnostic?.invoke(
                "ack=$acknowledgement class=$ackClass previous=${previousAck ?: "none"} " +
                    "confirmed=[$confirmed] outstanding=[${unacknowledged.joinToString(",") { it.sequence.toString() }}] " +
                    "backlog=${sendBacklog.size}"
            )
        }
        retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
        val after = unacknowledged.joinToString(",") { it.sequence.toString() }
        if (before.isNotEmpty() || after.isNotEmpty()) {
            onAcknowledgementProgress?.invoke(acknowledgement, before, after)
        }
        if (awaitingNormalResyncAck && acknowledgement == sentSequence) {
            awaitingNormalResyncAck = false
            onNormalResyncConfirmed?.invoke()
        }
        drainSendWindow(nowMillis)
    }

    private fun handleData(
        sequence: Int,
        payload: ByteArray,
    ) {
        val distance = sequenceDistance(sequence, lastReceivedInOrder)
        val peerWindow = peerSynchronization?.maxOutgoing ?: maxOutgoing
        if (distance == 0 || distance > peerWindow + ACK_SLACK) {
            sendAcknowledgement() // 重复或过期：重新确认当前序号
            return
        }
        // RFCOMM 为可靠有序流，不会丢包；序号跳变只可能是对端把 ACK/SYN 也计入了序号
        // （各家实现账法不一致）。因此接受任意前进量并推进水位，避免死锁式丢帧。
        lastReceivedInOrder = sequence
        if (pendingEvents.size >= 256) {
            die("event queue overflow")
            return
        }
        pendingEvents += Event.Control(payload)
        sendAcknowledgement()
    }

    private fun handleFileTransferData(
        sequence: Int,
        payload: ByteArray,
    ) {
        val distance = sequenceDistance(sequence, lastReceivedInOrder)
        val peerWindow = peerSynchronization?.maxOutgoing ?: maxOutgoing
        if (distance == 0 || distance > peerWindow + ACK_SLACK) {
            sendAcknowledgement()
            return
        }
        lastReceivedInOrder = sequence
        if (pendingFileTransfers.size >= 64) {
            pendingFileTransfers.removeFirst()
        }
        pendingFileTransfers += payload
        sendAcknowledgement()
    }

    // ---- 发送 ----

    private fun drainSendWindow(nowMillis: Long) {
        if (state != State.NORMAL) return
        while (sendBacklog.isNotEmpty()) {
            val packet = sendBacklog.first()
            val peer = peerSynchronization
            val window = peer?.maxOutgoing ?: maxOutgoing
            if (lastSentAcknowledged != null &&
                sequenceDistance(sentSequence, lastSentAcknowledged!!) >= window
            ) {
                return
            }
            sendBacklog.removeFirst()
            sentSequence = nextSequence(sentSequence)
            packet.sequence = sentSequence
            packet.deadlineMillis = nowMillis + retransmissionTimeoutMillis
            val sid = if (packet.isFileTransfer) resolveFileTransferSessionId() else controlSessionId()
            writePacket(packet.payload, packet.sequence, CONTROL_ACKNOWLEDGEMENT, sid)
            if (!packet.awaitAck) continue // 发后不管：不追踪、不重传（见 sendControl 注释）
            if (peer == null || peer.maxRetransmissions > 0) {
                unacknowledged += packet
                retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
            } else {
                lastSentAcknowledged = sentSequence
            }
        }
    }

    /** 出向控制消息的会话 ID：采纳了对端表就用其 control ID（Audi=1），否则本表 10。 */
    private fun controlSessionId(): Int = adoptedPeerControlSessionId ?: SESSION_CONTROL

    private fun resolveFileTransferSessionId(): Int = adoptedPeerFileTransferSessionId ?: SESSION_FILE_TRANSFER

    private fun retransmitDue(nowMillis: Long) {
        val next = unacknowledged.minByOrNull { it.deadlineMillis } ?: return
        next.deadlineMillis = nowMillis + retransmissionTimeoutMillis
        next.retransmissions += 1
        onLinkAckDiagnostic?.invoke(
            "retransmit seq=${next.sequence} attempt=${next.retransmissions} " +
                "lastPeerAck=${lastSentAcknowledged ?: "none"} " +
                "outstanding=[${unacknowledged.joinToString(",") { it.sequence.toString() }}]"
        )
        if (next.retransmissions > maxRetransmissions) {
            if (!next.fatalOnTimeout) {
                unacknowledged.removeAll { !it.fatalOnTimeout }
                sendBacklog.removeAll { !it.fatalOnTimeout }
                if (unacknowledged.isEmpty()) {
                    lastSentAcknowledged = sentSequence
                }
                retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
                onFileTransferTimeout?.invoke(next.sequence)
                drainSendWindow(nowMillis)
                return
            }
            die("packet ${next.sequence} not acknowledged")
            return
        }
        val sid = if (next.isFileTransfer) resolveFileTransferSessionId() else controlSessionId()
        writePacket(next.payload, next.sequence, CONTROL_ACKNOWLEDGEMENT, sid)
        retransmitDeadline = unacknowledged.minOfOrNull { it.deadlineMillis }
    }

    private fun sendSynchronization() {
        val payload =
            SynchronizationPayload(
                maxOutgoing = maxOutgoing,
                maxLength = 0xFFFF,
                retransmissionTimeoutMillis = retransmissionTimeoutMillis.toInt().coerceIn(0, 0xFFFF),
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = maxRetransmissions,
                maxAcknowledgements = 3,
                sessions =
                    listOf(
                        SessionDescriptor(SESSION_CONTROL, 0, 2),
                        SessionDescriptor(SESSION_EA, 2, 1),
                        SessionDescriptor(SESSION_FILE_TRANSFER, 1, 2),
                    ),
            ).encode()
        writePacket(payload, sentSequence, CONTROL_SYNCHRONIZE, 0)
    }

    private fun sendAcknowledgement() {
        writePacket(null, sentSequence, CONTROL_ACKNOWLEDGEMENT, 0)
    }

    private fun writePacket(
        payload: ByteArray?,
        sequence: Int,
        control: Int,
        sessionId: Int,
    ) {
        if (state == State.DEAD) return
        onFrameSent?.invoke(control, sequence, lastReceivedInOrder, sessionId, payload?.size ?: 0)
        val length = payload?.size?.plus(HEADER_BYTES + 1) ?: HEADER_BYTES
        val frame = ByteArray(length)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x5A
        frame[2] = (length ushr 8).toByte()
        frame[3] = length.toByte()
        frame[4] = control.toByte()
        frame[5] = sequence.toByte()
        frame[6] = lastReceivedInOrder.toByte()
        frame[7] = sessionId.toByte()
        var sum = 0
        for (index in 0 until HEADER_BYTES - 1) sum += u8(frame[index])
        frame[HEADER_BYTES - 1] = (-sum and 0xFF).toByte()
        if (payload != null) {
            payload.copyInto(frame, HEADER_BYTES)
            var payloadSum = 0
            payload.forEach { payloadSum += u8(it) }
            frame[frame.size - 1] = (-payloadSum and 0xFF).toByte()
        }
        appendOutput(frame)
    }

    private fun die(reason: String?) {
        if (state == State.DEAD) return
        state = State.DEAD
        markerDeadline = null
        syncDeadline = null
        retransmitDeadline = null
        awaitingNormalResyncAck = false
        output.reset()
        pendingEvents.clear()
        pendingFileTransfers.clear()
        sendBacklog.clear()
        pendingEvents += Event.Dead(reason)
    }

    private fun appendOutput(bytes: ByteArray): Boolean {
        if (state == State.DEAD) return false
        output.write(bytes)
        return true
    }

    private class ReceiveBuffer {
        private val bytes = ByteArray(0xFFFF + 8)
        private var head = 0
        private var tail = 0

        val size: Int get() = tail - head

        fun remainingCapacity(): Int {
            compact()
            return bytes.size - tail
        }

        operator fun get(index: Int): Byte = bytes[head + index]

        fun append(
            source: ByteArray,
            offset: Int,
            count: Int,
        ) {
            source.copyInto(bytes, tail, offset, offset + count)
            tail += count
        }

        fun discard(count: Int) {
            head += count
            if (head == tail) {
                head = 0
                tail = 0
            }
        }

        fun peek(count: Int): ByteArray = bytes.copyOfRange(head, head + count)

        fun take(count: Int): ByteArray {
            val out = peek(count)
            discard(count)
            return out
        }

        private fun compact() {
            if (head == 0) return
            if (head < tail) bytes.copyInto(bytes, 0, head, tail)
            tail -= head
            head = 0
        }
    }

    companion object {
        const val SESSION_CONTROL = 10
        const val SESSION_EA = 11
        const val SESSION_FILE_TRANSFER = 12

        /** 会话描述符里的类型字段：0 = 控制会话，1 = File Transfer 会话。 */
        private const val CONTROL_KIND = 0
        private const val FILE_TRANSFER_KIND = 1

        val MARKER = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)
        const val HEADER_BYTES = 9
        private const val SYNCHRONIZATION_VERSION = 1
        private const val CONTROL_SYNCHRONIZE = 0x80
        private const val CONTROL_ACKNOWLEDGEMENT = 0x40
        private const val CONTROL_EXTENDED_ACKNOWLEDGEMENT = 0x20
        private const val CONTROL_RESET = 0x10
        private const val INITIAL_SEQUENCE = 99
        private const val MARKER_RESEND_MILLIS = 1_000L
        private const val SYNC_RESEND_MILLIS = 500L
        private const val ACK_SLACK = 10

        private fun sequenceDistance(
            sequence: Int,
            previous: Int,
        ): Int = (sequence - previous) and 0xFF

        private fun nextSequence(sequence: Int): Int = (sequence + 1) and 0xFF

        private fun checksumValid(bytes: ByteArray): Boolean {
            var sum = 0
            bytes.forEach { sum += u8(it) }
            return sum and 0xFF == 0
        }

        private fun readU16(
            bytes: ByteArray,
            offset: Int,
        ): Int = (u8(bytes[offset]) shl 8) or u8(bytes[offset + 1])

        private fun writeU16(
            out: ByteArrayOutputStream,
            value: Int,
        ) {
            out.write(value ushr 8)
            out.write(value)
        }

        private fun u8(byte: Byte): Int = byte.toInt() and 0xFF
    }
}
