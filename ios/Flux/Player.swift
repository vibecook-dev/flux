import AVFoundation
import AVKit
import Combine
import SwiftUI
import UIKit
import VideoToolbox

@MainActor
struct PlayerScreen: View {
    let api: FluxAPI
    let request: PlaybackRequest

    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @StateObject private var playback = NativePlayback()
    @State private var attempt = 0
    @State private var closeAttempt = 0

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Button(action: close) {
                    Image(systemName: "xmark")
                        .font(.headline)
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityLabel("Close player")
                Text(request.item.title)
                    .font(.headline)
                    .lineLimit(1)
                    .frame(maxWidth: .infinity)
                AirPlayPicker().frame(width: 44, height: 44)
            }
            .padding(.horizontal, 8)
            .foregroundStyle(.white)
            .buttonStyle(.plain)

            if playback.saveFailed && closeAttempt == 0 {
                Button {
                    playback.flushProgress()
                } label: {
                    Label("Progress didn’t sync. Retry", systemImage: "icloud.slash")
                        .font(.subheadline)
                        .frame(minHeight: 44)
                }
            }

            Group {
                if closeAttempt > 0 {
                    saveControls
                } else {
                    switch playback.state {
                    case .preparing:
                        ProgressView("Preparing playback…")
                    case .playing(let player):
                        PlayerControls(player: player)
                    case .failed(let message):
                        ContentUnavailableView {
                            Label("Can’t play this title", systemImage: "play.slash")
                        } description: {
                            Text(message)
                        } actions: {
                            Button("Try again") { attempt += 1 }
                                .buttonStyle(.borderedProminent)
                        }
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(Color.black.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .task(id: attempt) {
            if closeAttempt == 0 { await playback.open(api: api, request: request) }
        }
        .onChange(of: phase) { _, newPhase in
            if newPhase == .background { playback.background() }
        }
        .onDisappear { playback.stop() }
        .task(id: closeAttempt) {
            // The parent refreshes Continue Watching upon dismissal.
            guard closeAttempt > 0 else { return }
            await playback.flushProgress()?.value
            if !Task.isCancelled && !playback.saveFailed { dismiss() }
        }
    }

    @ViewBuilder private var saveControls: some View {
        if playback.saveFailed {
            ContentUnavailableView {
                Label("Couldn’t save progress", systemImage: "icloud.slash")
            } description: {
                Text("Check your connection to Flux. If you close now, you may lose your place.")
            } actions: {
                Button("Retry") { closeAttempt += 1 }
                    .buttonStyle(.borderedProminent)
                Button("Close anyway") { dismiss() }
            }
        } else {
            VStack(spacing: 16) {
                ProgressView("Saving progress…")
                Button("Close now") { dismiss() }
            }
        }
    }

    private func close() {
        guard closeAttempt == 0 else { dismiss(); return }
        playback.stop()
        closeAttempt += 1
    }
}

private struct AirPlayPicker: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.prioritizesVideoDevices = true
        picker.tintColor = .white
        return picker
    }

    func updateUIView(_ picker: AVRoutePickerView, context: Context) {}
}

private struct PlayerControls: UIViewControllerRepresentable {
    let player: AVPlayer

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        controller.player = player
        controller.showsPlaybackControls = true
        controller.allowsPictureInPicturePlayback = false
        return controller
    }

    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {
        if controller.player !== player { controller.player = player }
    }
}

@MainActor
private final class NativePlayback: ObservableObject {
    enum State {
        case preparing
        case playing(AVPlayer)
        case failed(String)
    }

    @Published private(set) var state: State = .preparing
    @Published private(set) var saveFailed = false
    private var generation: UUID?
    private var player: AVPlayer?
    private var progress: ProgressWriter?
    private var sessionId: String?
    private var durationMs: Int64?
    private var reachedEnd = false
    private var started = false
    private var resuming = false
    private var audioActive = false
    private var status: NSKeyValueObservation?
    private var playerStatus: NSKeyValueObservation?
    private var transport: NSKeyValueObservation?
    private var clock: Any?
    private var notifications: [NSObjectProtocol] = []

