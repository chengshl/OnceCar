package io.github.shaonialife.cardeck.iap2

import android.content.Context
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * CarPlay 设备逻辑标识代次（epoch）持久化与派生：
 * 用于在不改动真实蓝牙 MAC（0x4300 group 1 / mDNS TXT id）的前提下，
 * 轮换 0x4300 group 0 的 24 位 deviceId 与 0x4E0C 的设备 UUID，
 * 以规避别克 E5 等车机在异常断连后对旧 CarPlay 标识的持久化锁死（0x4300 后秒回 DETECT）。
 */
object CarPlayIdentityPrefs {
    private const val PREFS_NAME = "carplay_identity_prefs"
    private const val KEY_EPOCH = "identity_epoch"

    /**
     * 当前默认代次从 1 起步（相对历史无盐值 epoch=0 自动切出一套全新的稳定逻辑标识），
     * 后续重连保持稳定；用户可在诊断页随时手动递增轮换。
     */
    const val DEFAULT_EPOCH = 1

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun currentEpoch(context: Context): Int =
        prefs(context).getInt(KEY_EPOCH, DEFAULT_EPOCH).coerceAtLeast(0)

    fun rotate(context: Context): Int {
        val next = currentEpoch(context) + 1
        prefs(context).edit().putInt(KEY_EPOCH, next).commit()
        return next
    }

    /** 24 位大写十六进制 CarPlay 设备标识（epoch <= 0 保持历史无盐值公式）。 */
    fun deriveCarPlayDeviceId(
        bluetoothMac: String,
        epoch: Int,
    ): String {
        val normalized = bluetoothMac.trim().uppercase(Locale.ROOT)
        val seed =
            if (epoch <= 0) {
                "CarDeck-CarPlay:$normalized"
            } else {
                "CarDeck-CarPlay:$normalized:e$epoch"
            }
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(seed.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    }

    /** 0x4E0C 设备 UUID（epoch <= 0 保持历史无盐值公式）。 */
    fun deriveDeviceUuid(
        bluetoothMac: String,
        epoch: Int,
    ): String {
        val normalized = bluetoothMac.trim()
        val seed =
            if (epoch <= 0) {
                normalized
            } else {
                "$normalized:e$epoch"
            }
        return UUID
            .nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8))
            .toString()
            .uppercase(Locale.ROOT)
    }
}
