/**
 * Viewer wire-event & JSON message router: dispatches clipboard, audio PCM,
 * display switching, collaborative cursors, file transfers, metrics, and
 * gateway E2EE lifecycle events.
 */

import { applyGatewayE2eeEvent, preparePasswordE2ee } from "./gateway-e2ee.js";

/**
 * Create the viewer session-event & gateway JSON message dispatcher.
 *
 * @param {import("./viewer-types.js").ViewerEventsDeps} deps
 */
export function createViewerEvents({
  els,
  state,
  view,
  video,
  remoteAudio,
  remoteClipboard,
  sessionAudio,
  sessionCollab,
  sessionFiles,
  sessionDisplays,
  health,
  rememberHostFn,
  stopAutoReconnect,
  disconnect,
}) {
  /** @param {Record<string, unknown>} event */
  function handleSessionEvent(event) {
    switch (event.type) {
      case "clipboard":
        if (typeof event.text === "string" || (typeof event.image_b64 === "string" && typeof event.mime_type === "string")) {
          void remoteClipboard.receive(/** @type {{ text?: string, image_b64?: string, mime_type?: string }} */ (event));
        }
        break;
      case "audio_pcm":
        if (sessionAudio?.audioEnabled) {
          const sampleRate = typeof event.sample_rate === "number" ? event.sample_rate : 48_000;
          const channels = typeof event.channels === "number" ? event.channels : 2;
          if (event.pcm instanceof Int16Array) {
            remoteAudio.playPcmInt16(event.pcm, sampleRate, channels);
          } else if (typeof event.pcm_b64 === "string") {
            remoteAudio.playPcmBase64(event.pcm_b64, sampleRate, channels);
          }
        }
        break;
      case "displays": {
        const displays = Array.isArray(event.displays) ? event.displays : (Array.isArray(event) ? event : []);
        sessionDisplays.applyDisplaysEvent(displays);
        if (displays.length > 1) {
          view.setStatus(`Connected · ${displays.length} displays`, "ok");
        }
        break;
      }
      case "display_selection":
        if (typeof event.request_id === "number" && typeof event.index === "number" && typeof event.accepted === "boolean") {
          sessionDisplays.applyDisplaySelection({
            request_id: event.request_id,
            index: event.index,
            accepted: event.accepted,
          });
        }
        break;
      case "collab_cursor":
        sessionCollab.applyCollabCursorEvent(event);
        break;
      case "collab_participant":
        sessionCollab.applyCollabParticipantEvent(event);
        break;
      case "file_start":
        sessionFiles.handleFileStart(event);
        break;
      case "file_chunk":
        sessionFiles.handleFileChunk(event);
        break;
      case "file_ack":
        sessionFiles.handleFileAck(event);
        break;
      default:
        break;
    }
  }

  /**
   * @param {Record<string, unknown>} data
   * @param {() => boolean} [isCurrent]
   * @param {string[] | null} [codecs]
   */
  function handleJsonMessage(data, isCurrent = () => true, codecs = null) {
    if (!isCurrent()) return;
    switch (data.type) {
      case "gateway_ready":
        view.setStatus(`Gateway ready · ${typeof data.host === "string" ? data.host : "host"}`);
        applyGatewayE2eeEvent(data, state, {
          getPassword: () => els.relayPassword?.value ?? "",
          setStatus: view.setStatus,
          isCurrent,
        }).catch((error) => console.warn("gateway e2ee event failed", error));
        break;
      case "connected": {
        const codecResult = video.selectGatewayCodec(
          typeof data.video_codec === "string" ? data.video_codec : null,
          codecs,
        );
        if (!codecResult.ok) {
          disconnect();
          view.setStatus(codecResult.errorMessage, "error");
          return;
        }
        state.connected = true;
        if (state.transport === "gateway" && state.lastHostLabel) rememberHostFn(state.lastHostLabel);
        stopAutoReconnect();
        sessionAudio?.enableAudioSupport();
        applyGatewayE2eeEvent(data, state, {
          getPassword: () => els.relayPassword?.value ?? "",
          setStatus: view.setStatus,
          isCurrent,
        }).catch(() => {});
        if (state.e2eeMode !== "gateway-native-fs") {
          view.setStatus("Connected", "ok");
        }
        view.showOverlay("Waiting for video…", true);
        els.canvas?.focus();
        break;
      }
      case "metrics":
        health.updateMetrics({
          fps: typeof data.fps === "number" ? data.fps : null,
          bitrateMbps: typeof data.bitrate_mbps === "number" ? data.bitrate_mbps : null,
          latencyMs: typeof data.latency_ms === "number" ? data.latency_ms : null,
        });
        break;
      case "clipboard":
      case "audio_pcm":
      case "display_selection":
        handleSessionEvent(data);
        break;
      case "displays": {
        const displays = Array.isArray(data.displays)
          ? data.displays
          : Object.keys(data)
            .filter((key) => /^\d+$/.test(key))
            .sort((a, b) => Number(a) - Number(b))
            .map((key) => data[key]);
        handleSessionEvent({ type: "displays", displays });
        break;
      }
      case "collab_cursor":
      case "collab_participant":
      case "file_start":
      case "file_chunk":
      case "file_ack":
        handleSessionEvent(data);
        break;
      default:
        break;
    }
  }

  /** @param {string} password */
  async function prepareE2ee(password) {
    await preparePasswordE2ee(password, state);
  }

  return {
    handleSessionEvent,
    handleJsonMessage,
    prepareE2ee,
  };
}
