/** Web Audio playback for gateway `audio_pcm` events (16-bit LE PCM). */

const MAX_BUFFERED_SECONDS = 0.25;
const MAX_SCHEDULED_SOURCES = 64;

/**
 * @param {number} sampleRate
 * @param {number} channels
 */
function validFormat(sampleRate, channels) {
  return Number.isInteger(sampleRate) && sampleRate >= 8000 && sampleRate <= 192000
    && Number.isInteger(channels) && channels >= 1 && channels <= 8;
}

export class RemoteAudioPlayer {
  constructor() {
    /** @type {AudioContext | null} */
    this.context = null;
    /** @type {GainNode | null} */
    this.gain = null;
    this.sampleRate = 48_000;
    this.channels = 2;
    this.nextStartTime = 0;
    /** @type {Set<AudioBufferSourceNode>} */
    this.sources = new Set();
  }

  start(sampleRate = 48_000, channels = 2) {
    if (!validFormat(sampleRate, channels)) return;
    this.stop();
    this.sampleRate = sampleRate;
    this.channels = channels;
    this.context = new AudioContext({ sampleRate });
    this.gain = this.context.createGain();
    this.gain.connect(this.context.destination);
    this.nextStartTime = this.context.currentTime;
  }

  /**
   * @param {Int16Array} samples
   * @param {number} sampleRate
   * @param {number} channels
   */
  playPcmInt16(samples, sampleRate, channels) {
    if (!(samples instanceof Int16Array) || !samples.length || !validFormat(sampleRate, channels)
      || samples.length % channels !== 0) return;
    const frameCount = samples.length / channels;
    const duration = frameCount / sampleRate;
    if (duration > MAX_BUFFERED_SECONDS) return;
    if (!this.context || sampleRate !== this.sampleRate || channels !== this.channels) {
      this.start(sampleRate, channels);
    }
    if (!this.context || !this.gain) return;
    // A burst after a network stall (or a suspended audio clock) must not
    // become a growing backlog. Retire old scheduled audio and catch up.
    const now = this.context.currentTime;
    if (Math.max(now, this.nextStartTime) + duration - now > MAX_BUFFERED_SECONDS
      || this.sources.size >= MAX_SCHEDULED_SOURCES) {
      this.clearSources();
      this.nextStartTime = now;
    }
    const buffer = this.context.createBuffer(channels, frameCount, sampleRate);
    for (let ch = 0; ch < channels; ch += 1) {
      const channel = buffer.getChannelData(ch);
      for (let i = 0; i < frameCount; i += 1) {
        channel[i] = samples[i * channels + ch] / 32768;
      }
    }
    const source = this.context.createBufferSource();
    source.buffer = buffer;
    source.connect(this.gain);
    this.sources.add(source);
    source.onended = () => {
      this.sources.delete(source);
      source.disconnect();
    };
    const startAt = Math.max(now, this.nextStartTime);
    source.start(startAt);
    this.nextStartTime = startAt + buffer.duration;
  }

  /**
   * @param {string} pcmB64
   * @param {number} sampleRate
   * @param {number} channels
   */
  playPcmBase64(pcmB64, sampleRate, channels) {
    if (typeof pcmB64 !== "string" || !pcmB64 || !validFormat(sampleRate, channels)) return;
    const maxBytes = sampleRate * channels * 2 * MAX_BUFFERED_SECONDS;
    if (pcmB64.length > Math.ceil(maxBytes / 3) * 4) return;
    let binary;
    try { binary = atob(pcmB64); } catch { return; }
    if (!binary.length || binary.length % (channels * 2) !== 0 || binary.length > maxBytes) return;
    const samples = new Int16Array(binary.length / 2);
    for (let i = 0; i < samples.length; i += 1) {
      // The wire is little endian, independently of the platform typed-array layout.
      samples[i] = binary.charCodeAt(i * 2) | (binary.charCodeAt(i * 2 + 1) << 8);
    }
    this.playPcmInt16(samples, sampleRate, channels);
  }

  clearSources() {
    for (const source of this.sources) {
      source.onended = null;
      try { source.stop(); } catch { /* Already ended. */ }
      source.disconnect();
    }
    this.sources.clear();
  }

  stop() {
    this.clearSources();
    if (this.context) {
      this.context.close().catch(() => {});
    }
    this.context = null;
    this.gain = null;
    this.nextStartTime = 0;
  }
}
