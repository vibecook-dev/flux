import Foundation

struct PlaybackRequest: Identifiable, Sendable {
    let id = UUID()
    let item: MediaItem
    let assetId: Int64?
    let audioTrack: Int?
    let subtitleTrack: Int?
    private(set) var startMs: Int64?

    init(item: MediaItem, assetId: Int64? = nil, audioTrack: Int? = nil,
         subtitleTrack: Int? = nil, startMs: Int64? = nil) {
        self.item = item
        self.assetId = assetId
        self.audioTrack = audioTrack
        self.subtitleTrack = subtitleTrack
        self.startMs = startMs
    }

    func resuming(at positionMs: Int64?) -> Self {
        var request = self
        if let positionMs { request.startMs = positionMs }
        return request
    }
}

/// The ios/ prefix selects Apple's hvc1 and dvh1 sample-entry fixes.
/// Ask for HLS when choosing a track so AVKit can use its rendition groups.
struct PlayBody: Encodable {
    struct Video: Encodable {
        let codec: String
        let profiles: [String]
        let maxBitDepth: Int
        let maxWidth = 4096
        let maxHeight = 2304
        let hdr: [String]
        let doviProfiles: [Int]
    }

    struct Audio: Encodable {
        let codec: String
        let maxChannels: Int
    }

    struct Capabilities: Encodable {
        let client = "ios/flux"
        let delivery: [String]
        let progressiveContainers: [String]
        let video: [Video]
        let audio = [
            Audio(codec: "aac", maxChannels: 8),
            Audio(codec: "ac3", maxChannels: 6),
            Audio(codec: "eac3", maxChannels: 8),
            Audio(codec: "mp3", maxChannels: 2),
            Audio(codec: "alac", maxChannels: 8)
        ]
        let displayHdr: Bool
        let subtitles = ["web_vtt"]
        let needsDemuxedAudio = false
    }

    let itemId: Int64
    let assetId: Int64?
    let audioTrack: Int?
    let subtitleTrack: Int?
    let startMs: Int64?
    let caps: Capabilities

    init(_ request: PlaybackRequest, displayHDR: Bool, supportsHEVC: Bool, dolbyProfiles: [Int] = []) {
        itemId = request.item.id
        assetId = request.assetId
        audioTrack = request.audioTrack
        subtitleTrack = request.subtitleTrack
        startMs = request.startMs // nil resumes, zero restarts
        let direct = audioTrack == nil && subtitleTrack == nil
        var video = [Video(codec: "h264", profiles: ["Baseline", "Main", "High"],
                           maxBitDepth: 8, hdr: [], doviProfiles: [])]
        if supportsHEVC {
            let profiles = displayHDR ? dolbyProfiles : []
            var hdr = displayHDR ? ["hdr10", "hlg"] : []
            if !profiles.isEmpty { hdr.append("dolby_vision") }
            video.append(Video(codec: "hevc", profiles: ["Main", "Main 10"],
                               maxBitDepth: 10, hdr: hdr, doviProfiles: profiles))
        }
        caps = Capabilities(delivery: direct ? ["progressive_file", "hls_fmp4"] : ["hls_fmp4"],
                            progressiveContainers: direct ? ["mp4", "mov"] : [],
                            video: video, displayHdr: displayHDR)
    }
}

struct PlayResponse: Decodable, Sendable {
    struct Track: Decodable, Sendable {
        let track: Int
        let label: String
        let language: String?
        let forced: Bool?
    }

    struct Plan: Decodable, Sendable {
        struct Video: Decodable, Sendable {
            let burnSubtitle: Int?
        }
        let video: Video
        let delivery: String
    }

    let sessionId: String
    let assetId: Int64
    let url: String
    let startMs: Int64
    let durationMs: Int64?
    let plan: Plan
    let audio: [Track]
    let subtitles: [Track]

    var resumeMs: Int64 {
        if let durationMs, startMs >= durationMs { return 0 }
        return max(0, startMs)
    }

