# Overtone + YouTube Music — Chrome companion

This unpacked Chrome extension is used only to hand off the signed-in YouTube session to the Overtone mod.

## What it does

- Reads the YouTube cookies available to the signed-in Chrome profile, including authentication and visitor/session cookies.
- Sends the cookie header only to Overtone's loopback bridge at `127.0.0.1:43822`.
- The mod keeps the session in memory and uses it to search YouTube Music and load/decode audio streams directly in Minecraft.
- The extension does not control playback, poll a browser tab, capture tab audio, or stream PCM.

## Install

1. Open `chrome://extensions`.
2. Turn on **Developer mode**.
3. Choose **Load unpacked**.
4. Select this `browser-extension/chrome` directory.
5. Open `https://music.youtube.com` in the same Chrome profile and sign in.
6. In Overtone, select **YouTube Music** and press **Открыть YouTube Music** to start the local bridge.
7. Open the extension popup and click **Подключить YouTube Music**.
8. Wait for the successful connection message and return to Minecraft. The browser tab can be closed after session handoff.

The extension keeps its pinned public identity in the manifest; the local bridge accepts requests only from that extension ID. No manual pairing code or Google OAuth client file is required.

## Security notes

- The bridge binds only to `127.0.0.1:43822` and accepts requests only from the pinned Overtone extension ID.
- Cookie values are sent only to the local game process. Overtone keeps them in memory and does not write them to disk or logs.
- The extension does not transmit cookies to any remote service. Do not share cookie values or diagnostic dumps containing them.
- A session cookie is equivalent to an account credential. Never paste it into chat or install a modified copy of this extension.

## Known limitations

- YouTube Music does not provide a supported public API for third-party full-track streaming. The mod uses an unofficial stream-loading implementation; YouTube may change it without notice.
- Session cookies can expire. If playback or search starts returning authorization errors, sign in again and reconnect through the popup.
- This is an unpacked developer extension, not a Chrome Web Store release.
