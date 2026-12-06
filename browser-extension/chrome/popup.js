const status = document.getElementById("status");
const button = document.getElementById("connect");

button.addEventListener("click", async () => {
  const code = document.getElementById("code").value.trim();
  if (!/^\d{6}$/.test(code)) {
    status.textContent = "Enter the 6-digit code displayed in Overtone.";
    return;
  }
  button.disabled = true;
  status.textContent = "Reading the YouTube Music session…";
  try {
    const cookies = await chrome.cookies.getAll({ domain: "music.youtube.com" });
    const cookieHeader = cookies
      .filter(c => !c.expirationDate || c.expirationDate * 1000 > Date.now())
      .map(c => c.name + "=" + c.value)
      .join("; ");
    if (!cookieHeader) throw new Error("No YouTube Music cookies found. Sign in to music.youtube.com first.");
    const response = await fetch("http://127.0.0.1:43822/pair", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code, cookies: cookieHeader })
    });
    const result = await response.json();
    if (!response.ok || !result.ok) throw new Error(result.error || "Pairing failed.");
    status.textContent = "Connected. You can close this popup.";
    document.getElementById("code").value = "";
  } catch (error) {
    status.textContent = error.message || "Could not connect. Is Overtone waiting for pairing?";
  } finally {
    button.disabled = false;
  }
});
