const status = document.getElementById("status");
const button = document.getElementById("connect");
const captureButton = document.getElementById("capture");
const BRIDGE = "http://127.0.0.1:43822";
const AUTH_COOKIE_NAMES = new Set(["SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID"]);

function explainError(error) {
  const messages = {
    extension_origin_required: "Запрос отклонён. Переустанови официальное расширение Overtone.",
    youtube_music_session_cookie_missing: "В этом профиле Chrome не найдена авторизационная cookie YouTube. Открой music.youtube.com, проверь, что ты вошёл именно на YouTube Music, и повтори подключение.",
    invalid_request: "YouTube Music не передал корректную сессию. Обнови вкладку music.youtube.com и повтори попытку."
  };
  const message = error?.message || "";
  const code = Object.keys(messages).find(key => message.startsWith(key));
  return code ? messages[code] + message.slice(code.length).replace(/^:\\s*/, "") : message || "Не удалось подключиться. Убедись, что Overtone запущен и открыт экран YouTube Music.";
}

async function requestJson(path, options = {}) {
  const response = await fetch(BRIDGE + path, { cache: "no-store", ...options });
  let result = {};
  try { result = await response.json(); } catch (_) {}
  if (!response.ok) throw new Error(result.error || "Локальное соединение с Overtone недоступно.");
  return result;
}

async function readYouTubeAuthCookies() {
  // Читаем cookies для обоих YouTube-хостов и по домену: music.youtube.com
  // может использовать общие .youtube.com cookies, которые терялись при узком URL-фильтре.
  const groups = await Promise.all([
    chrome.cookies.getAll({ url: "https://music.youtube.com/" }),
    chrome.cookies.getAll({ url: "https://www.youtube.com/" }),
    chrome.cookies.getAll({ domain: "youtube.com" })
  ]);
  const selected = new Map();
  for (const cookie of groups.flat()) {
    if (!AUTH_COOKIE_NAMES.has(cookie.name)) continue;
    if (cookie.expirationDate && cookie.expirationDate * 1000 <= Date.now()) continue;
    const rawDomain = String(cookie.domain || "");
    const domain = rawDomain.startsWith(".") ? rawDomain.slice(1) : rawDomain;
    // Не отправляем host-only cookies www.youtube.com: они не относятся к music.youtube.com.
    if (domain === "www.youtube.com") continue;
    if (domain === "youtube.com" && !rawDomain.startsWith(".")) continue;
    if (domain !== "youtube.com" && domain !== "music.youtube.com" && !domain.endsWith(".youtube.com")) continue;
    const score = domain === "music.youtube.com" ? 3 : domain === "youtube.com" ? 2 : 1;
    const previous = selected.get(cookie.name);
    if (!previous || score > previous.score) selected.set(cookie.name, { cookie, score });
  }
  return [...selected.values()].map(item => item.cookie);
}

async function connectChromeSession() {
  status.textContent = "Ищем авторизационные cookies YouTube в профиле Chrome…";
  const cookies = await readYouTubeAuthCookies();
  const cookieHeader = cookies.map(cookie => cookie.name + "=" + cookie.value).join("; ");
  if (!cookieHeader) {
    // Не выводим значения cookies и не отправляем их никуда при диагностике.
    const visible = await chrome.cookies.getAll({ url: "https://music.youtube.com/" });
    const names = [...new Set(visible.map(cookie => cookie.name))].slice(0, 12);
    const suffix = names.length ? " Найдены только: " + names.join(", ") + "." : " На домене music.youtube.com cookies не найдены.";
    throw new Error("youtube_music_session_cookie_missing: " +
      "Нет SAPISID / __Secure-1PAPISID / __Secure-3PAPISID. " +
      "Возможно, вход выполнен только на accounts.google.com, а не на YouTube." + suffix);
  }
  status.textContent = "Передаём сессию локальному Overtone…";
  const result = await requestJson("/session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ cookies: cookieHeader })
  });
  if (!result.ok) throw new Error("Не удалось передать сессию в Overtone.");
  status.textContent = "Готово! Сессия YouTube Music подключена.";
}

button.addEventListener("click", async () => {
  button.disabled = true;
  try {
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
