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
