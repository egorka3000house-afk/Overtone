const status = document.getElementById("status");
const button = document.getElementById("connect");
const codeInput = document.getElementById("code");

// Передаём только необходимые YouTube auth-cookie, не весь набор cookies браузера.
const AUTH_COOKIE_NAMES = new Set(["SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID"]);

function explainError(error) {
  const messages = {
    invalid_or_expired_pairing_code: "Код неверный или устарел. Создай новый код в Overtone и попробуй снова.",
    youtube_music_session_cookie_missing: "Не найдена сессия YouTube Music. Открой music.youtube.com и войди в аккаунт.",
    extension_origin_required: "Запрос отклонён. Переустанови официальное расширение Overtone."
  };
  return messages[error?.message] || error?.message || "Не удалось подключиться. Убедись, что Overtone открыт и ожидает подключения.";
}

codeInput.addEventListener("input", () => {
  codeInput.value = codeInput.value.replace(/[^0-9]/g, "").slice(0, 6);
});

button.addEventListener("click", async () => {
  const code = codeInput.value.trim();
  if (!/^\d{6}$/.test(code)) {
    status.textContent = "Введи шестизначный код, показанный в Overtone.";
    codeInput.focus();
    return;
  }
  button.disabled = true;
  status.textContent = "Проверяем вход в YouTube Music…";
  try {
    const cookies = await chrome.cookies.getAll({ url: "https://music.youtube.com/" });
    const cookieHeader = cookies
      .filter(c => AUTH_COOKIE_NAMES.has(c.name))
      .filter(c => !c.expirationDate || c.expirationDate * 1000 > Date.now())
      .map(c => c.name + "=" + c.value)
      .join("; ");
    if (!cookieHeader) {
      throw new Error("Сессия YouTube Music не найдена. Сначала войди на music.youtube.com в этом профиле Chrome.");
    }
    const response = await fetch("http://127.0.0.1:43822/pair", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code, cookies: cookieHeader })
    });
    let result = {};
    try { result = await response.json(); } catch (_) {}
    if (!response.ok || !result.ok) throw new Error(result.error || "Не удалось выполнить привязку.");
    status.textContent = "Готово! YouTube Music подключён к Overtone.";
    codeInput.value = "";
  } catch (error) {
    status.textContent = explainError(error);
  } finally {
    button.disabled = false;
  }
});

document.getElementById("capture").addEventListener("click", async () => {
  const captureButton = document.getElementById("capture");
  captureButton.disabled = true;
  status.textContent = "Запускаем передачу звука…";
  try {
    const [tab] = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
    if (!tab?.id || !tab.url?.startsWith("https://music.youtube.com/")) {
      throw new Error("Переключись на открытую вкладку YouTube Music и нажми эту кнопку ещё раз.");
    }
    const result = await chrome.runtime.sendMessage({ type: "overtone-start-capture", tabId: tab.id });
    if (!result?.ok) throw new Error(result?.error || "Не удалось запустить захват звука.");
    status.textContent = "Звук передаётся в Minecraft. Не закрывай вкладку YouTube Music.";
  } catch (error) {
    status.textContent = explainError(error);
  } finally {
    captureButton.disabled = false;
  }
});
