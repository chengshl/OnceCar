package io.github.shaonialife.cardeck.session

import android.content.Context
import io.github.shaonialife.cardeck.airplay.AirPlayClient
import io.github.shaonialife.cardeck.input.AirPlayHidCommand
import io.github.shaonialife.cardeck.input.ConsumerKeys
import io.github.shaonialife.cardeck.input.HidNavigation
import io.github.shaonialife.cardeck.input.TouchReports
import io.github.shaonialife.cardeck.input.TouchRouter
import io.github.shaonialife.cardeck.launcher.VirtualLauncher
import io.github.shaonialife.cardeck.shizuku.CarInputClient
import io.github.shaonialife.cardeck.util.Bg

/**
 * AirPlay Events 反向命令路由器：
 * 统一处理车机发来的 hidSendReport（媒体键 / 导航旋钮 / 触摸）、iAPSendMessage 与 changeModes。
 */
internal class AirPlayEventDispatcher(
    private val log: (String) -> Unit,
    private val dispatchMediaKey: (Int) -> Unit,
) {
    @Volatile
    private var touchLogCount = 0

    @Volatile
    private var consumerReleaseCount = 0

    @Volatile
    private var iapEventMessageCount = 0

    fun resetCounters() {
        touchLogCount = 0
        consumerReleaseCount = 0
        iapEventMessageCount = 0
    }

    fun emitMediaKey(keyCode: Int) {
        dispatchMediaKey(keyCode)
    }

    fun dispatch(
        context: Context,
        client: AirPlayClient,
        setup: AirPlayClient.SetupInfo,
        command: Map<*, *>,
    ) {
        when (command["type"]) {
            "hidSendReport" -> handleHidReport(context, setup, command)
            "iAPSendMessage" -> {
                val params = command["params"] as? Map<*, *>
                val data = params?.get("data") as? ByteArray
                if (data == null) {
                    log("EVENT: iAPSendMessage 无 data（params=$params）")
                } else {
                    iapEventMessageCount++
                    client.onIapEventBytes(data)
                }
            }

            "changeModes" -> client.handleChangeModes(command)
            "requestUI" -> client.handleRequestUi(command)

            else -> log("EVENT: 命令 type=${command["type"]}")
        }
    }

    private fun handleHidReport(
        context: Context,
        setup: AirPlayClient.SetupInfo,
        command: Map<*, *>,
    ) {
        val hid = AirPlayHidCommand.parse(command)
        val uuid = hid.uuid
        val report = hid.report
        val descriptor = uuid?.let { setup.hidDescriptors[it] }
        val keyMap = descriptor?.let(ConsumerKeys::parseDescriptor)
        val navMap = if (keyMap == null) descriptor?.let(HidNavigation::parseDescriptor) else null
        val rawValue =
            report
                ?.takeIf { it.isNotEmpty() }
                ?.let { it[0].toInt() and 0xFF }
        val consumerUsages =
            when {
                descriptor != null -> if (report != null) keyMap?.usagesFor(report).orEmpty() else emptyList()
                report != null && report.size == 1 -> listOfNotNull(rawValue?.takeIf { it != 0 })
                else -> emptyList()
            }
        val navKeys =
            if (consumerUsages.isEmpty() && keyMap == null && navMap != null && report != null) {
                HidNavigation.parseReport(uuid.orEmpty(), navMap, report)
            } else {
                emptyList()
            }
        val contacts =
            if (consumerUsages.isEmpty() && keyMap == null && navMap == null && report != null) {
                val touchFormat = descriptor?.let(TouchReports::formatFromDescriptor)
                TouchReports.parse(report, touchFormat)
            } else {
                null
            }
        if (consumerUsages.isNotEmpty()) {
            for (consumerUsage in consumerUsages) {
                val keyCode = ConsumerKeys.keyCodeFor(consumerUsage)
                if (keyCode != 0) {
                    dispatchMediaKey(keyCode)
                    log(
                        "EVENT: 车机媒体键 ${ConsumerKeys.nameOf(consumerUsage)}" +
                            "（uuid=$uuid usage=0x%02x → keyCode=$keyCode）".format(consumerUsage),
                    )
                } else {
                    log(
                        "EVENT: 车机媒体键 ${ConsumerKeys.nameOf(consumerUsage)}" +
                            "（uuid=$uuid usage=0x%02x）无对应 Android 键，忽略".format(consumerUsage),
                    )
                }
            }
        } else if (keyMap != null && report != null) {
            consumerReleaseCount++
        } else if (navMap != null && report != null) {
            if (navKeys.isNotEmpty()) {
                val targetDisp =
                    if (VirtualLauncher.mapFullscreen && VirtualLauncher.mapDisplayId >= 0) {
                        VirtualLauncher.mapDisplayId
                    } else {
                        VirtualLauncher.activeAppDisplayId()
                    }
                if (targetDisp >= 0) {
                    Bg.run("hid-nav-key") {
                        navKeys.forEach { keyCode ->
                            CarInputClient.keyEvent(targetDisp, keyCode)
                        }
                    }
                }
                log(
                    "EVENT: 车机导航旋钮/方向键 ${navKeys.joinToString { HidNavigation.nameOf(it) }} → disp=$targetDisp",
                )
            }
        } else if (contacts != null) {
            if (touchLogCount <= 30 || touchLogCount % 50 == 0 || contacts.count { it.down } > 1) {
                log(
                    "EVENT: 触摸 bytes=${report?.size ?: 0} active=${contacts.count { it.down }} " +
                        contacts.joinToString {
                            "#${it.slot}(${it.xPixels},${it.yPixels})${if (it.down) "↓" else "↑"}"
                        },
                )
            }
            touchLogCount++
            contacts.forEach {
                TouchRouter.onContactAsync(context.applicationContext, it)
            }
        } else if (report != null) {
            log(
                "EVENT: 其他 HID 报告 uuid=$uuid bytes=${report.size}" +
                    " hex=${report.joinToString(" ") { "%02x".format(it) }}",
            )
        }
    }
}
