import SwiftUI

private struct HomeFeed: Sendable {
    let home: Home
    let libraries: [Library]

    static func load(_ api: FluxAPI) async throws -> HomeFeed {
        async let home = api.home()
        // Names and links enhance each shelf. A failed library request
        // shouldn't prevent playback from the home feed.
        async let libraries = try? api.libraries()
        return try await HomeFeed(home: home, libraries: libraries ?? [])
    }
}

struct HomeScreen: View {
    @Environment(FluxSession.self) private var session

    var body: some View {
        CatalogResults(fetch: HomeFeed.load) { feed in
            if let lead = feed.home.featured {
                LazyVStack(alignment: .leading, spacing: 26) {
                    FeatureCard(item: lead.item, heading: lead.heading)
                        .padding(.horizontal, 16)
                    let more = feed.home.continueWatching.filter { $0.id != lead.item.id }
                    if !more.isEmpty {
                        HomeShelf(title: "Continue watching", items: more, wide: true)
                    }
                    if feed.home.rows.count > 1 {
                        ForEach(feed.home.rows, id: \.libraryId) { row in
                            let library = feed.libraries.first { $0.id == row.libraryId }
                            HomeShelf(title: library?.name ?? row.title, items: row.items, library: library)
                        }
                    } else if !feed.home.recentlyAdded.isEmpty {
                        HomeShelf(title: "Recently added", items: feed.home.recentlyAdded,
                                  library: feed.libraries.count == 1 ? feed.libraries.first : nil)
                    }
                }
                .padding(.vertical, 14)
            } else if feed.libraries.contains(where: { $0.hasTimeline }) {
                LazyVStack(alignment: .leading, spacing: 16) {
                    Text("Photo libraries").font(.title2.bold())
                    ForEach(feed.libraries.filter { $0.hasTimeline }) { library in
                        NavigationLink(value: LibraryRoute(library: library)) {
                            Label(library.name, systemImage: "photo.on.rectangle.angled")
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding()
                                .background(Color.panel, in: RoundedRectangle(cornerRadius: 16))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding()
            } else {
                ContentUnavailableView(
                    "No titles yet", systemImage: "film.stack",
                    description: Text("Add a library or finish a scan on your server, then pull to refresh.")
                )
                .containerRelativeFrame(.vertical)
            }
        }
        .navigationTitle("Home")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarLeading) {
                HStack(spacing: 6) {
                    FluxMark().frame(width: 26, height: 20)
                    Text("flux").font(.system(.title2, design: .rounded, weight: .bold))
                }
            }
            ToolbarItem(placement: .principal) { Color.clear.frame(width: 1, height: 1) }
            ToolbarItem(placement: .topBarTrailing) {
                Label(session.info.name, systemImage: "server.rack")
                    .labelStyle(.titleAndIcon)
                    .font(.subheadline)
                    .lineLimit(1)
                    .foregroundStyle(.secondary)
            }
        }
    }
}

private struct FeatureCard: View {
    @Environment(FluxSession.self) private var session
    @Environment(\.horizontalSizeClass) private var sizeClass
    let item: MediaItem
    let heading: String

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Spacer(minLength: 110)
            Text(heading.uppercased())
                .font(.caption2.bold())
                .tracking(1.8)
                .foregroundStyle(Color.flux)
            VStack(alignment: .leading, spacing: 4) {
                if let parent = item.parentTitle {
                    Text(parent).font(.headline).foregroundStyle(.secondary)
                }
                Text(item.title)
                    .font(.system(.largeTitle, design: .rounded, weight: .bold))
                    .lineLimit(3)
                    .accessibilityAddTraits(.isHeader)
                if !item.metadataLine.isEmpty {
                    Text(item.metadataLine).font(.subheadline).foregroundStyle(.white.opacity(0.85))
                }
            }
            if let fraction = item.resumeFraction, let label = item.remaining {
                HStack {
                    ProgressView(value: fraction)
                    Text(label).font(.caption.weight(.medium))
                }
            }
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { actions }
                    .fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 12) { actions }
            }
            .buttonStyle(.plain)
            .font(.headline)
            .padding(.top, 3)
        }
        .padding(20)
        .frame(maxWidth: .infinity, minHeight: sizeClass == .regular ? 430 : 350, alignment: .bottomLeading)
        .background {
            ZStack {
                Artwork(art: item.backdrop ?? item.poster, width: 1280, symbol: item.symbol)
                LinearGradient(colors: [.clear, .black.opacity(0.58), .black.opacity(0.96)],
                               startPoint: .top, endPoint: .bottom)
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 24).strokeBorder(.white.opacity(0.09)))
    }

    @ViewBuilder private var actions: some View {
        if item.canPlay {
            Button {
                session.playback = PlaybackRequest(item: item)
            } label: {
                Label(item.playTitle, systemImage: "play.fill")
                    .padding(.horizontal, 20)
                    .padding(.vertical, 8)
                    .frame(minHeight: 46)
                    .background(Color.flux, in: Capsule())
                    .foregroundStyle(Color.canvas)
            }
        }
        NavigationLink(value: ItemRoute(id: item.id)) {
            Label("Details", systemImage: "info.circle")
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .frame(minHeight: 46)
                .background(.ultraThinMaterial, in: Capsule())
        }
    }
}

