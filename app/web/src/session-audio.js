/**
 * Web viewer microphone capture + audio toolbar helpers (extracted from app.js).
 */

export function createSessionAudio({ remoteAudio, encodeControlAudioFrame, captureTransport, getEls, getState }) {
  let audioSupported = false;
  let audioEnabled = false;
  let micStream = null;
  let micContext = null;
  let micProcessor = null;
  let micSource = null;
  let captureGeneration = 0;

  function updateAudioUi() {
    const els = getEls();
    if (!els.btnAudio) return;
    const available = audioSupported && getState().connected;
    els.btnAudio.hidden = !available;
    els.btnAudio.disabled = !available;
    els.btnAudio.setAttribute("aria-pressed", String(audioEnabled));
    els.btnAudio.textContent = audioEnabled ? "Audio · on" : "Audio";
  }

  function stopMicCapture() {
    captureGeneration += 1;
    if (micProcessor) micProcessor.onaudioprocess = null;
    micProcessor?.disconnect();
    micProcessor = null;
    micSource?.disconnect();
    micSource = null;
    micStream?.getTracks().forEach((track) => track.stop());
    micStream = null;
    if (micContext) {
      micContext.close().catch(() => {});
      micContext = null;
    }
  }

  async function startMicCapture() {
    stopMicCapture();
    if (!navigator.mediaDevices?.getUserMedia) return;
    const owner = captureTransport();
    const generation = captureGeneration;
    const isCurrent = () => captureGeneration === generation && owner.isCurrent();
    if (!isCurrent()) return;
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
      if (!isCurrent()) {
        stream.getTracks().forEach((track) => track.stop());
        return;
      }
      micStream = stream;
      micContext = new AudioContext({ sampleRate: 48_000 });
      micSource = micContext.createMediaStreamSource(micStream);
      micProcessor = micContext.createScriptProcessor(4096, 1, 1);
      micProcessor.onaudioprocess = (event) => {
        if (!isCurrent()) {
          if (captureGeneration === generation) stopMicCapture();
          return;
        }
        const input = event.inputBuffer.getChannelData(0);
        const pcm = new Int16Array(input.length);
        for (let i = 0; i < input.length; i += 1) {
          const sample = Math.max(-1, Math.min(1, input[i]));
          pcm[i] = sample < 0 ? sample * 32768 : sample * 32767;
        }
        owner.send(
          encodeControlAudioFrame({
            timestamp_us: Math.round(performance.now() * 1000),
            sample_rate: 48_000,
            channels: 1,
            samples: pcm,
          }),
        );
      };
      micSource.connect(micProcessor);
      micProcessor.connect(micContext.destination);
    } catch (error) {
      if (isCurrent()) {
        stopMicCapture();
        console.warn("mic capture failed", error);
      }
    }
  }

  function resetAudioState() {
    audioEnabled = false;
    audioSupported = false;
    stopMicCapture();
    remoteAudio.stop();
    updateAudioUi();
  }

  function enableAudioSupport() {
    audioSupported = true;
    updateAudioUi();
  }

  async function toggleAudio(startRemoteAudio, stopRemoteAudio) {
    if (!audioSupported || !getState().connected) return audioEnabled;
    audioEnabled = !audioEnabled;
    if (audioEnabled) {
      startRemoteAudio?.();
      await startMicCapture();
    } else {
      stopRemoteAudio?.();
      stopMicCapture();
    }
    updateAudioUi();
    return audioEnabled;
  }

  return {
    updateAudioUi,
    stopMicCapture,
    startMicCapture,
    resetAudioState,
    enableAudioSupport,
    toggleAudio,
    get audioEnabled() {
      return audioEnabled;
    },
    get audioSupported() {
      return audioSupported;
    },
  };
}
