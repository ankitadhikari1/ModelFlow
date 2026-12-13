"use strict";

// Checks whether ModelFlow is back and reloads into the app when it is.
const status = document.getElementById("status");
const statusText = document.getElementById("status-text");
const retry = document.getElementById("retry");
const INTERVAL_SECONDS = 5;
let checking = false;

async function reachable() {
  try {
    // A tiny public file; the service worker does not intercept it, so this asks the computer directly.
    const response = await fetch(`/manifest.webmanifest?check=${Date.now()}`, { cache: "no-store" });
    return response.ok;
  } catch {
    return false;
  }
}

async function check() {
  if (checking) return;
  checking = true;
  retry.disabled = true;
  statusText.textContent = "Checking…";
  if (await reachable()) {
    status.classList.add("back");
    statusText.textContent = "Connected. Opening ModelFlow…";
    window.location.replace("/");
    return;
  }
  statusText.textContent = `Not reachable. Checking again in ${INTERVAL_SECONDS} seconds…`;
  retry.disabled = false;
  checking = false;
}

retry.addEventListener("click", check);
window.setInterval(check, INTERVAL_SECONDS * 1000);
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible") check();
});
