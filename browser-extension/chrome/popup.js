const status = document.getElementById("status");
const button = document.getElementById("connect");
const captureButton = document.getElementById("capture");

const AUTH_COOKIE_NAMES = new Set(["SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID"]);
const BRIDGE = "http://127.0.0.1:43822";

function explainError(error) {
  const messages = {
    extension_origin_required: "Запрос отклонён. Переустанови официальное расширение Overtone.",
    google_sign_in_required: "Сначала выполни вход Google через кнопку выше.",
    youtube_music_session_cookie_missing: "Google-вход выполнен, но cookie YouTube пока нет. Открой или обнови music.youtube.com в этом же профиле Chrome и повтори подключение."
  };
  return messages[error?.message] || error?.message || "Не удалось подключиться. Убедись, что Overtone запущен и открыт экран YouTube Music.";
}

async function requestJson(path, options = {}) {
  const response = await fetch(BRIDGE + path, { cache: "no-store", ...options });
  let result = {};
  try { result = await response.json(); } catch (_) {}
  if (!response.ok) throw new Error(result.error || "Локальное соединение с Overtone недоступно.");
  return result;
}

async function connectChromeSession() {
  status.textContent = "Проверяем сессию YouTube Music в Chrome…";
  const cookies = await chrome.cookies.getAll({ url: "https://music.youtube.com/" });
  const cookieHeader = cookies
    .filter(cookie => AUTH_COOKIE_NAMES.has(cookie.name))
    .filter(cookie => !cookie.expirationDate || cookie.expirationDate * 1000 > Date.now())
    .map(cookie => cookie.name + "=" + cookie.value)
    .join("; ");
  if (!cookieHeader) {
    throw new Error("Google-вход выполнен, но cookie YouTube пока нет. Открой или обнови music.youtube.com в этом же профиле Chrome и повтори подключение.");
  }
  const result = await requestJson("/session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ cookies: cookieHeader })
  });
  if (!result.ok) throw new Error("Не удалось передать сессию в Overtone.");
  status.textContent = "Готово! YouTube Music подключён к Overtone.";
}

button.addEventListener("click", async () => {
  button.disabled = true;
  status.textContent = "Открываем безопасный вход Google…";
  try {
    const result = await requestJson("/oauth/start", { method: "POST" });
    if (!result.authenticated) {
      status.textContent = "Заверши вход в открывшейся вкладке Google. Затем снова открой это расширение и нажми кнопку подключения.";
      return;
    }
    await connectChromeSession();
  } catch (error) {
    status.textContent = explainError(error);
  } finally {
    button.disabled = false;
  }
});

captureButton.addEventListener("click", async () => {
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
