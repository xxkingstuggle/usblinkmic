import Contracts
import XCTest

@testable import Core

final class VirtualMicrophoneTests: XCTestCase {
  private func render(_ buffer: PCMPlaybackBuffer, frames: Int) -> [Float] {
    var output = [Float](repeating: .nan, count: frames * buffer.channels)
    output.withUnsafeMutableBufferPointer { samples in
      buffer.render(into: samples.baseAddress!, count: samples.count)
    }
    return output
  }

  func testLoudSyllableAtMaximumGainStaysInRange() throws {
    var settings = Settings()
    settings.purpose = .virtualMicrophone
    settings.audio.sampleRate = 16_000
    settings.gain = 4
    let buffer = PCMPlaybackBuffer(settings: settings)
    let input = AudioOutputInput(playback: buffer, parameters: settings.audio)
    var packet = [Int16](repeating: 0, count: 1024)
    for index in 0..<160 {
      let phase = Double(index) * 2 * .pi * 300 / Double(settings.audio.sampleRate)
      packet[128 + index] = Int16(13_107 * sin(phase)).littleEndian
    }
    let meter = try input.consume(packet.withUnsafeBytes { Data($0) }, measure: true)
    let output = render(buffer, frames: packet.count)
    let peak = try XCTUnwrap(output.map(abs).max())
    let overloads = output.filter { abs($0) > 1 }.count
    print(
      "16 kHz, 4x: input RMS \(20 * log10(meter.level)) dBFS, peak \(peak), out of range \(overloads)"
    )
    XCTAssertEqual(20 * log10(meter.level), -19.03, accuracy: 0.01)
    XCTAssertEqual(overloads, 0)
    XCTAssertLessThanOrEqual(peak, 1)
    XCTAssertGreaterThan(peak, 0.9)
    XCTAssertEqual(buffer.statistics.preLimitOverloadFrames, 90)
    XCTAssertEqual(buffer.statistics.renderedFrames, packet.count)
  }

  func testSoftSpeechAndLiveControlsRemainLinear() {
    var settings = Settings()
    settings.purpose = .virtualMicrophone
    settings.gain = 4
    let buffer = PCMPlaybackBuffer(settings: settings)
    let quiet: [Float] = [0.001, -0.02, 0.125, -0.25]
    XCTAssertTrue(buffer.write(quiet))
    XCTAssertEqual(render(buffer, frames: 4), quiet.map { $0 * 4 })
    XCTAssertEqual(buffer.statistics.preLimitOverloadFrames, 0)
    XCTAssertTrue(buffer.write([1, -1, 1, -1]))
    buffer.muted.store(true, ordering: .relaxed)
    XCTAssertEqual(render(buffer, frames: 4), [0, 0, 0, 0])
    XCTAssertEqual(buffer.statistics.preLimitOverloadFrames, 0)
    buffer.muted.store(false, ordering: .relaxed)
    buffer.gainBits.store(Float(1).bitPattern, ordering: .relaxed)
    XCTAssertTrue(buffer.write(quiet))
    XCTAssertEqual(render(buffer, frames: 4), quiet)
  }

  func testStereoPeakKeepsChannelBalanceAndCountsOncePerFrame() throws {
    var settings = Settings()
    settings.purpose = .virtualMicrophone
    settings.audio.channels = 2
    settings.audio.format = .f32
    settings.gain = 4
    let buffer = PCMPlaybackBuffer(settings: settings)
    let input = AudioOutputInput(playback: buffer, parameters: settings.audio)
    let stereo: [Float] = [0.125, -0.5, -0.5, 1, 0.125, -0.25]
    _ = try input.consume(stereo.withUnsafeBytes { Data($0) })
    let output = render(buffer, frames: 4)
    XCTAssertTrue(output.allSatisfy { abs($0) <= 1 })
    XCTAssertEqual(output[1], -4 * output[0])
    XCTAssertEqual(output[3], 1)
    XCTAssertEqual(output[2], -0.5)
    XCTAssertEqual(output[5], -2 * output[4])
    XCTAssertEqual(Array(output.suffix(2)), [0, 0])
    XCTAssertEqual(buffer.statistics.preLimitOverloadFrames, 2)
    XCTAssertEqual(buffer.statistics.underrunFrames, 1)
  }

  func testRecoveryTracksTimeAcrossCallbacksAtEverySampleRate() {
    for rate in Capabilities.sampleRates {
      var settings = Settings()
      settings.purpose = .virtualMicrophone
      settings.audio.sampleRate = rate
      settings.gain = 4
      let buffer = PCMPlaybackBuffer(settings: settings)
      XCTAssertTrue(buffer.write([-1]))
      XCTAssertEqual(render(buffer, frames: 1), [-1])
      let frames = rate / 50
      XCTAssertTrue(buffer.write([Float](repeating: 0.125, count: frames)))
      let output = render(buffer, frames: frames)
      XCTAssertEqual(output[0], 0.125, accuracy: 0.001)
      XCTAssertEqual(20 * log10(output[frames - 1] / 0.125), 1, accuracy: 0.01)
      buffer.gainBits.store(Float(0.5).bitPattern, ordering: .relaxed)
      XCTAssertTrue(buffer.write([1]))
      XCTAssertEqual(render(buffer, frames: 1), [0.5])
    }
  }

  func testMonitorKeepsOriginalGainBehavior() {
    var settings = Settings()
    settings.purpose = .monitor
    settings.gain = 2
    let buffer = PCMPlaybackBuffer(settings: settings)
    XCTAssertTrue(buffer.write([-0.75, 0.125]))
    XCTAssertEqual(render(buffer, frames: 2), [-1.5, 0.25])
    XCTAssertEqual(buffer.statistics.preLimitOverloadFrames, 0)
  }
}
