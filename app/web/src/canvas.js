export class StreamCanvas {
  constructor(canvas, { smoothScaling = true } = {}) {
    this.canvas = canvas;
    this.ctx = canvas.getContext("2d", { alpha: false, desynchronized: true });
    this.smoothScaling = smoothScaling;
    this.frameWidth = 0;
    this.frameHeight = 0;
    this.bitmap = null;
    this.pendingFrame = null;
    this.rafId = 0;
    this.zoom = 1;
    this.panX = 0;
    this.panY = 0;
  }

  setSmoothScaling(enabled) {
    this.smoothScaling = enabled;
    this.redraw();
  }

  resizeToDisplay() {
    const rect = this.canvas.getBoundingClientRect();
    const dpr = window.devicePixelRatio || 1;
    const width = Math.max(1, Math.floor(rect.width * dpr));
    const height = Math.max(1, Math.floor(rect.height * dpr));
    if (this.canvas.width !== width || this.canvas.height !== height) {
      this.canvas.width = width;
      this.canvas.height = height;
      this.redraw();
    }
  }

  present(videoFrame) {
    if (this.pendingFrame && this.pendingFrame !== videoFrame) {
      this.pendingFrame.close?.();
    }
    this.pendingFrame = videoFrame;
    if (this.rafId) return;

    if ("requestVideoFrameCallback" in this.canvas) {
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
      this.bitmap.close();
    }
    this.bitmap = videoFrame;
    this.frameWidth = videoFrame.displayWidth;
    this.frameHeight = videoFrame.displayHeight;
    this.resizeToDisplay();
    this.redraw();
  }
  dispose() {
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
    this.zoom = 1; this.panX = this.panY = 0;
    this.redraw();
  }

  zoomAt(clientX, clientY, factor, dx = 0, dy = 0) {
    if (!Number.isFinite(factor) || factor <= 0) return;
    const rect = this.canvas.getBoundingClientRect();
    const previous = this.zoom;
    this.zoom = Math.min(4, Math.max(1, this.zoom * factor));
    const ratio = this.zoom / previous;
    const x = clientX - rect.left - rect.width / 2;
    const y = clientY - rect.top - rect.height / 2;
    this.panX = x - (x - this.panX) * ratio + dx;
    this.panY = y - (y - this.panY) * ratio + dy;
    this.layout(rect.width, rect.height);
    this.redraw();
  }

  layout(width, height) {
    const rect = this.canvas.getBoundingClientRect();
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
    const { drawW, drawH, offsetX, offsetY } = this.layout(width, height);

    this.ctx.fillStyle = "#05070a";
    this.ctx.fillRect(0, 0, width, height);
    this.ctx.imageSmoothingEnabled = this.smoothScaling;
    this.ctx.imageSmoothingQuality = this.smoothScaling ? "high" : "low";
    this.ctx.drawImage(this.bitmap, offsetX, offsetY, drawW, drawH);
  }

  mapEvent(clientX, clientY) {
    const normalized = this.mapEventNormalized(clientX, clientY);
    if (!normalized) return null;
    return {
      x: Math.min(this.frameWidth - 1, Math.floor(normalized.x * this.frameWidth)),
      y: Math.min(this.frameHeight - 1, Math.floor(normalized.y * this.frameHeight)),
    };
  }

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