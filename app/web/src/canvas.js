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

  redraw() {
    if (!this.bitmap || !this.frameWidth || !this.frameHeight) return;
    const { width, height } = this.canvas;
    const scale = Math.min(width / this.frameWidth, height / this.frameHeight);
    const drawW = this.frameWidth * scale;
    const drawH = this.frameHeight * scale;
    const offsetX = (width - drawW) / 2;
    const offsetY = (height - drawH) / 2;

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
    const scale = Math.min(rect.width / this.frameWidth, rect.height / this.frameHeight);
    const drawW = this.frameWidth * scale;
    const drawH = this.frameHeight * scale;
    const offsetX = (rect.width - drawW) / 2;
    const offsetY = (rect.height - drawH) / 2;
    const nx = (x - offsetX) / drawW;
    const ny = (y - offsetY) / drawH;
    if (nx < 0 || ny < 0 || nx > 1 || ny > 1) return null;
    return { x: nx, y: ny };
  }
}