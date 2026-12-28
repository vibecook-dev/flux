import SwiftUI

struct LibraryRoute: Hashable {
    let library: Library
    var folder: FolderEntry?
    var folderOrder = "title"
}

struct LibraryScreen: View {
    @Environment(\.dynamicTypeSize) private var textSize

    var body: some View {
        CatalogResults(reloadOnChange: false, fetch: { try await $0.libraries() }) { libraries in
            if libraries.isEmpty {
                ContentUnavailableView("No libraries", systemImage: "books.vertical",
                                       description: Text("Add a library on your Flux server to get started."))
                    .containerRelativeFrame(.vertical)
            } else {
                LazyVGrid(columns: libraryColumns(textSize), spacing: 14) {
                    ForEach(libraries) { library in
                        NavigationLink(value: LibraryRoute(library: library)) {
                            LibraryRow(symbol: symbol(for: library), name: library.name, detail: detail(for: library))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding()
            }
        }
        .navigationTitle("Library")
    }

    private func symbol(for library: Library) -> String {
        switch library.kind {
        case "movies": "film"
        case "shows": "tv"
        case "videos": "video"
        case "photos": "photo.on.rectangle.angled"
        case "photos_videos": "photo.on.rectangle"
        default: "rectangle.stack"
        }
    }

    private func detail(for library: Library) -> String {
        let noun = library.combinesMedia ? "item" : library.kind == "photos" ? "photo" : library.kind == "videos" ? "video" : "title"
        let total = "\(library.itemCount.formatted()) \(noun)" + (library.itemCount == 1 ? "" : "s")
        switch library.scan.state {
        case "scanning": return "\(total) · Scanning"
        case "error": return "\(total) · Scan failed"
        case "unavailable": return "\(total) · Source unavailable"
        default: return total
        }
    }
}

private func libraryColumns(_ size: DynamicTypeSize) -> [GridItem] {
    [GridItem(size.isAccessibilitySize ? .flexible() : .adaptive(minimum: 260), spacing: 14)]
}

private struct LibraryRow: View {
    let symbol: String
    let name: String
    let detail: String

    var body: some View {
        HStack(spacing: 14) {
            Image(systemName: symbol)
                .font(.title2)
                .foregroundStyle(Color.flux)
                .frame(minWidth: 34)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 5) {
                Text(name)
                    .font(.system(.headline, design: .rounded))
                    .lineLimit(2)
                Text(detail)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Image(systemName: "chevron.right")
                .font(.footnote.bold())
                .foregroundStyle(.tertiary)
                .accessibilityHidden(true)
        }
        .multilineTextAlignment(.leading)
        .padding()
        .background(Color.panel, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

struct LibraryPage: View {
    @Environment(FluxSession.self) private var session
    let route: LibraryRoute
    @State private var allVideos = false
    @State private var order = "title"
    @State private var folderOrder: String
    @State private var filter = LibraryFilter.all

    init(route: LibraryRoute) {
        self.route = route
        _folderOrder = State(initialValue: route.folderOrder)
    }

    private var isVideos: Bool { route.library.kind == "videos" }
    private var browsingFolders: Bool { isVideos && !allVideos }
    private var query: LibraryQuery {
        LibraryQuery(
            library: route.library,
            folder: browsingFolders ? (route.folder?.folder ?? "") : nil,
            order: browsingFolders ? folderOrder : order,
            filter: browsingFolders ? .all : filter
        )
    }

    var body: some View {
        let query = self.query
        VStack(spacing: 0) {
            if isVideos && route.folder == nil {
                Picker("Browse videos", selection: $allVideos) {
                    Text("Folders").tag(false)
                    Text("All Videos").tag(true)
                }
                .pickerStyle(.segmented)
                .padding([.horizontal, .bottom])
            }
            CatalogResults(reloadOnChange: query.filter.dependsOnProgress,
                           fetch: { try await query.fetch(api: $0, cursor: nil) }) { page in
                LibraryContents(query: query, first: page, revision: session.changes.revision)
                    .id(page.id)
            }
            // Each order and filter has its own opaque cursor sequence.
            .id(query)
        }
        .background(Color.canvas)
        .navigationTitle(route.folder?.name ?? route.library.name)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if !browsingFolders {
                    Menu {
                        Picker("Show", selection: $filter) {
                            ForEach(LibraryFilter.allCases, id: \.self) { option in
                                Text(option.label).tag(option)
                            }
                        }
                    } label: {
                        let icon = "line.3.horizontal.decrease.circle"
                        Label("Filter", systemImage: filter == .all ? icon : icon + ".fill")
                    }
                    .accessibilityValue(filter.label)
                }
                Menu {
                    Picker("Sort by", selection: browsingFolders ? $folderOrder : $order) {
                        Text("Title A–Z").tag("title")
                        Text("Title Z–A").tag("-title")
                        if browsingFolders {
                            Text("Newest Files").tag("-date")
                            Text("Oldest Files").tag("date")
                        } else {
                            Text("Recently Added").tag("-added")
                            Text("Earliest Added").tag("added")
                            Text("Newest Releases").tag("-year")
                            Text("Oldest Releases").tag("year")
                        }
                        Text("Shortest").tag("duration")
                        Text("Longest").tag("-duration")
                    }
                } label: {
                    Label("Sort", systemImage: "arrow.up.arrow.down")
                }
            }
        }
    }
}

private enum LibraryFilter: String, CaseIterable {
    case all, unwatched, inProgress = "in_progress", uhd = "4k", hdr

    var dependsOnProgress: Bool { self == .unwatched || self == .inProgress }

    var label: String {
        switch self {
        case .all: "All"
        case .unwatched: "Unwatched"
        case .inProgress: "In Progress"
        case .uhd: "4K"
        case .hdr: "HDR"
        }
    }
}

private struct LibraryQuery: Hashable {
    let library: Library
    /// nil requests the whole library, "" is its top folder.
    let folder: String?
    let order: String
    let filter: LibraryFilter

    func fetch(api: FluxAPI, cursor: String?) async throws -> LibraryBatch {
        if let folder {
            let page = try await api.folders(libraryID: library.id, folder: folder, sort: order, cursor: cursor)
            return LibraryBatch(folders: page.folders, items: page.items, next: page.next, total: page.total)
        }
        let page = try await api.items(libraryID: library.id, sort: order,
                                       filter: filter == .all ? nil : filter.rawValue, cursor: cursor)
        return LibraryBatch(folders: [], items: page.items, next: page.next, total: page.total)
    }
}

private struct LibraryBatch: Sendable {
    let id = UUID()
    let folders: [FolderEntry]
    let items: [MediaItem]
    let next: String?
    let total: Int?
}

private struct LibraryContents: View {
    @Environment(FluxSession.self) private var session
    @Environment(\.dynamicTypeSize) private var textSize
    let query: LibraryQuery
    let first: LibraryBatch
    @State private var listing: LibraryListing
    @State private var error: Error?
    @State private var refreshedRevision: Int

    init(query: LibraryQuery, first: LibraryBatch, revision: Int) {
        self.query = query
        self.first = first
        _listing = State(initialValue: LibraryListing(items: first.items, next: first.next))
        _refreshedRevision = State(initialValue: revision)
    }

    var body: some View {
        if first.folders.isEmpty && listing.items.isEmpty && listing.cursor == nil {
            ContentUnavailableView(
                query.filter == .all ? "No titles yet" : "No matching titles",
                systemImage: query.filter == .all ? "film" : "line.3.horizontal.decrease.circle",
                description: Text(query.filter == .all ? "Pull to refresh after the next scan." : "Try a different filter.")
            )
            .containerRelativeFrame(.vertical)
        } else {
            LazyVStack(spacing: 24) {
                // Each folder page repeats the same subfolders. Display them once.
                if !first.folders.isEmpty {
                    LazyVGrid(columns: libraryColumns(textSize), spacing: 12) {
                        ForEach(first.folders) { folder in
                            NavigationLink(value: LibraryRoute(library: query.library, folder: folder, folderOrder: query.order)) {
                                LibraryRow(
                                    symbol: "folder.fill", name: folder.name,
                                    detail: folder.itemCount.formatted() + (folder.itemCount == 1 ? " video" : " videos")
                                )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
                if !listing.items.isEmpty {
                    VStack(alignment: .leading, spacing: 16) {
                        if query.filter != .all || !first.folders.isEmpty {
                            HStack {
                                Text(query.filter == .all ? "Videos" : query.filter.label)
                                    .font(.system(.title3, design: .rounded, weight: .semibold))
                                if let total = first.total {
                                    Text(total, format: .number).foregroundStyle(.secondary)
                                }
                            }
                            .accessibilityElement(children: .combine)
                            .accessibilityAddTraits(.isHeader)
                        }
                        PosterGrid(items: listing.items)
                            .task(id: session.changes.revision) { await refreshProgress() }
                    }
                }
                if let cursor = listing.cursor {
                    if error != nil {
                        Button("Retry loading more", systemImage: "arrow.clockwise") { error = nil }
                            .frame(minHeight: 44)
                    } else {
                        ProgressView("Loading more…")
                            .task(id: cursor) { await append(cursor) }
                    }
                }
            }
            .padding()
        }
    }

    // Refresh just the affected rows, including shows when an episode changes.
    @MainActor
    private func refreshProgress() async {
        let changes = session.changes
        guard changes.revision != refreshedRevision,
              changes.catalogRevision <= refreshedRevision,
              !query.filter.dependsOnProgress else { return }
        let ids = listing.items.compactMap {
            changes.needsRefresh($0, since: refreshedRevision) ? $0.id : nil
        }
        var complete = true
        for id in ids {
            if Task.isCancelled { return }
            guard let update = try? await session.api.item(id) else { complete = false; continue }
            guard !Task.isCancelled else { return }
            listing.updateWatchState(from: update)
        }
        if complete { refreshedRevision = changes.revision }
    }

    @MainActor
    private func append(_ requested: String) async {
        do {
            let page = try await query.fetch(api: session.api, cursor: requested)
            guard !Task.isCancelled, listing.cursor == requested else { return }
            listing.append(page.items, next: page.next)
        } catch {
            if !Task.isCancelled && listing.cursor == requested { self.error = error }
        }
    }
}

struct PosterGrid: View {
    let items: [MediaItem]
    var showParent = false
    @Environment(\.horizontalSizeClass) private var sizeClass
    @ScaledMetric(relativeTo: .body) private var minimumWidth: CGFloat = 106

    var body: some View {
        let width = min(260, sizeClass == .regular ? minimumWidth * 1.4 : minimumWidth)
        LazyVGrid(columns: [GridItem(.adaptive(minimum: width), spacing: 12, alignment: .top)], spacing: 20) {
            ForEach(items) { item in
                NavigationLink(value: ItemRoute(id: item.id)) {
                    VStack(alignment: .leading, spacing: 2) {
                        PosterCard(item: item)
                        if showParent, let parent = item.parentTitle {
                            Text(parent)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                        }
                    }
                    .multilineTextAlignment(.leading)
                    .accessibilityElement(children: .combine)
                }
                .buttonStyle(.plain)
            }
        }
    }
}
