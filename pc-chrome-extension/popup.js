const KEYS = {
  apiToken: "pr_api_token",
  igAccount: "pr_ig_account",
  ttAccount: "pr_tt_account",
  xAccount: "pr_x_account",
  subscriptionOnly: "pr_sub_only",
  taskFilterMode: "pr_task_filter_mode",
  minPauseSec: "pr_min_pause_sec",
  dailyCap: "pr_daily_cap",
  dailyCount: "pr_daily_count",
  dailyDate: "pr_daily_date",
  runtime: "pr_runtime",
  wantedRunning: "pr_wanted_running",
  logs: "pr_logs",
  liveLimits: "pr_live_limits",
  defaultAllMigratedV24: "pr_default_all_v24"
};

const DEFAULT_DAILY_CAP = 100;
const el = (id) => document.getElementById(id);

let activeLogFilter = "all";
let lastRenderedLogs = [];

function todayKey() {
  const d = new Date();
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}

function formatClockTime(ts) {
  if (!ts || !Number.isFinite(Number(ts))) return "";
  const d = new Date(Number(ts));
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}:${String(d.getSeconds()).padStart(2, "0")}`;
}

function formatWaitShort(totalSec) {
  const s = Math.max(0, Math.round(Number(totalSec) || 0));
  if (s >= 3600) {
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    return m > 0 ? `${h}h${String(m).padStart(2, "0")}` : `${h}h`;
  }
  if (s >= 60) return `${Math.floor(s / 60)}m`;
  return `${s}s`;
}

function sendBg(msg) {
  return new Promise((resolve) => {
    try {
      chrome.runtime.sendMessage(msg, (response) => {
        if (chrome.runtime.lastError) {
          resolve({ ok: false, error: chrome.runtime.lastError.message });
        } else {
          resolve(response || { ok: true });
        }
      });
    } catch (e) {
      resolve({ ok: false, error: e.message || "Erreur extension" });
    }
  });
}

function switchTab(name) {
  document.querySelectorAll(".tab-btn").forEach((btn) => {
    const active = btn.dataset.tab === name;
    btn.classList.toggle("is-active", active);
    btn.setAttribute("aria-selected", String(active));
  });
  document.querySelectorAll(".tab-panel").forEach((panel) => {
    panel.classList.toggle("is-active", panel.id === `tab-${name}`);
  });
}

function goToSettingField(fieldId) {
  switchTab("settings");
  const target = el(fieldId);
  if (target) {
    setTimeout(() => target.focus(), 60);
  }
}

function classifyLog(text) {
  const low = String(text || "").toLowerCase();
  if (
    low.includes("validée") ||
    low.includes("confirmé !") ||
    low.includes("réussie") ||
    low.includes("nouvelle clé") ||
    low.includes("retour auto")
  ) {
    return "is-ok";
  }
  if (
    low.includes("erreur") ||
    low.includes("refusé") ||
    low.includes("échec") ||
    low.includes("failed") ||
    low.includes("bloqué") ||
    low.includes("ignoré") ||
    low.includes("manquant") ||
    low.includes("hors connexion")
  ) {
    return "is-err";
  }
  if (
    low.includes("pause") ||
    low.includes("attente") ||
    low.includes("vide") ||
    low.includes("limite") ||
    low.includes("reprise") ||
    low.includes("repos") ||
    low.includes("plafond") ||
    low.includes("flood") ||
    low.includes("signalé") ||
    low.includes("0 tâche") ||
    low.includes("évitement") ||
    low.includes("anti-rejet") ||
    low.includes("bascule auto")
  ) {
    return "is-warn";
  }
  return "is-info";
}

function filterLogsList(logs, filter) {
  if (filter === "ok") return logs.filter((l) => classifyLog(l) === "is-ok");
  if (filter === "alert") {
    return logs.filter((l) => {
      const c = classifyLog(l);
      return c === "is-err" || c === "is-warn";
    });
  }
  return logs;
}

function buildLogElements(container, logs, limit, emptyLabel) {
  container.replaceChildren();
  const slice = limit ? logs.slice(0, limit) : logs;
  if (slice.length === 0) {
    const empty = document.createElement("div");
    empty.className = "log-empty";
    empty.textContent = emptyLabel || "Aucune activité pour le moment.";
    container.appendChild(empty);
    return;
  }

  for (const raw of slice) {
    const parts = String(raw || "").split(" • ");
    const hasTime = parts.length > 1 && /^\d{2}:\d{2}:\d{2}$/.test(parts[0]);
    const time = hasTime ? parts[0] : "";
    const msg = hasTime ? parts.slice(1).join(" • ") : String(raw || "");

    const row = document.createElement("div");
    row.className = `log-item ${classifyLog(msg)}`;

    const dot = document.createElement("span");
    dot.className = "log-dot";
    row.appendChild(dot);

    if (time) {
      const t = document.createElement("span");
      t.className = "log-time";
      t.textContent = time;
      row.appendChild(t);
    }

    const m = document.createElement("span");
    m.className = "log-msg";
    m.textContent = msg;
    row.appendChild(m);

    container.appendChild(row);
  }
}

function showNotice(targetId, text, level) {
  const box = el(targetId);
  if (!text) {
    box.className = targetId === "globalNotice" ? "notice global hidden" : "notice hidden";
    box.textContent = "";
    return;
  }
  box.textContent = text;
  box.className = targetId === "globalNotice" ? `notice global ${level}` : `notice ${level}`;
}

function renderFilteredJournal() {
  const filtered = filterLogsList(lastRenderedLogs, activeLogFilter);
  const emptyText =
    activeLogFilter === "all"
      ? "Aucune activité pour le moment."
      : "Aucun événement dans cette catégorie.";
  buildLogElements(el("logList"), filtered, 0, emptyText);
}

function renderState(data) {
  const runtime = data[KEYS.runtime] || { running: false, status: "Prêt au démarrage", error: null };
  const daily = data[KEYS.dailyDate] === todayKey() ? Number(data[KEYS.dailyCount] || 0) : 0;
  const logs = Array.isArray(data[KEYS.logs]) ? data[KEYS.logs] : [];
  lastRenderedLogs = logs;

  const hasToken = Boolean(PrSocialApi.sanitizeToken(data[KEYS.apiToken] || ""));
  const ig = PrSocialApi.normalizeAccountIdentity(data[KEYS.igAccount] || "");
  const tt = PrSocialApi.normalizeAccountIdentity(data[KEYS.ttAccount] || "");
  const xAcc = PrSocialApi.normalizeAccountIdentity(data[KEYS.xAccount] || "");

  // Daily counter & dynamic daily cap bar
  const rawCap = data[KEYS.dailyCap];
  const dailyCap = rawCap === undefined || rawCap === null
    ? DEFAULT_DAILY_CAP
    : Math.min(2000, Math.max(0, Math.round(Number(rawCap) || 0)));
  el("dailyCount").textContent = String(daily);
  const paceFill = el("paceFill");
  if (dailyCap > 0) {
    const pct = Math.min(100, Math.round((daily / dailyCap) * 100));
    paceFill.style.width = `${pct}%`;
    paceFill.classList.toggle("is-high", daily >= dailyCap);
    el("paceLabel").textContent = daily >= dailyCap
      ? `${daily} / ${dailyCap} atteint`
      : `${daily} / ${dailyCap} plafond`;
  } else {
    paceFill.style.width = "100%";
    paceFill.classList.remove("is-high");
    el("paceLabel").textContent = `${daily} • Illimité`;
  }

  el("startBtn").disabled = Boolean(runtime.running);
  el("stopBtn").disabled = !runtime.running && !data[KEYS.wantedRunning];

  const badge = el("statusBadge");
  const badgeText = el("statusBadgeText");
  const msg = el("statusMessage");
  const rail = el("heroRail");
  const waitPill = el("waitPill");
  const heartbeat = el("lastHeartbeatLabel");

  const waitSec = Math.max(0, Number(runtime.waitSec || 0) || 0);
  const isWaiting = Boolean(
    runtime.running &&
      (waitSec > 0 || /reprise|attente|pause|plafond|repos|flood|file .* vide|0 tâche/i.test(runtime.status || ""))
  );

  if (runtime.error && !runtime.running) {
    badge.className = "status-pill is-error";
    badgeText.textContent = "Erreur";
    msg.textContent = runtime.error;
    msg.className = "activity-text is-error";
    rail.className = "hero-rail is-error";
    waitPill.classList.add("hidden");
  } else if (isWaiting) {
    badge.className = "status-pill is-warn";
    badgeText.textContent = /plafond jour/i.test(runtime.status || "")
      ? "Plafond"
      : /reprise/i.test(runtime.status || "")
        ? "Reprise"
        : "Attente";
    msg.textContent = runtime.status || "En attente...";
    msg.className = "activity-text";
    rail.className = "hero-rail is-warn";
    if (waitSec > 0) {
      waitPill.textContent = formatWaitShort(waitSec);
      waitPill.classList.remove("hidden");
    } else {
      waitPill.classList.add("hidden");
    }
  } else if (runtime.running) {
    badge.className = "status-pill is-running";
    badgeText.textContent = "Actif";
    msg.textContent = runtime.status || "En cours...";
    msg.className = "activity-text";
    rail.className = "hero-rail is-running";
    waitPill.classList.add("hidden");
  } else {
    badge.className = "status-pill is-idle";
    badgeText.textContent = "Prêt";
    msg.textContent = runtime.status || "Prêt au démarrage";
    msg.className = "activity-text";
    rail.className = "hero-rail";
    waitPill.classList.add("hidden");
  }

  const lastBeat = formatClockTime(runtime.lastHeartbeat);
  heartbeat.textContent = lastBeat ? `Mis à jour à ${lastBeat}` : "En attente de lancement";

  // Live PR.social Limits
  const limitsCard = el("liveLimitsCard");
  const limitsBody = el("liveLimitsBody");
  const warmupBadge = el("warmupBadge");
  const fallbackBadge = el("fallbackBadge");
  const liveLimits = data[KEYS.liveLimits];
  const limAcc = liveLimits && Array.isArray(liveLimits.accounts) ? liveLimits.accounts[0] : null;
  if (limAcc && (limAcc.follow || limAcc.like)) {
    limitsCard.classList.remove("hidden");
    warmupBadge.classList.toggle("hidden", !limAcc.warmup);
    const activeFilterMode = data[KEYS.taskFilterMode] || (data[KEYS.subscriptionOnly] ? "follow" : "all");
    fallbackBadge.classList.toggle("hidden", !runtime.autoFallbackActive || activeFilterMode === "like");
    limitsBody.replaceChildren();
    const buildBox = (title, action) => {
      const box = document.createElement("div");
      const capped = Boolean(action && action.waitSec > 0 && (action.limit === "hour" || action.limit === "day" || action.limit === "rest"));
      box.className = capped ? "limit-box is-capped" : "limit-box";

      const head = document.createElement("div");
      head.className = "limit-title";
      const tSpan = document.createElement("span");
      tSpan.textContent = title;
      head.appendChild(tSpan);
      if (action && action.waitSec > 0) {
        const wSpan = document.createElement("span");
        wSpan.className = "limit-wait";
        wSpan.textContent = formatWaitShort(action.waitSec);
        head.appendChild(wSpan);
      }
      box.appendChild(head);

      const meta = document.createElement("div");
      meta.className = "limit-meta";
      const parts = [];
      if (action && action.hourCap > 0) parts.push(`${action.hourUsed}/${action.hourCap}h`);
      if (action && action.dayCap > 0) parts.push(`${action.dayUsed}/${action.dayCap}j`);
      meta.textContent = parts.length > 0 ? parts.join(" • ") : (capped ? "En pause" : "Disponible");
      box.appendChild(meta);
      return box;
    };
    limitsBody.appendChild(buildBox("IG Abo", limAcc.follow));
    limitsBody.appendChild(buildBox("IG J'aime", limAcc.like));
  } else {
    limitsCard.classList.add("hidden");
  }

  // Overview interactive chips
  el("overviewIg").textContent = ig ? `@${ig}` : "Auto-détection";
  el("overviewTt").textContent = tt ? `@${tt}` : "Auto-détection";
  el("overviewX").textContent = xAcc ? `@${xAcc}` : "Auto-détection";
  const filterMode = data[KEYS.taskFilterMode] || (data[KEYS.subscriptionOnly] ? "follow" : "all");
  el("overviewFilter").textContent =
    filterMode === "like" ? "J'aime seuls" : filterMode === "follow" ? "Abonnements" : "Abo + J'aime";
  const keyChip = el("overviewKey");
  keyChip.textContent = hasToken ? "Configurée" : "À renseigner";
  keyChip.className = hasToken ? "chip-value is-ok" : "chip-value is-missing";

  // Logs
  const countBadge = el("logCountBadge");
  if (logs.length > 0) {
    countBadge.textContent = String(logs.length);
    countBadge.classList.remove("hidden");
  } else {
    countBadge.classList.add("hidden");
  }
  buildLogElements(el("miniLogList"), logs, 3, "Aucune activité pour le moment.");
  renderFilteredJournal();
}

async function saveSettings() {
  const rawCapVal = el("dailyCap").value.trim();
  const parsedCap = rawCapVal === "" ? DEFAULT_DAILY_CAP : Number(rawCapVal);
  const dailyCap = Number.isFinite(parsedCap) ? Math.min(2000, Math.max(0, Math.round(parsedCap))) : DEFAULT_DAILY_CAP;
  el("dailyCap").value = String(dailyCap);
  const selectedFilter = el("taskFilter").value;
  const normalizedFilter = selectedFilter === "like" || selectedFilter === "follow" ? selectedFilter : "all";
  await chrome.storage.local.set({
    [KEYS.apiToken]: PrSocialApi.sanitizeToken(el("apiToken").value),
    [KEYS.igAccount]: PrSocialApi.normalizeAccountIdentity(el("igAccount").value),
    [KEYS.ttAccount]: PrSocialApi.normalizeAccountIdentity(el("ttAccount").value),
    [KEYS.xAccount]: PrSocialApi.normalizeAccountIdentity(el("xAccount").value),
    [KEYS.subscriptionOnly]: normalizedFilter === "follow",
    [KEYS.taskFilterMode]: normalizedFilter,
    [KEYS.minPauseSec]: Math.min(30, Math.max(0, Number(el("minPause").value || 0) || 0)),
    [KEYS.dailyCap]: dailyCap
  });
}

async function init() {
  const data = await chrome.storage.local.get(Object.values(KEYS));
  if (!data[KEYS.defaultAllMigratedV24]) {
    data[KEYS.subscriptionOnly] = false;
    data[KEYS.taskFilterMode] = "all";
    data[KEYS.defaultAllMigratedV24] = true;
    await chrome.storage.local.set({
      [KEYS.subscriptionOnly]: false,
      [KEYS.taskFilterMode]: "all",
      [KEYS.defaultAllMigratedV24]: true
    });
  }
  el("apiToken").value = data[KEYS.apiToken] || "";
  el("igAccount").value = data[KEYS.igAccount] || "";
  el("ttAccount").value = data[KEYS.ttAccount] || "";
  el("xAccount").value = data[KEYS.xAccount] || "";
  const storedFilter = data[KEYS.taskFilterMode] || (data[KEYS.subscriptionOnly] ? "follow" : "all");
  el("taskFilter").value = storedFilter === "like" || storedFilter === "follow" ? storedFilter : "all";
  el("minPause").value = String(Number(data[KEYS.minPauseSec] || 0));
  const rawCap = data[KEYS.dailyCap];
  el("dailyCap").value = String(
    rawCap === undefined || rawCap === null
      ? DEFAULT_DAILY_CAP
      : Math.min(2000, Math.max(0, Math.round(Number(rawCap) || 0)))
  );
  renderState(data);
  await sendBg({ type: "PING" });
}

document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.addEventListener("click", () => switchTab(btn.dataset.tab));
});

document.querySelectorAll(".filter-pill").forEach((pill) => {
  pill.addEventListener("click", () => {
    activeLogFilter = pill.dataset.filter || "all";
    document.querySelectorAll(".filter-pill").forEach((p) => {
      p.classList.toggle("is-active", p === pill);
    });
    renderFilteredJournal();
  });
});

el("chipIgBtn").addEventListener("click", () => goToSettingField("igAccount"));
el("chipTtBtn").addEventListener("click", () => goToSettingField("ttAccount"));
el("chipXBtn").addEventListener("click", () => goToSettingField("xAccount"));
el("chipFilterBtn").addEventListener("click", () => goToSettingField("taskFilter"));
el("chipKeyBtn").addEventListener("click", () => goToSettingField("apiToken"));
el("openLogsBtn").addEventListener("click", () => switchTab("logs"));

el("toggleTokenBtn").addEventListener("click", () => {
  const input = el("apiToken");
  const show = input.type === "password";
  input.type = show ? "text" : "password";
  el("eyeOpenIcon").classList.toggle("hidden", show);
  el("eyeClosedIcon").classList.toggle("hidden", !show);
});

el("saveBtn").addEventListener("click", async () => {
  await saveSettings();
  showNotice("globalNotice", "", "ok");
  showNotice("testResult", "Paramètres enregistrés localement.", "ok");
});

el("copyLogBtn").addEventListener("click", async () => {
  const btn = el("copyLogBtn");
  const filtered = filterLogsList(lastRenderedLogs, activeLogFilter);
  if (filtered.length === 0) {
    btn.textContent = "Vide";
    setTimeout(() => { btn.textContent = "Copier"; }, 1200);
    return;
  }
  try {
    await navigator.clipboard.writeText(filtered.join("\n"));
    btn.textContent = "Copié ✓";
  } catch (_) {
    btn.textContent = "Échec";
  }
  setTimeout(() => { btn.textContent = "Copier"; }, 1500);
});

el("clearLogBtn").addEventListener("click", async () => {
  await chrome.storage.local.set({ [KEYS.logs]: [] });
});

el("testBtn").addEventListener("click", async () => {
  const testBtn = el("testBtn");
  const label = el("testBtnLabel");
  testBtn.disabled = true;
  label.textContent = "Test...";
  showNotice("testResult", "Vérification de la connexion PR.social...", "warn");
  try {
    await saveSettings();
    const summary = await PrSocialApi.testConnection(el("apiToken").value);
    if (summary.errorMessage) {
      showNotice("testResult", summary.errorMessage, "err");
      return;
    }
    const normIg = PrSocialApi.normalizeAccountIdentity(el("igAccount").value);
    if (summary.instagramAccounts.length > 0 && (!normIg || !summary.instagramAccounts.includes(normIg))) {
      el("igAccount").value = summary.instagramAccounts[0];
    }
    const normTt = PrSocialApi.normalizeAccountIdentity(el("ttAccount").value);
    if (summary.tiktokAccounts.length > 0 && (!normTt || !summary.tiktokAccounts.includes(normTt))) {
      el("ttAccount").value = summary.tiktokAccounts[0];
    }
    const normX = PrSocialApi.normalizeAccountIdentity(el("xAccount").value);
    if (summary.twitterAccounts && summary.twitterAccounts.length > 0 && (!normX || !summary.twitterAccounts.includes(normX))) {
      el("xAccount").value = summary.twitterAccounts[0];
    }
    await saveSettings();

    const lines = [
      `Connecté • ${summary.supportedServicesCount} services IG/TikTok/X • ${summary.accountsCount} compte(s).`
    ];
    if (summary.instagramAccounts.length) lines.push(`IG : ${summary.instagramAccounts.join(", ")}`);
    if (summary.tiktokAccounts.length) lines.push(`TikTok : ${summary.tiktokAccounts.join(", ")}`);
    if (summary.twitterAccounts && summary.twitterAccounts.length) lines.push(`X : ${summary.twitterAccounts.join(", ")}`);
    if (summary.accountsWarning) lines.push(summary.accountsWarning);

    showNotice("testResult", lines.join(" • "), summary.accountsWarning ? "warn" : "ok");
  } finally {
    testBtn.disabled = false;
    label.textContent = "Tester";
  }
});

el("startBtn").addEventListener("click", async () => {
  showNotice("globalNotice", "", "ok");
  const token = PrSocialApi.sanitizeToken(el("apiToken").value);
  if (!token) {
    goToSettingField("apiToken");
    showNotice("testResult", "Collez d'abord votre clé API PR.social (prsa_...).", "err");
    return;
  }
  await saveSettings();
  const res = await sendBg({ type: "START" });
  if (!res.ok) {
    showNotice("globalNotice", `Impossible de démarrer : ${res.error || "rechargez l'extension."}`, "err");
  }
});

el("stopBtn").addEventListener("click", async () => {
  showNotice("globalNotice", "", "ok");
  await sendBg({ type: "STOP" });
});

chrome.storage.onChanged.addListener(async () => {
  const data = await chrome.storage.local.get(Object.values(KEYS));
  renderState(data);
});

init();
