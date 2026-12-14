let mediaRecorder = null;
let mediaStream = null;
let ws = null;

chrome.runtime.onMessage.addListener((msg) => {
  if (msg.type === "START_CAPTURE") {
    startCapture(msg.source, msg.streamId, msg.rokuIp);
  } else if (msg.type === "STOP_CAPTURE") {
    stopCapture();
  }
});

async function startCapture(source, streamId, rokuIp) {
  stopCapture();
  const mediaSource = source === "tab" ? "tab" : "desktop";
  mediaStream = await navigator.mediaDevices.getUserMedia({
    audio: {
      mandatory: {
        chromeMediaSource: mediaSource,
        chromeMediaSourceId: streamId
      }
    },
    video: {
      mandatory: {
        chromeMediaSource: mediaSource,
        chromeMediaSourceId: streamId,
        maxWidth: 1280,
        maxHeight: 720,
        maxFrameRate: 30
      }
    }
  });

  ws = new WebSocket(`ws://127.0.0.1:8766/?rokuIp=${encodeURIComponent(rokuIp)}`);
  ws.binaryType = "arraybuffer";
  ws.onopen = () => {
    const mime = MediaRecorder.isTypeSupported("video/webm;codecs=h264,opus")
      ? "video/webm;codecs=h264,opus"
      : "video/webm;codecs=vp8,opus";
    mediaRecorder = new MediaRecorder(mediaStream, {
      mimeType: mime,
      videoBitsPerSecond: 3000000
    });
    mediaRecorder.ondataavailable = async (e) => {
      if (e.data && e.data.size > 0 && ws && ws.readyState === WebSocket.OPEN) {
        ws.send(await e.data.arrayBuffer());
      }
    };
    mediaRecorder.start(250);
  };
}

function stopCapture() {
  if (mediaRecorder && mediaRecorder.state !== "inactive") {
    mediaRecorder.stop();
  }
  mediaRecorder = null;
  if (mediaStream) {
    mediaStream.getTracks().forEach((t) => t.stop());
    mediaStream = null;
  }
  if (ws) {
    ws.close();
    ws = null;
  }
}
