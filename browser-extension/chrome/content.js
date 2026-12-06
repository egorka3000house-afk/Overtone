// Runs only on music.youtube.com. Commands are fetched from the loopback bridge.
const BRIDGE = "http://127.0.0.1:43822/next";
let busy = false;

async function applyCommand(command) {
  if (!command || !command.action) return;
  if (command.action === "play") {
    const id = String(command.value || "");
    if (!/^[A-Za-z0-9_-]{6,20}$/.test(id)) return;
    const target = new URL("/watch", location.origin);
    target.searchParams.set("v", id);
    if (location.href !== target.href) location.assign(target.href);
    else {
      const video = document.querySelector("video");
      if (video) await video.play().catch(() => {});
    }
    return;
  }
  const video = document.querySelector("video");
  if (!video) return;
  if (command.action === "pause") video.pause();
  else if (command.action === "resume") await video.play().catch(() => {});
  else if (command.action === "stop") video.pause();
  else if (command.action === "seek") {
    const seconds = Number(command.value);
    if (Number.isFinite(seconds)) video.currentTime = Math.max(0, seconds);
  } else if (command.action === "volume") {
    const volume = Number(command.value);
    if (Number.isFinite(volume)) video.volume = Math.max(0, Math.min(1, volume));
  }
}

async function poll() {
  if (busy || document.visibilityState === "prerender") return;
  busy = true;
  try {
    const response = await fetch(BRIDGE, { cache: "no-store" });
    if (response.ok) await applyCommand(await response.json());
  } catch (_) {
    // Overtone may not be running; retry quietly.
  } finally {
    busy = false;
  }
}
setInterval(poll, 500);
poll();
