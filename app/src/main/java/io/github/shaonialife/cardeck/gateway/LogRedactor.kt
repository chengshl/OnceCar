package io.github.shaonialife.cardeck.gateway

/**
 * Historical call-site name retained for compatibility. Private self-use logs are raw.
 * Do not mask identifiers, protocol dumps, keywords, credentials or trim line contents.
 * Credentials owned by our transport must never be deliberately printed at the source.
 * Public GitHub artifacts must not contain an upload implementation at all.
 */
class LogRedactor(@Suppress("UNUSED_PARAMETER") secrets: List<String> = emptyList()) {
    fun line(raw: String): String = raw
}