    func open(api: FluxAPI, request: PlaybackRequest) async {
        stop()
        let token = UUID()
        generation = token
        do {
            let dolbyProfiles = [5, 8].filter { profile in
                AVURLAsset.isPlayableExtendedMIMEType("video/mp4; codecs=\"dvh1.0\(profile).06\"")
            }
            let stream = try await api.play(
                request.resuming(at: progress?.positionMs), displayHDR: AVPlayer.eligibleForHDRPlayback,
                supportsHEVC: VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC),
                dolbyProfiles: dolbyProfiles
            )
            guard generation == token, !Task.isCancelled else { return }
            // Only FluxAPI sends the device key. The media routes can be
            // handed to AVFoundation and external players without credentials.
            let url = try api.resourceURL(stream.url)
            let item = AVPlayerItem(url: url)
            let player = AVPlayer(playerItem: item)
            player.allowsExternalPlayback = true
            self.player = player
            try await selectTracks(for: request, stream: stream, item: item)
            guard generation == token, !Task.isCancelled else { return }

            let audio = AVAudioSession.sharedInstance()
            try audio.setCategory(.playback, mode: .moviePlayback)
            try audio.setActive(true)
            audioActive = true
            durationMs = stream.durationMs
            sessionId = stream.sessionId
            if progress == nil {
                progress = ProgressWriter(failureChanged: { [weak self] in self?.saveFailed = $0 }) { id, report in
                    try await api.reportProgress(sessionId: id, positionMs: report.positionMs, paused: report.paused)
                }
            }
            observe(player, item: item, token: token, start: stream.resumeMs)
        } catch {
            guard generation == token, !Task.isCancelled else { return }
            fail(error.localizedDescription)
        }
    }

    private func selectTracks(for request: PlaybackRequest, stream: PlayResponse, item: AVPlayerItem) async throws {
        if let track = request.audioTrack,
           let group = try await item.asset.loadMediaSelectionGroup(for: .audible) {
            // Flux also sets the selected track as DEFAULT in each codec group.
            let labels = stream.audio.filter { $0.track == track }.map(\.label)
            if let option = group.options.first(where: { labels.contains($0.displayName) }) ?? group.defaultOption {
                item.select(option, in: group)
            }
        }
        let group = try await item.asset.loadMediaSelectionGroup(for: .legible)
        guard let track = request.subtitleTrack, stream.plan.video.burnSubtitle != track else {
            // Respect Off and prevent an automatic track over burned captions.
            if let group { item.select(nil, in: group) }
            return
        }
        guard let group else { throw PlaybackError.subtitle }
        let options = group.options.map { option in
            SubtitleOption(label: option.displayName, language: option.extendedLanguageTag,
                           forced: option.hasMediaCharacteristic(.containsOnlyForcedSubtitles))
        }
        guard let index = stream.subtitleIndex(for: track, in: options) else { throw PlaybackError.subtitle }
        item.select(group.options[index], in: group)
    }

    private func observe(_ player: AVPlayer, item: AVPlayerItem, token: UUID, start: Int64) {
        status = item.observe(\.status, options: [.initial, .new]) { [weak self] _, _ in
            Task { @MainActor in
                guard let self, self.generation == token else { return }
                self.prepareIfReady(start: start, token: token)
            }
        }
        // A player can fail independently after its item became ready.
        playerStatus = player.observe(\.status, options: [.initial, .new]) { [weak self] _, _ in
            Task { @MainActor in
                guard let self, self.generation == token, self.player?.status == .failed else { return }
                self.fail(self.player?.error?.localizedDescription ?? "Playback was interrupted.")
            }
        }
        transport = player.observe(\.timeControlStatus, options: [.new]) { [weak self] _, _ in
            Task { @MainActor in
                guard let self, self.generation == token, self.player?.timeControlStatus == .paused else { return }
                self.report()
            }
        }
        clock = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 10, preferredTimescale: 1),
                                               queue: .main) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.generation == token else { return }
                self.report()
            }
        }
        for event in [AVPlayerItem.timeJumpedNotification, AVPlayerItem.didPlayToEndTimeNotification,
                      AVPlayerItem.failedToPlayToEndTimeNotification] {
            let observer = NotificationCenter.default.addObserver(forName: event, object: item, queue: .main) {
                [weak self] _ in
                Task { @MainActor in
                    guard let self, self.generation == token else { return }
                    switch event {
                    case AVPlayerItem.failedToPlayToEndTimeNotification:
                        self.fail("The stream was interrupted. Check the server connection and try again.")
                    case AVPlayerItem.didPlayToEndTimeNotification:
                        self.reachedEnd = true
                        self.report()
                    default:
                        self.reachedEnd = false
                        self.report()
                    }
                }
            }
            notifications.append(observer)
        }
    }

    private func prepareIfReady(start: Int64, token: UUID) {
        guard let player, let item = player.currentItem else { return }
        if item.status == .failed {
            fail(item.error?.localizedDescription ?? "AVPlayer couldn’t open the stream.")
            return
        }
        guard item.status == .readyToPlay, !started, !resuming else { return }
        guard start > 0 else { begin(player); return }
        // Do not report the initial zero while the resume seek is pending.
        resuming = true
        player.seek(to: CMTime(value: start, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero) {
            [weak self] finished in
            Task { @MainActor in
                guard let self, self.generation == token, let player = self.player else { return }
                if finished { self.begin(player) }
                else { self.fail("Couldn’t resume this title. Try playing it from the beginning.") }
            }
        }
    }

    private func begin(_ player: AVPlayer) {
        resuming = false
        started = true
        state = .playing(player)
        if UIApplication.shared.applicationState != .background { player.play() }
    }

    private func report(interrupted: Bool = false) {
        guard started, let player, let sessionId else { return }
        let time = player.currentTime()
        let position = time.isNumeric ? time.convertScale(1000, method: .roundHalfAwayFromZero).value : nil
        let failed = interrupted || player.status == .failed || player.currentItem?.status == .failed
        progress?.record(sessionId: sessionId, timeMs: reachedEnd ? durationMs ?? position : position,
                         paused: reachedEnd || failed || player.rate == 0, interrupted: failed)
    }

    @discardableResult
    func flushProgress() -> Task<Void, Never>? {
        progress?.flush()
    }

    func background() {
        if player?.isExternalPlaybackActive == false { player?.pause() }
        report()
    }

    private func fail(_ message: String) {
        stop(interrupted: true)
        state = .failed(message)
    }

    func stop(interrupted: Bool = false) {
        generation = nil
        status = nil
        playerStatus = nil
        transport = nil
        if let clock { player?.removeTimeObserver(clock) }
        clock = nil
        for observer in notifications { NotificationCenter.default.removeObserver(observer) }
        notifications.removeAll()
        player?.pause()
        report(interrupted: interrupted)
        started = false
        resuming = false
        reachedEnd = false
        sessionId = nil
        player?.replaceCurrentItem(with: nil)
        player = nil
        state = .preparing
        if audioActive {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            audioActive = false
        }
    }
}

private enum PlaybackError: LocalizedError {
    case subtitle

    var errorDescription: String? {
        "This subtitle track isn’t available. Choose another track or turn subtitles off."
    }
}
