/**
 * Shared TypeScript structural interfaces for the modular web viewer session
 * (`viewer-session.js`, `viewer-events.js`, `viewer-gateway.js`,
 * `viewer-transport.js`, `viewer-video.js`).
 */

import type { SessionKeyHandle } from "./session-key.js";
import type { LuminaWebRtcViewer } from "./webrtc.js";
import type { setupDragDrop } from "./session-files.js";
import type { rememberHost, rememberRelayDevice } from "./connect.js";
import type { readSessionCredential } from "./credentials.js";

export interface VideoPacket {
  keyframe: boolean;
  encrypted: boolean;
  timestampUs: number;
  width: number;
  height: number;
  payload: ArrayBuffer;
}

export interface ViewerVideoStats {
  framesIngested: number;
  framesDecoded: number;
  decryptErrors: number;
  droppedUnencrypted: number;
}

export interface EndpointPairing {
  deviceId: string;
  credential: string;
  code?: string;
  certificate?: Uint8Array;
  relayUrl?: string;
  expiresAtEpochMs?: number;
  mode?: string;
  name?: string;
  routingPassword?: string;
}

export interface RelaySessionDescriptor {
  relayEndpoint: string;
  sessionId: string;
  token: string;
  iceServers?: unknown[];
  turnCredentialExpiry?: number | null;
  deviceId?: string;
}

export interface ViewerRuntime {
  connectionAttempt: number;
  cursorFrameSize: string;
  relayConnectAbort: AbortController | null;
  shareWatchState: boolean | null;
  suppressAutoReconnect: boolean;
  userInitiatedDisconnect: boolean;
}

export interface ViewerTransportState {
  socket: WebSocket | null;
  webrtc: LuminaWebRtcViewer | null;
  transport: string;
  connectMode: string | null;
  watchOnly: boolean;
  connected: boolean;
  lastWsUrl: string | null;
  lastHostLabel: string | null;
  lastRelayPassword: string | null;
  lastEndpointPairing: EndpointPairing | null;
  sessionCryptoKey: SessionKeyHandle | CryptoKey | null;
  audioCryptoKey: SessionKeyHandle | CryptoKey | null;
  controlCryptoKey: SessionKeyHandle | CryptoKey | null;
  e2eeReady: boolean;
  ecdheActive: boolean;
  e2eeMode: string | null;
  handshakeResolve: ((value: string) => void) | null;
}

export interface ViewerSessionUi {
  displays: unknown[];
  collabCursors: Map<string, unknown>;
  fileTransfers: Map<string, unknown>;
  incomingFiles: Map<string, unknown>;
}

export interface ViewerView {
  setGatewayPending: (pending: boolean) => void;
  setStatus: (text: string, tone?: string) => void;
  showSession: (visible: boolean) => void;
  showWatchLayout?: (enabled: boolean, ready: boolean) => void;
  showOverlay: (message: string, visible?: boolean, opts?: { showReconnect?: boolean, showBack?: boolean }) => void;
  setPathChip: (label: string) => void;
}

export interface ViewerDecoder {
  decode: (packet: VideoPacket) => Promise<boolean>;
  setCodec: (codec: string | null) => void;
  close: () => void;
}

export interface ViewerSessionElements {
  bottomBar?: HTMLElement | null;
  helpDialog?: HTMLDialogElement | null;
  btnCollab?: HTMLButtonElement | null;
  canvas?: HTMLCanvasElement | null;
  overlay?: HTMLElement | null;
  overlayMessage?: HTMLElement | null;
  wsUrl?: HTMLInputElement | null;
  hostInput?: HTMLInputElement | null;
  relayUrl?: HTMLInputElement | null;
  relayPassword?: HTMLInputElement | null;
  relayPasswordRow?: HTMLElement | null;
  btnReconnect?: HTMLButtonElement | null;
  btnReconnectCancel?: HTMLButtonElement | null;
  btnPaste?: HTMLButtonElement | null;
  btnKeyboard?: HTMLButtonElement | null;
  btnRemoteClipboard?: HTMLButtonElement | null;
  btnFiles?: HTMLButtonElement | null;
  btnWatch?: HTMLButtonElement | null;
  inputMode?: HTMLSelectElement | null;
  btnDrag?: HTMLButtonElement | null;
}

export interface ViewerVideoDeps {
  state: Pick<ViewerTransportState, "webrtc" | "e2eeReady" | "sessionCryptoKey">;
  view: Pick<ViewerView, "setStatus" | "showOverlay">;
  decoder: ViewerDecoder;
  latestVideoSlot: {
    publish: (packet: VideoPacket, onDrain: (latest: VideoPacket) => void) => void;
    clear: () => void;
  };
  sessionCollab: { renderCollabCursors: () => void };
  runtime: Pick<ViewerRuntime, "connectionAttempt" | "cursorFrameSize">;
  probeDecoderSupportFn?: () => Promise<string[]>;
}

export interface ViewerVideoController {
  stats: ViewerVideoStats;
  decodePacket: (packet: VideoPacket, isCurrent?: () => boolean) => Promise<VideoPacket | null>;
  ingestVideoPacket: (packet: VideoPacket, isCurrent?: () => boolean) => Promise<void>;
  probeCodecs: () => Promise<string[]>;
  ensureCodecs: (isCurrent?: () => boolean) => Promise<boolean>;
  selectGatewayCodec: (
    videoCodec: string | null | undefined,
    offeredCodecs?: string[] | null,
  ) => { ok: true } | { ok: false; errorMessage: string };
  closeDecoder: () => void;
  reset: () => void;
}