    /// AVKit can localize names, reorder options and hide forced tracks.
    /// Use playlist order only if both lists still correspond.
    func subtitleIndex(for track: Int, in options: [SubtitleOption]) -> Int? {
        guard let index = subtitles.firstIndex(where: { $0.track == track }) else { return nil }
        let selected = subtitles[index]
        let language = selected.language.flatMap(SubtitleOption.languageCode)
        let candidates = options.indices.filter { i in
            if let forced = selected.forced, forced != options[i].forced { return false }
            if let language, let code = options[i].languageCode { return language == code }
            return true
        }
        if let exact = candidates.first(where: { options[$0].label == selected.label }) { return exact }
        if let language {
            let matches = candidates.filter { options[$0].languageCode == language }
            if matches.count == 1 { return matches.first }
        }
        return options.count == subtitles.count && candidates.contains(index) ? index : nil
    }
}

struct SubtitleOption {
    let label: String
    let language: String?
    let forced: Bool
    var languageCode: String? { language.flatMap(Self.languageCode) }

    static func languageCode(_ tag: String) -> String? {
        switch tag.lowercased() {
        case "fre": return "fr"
        case "ger": return "de"
        case "dut": return "nl"
        case "chi": return "zh"
        case "und", "": return nil
        default: return Locale.Language(identifier: tag).languageCode?.identifier
        }
    }
}

struct ProgressReport: Encodable, Equatable, Sendable {
    let positionMs: Int64
    let paused: Bool

    init(positionMs: Int64, paused: Bool) {
        self.positionMs = max(0, positionMs)
        self.paused = paused
    }
}

extension FluxAPI {
    func play(_ request: PlaybackRequest, displayHDR: Bool = false, supportsHEVC: Bool = true,
              dolbyProfiles: [Int] = []) async throws -> PlayResponse {
        let body = PlayBody(request, displayHDR: displayHDR, supportsHEVC: supportsHEVC, dolbyProfiles: dolbyProfiles)
        return try await post("/api/v1/play", body: body)
    }

    func reportProgress(sessionId: String, positionMs: Int64, paused: Bool) async throws {
        guard !sessionId.isEmpty, sessionId != ".", sessionId != "..",
              sessionId.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || ".-_".contains($0)) })
        else { throw URLError(.badURL) }
        try await postEmpty("/api/v1/sessions/\(sessionId)/progress",
                            body: ProgressReport(positionMs: positionMs, paused: paused))
    }
}

/// One ordered writer per player presentation, even across session retries.
/// Keep the newest pending report, including backward seeks.
@MainActor
final class ProgressWriter {
    private typealias Update = (sessionId: String, report: ProgressReport)
    private let send: @MainActor (String, ProgressReport) async throws -> Void
    private let failureChanged: (Bool) -> Void
    private var pending: Update?
    private var unsaved: Update?
    private var worker: Task<Void, Never>?
    private(set) var positionMs: Int64?

    init(failureChanged: @escaping (Bool) -> Void = { _ in },
         send: @escaping @MainActor (String, ProgressReport) async throws -> Void) {
        self.failureChanged = failureChanged
        self.send = send
    }

    func record(sessionId: String, timeMs: Int64?, paused: Bool, interrupted: Bool = false) {
        // A failed player can reset the clock to zero. Honor deliberate
        // seeks back to zero during normal playback.
        if let timeMs, timeMs >= 0, !interrupted || timeMs > 0 { positionMs = timeMs }
        guard let positionMs else { return }
        pending = (sessionId, ProgressReport(positionMs: positionMs, paused: paused))
        flush()
    }

    @discardableResult
    func flush() -> Task<Void, Never>? {
        if let worker { return worker }
        if let unsaved {
            if pending == nil { pending = unsaved }
            self.unsaved = nil
            failureChanged(false)
        }
        guard pending != nil else { return nil }
        let task = Task {
            while let next = pending {
                pending = nil
                do {
                    try await send(next.sessionId, next.report)
                } catch {
                    if pending == nil {
                        unsaved = next
                        failureChanged(true)
                    }
                }
            }
            worker = nil
        }
        worker = task
        return task
    }
}
