import Foundation
import XCTest
@testable import FluxCore

final class PlaybackTests: XCTestCase {
    func testAutomaticChoiceAndResumeUseOmittedFields() throws {
        let body = PlayBody(PlaybackRequest(item: try sampleItem(9)), displayHDR: false, supportsHEVC: false)
        XCTAssertEqual(body.caps.client, "ios/flux")
        XCTAssertEqual(body.caps.video.map(\.codec), ["h264"])
        XCTAssertEqual(body.caps.delivery, ["progressive_file", "hls_fmp4"])
        XCTAssertEqual(body.caps.progressiveContainers, ["mp4", "mov"])
        let json = try object(body)
        XCTAssertEqual(json["item_id"] as? Int, 9)
        for name in ["start_ms", "asset_id", "audio_track", "subtitle_track"] {
            XCTAssertNil(json[name])
        }
    }

    func testExplicitTracksUseHLSAndPreserveRestart() throws {
        let item = try sampleItem()
        for request in [PlaybackRequest(item: item, assetId: 33, audioTrack: 2, startMs: 0),
                        PlaybackRequest(item: item, assetId: 33, subtitleTrack: 8, startMs: 0)] {
            let body = PlayBody(request, displayHDR: true, supportsHEVC: true, dolbyProfiles: [5, 8])
            XCTAssertEqual(body.caps.delivery, ["hls_fmp4"])
            XCTAssertEqual(body.caps.progressiveContainers, [])
            XCTAssertEqual(body.caps.video.last?.codec, "hevc")
            XCTAssertEqual(body.caps.video.last?.doviProfiles, [5, 8])
            XCTAssertTrue(body.caps.video.last?.hdr.contains("dolby_vision") == true)
            let json = try object(body)
            XCTAssertEqual(json["start_ms"] as? Int, 0)
            XCTAssertEqual(json["asset_id"] as? Int, 33)
            XCTAssertEqual(json["audio_track"] as? Int, request.audioTrack)
            XCTAssertEqual(json["subtitle_track"] as? Int, request.subtitleTrack)
            let sdr = PlayBody(request, displayHDR: false, supportsHEVC: true, dolbyProfiles: [5, 8])
            XCTAssertEqual(sdr.caps.video.last?.hdr, [])
            XCTAssertEqual(sdr.caps.video.last?.doviProfiles, [])
        }
    }

    func testServerResumeBoundsAndBurnedSubtitle() throws {
        let valid = try response(start: 500)
        XCTAssertEqual(valid.resumeMs, 500)
        XCTAssertEqual(valid.plan.video.burnSubtitle, 9)
        for invalid in [-20, 1000, 1200] {
            XCTAssertEqual(try response(start: invalid).resumeMs, 0)
        }
    }

    func testLocalizedReorderedAndHiddenSubtitles() throws {
        let play = try response(start: 0)
        let en = SubtitleOption(label: "Anglais", language: "en-US", forced: false)
        let fr = SubtitleOption(label: "Français", language: "fr", forced: false)
        let forced = SubtitleOption(label: "Français", language: "fr", forced: true)
        XCTAssertEqual(play.subtitleIndex(for: 7, in: [fr, en]), 1)
        XCTAssertEqual(play.subtitleIndex(for: 8, in: [fr, en]), 0)
        XCTAssertNil(play.subtitleIndex(for: 8, in: [en, forced]))
        XCTAssertNil(play.subtitleIndex(for: 7, in: [fr]))
        XCTAssertNil(play.subtitleIndex(for: 99, in: [fr, en]))
    }

    func testRetryKeepsPresentationAndSelectedTracks() throws {
        let request = PlaybackRequest(item: try sampleItem(), assetId: 99, audioTrack: 1, subtitleTrack: 3)
        let retry = request.resuming(at: 12_345)
        XCTAssertEqual(retry.id, request.id)
        XCTAssertEqual(retry.item.id, request.item.id)
        XCTAssertEqual(retry.assetId, 99)
        XCTAssertEqual(retry.audioTrack, 1)
        XCTAssertEqual(retry.subtitleTrack, 3)
        XCTAssertEqual(retry.resuming(at: nil).startMs, 12_345)
        XCTAssertEqual(retry.resuming(at: 0).startMs, 0)
        XCTAssertNil(request.startMs)
    }

