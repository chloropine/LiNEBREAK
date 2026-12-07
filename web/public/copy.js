"use strict";

(() => {
  if (!navigator.clipboard?.writeText) return;
  const status = document.getElementById("command-status");
  let previous;

  for (const button of document.querySelectorAll("[data-copy]")) {
    const code = button.closest(".command").querySelector("code");
    button.hidden = false;
    button.addEventListener("click", async () => {
      if (previous) previous.textContent = "Copy";
      previous = button;
      try {
        await navigator.clipboard.writeText(code.textContent);
        button.textContent = "Copied";
        status.textContent = "Command copied.";
      } catch {
        const selection = getSelection();
        selection?.selectAllChildren(code);
        status.textContent = "Command selected. Copy it using your browser.";
      }
    });
  }
})();
