// MV3 service worker: the extension (not the YouTube page) talks to the local Overtone bridge.
chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || message.type !== "overtone-poll") return;
  if (!sender.url || !sender.url.startsWith("https://music.youtube.com/")) {
    sendResponse({});
    return;
  }
  const state = message.state;
  const report = state
    ? fetch("http://127.0.0.1:43822/state", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(state)
      }).catch(() => null)
    : Promise.resolve();
  report
    .then(() => fetch("http://127.0.0.1:43822/next", { cache: "no-store" }))
    .then(response => response && response.ok ? response.json() : {})
    .then(sendResponse)
    .catch(() => sendResponse({}));
  return true;
});
