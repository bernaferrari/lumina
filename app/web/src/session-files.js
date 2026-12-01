/**
 * File transfer helpers for the web viewer (extracted from app.js).
 *
 * @module web/session-files
 */

import {
  encodeControlFileStart,
  encodeControlFileChunk,
  encodeControlFileCancel,
  FILE_CHUNK_SIZE,
} from "./protocol.js";

export const DOWNLOAD_LIMITS = Object.freeze({
  fileBytes: 64 * 1024 * 1024,
  aggregateBytes: 128 * 1024 * 1024,
  active: 4,
  queuedWriteBytes: 16 * 1024 * 1024,
});

/**
 * Build the per-session file-transfer controller.
 *
 * The controller owns upload/download bookkeeping and feeds control frames to
 * the supplied transport sink. Incoming transfers (host → viewer
 * downloads) are buffered in memory and offered as a browser download on EOF.
 *
 * @param {{
 *   getEls: () => any,
 *   getSessionUi: () => any,
 *   captureTransport: () => { ownsEndpoint: () => boolean, isCurrent: () => boolean, send: (buffer: ArrayBuffer) => boolean, sendDrained: (buffer: ArrayBuffer, stillActive: () => boolean) => Promise<boolean> },
 *   setStatus: (text: string, tone?: string) => void,
 *   canUpload?: () => boolean,
 * }} deps Injected session dependencies.
 */
