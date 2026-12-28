import ImageIO
import SwiftUI
import UIKit

extension Color {
    static let canvas = Color(red: 0.043, green: 0.043, blue: 0.055)
    static let panel = Color(red: 0.102, green: 0.106, blue: 0.125)
    static let flux = Color(red: 0.54, green: 0.95, blue: 0.81)
}

/// The two slashes of the web client's wordmark, drawn at any scale.
struct FluxMark: View {
    var body: some View {
        GeometryReader { box in
            let x = box.size.width / 31
            let y = box.size.height / 24
            ZStack {
                Path { path in
                    path.addLines([CGPoint(x: 0, y: 24*y), CGPoint(x: 18*x, y: 0),
                                   CGPoint(x: 25*x, y: 0), CGPoint(x: 7*x, y: 24*y)])
                    path.closeSubpath()
                }.fill(.white)
                Path { path in
                    path.addLines([CGPoint(x: 14*x, y: 24*y), CGPoint(x: 26*x, y: 8*y),
                                   CGPoint(x: 31*x, y: 8*y), CGPoint(x: 19*x, y: 24*y)])
                    path.closeSubpath()
                }.fill(Color.flux)
            }
        }
        .accessibilityHidden(true)
    }
}

struct ConnectionArt: View {
    var body: some View {
        GeometryReader { box in
            let edge = min(box.size.height * 0.75, box.size.width * 0.36)
            ZStack {
                RadialGradient(colors: [Color.flux.opacity(0.18), .clear],
                               center: .center, startRadius: 0, endRadius: edge * 1.3)
                ForEach([-1, 1], id: \.self) { sign in
                    let scale = CGFloat(sign)
                    RoundedRectangle(cornerRadius: edge / 5)
                        .fill(LinearGradient(colors: [Color.flux.opacity(0.3), .clear],
                                            startPoint: .topLeading, endPoint: .bottomTrailing))
                        .overlay(RoundedRectangle(cornerRadius: edge / 5).stroke(Color.flux.opacity(0.25)))
                        .frame(width: edge * 0.85, height: edge * 0.92)
                        .rotationEffect(.degrees(Double(sign) * 19))
                        .offset(x: scale * edge * 0.58, y: edge * 0.06)
                }
                RoundedRectangle(cornerRadius: edge / 4, style: .continuous)
                    .fill(LinearGradient(colors: [Color.panel, Color.canvas],
                                        startPoint: .topLeading, endPoint: .bottomTrailing))
                    .overlay(RoundedRectangle(cornerRadius: edge / 4).stroke(.white.opacity(0.18)))
                    .shadow(color: .black.opacity(0.6), radius: 10, y: 8)
                    .frame(width: edge, height: edge)
                FluxMark().frame(width: edge * 0.58, height: edge * 0.45)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .accessibilityHidden(true)
    }
}

struct FailureView: View {
    let error: Error
    let retry: () -> Void

    var body: some View {
        ContentUnavailableView {
            Label("Couldn’t load this page", systemImage: "exclamationmark.triangle")
        } description: {
            Text(error.localizedDescription)
        } actions: {
            Button("Try again", action: retry).buttonStyle(.bordered)
        }
    }
}

/// Decode and cache thumbnails off the main actor. Each URL includes its
/// requested width, so a full-size backdrop won't replace a grid thumbnail.
actor ArtworkStore {
    private let cache = NSCache<NSURL, UIImage>()
    private var requests = ArtworkRequests<UIImage>()
    private let network: URLSession

    init() {
        cache.totalCostLimit = 48 * 1024 * 1024
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.httpMaximumConnectionsPerHost = 5
        network = URLSession(configuration: config)
    }

    func cachedImage(at url: URL) -> UIImage? {
        cache.object(forKey: url as NSURL)
    }

    func image(at url: URL, width: Int) async throws -> UIImage {
        try Task.checkCancellation()
        if let hit = cachedImage(at: url) { return hit }
        let reader = UUID()
        let task = requests.join(url, reader: reader) {
            Task { try await self.download(url, width: width) }
        }
        defer { requests.leave(url, reader: reader) }
        return try await withTaskCancellationHandler {
            let image = try await task.value
            try Task.checkCancellation()
            return image
        } onCancel: {
            Task { await self.cancel(url, reader: reader) }
        }
    }

    private func cancel(_ url: URL, reader: UUID) {
        requests.leave(url, reader: reader)
    }

    private func download(_ url: URL, width: Int) async throws -> UIImage {
        let (data, response) = try await network.data(from: url)
        try Task.checkCancellation()
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: min(2_560, width * 3 / 2),
            kCGImageSourceShouldCacheImmediately: true
        ]
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let thumb = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        else { throw URLError(.cannotDecodeContentData) }
        let image = UIImage(cgImage: thumb)
        cache.setObject(image, forKey: url as NSURL, cost: thumb.bytesPerRow * thumb.height)
        return image
    }
}

struct Artwork: View {
    @Environment(FluxSession.self) private var session
    let art: ArtRef?
    let width: Int
    let symbol: String
    @State private var loaded: (url: URL, image: UIImage)?