export interface ViewerEventsDeps {
  els: Pick<ViewerSessionElements, "canvas" | "relayPassword">;
  state: ViewerTransportState;
  view: Pick<ViewerView, "setStatus" | "showOverlay">;
  video: Pick<ViewerVideoController, "selectGatewayCodec">;
  remoteAudio: {
    playPcmInt16: (samples: Int16Array, sampleRate: number, channels: number) => void;
    playPcmBase64: (pcmB64: string, sampleRate: number, channels: number) => void;
  };
  remoteClipboard: {
    receive: (event: { text?: string; image_b64?: string; mime_type?: string }) => Promise<unknown> | void;
  };
  sessionAudio?: { audioEnabled: boolean; enableAudioSupport: () => void } | null;
  sessionCollab: {
    applyCollabCursorEvent: (event: Record<string, unknown>) => void;
    applyCollabParticipantEvent: (event: Record<string, unknown>) => void;
  };
  sessionFiles: {
    handleFileStart: (event: Record<string, unknown>) => void;
    handleFileChunk: (event: Record<string, unknown>) => void;
    handleFileAck: (event: Record<string, unknown>) => void;
  };
  sessionDisplays: {
    applyDisplaysEvent: (displays: unknown[]) => unknown;
    applyDisplaySelection: (event: { request_id: number; index: number; accepted: boolean }) => void;
  };
  health: {
    updateMetrics: (sample: {
      fps?: number | null;
      bitrateMbps?: number | null;
      latencyMs?: number | null;
    }) => void;
  };
  rememberHostFn: typeof rememberHost;
  disconnect: () => void;
}

export interface ViewerGatewayDeps {
  els: Pick<ViewerSessionElements, "canvas" | "wsUrl">;
  state: ViewerTransportState;
  runtime: ViewerRuntime;
  view: ViewerView;
  video: Pick<ViewerVideoController, "probeCodecs" | "ingestVideoPacket" | "closeDecoder">;
  sessionAudio?: { resetAudioState: () => void } | null;
  sessionFiles: {
    clearFileTransfers: () => void;
    uploadSelectedFiles: (files: Iterable<File>) => Promise<void>;
  };
  health: { start: () => void };
  reconnectScheduler: { clearTimers: () => void };
  teardownTransports: () => void;
  resetSessionUi: () => void;
  handleJsonMessage: (
    data: Record<string, unknown>,
    isCurrent?: () => boolean,
    codecs?: string[] | null,
  ) => void;
  scheduleAutoReconnect: (reason?: string) => void;
  WebSocketClass?: typeof WebSocket;
  setupDragDropFn?: typeof setupDragDrop;
  readSessionCredentialFn?: typeof readSessionCredential;
  storage?: Pick<Storage, "setItem"> | null;
  framesPresented: () => number;
  connectTimeoutMs?: number;
}

export interface ViewerTransportDeps extends ViewerGatewayDeps {
  els: ViewerSessionElements;
  decoder: Pick<ViewerDecoder, "setCodec" | "close">;
  video: ViewerVideoController;
  sessionAudio?: { resetAudioState: () => void; enableAudioSupport: () => void } | null;
  sendControlFrame: (frame: ArrayBuffer | Uint8Array) => unknown;
  relayTotpPrompt: { open: (instruction: string) => Promise<string | null> };
  getInput?: (() => { releaseHeldInput: () => void } | null) | null;
  refreshSso?: (() => Promise<void> | void) | null;
  byId: (id: string) => HTMLElement | null;
  setBrowserShareMode: (enabled: boolean) => void;
  handleSessionEvent: (event: Record<string, unknown>) => void;
  stopAutoReconnect: () => void;
  disconnect: () => void;
  WebRtcViewerClass?: typeof LuminaWebRtcViewer;
  rememberRelayDeviceFn?: typeof rememberRelayDevice;
}

export interface ViewerSessionDeps {
  els: ViewerSessionElements;
  state: ViewerTransportState;
  sessionUi: ViewerSessionUi;
  view: ViewerView;
  stream: { framesPresented: number; dispose: () => void };
  decoder: ViewerDecoder;
  latestVideoSlot: ViewerVideoDeps["latestVideoSlot"];
  remoteAudio: ViewerEventsDeps["remoteAudio"] & { stop: () => void };
  remoteClipboard: ViewerEventsDeps["remoteClipboard"] & { clear: () => void };
  sessionAudio?: {
    audioEnabled: boolean;
    resetAudioState: () => void;
    enableAudioSupport: () => void;
  } | null;
  sessionCollab: ViewerEventsDeps["sessionCollab"] & {
    collabEnabled: boolean;
    renderCollabCursors: () => void;
    reportCollabCursor: (x: number, y: number, active: boolean) => void;
  };
  sessionFiles: ViewerEventsDeps["sessionFiles"] & ViewerGatewayDeps["sessionFiles"];
  sessionDisplays: ViewerEventsDeps["sessionDisplays"] & { resetDisplays: () => void };
  sendControlFrame: (frame: ArrayBuffer | Uint8Array) => unknown;
  relayTotpPrompt: { open: (instruction: string) => Promise<string | null>; cancel: () => void };
  health: ViewerEventsDeps["health"] & { start: () => void; stop: () => void };
  getInput?: (() => { releaseHeldInput: () => void; resetTrackpadPosition: () => void } | null) | null;
  onDisconnected?: (() => void) | null;
  refreshSso?: (() => Promise<void> | void) | null;
  doc?: Document | null;
  probeDecoderSupportFn?: () => Promise<string[]>;
  WebSocketClass?: typeof WebSocket;
  WebRtcViewerClass?: typeof LuminaWebRtcViewer;
  setupDragDropFn?: typeof setupDragDrop;
  rememberHostFn?: typeof rememberHost;
  rememberRelayDeviceFn?: typeof rememberRelayDevice;
  readSessionCredentialFn?: typeof readSessionCredential;
  storage?: Pick<Storage, "setItem"> | null;
}
