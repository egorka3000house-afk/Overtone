let stream = null;
let context = null;
let processor = null;
let sending = false;
let active = false;

function sendPcm(left, right) {
  if (!active || sending) return;
  const pcm = new ArrayBuffer(left.length * 4);
  const view = new DataView(pcm);
  for (let i = 0; i < left.length; i++) {
    const l = Math.max(-1, Math.min(1, left[i]));
    const r = Math.max(-1, Math.min(1, right[i]));
    view.setInt16(i * 4, l < 0 ? l * 32768 : l * 32767, true);
    view.setInt16(i * 4 + 2, r < 0 ? r * 32768 : r * 32767, true);
  }
  sending = true;
  fetch("http://127.0.0.1:43822/audio", {
    method: "POST",
    headers: { "Content-Type": "application/octet-stream" },
    body: pcm
  }).catch(() => {}).finally(() => { sending = false; });
}

async function startCapture(streamId) {
  await stopCapture();
  context = new AudioContext({ sampleRate: 48000 });
  await context.audioWorklet.addModule(chrome.runtime.getURL("audio-capture-worklet.js"));
  stream = await navigator.mediaDevices.getUserMedia({
    audio: {
      mandatory: {
        chromeMediaSource: "tab",
        chromeMediaSourceId: streamId
      }
    },
    video: false
  });
  const source = context.createMediaStreamSource(stream);
  processor = new AudioWorkletNode(context, "overtone-capture", {
    numberOfInputs: 1,
    numberOfOutputs: 1,
    channelCount: 2,
    outputChannelCount: [2]
  });
  const mute = context.createGain();
  mute.gain.value = 0;
  processor.port.onmessage = event => {
    const { left, right } = event.data || {};
    if (left && right) sendPcm(new Float32Array(left), new Float32Array(right));
  };
  source.connect(processor);
  processor.connect(mute);
  mute.connect(context.destination);
  await context.resume();
  active = true;
  return true;
}

async function stopCapture() {
  active = false;
  if (processor) { processor.port.onmessage = null; processor.disconnect(); processor = null; }
  if (stream) { stream.getTracks().forEach(track => track.stop()); stream = null; }
  if (context) { await context.close().catch(() => {}); context = null; }
  sending = false;
}

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message?.type === "overtone-offscreen-start") {
    startCapture(message.streamId)
      .then(() => sendResponse({ ok: true }))
      .catch(error => sendResponse({ ok: false, error: error.message }));
    return true;
  }
  if (message?.type === "overtone-offscreen-stop") {
    stopCapture().then(() => sendResponse({ ok: true }));
    return true;
  }
});
