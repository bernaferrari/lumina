/**
 * File transfer helpers for the web viewer (extracted from app.js).
 */

import {
  encodeControlFileStart,
  encodeControlFileChunk,
  FILE_CHUNK_SIZE,
} from "./protocol.js";

/**
 * @param {{
 *   getEls: () => object,
 *   getState: () => object,
 *   getSessionUi: () => object,
 *   sendControlFrame: (buffer: ArrayBuffer) => boolean,
 *   setStatus: (text: string, tone?: string) => void,
 * }} deps
 */
export function createSessionFiles({
  getEls,
  getState,
  getSessionUi,
  sendControlFrame,
  setStatus,
}) {
  let nextTransferId = 1;

  function updateFileStatus(text) {
    const els = getEls();
    if (!els.fileStatus) return;
    els.fileStatus.hidden = !text;
    els.fileStatus.textContent = text;
  }

  function clearFileTransfers() {
    const sessionUi = getSessionUi();
    sessionUi.fileTransfers.clear();
    sessionUi.incomingFiles.clear();
    updateFileStatus("");
  }

  function handleFileStart(start) {
    const sessionUi = getSessionUi();
    const transferId = start.transfer_id;
    if (!transferId) return;
    if (String(start.direction).toUpperCase() === "DOWNLOAD") {
      sessionUi.incomingFiles.set(transferId, {
        fileName: start.file_name || "download.bin",
        totalBytes: Number(start.total_bytes ?? 0),
        chunks: new Map(),
        received: 0,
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

  function finishIncomingDownload(transferId, incoming) {
    const sessionUi = getSessionUi();
    const parts = Array.from(incoming.chunks.entries()).sort((a, b) => a[0] - b[0]);
    const blob = new Blob(parts.map(([, data]) => data));
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = incoming.fileName;
    anchor.click();
    URL.revokeObjectURL(url);
    sessionUi.incomingFiles.delete(transferId);
    updateFileStatus(`Saved ${incoming.fileName}`);
    window.setTimeout(() => updateFileStatus(""), 4000);
  }

  function handleFileChunk(chunk) {
    const sessionUi = getSessionUi();
    const transferId = chunk.transfer_id;
    if (!transferId) return;

    if (chunk.data_b64) {
      const binary = atob(chunk.data_b64);
      const bytes = new Uint8Array(binary.length);
      for (let i = 0; i < binary.length; i += 1) {
        bytes[i] = binary.charCodeAt(i);
      }
      chunk.data = bytes;
    }

    const incoming = sessionUi.incomingFiles.get(transferId);
    if (incoming && chunk.data) {
      incoming.chunks.set(Number(chunk.offset ?? 0), chunk.data);
      incoming.received = Array.from(incoming.chunks.values()).reduce((sum, part) => sum + part.length, 0);
      const pct = incoming.totalBytes
        ? Math.round((incoming.received / incoming.totalBytes) * 100)
        : 0;
      updateFileStatus(`Receiving ${incoming.fileName} · ${pct}%`);
      if (chunk.eof) {
        finishIncomingDownload(transferId, incoming);
      }
    }
  }

  function handleFileAck(ack) {
    const sessionUi = getSessionUi();
    const transfer = sessionUi.fileTransfers.get(ack.transfer_id);
    if (!transfer) return;
    transfer.sent = Number(ack.bytes_received ?? transfer.sent);
    const pct = transfer.totalBytes
      ? Math.round((transfer.sent / transfer.totalBytes) * 100)
      : 0;
    updateFileStatus(`Sending ${transfer.fileName} · ${pct}%`);
    if (transfer.sent >= transfer.totalBytes) {
      sessionUi.fileTransfers.delete(ack.transfer_id);
      updateFileStatus(`Sent ${transfer.fileName}`);
      window.setTimeout(() => updateFileStatus(""), 4000);
    }
  }

  async function uploadSelectedFile(file) {
    if (!file) return;
    const state = getState();
    const canTransfer =
      (state.transport === "relay" && state.webrtc) ||
      (state.transport === "gateway" && state.socket?.readyState === WebSocket.OPEN);
    if (!canTransfer) {
      setStatus("Connect to a host before sending files", "error");
      return;
    }

    const transferId = `xfer_${nextTransferId}`;
    nextTransferId += 1;
    const buffer = await file.arrayBuffer();
    const bytes = new Uint8Array(buffer);
    const start = {
      transfer_id: transferId,
      file_name: file.name,
      total_bytes: bytes.length,
      direction: "UPLOAD",
    };

    if (!sendControlFrame(encodeControlFileStart(start))) {
      setStatus("Could not start file transfer", "error");
      return;
    }

    handleFileStart(start);
    let offset = 0;
    while (offset < bytes.length) {
      const end = Math.min(offset + FILE_CHUNK_SIZE, bytes.length);
      const chunk = bytes.slice(offset, end);
      const eof = end >= bytes.length;
      if (!sendControlFrame(encodeControlFileChunk(transferId, offset, chunk, eof))) {
        setStatus("File transfer interrupted", "error");
        return;
      }
      offset = end;
    }
  }

  return {
    updateFileStatus,
    clearFileTransfers,
    handleFileStart,
    handleFileChunk,
    handleFileAck,
    finishIncomingDownload,
    uploadSelectedFile,
  };
}
