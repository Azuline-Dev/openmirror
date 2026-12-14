const BRIDGE_HTTP = "http://127.0.0.1:8765";
const rokuSelect = document.getElementById("rokuSelect");
const btnTab = document.getElementById("btnTab");
const btnScreen = document.getElementById("btnScreen");
const btnStop = document.getElementById("btnStop");
const statusEl = document.getElementById("status");

async function ensureOffscreen() {
  const existing = await chrome.offscreen.hasDocument();
  if (!existing) {
    await chrome.offscreen.createDocument({
      url: "offscreen.html",
      reasons: ["USER_MEDIA"],
      justification: "Capture tab or desktop MediaStream and stream locally to Roku bridge."
    });
  }
}

async function scanRoku() {
  try {
    const res = await fetch(`${BRIDGE_HTTP}/discover`);
    const data = await res.json();
    rokuSelect.innerHTML = "";
    if (data.devices && data.devices.length > 0) {
      for (const d of data.devices) {
        const opt = document.createElement("option");
        opt.value = d.ip;
        opt.textContent = `${d.name} (${d.ip})`;
        rokuSelect.appendChild(opt);
      }
      statusEl.textContent = "Ready";
    } else {
      rokuSelect.innerHTML = '<option value="">No Roku TV found</option>';
      statusEl.textContent = "Check Wi-Fi and Roku power";
    }
  } catch {
    rokuSelect.innerHTML = '<option value="">Bridge offline</option>';
    statusEl.textContent = "Run bridge.py first";
  }
}

function setStreamingUi(active, msg) {
  btnTab.style.display = active ? "none" : "block";
  btnScreen.style.display = active ? "none" : "block";
  btnStop.style.display = active ? "block" : "none";
  statusEl.textContent = msg;
}

btnTab.addEventListener("click", async () => {
  const rokuIp = rokuSelect.value;
  if (!rokuIp) return;
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  if (!tab?.id) return;
  await ensureOffscreen();
  const streamId = await chrome.tabCapture.getMediaStreamId({ targetTabId: tab.id });
  chrome.runtime.sendMessage({ type: "START_CAPTURE", source: "tab", streamId, rokuIp });
  setStreamingUi(true, `Mirroring tab to ${rokuIp}`);
});

btnScreen.addEventListener("click", async () => {
  const rokuIp = rokuSelect.value;
  if (!rokuIp) return;
  await ensureOffscreen();
  chrome.desktopCapture.chooseDesktopMedia(["screen", "window", "tab"], (streamId) => {
    if (!streamId) return;
    chrome.runtime.sendMessage({ type: "START_CAPTURE", source: "desktop", streamId, rokuIp });
    setStreamingUi(true, `Mirroring screen to ${rokuIp}`);
  });
});

btnStop.addEventListener("click", async () => {
  chrome.runtime.sendMessage({ type: "STOP_CAPTURE" });
  setStreamingUi(false, "Stopped");
});

scanRoku();
