import Foundation

// Flux v1 uses 64-bit identifiers and millisecond positions.
struct ServerInfo: Decodable, Hashable, Sendable {
    let name: String
    let version: String
    let path: String
    let you: ServerIdentity?
    let tailnetName: String?
    let httpsUrl: String?
    let metadata: MetadataInfo
}

struct ServerIdentity: Decodable, Hashable, Sendable {
    let loginName: String
    let displayName: String
    let role: String
}

struct MetadataInfo: Decodable, Hashable, Sendable {
    let source: String
}

struct Library: Decodable, Identifiable, Hashable, Sendable {
    let id: Int64
    let name: String
    let kind: String
    let itemCount: Int
    let roots: [RootStatus]
    let scan: ScanStatus
    var hasTimeline: Bool { kind == "photos" || kind == "photos_videos" }
    var combinesMedia: Bool { kind == "photos_videos" }
}

struct RootStatus: Decodable, Hashable, Sendable {
    let path: String
    let available: Bool
    let lastSeen: Int64?
}

struct ScanStatus: Decodable, Hashable, Sendable {
    let state: String
    let filesSeen: Int
    let filesTotal: Int?
    let filesProbed: Int
    let lastError: String?
    let dirsUnavailable: Int
}

struct Home: Decodable, Hashable, Sendable {
    let continueWatching: [MediaItem]
    let recentlyAdded: [MediaItem]
    let rows: [HomeRow]
}

struct HomeRow: Decodable, Hashable, Sendable {
    let title: String
    let libraryId: Int64?
    let items: [MediaItem]
}

struct ItemPage: Decodable, Hashable, Sendable {
    let items: [MediaItem]
    let next: String?
    let total: Int?
}

enum PhotoFilter: String, CaseIterable, Sendable {
    case all, photos, videos
    var parameter: String? { self == .all ? nil : rawValue }
}

struct TimelineVideo: Decodable, Hashable, Identifiable, Sendable {
    let itemId: Int64
    let durationMs: Int64?
    let artUrl: String?
    let fromContainer: Bool
    var id: Int64 { itemId }
}

struct Photo: Decodable, Identifiable, Hashable, Sendable {
    let video: TimelineVideo?
    let id: Int64
    let name: String
    let taken: Int64
    let fromExif: Bool
    let metadataPending: Bool
    let width: Int
    let height: Int
    let bytes: Int64
    let format: String
    let available: Bool
    let version: String

    // Camera time is a wall clock, not an instant in the viewer's time zone.
    var month: Int { Int(taken / 100_000_000) }
    var dateLabel: String {
        PhotoMonth.label(taken, includeTime: true)
    }

    var fileDetails: String {
        var parts = [format.uppercased()]
        if width > 0 && height > 0 { parts.append("\(width) × \(height)") }
        parts.append(ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file))
        return parts.joined(separator: " · ")
    }
}

struct PhotoMonth: Decodable, Identifiable, Hashable, Sendable {
    let month: Int
    let count: Int
    var id: Int { month }
    var label: String { Self.label(Int64(month) * 100_000_000 + 1_000_000, includeTime: false) }

    static func label(_ stamp: Int64, includeTime: Bool) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        let parts = DateComponents(year: Int(stamp / 10_000_000_000), month: Int(stamp / 100_000_000 % 100),
                                   day: Int(stamp / 1_000_000 % 100), hour: Int(stamp / 10_000 % 100),
                                   minute: Int(stamp / 100 % 100), second: Int(stamp % 100))
        guard let date = calendar.date(from: parts) else { return "" }
        let style = Date.FormatStyle(calendar: calendar, timeZone: calendar.timeZone).month(.wide).year()
        return date.formatted(includeTime ? style.day().hour().minute() : style)
    }
}

struct PhotoFolder: Identifiable, Decodable, Hashable, Sendable {
    let id: Int64
    let path: String
    let count: Int
    let cover: Photo
    var name: String { path.split(separator: "/").last.map(String.init) ?? path }
}

struct PhotoFolderPage: Decodable, Sendable {
    let folders: [PhotoFolder]
    let previous: String?
    let next: String?
}

struct PhotoPage: Decodable, Hashable, Sendable {
    let photos: [Photo]
    let older: String?
    let newer: String?
}

enum CameraSort: String, CaseIterable, Sendable {
    case title, titleDescending = "-title", newest = "-year", oldest = "year"
    case added = "-added", longest = "-duration", shortest = "duration", colour
}

enum CameraShow: String, CaseIterable, Sendable {
    case all, unwatched, progress, new, uhd = "4k", hdr
}

