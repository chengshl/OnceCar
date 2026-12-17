package io.github.shaonialife.cardeck.airplay

/**
 * CarPlay 屏幕/主音频资源仲裁状态机（按 /info modes 与入向 changeModes / requestUI 维护真实归属）。
 *
 * 背景（2026-12-14 #11999 实车日志）：
 * - 旧实现在收到车机 changeModes 时忽略请求体、固定回传 screen=1/1 & audio=1/1，且完全忽略 requestUI，
 *   同时丢弃 modesChanged 的应答 bplist（无从确认车机业务层 status 是否接受）。
 * - 本状态机按 CarPlay 资源协议维护 mainScreen(1) / mainAudio(2) 的 current/permanent 归属，
 *   支持车机 TAKE(1) / UNTAKE(2) / BORROW(3) / UNBORROW(4) 事务与 requestUI 恢复，
 *   并解析 modesChanged 应答体的业务 status 供日志核验。
 */
internal class AirPlayResourceState {
    private var screenEntity: Long = ENTITY_ACCESSORY
    private var screenPermanent: Long = ENTITY_ACCESSORY
    private var audioEntity: Long = ENTITY_ACCESSORY
    private var audioPermanent: Long = ENTITY_ACCESSORY

    private var phoneCallEntity: Long = ENTITY_NOT_APPLICABLE
    private var turnByTurnEntity: Long = ENTITY_NOT_APPLICABLE
    private var speechEntity: Long = ENTITY_NOT_APPLICABLE
    private var speechMode: Long = -1L

    data class ModesReply(
        val bodyBytes: Int,
        val status: Long?,
        val resourcesSummary: String,
        val keysSummary: String = "",
    ) {
        val accepted: Boolean get() = status == null || status == 0L
    }

    @Synchronized
    fun initFromInfo(modes: Map<*, *>?): String {
        val resources = (modes?.get("resources") as? List<*>).orEmpty()
        for (entry in resources) {
            val map = entry as? Map<*, *> ?: continue
            val id = (map["resourceID"] as? Number)?.toLong() ?: continue
            val initialPerm = (map["initialPermanentEntity"] as? Number)?.toLong() ?: continue
            when (id) {
                RESOURCE_SCREEN -> {
                    screenEntity = initialPerm
                    screenPermanent = initialPerm
                }

                RESOURCE_MAIN_AUDIO -> {
                    audioEntity = initialPerm
                    audioPermanent = initialPerm
                }
            }
        }
        return summary()
    }

    @Synchronized
    fun claimAudio() {
        audioEntity = ENTITY_CONTROLLER
        audioPermanent = ENTITY_CONTROLLER
    }

    @Synchronized
    fun isAudioTakenByCar(): Boolean =
        audioEntity == ENTITY_ACCESSORY && audioPermanent == ENTITY_ACCESSORY

    /**
     * 仅当车机曾永久接管主音频（audio=2/2）时抢回为 controller（1/1）；
     * 车机临时借用（audio=2/1，如车机语音播报）期间不抢占。
     */
    @Synchronized
    fun reclaimAudioIfTaken(): Boolean {
        if (!isAudioTakenByCar()) return false
        audioEntity = ENTITY_CONTROLLER
        audioPermanent = ENTITY_CONTROLLER
        return true
    }

    data class ScreenRecoveryAction(
        val resendConfig: Boolean,
        val reason: String,
    )

    @Synchronized
    fun isScreenOwnedByController(): Boolean = screenEntity == ENTITY_CONTROLLER

    @Synchronized
    fun requestPhoneScreen(forceFromBorrow: Boolean = false): Boolean {
        // 非强制模式（如自动声明）下，车机临时借用屏幕期间（2/1）不强行夺回；
        // 明确收到车机 requestUI（用户点击 CarPlay 或 360 退出请求恢复）时允许直接恢复为 1/1。
        if (!forceFromBorrow && screenEntity == ENTITY_ACCESSORY && screenPermanent == ENTITY_CONTROLLER) {
            return false
        }
        screenEntity = ENTITY_CONTROLLER
        screenPermanent = ENTITY_CONTROLLER
        return true
    }

