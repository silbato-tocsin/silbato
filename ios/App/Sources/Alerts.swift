import AVFoundation
import UIKit

/// Sound and haptics for the driver, and the audio-session setup that lets the tone play over music.
final class Alerts {
    private var player: AVAudioPlayer?

    init() {
        // Three rising beeps, generated here so there is no audio file to ship.
        player = try? AVAudioPlayer(data: Alerts.beepWave())
        player?.prepareToPlay()
    }

    /// Distinct three-pulse pattern so it is recognisable without looking.
    func driverAlert() {
        try? AVAudioSession.sharedInstance().setCategory(.playback, options: [.mixWithOthers, .duckOthers])
        try? AVAudioSession.sharedInstance().setActive(true)
        player?.currentTime = 0
        player?.volume = 1.0
        player?.play()
        let haptic = UINotificationFeedbackGenerator()
        haptic.notificationOccurred(.warning)
        for i in 1...2 {
            DispatchQueue.main.asyncAfter(deadline: .now() + Double(i) * 0.4) { haptic.notificationOccurred(.warning) }
        }
    }

    /// A 16-bit mono WAV: three 0.2 s beeps (880, 988, 1175 Hz) with short gaps.
    private static func beepWave() -> Data {
        let rate = 22050
        var samples = [Int16]()
        for freq in [880.0, 988.0, 1175.0] {
            let n = Int(Double(rate) * 0.2)
            for i in 0..<n {
                let t = Double(i) / Double(rate)
                let fade = min(1.0, Double(min(i, n - i)) / 300.0)
                samples.append(Int16(sin(2 * .pi * freq * t) * 0.9 * fade * Double(Int16.max)))
            }
            samples.append(contentsOf: [Int16](repeating: 0, count: Int(Double(rate) * 0.1)))
        }
        var d = Data()
        func u32(_ v: UInt32) { var x = v.littleEndian; d.append(Data(bytes: &x, count: 4)) }
        func u16(_ v: UInt16) { var x = v.littleEndian; d.append(Data(bytes: &x, count: 2)) }
        d.append("RIFF".data(using: .ascii)!); u32(UInt32(36 + samples.count * 2))
        d.append("WAVEfmt ".data(using: .ascii)!); u32(16); u16(1); u16(1); u32(UInt32(rate)); u32(UInt32(rate * 2)); u16(2); u16(16)
        d.append("data".data(using: .ascii)!); u32(UInt32(samples.count * 2))
        for s in samples { u16(UInt16(bitPattern: s)) }
        return d
    }
}
