package io.github.shaonialife.cardeck.iap2

import java.io.IOException

/**
 * 蓝牙 RFCOMM 已连入车机，但 iAP2 SYN 握手阶段在超时窗口内收到 0 字节无响应时抛出。
 * 常见于车机 CarPlay 进程浅休眠僵死或车内已有其他手机占满 CarPlay 会话槽位。
 */
class Iap2SilentHandshakeTimeoutException(
    message: String,
) : IOException(message)
