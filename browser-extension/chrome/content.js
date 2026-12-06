// Runs only on music.youtube.com. Commands are fetched from the loopback bridge.
let busy = false;

async function applyCommand(command) {
  if (!command || !command.action) return;
  if (command.action === "play") {
    const id = String(command.value || "");
    if (!/^[A-Za-z0-9_-]{6,20}$/.test(id)) return;
    const target = new URL("/watch", location.origin);
    target.searchParams.set("v", id);
    if (location.href !== target.href) {
      sessionStorage.setItem("overtone_autoplay_id", id);
      location.assign(target.href);
    } else {
      const video = await waitForVideo();
      if (video) { video.currentTime = 0; await video.play().catch(() => {}); }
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

async function waitForVideo() {
  const deadline = Date.now() + 12000;
  while (Date.now() < deadline) {
    const video = document.querySelector("video");
    if (video) return video;
    await new Promise(resolve => setTimeout(resolve, 250));
  }
  return null;
}

async function startPendingTrack() {
  const pending = sessionStorage.getItem("overtone_autoplay_id");
  const current = new URLSearchParams(location.search).get("v");
  if (!pending || pending !== current) return;
  sessionStorage.removeItem("overtone_autoplay_id");
  const video = await waitForVideo();
  if (video) await video.play().catch(() => {});
}

async function poll() {
  if (busy || document.visibilityState === "prerender") return;
  busy = true;
  try {
    const video = document.querySelector("video");
    const state = {
      videoId: new URLSearchParams(location.search).get("v") || "",
      currentTime: video ? Number(video.currentTime) || 0 : 0,
      duration: video ? Number(video.duration) || 0 : 0,
      paused: video ? Boolean(video.paused) : true,
      ended: video ? Boolean(video.ended) : false,
      volume: video ? Number(video.volume) || 0 : 1
    };
    const command = await chrome.runtime.sendMessage({ type: "overtone-poll", state });
    await applyCommand(command);
  } catch (_) {
    // Overtone may not be running; retry quietly.
  } finally {
    busy = false;
  }
}
setInterval(poll, 500);
poll();
startPendingTrack();
