package io.github.shaonialife.cardeck.iap2

import java.io.IOException

/**
 * 对端车机在 iAP2 NORMAL 态连续回发 6 字节 DETECT 魔数（ff 55 02 00 ee 10）重置链路时抛出。
 * 供蓝牙客户端与会话主控识别车机已进入协议栈锁定态并触发退避与告警，而非高频轰炸重连。
 */
class Iap2PeerDetectResetException(
    message: String,
) : IOException(message) {
    companion object {
        const val REASON = "peer sent iAP2 DETECT in NORMAL state"
        const val DETECT_RESET_WINDOW_MILLIS = 3_500L
        const val DETECT_RESET_THRESHOLD = 2
    }
}
