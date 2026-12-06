chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message?.type === "overtone-start-capture") {
    (async () => {
      const tabId = message.tabId;
      if (!Number.isInteger(tabId)) throw new Error("Open YouTube Music in a tab first.");
      const streamId = await chrome.tabCapture.getMediaStreamId({ targetTabId: tabId });
      const contexts = await chrome.runtime.getContexts({ contextTypes: ["OFFSCREEN_DOCUMENT"] });
      if (contexts.length === 0) {
        await chrome.offscreen.createDocument({
          url: "offscreen.html",
          reasons: ["USER_MEDIA"],
          justification: "Capture the signed-in YouTube Music tab and route its audio into Overtone."
        });
      }
      const result = await chrome.runtime.sendMessage({ type: "overtone-offscreen-start", streamId });
      if (!result?.ok) throw new Error(result?.error || "Could not start tab audio capture.");
      return { ok: true };
    })().then(sendResponse).catch(error => sendResponse({ ok: false, error: error.message }));
    return true;
  }
  if (message?.type === "overtone-stop-capture") {
    chrome.runtime.sendMessage({ type: "overtone-offscreen-stop" }).then(sendResponse).catch(() => sendResponse({ ok: true }));
    return true;
  }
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