struct CameraQuery: Hashable, Sendable {
    /// nil means the whole library. An empty token selects its top folder.
    var folder: String?
    var sort: CameraSort = .title
    var show: CameraShow = .all
    var search = ""
}

struct CameraDirectory: Decodable, Sendable {
    let at: FolderRef
    let parents: [FolderRef]
    let folders: [FolderEntry]
}

struct CameraPage: Decodable, Sendable {
    let items: [Photo]
    let offset: Int
    let total: Int
    let directory: CameraDirectory?
    let colourPending: Int?
    let colourPaused: Bool?

    static let pageSize = 96

    /// Window navigation and the viewer can follow exactly the same order.
    /// Only the sorted browser uses numeric offsets. Timeline cursors remain
    /// opaque and never cross into this endpoint.
    var windowPage: PhotoPage {
        let next = offset + items.count
        return PhotoPage(photos: items, older: !items.isEmpty && next < total ? String(next) : nil,
                         newer: offset > 0 ? String(max(0, offset - Self.pageSize)) : nil)
    }
}

struct FolderPage: Decodable, Hashable, Sendable {
    let at: FolderRef
    let parents: [FolderRef]
    let folders: [FolderEntry]
    let items: [MediaItem]
    let next: String?
    let total: Int
}

struct FolderRef: Decodable, Hashable, Sendable {
    let folder: String
    let name: String
}

struct FolderEntry: Decodable, Identifiable, Hashable, Sendable {
    var id: String { folder }
    let folder: String
    let name: String
    let itemCount: Int
}

struct ArtRef: Decodable, Hashable, Sendable {
    let url: String
    let width: Int?
    let height: Int?
    let source: String
    let attribution: String?
    let generator: String?
}

struct MediaProgress: Decodable, Hashable, Sendable {
    let positionMs: Int64
    let durationMs: Int64
    let watched: Bool
    let updatedAt: Int64
}

// Lists omit detail-only fields. ItemDetail flattens the same summary on the wire.
struct MediaItem: Decodable, Identifiable, Hashable, Sendable {
    let id: Int64
    let kind: String
    let title: String
    let parentTitle: String?
    let year: Int?
    let subtitle: String?
    let poster: ArtRef?
    let backdrop: ArtRef?
    var progress: MediaProgress?
    let badges: [String]
    let childCount: Int?
    var unwatchedCount: Int?
    let available: Bool
    let addedAt: Int64
    let durationMs: Int64?
    let overview: String?
    let runtimeMs: Int64?
    let showId: Int64?
    let seasonNumber: Int?
    @DefaultEmpty private(set) var episodeNumbers: [Int]
    @DefaultEmpty private(set) var genres: [String]
    @DefaultEmpty private(set) var assets: [MediaAsset]
}

struct MediaAsset: Decodable, Identifiable, Hashable, Sendable {
    let id: Int64
    let path: String
    let size: Int64
    let container: String
    let durationMs: Int64?
    let edition: String?
    let label: String
    let hdr: String?
    let available: Bool
    let probe: MediaProbe?
    @DefaultEmpty private(set) var subtitleFiles: [SubtitleFile]
}

struct MediaProbe: Decodable, Hashable, Sendable {
    let tracks: [MediaTrack]
    let chapters: [MediaChapter]
}

struct MediaTrack: Decodable, Identifiable, Hashable, Sendable {
    var id: Int { index }
    let index: Int
    let kind: String
    let codec: String
    let channels: Int?
    let language: String?
    let title: String?
    let isDefault: Bool
    let forced: Bool
    let hearingImpaired: Bool

    private enum CodingKeys: String, CodingKey {
        case index, kind, codec, channels, language, title, forced, hearingImpaired
        case isDefault = "default"
    }
}

struct MediaChapter: Decodable, Hashable, Sendable {
    let startMs: Int64
    let endMs: Int64?
    let title: String?
}

struct SubtitleFile: Decodable, Identifiable, Hashable, Sendable {
    var id: Int { track }
    let track: Int
    let path: String
    let codec: String
    let language: String?
    let title: String?
    let forced: Bool
    let hearingImpaired: Bool
}

@propertyWrapper
struct DefaultEmpty<Element: Decodable & Hashable & Sendable>: Decodable, Hashable, Sendable {
    var wrappedValue: [Element]

    init(wrappedValue: [Element] = []) { self.wrappedValue = wrappedValue }

    init(from decoder: Decoder) throws {
        wrappedValue = try [Element](from: decoder)
    }
}

private extension KeyedDecodingContainer {
    func decode<T>(_ type: DefaultEmpty<T>.Type, forKey key: Key) throws -> DefaultEmpty<T> {
        try decodeIfPresent(type, forKey: key) ?? DefaultEmpty()
    }
}
