/**
 * Coalesce bursty video packets — only the newest frame is decoded per turn.
 * @template T
 */
export class LatestVideoSlot {
  constructor() {
    this.generation = 0;
    /** @type {T | null} */
    this.packet = null;
    this.scheduled = false;
  }

  /**
   * @param {T} packet
   * @param {(latest: T) => void} onDrain
   */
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
