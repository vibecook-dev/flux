package dev.vibecook.flux.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import dev.vibecook.flux.AppModel
import dev.vibecook.flux.Session
import dev.vibecook.flux.core.Connector
import dev.vibecook.flux.core.text
import dev.vibecook.flux.forScreen

class ServerPage(private val session: Session) : Page() {
    private var forgetting by mutableStateOf(false)

    @Composable
    override fun Content() {
        val model = LocalModel.current
        LaunchedEffect(session.revision) {
            try {
                session.info = session.api.server()
            } catch (e: Exception) {
                // The page still shows what was known.
                if (e.forScreen == null) throw e
            }
        }
        val info = session.info
        val you = info.you
        Column(
            Modifier.fillMaxSize().padding(top = TOP_BAR + 24.dp).padding(horizontal = Overscan.horizontal),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(info.name, style = Type.title)
            Fact("Address", session.api.origin.text)
            Fact("Version", info.version)
            Fact("Network", network(info.path))
            Fact("Signed in", if (you == null) "Anonymous, sharing a watch history with other guests" else "${you.displayName}, ${you.role}")
            Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FluxButton("Refresh", Modifier.remembersFocus("refresh", first = true), Icons.restart, onClick = session::refresh)
                FluxButton("Change server", Modifier.remembersFocus("change")) { session.navigator.open(ConnectPage(model)) }
                FluxButton("Forget server", Modifier.remembersFocus("forget")) { forgetting = true }
            }
            model.message?.let {
                Text(it, Modifier.widthIn(max = 640.dp).semantics { liveRegion = LiveRegionMode.Assertive }, Palette.warning)
            }
            Text(
                "Artwork and descriptions may come from TMDB. Flux uses the TMDB API but is not endorsed or certified by TMDB.",
                Modifier.padding(top = 20.dp).widthIn(max = 620.dp), Palette.textDim, style = Type.caption,
            )
        }
        if (forgetting) {
            ConfirmDialog(
                "Forget this server?",
                listOf("You can connect again with its address. If this Fire TV was paired, you will need a new owner link to pair it again."),
                "Forget", onDismiss = { forgetting = false },
            ) {
                forgetting = false
                model.forget()
            }
        }
    }

    @Composable
    private fun Fact(name: String, value: String) = Row {
        Text(name, Modifier.width(120.dp), Palette.textDim)
        Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }

    private fun network(path: String) = when (path) {
        "localhost" -> "This device"
        "lan" -> "Local network"
        "tailnet-direct" -> "Tailscale, direct"
        "tailnet-relay" -> "Tailscale, relayed"
        "tailnet" -> "Tailscale"
        else -> path
    }
}

/** Reached from the Server page, over a session that goes on until another server answers. */
class ConnectPage(private val model: AppModel) : Page() {
    @Composable
    override fun Content() {
        val session = model.session
        BackHandler(session != null) {
            // Or another server's answer could end a film that is playing by then.
            model.cancel()
            session?.navigator?.back()
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = Overscan.horizontal, vertical = Overscan.vertical),
            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        ) {
            Text("Connect to Flux", style = Type.hero)
            Text("Enter your server’s address, for example http://192.168.1.20:8097.", color = Palette.textDim)
            FluxTextField(
                model.address, { model.address = it }, "Server address",
                Modifier.width(560.dp).remembersFocus("address", first = true), KeyboardType.Uri, ImeAction.Go, model::connect,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                FluxButton(if (model.connecting) "Connecting…" else "Connect", Modifier.remembersFocus("connect"), primary = true, onClick = model::connect)
                if (model.connecting) FluxButton("Cancel", Modifier.remembersFocus("cancel"), onClick = model::cancel)
            }
            model.message?.let {
                Text(it, Modifier.widthIn(max = 640.dp).semantics { liveRegion = LiveRegionMode.Assertive }, Palette.warning)
            }
            Text(
                "This Fire TV has to be on the same network as the server, or reach it through Tailscale. Flux only answers other " +
                    "devices once it is started with --lan 0.0.0.0:8097. In Docker the port is 8096. An owner link works here too.",
                Modifier.widthIn(max = 640.dp), Palette.textDim, style = Type.caption,
            )
        }
        model.review?.let { Review(it) }
    }

    @Composable
    private fun Review(review: Connector.Review) {
        val origin = review.plan.target.origin
        val you = review.info.you
        val paragraphs = buildList {
            when {
                review.claimsLink -> {
                    add("This one-time link makes this Fire TV an owner of ${review.info.name}. The app keeps a device key for it.")
                    if (!origin.isHttps) add("HTTP sends the link and the device key without encryption. Use it only on a network you trust.")
                }
                review.plan.target.token != null && you != null ->
                    add("The server already knows this Fire TV as ${you.role}, so the link stays unused.")
            }
            for (other in review.plan.displacedOrigins) {
                add("This deletes the device key for $other. You will need a new owner link to pair with it again.")
            }
        }
        val action = if (review.claimsLink) "Claim link and connect" else "Connect"
        ConfirmDialog("Connect to ${origin.text}?", paragraphs, action, onDismiss = model::cancel) { model.accept(review) }
    }
}