    @Synchronized
    fun applyCarChangeModes(params: Map<*, *>?): String {
        val requested = ArrayList<String>()
        val resources = (params?.get("resources") as? List<*>).orEmpty()
        for (entry in resources) {
            val map = entry as? Map<*, *> ?: continue
            val id = (map["resourceID"] as? Number)?.toLong() ?: continue
            val transfer = (map["transferType"] as? Number)?.toLong() ?: continue
            val resName =
                when (id) {
                    RESOURCE_SCREEN -> "screen"
                    RESOURCE_MAIN_AUDIO -> "mainAudio"
                    else -> "res#$id"
                }
            val opName =
                when (transfer) {
                    TRANSFER_TAKE -> "TAKE"
                    TRANSFER_UNTAKE -> "UNTAKE"
                    TRANSFER_BORROW -> "BORROW"
                    TRANSFER_UNBORROW -> "UNBORROW"
                    else -> "op#$transfer"
                }
            requested += "$resName:$opName"
            applyTransfer(id, transfer)
        }
        val appStates = (params?.get("appStates") as? List<*>).orEmpty()
        for (entry in appStates) {
            val map = entry as? Map<*, *> ?: continue
            val appStateId = (map["appStateID"] as? Number)?.toLong() ?: continue
            val stateBool = map["state"] as? Boolean
            val mode = (map["speechMode"] as? Number)?.toLong()
            when (appStateId) {
                APP_STATE_SPEECH -> {
                    if (mode != null) {
                        speechMode = mode
                        speechEntity = if (mode >= 0L) ENTITY_ACCESSORY else ENTITY_NOT_APPLICABLE
                        requested += "speech:$mode"
                    }
                }

                APP_STATE_PHONE_CALL -> {
                    if (stateBool != null) {
                        phoneCallEntity = if (stateBool) ENTITY_ACCESSORY else ENTITY_NOT_APPLICABLE
                        requested += "phoneCall:$stateBool"
                    }
                }

                APP_STATE_TURN_BY_TURN -> {
                    if (stateBool != null) {
                        turnByTurnEntity = if (stateBool) ENTITY_ACCESSORY else ENTITY_NOT_APPLICABLE
                        requested += "tbt:$stateBool"
                    }
                }
            }
        }
        val reqText = if (requested.isEmpty()) "empty" else requested.joinToString(",")
        return "req=[$reqText] → ${summary()}"
    }

    private fun applyTransfer(
        resourceId: Long,
        transferType: Long,
    ) {
        when (resourceId) {
            RESOURCE_SCREEN -> {
                when (transferType) {
                    TRANSFER_TAKE -> {
                        screenEntity = ENTITY_ACCESSORY
                        screenPermanent = ENTITY_ACCESSORY
                    }

                    TRANSFER_UNTAKE -> {
                        screenEntity = ENTITY_CONTROLLER
                        screenPermanent = ENTITY_CONTROLLER
                    }

                    TRANSFER_BORROW -> {
                        screenEntity = ENTITY_ACCESSORY
                    }

                    TRANSFER_UNBORROW -> {
                        screenEntity = screenPermanent
                    }
                }
            }

            RESOURCE_MAIN_AUDIO -> {
                when (transferType) {
                    TRANSFER_TAKE -> {
                        audioEntity = ENTITY_ACCESSORY
                        audioPermanent = ENTITY_ACCESSORY
                    }

                    TRANSFER_UNTAKE -> {
                        audioEntity = ENTITY_CONTROLLER
                        audioPermanent = ENTITY_CONTROLLER
                    }

                    TRANSFER_BORROW -> {
                        audioEntity = ENTITY_ACCESSORY
                    }

                    TRANSFER_UNBORROW -> {
                        audioEntity = audioPermanent
                    }
                }
            }
        }
    }

