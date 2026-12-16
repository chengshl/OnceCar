package io.github.shaonialife.cardeck.input

/** Accept the two observed event layouts without guessing other fields. */
internal object AirPlayHidCommand {
    data class Input(val uuid: String?, val report: ByteArray?)
    fun parse(command: Map<*, *>): Input {
        val params = command["params"] as? Map<*, *>
        return Input(
            (command["uuid"] ?: params?.get("uuid"))?.toString(),
            (command["hidReport"] as? ByteArray) ?: params?.get("hidReport") as? ByteArray
        )
    }
}
