package io.github.shaonialife.cardeck.bt

/** Claim before launching a worker; stale workers may only release their own socket. */
internal class InboundSessionSlot<T : Any> {
    private var owner: T? = null
    @Synchronized fun claim(value: T): Boolean {
        if (owner != null) return false
        owner = value
        return true
    }
    @Synchronized fun owns(value: T): Boolean = owner === value
    @Synchronized fun current(): T? = owner
    @Synchronized fun release(value: T): Boolean {
        if (owner !== value) return false
        owner = null
        return true
    }
}
