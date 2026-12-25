package dev.vibecook.flux.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Errors with a message fit for the screen. Transport failures stay [IOException]s. */
sealed class FluxException(message: String) : Exception(message) {
    class InvalidAddress : FluxException("Enter the full http:// or https:// server address, or paste an owner link.")

    class InvalidResource : FluxException("The requested address is outside this Flux server.")

    class InvalidResponse :
        FluxException("This server sent an unexpected response. Check the address and Flux version.")

    class NotSaved : FluxException("This Fire TV couldn't save the server. Free up some storage, then connect again.")

    class Http(val status: Int, val detail: String) : FluxException(
        when {
            status == 421 -> "Flux doesn't recognize that address. Use the server's own network address or Tailscale " +
                "name, or allow this one on the server with --allow-host (FLUX_ALLOW_HOSTS in Docker)."
            detail.isEmpty() -> "Flux returned HTTP $status."
            else -> detail
        },
    )
}

@OptIn(ExperimentalSerializationApi::class)
internal val wire = Json {
    namingStrategy = JsonNamingStrategy.SnakeCase
    ignoreUnknownKeys = true // Newer servers add fields.
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

class FluxApi(val origin: HttpUrl, private val deviceKey: String? = null, private val client: OkHttpClient = sharedClient) {
    private val patient by lazy {
        client.newBuilder().readTimeout(0, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()
    }

    suspend fun server(): ServerInfo = get("/api/v1/server", ServerInfo.serializer())

    suspend fun home(): Home = get("/api/v1/home", Home.serializer())

    suspend fun libraries(): List<Library> = get("/api/v1/libraries", ListSerializer(Library.serializer()))

    suspend fun items(libraryId: Long, sort: String = "title", filter: String? = null, cursor: String? = null): ItemPage =
        get(
            "/api/v1/libraries/$libraryId/items", ItemPage.serializer(),
            "sort" to sort, "filter" to filter, "cursor" to cursor, "limit" to PAGE_SIZE,
        )

    suspend fun folders(libraryId: Long, folder: String = "", sort: String = "title", cursor: String? = null): FolderPage =
        get(
            "/api/v1/libraries/$libraryId/folders", FolderPage.serializer(),
            "folder" to folder, "sort" to sort, "cursor" to cursor, "limit" to PAGE_SIZE,
        )

    suspend fun search(query: String): List<MediaItem> =
        get("/api/v1/search", ListSerializer(MediaItem.serializer()), "q" to query)

    suspend fun item(id: Long): MediaItem = get("/api/v1/items/$id", MediaItem.serializer())

    suspend fun children(id: Long): List<MediaItem> =
        get("/api/v1/items/$id/children", ListSerializer(MediaItem.serializer()))

    suspend fun markWatched(id: Long, watched: Boolean) {
        post("/api/v1/items/$id/watched", Watched(watched), Watched.serializer())
    }

    suspend fun claim(token: String, name: String): String {
        if (!ServerAddress.isToken(token)) throw FluxException.InvalidAddress()
        val key = decode(post("/api/v1/owner/claim", Claim(token, name), Claim.serializer()), Claimed.serializer()).key
        if (!ServerAddress.isToken(key)) throw FluxException.InvalidResponse()
        return key
    }

    /**
     * The first time, the server reads a file that has no index from end to
     * end before it answers. That takes minutes for a big one, so there is no
     * limit: the person waiting can leave.
     */
    suspend fun play(body: PlayBody): PlayResponse =
        decode(post("/api/v1/play", body, PlayBody.serializer(), patient), PlayResponse.serializer())

    /**
     * Returns once the server has a whole subtitle file, which it then keeps.
     * The first time it may have to collect the lines from all of the film.
     */
    suspend fun awaitCaptions(path: String) {
        // Media, so without the device key.
        send(Request.Builder().url(resourceUrl(path)).build(), patient)
    }

    suspend fun reportProgress(sessionId: String, report: ProgressReport) {
        // The ID becomes a path segment.
        val valid = sessionId.isNotEmpty() && sessionId != "." && sessionId != ".." &&
            sessionId.all { it.isTokenCharacter() || it == '.' }
        if (!valid) throw FluxException.InvalidResource()
        post("/api/v1/sessions/$sessionId/progress", report, ProgressReport.serializer())
    }

    /**
     * The server never enlarges art of a known size. Provider art has none and
     * would be scaled up to any width, so ask for no more than its source has.
     */
    fun artUrl(art: ArtRef, width: Int, backdrop: Boolean = false): HttpUrl =
        resourceUrl(art.url, if (art.width == null) minOf(width, if (backdrop) 1280 else 640) else width)

    /** Resolves artwork and stream paths from the server, which must stay on its origin. */
    fun resourceUrl(path: String, width: Int? = null): HttpUrl {
        val url = if (path.isEmpty() || path.startsWith("//") || '\\' in path) null else origin.resolve(path)
        val sameOrigin = url != null && url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null
        if (!sameOrigin) throw FluxException.InvalidResource()
        return if (width == null) url else url.newBuilder().setQueryParameter("w", width.toString()).build()
    }

    private suspend fun <T> get(path: String, type: KSerializer<T>, vararg query: Pair<String, String?>): T {
        val url = resourceUrl(path).newBuilder()
        for ((name, value) in query) if (!value.isNullOrEmpty()) url.addQueryParameter(name, value)
        return decode(send(request(url.build()).build()), type)
    }

    private suspend fun <B> post(path: String, body: B, type: KSerializer<B>, client: OkHttpClient = this.client): String =
        send(request(resourceUrl(path)).post(wire.encodeToString(type, body).toRequestBody(JSON)).build(), client)

    private fun request(url: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(url).header("Accept", "application/json").header("X-Flux-Request", "1")
        if (deviceKey != null) builder.header("X-Flux-Device", deviceKey)
        return builder
    }

    private fun <T> decode(text: String, type: KSerializer<T>): T = try {
        wire.decodeFromString(type, text)
    } catch (_: SerializationException) {
        throw FluxException.InvalidResponse()
    }

    private suspend fun send(request: Request, client: OkHttpClient = this.client): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use(::read) }
                result.fold(continuation::resume, continuation::resumeWithException)
            }
        })
    }

    private fun read(response: Response): String {
        if (response.isSuccessful) return response.body.string()
        val type = response.body.contentType()
        val plain = type?.type == "text" && type.subtype == "plain"
        throw FluxException.Http(response.code, if (plain) response.peekBody(400).string().trim() else "")
    }

    @Serializable
    private data class Watched(val watched: Boolean)

    @Serializable
    private class Claim(val token: String, val name: String)

    @Serializable
    private class Claimed(val key: String)

    companion object {
        private const val PAGE_SIZE = "60"
        private val JSON = "application/json".toMediaType()

        /**
         * A 307 or 308 could replay a device header and a one-time claim body
         * elsewhere, and claims must not reach a disk cache.
         */
        val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .cache(null)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }
}
