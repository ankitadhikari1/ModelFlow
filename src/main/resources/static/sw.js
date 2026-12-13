"use strict";

// Keeps an offline page in the browser so that opening ModelFlow while its computer is off, asleep, or not
// running ModelFlow shows an explanation instead of a blank screen. Nothing else is cached: chats and other data
// always come live from the computer.

const CACHE = "modelflow-offline-v1";
const OFFLINE_FILES = ["/offline.html", "/offline.css", "/offline.js", "/icon-192.png"];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE).then((cache) => cache.addAll(OFFLINE_FILES)).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((names) => Promise.all(names.filter((name) => name !== CACHE).map((name) => caches.delete(name))))
      .then(() => self.clients.claim()),
  );
});

function offlinePage() {
  return caches.match("/offline.html").then((page) => page || new Response(
    "ModelFlow is not reachable. Start ModelFlow on your computer, then reload.",
    { status: 503, headers: { "Content-Type": "text/plain; charset=utf-8" } },
  ));
}

self.addEventListener("fetch", (event) => {
  const request = event.request;
  if (request.method !== "GET") return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;

  if (request.mode === "navigate") {
    // A proxy such as Tailscale Serve answers 502/503/504 when ModelFlow is not running; the network fails
    // outright when the computer is asleep or offline. Both get the offline page.
    event.respondWith(
      fetch(request)
        .then((response) => (response.status >= 502 && response.status <= 504 ? offlinePage() : response))
        .catch(offlinePage),
    );
    return;
  }

  if (OFFLINE_FILES.includes(url.pathname)) {
    // The offline page's own files: live when possible, saved copy when the computer is unreachable.
    event.respondWith(fetch(request).catch(() => caches.match(request)));
  }
});
