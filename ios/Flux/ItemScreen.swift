import AVFoundation
import SwiftUI

struct ItemScreen: View {
    let id: Int64

    private struct Details: Sendable {
        let item: MediaItem
        let children: [MediaItem]
    }

    var body: some View {
        CatalogResults(fetch: { api in
            async let item = api.item(id)
            async let children = api.children(id)
            return try await Details(item: item, children: children)
        }) { details in
            ItemContent(item: details.item, children: details.children)
        }
        .id(id)
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct ItemContent: View {
    @Environment(FluxSession.self) private var session
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.dynamicTypeSize) private var textSize
    let item: MediaItem
    let children: [MediaItem]
    @State private var version: Int64?
    @State private var audio: Int?
    @State private var subtitles: Int?
    @State private var confirming = false
    @State private var updating = false
    @State private var failure: String?

    private var versions: [MediaAsset] { item.assets.filter(\.available) }

    private var asset: MediaAsset? {
        versions.first { $0.id == version }
            ?? MediaAsset.preferred(in: versions, displayHDR: AVPlayer.eligibleForHDRPlayback)
    }

    private var watchedLabel: String {
        let action = item.isWatched ? "unwatched" : "watched"
        return item.isSeries ? "Mark all episodes \(action)" : "Mark \(action)"
    }

    var body: some View {
        LazyVStack(alignment: .leading, spacing: 20) {
            header
            VStack(alignment: .leading, spacing: 18) {
                if !item.available {
                    Label("Source offline", systemImage: "externaldrive.badge.xmark")
                        .foregroundStyle(.orange)
                } else if item.canPlay {
                    playControls
                }
                if let overview = item.overview, !overview.isEmpty {
                    Text(overview).font(.body).lineSpacing(3).textSelection(.enabled)
                }
                if !item.genres.isEmpty {
                    Text(item.genres.joined(separator: "  ·  "))
                        .font(.subheadline).foregroundStyle(.secondary)
                }
                if let asset, item.canPlay {
                    PlaybackOptions(versions: versions, asset: asset, version: $version,
                                    audio: $audio, subtitles: $subtitles, play: play)
                }
                if item.kind == "episode", let show = item.showId {
                    NavigationLink(value: ItemRoute(id: show)) {
                        Label(item.parentTitle ?? "View show", systemImage: "tv")
                            .frame(minHeight: 44)
                    }
                }
                Button {
                    if item.isSeries { confirming = true } else { markWatched() }
                } label: {
                    Label(watchedLabel, systemImage: item.isWatched ? "arrow.uturn.backward" : "checkmark.circle")
                        .frame(minHeight: 44)
                }
                .disabled(updating)
                .confirmationDialog("\(watchedLabel)?", isPresented: $confirming, titleVisibility: .visible) {
                    Button(watchedLabel) { markWatched() }
                } message: {
                    Text("This changes the watching history for every episode of \(item.title).")
                }
                if let failure { Text(failure).font(.callout).foregroundStyle(.orange) }
            }
            .padding(.horizontal, 18)

            if !children.isEmpty {
                Text(item.kind == "show" ? "Seasons" : item.kind == "season" ? "Episodes" : "Extras")
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    .accessibilityAddTraits(.isHeader)
                    .padding(.horizontal, 18)
                if item.kind == "show" {
                    PosterGrid(items: children)
                        .padding(.horizontal, 18)
                } else {
                    ForEach(children) { child in
                        EpisodeRow(item: child)
                            .padding(.horizontal, 18)
                    }
                }
            }
        }
        .frame(maxWidth: 920)
        .padding(.bottom, 24)
        .onChange(of: asset?.id) { _, _ in
            audio = nil
            subtitles = nil
        }
    }

    private var header: some View {
        VStack(spacing: -48) {
            Artwork(art: item.backdrop ?? item.poster, width: 1280, symbol: item.symbol)
                .frame(height: sizeClass == .regular ? 340 : 215)
                .overlay(LinearGradient(colors: [.clear, Color.canvas], startPoint: .center, endPoint: .bottom))
            HStack(alignment: .bottom, spacing: 16) {
                if let poster = item.poster, !textSize.isAccessibilitySize {
                    Artwork(art: poster, width: 320, symbol: item.symbol)
                        .frame(width: 86, height: 129)
                        .clipShape(RoundedRectangle(cornerRadius: 10))
                        .shadow(radius: 6)
                }
                VStack(alignment: .leading, spacing: 6) {
                    if let parent = item.parentTitle {
                        Text(parent).font(.subheadline.weight(.medium)).foregroundStyle(Color.flux)
                    }
                    Text(item.title)
                        .font(.system(.title, design: .rounded, weight: .bold))
                        .accessibilityAddTraits(.isHeader)
                    if !item.metadataLine.isEmpty {
                        Text(item.metadataLine).font(.subheadline).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.horizontal, 18)
        }
    }

    private var playControls: some View {
        VStack(spacing: 12) {
            if let progress = item.resumeFraction, let label = item.remaining {
                HStack {
                    ProgressView(value: progress)
                    Text(label).font(.caption).foregroundStyle(.secondary)
                }
            }
            let layout = textSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(spacing: 12))
                : AnyLayout(HStackLayout(spacing: 12))
            layout {
                Button { play(nil) } label: {
                    Label(item.playTitle, systemImage: "play.fill")
                        .frame(maxWidth: .infinity, minHeight: 34)
                        .font(.headline)
                }
                .buttonStyle(.borderedProminent)
                .foregroundStyle(Color.canvas)
                if item.resumeFraction != nil {
                    Button { play(0) } label: {
                        if textSize.isAccessibilitySize {
                            Label("Play from beginning", systemImage: "arrow.counterclockwise")
                                .frame(maxWidth: .infinity, minHeight: 34)
                        } else {
                            Image(systemName: "arrow.counterclockwise").frame(width: 26, height: 34)
                        }
                    }
                    .buttonStyle(.bordered)
                    .accessibilityLabel("Play from beginning")
                }
            }
            .controlSize(.large)
        }
    }

    private func play(_ start: Int64?) {
        session.playback = PlaybackRequest(item: item, assetId: asset?.id,
                                           audioTrack: audio, subtitleTrack: subtitles, startMs: start)
    }

    private func markWatched() {
        guard !updating else { return }
        updating = true
        failure = nil
        Task { @MainActor in
            defer { updating = false }
            do {
                try await session.api.markWatched(item.id, watched: !item.isWatched)
                session.watchStateChanged(item)
            } catch { failure = error.localizedDescription }
        }
    }
}

private struct PlaybackOptions: View {
    let versions: [MediaAsset]
    let asset: MediaAsset
    @Binding var version: Int64?
    @Binding var audio: Int?
    @Binding var subtitles: Int?
    let play: (Int64?) -> Void

    var body: some View {
        let audioOptions = asset.audioOptions
        let subtitleOptions = asset.subtitleOptions
        VStack(alignment: .leading, spacing: 4) {
            if versions.count > 1 {
                LabeledContent("Version") {
                    Picker("Version", selection: Binding(get: { asset.id }, set: { version = $0 })) {
                        ForEach(Array(versions.enumerated()), id: \.element.id) { number, file in
                            Text("\(number + 1). \(file.versionLabel)").tag(file.id)
                        }
                    }
                    .labelsHidden()
                }
            } else {
                Label(asset.versionLabel, systemImage: "film")
                    .font(.subheadline).foregroundStyle(.secondary).padding(.vertical, 6)
            }
            if !audioOptions.isEmpty {
                LabeledContent("Audio") {
                    Picker("Audio", selection: $audio) {
                        Text("Automatic").tag(Int?.none)
                        ForEach(audioOptions) { track in
                            Text(track.title).tag(Optional(track.id))
                        }
                    }
                    .labelsHidden()
                }
            }
            if !subtitleOptions.isEmpty {
                LabeledContent("Subtitles") {
                    Picker("Subtitles", selection: $subtitles) {
                        Text("Off").tag(Int?.none)
                        ForEach(subtitleOptions) { track in
                            Text(track.title).tag(Optional(track.id))
                        }
                    }
                    .labelsHidden()
                }
                if subtitleOptions.contains(where: { $0.id == subtitles && $0.burnedIn }) {
                    Text("Flux will transcode the video to display these subtitles.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
            if let chapters = asset.probe?.chapters, !chapters.isEmpty {
                DisclosureGroup("Chapters") {
                    ForEach(Array(chapters.enumerated()), id: \.offset) { index, chapter in
                        Button { play(chapter.startMs) } label: {
                            HStack {
                                Text(chapter.title ?? "Chapter \(index + 1)").multilineTextAlignment(.leading)
                                Spacer()
                                Text(MediaTime.clock(chapter.startMs)).monospacedDigit()
                            }
                            .font(.subheadline)
                            .frame(minHeight: 44)
                        }
                    }
                }
                .padding(.vertical, 8)
            }
        }
        .pickerStyle(.menu)
        .padding(.horizontal, 14).padding(.vertical, 10)
        .background(Color.panel, in: RoundedRectangle(cornerRadius: 16))
    }
}

private struct EpisodeRow: View {
    @Environment(FluxSession.self) private var session
    @Environment(\.dynamicTypeSize) private var textSize
    let item: MediaItem

    private var status: String? {
        if !item.available { return "Offline" }
        if let remaining = item.remaining { return remaining }
        return item.isWatched ? "Watched" : MediaTime.runtime(item.durationMs)
    }

    var body: some View {
        HStack(spacing: 12) {
            NavigationLink(value: ItemRoute(id: item.id)) {
                HStack(spacing: 12) {
                    if !textSize.isAccessibilitySize {
                        Artwork(art: item.poster ?? item.backdrop, width: 320, symbol: item.symbol)
                            .frame(width: 104, height: 66)
                            .overlay(alignment: .bottom) {
                                if let progress = item.resumeFraction { ProgressView(value: progress) }
                            }
                            .clipShape(RoundedRectangle(cornerRadius: 9))
                    }
                    VStack(alignment: .leading, spacing: 4) {
                        if let subtitle = item.subtitle {
                            Text(subtitle).font(.caption).foregroundStyle(.secondary)
                        }
                        Text(item.title).font(.headline).multilineTextAlignment(.leading)
                        if let status {
                            Text(status).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if item.canPlay {
                Button {
                    session.playback = PlaybackRequest(item: item)
                } label: {
                    Image(systemName: "play.circle.fill").font(.title).frame(minWidth: 44, minHeight: 44)
                }
                .accessibilityLabel("\(item.playTitle) \(item.title)")
            }
        }
    }
}
