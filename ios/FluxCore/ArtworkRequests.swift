import Foundation

/// Shared by cards displaying the same poster at the same width. ArtworkStore
/// isolates access. The final disappearing card cancels the shared transfer.
struct ArtworkRequests<Image: Sendable> {
    private struct Request {
        let task: Task<Image, Error>
        var readers = Set<UUID>()
    }

    private var active: [URL: Request] = [:]

    mutating func join(_ url: URL, reader: UUID, start: () -> Task<Image, Error>) -> Task<Image, Error> {
        var request = active[url] ?? Request(task: start())
        request.readers.insert(reader)
        active[url] = request
        return request.task
    }

    mutating func leave(_ url: URL, reader: UUID) {
        // Completion and cancellation can both run for one reader.
        guard active[url]?.readers.remove(reader) != nil, active[url]?.readers.isEmpty == true else { return }
        active.removeValue(forKey: url)?.task.cancel()
    }
}
