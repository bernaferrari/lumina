export class StreamCanvas {
  /**
   * @param {HTMLCanvasElement} canvas
   * @param {{ smoothScaling?: boolean }} [opts]
   */
  constructor(canvas, { smoothScaling = true } = {}) {
    /** @type {HTMLCanvasElement & { requestVideoFrameCallback?: (cb: () => void) => number, cancelVideoFrameCallback?: (id: number) => void }} */
    this.canvas = canvas;
    this.ctx = /** @type {CanvasRenderingContext2D} */ (canvas.getContext("2d", { alpha: false, desynchronized: true }));
    this.smoothScaling = smoothScaling;
    this.frameWidth = 0;
    this.frameHeight = 0;
    /** @type {VideoFrame | null} */
    this.bitmap = null;
    /** @type {VideoFrame | null} */
    this.pendingFrame = null;
    this.rafId = 0;
    this.zoom = 1;
    this.panX = 0;
    this.panY = 0;
    this.framesPresented = 0;
    this.bitmapPresented = false;
    this.hasPresentedFrame = false;
    /** @type {((first: boolean) => void) | null} */
    this.onPresented = null;
    /** @type {number | null} */
    this.presentedFrameUs = null;
    /** @type {DOMRect | null} */
    this.viewport = null;
    if (typeof ResizeObserver === "function") {
      this.resizeObserver = new ResizeObserver(() => this.resizeToDisplay());
      this.resizeObserver.observe(canvas);
    }
  }

  /** @param {boolean} enabled */
  setSmoothScaling(enabled) {
    this.smoothScaling = enabled;
    this.redraw();
  }

  resizeToDisplay(redraw = true) {
    const rect = this.canvas.getBoundingClientRect();
    this.viewport = rect;
    const dpr = window.devicePixelRatio || 1;
    const width = Math.max(1, Math.floor(rect.width * dpr));
    const height = Math.max(1, Math.floor(rect.height * dpr));
    if (this.canvas.width !== width || this.canvas.height !== height) {
      this.presentedFrameUs = null;
      this.canvas.width = width;
      this.canvas.height = height;
      if (redraw) this.redraw();
    }
  }

  /** @param {VideoFrame} videoFrame */
  present(videoFrame) {
    if (this.pendingFrame && this.pendingFrame !== videoFrame) {
      this.pendingFrame.close?.();
    }
    this.pendingFrame = videoFrame;
    if (this.rafId) return;

    if (typeof this.canvas.requestVideoFrameCallback === "function") {
      this.rafId = this.canvas.requestVideoFrameCallback(() => {
        this.rafId = 0;
        this.drawPendingFrame();
      });
      return;
    }

    this.rafId = requestAnimationFrame(() => {
      this.rafId = 0;
      this.drawPendingFrame();
    });
  }

  drawPendingFrame() {
    const videoFrame = this.pendingFrame;
    if (!videoFrame) return;
    this.pendingFrame = null;

    if (this.bitmap) {
      try {
        this.bitmap.close?.();
      } catch {
        // already closed
      }
    }
    this.bitmap = videoFrame;
    this.bitmapPresented = false;
    this.presentedFrameUs = null;
    this.frameWidth = videoFrame.displayWidth;
    this.frameHeight = videoFrame.displayHeight;
    if (!this.viewport || !this.resizeObserver) this.resizeToDisplay(false);
    this.redraw();
  }
  dispose() {
    this.hasPresentedFrame = false;
    this.presentedFrameUs = null;
    // Reset the backing bitmap as well as retiring frame references.
    this.canvas.width = this.canvas.width;
    this.canvas.classList?.remove("zoomed");
    this.zoom = 1; this.panX = this.panY = 0;
    this.frameWidth = 0;
    this.frameHeight = 0;
    if (this.rafId) {
      if (typeof this.canvas.cancelVideoFrameCallback === "function") {
        try {
          this.canvas.cancelVideoFrameCallback(this.rafId);
        } catch {
          // handle id was from requestAnimationFrame; ignored below
        }
      }
      try {
        cancelAnimationFrame(this.rafId);
      } catch {
        // handle id was from requestVideoFrameCallback; already cancelled above
      }
      this.rafId = 0;
    }
    if (this.pendingFrame) {
      try {
        this.pendingFrame.close?.();
      } catch {
        // already closed
      }
      this.pendingFrame = null;
    }
    if (this.bitmap) {
      try {
        this.bitmap.close?.();
      } catch {
        // already closed
      }
      this.bitmap = null;
    }
  }

  resetViewport() {
    this.canvas.classList?.remove("zoomed");
    this.zoom = 1; this.panX = this.panY = 0;
    this.redraw();
  }

  /**
   * @param {number} clientX
   * @param {number} clientY
   * @param {number} factor
   * @param {number} [dx]
   * @param {number} [dy]
   */
  zoomAt(clientX, clientY, factor, dx = 0, dy = 0) {
    if (!Number.isFinite(factor) || factor <= 0) return;
    const rect = this.canvas.getBoundingClientRect();
    if (!this.frameWidth || !this.frameHeight || !rect.width || !rect.height) return;
    const previous = this.zoom;
    this.zoom = Math.min(4, Math.max(1, this.zoom * factor));
    if (this.zoom !== previous) this.canvas.classList?.toggle("zoomed", this.zoom > 1);
    const ratio = this.zoom / previous;
    const x = clientX - rect.left - rect.width / 2;
    const y = clientY - rect.top - rect.height / 2;
    this.panX = x - (x - dx - this.panX) * ratio;
    this.panY = y - (y - dy - this.panY) * ratio;
    this.layout(rect.width, rect.height);
    this.redraw();
  }

  /**
   * @param {number} width
   * @param {number} height
   * @param {DOMRect} [rect]
   */
  layout(width, height, rect = this.canvas.getBoundingClientRect()) {
    const scale = Math.min(rect.width / this.frameWidth, rect.height / this.frameHeight) * this.zoom;
    const drawW = this.frameWidth * scale, drawH = this.frameHeight * scale;
    const maxX = Math.max(0, (drawW - rect.width) / 2), maxY = Math.max(0, (drawH - rect.height) / 2);
    this.panX = Math.min(maxX, Math.max(-maxX, this.panX));
    this.panY = Math.min(maxY, Math.max(-maxY, this.panY));
    return {
      drawW: drawW * width / rect.width,
      drawH: drawH * height / rect.height,
      offsetX: ((rect.width - drawW) / 2 + this.panX) * width / rect.width,
      offsetY: ((rect.height - drawH) / 2 + this.panY) * height / rect.height,
    };
  }

  redraw() {
    if (!this.bitmap || !this.frameWidth || !this.frameHeight) return;
    const { width, height } = this.canvas;
    const { drawW, drawH, offsetX, offsetY } = this.layout(width, height, this.viewport ?? undefined);
    if (width <= 0 || height <= 0 || !Number.isFinite(drawW + drawH) || drawW <= 0 || drawH <= 0) return;

    this.ctx.fillStyle = "#05070a";
    const left = Math.max(0, Math.ceil(offsetX));
    const top = Math.max(0, Math.ceil(offsetY));
    const right = Math.min(width, Math.floor(offsetX + drawW));
    const bottom = Math.min(height, Math.floor(offsetY + drawH));
    if (top > 0) this.ctx.fillRect(0, 0, width, top);
    if (bottom < height) this.ctx.fillRect(0, bottom, width, height - bottom);
    if (left > 0) this.ctx.fillRect(0, top, left, bottom - top);
    if (right < width) this.ctx.fillRect(right, top, width - right, bottom - top);
    this.ctx.imageSmoothingEnabled = this.smoothScaling;
    this.ctx.imageSmoothingQuality = this.smoothScaling ? "high" : "low";
    this.ctx.drawImage(this.bitmap, offsetX, offsetY, drawW, drawH);
    this.presentedFrameUs = this.bitmap.timestamp;
    if (!this.bitmapPresented) {
      this.bitmapPresented = true;
      this.framesPresented++;
      const first = !this.hasPresentedFrame;
      this.hasPresentedFrame = true;
      this.onPresented?.(first);
    }
    return true;
  }

  /**
   * @param {number} clientX
   * @param {number} clientY
   */
  mapEvent(clientX, clientY) {
    const normalized = this.mapEventNormalized(clientX, clientY);
    if (!normalized) return null;
    return {
      x: Math.min(this.frameWidth - 1, Math.floor(normalized.x * this.frameWidth)),
      y: Math.min(this.frameHeight - 1, Math.floor(normalized.y * this.frameHeight)),
    };
  }

  /**
   * @param {number} clientX
   * @param {number} clientY
   */
  mapEventNormalized(clientX, clientY) {
    if (!this.frameWidth || !this.frameHeight) return null;
    const rect = this.canvas.getBoundingClientRect();
    if (![clientX, clientY, rect.left, rect.top, rect.width, rect.height].every(Number.isFinite)
      || rect.width <= 0 || rect.height <= 0) return null;
    const x = clientX - rect.left;
    const y = clientY - rect.top;
    const { drawW, drawH, offsetX, offsetY } = this.layout(rect.width, rect.height);
    const nx = (x - offsetX) / drawW;
    const ny = (y - offsetY) / drawH;
    if (nx < 0 || ny < 0 || nx > 1 || ny > 1) return null;
    return { x: nx, y: ny };
  }
}
