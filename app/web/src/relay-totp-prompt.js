/** A one-time code prompt whose value and listeners live only while it is open. */
export function createRelayTotpPrompt({ dialog, form, input, message, cancel }) {
  let pending;
  return {
    open(instruction) {
      pending?.();
      return new Promise((resolve, reject) => {
        const handlers = new AbortController();
        const options = { signal: handlers.signal };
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
