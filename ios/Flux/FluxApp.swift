import Observation
import SwiftUI

@main
struct FluxApp: App {
    @State private var session: FluxSession?

    var body: some Scene {
        WindowGroup {
            Group {
                if let session {
                    MainTabs(disconnect: { self.session = nil })
                        .environment(session)
                } else {
                    ConnectScreen { self.session = $0 }
                }
            }
            .preferredColorScheme(.dark)
            .tint(Color.flux)
        }
    }
}

/// Every connection owns its navigation, media cache and playback. Disconnecting
/// removes the entire subtree, including any paths into the previous library.
@MainActor
@Observable
final class FluxSession {
    let api: FluxAPI
    let artwork = ArtworkStore()
    var info: ServerInfo
    private(set) var changes = CatalogChanges()

    var playback: PlaybackRequest? {
        didSet {
            if playback == nil, let oldValue { watchStateChanged(oldValue.item) }
        }
    }

    init(api: FluxAPI, info: ServerInfo) {
        self.api = api
        self.info = info
    }

    func watchStateChanged(_ item: MediaItem) {
        changes.recordWatch(item)
    }

    func refreshCatalog() {
        changes.refreshCatalog()
    }
}

struct ItemRoute: Hashable {
    let id: Int64
}

private struct MainTabs: View {
    @Environment(FluxSession.self) private var session
    let disconnect: () -> Void

    var body: some View {
        @Bindable var session = session
        TabView {
            NavigationStack { HomeScreen().fluxDestinations() }
                .tabItem { Label("Home", systemImage: "house.fill") }

            NavigationStack { LibraryScreen().fluxDestinations() }
                .tabItem { Label("Library", systemImage: "rectangle.stack.fill") }

            NavigationStack { SearchScreen().fluxDestinations() }
                .tabItem { Label("Search", systemImage: "magnifyingglass") }

            NavigationStack { ServerScreen(disconnect: disconnect) }
                .tabItem { Label("Server", systemImage: "server.rack") }
        }
        .fullScreenCover(item: $session.playback) { request in
            PlayerScreen(api: session.api, request: request)
        }
    }
}

private extension View {
    @MainActor
    func fluxDestinations() -> some View {
        navigationDestination(for: ItemRoute.self) { ItemScreen(id: $0.id) }
            .navigationDestination(for: LibraryRoute.self) { route in
                if route.library.hasTimeline {
                    PhotoLibraryPage(library: route.library)
                } else {
                    LibraryPage(route: route)
                }
            }
    }
}
