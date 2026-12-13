import MobileVLCKit
import UIKit
import application

final class VlcMkvFactory: NSObject, MkvPlayerFactory {
    func create() -> MkvPlayer { VlcMkvPlayer() }
}

private final class VlcMkvPlayer: NSObject, MkvPlayer {
    private let player = VLCMediaPlayer()
    let view = UIView(frame: .zero)
    private var invalidURL = false
    private var stopped = false
    private var pendingSeek: Int64?
    private var subtitleCount = 0
    private var lastPosition: Int64 = 0
    private var lastAdvance: TimeInterval = 0

    override init() {
        super.init()
        view.backgroundColor = .black
        view.clipsToBounds = true
        view.isUserInteractionEnabled = false
        view.contentMode = .scaleAspectFit
        player.drawable = view
    }

    var durationMs: Int64 { max(0, player.media?.length.value?.int64Value ?? 0) }
    var positionMs: Int64 { max(0, player.time.value?.int64Value ?? 0) }

    var status: String {
        if stopped { return "stopped" }
        if invalidURL { return "error" }
        switch player.state {
        case .error: return "error"
        case .ended: return "ended"
        case .paused: return "paused"
        case .stopped, .opening: return "opening"
        default: break
        }

        if let ms = pendingSeek, player.isSeekable {
            seek(ms: ms)
        }
        selectSubtitleIfNeeded()

        // VLC 3 may leave its last event at "buffering" or "ES added"
        // while frames keep advancing normally.
        let now = ProcessInfo.processInfo.systemUptime
        let position = positionMs
        if position != lastPosition {
            lastPosition = position
            lastAdvance = now
        }
        if player.state == .playing || now - lastAdvance < 1.5 { return "playing" }
        return "buffering"
    }

    func `open`(url: String) {
        guard let source = URL(string: url),
              let scheme = source.scheme?.lowercased(),
              ["file", "http", "https"].contains(scheme) else {
            invalidURL = true
            return
        }
        let media = VLCMedia(url: source)
        media.addOption(":sub-language=zh,chi,zho")
        player.media = media
    }

    func play() {
        if !stopped && !invalidURL { player.play() }
    }

    func pause() { player.pause() }

    func seek(ms: Int64) {
        // Resume positions can arrive before libVLC has read the MKV header.
        guard player.isSeekable else {
            pendingSeek = ms
            return
        }
        pendingSeek = nil
        player.time = VLCTime(number: NSNumber(value: max(0, ms)))
    }

    func setSpeed(speed: Float) { player.rate = speed }

    func stop() {
        guard Thread.isMainThread else {
            DispatchQueue.main.async { self.stop() }
            return
        }
        guard !stopped else { return }
        stopped = true
        player.stop()
        player.drawable = nil
    }

    private func selectSubtitleIfNeeded() {
        let count = Int(player.numberOfSubtitlesTracks)
        guard count > 0, count != subtitleCount,
              let names = player.videoSubTitlesNames as? [String],
              let ids = player.videoSubTitlesIndexes as? [NSNumber],
              names.count == ids.count else { return }
        subtitleCount = count
        // VLC's IDs are not array offsets; -1 is the disable entry.
        let available = ids.indices.filter { ids[$0].int32Value >= 0 }
        let chinese = available.first { i in
            let name = names[i].lowercased()
            return ["chinese", "chs", "cht", "zh-", "中文", "简体", "簡體", "繁體", "繁体"]
                .contains { name.contains($0) }
        }
        let current = player.currentVideoSubTitleIndex
        if let index = chinese ?? (current < 0 ? available.first : nil),
           current != ids[index].int32Value {
            player.currentVideoSubTitleIndex = ids[index].int32Value
        }
    }
}