    var body: some View {
        let url = art.flatMap { try? session.api.resourceURL($0.url, width: width) }
        GeometryReader { proxy in
            ZStack {
                LinearGradient(colors: [Color.panel, Color.flux.opacity(0.11), Color.panel],
                               startPoint: .topTrailing, endPoint: .bottomLeading)
                if let loaded, loaded.url == url {
                    Image(uiImage: loaded.image)
                        .resizable()
                        .scaledToFill()
                        .frame(width: proxy.size.width, height: proxy.size.height)
                        .accessibilityHidden(true)
                    if let sourceLabel = art?.credit, !sourceLabel.isEmpty {
                        Text(sourceLabel)
                            .font(.caption2.weight(.medium))
                            .lineLimit(art?.source == "generated" ? 2 : 1)
                            .dynamicTypeSize(...DynamicTypeSize.xxLarge)
                            .multilineTextAlignment(.leading)
                            .padding(.horizontal, 6).padding(.vertical, 3)
                            .background(.black.opacity(0.65), in: Capsule())
                            .padding(8)
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    }
                } else {
                    Image(systemName: symbol)
                        .font(.system(size: min(50, proxy.size.width * 0.25)))
                        .foregroundStyle(.white.opacity(0.32))
                        .accessibilityHidden(true)
                }
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .clipped()
        }
        .task(id: url) {
            guard let url else { loaded = nil; return }
            guard loaded?.url != url else { return }
            loaded = nil
            if let image = try? await session.artwork.image(at: url, width: width), !Task.isCancelled {
                loaded = (url, image)
            }
        }
        .onDisappear { loaded = nil }
    }
}

struct PosterCard: View {
    @Environment(\.dynamicTypeSize) private var textSize
    let item: MediaItem

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            Artwork(art: item.poster ?? item.backdrop, width: 480, symbol: item.symbol)
                .aspectRatio(2.0 / 3, contentMode: .fit)
                .overlay(alignment: .topTrailing) {
                    if item.isWatched && item.resumeFraction == nil {
                        Image(systemName: "checkmark.circle.fill")
                            .symbolRenderingMode(.palette)
                            .foregroundStyle(Color.canvas, Color.flux)
                            .padding(8).accessibilityLabel("Watched")
                    }
                }
                .overlay(alignment: .bottom) {
                    if let fraction = item.resumeFraction {
                        ProgressView(value: fraction)
                            .padding(9)
                            .background(LinearGradient(colors: [.clear, .black.opacity(0.82)],
                                                       startPoint: .top, endPoint: .bottom))
                    }
                }
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .opacity(item.available ? 1 : 0.55)
            VStack(alignment: .leading, spacing: 2) {
                Text(item.title).font(.subheadline.weight(.semibold)).lineLimit(textSize.isAccessibilitySize ? 4 : 2)
                Text(item.caption).font(.caption).foregroundStyle(.secondary).lineLimit(textSize.isAccessibilitySize ? 2 : 1)
            }
        }
        .multilineTextAlignment(.leading)
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

private struct LoadKey: Equatable {
    let revision: Int
    let retry: Int
}

/// Keep the last successful result when returning from details or when a
/// refresh fails. Each new request supersedes any previous one in flight.
struct CatalogResults<Value: Sendable, Content: View>: View {
    @Environment(FluxSession.self) private var session
    var reloadOnChange = true
    let fetch: (FluxAPI) async throws -> Value
    @ViewBuilder let content: (Value) -> Content
    @State private var value: Value?
    @State private var error: Error?
    @State private var retry = 0
    @State private var loaded: LoadKey?
    @State private var request = UUID()

    var body: some View {
        let revision = reloadOnChange ? session.changes.revision : session.changes.catalogRevision
        let key = LoadKey(revision: revision, retry: retry)
        ScrollView {
            if let value {
                content(value)
            } else if let error {
                FailureView(error: error) { retry += 1 }
                    .containerRelativeFrame(.vertical)
            } else {
                ProgressView()
                    .containerRelativeFrame(.vertical)
            }
        }
        .background(Color.canvas)
        .safeAreaInset(edge: .bottom) {
            if value != nil, let error {
                HStack {
                    Label("Couldn’t refresh", systemImage: "exclamationmark.triangle")
                        .accessibilityHint(error.localizedDescription)
                    Spacer()
                    Button("Retry") { retry += 1 }
                        .frame(minHeight: 44)
                }
                .font(.callout)
                .padding(.horizontal)
                .background(.regularMaterial)
            }
        }
        .task(id: key) {
            if loaded != key { await load(key) }
        }
        .refreshable { await load(key) }
    }

    @MainActor
    private func load(_ key: LoadKey) async {
        let token = UUID()
        request = token
        error = nil
        do {
            let fetched = try await fetch(session.api)
            guard !Task.isCancelled, request == token else { return }
            value = fetched
            loaded = key
        } catch {
            if !Task.isCancelled && request == token { self.error = error }
        }
    }
}
