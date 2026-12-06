const status = document.getElementById("status");
const button = document.getElementById("connect");
const BRIDGE = "http://127.0.0.1:43822";
const AUTH_COOKIE_NAMES = new Set(["SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID"]);

function explainError(error) {
  const messages = {
    extension_origin_required: "Запрос отклонён. Переустанови официальное расширение Overtone.",
    youtube_music_session_cookie_missing: "Не найдена авторизационная сессия YouTube. Открой music.youtube.com, проверь вход и повтори подключение.",
    invalid_request: "YouTube не передал корректную сессию. Обнови вкладку music.youtube.com и повтори попытку."
  };
  const message = error?.message || "";
  const code = Object.keys(messages).find(key => message.startsWith(key));
  return code ? messages[code] + message.slice(code.length).replace(/^:\\s*/, "") : message || "Не удалось подключиться. Убедись, что Overtone запущен.";
}

async function requestJson(path, options = {}) {
  const response = await fetch(BRIDGE + path, { cache: "no-store", ...options });
  let result = {};
  try { result = await response.json(); } catch (_) {}
  if (!response.ok) throw new Error(result.error || "Локальное соединение с Overtone недоступно.");
  return result;
}

async function readYouTubeCookies() {
  const groups = await Promise.all([
    chrome.cookies.getAll({ url: "https://music.youtube.com/" }),
    chrome.cookies.getAll({ url: "https://www.youtube.com/" }),
    chrome.cookies.getAll({ domain: "youtube.com" })
  ]);
  const selected = new Map();
  for (const cookie of groups.flat()) {
    if (cookie.expirationDate && cookie.expirationDate * 1000 <= Date.now()) continue;
    const rawDomain = String(cookie.domain || "").toLowerCase();
    const domain = rawDomain.startsWith(".") ? rawDomain.slice(1) : rawDomain;
    if (domain !== "youtube.com" && !domain.endsWith(".youtube.com")) continue;
    const key = [cookie.storeId || "0", cookie.name, rawDomain, cookie.path || "/"].join("|");
    selected.set(key, cookie);
  }
  return [...selected.values()].sort((a, b) => (b.path || "/").length - (a.path || "/").length);
}

async function connectChromeSession() {
  status.textContent = "Читаем cookies YouTube из профиля Chrome…";
  const cookies = await readYouTubeCookies();
  const authFound = cookies.some(cookie => AUTH_COOKIE_NAMES.has(cookie.name));
  if (!authFound) {
    const visible = await chrome.cookies.getAll({ url: "https://music.youtube.com/" });
    const names = [...new Set(visible.map(cookie => cookie.name))].slice(0, 16);
    const suffix = names.length ? " Найдены cookies: " + names.join(", ") + "." : " Cookies на music.youtube.com не найдены.";
    throw new Error("youtube_music_session_cookie_missing: Нет SAPISID / __Secure-1PAPISID / __Secure-3PAPISID." + suffix);
  }
  const cookieHeader = cookies.map(cookie => cookie.name + "=" + cookie.value).join("; ");
  if (cookieHeader.length > 240000) throw new Error("Слишком большой набор cookies YouTube. Очисти старые cookies YouTube и попробуй снова.");
  status.textContent = "Передаём сессию Overtone…";
  const result = await requestJson("/session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ cookies: cookieHeader })
  });
  if (!result.ok) throw new Error("Не удалось передать сессию в Overtone.");
  status.textContent = "Готово! Сессия подключена. Теперь музыка воспроизводится непосредственно в Minecraft.";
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
