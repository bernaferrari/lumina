/** Web Audio playback for gateway `audio_pcm` events (16-bit LE PCM). */

export class RemoteAudioPlayer {
  constructor() {
    this.context = null;
    this.gain = null;
    this.sampleRate = 48_000;
    this.channels = 2;
    this.nextStartTime = 0;
  }

  start(sampleRate = 48_000, channels = 2) {
    this.stop();
    this.sampleRate = sampleRate;
    this.channels = channels;
    this.context = new AudioContext({ sampleRate });
    this.gain = this.context.createGain();
    this.gain.connect(this.context.destination);
    this.nextStartTime = this.context.currentTime;
  }

  playPcmInt16(samples, sampleRate, channels) {
    if (!samples?.length) return;
    if (!this.context || sampleRate !== this.sampleRate || channels !== this.channels) {
      this.start(sampleRate, channels);
    }
    const frameCount = Math.floor(samples.length / channels);
    if (frameCount <= 0) return;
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
    const startAt = Math.max(this.context.currentTime, this.nextStartTime);
    source.start(startAt);
    this.nextStartTime = startAt + buffer.duration;
  }

  playPcmBase64(pcmB64, sampleRate, channels) {
    if (!pcmB64) return;
    if (!this.context || sampleRate !== this.sampleRate || channels !== this.channels) {
      this.start(sampleRate, channels);
    }
    const binary = atob(pcmB64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      bytes[i] = binary.charCodeAt(i);
    }
    const samples = new Int16Array(bytes.buffer, bytes.byteOffset, bytes.byteLength / 2);
    const frameCount = Math.floor(samples.length / channels);
    if (frameCount <= 0) return;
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
    const startAt = Math.max(this.context.currentTime, this.nextStartTime);
    source.start(startAt);
    this.nextStartTime = startAt + buffer.duration;
  }

  stop() {
    if (this.context) {
      this.context.close().catch(() => {});
    }
    this.context = null;
    this.gain = null;
    this.nextStartTime = 0;
  }
}