export function createSessionFiles({
  getEls,
  getSessionUi,
  captureTransport,
  setStatus,
  canUpload = () => true,
}) {
  let nextTransferId = 1;
  let generation = 0;
  let statusRevision = 0;
  /** @type {{ writer: any, owner: ReturnType<typeof captureTransport> } | null} */
  let preparedDestination = null;
  /** @type {Map<string, number>} */
  const retainedUrls = new Map();

  /** @param {any} writer */
  function abortWriter(writer) { void writer?.abort().catch(() => {}); }
  /** @param {string} transferId @param {string} [message] */
  function cancelIncoming(transferId, message) {
    const incoming = getSessionUi().incomingFiles.get(transferId);
    getSessionUi().incomingFiles.delete(transferId);
    abortWriter(incoming?.writer);
    (incoming?.owner || captureTransport?.())?.send?.(encodeControlFileCancel(transferId));
    if (message) updateFileStatus(message, true);
  }
  function cancelDownloads() {
    for (const id of [...getSessionUi().incomingFiles.keys()]) cancelIncoming(id);
    abortWriter(preparedDestination?.writer);
    preparedDestination = null;
    updateFileStatus("Downloads cancelled.", true);
  }
  /** @param {((options?: any) => Promise<FileSystemFileHandle>) | undefined} [pickFile] */
  async function prepareDownloadDestination(pickFile = window.showSaveFilePicker?.bind(window)) {
    if (!pickFile) return false;
    const owner = captureTransport();
    const startedGeneration = generation;
    if (!owner.isCurrent()) { setStatus("Connect before choosing a download destination", "error"); return false; }
    try {
      const handle = await pickFile({ suggestedName: "remote-download" });
      const writer = await handle.createWritable();
      if (generation !== startedGeneration || !owner.isCurrent()) { abortWriter(writer); return false; }
      abortWriter(preparedDestination?.writer);
      preparedDestination = { writer, owner };
      updateFileStatus("Destination ready for the next download. Files will be written directly to disk.");
      return true;
    } catch (error) {
      if (!(error instanceof Error && error.name === "AbortError") && generation === startedGeneration) updateFileStatus("Couldn’t open the download destination. Choose another location.", true);
      return false;
    }
  }

  /**
   * Show or clear the file-status line (hidden when `text` is empty).
   *
   * @param {string} text Status text (empty hides the element).
   * @param {boolean} [announce]
   * @returns {void}
   */
  function updateFileStatus(text, announce = false) {
    statusRevision += 1;
    const els = getEls();
    if (!els.fileStatus) return;
    els.fileStatus.hidden = !text;
    els.fileStatus.textContent = text;
    if (els.fileAnnouncement && (announce || !text)) els.fileAnnouncement.textContent = text;
    if (els.btnCancelDownloads) els.btnCancelDownloads.hidden = !getSessionUi().incomingFiles.size && !preparedDestination;
  }

  /**
   * Drop all in-flight upload/download bookkeeping and clear the status line.
   * Called on disconnect/reconnect.
   *
   * @returns {void}
   */
  function clearFileTransfers() {
    generation += 1;
    const sessionUi = getSessionUi();
    sessionUi.fileTransfers.clear();
    for (const incoming of sessionUi.incomingFiles.values()) abortWriter(incoming.writer);
    sessionUi.incomingFiles.clear();
    abortWriter(preparedDestination?.writer);
    preparedDestination = null;
    for (const url of retainedUrls.keys()) URL.revokeObjectURL(url);
    retainedUrls.clear();
    updateFileStatus("");
  }

  function clearStatusLater() {
    const revision = statusRevision;
    window.setTimeout(() => {
      if (statusRevision === revision) updateFileStatus("");
    }, 4000);
  }

  /**
   * Register the start of a transfer (UPLOAD or DOWNLOAD) and seed its
   * bookkeeping entry + status line. DOWNLOAD entries buffer incoming chunks;
   * UPLOAD entries track acknowledged bytes.
   *
   * @param {{ transfer_id?: string, direction?: string, file_name?: string, total_bytes?: number }} start Start descriptor.
   * @returns {void}
   */
  function handleFileStart(start) {
    const sessionUi = getSessionUi();
    const transferId = start.transfer_id;
    if (!transferId) return;
    if (String(start.direction).toUpperCase() === "DOWNLOAD") {
      const totalBytes = Number(start.total_bytes ?? 0);
      if (!Number.isSafeInteger(totalBytes) || totalBytes < 0) {
        cancelIncoming(transferId, "Couldn’t receive file. Its size is invalid.");
        return;
      }
      if (sessionUi.incomingFiles.has(transferId)) {
        cancelIncoming(transferId, "Couldn’t receive file. The transfer identifier is already active.");
        return;
      }
      const reserved = preparedDestination;
      const destination = reserved?.owner.isCurrent() ? reserved : null;
      const bufferedTotal = [...sessionUi.incomingFiles.values()].reduce((sum, incoming) => sum + (incoming.writer ? 0 : incoming.totalBytes), 0)
        + [...retainedUrls.values()].reduce((sum, bytes) => sum + bytes, 0);
      if (sessionUi.incomingFiles.size >= DOWNLOAD_LIMITS.active
        || (!destination && (totalBytes > DOWNLOAD_LIMITS.fileBytes || bufferedTotal + totalBytes > DOWNLOAD_LIMITS.aggregateBytes))) {
        cancelIncoming(transferId, "Download exceeds this browser’s memory limit (64 MiB per file, 128 MiB total, 4 active). Choose Save next download to write directly to disk, or use the native app.");
        return;
      }
      if (reserved && !destination) abortWriter(reserved.writer);
      preparedDestination = null;
      sessionUi.incomingFiles.set(transferId, {
        owner: destination?.owner || captureTransport?.(),
        writer: destination?.writer,
        writeQueue: Promise.resolve(),
        queuedBytes: 0,
        ending: false,
        fileName: start.file_name || "download.bin",
        totalBytes,
        chunks: new Map(),
        received: 0,
        written: 0,
      });
      updateFileStatus(`Receiving ${start.file_name ?? "file"}…`);
      return;
    }
    sessionUi.fileTransfers.set(transferId, {
      fileName: start.file_name || "upload.bin",
      totalBytes: Number(start.total_bytes ?? 0),
      sent: 0,
    });
    updateFileStatus(`Sending ${start.file_name ?? "file"}…`);
  }

  /**
   * Assemble a completed incoming download into a Blob and trigger a browser
   * download, then clear its bookkeeping and briefly show a "Saved" status.
   *
   * @param {string} transferId       Transfer identifier.
   * @param {{ fileName: string, chunks: Map<number, Uint8Array<ArrayBuffer>> }} incoming Incoming bookkeeping.
   * @returns {void}
   */
  function finishIncomingDownload(transferId, incoming) {
    const sessionUi = getSessionUi();
    const parts = Array.from(incoming.chunks.entries()).sort((a, b) => a[0] - b[0]);
    const blob = new Blob(parts.map(([, data]) => data));
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = incoming.fileName;
    anchor.click();
    retainedUrls.set(url, blob.size);
    window.setTimeout(() => { URL.revokeObjectURL(url); retainedUrls.delete(url); }, 60_000);
    sessionUi.incomingFiles.delete(transferId);
    updateFileStatus(`Download started: ${incoming.fileName}. Check your browser downloads.`, true);
    clearStatusLater();
  }

  /**
   * Buffer an incoming file chunk, update progress, and finalise the download
   * when the `eof` flag is set. Accepts raw `data` bytes or `data_b64` base64.
   *
   * @param {{ transfer_id?: string, offset?: number, eof?: boolean, data?: Uint8Array, data_b64?: string }} chunk Chunk descriptor.
   * @returns {void}
   */
  function handleFileChunk(chunk) {
    const sessionUi = getSessionUi();
    const transferId = chunk.transfer_id;
    if (!transferId) return;

    const incoming = sessionUi.incomingFiles.get(transferId);
    if (!incoming) return;
    const fail = () => {
      cancelIncoming(transferId, `Couldn’t receive ${incoming.fileName}. Try sending it again.`);
    };

    let data = chunk.data;
    if (typeof chunk.data_b64 === "string") {
      try {
        const binary = atob(chunk.data_b64);
        data = Uint8Array.from(binary, char => char.charCodeAt(0));
      } catch {
        fail();
        return;
      }
    }

    const offset = Number(chunk.offset ?? 0);
    // Both control transports are ordered. Never concatenate a gap, overlap,
    // or truncated EOF into a seemingly successful but corrupt download.
    if (incoming.ending || !(data instanceof Uint8Array) || !Number.isSafeInteger(offset)
      || offset !== incoming.received
      || data.length > incoming.totalBytes - incoming.received
      || (chunk.eof && offset + data.length !== incoming.totalBytes)) {
      fail();
      return;
    }
    if (incoming.writer) {
      if (incoming.queuedBytes + data.length > DOWNLOAD_LIMITS.queuedWriteBytes) {
        cancelIncoming(transferId, `Couldn’t receive ${incoming.fileName}: the disk could not keep up. Try again or use the native app.`);
        return;
      }
      incoming.queuedBytes += data.length;
      incoming.ending = Boolean(chunk.eof);
      const id = transferId;
      function keepWriting() {
        if (getSessionUi().incomingFiles.get(id) !== incoming) return false;
        if (incoming.owner.ownsEndpoint()) return true;
        cancelIncoming(id);
        return false;
      }
      incoming.writeQueue = incoming.writeQueue.then(async () => {
        if (!keepWriting()) return;
        if (data.length) await incoming.writer.write(data);
        incoming.queuedBytes -= data.length;
        incoming.written += data.length;
        if (!keepWriting()) return;
        if (chunk.eof) {
          if (incoming.written !== incoming.totalBytes) throw new Error("Download is incomplete");
          await incoming.writer.close();
          if (!keepWriting()) return;
          getSessionUi().incomingFiles.delete(transferId);
          updateFileStatus(`Saved ${incoming.fileName} to your chosen destination.`, true);
          clearStatusLater();
        }
      }).catch(() => {
        if (keepWriting()) cancelIncoming(transferId, `Couldn’t save ${incoming.fileName}. Check the destination and available disk space.`);
      });
    } else if (data.length > 0) incoming.chunks.set(offset, data);
    incoming.received += data.length;
    const pct = incoming.totalBytes
      ? Math.round((incoming.received / incoming.totalBytes) * 100)
      : 0;
    updateFileStatus(`Receiving ${incoming.fileName} · ${pct}%`);
    if (chunk.eof && !incoming.writer) finishIncomingDownload(transferId, incoming);
  }

  /**
   * Apply receiver status. An accepted/progress response is not completion,
   * including the zero-byte case where every response has the same byte count.
   *
   * @param {{ transfer_id?: string, bytes_received?: number, total_bytes?: number, state?: string, error?: string }} ack Ack descriptor.
   * @returns {void}
   */
  function handleFileAck(ack) {
    const sessionUi = getSessionUi();
    const incoming = sessionUi.incomingFiles.get(ack.transfer_id);
    if (incoming && (ack.state === "failed" || ack.state === "cancelled")) {
      sessionUi.incomingFiles.delete(ack.transfer_id);
      abortWriter(incoming.writer);
      updateFileStatus(ack.state === "cancelled" ? `Cancelled ${incoming.fileName}` : `Couldn’t receive ${incoming.fileName}`, true);
      return;
    }
    const transfer = sessionUi.fileTransfers.get(ack.transfer_id);
    if (!transfer) return;
    const received = Number(ack.bytes_received ?? transfer.sent);
    if (!Number.isSafeInteger(received) || received < transfer.sent || received > transfer.totalBytes) return;
    if (ack.total_bytes !== undefined && Number(ack.total_bytes) !== transfer.totalBytes) return;
    transfer.sent = received;
    if (ack.state === "failed" || ack.state === "cancelled") {
      sessionUi.fileTransfers.delete(ack.transfer_id);
      updateFileStatus(ack.state === "cancelled" ? `Cancelled ${transfer.fileName}` : `Couldn’t send ${transfer.fileName}`, true);
      return;
    }
    const pct = transfer.totalBytes
      ? Math.round((transfer.sent / transfer.totalBytes) * 100)
      : 0;
    updateFileStatus(`Sending ${transfer.fileName} · ${pct}%`);
    const completed = ack.state === "completed" && transfer.sent === transfer.totalBytes;
    // Older hosts report only bytes. A nonempty upload can use that legacy
    // confirmation after EOF, but zero bytes alone cannot prove completion.
    const legacyCompleted = ack.state === undefined && transfer.totalBytes > 0
      && transfer.eofSent && transfer.sent === transfer.totalBytes;
    if (completed || legacyCompleted) {
      sessionUi.fileTransfers.delete(ack.transfer_id);
      updateFileStatus(`Sent ${transfer.fileName}`, true);
      clearStatusLater();
    }
  }

  function captureUploadOwner() {
    const owner = captureTransport();
    const startedGeneration = generation;
    const ownsTransfer = () => generation === startedGeneration && owner.ownsEndpoint();
    const isCurrent = () => canUpload() && ownsTransfer() && owner.isCurrent();
    return { owner, ownsTransfer, isCurrent };
  }

  function captureFileSelection() {
    const selection = captureUploadOwner();
    if (!selection.isCurrent()) return null;
    /** @param {File} file */
    return async (file) => {
      if (selection.ownsTransfer()) await uploadFile(file, selection);
    };
  }

  /**
   * Upload a selected `File` over the active session, chunked at
   * {@link FILE_CHUNK_SIZE}. No-op when there is no connected transport; sets
   * an error status and aborts if any chunk cannot be sent. Reads one bounded
   * slice at a time; each frame waits for transport backpressure before the
   * next slice is read, keeping both file memory and queued sends bounded.
   *
   * @param {File} file The file to upload.
   * @returns {Promise<void>}
   */
  async function uploadSelectedFile(file) {
    if (!file) return;
    await uploadFile(file, captureUploadOwner());
  }

  /**
   * A multi-file gesture belongs to the computer selected at the time of the
   * gesture. Never let its remaining files acquire a replacement session.
   * @param {Iterable<File>} files
   */
  async function uploadSelectedFiles(files) {
    const batch = captureUploadOwner();
    if (!batch.isCurrent()) {
      setStatus("Connect to a host before sending files", "error");
      return;
    }
    for (const file of files) {
      if (!batch.isCurrent()) return;
      await uploadFile(file, batch);
    }
  }

  /**
   * @param {File} file
   * @param {ReturnType<typeof captureUploadOwner>} uploadOwner
   */
  async function uploadFile(file, { owner, ownsTransfer, isCurrent }) {
    if (!file) return;
    if (!isCurrent()) {
      setStatus("Connect to a host before sending files", "error");
      return;
    }

    const transferId = `xfer_${nextTransferId}`;
    nextTransferId += 1;
    const size = file.size;
    /** @param {number} offset */
    const readChunk = async (offset) => {
      const end = Math.min(offset + FILE_CHUNK_SIZE, size);
      const bytes = new Uint8Array(await file.slice(offset, end).arrayBuffer());
      if (bytes.length !== end - offset) throw new Error("File changed while reading");
      return bytes;
    };
    let chunk;
    try {
      if (!Number.isSafeInteger(size) || size < 0) throw new Error("Invalid file size");
      chunk = await readChunk(0);
    } catch {
      if (isCurrent()) setStatus("Could not read the selected file", "error");
      return;
    }
    if (!isCurrent()) {
      if (ownsTransfer()) updateFileStatus("Connection interrupted. Choose the file again to retry.", true);
      return;
    }
    const start = {
      transfer_id: transferId,
      file_name: file.name,
      total_bytes: size,
      direction: "UPLOAD",
    };

    handleFileStart(start);
    const transfer = getSessionUi().fileTransfers.get(transferId);
    const isActive = () => ownsTransfer() && getSessionUi().fileTransfers.get(transferId) === transfer;
    if (!(await owner.sendDrained(encodeControlFileStart(start), isActive))) {
      if (isActive()) {
        getSessionUi().fileTransfers.delete(transferId);
        updateFileStatus(`Couldn’t send ${file.name}`, true);
        setStatus("Could not start file transfer", "error");
      }
      return;
    }
    let offset = 0;
    do {
      if (!isActive()) return;
      const end = offset + chunk.length;
      const eof = end >= size;
      transfer.eofSent = eof;
      if (!(await owner.sendDrained(encodeControlFileChunk(transferId, offset, chunk, eof), isActive))) {
        if (isActive()) {
          owner.send(encodeControlFileCancel(transferId));
          getSessionUi().fileTransfers.delete(transferId);
          updateFileStatus(`Couldn’t send ${file.name}`, true);
          setStatus("File transfer interrupted", "error");
        }
        return;
      }
      offset = end;
      if (offset < size && isActive()) {
        try {
          chunk = await readChunk(offset);
        } catch {
          if (isActive()) {
            owner.send(encodeControlFileCancel(transferId));
            getSessionUi().fileTransfers.delete(transferId);
            updateFileStatus(`Couldn’t send ${file.name}`, true);
            setStatus("Could not read the selected file", "error");
          }
          return;
        }
      }
    } while (offset < size);
  }

  return {
    prepareDownloadDestination,
    cancelDownloads,
    updateFileStatus,
    clearFileTransfers,
    handleFileStart,
    handleFileChunk,
    handleFileAck,
    finishIncomingDownload,
    captureFileSelection,
    canUpload,
    uploadSelectedFile,
    uploadSelectedFiles,
  };
}

