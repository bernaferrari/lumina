/** Coalesce bursty video packets — only the newest frame is decoded per turn. */
export class LatestVideoSlot {
  constructor() {
    this.packet = null;
    this.scheduled = false;
  }

  publish(packet, onDrain) {
    this.packet = packet;
    if (this.scheduled) return;
    this.scheduled = true;
    queueMicrotask(() => {
      this.scheduled = false;
      const latest = this.packet;
      this.packet = null;
      if (latest) onDrain(latest);
    });
  }

  clear() {
    this.packet = null;
    this.scheduled = false;
  }
}