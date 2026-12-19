import Foundation

struct VirtualMicrophoneLimiter {
  private let windowFrames: Int
  private let recoveryPerFrame: Float
  private var gainLimit: Float?

  init(sampleRate: Int) {
    windowFrames = max(1, sampleRate / 2000)
    let framesPerDecibel = Double(sampleRate) * 0.020
    recoveryPerFrame = Float(pow(10.0, 1 / (20 * framesPerDecibel)))
  }

  mutating func apply(
    to samples: UnsafeMutablePointer<Float>, frames: Int, channels: Int, gain: Float
  ) -> Int {
    guard frames > 0, gain > 0 else {
      gainLimit = nil
      samples.update(repeating: 0, count: frames * channels)
      return 0
    }

    var overloads = 0
    func safeGain(from start: Int, to end: Int) -> Float {
      var peak: Float = 0
      for frame in start..<end {
        let offset = frame * channels
        var magnitude = abs(samples[offset])
        if channels == 2 { magnitude = max(magnitude, abs(samples[offset + 1])) }
        if magnitude * gain > 1 { overloads += 1 }
        peak = max(peak, magnitude)
      }
      return peak * gain > 1 ? 1 / peak : gain
    }

    var start = 0
    var end = min(windowFrames, frames)
    var ceiling = safeGain(from: start, to: end)
    while start < frames {
      let nextEnd = min(frames, end + windowFrames)
      let nextCeiling = safeGain(from: end, to: nextEnd)
      let target = min(ceiling, nextCeiling)
      var applied = min(gainLimit ?? gain, ceiling)
      let step = (target - applied) / Float(end - start)
      for frame in start..<end {
        if step < 0 {
          applied = max(target, applied + step)
        } else {
          applied = min(target, applied * recoveryPerFrame)
        }
        let offset = frame * channels
        for index in offset..<(offset + channels) {
          samples[index] = min(1, max(-1, samples[index] * applied))
        }
      }
      gainLimit = applied < gain ? max(1, applied) : nil
      ceiling = nextCeiling
      start = end
      end = nextEnd
    }
    return overloads
  }
}
