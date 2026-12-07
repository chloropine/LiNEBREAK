"use strict";

(() => {
  const toggle = document.querySelector(".theme-toggle");
  const switcher = document.querySelector(".theme-switch");
  const options = switcher?.querySelectorAll("[data-theme-choice]") ?? [];
  const root = document.documentElement;
  const system = matchMedia("(prefers-color-scheme: dark)");
  const persist = root.hasAttribute("data-save-theme");
  const storageKey = "linebreak-theme";
  let choice;

  if (persist) {
    try {
      const saved = localStorage.getItem(storageKey);
      if (saved === "dark" || saved === "light") choice = saved;
    } catch { /* Storage can be disabled. */ }
  }

  function render() {
    if (choice) root.dataset.theme = choice;
    const active = choice ?? (system.matches ? "dark" : "light");
    toggle?.setAttribute("aria-pressed", String(active === "dark"));
    for (const option of options) {
      option.setAttribute("aria-pressed", String(option.dataset.themeChoice === active));
    }
  }

  function choose(theme) {
    choice = theme;
    if (persist) {
      try {
        localStorage.setItem(storageKey, choice);
      } catch { /* The choice still works for the current page. */ }
    }
    render();
  }

  toggle?.addEventListener("click", () => {
    choose(toggle.getAttribute("aria-pressed") === "true" ? "light" : "dark");
  });
  for (const option of options) {
    option.addEventListener("click", () => choose(option.dataset.themeChoice));
  }
  system.addEventListener("change", render);
  render();
  if (toggle) toggle.hidden = false;
  if (switcher) switcher.hidden = false;
})();
