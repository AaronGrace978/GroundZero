import AVFoundation
import Speech

/// Synthesized UI sound effects (tools/sfx/generate.py) and the ambient hologram hum.
final class SoundFx {
    enum Sfx: String, CaseIterable {
        case boot, scan, deploy, select, waypoint, route, turn, arrive, error, listen, thinking, reply, shutter, hum
    }

    private var players: [Sfx: [AVAudioPlayer]] = [:]
    private var humPlayer: AVAudioPlayer?
    private var wantHum = false
    var enabled = true { didSet { if !enabled { stopHum() } } }
    var humEnabled = true { didSet { if !humEnabled { stopHum() } else if wantHum { startHum() } } }

    init() {
        for s in Sfx.allCases {
            guard let url = Bundle.main.url(forResource: "sfx_\(s.rawValue)", withExtension: "wav") else { continue }
            // Two voices per effect so rapid repeats overlap instead of cutting off.
            players[s] = (0..<2).compactMap { _ in try? AVAudioPlayer(contentsOf: url) }
            players[s]?.forEach { $0.prepareToPlay() }
        }
        humPlayer = players[.hum]?.first
        humPlayer?.numberOfLoops = -1
        humPlayer?.volume = 0.35
    }

    func play(_ s: Sfx, volume: Float = 0.9) {
        guard enabled, let list = players[s], s != .hum else { return }
        let p = list.first { !$0.isPlaying } ?? list[0]
        p.currentTime = 0
        p.volume = volume
        p.play()
    }

    func startHum() {
        wantHum = true
        guard enabled, humEnabled, let h = humPlayer, !h.isPlaying else { return }
        h.play()
    }

    func stopHum() { humPlayer?.stop() }

    func duck(_ ducked: Bool) { humPlayer?.setVolume(ducked ? 0.1 : 0.35, fadeDuration: 0.3) }
}

/// ECHO's voice: calm system voice (premium/enhanced if installed), or an OpenAI neural voice.
final class VoiceOut: NSObject, AVSpeechSynthesizerDelegate, AVAudioPlayerDelegate {
    private let synth = AVSpeechSynthesizer()
    private var player: AVAudioPlayer?
    private lazy var voice: AVSpeechSynthesisVoice? = Self.pickVoice()
    var enabled = true
    var premium: ((String) async throws -> Data)?
    var onSpeaking: ((Bool) -> Void)?

    override init() {
        super.init()
        synth.delegate = self
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: [.mixWithOthers, .duckOthers])
        try? AVAudioSession.sharedInstance().setActive(true)
    }

    static func pickVoice() -> AVSpeechSynthesisVoice? {
        let voices = AVSpeechSynthesisVoice.speechVoices().filter { $0.language.hasPrefix("en") }
        let preferredNames = ["Ava", "Zoe", "Allison", "Susan", "Samantha", "Serena", "Karen"]
        func score(_ v: AVSpeechSynthesisVoice) -> Int {
            var s = 0
            if #available(iOS 16.0, *), v.quality == .premium { s += 40 }
            if v.quality == .enhanced { s += 25 }
            if v.gender == .female { s += 15 }
            if v.language == "en-US" { s += 5 }
            if let i = preferredNames.firstIndex(where: { v.name.contains($0) }) { s += 10 - i }
            return s
        }
        return voices.max { score($0) < score($1) } ?? AVSpeechSynthesisVoice(language: "en-US")
    }

    func speak(_ text: String, interrupt: Bool = false) {
        guard enabled, !text.isEmpty else { return }
        if interrupt { stop() }
        if let premium {
            Task { @MainActor in
                do {
                    let data = try await premium(text)
                    let p = try AVAudioPlayer(data: data)
                    p.delegate = self
                    self.player = p
                    self.onSpeaking?(true)
                    p.play()
                } catch {
                    self.systemSpeak(text)
                }
            }
            return
        }
        systemSpeak(text)
    }

    private func systemSpeak(_ text: String) {
        let u = AVSpeechUtterance(string: text)
        u.voice = voice
        u.rate = AVSpeechUtteranceDefaultSpeechRate * 0.92
        u.pitchMultiplier = 0.96
        u.postUtteranceDelay = 0.05
        synth.speak(u)
    }

    func stop() {
        synth.stopSpeaking(at: .immediate)
        player?.stop()
        player = nil
        onSpeaking?(false)
    }

    func speechSynthesizer(_ s: AVSpeechSynthesizer, didStart u: AVSpeechUtterance) { onSpeaking?(true) }
    func speechSynthesizer(_ s: AVSpeechSynthesizer, didFinish u: AVSpeechUtterance) { onSpeaking?(false) }
    func audioPlayerDidFinishPlaying(_ p: AVAudioPlayer, successfully flag: Bool) { onSpeaking?(false) }
}

/// Push-to-talk speech recognition (on-device where available).
final class SpeechInput {
    private let recognizer = SFSpeechRecognizer(locale: Locale(identifier: "en-US"))
    private let engine = AVAudioEngine()
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private(set) var listening = false
    private var latest = ""
    private var finish: ((String?) -> Void)?

    func requestAuthorization(_ done: @escaping (Bool) -> Void) {
        SFSpeechRecognizer.requestAuthorization { status in
            AVAudioSession.sharedInstance().requestRecordPermission { mic in
                DispatchQueue.main.async { done(status == .authorized && mic) }
            }
        }
    }

    /// Starts listening; `onResult` fires once with the final transcript (or nil) after `stop()` or silence.
    func start(onPartial: @escaping (String) -> Void, onResult: @escaping (String?) -> Void) {
        guard !listening, let recognizer, recognizer.isAvailable else { onResult(nil); return }
        finish = onResult
        latest = ""
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playAndRecord, mode: .measurement, options: [.duckOthers, .defaultToSpeaker])
            try session.setActive(true, options: .notifyOthersOnDeactivation)
            let req = SFSpeechAudioBufferRecognitionRequest()
            req.shouldReportPartialResults = true
            if recognizer.supportsOnDeviceRecognition { req.requiresOnDeviceRecognition = false }
            request = req
            let input = engine.inputNode
            let format = input.outputFormat(forBus: 0)
            input.removeTap(onBus: 0)
            input.installTap(onBus: 0, bufferSize: 1024, format: format) { buf, _ in req.append(buf) }
            engine.prepare()
            try engine.start()
            listening = true
            task = recognizer.recognitionTask(with: req) { [weak self] result, error in
                guard let self else { return }
                if let r = result {
                    self.latest = r.bestTranscription.formattedString
                    DispatchQueue.main.async { onPartial(self.latest) }
                    if r.isFinal { self.complete() }
                } else if error != nil {
                    self.complete()
                }
            }
        } catch {
            complete()
        }
    }

    func stop() {
        guard listening else { return }
        request?.endAudio()
        // Give the recognizer a moment to deliver the final result.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { [weak self] in self?.complete() }
    }

    private func complete() {
        DispatchQueue.main.async { [weak self] in
            guard let self, let done = self.finish else { return }
            self.finish = nil
            self.engine.stop()
            self.engine.inputNode.removeTap(onBus: 0)
            self.task?.cancel()
            self.task = nil
            self.request = nil
            self.listening = false
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio, options: [.mixWithOthers, .duckOthers])
            let text = self.latest.trimmingCharacters(in: .whitespacesAndNewlines)
            done(text.isEmpty ? nil : text)
        }
    }
}
