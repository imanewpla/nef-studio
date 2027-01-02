(() => {
  const state = {
    files: [], // { uid, file, status: 'pending'|'processing'|'done'|'error', result, error }
    quality: 92,
    resizeMode: "original", // original | long_edge | percent | custom
    maxLongEdge: 2560,
    scalePercent: 50,
    customWidth: "",
    customHeight: "",
    keepExif: true,
    stripGps: false,
    wbMode: "camera",
    beautyLevel: 0,
    skinTone: "clear",
    eyeBright: 0,
    slimFace: 0,
    bigEyes: 0,
    chinReshape: 0,
    slimNose: 0,
    isConverting: false,
  };

  const TONE_LABELS = {
    clear: "清透冷白",
    natural: "自然原肤",
    warm: "元气红润",
  };

  // DOM Elements
  const engineStatus = document.getElementById("engineStatus");
  const dropzone = document.getElementById("dropzone");
  const fileInput = document.getElementById("fileInput");
  const queueHeader = document.getElementById("queueHeader");
  const queueCount = document.getElementById("queueCount");
  const convertedCount = document.getElementById("convertedCount");
  const queueList = document.getElementById("queueList");
  const emptyHint = document.getElementById("emptyHint");
  const downloadAllBtn = document.getElementById("downloadAllBtn");
  const clearAllBtn = document.getElementById("clearAllBtn");
  const convertBtn = document.getElementById("convertBtn");
  const convertHint = document.getElementById("convertHint");

  const qualityRange = document.getElementById("qualityRange");
  const qualityValue = document.getElementById("qualityValue");
  const qualityChips = document.querySelectorAll("[data-quality]");

  const resizeModeBtns = document.querySelectorAll("#resizeModeGroup .seg-btn");
  const resizeLongEdge = document.getElementById("resizeLongEdge");
  const resizePercent = document.getElementById("resizePercent");
  const resizeCustom = document.getElementById("resizeCustom");
  const maxLongEdgeInput = document.getElementById("maxLongEdgeInput");
  const edgeChips = document.querySelectorAll("[data-edge]");
  const scalePercentRange = document.getElementById("scalePercentRange");
  const scalePercentValue = document.getElementById("scalePercentValue");
  const customWidth = document.getElementById("customWidth");
  const customHeight = document.getElementById("customHeight");

  const wbBtns = document.querySelectorAll("#wbModeGroup .seg-btn");
  const beautyRange = document.getElementById("beautyRange");
  const beautyValue = document.getElementById("beautyValue");
  const beautyPctValue = document.getElementById("beautyPctValue");
  const beautyChips = document.querySelectorAll("[data-beauty]");
  const skinToneBtns = document.querySelectorAll("#skinToneGroup .seg-btn");
  const eyeBrightRange = document.getElementById("eyeBrightRange");
  const eyeBrightValue = document.getElementById("eyeBrightValue");
  const reshapeSummary = document.getElementById("reshapeSummary");
  const reshapeChips = document.querySelectorAll("[data-reshape]");
  const slimFaceRange = document.getElementById("slimFaceRange");
  const slimFaceValue = document.getElementById("slimFaceValue");
  const bigEyesRange = document.getElementById("bigEyesRange");
  const bigEyesValue = document.getElementById("bigEyesValue");
  const chinReshapeRange = document.getElementById("chinReshapeRange");
  const chinReshapeValue = document.getElementById("chinReshapeValue");
  const slimNoseRange = document.getElementById("slimNoseRange");
  const slimNoseValue = document.getElementById("slimNoseValue");
  const keepExifToggle = document.getElementById("keepExifToggle");
  const stripGpsToggle = document.getElementById("stripGpsToggle");
  const stripGpsRow = document.getElementById("stripGpsRow");

  const previewModal = document.getElementById("previewModal");
  const modalTitle = document.getElementById("modalTitle");
  const modalSubtitle = document.getElementById("modalSubtitle");
  const modalImage = document.getElementById("modalImage");
  const modalExifList = document.getElementById("modalExifList");
  const modalDownloadBtn = document.getElementById("modalDownloadBtn");
  const closeModalBtn = document.getElementById("closeModalBtn");
  const toastEl = document.getElementById("toast");

  let toastTimer = null;

  function showToast(msg) {
    toastEl.textContent = msg;
    toastEl.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => {
      toastEl.hidden = true;
    }, 3000);
  }

  function formatBytes(bytes) {
    if (!bytes && bytes !== 0) return "-";
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }

  function makeUid() {
    return Math.random().toString(36).slice(2, 10);
  }

  // Health check
  async function checkHealth() {
    try {
      const res = await fetch("/api/health");
      const data = await res.json();
      const exifLabel = data.exiftool_available ? "ExifTool 就绪" : "内置 EXIF 引擎";
      engineStatus.textContent = `LibRaw · 478点美颜 · ${exifLabel}`;
    } catch {
      engineStatus.textContent = "后端未连接";
    }
  }

  const ALL_RAW_EXTS = [
    ".nef", ".nrw",
    ".cr2", ".cr3", ".crw",
    ".arw", ".sr2", ".srf",
    ".raf",
    ".orf",
    ".rw2",
    ".dng",
    ".pef",
    ".rwl",
    ".srw",
    ".3fr", ".iiq",
  ];

  // Add files
  function addFiles(fileList) {
    let rejected = 0;

    Array.from(fileList).forEach((file) => {
      const lower = file.name.toLowerCase();
      if (!ALL_RAW_EXTS.some((ext) => lower.endsWith(ext))) {
        rejected += 1;
        return;
      }
      state.files.push({
        uid: makeUid(),
        file,
        status: "pending",
        result: null,
        error: null,
      });
    });

    if (rejected > 0) {
      showToast(`已跳过 ${rejected} 个不支持的文件（支持 NEF/CR2/CR3/ARW/RAF/ORF/RW2/DNG 等相机 RAW）`);
    }
    renderQueue();
  }

  // Render queue
  function renderQueue() {
    const total = state.files.length;
    const doneItems = state.files.filter((f) => f.status === "done");
    const pendingItems = state.files.filter((f) => f.status === "pending" || f.status === "error");

    queueHeader.hidden = total === 0;
    emptyHint.hidden = total > 0;
    queueCount.textContent = `${total} 张照片`;
    convertedCount.textContent = `已转换 ${doneItems.length}`;
    downloadAllBtn.disabled = doneItems.length === 0;

    if (state.isConverting) {
      convertBtn.disabled = true;
      convertBtn.textContent = "正在转换…";
      convertHint.textContent = "正在使用 LibRaw 解码并写入 EXIF…";
    } else if (total === 0) {
      convertBtn.disabled = true;
      convertBtn.textContent = "开始转换";
      convertHint.textContent = "请先添加相机 RAW 文件（NEF/CR2/CR3/ARW/RAF/DNG 等）";
    } else if (pendingItems.length > 0) {
      convertBtn.disabled = false;
      convertBtn.textContent = `开始转换 (${pendingItems.length} 张)`;
      convertHint.textContent = "按右侧参数转换队列中的 RAW 文件";
    } else {
      convertBtn.disabled = false;
      convertBtn.textContent = "按当前参数重新转换";
      convertHint.textContent = "修改画质或尺寸后可一键重新导出";
    }

    // Remove existing cards
    queueList.querySelectorAll(".file-card").forEach((el) => el.remove());

    state.files.forEach((entry) => {
      const card = document.createElement("div");
      card.className = "file-card";
      card.dataset.uid = entry.uid;

      const ext = entry.file.name.split(".").pop().toUpperCase();
      const thumbBox = document.createElement("div");
      thumbBox.className = "thumb-box" + (entry.status === "done" ? " clickable" : "");

      if (entry.status === "done" && entry.result) {
        const img = document.createElement("img");
        img.src = entry.result.preview_url;
        img.alt = entry.result.output_filename;
        thumbBox.appendChild(img);
        thumbBox.title = "点击查看大图与 EXIF";
        thumbBox.addEventListener("click", () => openModal(entry));
      } else {
        const badge = document.createElement("span");
        badge.className = "thumb-ext";
        badge.textContent = ext;
        thumbBox.appendChild(badge);
      }

      const meta = document.createElement("div");
      meta.className = "file-meta";

      const titleRow = document.createElement("div");
      titleRow.className = "file-title-row";

      const nameEl = document.createElement("span");
      nameEl.className = "file-name";
      nameEl.textContent = entry.file.name;
      nameEl.title = entry.file.name;

      const statusTag = document.createElement("span");
      statusTag.className = `status-tag ${entry.status}`;
      const statusLabels = {
        pending: "待转换",
        processing: "转换中…",
        done: "已完成",
        error: "失败",
      };
      statusTag.textContent = statusLabels[entry.status];

      titleRow.append(nameEl, statusTag);
      meta.appendChild(titleRow);

      const subRow = document.createElement("div");
      subRow.className = "file-sub";

      if (entry.status === "done" && entry.result) {
        const r = entry.result;
        const dims = `${r.output_dimensions.width}×${r.output_dimensions.height}`;
        const sizeStr = `${formatBytes(r.original_size)} → ${formatBytes(r.output_size)}`;
        const exifBadge = r.exif_preserved ? "EXIF 已保留" : "无 EXIF";
        const toneText = TONE_LABELS[r.skin_tone] || "清透冷白";
        const beautyBadge =
          r.beauty_level > 0 || r.eye_bright > 0
            ? `<span>美颜 ${r.beauty_level}% · ${toneText}</span>`
            : "";
        const sculptBadge =
          r.slim_face || r.chin_reshape || r.big_eyes || r.slim_nose
            ? `<span>骨相重塑</span>`
            : "";
        subRow.innerHTML = `<span>${dims}</span><span>${sizeStr}</span><span>${exifBadge}</span>${beautyBadge}${sculptBadge}`;
        meta.appendChild(subRow);

        const ex = r.exif || {};
        const parts = [
          ex.model,
          ex.focal_length,
          ex.aperture,
          ex.shutter_speed,
          ex.iso ? `ISO ${ex.iso}` : null,
        ].filter(Boolean);
        if (parts.length > 0) {
          const strip = document.createElement("div");
          strip.className = "exif-strip";
          strip.textContent = parts.join(" · ");
          meta.appendChild(strip);
        }
      } else {
        subRow.textContent = formatBytes(entry.file.size);
        meta.appendChild(subRow);
      }

      if (entry.status === "error" && entry.error) {
        const errEl = document.createElement("div");
        errEl.className = "file-error";
        errEl.textContent = entry.error;
        meta.appendChild(errEl);
      }

      const actions = document.createElement("div");
      actions.className = "file-actions";

      if (entry.status === "done" && entry.result) {
        const previewBtn = document.createElement("button");
        previewBtn.type = "button";
        previewBtn.className = "btn btn-secondary btn-sm";
        previewBtn.textContent = "预览";
        previewBtn.addEventListener("click", () => openModal(entry));

        const dlLink = document.createElement("a");
        dlLink.className = "btn btn-primary btn-sm";
        dlLink.href = entry.result.download_url;
        dlLink.download = entry.result.output_filename;
        dlLink.textContent = "下载";

        actions.append(previewBtn, dlLink);
      }

      const removeBtn = document.createElement("button");
      removeBtn.type = "button";
      removeBtn.className = "icon-btn";
      removeBtn.title = "移除";
      removeBtn.setAttribute("aria-label", `移除 ${entry.file.name}`);
      removeBtn.innerHTML = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>`;
      removeBtn.addEventListener("click", () => removeEntry(entry.uid));
      actions.appendChild(removeBtn);

      card.append(thumbBox, meta, actions);
      queueList.appendChild(card);
    });
  }

  async function removeEntry(uid) {
    const idx = state.files.findIndex((f) => f.uid === uid);
    if (idx === -1) return;
    const [removed] = state.files.splice(idx, 1);
    if (removed.result && removed.result.id) {
      fetch(`/api/item/${removed.result.id}`, { method: "DELETE" }).catch(() => {});
    }
    renderQueue();
  }

  // Convert queue
  async function convertQueue() {
    if (state.isConverting || state.files.length === 0) return;

    const hasPending = state.files.some((f) => f.status === "pending" || f.status === "error");
    const targets = hasPending
      ? state.files.filter((f) => f.status === "pending" || f.status === "error")
      : state.files;

    state.isConverting = true;
    renderQueue();

    let successCount = 0;
    for (const entry of targets) {
      entry.status = "processing";
      entry.error = null;
      renderQueue();

      const fd = new FormData();
      fd.append("file", entry.file);
      fd.append("quality", String(state.quality));
      fd.append("resize_mode", state.resizeMode);
      if (state.resizeMode === "long_edge") {
        fd.append("max_long_edge", String(state.maxLongEdge));
      } else if (state.resizeMode === "percent") {
        fd.append("scale_percent", String(state.scalePercent));
      } else if (state.resizeMode === "custom") {
        if (state.customWidth) fd.append("width", String(state.customWidth));
        if (state.customHeight) fd.append("height", String(state.customHeight));
      }
      fd.append("keep_exif", String(state.keepExif));
      fd.append("strip_gps", String(state.stripGps));
      fd.append("wb_mode", state.wbMode);
      fd.append("beauty_level", String(state.beautyLevel));
      fd.append("skin_tone", state.skinTone);
      fd.append("eye_bright", String(state.eyeBright));
      fd.append("slim_face", String(state.slimFace));
      fd.append("big_eyes", String(state.bigEyes));
      fd.append("chin_reshape", String(state.chinReshape));
      fd.append("slim_nose", String(state.slimNose));

      try {
        const res = await fetch("/api/convert", { method: "POST", body: fd });
        const data = await res.json();
        if (!res.ok) {
          throw new Error(data.detail || "转换失败");
        }
        entry.status = "done";
        entry.result = data;
        successCount += 1;
      } catch (err) {
        entry.status = "error";
        entry.error = err.message || "转换出错";
      }
      renderQueue();
    }

    state.isConverting = false;
    renderQueue();
    if (successCount > 0) {
      showToast(`已完成 ${successCount} 张照片转换`);
    }
  }

  // ZIP Download
  async function downloadAllZip() {
    const ids = state.files
      .filter((f) => f.status === "done" && f.result)
      .map((f) => f.result.id);
    if (ids.length === 0) return;

    downloadAllBtn.disabled = true;
    downloadAllBtn.textContent = "打包中…";
    try {
      const res = await fetch("/api/download-zip", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ids }),
      });
      if (!res.ok) throw new Error("打包失败");
      const blob = await res.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = "nikon_converted_jpegs.zip";
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
    } catch (err) {
      showToast(err.message || "ZIP 打包失败");
    } finally {
      downloadAllBtn.textContent = "打包下载 ZIP";
      downloadAllBtn.disabled = false;
    }
  }

  // Lightbox Modal
  function openModal(entry) {
    if (!entry.result) return;
    const r = entry.result;
    const ex = r.exif || {};

    modalTitle.textContent = r.output_filename;
    modalSubtitle.textContent = `${r.output_dimensions.width} × ${r.output_dimensions.height} · ${formatBytes(r.output_size)} · 耗时 ${r.duration_ms}ms`;
    modalImage.src = r.preview_url;
    modalDownloadBtn.href = r.download_url;
    modalDownloadBtn.download = r.output_filename;

    const rows = [
      ["相机品牌", ex.make],
      ["相机型号", ex.model],
      ["镜头", ex.lens],
      ["焦距", ex.focal_length],
      ["光圈", ex.aperture],
      ["快门速度", ex.shutter_speed],
      ["ISO", ex.iso],
      ["曝光补偿", ex.exposure_bias],
      ["测光模式", ex.metering_mode],
      ["白平衡", ex.white_balance],
      ["色彩空间", ex.color_space],
      ["拍摄时间", ex.date_taken],
      ["原图尺寸", `${r.original_dimensions.width} × ${r.original_dimensions.height}`],
      ["输出尺寸", `${r.output_dimensions.width} × ${r.output_dimensions.height}`],
      [
        "超级美颜",
        r.beauty_level > 0 || r.eye_bright > 0
          ? `磨皮 ${r.beauty_level}% · ${TONE_LABELS[r.skin_tone] || "清透冷白"} · 亮眼美唇 ${r.eye_bright || 0}%`
          : "关闭",
      ],
      [
        "骨相重塑",
        r.slim_face || r.big_eyes || r.chin_reshape || r.slim_nose
          ? `瘦脸 ${r.slim_face}% · V脸 ${r.chin_reshape}% · 大眼 ${r.big_eyes}% · 瘦鼻 ${r.slim_nose}%`
          : "关闭",
      ],
      [
        "识别人脸",
        r.beauty_level || r.eye_bright || r.slim_face || r.big_eyes || r.chin_reshape || r.slim_nose
          ? `${r.faces_detected || 0} 张`
          : null,
      ],
      ["EXIF 写入", r.exif_preserved ? "已保留" : "未写入"],
    ].filter(([, val]) => val !== null && val !== undefined && val !== "");

    modalExifList.innerHTML = "";
    rows.forEach(([label, val]) => {
      const wrap = document.createElement("div");
      wrap.className = "exif-row";
      const dt = document.createElement("dt");
      dt.textContent = label;
      const dd = document.createElement("dd");
      dd.textContent = String(val);
      wrap.append(dt, dd);
      modalExifList.appendChild(wrap);
    });

    previewModal.hidden = false;
  }

  function closeModal() {
    previewModal.hidden = true;
    modalImage.src = "";
  }

  // Event bindings
  dropzone.addEventListener("click", () => fileInput.click());
  dropzone.addEventListener("keydown", (e) => {
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      fileInput.click();
    }
  });

  fileInput.addEventListener("change", (e) => {
    if (e.target.files.length > 0) {
      addFiles(e.target.files);
      fileInput.value = "";
    }
  });

  ["dragenter", "dragover"].forEach((evt) => {
    dropzone.addEventListener(evt, (e) => {
      e.preventDefault();
      dropzone.classList.add("drag-over");
    });
  });

  ["dragleave", "drop"].forEach((evt) => {
    dropzone.addEventListener(evt, (e) => {
      e.preventDefault();
      dropzone.classList.remove("drag-over");
    });
  });

  dropzone.addEventListener("drop", (e) => {
    if (e.dataTransfer && e.dataTransfer.files.length > 0) {
      addFiles(e.dataTransfer.files);
    }
  });

  // Quality controls
  function setQuality(val) {
    state.quality = Number(val);
    qualityRange.value = String(state.quality);
    qualityValue.textContent = String(state.quality);
    qualityChips.forEach((c) => {
      c.classList.toggle("active", Number(c.dataset.quality) === state.quality);
    });
  }

  qualityRange.addEventListener("input", (e) => setQuality(e.target.value));
  qualityChips.forEach((chip) => {
    chip.addEventListener("click", () => setQuality(chip.dataset.quality));
  });

  // Resize controls
  function setResizeMode(mode) {
    state.resizeMode = mode;
    resizeModeBtns.forEach((b) => b.classList.toggle("active", b.dataset.mode === mode));
    resizeLongEdge.hidden = mode !== "long_edge";
    resizePercent.hidden = mode !== "percent";
    resizeCustom.hidden = mode !== "custom";
  }

  resizeModeBtns.forEach((btn) => {
    btn.addEventListener("click", () => setResizeMode(btn.dataset.mode));
  });

  function setLongEdge(val) {
    const n = Math.max(200, Math.min(12000, Number(val) || 2560));
    state.maxLongEdge = n;
    maxLongEdgeInput.value = String(n);
    edgeChips.forEach((c) => c.classList.toggle("active", Number(c.dataset.edge) === n));
  }

  maxLongEdgeInput.addEventListener("change", (e) => setLongEdge(e.target.value));
  edgeChips.forEach((chip) => {
    chip.addEventListener("click", () => setLongEdge(chip.dataset.edge));
  });

  scalePercentRange.addEventListener("input", (e) => {
    state.scalePercent = Number(e.target.value);
    scalePercentValue.textContent = `${state.scalePercent}%`;
  });

  customWidth.addEventListener("input", (e) => {
    state.customWidth = e.target.value.trim();
  });
  customHeight.addEventListener("input", (e) => {
    state.customHeight = e.target.value.trim();
  });

  // White balance
  wbBtns.forEach((btn) => {
    btn.addEventListener("click", () => {
      state.wbMode = btn.dataset.wb;
      wbBtns.forEach((b) => b.classList.toggle("active", b.dataset.wb === state.wbMode));
    });
  });

  // Super Beauty v2.0 controls
  function formatBeautySummary(beauty, eye) {
    if (beauty <= 0 && eye <= 0) return "关闭";
    if (beauty === 35 && eye === 30) return "1档 清透";
    if (beauty === 65 && eye === 55) return "2档 自然";
    if (beauty === 88 && eye === 80) return "3档 精修";
    return `自定义 ${beauty}%`;
  }

  function syncBeautyUi() {
    beautyRange.value = String(state.beautyLevel);
    beautyPctValue.textContent = `${state.beautyLevel}%`;
    eyeBrightRange.value = String(state.eyeBright);
    eyeBrightValue.textContent = `${state.eyeBright}%`;
    beautyValue.textContent = formatBeautySummary(state.beautyLevel, state.eyeBright);

    beautyChips.forEach((c) => {
      const cb = Number(c.dataset.beauty);
      const ce = Number(c.dataset.eye);
      c.classList.toggle("active", cb === state.beautyLevel && ce === state.eyeBright);
    });
    skinToneBtns.forEach((b) => {
      b.classList.toggle("active", b.dataset.tone === state.skinTone);
    });
  }

  beautyRange.addEventListener("input", (e) => {
    state.beautyLevel = Math.max(0, Math.min(100, Number(e.target.value) || 0));
    syncBeautyUi();
  });

  eyeBrightRange.addEventListener("input", (e) => {
    state.eyeBright = Math.max(0, Math.min(100, Number(e.target.value) || 0));
    syncBeautyUi();
  });

  beautyChips.forEach((chip) => {
    chip.addEventListener("click", () => {
      state.beautyLevel = Number(chip.dataset.beauty) || 0;
      state.eyeBright = Number(chip.dataset.eye) || 0;
      syncBeautyUi();
    });
  });

  skinToneBtns.forEach((btn) => {
    btn.addEventListener("click", () => {
      state.skinTone = btn.dataset.tone || "clear";
      syncBeautyUi();
    });
  });

  // Craniofacial sculpting controls
  const RESHAPE_PRESETS = {
    off: { slim: 0, chin: 0, eyes: 0, nose: 0, label: "关闭" },
    natural: { slim: 32, chin: 28, eyes: 20, nose: 25, label: "自然骨相" },
    studio: { slim: 58, chin: 50, eyes: 32, nose: 40, label: "上镜小V脸" },
    idol: { slim: 78, chin: 68, eyes: 48, nose: 55, label: "次元精致" },
  };

  function matchReshapePreset() {
    for (const [key, p] of Object.entries(RESHAPE_PRESETS)) {
      if (
        state.slimFace === p.slim &&
        state.chinReshape === p.chin &&
        state.bigEyes === p.eyes &&
        state.slimNose === p.nose
      ) {
        return key;
      }
    }
    return null;
  }

  function syncReshapeUi() {
    slimFaceRange.value = String(state.slimFace);
    slimFaceValue.textContent = `${state.slimFace}%`;
    bigEyesRange.value = String(state.bigEyes);
    bigEyesValue.textContent = `${state.bigEyes}%`;
    chinReshapeRange.value = String(state.chinReshape);
    chinReshapeValue.textContent = `${state.chinReshape}%`;
    slimNoseRange.value = String(state.slimNose);
    slimNoseValue.textContent = `${state.slimNose}%`;

    const matched = matchReshapePreset();
    reshapeSummary.textContent = matched ? RESHAPE_PRESETS[matched].label : "自定义";

    reshapeChips.forEach((c) => {
      c.classList.toggle("active", c.dataset.reshape === matched);
    });
  }

  reshapeChips.forEach((chip) => {
    chip.addEventListener("click", () => {
      const p = RESHAPE_PRESETS[chip.dataset.reshape];
      if (!p) return;
      state.slimFace = p.slim;
      state.chinReshape = p.chin;
      state.bigEyes = p.eyes;
      state.slimNose = p.nose;
      syncReshapeUi();
    });
  });

  slimFaceRange.addEventListener("input", (e) => {
    state.slimFace = Number(e.target.value);
    syncReshapeUi();
  });
  bigEyesRange.addEventListener("input", (e) => {
    state.bigEyes = Number(e.target.value);
    syncReshapeUi();
  });
  chinReshapeRange.addEventListener("input", (e) => {
    state.chinReshape = Number(e.target.value);
    syncReshapeUi();
  });
  slimNoseRange.addEventListener("input", (e) => {
    state.slimNose = Number(e.target.value);
    syncReshapeUi();
  });

  // EXIF toggles
  keepExifToggle.addEventListener("change", () => {
    state.keepExif = keepExifToggle.checked;
    stripGpsToggle.disabled = !state.keepExif;
    stripGpsRow.classList.toggle("disabled", !state.keepExif);
  });

  stripGpsToggle.addEventListener("change", () => {
    state.stripGps = stripGpsToggle.checked;
  });

  // Action buttons
  convertBtn.addEventListener("click", convertQueue);
  downloadAllBtn.addEventListener("click", downloadAllZip);
  clearAllBtn.addEventListener("click", () => {
    state.files.forEach((f) => {
      if (f.result && f.result.id) {
        fetch(`/api/item/${f.result.id}`, { method: "DELETE" }).catch(() => {});
      }
    });
    state.files = [];
    renderQueue();
  });

  closeModalBtn.addEventListener("click", closeModal);
  previewModal.addEventListener("click", (e) => {
    if (e.target === previewModal) closeModal();
  });

  // =========================================================================
  // Folder Quick Preview Gallery & Fast Keyboard Lightbox
  // =========================================================================
  const folderInput = document.getElementById("folderInput");
  const pickFolderBtn = document.getElementById("pickFolderBtn");
  const folderGallery = document.getElementById("folderGallery");
  const folderNameTitle = document.getElementById("folderNameTitle");
  const folderStats = document.getElementById("folderStats");
  const folderFilterBtns = document.querySelectorAll("#folderFilterGroup .seg-btn");
  const folderSelectAllBtn = document.getElementById("folderSelectAllBtn");
  const folderAddSelectedBtn = document.getElementById("folderAddSelectedBtn");
  const closeFolderBtn = document.getElementById("closeFolderBtn");
  const folderGrid = document.getElementById("folderGrid");

  const folderViewerModal = document.getElementById("folderViewerModal");
  const folderViewerTitle = document.getElementById("folderViewerTitle");
  const folderViewerSubtitle = document.getElementById("folderViewerSubtitle");
  const folderViewerImg = document.getElementById("folderViewerImg");
  const folderViewerLoading = document.getElementById("folderViewerLoading");
  const folderViewerToggleBtn = document.getElementById("folderViewerToggleBtn");
  const closeFolderViewerBtn = document.getElementById("closeFolderViewerBtn");
  const folderPrevBtn = document.getElementById("folderPrevBtn");
  const folderNextBtn = document.getElementById("folderNextBtn");

  const RAW_EXTS = ALL_RAW_EXTS;
  const STD_IMG_EXTS = [".jpg", ".jpeg", ".png", ".webp"];

  const folderState = {
    folderName: "",
    items: [], // { uid, file, ext, isRaw, selected, thumbUrl, fullUrl, loadingThumb, failedThumb }
    filter: "all", // all | raw | img
    viewerIndex: -1,
    viewerToken: 0,
  };

  let thumbObserver = null;
  let activeThumbFetches = 0;
  const thumbQueue = [];

  function revokeFolderUrls() {
    folderState.items.forEach((item) => {
      if (item.thumbUrl) URL.revokeObjectURL(item.thumbUrl);
      if (item.fullUrl && item.fullUrl !== item.thumbUrl) URL.revokeObjectURL(item.fullUrl);
    });
    thumbQueue.length = 0;
    if (thumbObserver) {
      thumbObserver.disconnect();
      thumbObserver = null;
    }
  }

  function getFilteredFolderItems() {
    if (folderState.filter === "raw") return folderState.items.filter((i) => i.isRaw);
    if (folderState.filter === "img") return folderState.items.filter((i) => !i.isRaw);
    return folderState.items;
  }

  function pumpThumbQueue() {
    while (activeThumbFetches < 3 && thumbQueue.length > 0) {
      const { item, imgEl, placeholderEl } = thumbQueue.shift();
      if (item.thumbUrl || item.failedThumb) continue;
      activeThumbFetches += 1;
      item.loadingThumb = true;

      const fd = new FormData();
      fd.append("file", item.file);
      fd.append("max_edge", "420");

      fetch("/api/preview-raw", { method: "POST", body: fd })
        .then((res) => {
          if (!res.ok) throw new Error("preview failed");
          return res.blob();
        })
        .then((blob) => {
          const url = URL.createObjectURL(blob);
          item.thumbUrl = url;
          if (imgEl && imgEl.isConnected) {
            imgEl.src = url;
            imgEl.hidden = false;
            if (placeholderEl) placeholderEl.hidden = true;
          }
        })
        .catch(() => {
          item.failedThumb = true;
          if (placeholderEl && placeholderEl.isConnected) {
            placeholderEl.textContent = "无法预览";
          }
        })
        .finally(() => {
          item.loadingThumb = false;
          activeThumbFetches -= 1;
          pumpThumbQueue();
        });
    }
  }

  function updateFolderHeaderStats() {
    const total = folderState.items.length;
    const rawItems = folderState.items.filter((i) => i.isRaw);
    const selectedRaw = rawItems.filter((i) => i.selected);
    folderNameTitle.textContent = folderState.folderName || "文件夹预览";
    folderStats.textContent = `共 ${total} 张 · RAW ${rawItems.length} 张`;
    folderAddSelectedBtn.textContent = `加入转换 (${selectedRaw.length})`;
    folderAddSelectedBtn.disabled = selectedRaw.length === 0;
    folderSelectAllBtn.disabled = rawItems.length === 0;
    folderSelectAllBtn.textContent =
      rawItems.length > 0 && selectedRaw.length === rawItems.length ? "取消全选" : "全选 RAW";
  }

  function renderFolderGrid() {
    if (thumbObserver) {
      thumbObserver.disconnect();
      thumbObserver = null;
    }
    thumbQueue.length = 0;
    folderGrid.innerHTML = "";
    updateFolderHeaderStats();

    const visible = getFilteredFolderItems();
    if (visible.length === 0) {
      const empty = document.createElement("div");
      empty.className = "empty-hint";
      empty.style.gridColumn = "1 / -1";
      empty.textContent = "当前筛选条件下没有图片。";
      folderGrid.appendChild(empty);
      return;
    }

    thumbObserver = new IntersectionObserver(
      (entries) => {
        entries.forEach((ent) => {
          if (!ent.isIntersecting) return;
          const tile = ent.target;
          thumbObserver.unobserve(tile);
          const item = tile._folderItem;
          if (!item || item.thumbUrl || item.loadingThumb || item.failedThumb) return;
          if (!item.isRaw) {
            item.thumbUrl = URL.createObjectURL(item.file);
            item.fullUrl = item.thumbUrl;
            tile._imgEl.src = item.thumbUrl;
            tile._imgEl.hidden = false;
            tile._placeholderEl.hidden = true;
          } else {
            thumbQueue.push({ item, imgEl: tile._imgEl, placeholderEl: tile._placeholderEl });
            pumpThumbQueue();
          }
        });
      },
      { root: folderGrid, rootMargin: "220px" }
    );

    visible.forEach((item, visibleIdx) => {
      const tile = document.createElement("div");
      tile.className = "folder-tile" + (item.selected ? " selected" : "");
      tile.dataset.uid = item.uid;

      const wrap = document.createElement("div");
      wrap.className = "folder-thumb-wrap";

      const img = document.createElement("img");
      img.alt = item.file.name;
      img.loading = "lazy";

      const placeholder = document.createElement("span");
      placeholder.className = "folder-thumb-placeholder";
      placeholder.textContent = item.isRaw ? "加载缩略图…" : "加载中…";

      if (item.thumbUrl) {
        img.src = item.thumbUrl;
        placeholder.hidden = true;
      } else {
        img.hidden = true;
      }

      const badge = document.createElement("span");
      badge.className = "folder-badge" + (item.isRaw ? " raw" : "");
      badge.textContent = item.ext.replace(".", "").toUpperCase();

      wrap.append(img, placeholder, badge);

      if (item.isRaw) {
        const checkBtn = document.createElement("button");
        checkBtn.type = "button";
        checkBtn.className = "folder-check";
        checkBtn.title = "勾选加入转换队列";
        checkBtn.textContent = item.selected ? "✓" : "";
        checkBtn.addEventListener("click", (ev) => {
          ev.stopPropagation();
          item.selected = !item.selected;
          tile.classList.toggle("selected", item.selected);
          checkBtn.textContent = item.selected ? "✓" : "";
          updateFolderHeaderStats();
        });
        wrap.appendChild(checkBtn);
      }

      const cap = document.createElement("div");
      cap.className = "folder-tile-caption";
      cap.textContent = item.file.name;
      cap.title = item.file.name;

      tile.append(wrap, cap);
      tile.addEventListener("click", () => openFolderViewer(visibleIdx));

      tile._folderItem = item;
      tile._imgEl = img;
      tile._placeholderEl = placeholder;
      folderGrid.appendChild(tile);

      if (!item.thumbUrl && !item.failedThumb) {
        thumbObserver.observe(tile);
      }
    });
  }

  function loadFolderFiles(fileList) {
    const allFiles = Array.from(fileList || []);
    const matched = allFiles.filter((f) => {
      const lower = f.name.toLowerCase();
      return RAW_EXTS.some((e) => lower.endsWith(e)) || STD_IMG_EXTS.some((e) => lower.endsWith(e));
    });

    if (matched.length === 0) {
      showToast("该文件夹中未找到图片（支持 .NEF / .NRW / .JPG / .PNG / .WEBP）");
      return;
    }

    matched.sort((a, b) => a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: "base" }));

    revokeFolderUrls();
    const relPath = matched[0].webkitRelativePath || "";
    folderState.folderName = relPath.includes("/") ? relPath.split("/")[0] : "已选文件夹";
    folderState.filter = "all";
    folderFilterBtns.forEach((b) => b.classList.toggle("active", b.dataset.filter === "all"));
    folderState.items = matched.map((file) => {
      const dotIdx = file.name.lastIndexOf(".");
      const ext = dotIdx >= 0 ? file.name.slice(dotIdx).toLowerCase() : "";
      const isRaw = RAW_EXTS.includes(ext);
      return {
        uid: makeUid(),
        file,
        ext,
        isRaw,
        selected: false,
        thumbUrl: null,
        fullUrl: null,
        loadingThumb: false,
        failedThumb: false,
      };
    });

    folderGallery.hidden = false;
    renderFolderGrid();
    showToast(`已载入文件夹「${folderState.folderName}」共 ${matched.length} 张图片`);
  }

  function openFolderViewer(visibleIdx) {
    const visible = getFilteredFolderItems();
    if (visibleIdx < 0 || visibleIdx >= visible.length) return;
    folderState.viewerIndex = visibleIdx;
    const item = visible[visibleIdx];
    const token = ++folderState.viewerToken;

    folderViewerTitle.textContent = item.file.name;
    folderViewerSubtitle.textContent = `第 ${visibleIdx + 1} / ${visible.length} 张 · ${formatBytes(item.file.size)} · ${item.ext.replace(".", "").toUpperCase()} · 方向键 ← / → 快速切图`;
    folderPrevBtn.disabled = visibleIdx <= 0;
    folderNextBtn.disabled = visibleIdx >= visible.length - 1;

    if (item.isRaw) {
      folderViewerToggleBtn.hidden = false;
      folderViewerToggleBtn.textContent = item.selected ? "✓ 已勾选加入转换" : "勾选加入转换";
      folderViewerToggleBtn.classList.toggle("btn-primary", item.selected);
      folderViewerToggleBtn.classList.toggle("btn-secondary", !item.selected);
    } else {
      folderViewerToggleBtn.hidden = true;
    }

    folderViewerModal.hidden = false;

    if (!item.isRaw) {
      if (!item.fullUrl) {
        item.fullUrl = item.thumbUrl || URL.createObjectURL(item.file);
        item.thumbUrl = item.fullUrl;
      }
      folderViewerImg.src = item.fullUrl;
      folderViewerLoading.hidden = true;
      return;
    }

    // RAW file: show thumb immediately if ready, then upgrade to crisp 1600px embedded JPEG
    if (item.fullUrl) {
      folderViewerImg.src = item.fullUrl;
      folderViewerLoading.hidden = true;
      return;
    }

    folderViewerImg.src = item.thumbUrl || "";
    folderViewerLoading.hidden = false;

    const fd = new FormData();
    fd.append("file", item.file);
    fd.append("max_edge", "1600");
    fetch("/api/preview-raw", { method: "POST", body: fd })
      .then((res) => {
        if (!res.ok) throw new Error("full preview failed");
        return res.blob();
      })
      .then((blob) => {
        const url = URL.createObjectURL(blob);
        item.fullUrl = url;
        if (folderState.viewerToken === token && !folderViewerModal.hidden) {
          folderViewerImg.src = url;
        }
      })
      .catch(() => {
        if (folderState.viewerToken === token) {
          showToast("无法提取该 RAW 的高清预览");
        }
      })
      .finally(() => {
        if (folderState.viewerToken === token) {
          folderViewerLoading.hidden = true;
        }
      });
  }

  function closeFolderViewer() {
    folderViewerModal.hidden = true;
    folderViewerImg.src = "";
    folderState.viewerIndex = -1;
  }

  pickFolderBtn.addEventListener("click", (e) => {
    e.stopPropagation();
    folderInput.click();
  });

  folderInput.addEventListener("change", (e) => {
    if (e.target.files && e.target.files.length > 0) {
      loadFolderFiles(e.target.files);
      folderInput.value = "";
    }
  });

  folderFilterBtns.forEach((btn) => {
    btn.addEventListener("click", () => {
      folderState.filter = btn.dataset.filter || "all";
      folderFilterBtns.forEach((b) => b.classList.toggle("active", b.dataset.filter === folderState.filter));
      renderFolderGrid();
    });
  });

  folderSelectAllBtn.addEventListener("click", () => {
    const rawItems = folderState.items.filter((i) => i.isRaw);
    const allSelected = rawItems.length > 0 && rawItems.every((i) => i.selected);
    rawItems.forEach((i) => {
      i.selected = !allSelected;
    });
    renderFolderGrid();
  });

  folderAddSelectedBtn.addEventListener("click", () => {
    const chosen = folderState.items.filter((i) => i.isRaw && i.selected).map((i) => i.file);
    if (chosen.length === 0) return;
    addFiles(chosen);
    showToast(`已将选中的 ${chosen.length} 张 RAW 加入转换队列`);
  });

  closeFolderBtn.addEventListener("click", () => {
    folderGallery.hidden = true;
    revokeFolderUrls();
    folderState.items = [];
    folderGrid.innerHTML = "";
  });

  folderViewerToggleBtn.addEventListener("click", () => {
    const visible = getFilteredFolderItems();
    const item = visible[folderState.viewerIndex];
    if (!item || !item.isRaw) return;
    item.selected = !item.selected;
    folderViewerToggleBtn.textContent = item.selected ? "✓ 已勾选加入转换" : "勾选加入转换";
    folderViewerToggleBtn.classList.toggle("btn-primary", item.selected);
    folderViewerToggleBtn.classList.toggle("btn-secondary", !item.selected);
    const tile = folderGrid.querySelector(`.folder-tile[data-uid="${item.uid}"]`);
    if (tile) {
      tile.classList.toggle("selected", item.selected);
      const chk = tile.querySelector(".folder-check");
      if (chk) chk.textContent = item.selected ? "✓" : "";
    }
    updateFolderHeaderStats();
  });

  folderPrevBtn.addEventListener("click", () => openFolderViewer(folderState.viewerIndex - 1));
  folderNextBtn.addEventListener("click", () => openFolderViewer(folderState.viewerIndex + 1));
  closeFolderViewerBtn.addEventListener("click", closeFolderViewer);
  folderViewerModal.addEventListener("click", (e) => {
    if (e.target === folderViewerModal) closeFolderViewer();
  });

  document.addEventListener("keydown", (e) => {
    if (!folderViewerModal.hidden) {
      if (e.key === "Escape") closeFolderViewer();
      else if (e.key === "ArrowLeft") openFolderViewer(folderState.viewerIndex - 1);
      else if (e.key === "ArrowRight") openFolderViewer(folderState.viewerIndex + 1);
      else if (e.key === " ") {
        e.preventDefault();
        folderViewerToggleBtn.click();
      }
      return;
    }
    if (e.key === "Escape" && !previewModal.hidden) closeModal();
  });

  checkHealth();
  renderQueue();
})();