    @Synchronized
    fun toModesParams(includeAudioResource: Boolean = true): Map<String, Any?> {
        val resources =
            buildList {
                add(
                    linkedMapOf<String, Any?>(
                        "resourceID" to RESOURCE_SCREEN,
                        "entity" to screenEntity,
                        "permanentEntity" to screenPermanent,
                    ),
                )
                if (includeAudioResource) {
                    add(
                        linkedMapOf<String, Any?>(
                            "resourceID" to RESOURCE_MAIN_AUDIO,
                            "entity" to audioEntity,
                            "permanentEntity" to audioPermanent,
                        ),
                    )
                }
            }
        return linkedMapOf(
            "appStates" to
                listOf(
                    linkedMapOf<String, Any?>("appStateID" to APP_STATE_PHONE_CALL, "entity" to phoneCallEntity),
                    linkedMapOf<String, Any?>("appStateID" to APP_STATE_TURN_BY_TURN, "entity" to turnByTurnEntity),
                    linkedMapOf<String, Any?>(
                        "appStateID" to APP_STATE_SPEECH,
                        "entity" to speechEntity,
                        "speechMode" to speechMode,
                    ),
                ),
            "resources" to resources,
        )
    }

    @Synchronized
    fun toModesChangedCommand(includeAudioResource: Boolean = true): Map<String, Any?> =
        linkedMapOf(
            "type" to "modesChanged",
            "params" to toModesParams(includeAudioResource),
        )

    /**
     * Events 通道对车机入向 `changeModes` 的同步授权应答体（对照真机 210B/220B 事务体）：
     * `{status: 0, params: {appStates: [...], resources: [...]}}`。
     * 仅回空 200 OK（Content-Length: 0）会导致车机资源仲裁事务缺少业务层确认。
     */
    @Synchronized
    fun toChangeModesGrantReply(includeAudioResource: Boolean = true): Map<String, Any?> =
        linkedMapOf(
            "status" to 0L,
            "params" to toModesParams(includeAudioResource),
        )

    @Synchronized
    fun summary(): String =
        "screen=$screenEntity/$screenPermanent audio=$audioEntity/$audioPermanent"

