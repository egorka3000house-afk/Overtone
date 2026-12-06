# Overtone + YouTube Music — Chrome companion

This unpacked Chrome extension connects an already signed-in YouTube Music tab to Overtone.

## What it does

- Reads only the authentication cookies applicable to `music.youtube.com` that the local provider needs (`SAPISID`, `__Secure-1PAPISID`, or `__Secure-3PAPISID`).
- Sends them to Overtone over loopback HTTP at `127.0.0.1:43822`; the game keeps them in memory only.
- Runs a content script on `music.youtube.com` and routes local playback polling through the extension service worker (avoids cross-origin requests from the YouTube page).
- Supports opening a selected track and basic play, pause, seek and volume commands.

**Audio plays in the YouTube Music tab in Chrome, not through Minecraft's audio mixer.** Search and liked songs use YouTube Music's private web-client endpoints, which are unofficial and may change without notice. YouTube may require the account to have an eligible subscription or may restrict background playback.

## Install

1. Open `chrome://extensions`.
2. Turn on **Developer mode**.
3. Choose **Load unpacked**.
4. Select this `browser-extension/chrome` directory.
5. Open `https://music.youtube.com` in Chrome and sign in. If Chrome blocks remote autoplay, start any song once manually in that tab.
6. In Overtone, select **YouTube Music** and press **Connect with Chrome**.
7. Enter the six-digit code shown in Overtone into the extension popup.

The pairing code expires after three minutes and is disabled after five incorrect attempts.

## Security notes

- The bridge binds only to `127.0.0.1:43822`.
- Cookie values are never written to disk by Overtone and are not sent to a remote server.
- Only the supported YouTube auth-cookie names are read and forwarded; the full cookie jar is not exported.
- Disconnecting in Overtone or closing the game clears the in-memory session.
- A session cookie is equivalent to an account credential. Never share it, export it, paste it into chat, or install a modified copy of this extension.

## Known limitations

- YouTube Music has no supported public API for third-party full-track streaming. This integration controls the user's browser tab instead of decoding audio inside Minecraft.
- Keep the signed-in YouTube Music tab open while using the provider. The companion reports the browser's play/pause state and position to Overtone. Selecting a different song directly in Chrome does not update Overtone's displayed track metadata.
- YouTube's private web API and page structure can change. If search or liked songs stop working after a YouTube update, the provider may need an update.
- This is an unpacked developer extension, not a Chrome Web Store release.
