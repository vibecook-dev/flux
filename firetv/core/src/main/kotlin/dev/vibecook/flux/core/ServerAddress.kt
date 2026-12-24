package dev.vibecook.flux.core

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A server's origin. The optional owner token only travels in a claim body, so store only the origin. */
class ServerAddress private constructor(val origin: HttpUrl, val token: String?) {
    override fun equals(other: Any?) = other is ServerAddress && other.origin == origin && other.token == token

    override fun hashCode() = 31 * origin.hashCode() + token.hashCode()

    // The token must not reach a log.
    override fun toString() = origin.text

    companion object {
        // HttpUrl repairs what it can (backslashes, missing slashes, spaces).
        // An address decides who receives a key, so take only an exact one.
        private val pattern = Regex("""((?i:https?)://[^/?#@\\\s]+)(?:/?|/own/?#([A-Za-z0-9_-]+))""")

        fun parse(input: String): ServerAddress {
            val match = pattern.matchEntire(input.trim()) ?: throw FluxException.InvalidAddress()
            val (origin, token) = match.destructured
            if (origin.endsWith(":")) throw FluxException.InvalidAddress()
            val url = origin.toHttpUrlOrNull() ?: throw FluxException.InvalidAddress()
            return ServerAddress(url, token.ifEmpty { null })
        }

        fun isToken(value: String) = value.isNotEmpty() && value.all { it.isTokenCharacter() }
    }
}

internal fun Char.isTokenCharacter() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '-' || this == '_'

/** `http://host:port`, without the root path HttpUrl always prints. */
val HttpUrl.text: String get() = toString().removeSuffix("/")

@Serializable
data class SavedServer(val origin: String, val key: String? = null) {
    override fun toString() = "SavedServer($origin, ${if (key == null) "anonymous" else "paired"})"
}

/** Keeps a consumed link's new device key in memory if it can't be stored yet. */
data class ConnectionPlan(val target: ServerAddress, val saved: SavedServer?, val pending: SavedServer?) {
    private val origin get() = target.origin.text

    val key: String?
        get() = if (pending?.origin == origin) pending.key else saved?.takeIf { it.origin == origin }?.key

    val displacedOrigins: List<String>
        get() = listOfNotNull(saved, pending).filter { it.key != null && it.origin != origin }.map { it.origin }.distinct()

    val requiresConfirmation: Boolean get() = target.token != null || displacedOrigins.isNotEmpty()

    /** A server that already knows this device keeps its role, and the link stays unused. */
    fun claimToken(info: ServerInfo): String? = if (info.you == null) target.token else null
}