    companion object {
        const val RESOURCE_SCREEN = 1L
        const val RESOURCE_MAIN_AUDIO = 2L

        const val ENTITY_NOT_APPLICABLE = 0L
        const val ENTITY_CONTROLLER = 1L
        const val ENTITY_ACCESSORY = 2L

        const val TRANSFER_TAKE = 1L
        const val TRANSFER_UNTAKE = 2L
        const val TRANSFER_BORROW = 3L
        const val TRANSFER_UNBORROW = 4L

        const val APP_STATE_SPEECH = 1L
        const val APP_STATE_PHONE_CALL = 2L
        const val APP_STATE_TURN_BY_TURN = 3L

        /**
         * 切屏归还（BORROW→UNBORROW / TAKE→UNTAKE）时，车机可能已重建 CarPlay 解码器或 Surface，
         * 必须重发 VideoConfig（SPS/PPS + Encrypted 标志 + 尺寸）并输出 IDR 关键帧，防止透明/无画面。
         */
        fun screenRecoveryAfterChangeModes(
            wasScreenOwnedByController: Boolean,
            nowScreenOwnedByController: Boolean,
        ): ScreenRecoveryAction? =
            if (!wasScreenOwnedByController && nowScreenOwnedByController) {
                ScreenRecoveryAction(resendConfig = true, reason = "changeModes屏幕归还")
            } else {
                null
            }

        /**
         * 收到车机 requestUI（从原车/360 切回或重复点入 CarPlay）时，无论原归属是否为 1/1，
         * 统一重发 VideoConfig + IDR 关键帧促进车机解码器重建出画。
         */
        fun screenRecoveryAfterRequestUi(alreadyScreenOwnedByController: Boolean): ScreenRecoveryAction =
            ScreenRecoveryAction(
                resendConfig = true,
                reason = if (alreadyScreenOwnedByController) "requestUI重绘" else "requestUI切回",
            )

        /** 将车机入向 changeModes.params 的关键原始字段（含 reasonStr / borrowID / 约束值）格式化为单行日志。 */
        fun formatChangeModesRawParams(params: Map<*, *>?): String {
            if (params == null || params.isEmpty()) return "empty"
            val parts = ArrayList<String>()
            val reason = params["reasonStr"]?.toString()
            if (!reason.isNullOrEmpty()) parts += "reason=$reason"
            val resources = (params["resources"] as? List<*>).orEmpty()
            if (resources.isNotEmpty()) {
                val resText =
                    resources.mapNotNull { entry ->
                        val map = entry as? Map<*, *> ?: return@mapNotNull null
                        val fields = ArrayList<String>()
                        map["resourceID"]?.let { fields += "id=$it" }
                        map["transferType"]?.let { fields += "type=$it" }
                        map["transferPriority"]?.let { fields += "prio=$it" }
                        map["takeConstraint"]?.let { fields += "take=$it" }
                        map["borrowConstraint"]?.let { fields += "borrow=$it" }
                        map["unborrowConstraint"]?.let { fields += "unborrow=$it" }
                        map["borrowID"]?.let { fields += "bid=$it" }
                        "{${fields.joinToString(",")}}"
                    }.joinToString(",")
                if (resText.isNotEmpty()) parts += "res=[$resText]"
            }
            val appStates = (params["appStates"] as? List<*>).orEmpty()
            if (appStates.isNotEmpty()) {
                val appText =
                    appStates.mapNotNull { entry ->
                        val map = entry as? Map<*, *> ?: return@mapNotNull null
                        val fields = ArrayList<String>()
                        map["appStateID"]?.let { fields += "id=$it" }
                        map["state"]?.let { fields += "state=$it" }
                        map["speechMode"]?.let { fields += "speechMode=$it" }
                        "{${fields.joinToString(",")}}"
                    }.joinToString(",")
                if (appText.isNotEmpty()) parts += "app=[$appText]"
            }
            return if (parts.isEmpty()) params.keys.joinToString(",") else parts.joinToString(" ")
        }

        fun parseModesReply(responseBody: ByteArray): ModesReply {
            if (responseBody.isEmpty()) {
                return ModesReply(bodyBytes = 0, status = null, resourcesSummary = "empty", keysSummary = "empty")
            }
            val root =
                try {
                    BinaryPlist.parse(responseBody) as? Map<*, *>
                } catch (_: Exception) {
                    null
                } ?: return ModesReply(
                    bodyBytes = responseBody.size,
                    status = null,
                    resourcesSummary = "unparsed",
                    keysSummary = "non-dict",
                )
            val status = (root["status"] as? Number)?.toLong()
            val params = root["params"] as? Map<*, *>
            val keys = root.keys.mapNotNull { it?.toString() }.sorted().joinToString(",")
            val resources =
                ((params?.get("resources") ?: root["resources"]) as? List<*>)
                    ?.mapNotNull { entry ->
                        val map = entry as? Map<*, *> ?: return@mapNotNull null
                        val id = (map["resourceID"] as? Number)?.toLong() ?: return@mapNotNull null
                        val entity = (map["entity"] as? Number)?.toLong()
                        val perm = (map["permanentEntity"] as? Number)?.toLong()
                        "r$id=$entity/$perm"
                    }.orEmpty()
            return ModesReply(
                bodyBytes = responseBody.size,
                status = status,
                resourcesSummary = if (resources.isEmpty()) "none" else resources.joinToString(","),
                keysSummary = if (keys.isEmpty()) "empty" else keys,
            )
        }
    }
}