    @MainActor
    func testInterruptionIgnoresResetButUserCanSeekToZero() async {
        var sent: [ProgressReport] = []
        let writer = ProgressWriter { _, report in sent.append(report) }
        writer.record(sessionId: "s", timeMs: nil, paused: true)
        XCTAssertNil(writer.flush())
        writer.record(sessionId: "s", timeMs: 600, paused: false)
        await writer.flush()?.value
        writer.record(sessionId: "s", timeMs: 0, paused: true, interrupted: true)
        await writer.flush()?.value
        XCTAssertEqual(sent.last, ProgressReport(positionMs: 600, paused: true))
        writer.record(sessionId: "s", timeMs: 0, paused: true)
        await writer.flush()?.value
        XCTAssertEqual(sent.map(\.positionMs), [600, 600, 0])
    }

    @MainActor
    func testFailureIsVisibleAndRetriedUnlessSuperseded() async {
        for newer in [false, true] {
            var sent: [Int64] = []
            var failures: [Bool] = []
            let writer = ProgressWriter(failureChanged: { failures.append($0) }) { _, report in
                sent.append(report.positionMs)
                if sent.count == 1 { throw URLError(.timedOut) }
            }
            writer.record(sessionId: "s", timeMs: 50, paused: true)
            await writer.flush()?.value
            XCTAssertEqual(failures, [true])
            if newer { writer.record(sessionId: "s", timeMs: 20, paused: false) }
            await writer.flush()?.value
            XCTAssertEqual(failures, [true, false])
            XCTAssertEqual(sent, [50, newer ? 20 : 50])
            XCTAssertNil(writer.flush())
        }
    }

    @MainActor
    func testCoalescesQueuedReportsAcrossRetriesAndBackwardSeek() async {
        var sent: [Int64] = []
        var sessions: [String] = []
        var resume: CheckedContinuation<Void, Never>?
        let started = expectation(description: "First send suspended")
        let writer = ProgressWriter(failureChanged: { _ in XCTFail("Stale failure surfaced") }) { id, report in
            sessions.append(id)
            sent.append(report.positionMs)
            if sent.count == 1 {
                await withCheckedContinuation {
                    resume = $0
                    started.fulfill()
                }
                throw URLError(.timedOut)
            }
        }
        writer.record(sessionId: "first", timeMs: 50, paused: false)
        await fulfillment(of: [started], timeout: 5)
        writer.record(sessionId: "first", timeMs: 60, paused: false)
        writer.record(sessionId: "second", timeMs: 5, paused: true)
        resume?.resume()
        await writer.flush()?.value
        XCTAssertEqual(sent, [50, 5])
        XCTAssertEqual(sessions, ["first", "second"])
        XCTAssertNil(writer.flush())
    }

    func testProgressRequestRejectsNonSegmentIDs() async throws {
        let api = FluxAPI(baseURL: try ServerAddress("https://server.test").baseURL)
        XCTAssertEqual(ProgressReport(positionMs: -1, paused: true).positionMs, 0)
        for id in ["", "..", ".", "../claim", "a%2Fb", "a?redirect"] {
            do {
                try await api.reportProgress(sessionId: id, positionMs: 0, paused: true)
                XCTFail("Accepted \(id)")
            } catch let error as URLError {
                XCTAssertEqual(error.code, .badURL)
            }
        }
    }

    private func response(start: Int) throws -> PlayResponse {
        try decodeSample("""
            {"session_id":"test","asset_id":1,"url":"/stream","start_ms":\(start),"duration_ms":1000,
             "plan":{"delivery":"hls_fmp4","video":{"burn_subtitle":9}},"audio":[],
             "subtitles":[{"track":7,"label":"English","language":"eng","forced":false},
                          {"track":8,"label":"French","language":"fre","forced":false}]}
            """)
    }

    private func object(_ value: some Encodable) throws -> [String: Any] {
        let encoder = JSONEncoder()
        encoder.keyEncodingStrategy = .convertToSnakeCase
        let data = try encoder.encode(value)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }
}
