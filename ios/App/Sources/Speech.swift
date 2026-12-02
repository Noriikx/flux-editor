import Foundation
import AVFoundation

/// Text to speech with the iPhone's own voices. Flux's voice names are matched to similar voices on the phone
/// (better ones first: Premium and Enhanced voices you downloaded in Settings › Accessibility › Spoken Content).
final class Speech {
    private let synth = AVSpeechSynthesizer()
    private static let want: [(id: String, country: String, male: Bool)] = [
        ("ava", "US", false), ("lily", "US", false), ("nora", "GB", false), ("isla", "GB", false),
        ("jack", "US", true), ("leo", "US", true), ("max", "US", true), ("grant", "US", true), ("alfie", "GB", true),
    ]

    private func english(_ country: String?) -> [AVSpeechSynthesisVoice] {
        let all = AVSpeechSynthesisVoice.speechVoices().filter { v in
            guard v.language.hasPrefix("en") else { return false }
            if let c = country { return v.language.hasSuffix(c) }
            return true
        }
        // novelty voices (Bubbles, Zarvox…) sound silly
        let normal = all.filter { !$0.identifier.contains("speech.synthesis.voice") || $0.quality != .default }
        let list = normal.isEmpty ? all : normal
        return list.sorted { a, b in
            if a.quality != b.quality { return a.quality.rawValue > b.quality.rawValue }
            return a.name < b.name
        }
    }

    private func pick(_ id: String) -> AVSpeechSynthesisVoice? {
        let w = Speech.want.first { $0.id == id } ?? Speech.want[0]
        // how many earlier Flux voices share the accent and sex, so they get different phone voices
        var index = 0
        for x in Speech.want { if x.id == w.id { break }; if x.country == w.country && x.male == w.male { index += 1 } }
        var list = english(w.country)
        if list.isEmpty { list = english(nil) }
        if list.isEmpty { return AVSpeechSynthesisVoice(language: "en-US") }
        var match = list.filter { $0.gender == (w.male ? .male : .female) }
        if match.isEmpty { match = list }
        return match[index % match.count]
    }

    func voices() -> [[String: Any]] {
        Speech.want.map { w in
            let v = pick(w.id)
            return ["id": w.id, "voice": v?.name ?? "", "network": false]
        }
    }

    /// speaks the text into a WAV file; answers the file's path
    func speak(_ text: String, voice: String, rate: Double, out: URL) throws -> String {
        try FileManager.default.createDirectory(at: out.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? FileManager.default.removeItem(at: out)
        let u = AVSpeechUtterance(string: text)
        u.voice = pick(voice)
        let r = rate <= 0 ? 1 : max(0.5, min(2, rate))
        // the default speed is AVSpeechUtteranceDefaultSpeechRate (0.5); the scale isn't straight, so go gently
        u.rate = max(AVSpeechUtteranceMinimumSpeechRate, min(AVSpeechUtteranceMaximumSpeechRate,
                     AVSpeechUtteranceDefaultSpeechRate * Float(r < 1 ? 0.6 + 0.4 * r : 1 + 0.35 * (r - 1))))
        u.pitchMultiplier = 1
        var file: AVAudioFile?
        var failure: Error?
        let done = DispatchSemaphore(value: 0)
        var finished = false
        DispatchQueue.main.async {
            self.synth.write(u) { buffer in
                guard !finished else { return }
                guard let pcm = buffer as? AVAudioPCMBuffer else { return }
                if pcm.frameLength == 0 { finished = true; done.signal(); return }
                do {
                    if file == nil {
                        // a plain 16-bit WAV (works everywhere)
                        let settings: [String: Any] = [AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: pcm.format.sampleRate,
                                                       AVNumberOfChannelsKey: pcm.format.channelCount, AVLinearPCMBitDepthKey: 16,
                                                       AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false]
                        file = try AVAudioFile(forWriting: out, settings: settings, commonFormat: pcm.format.commonFormat, interleaved: pcm.format.isInterleaved)
                    }
                    try file?.write(from: pcm)
                } catch { failure = error; finished = true; done.signal() }
            }
        }
        if done.wait(timeout: .now() + 120) == .timedOut { throw Oops("The voice took too long.") }
        file = nil // closes the file
        if let f = failure { throw Oops("The voice couldn’t be made: " + f.localizedDescription) }
        let size = (try? FileManager.default.attributesOfItem(atPath: out.path)[.size] as? NSNumber)?.intValue ?? 0
        if size < 100 { throw Oops("The voice came out empty. Try another voice.") }
        return out.path
    }
}
