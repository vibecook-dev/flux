package dev.vibecook.flux.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Where the app keeps the one server it is connected to. */
interface ServerStore {
    suspend fun load(): SavedServer?

    /** Null forgets the server. If this fails, [load] still returns the one from before. */
    suspend fun save(server: SavedServer?)
}

/** Connects to a server, and pairs with it when the address is an owner link. */
class Connector(
    private val store: ServerStore,
    private val deviceName: String,
    private val client: OkHttpClient = FluxApi.sharedClient,
) {
    /** What the user has to agree to. The server has already answered at this address. */
    data class Review(val plan: ConnectionPlan, val info: ServerInfo) {
        val claimsLink: Boolean get() = plan.claimToken(info) != null
    }

    sealed interface Result {
        class Connected(val api: FluxApi, val info: ServerInfo) : Result

        class NeedsReview(val review: Review) : Result
    }

    /** A new key whose link is spent, until [store] has it. */
    private var pending: SavedServer? = null

    suspend fun savedAddress(): ServerAddress? = store.load()?.let { ServerAddress.parse(it.origin) }

    /** [approved] is the review the user accepted. If the saved server changed since, there is a new one. */
    suspend fun connect(target: ServerAddress, approved: Review? = null): Result {
        val saved = store.load()
        val plan = ConnectionPlan(target, saved, pending)
        var api = FluxApi(target.origin, plan.key, client)
        var info = if (approved?.plan == plan) approved.info else api.server()
        if (plan.requiresConfirmation && approved?.plan != plan) return Result.NeedsReview(Review(plan, info))

        var key = plan.key
        val token = plan.claimToken(info)
        if (token != null) {
            // Not to be cancelled halfway: the link would be spent and the key lost.
            key = withContext(NonCancellable) {
                api.claim(token, deviceName).also { pending = SavedServer(target.origin.text, it) }
            }
            currentCoroutineContext().ensureActive()
            api = FluxApi(target.origin, key, client)
        }
        val server = SavedServer(target.origin.text, key)
        if (server != saved) store.save(server)
        pending = null
        if (token != null) info = api.server()
        return Result.Connected(api, info)
    }

    suspend fun forget() {
        store.save(null)
        pending = null
    }
}
