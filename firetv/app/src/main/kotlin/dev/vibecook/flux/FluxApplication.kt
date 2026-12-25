package dev.vibecook.flux

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.vibecook.flux.core.Connector
import dev.vibecook.flux.core.SavedServer
import dev.vibecook.flux.core.ServerStore
import dev.vibecook.flux.ui.FluxApp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.withContext

class FluxApplication : Application() {
    /** Lives as long as the process: the last position is sent after the player has closed. */
    val model by lazy { AppModel(Connector(PreferencesStore(this), "Flux on Fire TV"), MainScope()) }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val model = (application as FluxApplication).model
        setContent { FluxApp(model, onExit = ::finish) }
    }
}

/** The app's private storage, which the manifest keeps out of backups. */
private class PreferencesStore(context: Context) : ServerStore {
    private val preferences by lazy { context.getSharedPreferences("server", Context.MODE_PRIVATE) }

    override suspend fun load(): SavedServer? = withContext(Dispatchers.IO) {
        preferences.getString("origin", null)?.let { SavedServer(it, preferences.getString("key", null)) }
    }

    override suspend fun save(server: SavedServer?) = withContext(Dispatchers.IO) {
        val saved = preferences.edit().clear().apply {
            if (server != null) putString("origin", server.origin).putString("key", server.key)
        }.commit()
        if (!saved) throw IOException("Couldn't write the server's address.")
    }
}
