/** Received clipboard is kept in memory for an explicit, permission-bearing copy. */
export function createRemoteClipboard({ write, changed }) {
  let content = null;
  let revision = 0;
  async function copy() {
    if (!content) return false;
    const expected = revision;
    try {
      await write(content);
      if (expected === revision) changed(content, "Copied from remote to this device.");
      return true;
    } catch {
      if (expected === revision) changed(content, "Remote clipboard is available. Choose Copy to this device to allow clipboard access.");
      return false;
    }
  }
  return {
    receive(value) {
      revision += 1;
      content = value;
      changed(content, "Received from remote.");
      return copy();
    },
    copy,
    clear() { revision += 1; content = null; changed(null, ""); },
  };
}
