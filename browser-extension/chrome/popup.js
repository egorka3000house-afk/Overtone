const status = document.getElementById("status");
const button = document.getElementById("connect");

// Only forward the two session-cookie variants used for authenticated YouTube requests.
// Never export the full cookie jar (which can include unrelated Google account credentials).
const AUTH_COOKIE_NAMES = new Set(["SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID"]);

button.addEventListener("click", async () => {
  const code = document.getElementById("code").value.trim();
  if (!/^\\d{6}$/.test(code)) {
    status.textContent = "Enter the 6-digit code displayed in Overtone.";
    return;
  }
  button.disabled = true;
  status.textContent = "Reading the YouTube Music session…";
  try {
    const cookies = await chrome.cookies.getAll({ url: "https://music.youtube.com/" });
    const cookieHeader = cookies
      .filter(c => AUTH_COOKIE_NAMES.has(c.name))
      .filter(c => !c.expirationDate || c.expirationDate * 1000 > Date.now())
      .map(c => c.name + "=" + c.value)
      .join("; ");
    if (!cookieHeader) {
      throw new Error("No supported YouTube Music session cookie found. Sign in at music.youtube.com first.");
    }
    const response = await fetch("http://127.0.0.1:43822/pair", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code, cookies: cookieHeader })
    });
    const result = await response.json();
    if (!response.ok || !result.ok) throw new Error(result.error || "Pairing failed.");
    status.textContent = "Session connected. You can close this popup.";
    document.getElementById("code").value = "";
  } catch (error) {
    status.textContent = error.message || "Could not connect. Is Overtone waiting for pairing?";
  } finally {
    button.disabled = false;
  }
});


document.getElementById("capture").addEventListener("click", async () => {
  const captureButton = document.getElementById("capture");
  captureButton.disabled = true;
  status.textContent = "Starting tab capture…";
  try {
    const [tab] = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
    if (!tab?.id || !tab.url?.startsWith("https://music.youtube.com/")) {
      throw new Error("Switch to your signed-in YouTube Music tab, then click this button again.");
    }
    const result = await chrome.runtime.sendMessage({ type: "overtone-start-capture", tabId: tab.id });
    if (!result?.ok) throw new Error(result?.error || "Could not start audio capture.");
    status.textContent = "Audio is now routed into Minecraft. Keep this YouTube Music tab open.";
  } catch (error) {
    status.textContent = error.message || "Could not start capture.";
  } finally {
    captureButton.disabled = false;
  }
});
