let selectedFiles = [];
let activePreset = "fast_mp4";

const $ = (id) => document.getElementById(id);

function init() {
  if (window.AndroidBridge) {
    try {
      const caps = JSON.parse(AndroidBridge.getDeviceHardwareCaps());
      const supported = Object.keys(caps).filter((k) => caps[k]).map((k) => k.toUpperCase());
      $("hwBadge").textContent = supported.length ? `HW: ${supported.join(", ")}` : "SW Only";
    } catch {
      $("hwBadge").textContent = "HW Ready";
    }
  }

  $("pickBtn").onclick = () => AndroidBridge.pickVideos();
  $("convertBtn").onclick = startConversion;
  $("cancelBtn").onclick = () => AndroidBridge.cancelConversion();

  $("bitrateKbps").oninput = (e) => ($("bitrateVal").textContent = e.target.value);
  $("crf").oninput = (e) => ($("crfVal").textContent = e.target.value);
  $("rateMode").onchange = toggleRateMode;

  document.querySelectorAll("#presetChips .chip").forEach((chip) => {
    chip.onclick = () => applyPreset(chip.dataset.preset);
  });
}

function toggleRateMode() {
  const isCrf = $("rateMode").value === "crf";
  $("bitrateBox").classList.toggle("hidden", isCrf);
  $("crfBox").classList.toggle("hidden", !isCrf);
}

function applyPreset(preset) {
  activePreset = preset;
  document.querySelectorAll("#presetChips .chip").forEach((c) => {
    c.classList.toggle("active", c.dataset.preset === preset);
  });

  if (preset === "fast_mp4") {
    $("format").value = "mp4";
    $("videoCodec").value = "h264";
    $("audioCodec").value = "aac";
    $("engine").value = "auto";
    $("rateMode").value = "bitrate";
    $("bitrateKbps").value = 4500;
    $("bitrateVal").textContent = "4500";
  } else if (preset === "hevc") {
    $("format").value = "mp4";
    $("videoCodec").value = "hevc";
    $("audioCodec").value = "aac";
    $("engine").value = "auto";
    $("rateMode").value = "bitrate";
    $("bitrateKbps").value = 2800;
    $("bitrateVal").textContent = "2800";
  } else if (preset === "remux") {
    $("format").value = "mp4";
    $("audioCodec").value = "copy";
  }
  toggleRateMode();
}

function startConversion() {
  if (!selectedFiles.length) return;
  const config = {
    format: $("format").value,
    videoCodec: $("videoCodec").value,
    audioCodec: $("audioCodec").value,
    engine: $("engine").value,
    resolution: $("resolution").value,
    fps: $("fps").value,
    rateMode: $("rateMode").value,
    bitrateKbps: parseInt($("bitrateKbps").value, 10),
    crf: parseInt($("crf").value, 10),
    audioBitrateKbps: parseInt($("audioBitrateKbps").value, 10),
    remuxOnly: activePreset === "remux",
  };

  $("convertBtn").disabled = true;
  $("progressSection").classList.remove("hidden");
  $("statusLog").className = "log";
  $("statusLog").textContent = "";
  $("progressBar").style.width = "0%";

  AndroidBridge.startBatch(JSON.stringify(selectedFiles), JSON.stringify(config));
}

function formatEta(sec) {
  if (!sec || sec <= 0) return "ETA --:--";
  const m = Math.floor(sec / 60);
  const s = Math.floor(sec % 60);
  return `ETA ${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
}

// Callbacks from Java MainActivity
window.onFilesSelected = (jsonStr) => {
  selectedFiles = JSON.parse(jsonStr);
  $("convertBtn").disabled = selectedFiles.length === 0;
  const list = $("fileList");
  list.replaceChildren();
  selectedFiles.forEach((file) => {
    const item = document.createElement("div");
    item.className = "file-item";
    const name = document.createElement("div");
    name.className = "file-name";
    name.textContent = file.name || "Video";
    const meta = document.createElement("div");
    meta.className = "meta";
    meta.textContent = `${file.resolution || "Unknown"} • Video: ${file.videoCodec || "unknown"} • Audio: ${file.audioCodec || "unknown"} • FPS: ${file.fps || "?"} • Bitrate: ${file.bitrateKbps || 0} kbps`;
    item.append(name, meta);
    list.append(item);
  });
};

window.onConversionStart = (jsonStr) => {
  const s = JSON.parse(jsonStr);
  $("activeJobLabel").textContent = `[${s.index}/${s.total}] ${s.fileName} — ${s.engineLabel}`;
  $("progressBar").style.width = "0%";
};

window.onConversionProgress = (jsonStr) => {
  const p = JSON.parse(jsonStr);
  $("progressBar").style.width = `${p.percent}%`;
  $("pctText").textContent = `${p.percent}%`;
  $("speedText").textContent = p.speed > 0 ? `${p.speed.toFixed(2)}x` : "...";
  $("etaText").textContent = formatEta(p.etaSeconds);
};

window.onFileComplete = (jsonStr) => {
  const d = JSON.parse(jsonStr);
  $("statusLog").textContent = `Saved (${d.index}/${d.total}): ${d.savedPath}`;
};

window.onBatchComplete = () => {
  $("convertBtn").disabled = false;
  $("progressBar").style.width = "100%";
  $("pctText").textContent = "100%";
  $("activeJobLabel").textContent = "All conversions completed!";
  $("statusLog").className = "log";
  $("statusLog").textContent = "Saved in Movies/ConvertedVideos.";
};

window.onConversionError = (jsonStr) => {
  const e = JSON.parse(jsonStr);
  $("convertBtn").disabled = false;
  $("statusLog").className = "log err";
  $("statusLog").textContent = `Error: ${e.message}`;
};

init();
