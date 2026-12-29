package dev.vibecook.flux

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.vibecook.flux.core.CatalogChanges
import dev.vibecook.flux.core.Connector
import dev.vibecook.flux.core.FluxApi
import dev.vibecook.flux.core.FluxException
import dev.vibecook.flux.core.MediaItem
import dev.vibecook.flux.core.ServerAddress
import dev.vibecook.flux.core.ServerInfo
import dev.vibecook.flux.core.text
import dev.vibecook.flux.ui.Navigator
import java.io.IOException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Null for anything that isn't a failed request: a bug or a cancellation must not end up as a message. */
val Throwable.forScreen: String?
    get() = when (this) {
        is FluxException -> message
        is SSLException -> "Fire TV doesn’t trust this server’s certificate. Use its Tailscale name, or http:// at home."
        is IOException -> "Flux didn’t answer. Check that it is running and that this Fire TV is on the same network."
        else -> null
    }

private const val SCHEME = "http://"

/** The connection, and what a connection attempt needs from the user. */
class AppModel(private val connector: Connector, private val scope: CoroutineScope) {
    var session by mutableStateOf<Session?>(null)
        private set
    var restoring by mutableStateOf(true)
        private set
    var connecting by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var review by mutableStateOf<Connector.Review?>(null)
        private set

    /** Counts how often the app came to the front, where Home should show what is new. */
    var visits by mutableIntStateOf(0)
        private set

    fun visit() {
        visits++
    }

    /** What the address field starts with. */
    var address by mutableStateOf(SCHEME)

    private var attempt: Job? = null

    init {
        attempt {
            connector.savedAddress()?.let {
                address = it.origin.text
                connector.connect(it)
            }
        }
    }

    fun connect() {
        val target = try {
            // A phone or adb types a whole address after the scheme that is already there.
            ServerAddress.parse(address.removePrefix(SCHEME).takeIf { "://" in it } ?: address)
        } catch (e: FluxException) {
            message = e.message
            return
        }
        attempt { connector.connect(target) }
    }

    fun accept(review: Connector.Review) {
        this.review = null
        attempt { connector.connect(review.plan.target, review) }
    }

    fun cancel() {
        attempt?.cancel()
        review = null
        message = null
    }

    fun forget() {
        cancel()
        connecting = false
        attempt = scope.launch {
            try {
                connector.forget()
                address = SCHEME
                session = null
            } catch (e: Exception) {
                message = e.forScreen ?: throw e
            }
        }
    }

    private fun attempt(connect: suspend () -> Connector.Result?) {
        attempt?.cancel()
        message = null
        connecting = true
        attempt = scope.launch {
            try {
                when (val result = connect()) {
                    is Connector.Result.Connected -> {
                        address = result.api.origin.text
                        session = Session(result.api, result.info, scope)
                    }
                    is Connector.Result.NeedsReview -> review = result.review
                    null -> Unit
                }
            } catch (e: Exception) {
                message = e.forScreen ?: throw e
            } finally {
                // A cancelled attempt ends after its successor has started.
                if (attempt == coroutineContext[Job]) {
                    connecting = false
                    restoring = false
                }
            }
        }
    }
}

/** One connection to a server, and what its pages share. */
class Session(val api: FluxApi, info: ServerInfo, val scope: CoroutineScope) {
    var info by mutableStateOf(info)
    val navigator = Navigator(this)
    val changes = CatalogChanges()

    /** [CatalogChanges.revision], for Compose to observe. */
    var revision by mutableIntStateOf(0)
        private set
    var catalogRevision by mutableIntStateOf(0)
        private set

    fun refresh() {
        changes.refreshCatalog()
        publish()
    }

    fun recordWatch(item: MediaItem) {
        changes.recordWatch(item)
        publish()
    }

    private fun publish() {
        revision = changes.revision
        catalogRevision = changes.catalogRevision
    }
}
