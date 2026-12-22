import Foundation

extension Home {
    var featured: (item: MediaItem, heading: String)? {
        if let current = continueWatching.first(where: \.canPlay) {
            return (current, current.resumeFraction == nil ? "Up next" : "Continue watching")
        }
        if let recent = recentlyAdded.first(where: \.available) {
            return (recent, "Recently added")
        }
        guard let item = continueWatching.first ?? recentlyAdded.first else { return nil }
        return (item, "Source offline")
    }
}

extension ArtRef {
    var credit: String? {
        switch source {
        case "generated":
            if let generator, !generator.isEmpty { return "AI-generated · \(generator)" }
            return "AI-generated"
        case "frame": return "Frame"
        case "custom", "provider": return attribution
        default: return nil
        }
    }
}

enum MediaTime {
    static func runtime(_ ms: Int64?) -> String? {
        guard let ms, ms > 0 else { return nil }
        if ms < 59_500 { return "\(max(1, Int((Double(ms) / 1000).rounded())))s" }
        let minutes = Int((Double(ms) / 60_000).rounded())
        if minutes < 60 { return "\(minutes)m" }
        return minutes % 60 == 0 ? "\(minutes / 60)h" : "\(minutes / 60)h \(minutes % 60)m"
    }

    static func clock(_ ms: Int64) -> String {
        let seconds = max(0, Int(ms / 1000))
        let mmss = String(format: "%02d:%02d", seconds / 60 % 60, seconds % 60)
        return seconds < 3600 ? mmss : "\(seconds / 3600):\(mmss)"
    }
}

extension MediaItem {
    var isSeries: Bool { kind == "season" || kind == "show" }
    var canPlay: Bool { available && !isSeries }
    var symbol: String { isSeries ? "tv" : "film" }
    var isWatched: Bool { isSeries ? unwatchedCount == 0 : progress?.watched == true }

    // A rewatch can keep its watched flag while having a valid resume point.
    var resumeFraction: Double? {
        guard let p = progress, p.durationMs > 0, p.positionMs > 0, p.positionMs < p.durationMs else { return nil }
        return Double(p.positionMs) / Double(p.durationMs)
    }

    var remaining: String? {
        guard resumeFraction != nil, let p = progress,
              let time = MediaTime.runtime(p.durationMs - p.positionMs) else { return nil }
        return "\(time) left"
    }

    var playTitle: String {
        if resumeFraction != nil { return "Resume" }
        return isWatched ? "Play again" : "Play"
    }

    var caption: String {
        if !available { return "Offline" }
        if let remaining { return remaining }
        if isSeries, let count = unwatchedCount, count > 0 { return "\(count) unwatched" }
        return subtitle ?? year.map(String.init) ?? MediaTime.runtime(durationMs) ?? kind.capitalized
    }

    var metadataLine: String {
        let details = [
            subtitle == title ? nil : subtitle, year.map(String.init),
            MediaTime.runtime(durationMs ?? runtimeMs),
            badges.prefix(2).joined(separator: " · ")
        ]
        return details.compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: "  ·  ")
    }
}

struct TrackChoice: Identifiable, Equatable {
    let id: Int
    let title: String
    let burnedIn: Bool

    init(index: Int, language: String?, title: String?, codec: String, channels: Int? = nil,
         forced: Bool = false, sdh: Bool = false) {
        id = index
        burnedIn = ["pgs", "vob_sub", "dvb_sub"].contains(codec)
        let lang = language.flatMap { code -> String? in
            guard !code.isEmpty, code != "und" else { return nil }
            return Locale.current.localizedString(forLanguageCode: code) ?? code
        }
        var parts = [lang, title == lang ? nil : title].compactMap { $0 }.filter { !$0.isEmpty }
        if parts.isEmpty { parts.append("Track \(index + 1)") }
        parts.append(codec.replacingOccurrences(of: "_", with: " ").uppercased())
        if let channels { parts.append("\(channels) ch") }
        if forced { parts.append("Forced") }
        if sdh { parts.append("SDH") }
        self.title = parts.joined(separator: " · ")
    }
}

extension MediaAsset {
    /// Keep the track menus aligned with flux-server's best_asset.
    static func preferred(in files: [MediaAsset], displayHDR: Bool) -> MediaAsset? {
        guard let first = files.first(where: \.available) else { return nil }
        guard !displayHDR, let hdr = first.hdr, hdr != "sdr" else { return first }
        return files.first {
            $0.available && $0.edition == first.edition && ($0.hdr == nil || $0.hdr == "sdr")
        } ?? first
    }

    var audioOptions: [TrackChoice] { options(kind: "audio") }
    var subtitleOptions: [TrackChoice] {
        options(kind: "subtitle") + subtitleFiles.map {
            TrackChoice(index: $0.track, language: $0.language, title: $0.title, codec: $0.codec,
                        forced: $0.forced, sdh: $0.hearingImpaired)
        }
    }

    private func options(kind: String) -> [TrackChoice] {
        (probe?.tracks ?? []).filter { $0.kind == kind }.map {
            TrackChoice(index: $0.index, language: $0.language, title: $0.title, codec: $0.codec,
                        channels: $0.channels, forced: $0.forced, sdh: $0.hearingImpaired)
        }
    }

    var versionLabel: String {
        [edition, label, container.uppercased()].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
    }
}
