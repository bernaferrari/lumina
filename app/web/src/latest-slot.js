/** Coalesce bursty video packets — only the newest frame is decoded per turn. */
export class LatestVideoSlot {
  constructor() {
    this.generation = 0;
    this.packet = null;
    this.scheduled = false;
  }

  publish(packet, onDrain) {
    this.packet = packet;
    if (this.scheduled) return;
    this.scheduled = true;
    const generation = this.generation;
    queueMicrotask(() => {
      if (generation !== this.generation) return;
      this.scheduled = false;
      const latest = this.packet;
      this.packet = null;
      if (latest) onDrain(latest);
    });
  }

  clear() {
    this.generation += 1;
    this.packet = null;
    this.scheduled = false;
  }
}