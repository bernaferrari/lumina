/**
 * A one-time code prompt whose value and listeners live only while it is open.
 * @param {{
 *   dialog: HTMLDialogElement | null,
 *   form: HTMLFormElement | null,
 *   input: HTMLInputElement | null,
 *   message: HTMLElement | null,
 *   cancel: HTMLButtonElement | null,
 * }} els
 */
export function createRelayTotpPrompt({ dialog, form, input, message, cancel }) {
  /** @type {((code?: string | null) => void) | null} */
  let pending = null;
  return {
    /**
     * @param {string} instruction
     * @returns {Promise<string | null>}
     */
    open(instruction) {
      pending?.();
      if (!dialog || !form || !input || !message || !cancel) return Promise.resolve(null);
      return new Promise((resolve, reject) => {
        const handlers = new AbortController();
        const options = { signal: handlers.signal };
        /** @param {string | null} [code] */
        const finish = (code = null) => {
          handlers.abort();
          pending = null;
          input.value = "";
          if (dialog.open) dialog.close();
          resolve(code);
        };
        pending = finish;
        input.value = "";
        message.textContent = instruction;
        form.addEventListener("submit", event => {
          event.preventDefault();
          if (form.reportValidity()) finish(input.value);
        }, options);
        cancel.addEventListener("click", () => finish(), options);
        dialog.addEventListener("cancel", event => {
          event.preventDefault();
          finish();
        }, options);
        try {
          dialog.showModal();
          input.focus();
        } catch (error) {
          reject(error);
          finish();
        }
      });
    },
    cancel() { pending?.(); },
  };
}