private struct HomeShelf: View {
    let title: String
    let items: [MediaItem]
    var library: Library?
    var wide = false
    @Environment(\.horizontalSizeClass) private var sizeClass
    @ScaledMetric(relativeTo: .subheadline) private var posterWidth: CGFloat = 126
    @ScaledMetric(relativeTo: .headline) private var episodeWidth: CGFloat = 226

    private var width: CGFloat {
        let scale: CGFloat = sizeClass == .regular ? 1.3 : 1
        return wide ? min(320, episodeWidth * scale) : min(245, posterWidth * scale)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Group {
                if let library {
                    NavigationLink(value: LibraryRoute(library: library)) {
                        HStack(spacing: 5) {
                            Text(title)
                            Image(systemName: "chevron.right").font(.subheadline).foregroundStyle(.secondary)
                        }
                    }.buttonStyle(.plain)
                } else {
                    Text(title)
                }
            }
            .font(.system(.title3, design: .rounded, weight: .bold))
            .accessibilityAddTraits(.isHeader)
            .padding(.horizontal, 18)
            ScrollView(.horizontal) {
                LazyHStack(alignment: .top, spacing: 12) {
                    ForEach(items) { item in
                        NavigationLink(value: ItemRoute(id: item.id)) {
                            if wide {
                                ContinueCard(item: item).frame(width: width)
                            } else {
                                PosterCard(item: item).frame(width: width)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .scrollTargetLayout()
            }
            .contentMargins(.horizontal, 16, for: .scrollContent)
            .scrollIndicators(.hidden)
            .scrollTargetBehavior(.viewAligned)
        }
    }
}

private struct ContinueCard: View {
    @Environment(\.dynamicTypeSize) private var textSize
    let item: MediaItem

    private var status: String {
        let label = item.available ? (item.remaining ?? "Up next") : "Offline"
        return [item.subtitle, label].compactMap { $0 }.joined(separator: " · ")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            Artwork(art: item.backdrop ?? item.poster, width: 640, symbol: item.symbol)
                .aspectRatio(16.0 / 9, contentMode: .fit)
                .overlay(alignment: .bottom) {
                    if let fraction = item.resumeFraction { ProgressView(value: fraction) }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .opacity(item.available ? 1 : 0.55)
            Text(item.parentTitle ?? item.title).font(.headline)
            Text(status).font(.caption).foregroundStyle(.secondary)
        }
        .lineLimit(textSize.isAccessibilitySize ? 3 : 1)
        .multilineTextAlignment(.leading)
        .accessibilityElement(children: .combine)
    }
}