const dragDropBound = new WeakSet();

/**
 * Wire HTML drag-and-drop onto the session canvas. Dragging files over the
 * canvas highlights the drop zone; dropping uploads each file through the
 * existing session upload path (`sessionFiles.uploadSelectedFiles`).
 *
 * Idempotent — safe to call on every connect; binds at most once per element.
 *
 * @param {HTMLElement} canvasEl the stream canvas that should accept drops.
 * @param {{ canUpload?: () => boolean, uploadSelectedFiles: (files: Iterable<File>) => Promise<void> }} sessionFiles The session-files controller.
 * @returns {void}
 */
export function setupDragDrop(canvasEl, sessionFiles) {
  if (!canvasEl || dragDropBound.has(canvasEl)) return;
  dragDropBound.add(canvasEl);

  const dropZone = canvasEl.closest(".canvas-wrap") || canvasEl;
  // dragenter/leave fire for every child element, so count nesting depth to
  // keep the highlight stable while the pointer moves across the canvas.
  let dragDepth = 0;

  const activate = () => {
    dragDepth += 1;
    dropZone.classList.add("drop-active");
  };

  const deactivate = () => {
    dragDepth = Math.max(0, dragDepth - 1);
    if (dragDepth === 0) dropZone.classList.remove("drop-active");
  };

  canvasEl.addEventListener("dragenter", (event) => {
    if (!dragHasFiles(event)) return;
    event.preventDefault();
    if (sessionFiles.canUpload?.() !== false) activate();
  });

  canvasEl.addEventListener("dragover", (event) => {
    if (!dragHasFiles(event)) return;
    // preventDefault is required to permit a subsequent drop.
    event.preventDefault();
    if (event.dataTransfer) event.dataTransfer.dropEffect = sessionFiles.canUpload?.() === false ? "none" : "copy";
  });

  canvasEl.addEventListener("dragleave", () => {
    if (dragDepth > 0) deactivate();
  });

  canvasEl.addEventListener("drop", async (event) => {
    // Always swallow the drop so the browser never navigates to the file.
    event.preventDefault();
    dragDepth = 0;
    dropZone.classList.remove("drop-active");
    if (sessionFiles.canUpload?.() === false) return;
    const files = extractDroppedFiles(event.dataTransfer);
    await sessionFiles.uploadSelectedFiles(files);
  });
}

/**
 * True when the in-flight drag is carrying files (vs. text/links).
 *
 * @param {DragEvent} event Drag event.
 * @returns {boolean}
 */
function dragHasFiles(event) {
  const types = event.dataTransfer?.types;
  if (!types) return false;
  for (const type of types) {
    if (type === "Files") return true;
  }
  return false;
}

/**
 * Collect every `File` from a drop's `DataTransfer` (items API, then files list).
 *
 * @param {DataTransfer | null} dataTransfer Drop data transfer.
 * @returns {File[]}
 */
function extractDroppedFiles(dataTransfer) {
  if (!dataTransfer) return [];
  if (dataTransfer.items && dataTransfer.items.length) {
    const files = [];
    for (const item of dataTransfer.items) {
      if (item.kind === "file") {
        const file = item.getAsFile();
        if (file) files.push(file);
      }
    }
    if (files.length) return files;
  }
  return dataTransfer.files ? Array.from(dataTransfer.files) : [];
}
