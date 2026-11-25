/**
 * Web viewer microphone capture + audio toolbar helpers (extracted from app.js).
 */

import { resetControlAudio } from "./control.js";

/**
 * @param {{
 *   remoteAudio: { stop: () => void },
 *   encodeControlAudioFrame: (frame: any) => ArrayBuffer,
 *   captureTransport: () => { isCurrent: () => boolean, send: (buf: ArrayBuffer) => boolean },
 *   getEls: () => any,
 *   getState: () => any,
 * }} deps
 */
export function createSessionAudio({ remoteAudio, encodeControlAudioFrame, captureTransport, getEls, getState }) {
  let audioSupported = false;
  let audioEnabled = false;
  let microphoneEnabled = false;
  let microphonePending = false;
  /** @type {MediaStream | null} */
  let micStream = null;
  /** @type {AudioContext | null} */
  let micContext = null;
  /** @type {ScriptProcessorNode | null} */
  let micProcessor = null;
  /** @type {MediaStreamAudioSourceNode | null} */
  let micSource = null;
  let captureGeneration = 0;

  function updateAudioUi() {
    const els = getEls();
    const available = audioSupported && getState().connected;
    if (els.btnAudio) {
      els.btnAudio.hidden = !available;
      els.btnAudio.disabled = !available;
      els.btnAudio.setAttribute("aria-pressed", String(audioEnabled));
      els.btnAudio.textContent = audioEnabled ? "Audio · on" : "Audio";
    }
    if (els.btnMic) {
      els.btnMic.hidden = !available || !navigator.mediaDevices?.getUserMedia;
      els.btnMic.disabled = !available;
      els.btnMic.setAttribute("aria-pressed", String(microphoneEnabled));
      els.btnMic.setAttribute("aria-busy", String(microphonePending));
      els.btnMic.textContent = microphonePending ? "Mic · starting…" : microphoneEnabled ? "Mic · on" : "Mic";
    }
  }

  function stopMicCapture() {
    captureGeneration += 1;
    microphoneEnabled = false;
    microphonePending = false;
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
    updateAudioUi();
  }

  async function startMicCapture() {
    stopMicCapture();
    if (!navigator.mediaDevices?.getUserMedia) return false;
    const owner = captureTransport();
    const generation = captureGeneration;
    const isCurrent = () => captureGeneration === generation && owner.isCurrent();
    if (!isCurrent()) return false;
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
      if (!isCurrent()) {
        stream.getTracks().forEach((track) => track.stop());
        return false;
      }
      micStream = stream;
      for (const track of stream.getTracks()) {
        track.addEventListener?.("ended", () => {
          if (captureGeneration === generation) stopMicCapture();
        }, { once: true });
      }
      micContext = new AudioContext({ sampleRate: 48_000 });
      const sampleRate = micContext.sampleRate;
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
            sample_rate: sampleRate,
            channels: 1,
            samples: pcm,
          }),
        );
      };
      micSource.connect(micProcessor);
      micProcessor.connect(micContext.destination);
      return true;
    } catch (error) {
      if (isCurrent()) {
        stopMicCapture();
        console.warn("mic capture failed", error);
      }
      return false;
    }
  }

  function resetAudioState() {
    audioEnabled = false;
    audioSupported = false;
    stopMicCapture();
    remoteAudio.stop();
    resetControlAudio();
    updateAudioUi();
  }

  function enableAudioSupport() {
    audioSupported = true;
    updateAudioUi();
  }

  /**
   * @param {(() => void) | undefined} [startRemoteAudio]
   * @param {(() => void) | undefined} [stopRemoteAudio]
   */
  async function toggleAudio(startRemoteAudio, stopRemoteAudio) {
    if (!audioSupported || !getState().connected) return audioEnabled;
    audioEnabled = !audioEnabled;
    if (audioEnabled) {
      startRemoteAudio?.();
    } else {
      stopRemoteAudio?.();
    }
    updateAudioUi();
    return audioEnabled;
  }

  async function toggleMicrophone() {
    if (!audioSupported || !getState().connected) return microphoneEnabled;
    if (microphoneEnabled) {
      stopMicCapture();
      return false;
    }
    const pending = startMicCapture();
    const generation = captureGeneration;
    microphoneEnabled = true;
    microphonePending = true;
    updateAudioUi();
    const started = await pending;
    if (captureGeneration === generation) {
      microphoneEnabled = started;
      microphonePending = false;
      updateAudioUi();
    }
    return microphoneEnabled;
  }

  return {
    updateAudioUi,
    stopMicCapture,
    startMicCapture,
    resetAudioState,
    enableAudioSupport,
    toggleAudio,
    toggleMicrophone,
    get microphoneEnabled() { return microphoneEnabled; },
    get audioEnabled() {
      return audioEnabled;
    },
    get audioSupported() {
      return audioSupported;
    },
  };
}
