(function () {
  "use strict";

  const hasNative = typeof window.NetPulseNative !== "undefined";

  // ===================== APP STATE =====================
  const state = {
    activeTab: "test",
    theme: localStorage.getItem("np_theme") || "dark",
    unit: localStorage.getItem("np_unit") || "Mbps", // Mbps | MB/s
    testMode: "full",
    isTesting: false,
    netInfo: {},
    dlWave: [],
    ulWave: [],
    liveTraffic: [], // last 60 seconds [{ts, rx, tx}]
    savedTimeline: [],
    timelineRangeMin: 15,
    chartRangeHours: 168,
    chartConnFilter: "all",
    trendMetric: "speed", // speed | latency
    historyRecords: [],
    chartRecords: [],
    stats: null,
    selectedRecordId: null,
    gaugeDisplayMbps: 0,
    gaugeTargetMbps: 0,
    gaugePhase: "idle"
  };

  // ===================== HELPERS =====================
  const $ = (id) => document.getElementById(id);

  function convSpeed(mbps) {
    const v = Number(mbps) || 0;
    return state.unit === "MB/s" ? v / 8 : v;
  }

  function fmtSpeed(mbps, decimals) {
    const v = convSpeed(mbps);
    const d = decimals !== undefined ? decimals : (v >= 100 ? 1 : 2);
    return v.toFixed(d);
  }

  function unitLabel() {
    return state.unit === "MB/s" ? "MB/s" : "Mbps";
  }

  function fmtDateTime(ts) {
    const d = new Date(ts);
    const pad = (n) => (n < 10 ? "0" + n : "" + n);
    return (
      d.getFullYear() + "-" + pad(d.getMonth() + 1) + "-" + pad(d.getDate()) +
      "  " + pad(d.getHours()) + ":" + pad(d.getMinutes()) + ":" + pad(d.getSeconds())
    );
  }

  function fmtShortTime(ts) {
    const d = new Date(ts);
    const pad = (n) => (n < 10 ? "0" + n : "" + n);
    return pad(d.getHours()) + ":" + pad(d.getMinutes());
  }

  function fmtShortDate(ts) {
    const d = new Date(ts);
    const pad = (n) => (n < 10 ? "0" + n : "" + n);
    return pad(d.getMonth() + 1) + "/" + pad(d.getDate()) + " " + pad(d.getHours()) + ":" + pad(d.getMinutes());
  }

  function qualityMeta(score) {
    if (score >= 80) return { label: "ممتاز", cls: "exc", color: "#10B981" };
    if (score >= 60) return { label: "جيد جداً", cls: "good", color: "#38BDF8" };
    if (score >= 40) return { label: "متوسط", cls: "fair", color: "#F59E0B" };
    return { label: "ضعيف", cls: "poor", color: "#EF4444" };
  }

  function testTypeLabel(t) {
    if (t === "auto") return "تلقائي";
    if (t === "quick") return "سريع";
    return "شامل";
  }

  let toastTimer = null;
  function showToast(msg) {
    const el = $("toastBanner");
    el.textContent = msg;
    el.classList.add("show");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.remove("show"), 3000);
  }

  function safeJsonParse(str, fallback) {
    try {
      return JSON.parse(str);
    } catch (e) {
      return fallback;
    }
  }

  function escapeHtml(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  // ===================== THEME & UNIT =====================
  function applyTheme(theme) {
    state.theme = theme;
    document.documentElement.setAttribute("data-theme", theme);
    localStorage.setItem("np_theme", theme);
    $("themeToggleBtn").textContent = theme === "dark" ? "☀️" : "🌙";
    if (hasNative && NetPulseNative.setThemeColors) {
      if (theme === "dark") {
        NetPulseNative.setThemeColors("#070D1A", "#0A1224");
      } else {
        NetPulseNative.setThemeColors("#FFFFFF", "#FFFFFF");
      }
    }
    redrawVisibleCharts();
  }

  function applyUnit(unit) {
    state.unit = unit;
    localStorage.setItem("np_unit", unit);
    $("unitToggleBtn").textContent = unit;
    $("gaugeUnitLabel").textContent = unit;
    document.querySelectorAll(".unit-text").forEach((el) => (el.textContent = unit));
    refreshAllData();
  }

  // ===================== SVG SPEEDOMETER GAUGE =====================
  const GAUGE_STOPS = [0, 5, 15, 30, 50, 100, 250, 500, 1000];
  const CX = 140, CY = 145, R = 104, START_DEG = -130, END_DEG = 130;

  function polarToCartesian(cx, cy, r, degFromTop) {
    const rad = ((degFromTop - 90) * Math.PI) / 180;
    return { x: cx + r * Math.cos(rad), y: cy + r * Math.sin(rad) };
  }

  function describeArc(cx, cy, r, startAngle, endAngle) {
    const start = polarToCartesian(cx, cy, r, endAngle);
    const end = polarToCartesian(cx, cy, r, startAngle);
    const largeArc = endAngle - startAngle <= 180 ? "0" : "1";
    return "M " + start.x.toFixed(2) + " " + start.y.toFixed(2) +
           " A " + r + " " + r + " 0 " + largeArc + " 0 " + end.x.toFixed(2) + " " + end.y.toFixed(2);
  }

  function mbpsToFraction(mbps) {
    if (mbps <= 0) return 0;
    const maxStop = GAUGE_STOPS[GAUGE_STOPS.length - 1];
    if (mbps >= maxStop) return 1;
    for (let i = 0; i < GAUGE_STOPS.length - 1; i++) {
      const a = GAUGE_STOPS[i], b = GAUGE_STOPS[i + 1];
      if (mbps >= a && mbps <= b) {
        const seg = (mbps - a) / (b - a);
        return (i + seg) / (GAUGE_STOPS.length - 1);
      }
    }
    return 0;
  }

  function initGauge() {
    $("gaugeTrack").setAttribute("d", describeArc(CX, CY, R, START_DEG, END_DEG));
    const g = $("gaugeTicks");
    g.innerHTML = "";
    const count = GAUGE_STOPS.length;
    for (let i = 0; i < count; i++) {
      const frac = i / (count - 1);
      const deg = START_DEG + frac * (END_DEG - START_DEG);
      const p1 = polarToCartesian(CX, CY, R - 13, deg);
      const p2 = polarToCartesian(CX, CY, R - 20, deg);
      const pt = polarToCartesian(CX, CY, R - 31, deg);

      const line = document.createElementNS("http://www.w3.org/2000/svg", "line");
      line.setAttribute("x1", p1.x);
      line.setAttribute("y1", p1.y);
      line.setAttribute("x2", p2.x);
      line.setAttribute("y2", p2.y);
      line.setAttribute("stroke", "var(--text-muted)");
      line.setAttribute("stroke-width", "1.8");
      line.setAttribute("opacity", "0.55");
      g.appendChild(line);

      const txt = document.createElementNS("http://www.w3.org/2000/svg", "text");
      txt.setAttribute("x", pt.x);
      txt.setAttribute("y", pt.y + 3);
      txt.setAttribute("text-anchor", "middle");
      txt.setAttribute("font-size", "9.5");
      txt.setAttribute("font-weight", "700");
      txt.setAttribute("fill", "var(--text-muted)");
      txt.textContent = GAUGE_STOPS[i] === 1000 ? "1G" : GAUGE_STOPS[i];
      g.appendChild(txt);
    }
    renderGauge(0, "download");
  }

  function renderGauge(mbps, phase) {
    const frac = mbpsToFraction(mbps);
    const deg = START_DEG + frac * (END_DEG - START_DEG);
    const arcEl = $("gaugeArc");
    if (frac <= 0.002) {
      arcEl.setAttribute("d", "");
    } else {
      arcEl.setAttribute("d", describeArc(CX, CY, R, START_DEG, deg));
    }
    arcEl.setAttribute("stroke", phase === "upload" ? "url(#ulGrad)" : "url(#dlGrad)");
    $("gaugeNeedle").setAttribute("transform", "rotate(" + deg.toFixed(1) + " " + CX + " " + CY + ")");
    $("gaugeValue").textContent = fmtSpeed(mbps);
  }

  function animateGaugeLoop() {
    const diff = state.gaugeTargetMbps - state.gaugeDisplayMbps;
    if (Math.abs(diff) > 0.02) {
      state.gaugeDisplayMbps += diff * 0.18;
      renderGauge(state.gaugeDisplayMbps, state.gaugePhase);
    }
    requestAnimationFrame(animateGaugeLoop);
  }

  // ===================== HIGH-DPI CANVAS SETUP =====================
  function prepCanvas(canvas) {
    const rect = canvas.getBoundingClientRect();
    const w = Math.max(240, rect.width || 300);
    const h = Math.max(90, rect.height || 150);
    const dpr = Math.min(window.devicePixelRatio || 1, 2.5);
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    const ctx = canvas.getContext("2d");
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    return { ctx, w, h };
  }

  function getCssVar(name) {
    return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  }

  // ===================== CHART 1: LIVE TEST WAVEFORM =====================
  function drawLiveTestWave() {
    const canvas = $("liveTestWaveChart");
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    const padL = 34, padR = 10, padT = 12, padB = 16;
    const cw = w - padL - padR, ch = h - padT - padB;

    const dl = state.dlWave.map(convSpeed);
    const ul = state.ulWave.map(convSpeed);
    const maxVal = Math.max(5, ...dl, ...ul) * 1.18;

    drawGrid(ctx, padL, padT, cw, ch, maxVal, 3);

    if (dl.length === 0 && ul.length === 0) {
      ctx.fillStyle = getCssVar("--text-muted");
      ctx.font = "12px sans-serif";
      ctx.textAlign = "center";
      ctx.fillText("سيظهر المنحنى اللحظي هنا أثناء تشغيل القياس", w / 2, h / 2 + 4);
      return;
    }

    const totalLen = Math.max(15, dl.length, ul.length);
    if (dl.length > 0) drawAreaSeries(ctx, dl, totalLen, padL, padT, cw, ch, maxVal, "#22D3EE", "rgba(34,211,238,0.22)");
    if (ul.length > 0) drawAreaSeries(ctx, ul, totalLen, padL, padT, cw, ch, maxVal, "#A855F7", "rgba(168,85,247,0.20)");
  }

  // ===================== CHART 2: LIVE LOCAL TRAFFIC (60s) =====================
  function drawLiveTrafficChart() {
    const canvas = $("liveTrafficChart");
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    const padL = 38, padR = 10, padT = 12, padB = 20;
    const cw = w - padL - padR, ch = h - padT - padB;

    const pts = state.liveTraffic;
    const rxArr = pts.map((p) => convSpeed(p.rx));
    const txArr = pts.map((p) => convSpeed(p.tx));
    const maxVal = Math.max(1, ...rxArr, ...txArr) * 1.25;

    drawGrid(ctx, padL, padT, cw, ch, maxVal, 4);

    if (pts.length > 1) {
      drawAreaSeries(ctx, rxArr, 60, padL, padT, cw, ch, maxVal, "#22D3EE", "rgba(34,211,238,0.25)", true);
      drawAreaSeries(ctx, txArr, 60, padL, padT, cw, ch, maxVal, "#A855F7", "rgba(168,85,247,0.22)", true);
    }

    ctx.fillStyle = getCssVar("--text-muted");
    ctx.font = "10px sans-serif";
    ctx.textAlign = "left";
    ctx.fillText("-60s", padL, h - 4);
    ctx.textAlign = "right";
    ctx.fillText("الآن", w - padR, h - 4);
  }

  // ===================== CHART 3: SAVED CONTINUOUS TIMELINE =====================
  let timelineMeta = [];
  function drawSavedTimelineChart(highlightIdx) {
    const canvas = $("savedTimelineChart");
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    const padL = 38, padR = 12, padT = 14, padB = 24;
    const cw = w - padL - padR, ch = h - padT - padB;
    timelineMeta = [];

    const rows = state.savedTimeline;
    if (!rows || rows.length === 0) {
      drawGrid(ctx, padL, padT, cw, ch, 10, 3);
      ctx.fillStyle = getCssVar("--text-muted");
      ctx.font = "12px sans-serif";
      ctx.textAlign = "center";
      ctx.fillText("يتم جمع العينات المحلية تلقائياً كل بضع ثوانٍ...", w / 2, h / 2 + 4);
      return;
    }

    const rx = rows.map((r) => convSpeed(r.rxMbps));
    const tx = rows.map((r) => convSpeed(r.txMbps));
    const maxVal = Math.max(1, ...rx, ...tx) * 1.2;

    drawGrid(ctx, padL, padT, cw, ch, maxVal, 4);
    drawAreaSeries(ctx, rx, Math.max(2, rows.length), padL, padT, cw, ch, maxVal, "#22D3EE", "rgba(34,211,238,0.24)");
    drawAreaSeries(ctx, tx, Math.max(2, rows.length), padL, padT, cw, ch, maxVal, "#A855F7", "rgba(168,85,247,0.18)");

    const denom = Math.max(1, rows.length - 1);
    for (let i = 0; i < rows.length; i++) {
      const x = padL + (i / denom) * cw;
      const y = padT + ch - (rx[i] / maxVal) * ch;
      timelineMeta.push({ x, y, row: rows[i] });
    }

    // Time axis labels
    ctx.fillStyle = getCssVar("--text-muted");
    ctx.font = "10px sans-serif";
    ctx.textAlign = "left";
    ctx.fillText(fmtShortTime(rows[0].timestamp), padL, h - 5);
    ctx.textAlign = "right";
    ctx.fillText(fmtShortTime(rows[rows.length - 1].timestamp), w - padR, h - 5);

    if (highlightIdx != null && timelineMeta[highlightIdx]) {
      const m = timelineMeta[highlightIdx];
      drawCrosshair(ctx, m.x, m.y, padT, padT + ch, "#22D3EE");
    }
  }

  // ===================== CHART 4: HISTORICAL TREND CHART =====================
  let trendMeta = [];
  function drawHistoryTrendChart(highlightIdx) {
    const canvas = $("historyTrendChart");
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    const padL = 40, padR = 14, padT = 16, padB = 26;
    const cw = w - padL - padR, ch = h - padT - padB;
    trendMeta = [];

    const recs = state.chartRecords.slice().reverse(); // oldest -> newest
    if (recs.length === 0) {
      drawGrid(ctx, padL, padT, cw, ch, 100, 4);
      ctx.fillStyle = getCssVar("--text-muted");
      ctx.font = "12px sans-serif";
      ctx.textAlign = "center";
      ctx.fillText("لا توجد قياسات في هذه الفترة الزمنية بعد", w / 2, h / 2 + 4);
      return;
    }

    const isSpeed = state.trendMetric === "speed";
    const s1 = recs.map((r) => (isSpeed ? convSpeed(r.downloadMbps) : r.pingMs));
    const s2 = recs.map((r) => (isSpeed ? convSpeed(r.uploadMbps) : r.jitterMs));
    const maxVal = Math.max(isSpeed ? 5 : 20, ...s1, ...s2) * 1.18;

    drawGrid(ctx, padL, padT, cw, ch, maxVal, 4);

    const c1 = isSpeed ? "#22D3EE" : "#F59E0B";
    const f1 = isSpeed ? "rgba(34,211,238,0.22)" : "rgba(245,158,11,0.22)";
    const c2 = isSpeed ? "#A855F7" : "#10B981";
    const f2 = isSpeed ? "rgba(168,85,247,0.18)" : "rgba(16,185,129,0.16)";

    if (recs.length > 1) {
      drawAreaSeries(ctx, s1, recs.length, padL, padT, cw, ch, maxVal, c1, f1);
      drawAreaSeries(ctx, s2, recs.length, padL, padT, cw, ch, maxVal, c2, f2);
    }

    const denom = Math.max(1, recs.length - 1);
    for (let i = 0; i < recs.length; i++) {
      const x = recs.length === 1 ? padL + cw / 2 : padL + (i / denom) * cw;
      const y1 = padT + ch - (s1[i] / maxVal) * ch;
      const y2 = padT + ch - (s2[i] / maxVal) * ch;
      trendMeta.push({ x, y: y1, rec: recs[i] });

      if (recs.length <= 35) {
        ctx.beginPath();
        ctx.arc(x, y1, 3.2, 0, Math.PI * 2);
        ctx.fillStyle = c1;
        ctx.fill();

        ctx.beginPath();
        ctx.arc(x, y2, 2.6, 0, Math.PI * 2);
        ctx.fillStyle = c2;
        ctx.fill();
      }
    }

    // X-axis labels
    ctx.fillStyle = getCssVar("--text-muted");
    ctx.font = "10px sans-serif";
    ctx.textAlign = "left";
    ctx.fillText(fmtShortDate(recs[0].timestamp), padL, h - 6);
    if (recs.length > 1) {
      ctx.textAlign = "right";
      ctx.fillText(fmtShortDate(recs[recs.length - 1].timestamp), w - padR, h - 6);
    }

    if (highlightIdx != null && trendMeta[highlightIdx]) {
      const m = trendMeta[highlightIdx];
      drawCrosshair(ctx, m.x, m.y, padT, padT + ch, c1);
    }
  }

  // ===================== CHART 5: HOURLY BAR CHART (24H) =====================
  function drawHourlyBarChart() {
    const canvas = $("hourlyBarChart");
    if (!canvas) return;
    const { ctx, w, h } = prepCanvas(canvas);
    const padL = 36, padR = 8, padT = 14, padB = 22;
    const cw = w - padL - padR, ch = h - padT - padB;

    const hourly = (state.stats && state.stats.hourly) || [];
    const vals = hourly.map((x) => convSpeed(x.avgDown));
    const maxVal = Math.max(5, ...vals) * 1.2;

    drawGrid(ctx, padL, padT, cw, ch, maxVal, 3);

    let bestH = -1, bestV = -1, worstH = -1, worstV = Infinity;
    for (let i = 0; i < hourly.length; i++) {
      if (hourly[i].count > 0) {
        if (hourly[i].avgDown > bestV) { bestV = hourly[i].avgDown; bestH = i; }
        if (hourly[i].avgDown < worstV) { worstV = hourly[i].avgDown; worstH = i; }
      }
    }

    const slot = cw / 24;
    const barW = Math.max(4, slot * 0.62);
    for (let i = 0; i < 24; i++) {
      const v = vals[i] || 0;
      const bh = (v / maxVal) * ch;
      const x = padL + i * slot + (slot - barW) / 2;
      const y = padT + ch - bh;

      if (v > 0) {
        ctx.fillStyle = i === bestH ? "#10B981" : (i === worstH && bestH !== worstH ? "#F59E0B" : "#06B6D4");
        roundRectTop(ctx, x, y, barW, Math.max(3, bh), 3);
        ctx.fill();
      } else {
        ctx.fillStyle = getCssVar("--track");
        ctx.fillRect(x, padT + ch - 2, barW, 2);
      }

      if (i % 4 === 0) {
        ctx.fillStyle = getCssVar("--text-muted");
        ctx.font = "9.5px sans-serif";
        ctx.textAlign = "center";
        ctx.fillText((i < 10 ? "0" + i : i) + ":00", x + barW / 2, h - 5);
      }
    }

    const insight = $("hourlyInsightText");
    if (bestH >= 0) {
      const pad = (n) => (n < 10 ? "0" + n : "" + n);
      let txt = "أسرع ساعة: " + pad(bestH) + ":00 (" + fmtSpeed(bestV, 1) + " " + unitLabel() + ")";
      if (worstH >= 0 && worstH !== bestH) {
        txt += " • أبطأ ساعة: " + pad(worstH) + ":00 (" + fmtSpeed(worstV, 1) + " " + unitLabel() + ")";
      }
      insight.textContent = txt;
    } else {
      insight.textContent = "قم بعدة قياسات خلال اليوم لعرض أوقات الذروة";
    }
  }

  // ===================== CANVAS DRAWING PRIMITIVES =====================
  function drawGrid(ctx, x, y, cw, ch, maxVal, steps) {
    const gridCol = getCssVar("--card-border");
    const txtCol = getCssVar("--text-muted");
    ctx.strokeStyle = gridCol;
    ctx.lineWidth = 1;
    ctx.fillStyle = txtCol;
    ctx.font = "10px sans-serif";
    ctx.textAlign = "right";

    for (let i = 0; i <= steps; i++) {
      const yy = y + (ch * i) / steps;
      ctx.beginPath();
      ctx.moveTo(x, yy);
      ctx.lineTo(x + cw, yy);
      ctx.stroke();

      const val = maxVal * (1 - i / steps);
      ctx.fillText(val >= 100 ? Math.round(val) : val.toFixed(val < 10 ? 1 : 0), x - 5, yy + 3);
    }
  }

  function drawAreaSeries(ctx, arr, capacity, x0, y0, cw, ch, maxVal, strokeCol, fillCol, rightAligned) {
    if (!arr.length) return;
    const n = arr.length;
    const denom = Math.max(1, capacity - 1);
    const offset = rightAligned ? (capacity - n) : 0;

    ctx.beginPath();
    for (let i = 0; i < n; i++) {
      const x = x0 + ((i + offset) / denom) * cw;
      const y = y0 + ch - (Math.min(maxVal, arr[i]) / maxVal) * ch;
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    }
    ctx.strokeStyle = strokeCol;
    ctx.lineWidth = 2.2;
    ctx.lineJoin = "round";
    ctx.stroke();

    // Fill area under curve
    const lastX = x0 + ((n - 1 + offset) / denom) * cw;
    const firstX = x0 + (offset / denom) * cw;
    ctx.lineTo(lastX, y0 + ch);
    ctx.lineTo(firstX, y0 + ch);
    ctx.closePath();
    ctx.fillStyle = fillCol;
    ctx.fill();
  }

  function drawCrosshair(ctx, x, y, topY, botY, col) {
    ctx.save();
    ctx.strokeStyle = col;
    ctx.lineWidth = 1.2;
    ctx.setLineDash([4, 3]);
    ctx.beginPath();
    ctx.moveTo(x, topY);
    ctx.lineTo(x, botY);
    ctx.stroke();
    ctx.setLineDash([]);
    ctx.beginPath();
    ctx.arc(x, y, 5, 0, Math.PI * 2);
    ctx.fillStyle = col;
    ctx.fill();
    ctx.strokeStyle = "#FFFFFF";
    ctx.lineWidth = 2;
    ctx.stroke();
    ctx.restore();
  }

  function roundRectTop(ctx, x, y, w, h, r) {
    const rr = Math.min(r, w / 2, h);
    ctx.beginPath();
    ctx.moveTo(x, y + h);
    ctx.lineTo(x, y + rr);
    ctx.quadraticCurveTo(x, y, x + rr, y);
    ctx.lineTo(x + w - rr, y);
    ctx.quadraticCurveTo(x + w, y, x + w, y + rr);
    ctx.lineTo(x + w, y + h);
    ctx.closePath();
  }

  function attachChartInteraction(canvasId, tooltipId, getMeta, onHighlight, formatHtml) {
    const canvas = $(canvasId);
    const tip = $(tooltipId);
    if (!canvas || !tip) return;

    function handlePoint(clientX) {
      const meta = getMeta();
      if (!meta.length) return;
      const rect = canvas.getBoundingClientRect();
      const px = clientX - rect.left;
      let best = 0, bestDist = Infinity;
      for (let i = 0; i < meta.length; i++) {
        const d = Math.abs(meta[i].x - px);
        if (d < bestDist) { bestDist = d; best = i; }
      }
      onHighlight(best);
      tip.innerHTML = formatHtml(meta[best]);
      tip.style.display = "block";
    }

    canvas.addEventListener("click", (e) => handlePoint(e.clientX));
    canvas.addEventListener("touchstart", (e) => {
      if (e.touches && e.touches[0]) handlePoint(e.touches[0].clientX);
    }, { passive: true });
    canvas.addEventListener("touchmove", (e) => {
      if (e.touches && e.touches[0]) handlePoint(e.touches[0].clientX);
    }, { passive: true });
  }

  function redrawVisibleCharts() {
    if (state.activeTab === "test") drawLiveTestWave();
    if (state.activeTab === "monitor") {
      drawLiveTrafficChart();
      drawSavedTimelineChart(null);
    }
    if (state.activeTab === "charts") {
      drawHistoryTrendChart(null);
      drawHourlyBarChart();
    }
  }

  // ===================== UI UPDATES =====================
  function updateSuitability(dl, ul, ping, jitter, score) {
    const q = qualityMeta(score);
    const badge = $("homeQualityBadge");
    badge.textContent = q.label + " (" + score + "/100)";
    badge.style.color = q.color;
    badge.style.borderColor = q.color;

    const rate = (ok, great) => (great ? "ممتاز ✓" : ok ? "جيد" : "ضعيف ✕");
    const col = (ok, great) => (great ? "#10B981" : ok ? "#F59E0B" : "#EF4444");

    const setSuit = (id, ok, great) => {
      const el = $(id);
      el.textContent = rate(ok, great);
      el.style.color = col(ok, great);
    };

    setSuit("suitGaming", ping > 0 && ping < 85 && jitter < 25, ping > 0 && ping < 40 && jitter < 10);
    setSuit("suit4k", dl >= 15, dl >= 35);
    setSuit("suitCall", dl >= 4 && ul >= 2 && ping < 120, dl >= 15 && ul >= 8 && ping < 60);
    setSuit("suitWeb", dl >= 3, dl >= 20);
  }

  function renderNetworkInfo(info) {
    state.netInfo = info || {};
    const connected = !!info.connected;

    $("connDot").className = "dot " + (connected ? "online" : "offline");
    $("headerConnText").textContent = connected
      ? (info.connType + (info.networkName ? " • " + info.networkName : ""))
      : "غير متصل بالإنترنت";

    $("homeConnBadge").textContent = info.connType || "غير متصل";
    $("homeIspText").textContent = info.ispName || info.networkName || (connected ? "متصل محلياً" : "لا يوجد اتصال");
    $("homeSubText").textContent =
      "IP: " + (info.localIp || "—") +
      (info.linkSpeedMbps ? " • رابط: " + info.linkSpeedMbps + " Mbps" : "") +
      (info.publicIp ? " • عام: " + info.publicIp : "");

    const sigEl = $("homeSignalPill");
    if (info.signalDbm) {
      sigEl.textContent = info.signalDbm + " dBm";
      sigEl.style.color = info.signalPct >= 65 ? "#10B981" : (info.signalPct >= 35 ? "#F59E0B" : "#EF4444");
    } else {
      sigEl.textContent = connected ? "متصل" : "مقطوع";
      sigEl.style.color = connected ? "#22D3EE" : "#EF4444";
    }

    // Network tab details
    const wifiBox = $("wifiSignalBox");
    if (info.connCategory === "wifi" && info.signalDbm) {
      wifiBox.style.display = "block";
      $("detSignalText").textContent = info.signalPct + "% (" + info.signalDbm + " dBm)";
      $("detSignalBar").style.width = Math.max(5, Math.min(100, info.signalPct)) + "%";
    } else {
      wifiBox.style.display = "none";
    }

    $("ssidPermRow").style.display = (info.connCategory === "wifi" && !info.networkName) ? "flex" : "none";

    const rows = [
      ["نوع الاتصال", info.connType || "غير متصل"],
      ["اسم الشبكة / المشغّل", info.networkName || "غير متاح"],
      ["سرعة الرابط المحلي", info.linkSpeedMbps ? info.linkSpeedMbps + " Mbps" : "—"],
      ["التردد / النطاق", info.freqMhz ? info.freqMhz + " MHz (" + info.bandLabel + ")" : "—"],
      ["عنوان IP المحلي (IPv4)", info.localIp || "—"],
      ["بوابة الراوتر (Gateway)", info.gatewayIp || "—"],
      ["خوادم DNS", info.dnsServers || "—", true],
      ["عنوان IP العام", info.publicIp || "—"],
      ["مزود الخدمة (ISP)", info.ispName || "—"],
      ["قناع الشبكة (Netmask)", info.netmask || "—"],
      ["واجهة الشبكة", info.ifaceName || "—"],
      ["اتصال محدود البيانات", info.metered ? "نعم (Metered)" : "لا"],
      ["IPv6 المحلي", info.localIpv6 || "—", true],
      ["عقدة القياس المباشر", info.serverName || "—", true]
    ];

    $("networkDetailsGrid").innerHTML = rows
      .map((r) =>
        '<div class="det-item' + (r[2] ? " full" : "") + '">' +
        '<div class="det-label">' + escapeHtml(r[0]) + "</div>" +
        '<div class="det-val">' + escapeHtml(r[1]) + "</div></div>"
      )
      .join("");
  }

  function renderStats(stats) {
    state.stats = stats || {};
    $("stAvgDl").textContent = fmtSpeed(stats.avgDown || 0, 1);
    $("stMaxDl").textContent = fmtSpeed(stats.maxDown || 0, 1);
    $("stAvgUl").textContent = fmtSpeed(stats.avgUp || 0, 1);
    $("stAvgPing").textContent = (stats.avgPing || 0).toFixed(0);
    $("stStability").textContent = (stats.stabilityPct || 0) + "%";
    $("stCount").textContent = (stats.count || 0) + " قياس";
    $("stDataMb").textContent = (stats.totalDataMb || 0).toFixed(1);

    const avgQ = stats.avgQuality || 0;
    const qm = qualityMeta(avgQ);
    const qEl = $("stAvgQuality");
    qEl.textContent = stats.count ? ("متوسط الجودة: " + avgQ + "/100") : "لا توجد بيانات";
    qEl.style.color = stats.count ? qm.color : "var(--text-muted)";

    const d = stats.distribution || { excellent: 0, good: 0, fair: 0, poor: 0 };
    const tot = Math.max(1, d.excellent + d.good + d.fair + d.poor);
    const bar = $("qualityDistBar");
    bar.children[0].style.width = ((d.excellent / tot) * 100) + "%";
    bar.children[1].style.width = ((d.good / tot) * 100) + "%";
    bar.children[2].style.width = ((d.fair / tot) * 100) + "%";
    bar.children[3].style.width = ((d.poor / tot) * 100) + "%";

    $("dExc").textContent = d.excellent;
    $("dGood").textContent = d.good;
    $("dFair").textContent = d.fair;
    $("dPoor").textContent = d.poor;
  }

  function renderHistoryList() {
    const q = ($("historySearch").value || "").trim().toLowerCase();
    const list = state.historyRecords.filter((r) => {
      if (!q) return true;
      const hay = (
        fmtDateTime(r.timestamp) + " " + r.connType + " " + r.networkName + " " + r.ispName + " " + r.note
      ).toLowerCase();
      return hay.indexOf(q) !== -1;
    });

    const container = $("historyList");
    if (list.length === 0) {
      container.innerHTML =
        '<div class="empty-state"><b>لا توجد سجلات مطابقة</b>ابدأ أول اختبار سرعة أو فعّل الاختبار التلقائي ليتم حفظ السجل هنا محلياً.</div>';
      return;
    }

    const u = unitLabel();
    container.innerHTML = list
      .map((r) => {
        const qm = qualityMeta(r.qualityScore || 0);
        return (
          '<div class="hist-card" data-id="' + r.id + '">' +
          '<div class="hist-top">' +
          '<div class="hist-date">' + escapeHtml(fmtDateTime(r.timestamp)) + "</div>" +
          '<div class="hist-badges">' +
          '<span class="pill">' + escapeHtml(testTypeLabel(r.testType)) + "</span>" +
          '<span class="pill ' + qm.cls + '">' + qm.label + " " + (r.qualityScore || 0) + "</span>" +
          "</div></div>" +
          '<div class="hist-metrics">' +
          '<div><span>التحميل</span><strong class="dl-col">' + fmtSpeed(r.downloadMbps, 1) + "</strong></div>" +
          '<div><span>الرفع</span><strong class="ul-col">' + fmtSpeed(r.uploadMbps, 1) + "</strong></div>" +
          '<div><span>البينغ</span><strong class="ping-col">' + (r.pingMs || 0).toFixed(0) + " ms</strong></div>" +
          '<div><span>التذبذب</span><strong>' + (r.jitterMs || 0).toFixed(1) + " ms</strong></div>" +
          "</div>" +
          '<div class="hist-footer">' +
          "<span>" + escapeHtml((r.connType || "شبكة") + (r.networkName ? " • " + r.networkName : "")) + "</span>" +
          "<span>" + escapeHtml(r.ispName || u) + (r.note ? " • 📝" : "") + "</span>" +
          "</div></div>"
        );
      })
      .join("");

    container.querySelectorAll(".hist-card").forEach((el) => {
      el.addEventListener("click", () => {
        const id = Number(el.getAttribute("data-id"));
        const rec = state.historyRecords.find((x) => x.id === id);
        if (rec) openDetailModal(rec);
      });
    });
  }

  function openDetailModal(r) {
    state.selectedRecordId = r.id;
    const qm = qualityMeta(r.qualityScore || 0);
    $("modalTitle").textContent = "تقرير القياس #" + r.id + " (" + qm.label + ")";
    $("modalSubtitle").textContent = fmtDateTime(r.timestamp) + " • " + testTypeLabel(r.testType);

    const u = unitLabel();
    const fields = [
      ["سرعة التحميل", fmtSpeed(r.downloadMbps, 2) + " " + u],
      ["سرعة الرفع", fmtSpeed(r.uploadMbps, 2) + " " + u],
      ["زمن الاستجابة (Ping)", (r.pingMs || 0).toFixed(1) + " ms"],
      ["التذبذب (Jitter)", (r.jitterMs || 0).toFixed(1) + " ms"],
      ["فقدان الحزم", (r.packetLoss || 0).toFixed(1) + " %"],
      ["زمن DNS", (r.dnsMs || 0).toFixed(1) + " ms"],
      ["درجة الجودة", (r.qualityScore || 0) + " / 100 (" + qm.label + ")"],
      ["البيانات المستهلكة", (r.dataUsedMb || 0).toFixed(2) + " MB"],
      ["نوع الاتصال", r.connType || "—"],
      ["اسم الشبكة / المشغّل", r.networkName || "—"],
      ["قوة الإشارة", r.signalDbm ? r.signalDbm + " dBm" : "—"],
      ["سرعة الرابط / التردد", (r.linkSpeedMbps ? r.linkSpeedMbps + " Mbps" : "—") + (r.freqMhz ? " • " + r.freqMhz + " MHz" : "")],
      ["IP المحلي", r.localIp || "—"],
      ["بوابة الراوتر", r.gatewayIp || "—"],
      ["خوادم DNS", r.dnsServers || "—", true],
      ["IP العام", r.publicIp || "—"],
      ["مزود الخدمة (ISP)", r.ispName || "—"],
      ["عقدة القياس", r.serverName || "—", true]
    ];

    $("modalBody").innerHTML =
      '<div class="details-grid">' +
      fields
        .map((f) =>
          '<div class="det-item' + (f[2] ? " full" : "") + '">' +
          '<div class="det-label">' + escapeHtml(f[0]) + "</div>" +
          '<div class="det-val">' + escapeHtml(f[1]) + "</div></div>"
        )
        .join("") +
      "</div>" +
      '<div class="note-box">' +
      '<input type="text" id="modalNoteInput" class="text-input" placeholder="أضف ملاحظة لهذا القياس (مثلاً: بجانب الراوتر)..." value="' + escapeHtml(r.note || "") + '" />' +
      '<button class="action-btn primary" id="btnSaveNote">حفظ</button>' +
      "</div>" +
      '<button class="action-btn danger" id="btnDeleteRecord">حذف هذا السجل من قاعدة البيانات</button>';

    $("btnSaveNote").addEventListener("click", () => {
      const note = $("modalNoteInput").value;
      if (hasNative) NetPulseNative.updateNote(r.id, note);
      r.note = note;
      renderHistoryList();
      showToast("تم حفظ الملاحظة");
    });

    $("btnDeleteRecord").addEventListener("click", () => {
      if (hasNative) NetPulseNative.deleteRecord(r.id);
      closeDetailModal();
      refreshAllData();
      showToast("تم حذف السجل");
    });

    $("detailModal").style.display = "flex";
  }

  function closeDetailModal() {
    $("detailModal").style.display = "none";
    state.selectedRecordId = null;
  }

  // ===================== DATA FETCHING FROM NATIVE SQLITE =====================
  function refreshAllData() {
    if (!hasNative) return;

    const typeFilter = $("historyTypeFilter").value || "all";
    state.historyRecords = safeJsonParse(NetPulseNative.getHistory(0, "all", typeFilter), []);
    renderHistoryList();

    state.chartRecords = safeJsonParse(
      NetPulseNative.getHistory(state.chartRangeHours, state.chartConnFilter, "all"),
      []
    );
    const stats = safeJsonParse(NetPulseNative.getStats(state.chartRangeHours, state.chartConnFilter), {});
    renderStats(stats);

    state.savedTimeline = safeJsonParse(NetPulseNative.getLiveTimeline(state.timelineRangeMin), []);

    // Populate Home screen with latest saved record if idle
    if (!state.isTesting && state.historyRecords.length > 0 && $("resDl").textContent === "—") {
      const last = state.historyRecords[0];
      $("resDl").textContent = fmtSpeed(last.downloadMbps);
      $("resUl").textContent = fmtSpeed(last.uploadMbps);
      $("resPing").textContent = (last.pingMs || 0).toFixed(1);
      $("resJitter").textContent = (last.jitterMs || 0).toFixed(1) + " ms";
      $("resLoss").textContent = "فقدان: " + (last.packetLoss || 0).toFixed(1) + "%";
      updateSuitability(last.downloadMbps, last.uploadMbps, last.pingMs, last.jitterMs, last.qualityScore || 0);
    }

    redrawVisibleCharts();
  }

  function loadMonitorConfig() {
    if (!hasNative) return;
    const st = safeJsonParse(NetPulseNative.getMonitorState(), {});
    $("chkContinuousLog").checked = st.continuousLogEnabled !== false;
    $("selLogInterval").value = String(st.logIntervalSec || 15);
    $("selAutoTest").value = String(st.autoTestMinutes || 0);
    $("selAutoMode").value = st.autoTestMode || "quick";
    $("chkProbePing").checked = !!st.probePingInMonitor;
    $("chkKeepScreen").checked = !!st.keepScreenOn;
  }

  function pushMonitorConfig() {
    if (!hasNative) return;
    const logEnabled = $("chkContinuousLog").checked;
    const logInterval = parseInt($("selLogInterval").value, 10) || 15;
    const autoMin = parseInt($("selAutoTest").value, 10) || 0;
    const autoMode = $("selAutoMode").value || "quick";
    const probePing = $("chkProbePing").checked;
    NetPulseNative.configureMonitor(logEnabled, logInterval, autoMin, autoMode, probePing);
    showToast("تم تحديث إعدادات المراقبة المستمرة");
  }

  // ===================== NATIVE EVENT HANDLER =====================
  window.onNetPulseEvent = function (type, data) {
    if (type === "network_info") {
      renderNetworkInfo(data);
    } else if (type === "live_tick") {
      const rx = Number(data.rxMbps) || 0;
      const tx = Number(data.txMbps) || 0;
      $("miniRx").textContent = fmtSpeed(rx, 1);
      $("miniTx").textContent = fmtSpeed(tx, 1);

      $("monLiveRx").textContent = fmtSpeed(rx, 2);
      $("monLiveTx").textContent = fmtSpeed(tx, 2);
      $("monPeakRx").textContent = fmtSpeed(data.peakRxMbps || 0, 2);
      $("monSessionTotal").textContent = ((Number(data.sessionRxMb) || 0) + (Number(data.sessionTxMb) || 0)).toFixed(1);

      if (data.lastPingMs >= 0) {
        $("monPingBadge").textContent = "البينغ الدوري: " + Number(data.lastPingMs).toFixed(0) + " ms";
      }

      const sec = Number(data.secondsToNextAutoTest) || 0;
      const cd = $("autoCountdownBadge");
      if (sec > 0) {
        const m = Math.floor(sec / 60);
        const s = sec % 60;
        cd.textContent = "فحص تلقائي بعد " + (m < 10 ? "0" + m : m) + ":" + (s < 10 ? "0" + s : s);
        cd.style.display = "inline-block";
      } else {
        cd.style.display = "none";
      }

      state.liveTraffic.push({ ts: data.timestamp, rx, tx });
      if (state.liveTraffic.length > 60) state.liveTraffic.shift();
      if (state.activeTab === "monitor") {
        drawLiveTrafficChart();
        if (state.liveTraffic.length % 15 === 0 && hasNative) {
          state.savedTimeline = safeJsonParse(NetPulseNative.getLiveTimeline(state.timelineRangeMin), []);
          drawSavedTimelineChart(null);
        }
      }
    } else if (type === "auto_test_started") {
      setTestingUi(true);
      showToast("بدأ الاختبار التلقائي المجدول...");
    } else if (type === "test_progress") {
      setTestingUi(true);
      state.gaugePhase = data.phase;
      $("testProgressFill").style.width = (data.progress || 0) + "%";
      $("testStatusText").textContent = data.statusText || "";
      $("testDataUsed").textContent = data.dataUsedMb ? data.dataUsedMb.toFixed(1) + " MB" : "";

      if (data.phase === "ping") {
        $("gaugePhaseLabel").textContent = "قياس البينغ والتذبذب";
        state.gaugeTargetMbps = 0;
        if (data.pingMs > 0) $("resPing").textContent = data.pingMs.toFixed(1);
        if (data.jitterMs >= 0) $("resJitter").textContent = data.jitterMs.toFixed(1) + " ms";
      } else if (data.phase === "download") {
        $("gaugePhaseLabel").textContent = "سرعة التحميل (Download)";
        state.gaugeTargetMbps = data.liveMbps || data.downloadMbps || 0;
        $("resDl").textContent = fmtSpeed(data.downloadMbps || 0);
        state.dlWave.push(data.liveMbps || 0);
        if (state.activeTab === "test") drawLiveTestWave();
      } else if (data.phase === "upload") {
        $("gaugePhaseLabel").textContent = "سرعة الرفع (Upload)";
        state.gaugeTargetMbps = data.liveMbps || data.uploadMbps || 0;
        $("resDl").textContent = fmtSpeed(data.downloadMbps || 0);
        $("resUl").textContent = fmtSpeed(data.uploadMbps || 0);
        state.ulWave.push(data.liveMbps || 0);
        if (state.activeTab === "test") drawLiveTestWave();
      }
    } else if (type === "test_complete") {
      setTestingUi(false);
      state.gaugePhase = "download";
      state.gaugeTargetMbps = data.downloadMbps || 0;
      $("gaugePhaseLabel").textContent = "اكتمل القياس ✓";
      $("testProgressFill").style.width = "100%";
      $("testStatusText").textContent = "تم حفظ النتيجة في السجل المحلي";
      $("testDataUsed").textContent = (data.dataUsedMb || 0).toFixed(1) + " MB";

      $("resDl").textContent = fmtSpeed(data.downloadMbps || 0);
      $("resUl").textContent = fmtSpeed(data.uploadMbps || 0);
      $("resPing").textContent = (data.pingMs || 0).toFixed(1);
      $("resJitter").textContent = (data.jitterMs || 0).toFixed(1) + " ms";
      $("resLoss").textContent = "فقدان: " + (data.packetLoss || 0).toFixed(1) + "%";

      updateSuitability(data.downloadMbps || 0, data.uploadMbps || 0, data.pingMs || 0, data.jitterMs || 0, data.qualityScore || 0);
      if (Array.isArray(data.dlCurve)) state.dlWave = data.dlCurve;
      if (Array.isArray(data.ulCurve)) state.ulWave = data.ulCurve;
      drawLiveTestWave();
      refreshAllData();
      showToast("اكتمل القياس وحُفظ في السجل المحلي");
    } else if (type === "test_error") {
      setTestingUi(false);
      state.gaugeTargetMbps = 0;
      $("gaugePhaseLabel").textContent = "تعذر القياس";
      $("testStatusText").textContent = data.message || "حدث خطأ غير متوقع";
      showToast(data.message || "فشل القياس");
    } else if (type === "test_cancelled") {
      setTestingUi(false);
      state.gaugeTargetMbps = 0;
      $("gaugePhaseLabel").textContent = "تم إيقاف القياس";
      $("testStatusText").textContent = "أوقف المستخدم الاختبار";
    } else if (type === "ping_result") {
      const box = $("pingResultBox");
      box.style.display = "block";
      if (data.error && !data.received) {
        box.innerHTML = '<div style="color:var(--red);font-weight:700;">تعذر الوصول إلى ' + escapeHtml(data.host) + ": " + escapeHtml(data.error) + "</div>";
      } else {
        box.innerHTML =
          '<div style="font-weight:800;margin-bottom:6px;">الهدف: ' + escapeHtml(data.host) + (data.ip ? " (" + escapeHtml(data.ip) + ")" : "") + "</div>" +
          '<div class="details-grid">' +
          '<div class="det-item"><div class="det-label">متوسط الاستجابة</div><div class="det-val">' + (data.avgMs >= 0 ? data.avgMs + " ms" : "فشل") + "</div></div>" +
          '<div class="det-item"><div class="det-label">الأدنى / الأعلى</div><div class="det-val">' + (data.minMs >= 0 ? data.minMs + " / " + data.maxMs + " ms" : "—") + "</div></div>" +
          '<div class="det-item"><div class="det-label">التذبذب / DNS</div><div class="det-val">' + data.jitterMs + " ms • DNS: " + data.dnsMs + " ms</div></div>" +
          '<div class="det-item"><div class="det-label">فقدان الحزم</div><div class="det-val">' + data.lossPct + "% (" + data.received + "/" + data.sent + ")</div></div>" +
          "</div>";
      }
      $("btnRunPing").disabled = false;
      $("btnRunPing").textContent = "فحص";
    } else if (type === "import_complete") {
      refreshAllData();
    }
  };

  window.handleAndroidBack = function () {
    if ($("detailModal").style.display === "flex") {
      closeDetailModal();
      return true;
    }
    if (state.activeTab !== "test") {
      switchTab("test");
      return true;
    }
    return false;
  };

  function setTestingUi(running) {
    state.isTesting = running;
    const btn = $("startTestBtn");
    if (running) {
      btn.classList.add("running");
      $("startTestLabel").textContent = "إيقاف القياس";
    } else {
      btn.classList.remove("running");
      $("startTestLabel").textContent = "ابدأ القياس";
    }
  }

  // ===================== NAVIGATION & EVENTS =====================
  function switchTab(tab) {
    state.activeTab = tab;
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
    document.querySelectorAll(".nav-item").forEach((n) => n.classList.remove("active"));
    $("tab-" + tab).classList.add("active");
    document.querySelector('.nav-item[data-tab="' + tab + '"]').classList.add("active");

    if (tab === "charts" || tab === "history" || tab === "monitor") {
      refreshAllData();
    } else if (tab === "network" && hasNative) {
      NetPulseNative.requestNetworkInfo(true);
    }
    setTimeout(redrawVisibleCharts, 40);
  }

  function bindEvents() {
    document.querySelectorAll(".nav-item").forEach((btn) => {
      btn.addEventListener("click", () => switchTab(btn.getAttribute("data-tab")));
    });

    $("themeToggleBtn").addEventListener("click", () => applyTheme(state.theme === "dark" ? "light" : "dark"));
    $("unitToggleBtn").addEventListener("click", () => applyUnit(state.unit === "Mbps" ? "MB/s" : "Mbps"));
    $("liveMiniPill").addEventListener("click", () => switchTab("monitor"));

    // Test mode switch
    $("testModeSwitch").querySelectorAll(".seg-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        if (state.isTesting) return;
        $("testModeSwitch").querySelectorAll(".seg-btn").forEach((b) => b.classList.remove("active"));
        btn.classList.add("active");
        state.testMode = btn.getAttribute("data-mode");
      });
    });

    // Start / Stop Speed Test
    $("startTestBtn").addEventListener("click", () => {
      if (!hasNative) {
        showToast("القياس المباشر يعمل داخل تطبيق أندرويد المثبت");
        return;
      }
      if (state.isTesting) {
        NetPulseNative.cancelSpeedTest();
      } else {
        state.dlWave = [];
        state.ulWave = [];
        state.gaugeDisplayMbps = 0;
        state.gaugeTargetMbps = 0;
        $("testProgressFill").style.width = "3%";
        $("resDl").textContent = "—";
        $("resUl").textContent = "—";
        $("resPing").textContent = "—";
        $("resJitter").textContent = "—";
        $("resLoss").textContent = "فقدان: —%";
        drawLiveTestWave();
        const started = NetPulseNative.startSpeedTest(state.testMode);
        if (started) setTestingUi(true);
      }
    });

    // Monitor controls
    ["chkContinuousLog", "selLogInterval", "selAutoTest", "selAutoMode", "chkProbePing"].forEach((id) => {
      $(id).addEventListener("change", pushMonitorConfig);
    });
    $("chkKeepScreen").addEventListener("change", (e) => {
      if (hasNative) NetPulseNative.setKeepScreenOn(e.target.checked);
    });
    $("resetSessionBtn").addEventListener("click", () => {
      if (hasNative) NetPulseNative.resetSessionStats();
      state.liveTraffic = [];
      $("monPeakRx").textContent = "0.00";
      $("monSessionTotal").textContent = "0.0";
      drawLiveTrafficChart();
      showToast("تم تصفير عداد الجلسة");
    });

    // Timeline range chips
    $("timelineRangeChips").querySelectorAll(".chip").forEach((c) => {
      c.addEventListener("click", () => {
        $("timelineRangeChips").querySelectorAll(".chip").forEach((x) => x.classList.remove("active"));
        c.classList.add("active");
        state.timelineRangeMin = parseInt(c.getAttribute("data-min"), 10) || 15;
        if (hasNative) {
          state.savedTimeline = safeJsonParse(NetPulseNative.getLiveTimeline(state.timelineRangeMin), []);
        }
        $("timelineTooltip").style.display = "none";
        drawSavedTimelineChart(null);
      });
    });

    // Charts filter chips
    $("chartTimeChips").querySelectorAll(".chip").forEach((c) => {
      c.addEventListener("click", () => {
        $("chartTimeChips").querySelectorAll(".chip").forEach((x) => x.classList.remove("active"));
        c.classList.add("active");
        state.chartRangeHours = parseInt(c.getAttribute("data-hours"), 10) || 0;
        $("trendTooltip").style.display = "none";
        refreshAllData();
      });
    });

    $("chartConnChips").querySelectorAll(".chip").forEach((c) => {
      c.addEventListener("click", () => {
        $("chartConnChips").querySelectorAll(".chip").forEach((x) => x.classList.remove("active"));
        c.classList.add("active");
        state.chartConnFilter = c.getAttribute("data-conn") || "all";
        $("trendTooltip").style.display = "none";
        refreshAllData();
      });
    });

    $("trendMetricSwitch").querySelectorAll(".seg-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        $("trendMetricSwitch").querySelectorAll(".seg-btn").forEach((b) => b.classList.remove("active"));
        btn.classList.add("active");
        state.trendMetric = btn.getAttribute("data-metric");
        $("trendTooltip").style.display = "none";
        drawHistoryTrendChart(null);
      });
    });

    // History filters & exports
    $("historySearch").addEventListener("input", renderHistoryList);
    $("historyTypeFilter").addEventListener("change", refreshAllData);
    $("btnExportCsv").addEventListener("click", () => hasNative && NetPulseNative.exportCsv());
    $("btnExportJson").addEventListener("click", () => hasNative && NetPulseNative.exportJson());
    $("btnImportJson").addEventListener("click", () => hasNative && NetPulseNative.importJsonFile());
    $("btnClearHistory").addEventListener("click", () => {
      if (confirm("هل أنت متأكد من مسح السجل التاريخي المحلي بالكامل؟")) {
        if (hasNative) NetPulseNative.clearHistory();
        refreshAllData();
      }
    });

    // Network tools
    $("btnRefreshNet").addEventListener("click", () => {
      if (hasNative) {
        NetPulseNative.requestNetworkInfo(true);
        showToast("جاري تحديث تفاصيل الشبكة...");
      }
    });
    $("btnAskLocation").addEventListener("click", () => hasNative && NetPulseNative.requestLocationPermission());

    $("btnPingGateway").addEventListener("click", () => {
      const gw = state.netInfo.gatewayIp;
      if (!gw) {
        showToast("لا يوجد عنوان بوابة راوتر (Wi-Fi غير متصل)");
        return;
      }
      $("pingHostInput").value = gw;
      runPingTool();
    });

    document.querySelectorAll(".ping-presets .chip[data-host]").forEach((c) => {
      c.addEventListener("click", () => {
        $("pingHostInput").value = c.getAttribute("data-host");
        runPingTool();
      });
    });
    $("btnRunPing").addEventListener("click", runPingTool);

    // Modal close
    $("closeModalBtn").addEventListener("click", closeDetailModal);
    $("detailModal").addEventListener("click", (e) => {
      if (e.target === $("detailModal")) closeDetailModal();
    });

    // Interactive chart tooltips
    attachChartInteraction(
      "historyTrendChart",
      "trendTooltip",
      () => trendMeta,
      (idx) => drawHistoryTrendChart(idx),
      (m) => {
        const r = m.rec;
        return (
          "<b>" + fmtDateTime(r.timestamp) + "</b><br>" +
          "تحميل: " + fmtSpeed(r.downloadMbps, 1) + " " + unitLabel() +
          " • رفع: " + fmtSpeed(r.uploadMbps, 1) + " " + unitLabel() + "<br>" +
          "بينغ: " + r.pingMs + " ms • تذبذب: " + r.jitterMs + " ms • " + escapeHtml(r.connType || "")
        );
      }
    );

    attachChartInteraction(
      "savedTimelineChart",
      "timelineTooltip",
      () => timelineMeta,
      (idx) => drawSavedTimelineChart(idx),
      (m) => {
        const r = m.row;
        return (
          "<b>" + fmtDateTime(r.timestamp) + "</b><br>" +
          "تحميل حي: " + fmtSpeed(r.rxMbps, 2) + " " + unitLabel() +
          " • رفع: " + fmtSpeed(r.txMbps, 2) + " " + unitLabel() +
          (r.pingMs >= 0 ? "<br>بينغ: " + r.pingMs + " ms" : "")
        );
      }
    );

    window.addEventListener("resize", redrawVisibleCharts);
  }

  function runPingTool() {
    const host = ($("pingHostInput").value || "").trim();
    if (!host) return;
    if (!hasNative) {
      showToast("أداة الفحص تعمل داخل تطبيق أندرويد");
      return;
    }
    $("btnRunPing").disabled = true;
    $("btnRunPing").textContent = "جاري...";
    NetPulseNative.runPingTool(host, 5);
  }

  // ===================== BOOTSTRAP =====================
  function boot() {
    initGauge();
    bindEvents();
    applyTheme(state.theme);
    applyUnit(state.unit);
    loadMonitorConfig();
    refreshAllData();
    if (hasNative) {
      NetPulseNative.requestNetworkInfo(true);
    }
    requestAnimationFrame(animateGaugeLoop);
  }

  document.addEventListener("DOMContentLoaded", boot);
})();
