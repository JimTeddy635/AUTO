/**
 * Service Worker MV3 : orchestre la boucle PR.social API v1, la confirmation
 * automatique Instagram (1er J'aime / /accounts/confirm?post=1), les pauses
 * humanisées, la reprise automatique après veille MV3 et une fenêtre dédiée
 * non-throttlée Instagram/TikTok.
 */
importScripts("api.js");

const STORAGE_KEYS = {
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
  restartAfterMs: "pr_restart_after_ms",
  restartAttempt: "pr_restart_attempt",
  avoidStats: "pr_avoid_stats",
  liveLimits: "pr_live_limits",
  defaultAllMigratedV24: "pr_default_all_v24"
};

const SERVICES_REFRESH_MS = 40000;
const LIMITS_REFRESH_MS = 30000;
const MAX_LOGS = 8;
const MAX_AUTO_RESTART_SEC = 120;

let running = false;
let loopPromise = null;
let workerWindowId = null;
let workerTabId = null;
let autoRestartTimer = null;
let wakeWaitLoop = false;

function isAuthErrorMessage(msg) {
  return /clé api.*invalide|api_token_invalid|refusé|401|403|unauthorized|invalid_key/i.test(String(msg || ""));
}

function clearAutoRestartTimer() {
  if (autoRestartTimer) {
    clearTimeout(autoRestartTimer);
    autoRestartTimer = null;
  }
}

function isBrowserOnline() {
  return typeof navigator === "undefined" || navigator.onLine !== false;
}

function avoidanceCooldownSeconds(streak) {
  if (streak <= 2) return 120;
  if (streak === 3) return 300;
  if (streak === 4) return 900;
  return 1800;
}

async function loadAvoidStats() {
  try {
    const data = await chrome.storage.local.get([STORAGE_KEYS.avoidStats]);
    const raw = data[STORAGE_KEYS.avoidStats];
    return raw && typeof raw === "object" ? raw : {};
  } catch (_) {
    return {};
  }
}

async function saveAvoidStats(statsObj) {
  try {
    await chrome.storage.local.set({ [STORAGE_KEYS.avoidStats]: statsObj });
  } catch (_) {
    // ignore storage errors
  }
}

async function stopOffline(reason = "Hors connexion : reconnectez Internet pour relancer.") {
  running = false;
  await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
  await resetAutoRestartState();
  chrome.alarms.clear("keepalive");
  await closeWorkerTab();
  await setRuntime({ running: false, status: "Hors connexion", waitSec: 0, error: reason }, true);
}

async function resetAutoRestartState() {
  clearAutoRestartTimer();
  await chrome.storage.local.set({
    [STORAGE_KEYS.restartAfterMs]: 0,
    [STORAGE_KEYS.restartAttempt]: 0
  });
}

async function scheduleAutoRestart(reason) {
  const data = await chrome.storage.local.get([STORAGE_KEYS.wantedRunning, STORAGE_KEYS.restartAttempt]);
  if (!data[STORAGE_KEYS.wantedRunning]) return;

  const attempt = (Number(data[STORAGE_KEYS.restartAttempt] || 0) || 0) + 1;
  const delaySec = Math.min(MAX_AUTO_RESTART_SEC, 15 * Math.pow(2, Math.min(attempt - 1, 3)));
  const restartAt = Date.now() + delaySec * 1000;

  await chrome.storage.local.set({
    [STORAGE_KEYS.restartAttempt]: attempt,
    [STORAGE_KEYS.restartAfterMs]: restartAt
  });
  chrome.alarms.create("keepalive", { periodInMinutes: 0.5 });

  await setRuntime(
    {
      running: true,
      waitSec: delaySec,
      status: `${reason} • Reprise auto dans ${delaySec}s`,
      error: null
    },
    true
  );

  clearAutoRestartTimer();
  autoRestartTimer = setTimeout(() => {
    autoRestartTimer = null;
    ensureRecoveredIfWanted();
  }, delaySec * 1000);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const rand = (min, max) => Math.floor(Math.random() * (max - min + 1)) + min;

function todayKey() {
  const d = new Date();
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}

function secondsUntilNextMidnight() {
  const now = new Date();
  const next = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1, 0, 0, 5);
  return Math.max(5, Math.ceil((next.getTime() - now.getTime()) / 1000));
}

function nowTimeStr() {
  const d = new Date();
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}:${String(d.getSeconds()).padStart(2, "0")}`;
}

function accountKey(platform, identity) {
  return `${platform}:${PrSocialApi.normalizeAccountIdentity(identity)}`;
}

function actionKey(accKey, taskKind) {
  return `${accKey}:${taskKind}`;
}

function serviceAccountKey(serviceId, accKey) {
  return `${serviceId}:${accKey}`;
}

function pruneExpired(map, now, reasonMap = null) {
  for (const [k, until] of map.entries()) {
    if (until <= now) {
      map.delete(k);
      if (reasonMap) reasonMap.delete(k);
    }
  }
}

function formatDurationCompact(totalSec) {
  const s = Math.max(0, Math.round(Number(totalSec) || 0));
  if (s >= 3600) {
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    return m > 0 ? `${h}h${String(m).padStart(2, "0")}` : `${h}h`;
  }
  if (s >= 60) {
    const m = Math.floor(s / 60);
    const rem = s % 60;
    return rem > 0 && m < 10 ? `${m}m${String(rem).padStart(2, "0")}` : `${m} min`;
  }
  return `${s}s`;
}

function formatClockEta(totalSec) {
  const s = Math.max(0, Math.round(Number(totalSec) || 0));
  const d = new Date(Date.now() + s * 1000);
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}

function formatPaceLimitReason(label, pace, restUntil) {
  if (pace?.limit === "rest" || restUntil) {
    return `${label} : repos compte`;
  }
  if (pace?.limit === "day") {
    return pace.dayCap > 0
      ? `${label} : plafond jour (${pace.dayUsed}/${pace.dayCap})`
      : `${label} : plafond jour`;
  }
  if (pace?.limit === "hour") {
    return pace.hourCap > 0
      ? `${label} : plafond heure (${pace.hourUsed}/${pace.hourCap})`
      : `${label} : plafond heure`;
  }
  return `${label} : cadence`;
}

function describeActiveWaitReason(targets, now, globalApiCooldownUntil, unconfirmedKeys, hasConfirmReason, allZero, maps, reasonMaps, fallbackReason) {
  if (globalApiCooldownUntil > now) return "Pause API globale (429/maint.)";
  if (hasConfirmReason && targets.every((t) => unconfirmedKeys.has(accountKey(t.platform, t.accountIdentity)))) {
    return "Confirmation IG en attente";
  }
  if (allZero) return "0 tâche ouverte sur PR.social";
  let bestUntil = Infinity;
  let bestReason = null;
  for (const t of targets) {
    if (t.available === 0) continue;
    const accKey = accountKey(t.platform, t.accountIdentity);
    const actKey = actionKey(accKey, t.taskKind);
    const svcKey = serviceAccountKey(t.serviceId, accKey);
    const blockers = [];
    const platUntil = maps.platformCooldowns.get(t.platform) || 0;
    if (platUntil > now) blockers.push([platUntil, reasonMaps.platformReasons.get(t.platform) || `Limite app ${t.label}`]);
    const accUntil = maps.accountCooldowns.get(accKey) || 0;
    if (accUntil > now) blockers.push([accUntil, reasonMaps.accountReasons.get(accKey) || `Cadence ${t.label}`]);
    const actUntil = maps.accountActionCooldowns.get(actKey) || 0;
    if (actUntil > now) blockers.push([actUntil, reasonMaps.accountActionReasons.get(actKey) || `Limite ${t.label}`]);
    const svcUntil = maps.serviceAccountCooldowns.get(svcKey) || 0;
    if (svcUntil > now) blockers.push([svcUntil, reasonMaps.serviceAccountReasons.get(svcKey) || `File ${t.label} vide`]);
    if (blockers.length > 0) {
      blockers.sort((a, b) => b[0] - a[0]);
      if (blockers[0][0] < bestUntil) {
        bestUntil = blockers[0][0];
        bestReason = blockers[0][1];
      }
    }
  }
  return bestReason || fallbackReason;
}

async function addLog(message) {
  try {
    const data = await chrome.storage.local.get([STORAGE_KEYS.logs]);
    const list = Array.isArray(data[STORAGE_KEYS.logs]) ? data[STORAGE_KEYS.logs] : [];
    const entry = `${nowTimeStr()} • ${String(message || "")}`;
    if (list[0] === entry) return;
    const next = [entry, ...list].slice(0, MAX_LOGS);
    await chrome.storage.local.set({ [STORAGE_KEYS.logs]: next });
  } catch (_) {
    // Ignore storage errors
  }
}

async function getConfig() {
  const data = await chrome.storage.local.get(Object.values(STORAGE_KEYS));
  const today = todayKey();
  const dailyCount = data[STORAGE_KEYS.dailyDate] === today ? Number(data[STORAGE_KEYS.dailyCount] || 0) : 0;
  const rawCap = data[STORAGE_KEYS.dailyCap];
  const dailyCap = rawCap === undefined || rawCap === null
    ? 100
    : Math.min(2000, Math.max(0, Math.round(Number(rawCap) || 0)));
    const rawFilter = data[STORAGE_KEYS.taskFilterMode];
    const taskFilterMode =
      rawFilter === "like" || rawFilter === "follow" || rawFilter === "all"
        ? rawFilter
        : data[STORAGE_KEYS.subscriptionOnly]
          ? "follow"
          : "all";
    return {
    apiToken: PrSocialApi.sanitizeToken(data[STORAGE_KEYS.apiToken] || ""),
    igAccount: PrSocialApi.normalizeAccountIdentity(data[STORAGE_KEYS.igAccount] || ""),
    ttAccount: PrSocialApi.normalizeAccountIdentity(data[STORAGE_KEYS.ttAccount] || ""),
    xAccount: PrSocialApi.normalizeAccountIdentity(data[STORAGE_KEYS.xAccount] || ""),
    subscriptionOnly: taskFilterMode === "follow",
    taskFilterMode,
    minPauseSec: Math.min(30, Math.max(0, Number(data[STORAGE_KEYS.minPauseSec] || 0) || 0)),
    dailyCap,
    dailyCount,
    wantedRunning: Boolean(data[STORAGE_KEYS.wantedRunning])
  };
}

async function incrementDailyCount() {
  const today = todayKey();
  const data = await chrome.storage.local.get([STORAGE_KEYS.dailyDate, STORAGE_KEYS.dailyCount]);
  const current = data[STORAGE_KEYS.dailyDate] === today ? Number(data[STORAGE_KEYS.dailyCount] || 0) : 0;
  const next = current + 1;
  await chrome.storage.local.set({
    [STORAGE_KEYS.dailyDate]: today,
    [STORAGE_KEYS.dailyCount]: next
  });
  return next;
}

async function setRuntime(patch, logIt = false) {
  const data = await chrome.storage.local.get([STORAGE_KEYS.runtime]);
  const prev = data[STORAGE_KEYS.runtime] || {
    running: false,
    status: "Prêt",
    error: null,
    waitSec: 0,
    lastHeartbeat: 0
  };
  const next = { ...prev, ...patch, lastHeartbeat: Date.now() };
  await chrome.storage.local.set({ [STORAGE_KEYS.runtime]: next });
  chrome.action.setBadgeText({ text: next.running ? "ON" : "" });
  chrome.action.setBadgeBackgroundColor({ color: next.error ? "#DC2626" : "#15803D" });
  if (logIt && (patch.error || patch.status)) {
    await addLog(patch.error || patch.status);
  }
}

function buildAlternatingTargets(services, accounts, cfg) {
  // Mode "like" : strictement J'aime uniquement (aucun Follow). Sinon inclut FOLLOW et LIKE pour bascule auto.
  const isLikeOnly = cfg.taskFilterMode === "like";
  const isFollowMode = cfg.taskFilterMode === "follow";
  const allowed = isLikeOnly ? new Set(["LIKE"]) : new Set(["FOLLOW", "LIKE"]);
  const igAccount =
    cfg.igAccount ||
    accounts.find((a) => a.platform === "INSTAGRAM" && a.available && a.isConfirmed)?.identity ||
    accounts.find((a) => a.platform === "INSTAGRAM" && a.available)?.identity ||
    "";
  const ttAccount =
    cfg.ttAccount ||
    accounts.find((a) => a.platform === "TIKTOK" && a.available && a.isConfirmed)?.identity ||
    accounts.find((a) => a.platform === "TIKTOK" && a.available)?.identity ||
    "";
  const xAccount =
    cfg.xAccount ||
    accounts.find((a) => a.platform === "TWITTER" && a.available && a.isConfirmed)?.identity ||
    accounts.find((a) => a.platform === "TWITTER" && a.available)?.identity ||
    "";

  const igConfirmed = accounts.find((a) => a.platform === "INSTAGRAM" && a.identity === igAccount)?.isConfirmed ?? true;

  const igTargets = igAccount
    ? services
        .filter((s) => s.platform === "INSTAGRAM" && allowed.has(s.taskKind))
        .sort((a, b) => {
          const priA = !igConfirmed ? (a.taskKind === "LIKE" ? 0 : 1) : (a.taskKind === "FOLLOW" ? 0 : 1);
          const priB = !igConfirmed ? (b.taskKind === "LIKE" ? 0 : 1) : (b.taskKind === "FOLLOW" ? 0 : 1);
          const availA = a.available === 0 ? 1 : 0;
          const availB = b.available === 0 ? 1 : 0;
          return priA - priB || availA - availB || b.rewardUsd - a.rewardUsd;
        })
        .map((s) => ({
          platform: "INSTAGRAM",
          taskKind: s.taskKind,
          serviceId: s.serviceId,
          accountIdentity: igAccount,
          available: s.available ?? -1,
          delaySec: s.delaySec ?? 15,
          isFallback: Boolean(isFollowMode && s.taskKind === "LIKE"),
          label: `IG ${s.taskKind === "LIKE" ? "J'aime" : "Abo"}`
        }))
    : [];

  const ttTargets = ttAccount
    ? services
        .filter((s) => s.platform === "TIKTOK" && allowed.has(s.taskKind))
        .sort((a, b) => {
          const priA = a.taskKind === "FOLLOW" ? 0 : 1;
          const priB = b.taskKind === "FOLLOW" ? 0 : 1;
          const availA = a.available === 0 ? 1 : 0;
          const availB = b.available === 0 ? 1 : 0;
          return priA - priB || availA - availB || b.rewardUsd - a.rewardUsd;
        })
        .map((s) => ({
          platform: "TIKTOK",
          taskKind: s.taskKind,
          serviceId: s.serviceId,
          accountIdentity: ttAccount,
          available: s.available ?? -1,
          delaySec: s.delaySec ?? 15,
          isFallback: Boolean(isFollowMode && s.taskKind === "LIKE"),
          label: `TikTok ${s.taskKind === "LIKE" ? "J'aime" : "Abo"}`
        }))
    : [];

  const xTargets = xAccount
    ? services
        .filter((s) => s.platform === "TWITTER" && allowed.has(s.taskKind))
        .sort((a, b) => {
          const priA = a.taskKind === "FOLLOW" ? 0 : 1;
          const priB = b.taskKind === "FOLLOW" ? 0 : 1;
          const availA = a.available === 0 ? 1 : 0;
          const availB = b.available === 0 ? 1 : 0;
          return priA - priB || availA - availB || b.rewardUsd - a.rewardUsd;
        })
        .map((s) => ({
          platform: "TWITTER",
          taskKind: s.taskKind,
          serviceId: s.serviceId,
          accountIdentity: xAccount,
          available: s.available ?? -1,
          delaySec: s.delaySec ?? 15,
          isFallback: Boolean(isFollowMode && s.taskKind === "LIKE"),
          label: `X ${s.taskKind === "LIKE" ? "J'aime" : "Abo"}`
        }))
    : [];

  const combined = [];
  const maxLen = Math.max(igTargets.length, ttTargets.length, xTargets.length);
  for (let i = 0; i < maxLen; i++) {
    if (i < igTargets.length) combined.push(igTargets[i]);
    if (i < ttTargets.length) combined.push(ttTargets[i]);
    if (i < xTargets.length) combined.push(xTargets[i]);
  }
  return combined;
}

function isTargetBlocked(item, now, maps) {
  if (item.available === 0) return true;
  const accKey = accountKey(item.platform, item.accountIdentity);
  if ((maps.platformCooldowns.get(item.platform) || 0) > now) return true;
  if ((maps.accountCooldowns.get(accKey) || 0) > now) return true;
  if ((maps.accountActionCooldowns.get(actionKey(accKey, item.taskKind)) || 0) > now) return true;
  if ((maps.serviceAccountCooldowns.get(serviceAccountKey(item.serviceId, accKey)) || 0) > now) return true;
  return false;
}

function pickNextTarget(targets, startIndex, now, unconfirmedKeys, maps) {
  // Passe 0 : cibles principales confirmées • Passe 1 : principales non confirmées
  // Passe 2 : cibles de secours (ex. J'aime quand Abonnements atteint la limite)
  for (let pass = 0; pass < 3; pass++) {
    for (let offset = 0; offset < targets.length; offset++) {
      const idx = (startIndex + offset) % targets.length;
      const item = targets[idx];
      if (isTargetBlocked(item, now, maps)) continue;
      const confirmed = !unconfirmedKeys.has(accountKey(item.platform, item.accountIdentity));
      if (pass === 0 && !item.isFallback && confirmed) return { idx, target: item };
      if (pass === 1 && !item.isFallback) return { idx, target: item };
      if (pass === 2 && item.isFallback) return { idx, target: item };
    }
  }
  return null;
}

/**
 * Ouvre ou réutilise une fenêtre popup compacte et non focalisée.
 * Ainsi, l'onglet à l'intérieur reste `active: true` et Chrome ne ralentit
 * pas le rendu React d'Instagram / TikTok, sans gêner la navigation principale.
 */
async function ensureWorkerTab(url) {
  if (workerTabId !== null) {
    try {
      const existingTab = await chrome.tabs.get(workerTabId);
      const prevUrl = existingTab.url || "";
      await chrome.tabs.update(workerTabId, { url, active: true });
      return { tabId: workerTabId, prevUrl };
    } catch (_) {
      workerTabId = null;
      workerWindowId = null;
    }
  }

  try {
    const win = await chrome.windows.create({
      url,
      type: "popup",
      width: 480,
      height: 760,
      focused: false
    });
    workerWindowId = win.id;
    workerTabId = win.tabs?.[0]?.id ?? null;
    return { tabId: workerTabId, prevUrl: "" };
  } catch (_) {
    // Fallback onglet classique actif
    const tab = await chrome.tabs.create({ url, active: true });
    workerTabId = tab.id;
    return { tabId: workerTabId, prevUrl: "" };
  }
}

async function closeWorkerTab() {
  const winId = workerWindowId;
  const tabId = workerTabId;
  workerWindowId = null;
  workerTabId = null;
  if (winId !== null) {
    try {
      await chrome.windows.remove(winId);
      return;
    } catch (_) {
      // Fenêtre déjà fermée
    }
  }
  if (tabId !== null) {
    try {
      await chrome.tabs.remove(tabId);
    } catch (_) {
      // Onglet déjà fermé
    }
  }
}

/**
 * Attend que la NOUVELLE navigation atteigne un état DOM utilisable
 * (`interactive` ou `complete`), sans rester bloqué 24s si des vidéos/trackers
 * Instagram ou TikTok maintiennent `tab.status === "loading"`.
 */
async function waitForTabNavigation(tabId, prevUrl, timeoutMs = 24000) {
  const start = Date.now();
  let sawLoading = !prevUrl;
  let lastStatus = "unknown";
  let lastUrl = "";
  let lastProbeAt = 0;

  while (running && Date.now() - start < timeoutMs) {
    try {
      const tab = await chrome.tabs.get(tabId);
      lastStatus = tab.status || "unknown";
      lastUrl = tab.url || "";
      const hasPending = Boolean(tab.pendingUrl);
      const isHttp = /^https?:\/\//i.test(lastUrl);
      const isSocialHost = /(instagram\.com|instagr\.am|tiktok\.com|x\.com|twitter\.com)/i.test(lastUrl);
      const changed = !prevUrl || (isHttp && lastUrl !== prevUrl);

      if (tab.status === "loading" || hasPending) {
        sawLoading = true;
      }

      if (isHttp && (sawLoading || changed || Date.now() - start > 3000)) {
        if (tab.status === "complete") {
          await sleep(500);
          return { ok: true, url: lastUrl };
        }
        // Dès que l'URL sociale est affichée (même si les médias chargent encore),
        // vérifie directement si le DOM est déjà prêt (`interactive` ou `complete`).
        if (isSocialHost && !hasPending && Date.now() - lastProbeAt >= 1200) {
          lastProbeAt = Date.now();
          try {
            const [{ result: readyState }] = await chrome.scripting.executeScript({
              target: { tabId },
              func: () => document.readyState
            });
            if (readyState === "interactive" || readyState === "complete") {
              await sleep(600);
              return { ok: true, url: lastUrl };
            }
          } catch (_) {
            // Pas encore injectable, continue d'attendre
          }
        }
      }
    } catch (e) {
      return { ok: false, reason: "tab_closed", detail: e?.message || "" };
    }
    await sleep(400);
  }

  let hostHint = "";
  try {
    hostHint = lastUrl ? new URL(lastUrl).hostname : "";
  } catch (_) {
    hostHint = "";
  }
  return {
    ok: false,
    reason: `tab_load_failed(${lastStatus}${hostHint ? ":" + hostHint : ""})`
  };
}

async function executeInSocialTab(url, platform, taskKind) {
  const { tabId, prevUrl } = await ensureWorkerTab(url);
  if (!tabId) {
    return { status: "IGNORABLE", reason: "tab_create_failed" };
  }
  const nav = await waitForTabNavigation(tabId, prevUrl);
  if (!running) {
    return { status: "IGNORABLE", reason: "stopped" };
  }
  if (!nav.ok) {
    // Recrée la fenêtre/onglet au prochain essai si le renderer est bloqué
    await closeWorkerTab();
    return { status: "IGNORABLE", reason: nav.reason || "tab_load_failed" };
  }

  const currentTabUrl = String(nav.url || "");
  if (/\/accounts\/login|\/login\/|tiktok\.com\/login|\/i\/flow\/login|x\.com\/login|twitter\.com\/login/i.test(currentTabUrl)) {
    return { status: "LOGIN_REQUIRED", reason: "login_required" };
  }

  try {
    await chrome.scripting.executeScript({
      target: { tabId },
      files: ["content.js"]
    });
    const [{ result }] = await chrome.scripting.executeScript({
      target: { tabId },
      func: async (task) => {
        if (typeof window.__prSocialRunTask !== "function") {
          return { status: "IGNORABLE", reason: "script_missing" };
        }
        return await window.__prSocialRunTask(task);
      },
      args: [{ platform, taskKind }]
    });
    return result || { status: "IGNORABLE", reason: "empty_result" };
  } catch (e) {
    return { status: "IGNORABLE", reason: e.message || "inject_error" };
  }
}

async function attemptInstagramConfirmation(apiToken, services, disabledServiceIds, accountIdentity, initialConfirmInfo) {
  const norm = PrSocialApi.normalizeAccountIdentity(accountIdentity);
  if (initialConfirmInfo) {
    if (initialConfirmInfo.state === "confirmed") return { kind: "CONFIRMED" };
    if ((initialConfirmInfo.state === "checking" || initialConfirmInfo.state === "waiting") &&
      initialConfirmInfo.retryAfterSec > 0 && !initialConfirmInfo.postUrl) {
      return { kind: "WAITING", retryAfterSec: initialConfirmInfo.retryAfterSec, message: `Vérification IG @${norm} en cours.` };
    }
    if (initialConfirmInfo.postUrl) {
      return await runConfirmationPost(norm, initialConfirmInfo.postUrl, initialConfirmInfo.retryAfterSec || 45);
    }
  }

  let statusList = [];
  try {
    statusList = await PrSocialApi.fetchAccountsConfirm(apiToken, false);
  } catch (_) {
    statusList = [];
  }
  const match = statusList.find((x) => x.identity === norm || (!x.identity && x.platform === "INSTAGRAM"));
  if (match) {
    if (match.isConfirmed) return { kind: "CONFIRMED" };
    if (match.state === "checking" && !match.postUrl) {
      return { kind: "WAITING", retryAfterSec: match.retryAfterSec || 45, message: `Examen IG @${norm} en vérification.` };
    }
    if (match.postUrl) {
      return await runConfirmationPost(norm, match.postUrl, match.retryAfterSec || 45);
    }
  }

  const likeServices = services
    .filter(
      (s) =>
        s.platform === "INSTAGRAM" &&
        s.taskKind === "LIKE" &&
        !disabledServiceIds.has(s.serviceId) &&
        s.available !== 0
    )
    .sort((a, b) => Number(b.available > 0) - Number(a.available > 0) || b.rewardUsd - a.rewardUsd);

  for (const svc of likeServices) {
    if (!running) return { kind: "WAITING", retryAfterSec: 30, message: "Arrêté." };
    await setRuntime({ running: true, status: `Examen 1er J'aime IG (@${norm})...`, error: null }, true);
    const res = await PrSocialApi.getOrder(apiToken, svc.serviceId, norm);
    if (res.kind === "SERVICE_DISABLED") {
      disabledServiceIds.add(svc.serviceId);
      continue;
    }
    if (res.kind === "SUCCESS") {
      const outcome = await executeInSocialTab(res.order.url, "INSTAGRAM", "LIKE");
      if (outcome.status === "LOGIN_REQUIRED") {
        await PrSocialApi.ignoreOrder(apiToken, res.order.orderId, norm);
        return { kind: "LOGIN_REQUIRED", message: "Connectez-vous à Instagram dans Chrome." };
      }
      if (outcome.status === "COMPLETED") {
        await sleep(800);
        let check = await PrSocialApi.checkOrder(apiToken, res.order.orderId, norm);
        if (check.kind === "PENDING" && running) {
          await sleep(2500);
          check = await PrSocialApi.checkOrder(apiToken, res.order.orderId, norm);
        }
        if (check.kind === "VERIFIED") {
          await incrementDailyCount();
          return { kind: "CONFIRMED" };
        }
        return { kind: "EXECUTED", retryAfterSec: 45, message: `1er J'aime envoyé pour @${norm}.` };
      }
      if (outcome.status === "RATE_LIMITED") {
        await PrSocialApi.ignoreOrder(apiToken, res.order.orderId, norm);
        return { kind: "WAITING", retryAfterSec: 210, message: `Limite Instagram sur @${norm}.` };
      }
      if (outcome.reason === "unavailable_or_private") {
        await PrSocialApi.cancelOrder(apiToken, res.order.orderId, norm);
      } else {
        await PrSocialApi.ignoreOrder(apiToken, res.order.orderId, norm);
      }
      await addLog(`Examen ignoré (${outcome.reason || "inconnu"})`);
    } else if (res.kind === "ACCOUNT_NOT_CONFIRMED" && res.confirmInfo?.postUrl) {
      return await runConfirmationPost(norm, res.confirmInfo.postUrl, res.confirmInfo.retryAfterSec || 45);
    }
  }

  try {
    const posts = await PrSocialApi.fetchAccountsConfirm(apiToken, true);
    const postMatch = posts.find((x) => (x.identity === norm || !x.identity) && x.postUrl) || posts.find((x) => x.postUrl);
    if (postMatch) {
      return await runConfirmationPost(norm, postMatch.postUrl, postMatch.retryAfterSec || 45);
    }
  } catch (_) {
    // Fallback ci-dessous
  }

  return {
    kind: "UNAVAILABLE",
    retryAfterSec: match?.retryAfterSec || 90,
    message: `IG @${norm} non confirmé : faites 1 J'aime sur pr.social ou patientez.`
  };
}

async function runConfirmationPost(accountIdentity, postUrl, retryAfterSec) {
  await setRuntime({ running: true, status: `J'aime de confirmation IG (@${accountIdentity})...`, error: null }, true);
  const outcome = await executeInSocialTab(postUrl, "INSTAGRAM", "LIKE");
  if (outcome.status === "LOGIN_REQUIRED") {
    return { kind: "LOGIN_REQUIRED", message: "Connectez-vous à Instagram dans Chrome." };
  }
  if (outcome.status === "COMPLETED") {
    return { kind: "EXECUTED", retryAfterSec: Math.min(120, Math.max(35, retryAfterSec)), message: `Confirmation envoyée pour @${accountIdentity}.` };
  }
  if (outcome.status === "RATE_LIMITED") {
    return { kind: "WAITING", retryAfterSec: 210, message: `Limite Instagram sur @${accountIdentity}.` };
  }
  return {
    kind: "UNAVAILABLE",
    retryAfterSec: Math.max(60, retryAfterSec),
    message: `J'aime confirmation IG non effectué (${outcome.reason || "erreur"}).`
  };
}

function summarizeTargetsText(targets, cfg) {
  const igCount = targets.filter((t) => t.platform === "INSTAGRAM").length;
  const ttCount = targets.filter((t) => t.platform === "TIKTOK").length;
  const xCount = targets.filter((t) => t.platform === "TWITTER").length;
  const openCount = targets.filter((t) => t.available !== 0).length;
  return { igCount, ttCount, xCount, openCount, text: `${igCount} IG, ${ttCount} TikTok, ${xCount} X (${openCount} dispo)` };
}

function targetSignature(list) {
  return list.map((t) => `${t.platform}:${t.taskKind}:${t.serviceId}:${t.accountIdentity}`).join("|");
}

async function countdownPause(seconds, label, displayTotalSec = null, interruptOnWake = false) {
  const baseDisplay = displayTotalSec !== null && displayTotalSec > seconds ? displayTotalSec : seconds;
  for (let elapsed = 0; elapsed < seconds && running; elapsed++) {
    if (interruptOnWake && wakeWaitLoop) {
      wakeWaitLoop = false;
      break;
    }
    const remReal = Math.max(1, baseDisplay - elapsed);
    const statusText =
      remReal >= 60
        ? `${label} • reprise vers ${formatClockEta(remReal)}`
        : `${label} (${formatDurationCompact(remReal)})...`;
    await setRuntime({ running: true, status: statusText, waitSec: remReal, error: null });
    await sleep(1000);
  }
  await setRuntime({ waitSec: 0 });
}

async function runLoop() {
  const initial = await getConfig();
  if (!initial.apiToken) {
    running = false;
    await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
    await setRuntime({ running: false, status: "Clé API manquante", error: "Renseignez votre clé API PR.social (prsa_...)." }, true);
    return;
  }

  await setRuntime({ running: true, status: "Connexion à l'API PR.social...", error: null, waitSec: 0 }, true);

  if (!isBrowserOnline()) {
    await stopOffline();
    return;
  }

  let services = [];
  let accounts = [];
  try {
    services = await PrSocialApi.fetchServices(initial.apiToken);
    accounts = await PrSocialApi.fetchAccounts(initial.apiToken);
  } catch (e) {
    if (!isBrowserOnline()) {
      await stopOffline();
      return;
    }
    const errMsg = e?.message || "Connexion impossible.";
    if (isAuthErrorMessage(errMsg)) {
      running = false;
      await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
      await resetAutoRestartState();
      await setRuntime({ running: false, status: "Clé API refusée", error: errMsg }, true);
      return;
    }
    throw new Error(`Connexion API temporairement indisponible (${errMsg})`);
  }

  let lastServicesRefresh = Date.now();
  let lastLimitsRefresh = 0;

  let targets = buildAlternatingTargets(services, accounts, initial);
  if (targets.length === 0) {
    await setRuntime(
      {
        running: true,
        status: "Aucun compte/service actif • nouvelle vérif. dans 45s",
        error: null
      },
      true
    );
    await countdownPause(45, "Attente compte/service actif");
    if (!running) return;
    throw new Error("Aucun compte Instagram/TikTok actif retourné par PR.social");
  }

  await resetAutoRestartState();

  const initSummary = summarizeTargetsText(targets, initial);
  await addLog(`Démarré : ${initSummary.text}`);
  if (initSummary.ttCount === 0 && (initial.ttAccount || accounts.some((a) => a.platform === "TIKTOK"))) {
    const ttHint = initial.ttAccount ? `@${initial.ttAccount}` : "TikTok";
    await addLog(`${ttHint} détecté mais 0 service TikTok ouvert par PR.social`);
  }
  if (initSummary.xCount === 0 && (initial.xAccount || accounts.some((a) => a.platform === "TWITTER"))) {
    const xHint = initial.xAccount ? `@${initial.xAccount}` : "X";
    await addLog(`${xHint} détecté mais 0 service X/Twitter ouvert par PR.social`);
  }

  const unconfirmedKeys = new Set(accounts.filter((a) => !a.isConfirmed).map((a) => accountKey(a.platform, a.identity)));
  const blockedKeys = new Set();
  const disabledServiceIds = new Set();
  const disabledPlatforms = new Set();
  const reasonByKey = new Map();
  const cooldownMaps = {
    serviceAccountCooldowns: new Map(),
    accountActionCooldowns: new Map(),
    accountCooldowns: new Map(),
    platformCooldowns: new Map()
  };
  const reasonMaps = {
    serviceAccountReasons: new Map(),
    accountActionReasons: new Map(),
    accountReasons: new Map(),
    platformReasons: new Map()
  };
  let globalApiCooldownUntil = 0;
  let lastWaitReason = "Attente créneau PR.social";
  let lastLoggedWaitKey = "";
  let lastActiveKindByAcc = new Map();
  let lastActivePlatform = "";
  let wasFallbackActive = false;

  const avoidStats = await loadAvoidStats();
  const accountRejectStreaks = new Map();
  let consecutiveTabErrors = 0;

  let targetIdx = 0;
  let activeToken = initial.apiToken;
  let lastSubOnly = initial.subscriptionOnly;
  let lastTaskFilterMode = initial.taskFilterMode;
  let lastIgAccount = initial.igAccount;
  let lastTtAccount = initial.ttAccount;
  let lastXAccount = initial.xAccount;
  let netFailures = 0;
  let completedSinceBreak = 0;
  let nextBreak = rand(7, 11);

  const filterUsable = (list) =>
    list.filter(
      (t) =>
        !blockedKeys.has(accountKey(t.platform, t.accountIdentity)) &&
        !disabledServiceIds.has(t.serviceId) &&
        !disabledPlatforms.has(t.platform)
    );

  while (running) {
    if (!isBrowserOnline()) {
      await stopOffline();
      return;
    }
    const cfg = await getConfig();
    if (!cfg.wantedRunning) {
      running = false;
      break;
    }

    if (!cfg.apiToken) {
      running = false;
      await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
      await resetAutoRestartState();
      await setRuntime({ running: false, status: "Clé API manquante", error: "Renseignez votre clé API PR.social (prsa_...)." }, true);
      return;
    }

    if (cfg.dailyCap > 0 && cfg.dailyCount >= cfg.dailyCap) {
      await closeWorkerTab();
      const waitChunkSec = Math.min(30, secondsUntilNextMidnight());
      const remH = Math.floor(secondsUntilNextMidnight() / 3600);
      const remM = Math.floor((secondsUntilNextMidnight() % 3600) / 60);
      const eta = remH > 0 ? `${remH}h${String(remM).padStart(2, "0")}` : `${Math.max(1, remM)} min`;
      await setRuntime(
        {
          running: true,
          waitSec: waitChunkSec,
          status: `Plafond jour atteint (${cfg.dailyCount}/${cfg.dailyCap}) • reprise ${eta}`,
          error: null
        },
        true
      );
      await countdownPause(waitChunkSec, `Plafond jour (${cfg.dailyCount}/${cfg.dailyCap})`);
      continue;
    }

    // Rechargement à chaud si l'utilisateur remplace sa clé API dans Réglages pendant la boucle
    if (cfg.apiToken !== activeToken) {
      activeToken = cfg.apiToken;
      blockedKeys.clear();
      disabledServiceIds.clear();
      disabledPlatforms.clear();
      reasonByKey.clear();
      unconfirmedKeys.clear();
      cooldownMaps.serviceAccountCooldowns.clear();
      cooldownMaps.accountActionCooldowns.clear();
      cooldownMaps.accountCooldowns.clear();
      cooldownMaps.platformCooldowns.clear();
      reasonMaps.serviceAccountReasons.clear();
      reasonMaps.accountActionReasons.clear();
      reasonMaps.accountReasons.clear();
      reasonMaps.platformReasons.clear();
      globalApiCooldownUntil = 0;
      netFailures = 0;
      lastLimitsRefresh = 0;
      lastServicesRefresh = 0;
      await addLog("Nouvelle clé API détectée → actualisation...");
      try {
        const freshServices = await PrSocialApi.fetchServices(activeToken);
        const freshAccounts = await PrSocialApi.fetchAccounts(activeToken);
        if (freshServices.length > 0) services = freshServices;
        accounts = freshAccounts;
        for (const a of accounts) {
          if (!a.isConfirmed) unconfirmedKeys.add(accountKey(a.platform, a.identity));
        }
        const rebuilt = buildAlternatingTargets(services, accounts, cfg);
        if (rebuilt.length > 0) {
          targets = rebuilt;
          targetIdx = 0;
        }
        lastServicesRefresh = Date.now();
      } catch (e) {
        if (isAuthErrorMessage(e?.message || "")) {
          running = false;
          await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
          await resetAutoRestartState();
          await setRuntime({ running: false, status: "Clé API refusée", error: e.message }, true);
          return;
        }
      }
    }

    if (
      cfg.subscriptionOnly !== lastSubOnly ||
      cfg.taskFilterMode !== lastTaskFilterMode ||
      cfg.igAccount !== lastIgAccount ||
      cfg.ttAccount !== lastTtAccount ||
      cfg.xAccount !== lastXAccount
    ) {
      const filterChanged = cfg.taskFilterMode !== lastTaskFilterMode || cfg.subscriptionOnly !== lastSubOnly;
      const accountChanged =
        cfg.igAccount !== lastIgAccount ||
        cfg.ttAccount !== lastTtAccount ||
        cfg.xAccount !== lastXAccount;
      lastSubOnly = cfg.subscriptionOnly;
      lastTaskFilterMode = cfg.taskFilterMode;
      lastIgAccount = cfg.igAccount;
      lastTtAccount = cfg.ttAccount;
      lastXAccount = cfg.xAccount;
      if (accountChanged) {
        try {
          const freshServices = await PrSocialApi.fetchServices(cfg.apiToken);
          const freshAccounts = await PrSocialApi.fetchAccounts(cfg.apiToken);
          if (freshServices.length > 0) services = freshServices;
          if (freshAccounts.length > 0) {
            accounts = freshAccounts;
            unconfirmedKeys.clear();
            for (const a of accounts) {
              if (!a.isConfirmed) unconfirmedKeys.add(accountKey(a.platform, a.identity));
            }
          }
          lastServicesRefresh = Date.now();
        } catch (_) {
          // Conserve les données existantes et reconstruit avec le nouveau compte
        }
      }
      const refreshed = buildAlternatingTargets(services, accounts, cfg);
      if (refreshed.length > 0 || filterChanged) {
        targets = refreshed;
        targetIdx = 0;
        lastLoggedWaitKey = "";
        if (filterChanged) {
          const filterLabel =
            cfg.taskFilterMode === "like"
              ? "J'aime seuls"
              : cfg.taskFilterMode === "follow"
                ? "Abonnements"
                : "Abo + J'aime";
          await addLog(`Filtre mis à jour : ${filterLabel}`);
        }
        if (accountChanged) {
          const sum = summarizeTargetsText(targets, cfg);
          await addLog(`Comptes mis à jour : ${sum.text}`);
          if (sum.ttCount === 0 && (cfg.ttAccount || accounts.some((a) => a.platform === "TIKTOK"))) {
            const ttHint = cfg.ttAccount ? `@${cfg.ttAccount}` : "TikTok";
            await addLog(`${ttHint} configuré mais 0 service TikTok ouvert par PR.social`);
          }
          if (sum.xCount === 0 && (cfg.xAccount || accounts.some((a) => a.platform === "TWITTER"))) {
            const xHint = cfg.xAccount ? `@${cfg.xAccount}` : "X";
            await addLog(`${xHint} configuré mais 0 service X/Twitter ouvert par PR.social`);
          }
        }
      }
    }

    let usable = filterUsable(targets);
    if (usable.length === 0) {
      const msg = Array.from(reasonByKey.values()).pop() || "Comptes/services temporairement indisponibles.";
      await closeWorkerTab();
      await addLog(`${msg} → nouvelle vérif. dans 60s`);
      await countdownPause(60, "Reprise auto (comptes/services)");
      if (!running) return;
      try {
        const freshServices = await PrSocialApi.fetchServices(cfg.apiToken);
        const freshAccounts = await PrSocialApi.fetchAccounts(cfg.apiToken);
        if (freshServices.length > 0) services = freshServices;
        if (freshAccounts.length > 0) accounts = freshAccounts;
        const rebuilt = buildAlternatingTargets(services, accounts, cfg);
        if (rebuilt.length > 0) {
          targets = rebuilt;
          targetIdx = 0;
        }
        blockedKeys.clear();
        disabledServiceIds.clear();
        disabledPlatforms.clear();
        reasonByKey.clear();
        lastServicesRefresh = Date.now();
      } catch (_) {
        // Réessaiera automatiquement au tour suivant
      }
      continue;
    }

    const now = Date.now();
    if (globalApiCooldownUntil && now >= globalApiCooldownUntil) globalApiCooldownUntil = 0;
    pruneExpired(cooldownMaps.serviceAccountCooldowns, now, reasonMaps.serviceAccountReasons);
    pruneExpired(cooldownMaps.accountActionCooldowns, now, reasonMaps.accountActionReasons);
    pruneExpired(cooldownMaps.accountCooldowns, now, reasonMaps.accountReasons);
    pruneExpired(cooldownMaps.platformCooldowns, now, reasonMaps.platformReasons);

    // Planifie la cadence Instagram via GET /accounts/limits (cache 30s)
    const hasEligibleIg = usable.some(
      (t) => t.platform === "INSTAGRAM" && !unconfirmedKeys.has(accountKey(t.platform, t.accountIdentity))
    );
    if (hasEligibleIg && globalApiCooldownUntil <= now && now - lastLimitsRefresh >= LIMITS_REFRESH_MS) {
      const igUsers = Array.from(
        new Set(usable.filter((t) => t.platform === "INSTAGRAM").map((t) => t.accountIdentity))
      );
      lastLimitsRefresh = now;
      try {
        const limits = await PrSocialApi.fetchAccountLimits(cfg.apiToken, igUsers);
        if (limits.length > 0) {
          await chrome.storage.local.set({
            [STORAGE_KEYS.liveLimits]: {
              updatedAt: now,
              accounts: limits.map((lim) => ({
                identity: lim.identity,
                warmup: Boolean(lim.warmup),
                restUntil: lim.restUntil || "",
                like: lim.like,
                follow: lim.follow
              }))
            }
          });
        }
        for (const lim of limits) {
          const igKey = accountKey("INSTAGRAM", lim.identity);
          const likeKey = actionKey(igKey, "LIKE");
          if (lim.like.waitSec > 0) {
            const reason = formatPaceLimitReason("IG J'aime", lim.like, lim.restUntil);
            cooldownMaps.accountActionCooldowns.set(likeKey, now + lim.like.waitSec * 1000);
            reasonMaps.accountActionReasons.set(likeKey, reason);
            lastWaitReason = reason;
          } else {
            cooldownMaps.accountActionCooldowns.delete(likeKey);
            reasonMaps.accountActionReasons.delete(likeKey);
          }
          const followKey = actionKey(igKey, "FOLLOW");
          if (lim.follow.waitSec > 0) {
            const reason = formatPaceLimitReason("IG Abo", lim.follow, lim.restUntil);
            cooldownMaps.accountActionCooldowns.set(followKey, now + lim.follow.waitSec * 1000);
            reasonMaps.accountActionReasons.set(followKey, reason);
            lastWaitReason = reason;
          } else {
            cooldownMaps.accountActionCooldowns.delete(followKey);
            reasonMaps.accountActionReasons.delete(followKey);
          }
        }
      } catch (_) {
        // Ignore si /accounts/limits est momentanément indisponible
      }
    }

    let picked =
      globalApiCooldownUntil > now
        ? null
        : pickNextTarget(usable, targetIdx % usable.length, now, unconfirmedKeys, cooldownMaps);

    // Rafraîchit /services et /accounts avant mise en veille si le cache est ancien
    // (détecte aussi un compte TikTok fraîchement ajouté sur PR.social)
    if (!picked && globalApiCooldownUntil <= now && now - lastServicesRefresh >= SERVICES_REFRESH_MS) {
      lastServicesRefresh = now;
      const prevSig = targetSignature(targets);
      try {
        const freshServices = await PrSocialApi.fetchServices(cfg.apiToken);
        const freshAccounts = await PrSocialApi.fetchAccounts(cfg.apiToken);
        if (freshServices.length > 0) services = freshServices;
        if (freshAccounts.length > 0) {
          accounts = freshAccounts;
          unconfirmedKeys.clear();
          for (const a of accounts) {
            if (!a.isConfirmed) unconfirmedKeys.add(accountKey(a.platform, a.identity));
          }
        }
        const rebuilt = buildAlternatingTargets(services, accounts, cfg);
        if (rebuilt.length > 0) {
          targets = rebuilt;
          const nextSig = targetSignature(targets);
          if (nextSig !== prevSig) {
            targetIdx = 0;
            lastLoggedWaitKey = "";
            const sum = summarizeTargetsText(targets, cfg);
            await addLog(`Cibles actualisées : ${sum.text}`);
          }
          usable = filterUsable(targets);
        }
      } catch (_) {
        // Conserve le cache actuel
      }
      if (usable.length > 0) {
        picked = pickNextTarget(usable, targetIdx % usable.length, Date.now(), unconfirmedKeys, cooldownMaps);
      }
    }

    if (!picked) {
      const allZero = usable.every((t) => t.available === 0);
      const nextRefresh = lastServicesRefresh + SERVICES_REFRESH_MS;
      const candidates = [];
      if (globalApiCooldownUntil > now) candidates.push(globalApiCooldownUntil);
      if (allZero) {
        candidates.push(Math.max(now + 10000, nextRefresh));
      } else {
        for (const t of usable) {
          const accKey = accountKey(t.platform, t.accountIdentity);
          const blockers = [
            cooldownMaps.platformCooldowns.get(t.platform) || 0,
            cooldownMaps.accountCooldowns.get(accKey) || 0,
            cooldownMaps.accountActionCooldowns.get(actionKey(accKey, t.taskKind)) || 0,
            cooldownMaps.serviceAccountCooldowns.get(serviceAccountKey(t.serviceId, accKey)) || 0,
            t.available === 0 ? Math.max(now + 10000, nextRefresh) : 0
          ].filter((x) => x > now);
          if (blockers.length > 0) candidates.push(Math.max(...blockers));
        }
      }
      const earliest = candidates.length > 0 ? Math.min(...candidates) : Math.max(now + 15000, nextRefresh);
      const realWaitSec = Math.max(3, Math.ceil((earliest - now) / 1000));
      const sleepUntil = Math.max(now + 3000, Math.min(earliest, nextRefresh, now + SERVICES_REFRESH_MS));
      const sleepChunkSec = Math.max(3, Math.ceil((sleepUntil - now) / 1000));
      const label = describeActiveWaitReason(
        usable,
        now,
        globalApiCooldownUntil,
        unconfirmedKeys,
        reasonByKey.size > 0,
        allZero,
        cooldownMaps,
        reasonMaps,
        lastWaitReason
      );
      await setRuntime({ autoFallbackActive: false });
      if (label !== lastLoggedWaitKey) {
        lastLoggedWaitKey = label;
        const logDetail =
          realWaitSec >= 60
            ? `${formatDurationCompact(realWaitSec)}, vers ${formatClockEta(realWaitSec)}`
            : formatDurationCompact(realWaitSec);
        await addLog(`${label} (${logDetail})`);
      }
      await countdownPause(sleepChunkSec, label, realWaitSec, true);
      continue;
    }

    lastLoggedWaitKey = "";
    const { idx, target } = picked;
    const accKey = accountKey(target.platform, target.accountIdentity);
    const switchedPlatform = lastActivePlatform && lastActivePlatform !== target.platform;
    lastActivePlatform = target.platform;
    const prevKind = lastActiveKindByAcc.get(accKey);
    const switchedFromLimitedOther =
      prevKind &&
      prevKind !== target.taskKind &&
      (cooldownMaps.accountActionCooldowns.get(actionKey(accKey, prevKind)) || 0) > Date.now();
    lastActiveKindByAcc.set(accKey, target.taskKind);

    if (switchedPlatform) {
      await addLog(`Bascule réseau → ${target.label} (@${target.accountIdentity})`);
    }
    if (switchedFromLimitedOther) {
      const prevLabel = prevKind === "FOLLOW" ? "Abo" : "J'aime";
      await addLog(`Bascule auto → ${target.label} (${prevLabel} en limite)`);
      await setRuntime({ autoFallbackActive: true });
    } else if (Boolean(target.isFallback) !== wasFallbackActive) {
      wasFallbackActive = Boolean(target.isFallback);
      if (wasFallbackActive) {
        await addLog(`Bascule auto → ${target.label} (limite Abo atteinte)`);
      } else {
        await addLog(`Retour auto → ${target.label} disponible`);
      }
      await setRuntime({ autoFallbackActive: wasFallbackActive });
    } else {
      const otherKind = target.taskKind === "FOLLOW" ? "LIKE" : "FOLLOW";
      const otherLimited = (cooldownMaps.accountActionCooldowns.get(actionKey(accKey, otherKind)) || 0) > Date.now();
      await setRuntime({ autoFallbackActive: Boolean(target.isFallback) || otherLimited });
    }
    const svcAccKey = serviceAccountKey(target.serviceId, accKey);
    const accActKey = actionKey(accKey, target.taskKind);
    targetIdx = (idx + 1) % usable.length;

    if (unconfirmedKeys.has(accKey) && target.platform === "INSTAGRAM" && target.taskKind !== "LIKE") {
      const exam = await attemptInstagramConfirmation(cfg.apiToken, services, disabledServiceIds, target.accountIdentity, null);
      if (exam.kind === "CONFIRMED") {
        unconfirmedKeys.delete(accKey);
        reasonByKey.delete(accKey);
        await addLog(`IG @${target.accountIdentity} confirmé !`);
      } else if (exam.kind === "LOGIN_REQUIRED") {
        blockedKeys.add(accKey);
        reasonByKey.set(accKey, exam.message);
        await addLog(exam.message);
      } else {
        reasonByKey.set(accKey, exam.message);
        cooldownMaps.accountCooldowns.set(
          accKey,
          Math.max(cooldownMaps.accountCooldowns.get(accKey) || 0, Date.now() + exam.retryAfterSec * 1000)
        );
        await setRuntime({ running: true, status: `${exam.message} → autre réseau`, error: null }, true);
      }
      await sleep(500);
      continue;
    }

    await setRuntime({ running: true, status: `API /getOrder (${target.label})...`, error: null });
    const orderRes = await PrSocialApi.getOrder(cfg.apiToken, target.serviceId, target.accountIdentity);

    if (orderRes.kind === "AUTH_ERROR") {
      running = false;
      await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
      await setRuntime({ running: false, status: "Clé API refusée", error: orderRes.message }, true);
      await closeWorkerTab();
      return;
    }
    if (orderRes.kind === "PLATFORM_NOT_ALLOWED") {
      netFailures = 0;
      disabledPlatforms.add(target.platform);
      lastWaitReason = orderRes.message;
      await setRuntime({ running: true, status: `${target.label} non autorisé → autre réseau`, error: null }, true);
      continue;
    }
    if (orderRes.kind === "SERVICE_DISABLED") {
      netFailures = 0;
      disabledServiceIds.add(target.serviceId);
      await setRuntime({ running: true, status: `Service #${target.serviceId} désactivé (non auto)`, error: null }, true);
      continue;
    }
    if (orderRes.kind === "ACCOUNT_CHECK_PENDING") {
      netFailures = 0;
      const reason = `Contrôle qualité ${target.label}`;
      lastWaitReason = reason;
      reasonMaps.accountReasons.set(accKey, reason);
      cooldownMaps.accountCooldowns.set(
        accKey,
        Math.max(cooldownMaps.accountCooldowns.get(accKey) || 0, Date.now() + (orderRes.retryAfterSec || 120) * 1000)
      );
      await setRuntime({ running: true, status: `${target.label} en contrôle qualité → autre compte`, error: null }, true);
      await sleep(450);
      continue;
    }
    if (orderRes.kind === "ACCOUNT_NOT_CONFIRMED") {
      netFailures = 0;
      unconfirmedKeys.add(accKey);
      const exam =
        target.platform === "INSTAGRAM"
          ? await attemptInstagramConfirmation(cfg.apiToken, services, disabledServiceIds, target.accountIdentity, orderRes.confirmInfo)
          : { kind: "WAITING", retryAfterSec: orderRes.confirmInfo?.retryAfterSec || 90, message: orderRes.message };
      if (exam.kind === "CONFIRMED") {
        unconfirmedKeys.delete(accKey);
        reasonByKey.delete(accKey);
        await addLog(`IG @${target.accountIdentity} confirmé !`);
      } else if (exam.kind === "LOGIN_REQUIRED") {
        blockedKeys.add(accKey);
        reasonByKey.set(accKey, exam.message);
        await addLog(exam.message);
      } else {
        reasonByKey.set(accKey, exam.message);
        cooldownMaps.accountCooldowns.set(
          accKey,
          Math.max(cooldownMaps.accountCooldowns.get(accKey) || 0, Date.now() + exam.retryAfterSec * 1000)
        );
        await setRuntime({ running: true, status: `${exam.message} → autre réseau`, error: null }, true);
      }
      await sleep(450);
      continue;
    }
    if (orderRes.kind === "ACCOUNT_BLOCKED") {
      netFailures = 0;
      blockedKeys.add(accKey);
      reasonByKey.set(accKey, orderRes.message);
      await setRuntime({ running: true, status: `${target.label} bloqué → autre réseau`, error: null }, true);
      continue;
    }
    if (orderRes.kind === "ACCOUNT_LIMIT") {
      netFailures = 0;
      const resumeAt = Date.now() + (orderRes.retryAfterSec || 60) * 1000;
      if (orderRes.limitType === "rest" || orderRes.code === "account_paused") {
        const reason = `Repos ${target.label} (${orderRes.retryAfterSec}s)`;
        cooldownMaps.accountCooldowns.set(accKey, Math.max(cooldownMaps.accountCooldowns.get(accKey) || 0, resumeAt));
        reasonMaps.accountReasons.set(accKey, reason);
        lastWaitReason = reason;
      } else {
        const reason = `Limite ${target.label} (${orderRes.limitType})`;
        cooldownMaps.accountActionCooldowns.set(accActKey, Math.max(cooldownMaps.accountActionCooldowns.get(accActKey) || 0, resumeAt));
        reasonMaps.accountActionReasons.set(accActKey, reason);
        lastWaitReason = reason;
      }
      await setRuntime({ running: true, status: `${target.label} : limite ${orderRes.limitType} → bascule`, error: null }, true);
      await sleep(400);
      continue;
    }
    if (orderRes.kind === "EMPTY_QUEUE") {
      netFailures = 0;
      const until = Date.now() + (orderRes.retryAfterSec || 60) * 1000;
      const reason = `File ${target.label} vide`;
      cooldownMaps.serviceAccountCooldowns.set(svcAccKey, Math.max(cooldownMaps.serviceAccountCooldowns.get(svcAccKey) || 0, until));
      reasonMaps.serviceAccountReasons.set(svcAccKey, reason);
      lastWaitReason = reason;
      await setRuntime({ running: true, status: `File ${target.label} vide (${orderRes.retryAfterSec}s) → autre service`, error: null }, true);
      await sleep(350);
      continue;
    }
    if (orderRes.kind === "PLATFORM_PAUSED") {
      netFailures = 0;
      const until = Date.now() + (orderRes.retryAfterSec || 60) * 1000;
      if (orderRes.isGlobalRateLimit) {
        globalApiCooldownUntil = Math.max(globalApiCooldownUntil, until);
        lastWaitReason = "Pause API globale (429/maint.)";
      } else {
        const isFlood = /flood/i.test(orderRes.message || "");
        const reason = isFlood
          ? `Flood ${target.label} (${orderRes.retryAfterSec}s)`
          : `Cooldown ${target.label} (${orderRes.retryAfterSec}s)`;
        cooldownMaps.serviceAccountCooldowns.set(svcAccKey, Math.max(cooldownMaps.serviceAccountCooldowns.get(svcAccKey) || 0, until));
        reasonMaps.serviceAccountReasons.set(svcAccKey, reason);
        lastWaitReason = reason;
      }
      await setRuntime({ running: true, status: `${orderRes.message} → bascule`, error: null }, true);
      await sleep(450);
      continue;
    }
    if (orderRes.kind === "FAILURE") {
      if (!isBrowserOnline()) {
        await stopOffline();
        return;
      }
      netFailures += 1;
      const failCount = (Number(avoidStats[svcAccKey] || 0) || 0) + 1;
      avoidStats[svcAccKey] = failCount;
      await saveAvoidStats(avoidStats);
      if (failCount >= 2) {
        const avoidSec = avoidanceCooldownSeconds(failCount);
        cooldownMaps.serviceAccountCooldowns.set(
          svcAccKey,
          Math.max(cooldownMaps.serviceAccountCooldowns.get(svcAccKey) || 0, Date.now() + avoidSec * 1000)
        );
        reasonMaps.serviceAccountReasons.set(svcAccKey, `Évitement ${target.label} (${Math.round(avoidSec / 60)} min)`);
      }
      if (netFailures >= 5) {
        const pauseSec = Math.min(MAX_AUTO_RESTART_SEC, 20 * Math.pow(2, Math.min(Math.floor(netFailures / 5) - 1, 2)));
        await closeWorkerTab();
        await addLog(`Erreur API répétée (${orderRes.message}) → reprise auto ${pauseSec}s`);
        await countdownPause(pauseSec, "Reprise auto après erreur API");
        if (netFailures >= 15) netFailures = 0;
        continue;
      }
      await setRuntime({ running: true, status: `Nouvel essai API (${netFailures}/5)...`, error: null }, true);
      await sleep(1500 * netFailures);
      continue;
    }

    netFailures = 0;
    const order = orderRes.order;
    const orderAcc = order.accountIdentity || target.accountIdentity;
    await setRuntime({ running: true, status: `Exécution ${target.label} (#${order.orderId})...`, error: null }, true);

    const outcome = await executeInSocialTab(order.url, order.platform, order.taskKind);
    if (!running) return;

    if (outcome.status === "LOGIN_REQUIRED") {
      await PrSocialApi.ignoreOrder(cfg.apiToken, order.orderId, orderAcc);
      blockedKeys.add(accKey);
      reasonByKey.set(accKey, `Connectez-vous à ${target.platform} dans Chrome d'abord.`);
      await setRuntime({ running: true, status: `Connexion ${target.platform} requise`, error: null }, true);
      continue;
    }
    if (outcome.status === "RATE_LIMITED") {
      await PrSocialApi.ignoreOrder(cfg.apiToken, order.orderId, orderAcc);
      const reason = `Limite app ${target.label}`;
      cooldownMaps.platformCooldowns.set(order.platform, Date.now() + rand(210, 390) * 1000);
      reasonMaps.platformReasons.set(order.platform, reason);
      lastWaitReason = reason;
      await setRuntime({ running: true, status: `Limite ${target.label} → autre réseau`, error: null }, true);
      continue;
    }
    if (outcome.status === "IGNORABLE") {
      const reason = outcome.reason || "inconnu";
      if (reason === "unavailable_or_private") {
        await PrSocialApi.cancelOrder(cfg.apiToken, order.orderId, orderAcc);
        await setRuntime({ running: true, status: `Lien mort signalé (/cancel #${order.orderId})`, error: null }, true);
      } else {
        await PrSocialApi.ignoreOrder(cfg.apiToken, order.orderId, orderAcc);
        // Auto-réparation fenêtre dédiée si erreurs de chargement/injection répétées
        if (/tab_load_failed|click_failed|script_missing|inject_error/i.test(reason)) {
          consecutiveTabErrors += 1;
          if (consecutiveTabErrors >= 2) {
            consecutiveTabErrors = 0;
            await closeWorkerTab();
            await addLog("Fenêtre réinitialisée automatiquement (auto-réparation)");
          }
        }
        const failCount = (Number(avoidStats[svcAccKey] || 0) || 0) + 1;
        avoidStats[svcAccKey] = failCount;
        await saveAvoidStats(avoidStats);
        if (failCount >= 2) {
          const avoidSec = avoidanceCooldownSeconds(failCount);
          const avoidMin = Math.round(avoidSec / 60);
          cooldownMaps.serviceAccountCooldowns.set(
            svcAccKey,
            Math.max(cooldownMaps.serviceAccountCooldowns.get(svcAccKey) || 0, Date.now() + avoidSec * 1000)
          );
          reasonMaps.serviceAccountReasons.set(svcAccKey, `Évitement ${target.label} (${avoidMin} min)`);
          await setRuntime({ running: true, status: `Évitement #${target.serviceId} (${avoidMin} min, ${reason}) → autre service`, error: null }, true);
        } else {
          await setRuntime({ running: true, status: `Ignorée #${order.orderId} (${reason})`, error: null }, true);
        }
      }
    } else if (outcome.status === "COMPLETED") {
      consecutiveTabErrors = 0;
      await setRuntime({ running: true, status: `Validation /check (#${order.orderId})...`, error: null });
      await sleep(750);
      let check = await PrSocialApi.checkOrder(cfg.apiToken, order.orderId, orderAcc);
      if (check.kind === "PENDING" && running) {
        await sleep(2500);
        check = await PrSocialApi.checkOrder(cfg.apiToken, order.orderId, orderAcc);
      }
      if (check.kind === "VERIFIED" || check.kind === "PENDING") {
        unconfirmedKeys.delete(accKey);
        reasonByKey.delete(accKey);
        accountRejectStreaks.delete(accKey);
        if (avoidStats[svcAccKey]) {
          delete avoidStats[svcAccKey];
          await saveAvoidStats(avoidStats);
        }
        await resetAutoRestartState();
        await incrementDailyCount();
        completedSinceBreak += 1;
        await setRuntime(
          {
            running: true,
            status: check.kind === "VERIFIED" ? `Validée #${order.orderId} (${target.label})` : `En vérification (#${order.orderId})`,
            error: null
          },
          true
        );
      } else {
        await PrSocialApi.ignoreOrder(cfg.apiToken, order.orderId, orderAcc);
        const rejStreak = (accountRejectStreaks.get(accKey) || 0) + 1;
        accountRejectStreaks.set(accKey, rejStreak);
        const failCount = (Number(avoidStats[svcAccKey] || 0) || 0) + 1;
        avoidStats[svcAccKey] = failCount;
        await saveAvoidStats(avoidStats);
        if (failCount >= 2) {
          const avoidSec = avoidanceCooldownSeconds(failCount);
          cooldownMaps.serviceAccountCooldowns.set(
            svcAccKey,
            Math.max(cooldownMaps.serviceAccountCooldowns.get(svcAccKey) || 0, Date.now() + avoidSec * 1000)
          );
          reasonMaps.serviceAccountReasons.set(svcAccKey, `Évitement ${target.label} (${Math.round(avoidSec / 60)} min)`);
        }
        if (rejStreak >= 3) {
          accountRejectStreaks.delete(accKey);
          cooldownMaps.accountCooldowns.set(
            accKey,
            Math.max(cooldownMaps.accountCooldowns.get(accKey) || 0, Date.now() + 180000)
          );
          reasonMaps.accountReasons.set(accKey, `Protection anti-rejet ${target.label}`);
          await setRuntime({ running: true, status: `Protection anti-rejet ${target.label} (3 min)`, error: null }, true);
        } else {
          await setRuntime({ running: true, status: `Refusée #${order.orderId} : ${check.message}`, error: null }, true);
        }
      }
    }

    // N'applique la cadence complète du compte que si une action sociale a été effectuée.
    // Pour une tâche ignorée/annulée, une courte pause suffit afin d'éviter la mise en veille inutile.
    const actionPerformed = outcome.status === "COMPLETED";
    const requiredAccountDelaySec = actionPerformed
      ? Math.min(180, Math.max(order.retryAfterSec || 0, target.delaySec || 15, cfg.minPauseSec || 0))
      : Math.min(10, Math.max(2, order.retryAfterSec || 0));
    if (actionPerformed) {
      cooldownMaps.accountCooldowns.set(
        accKey,
        Math.max(cooldownMaps.accountCooldowns.get(accKey) || 0, Date.now() + requiredAccountDelaySec * 1000)
      );
      reasonMaps.accountReasons.set(accKey, `Cadence ${target.label} (${requiredAccountDelaySec}s)`);
    } else {
      cooldownMaps.serviceAccountCooldowns.set(
        svcAccKey,
        Math.max(cooldownMaps.serviceAccountCooldowns.get(svcAccKey) || 0, Date.now() + Math.max(4, requiredAccountDelaySec) * 1000)
      );
      reasonMaps.serviceAccountReasons.set(svcAccKey, `Reprise ${target.label}`);
    }

    if (completedSinceBreak >= nextBreak) {
      completedSinceBreak = 0;
      nextBreak = rand(7, 11);
      await countdownPause(rand(16, 32), "Pause naturelle");
    } else {
      const nowAfter = Date.now();
      const otherReady = usable.some(
        (t) => accountKey(t.platform, t.accountIdentity) !== accKey && !isTargetBlocked(t, nowAfter, cooldownMaps)
      );
      if (otherReady) {
        await sleep(rand(1200, 2800));
      } else {
        await countdownPause(requiredAccountDelaySec, "Cadence compte");
      }
    }
  }
}

async function startLoop(isManualStart = false) {
  if (running) return;
  if (isManualStart) {
    await resetAutoRestartState();
  }
  clearAutoRestartTimer();
  running = true;
  await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: true });
  chrome.alarms.create("keepalive", { periodInMinutes: 0.5 });
  loopPromise = runLoop()
    .catch(async (err) => {
      await closeWorkerTab();
      if (!isBrowserOnline()) {
        await stopOffline();
        return;
      }
      const msg = err?.message || "Erreur inattendue";
      const data = await chrome.storage.local.get([STORAGE_KEYS.wantedRunning]);
      if (data[STORAGE_KEYS.wantedRunning]) {
        await scheduleAutoRestart(`Erreur (${msg})`);
      } else {
        await setRuntime({ running: false, status: "Arrêté", error: msg }, true);
      }
    })
    .finally(async () => {
      running = false;
      const data = await chrome.storage.local.get([STORAGE_KEYS.wantedRunning]);
      if (!data[STORAGE_KEYS.wantedRunning]) {
        clearAutoRestartTimer();
        chrome.alarms.clear("keepalive");
        await setRuntime({ running: false, waitSec: 0 });
      }
    });
}

async function stopLoop() {
  running = false;
  await chrome.storage.local.set({ [STORAGE_KEYS.wantedRunning]: false });
  await resetAutoRestartState();
  chrome.alarms.clear("keepalive");
  await closeWorkerTab();
  await setRuntime({ running: false, status: "Arrêté", waitSec: 0, error: null }, true);
}

async function migrateDefaultAllModeOnce() {
  try {
    const data = await chrome.storage.local.get([STORAGE_KEYS.defaultAllMigratedV24]);
    if (!data[STORAGE_KEYS.defaultAllMigratedV24]) {
      await chrome.storage.local.set({
        [STORAGE_KEYS.subscriptionOnly]: false,
        [STORAGE_KEYS.defaultAllMigratedV24]: true
      });
    }
  } catch (_) {
    // ignore storage errors
  }
}

async function ensureRecoveredIfWanted() {
  await migrateDefaultAllModeOnce();
  const data = await chrome.storage.local.get([STORAGE_KEYS.wantedRunning, STORAGE_KEYS.restartAfterMs]);
  if (!data[STORAGE_KEYS.wantedRunning] || running) return;
  if (!isBrowserOnline()) {
    await stopOffline();
    return;
  }
  const restartAfterMs = Number(data[STORAGE_KEYS.restartAfterMs] || 0) || 0;
  const remainingMs = restartAfterMs - Date.now();
  if (remainingMs > 1000) {
    if (!autoRestartTimer) {
      autoRestartTimer = setTimeout(() => {
        autoRestartTimer = null;
        ensureRecoveredIfWanted();
      }, remainingMs);
    }
    return;
  }
  await addLog("Reprise automatique en cours");
  await startLoop(false);
}

chrome.windows.onRemoved.addListener((winId) => {
  if (winId === workerWindowId) {
    workerWindowId = null;
    workerTabId = null;
  }
});

chrome.storage.onChanged.addListener((changes, areaName) => {
  if (areaName !== "local") return;
  if (
    changes[STORAGE_KEYS.igAccount] ||
    changes[STORAGE_KEYS.ttAccount] ||
    changes[STORAGE_KEYS.xAccount] ||
    changes[STORAGE_KEYS.subscriptionOnly] ||
    changes[STORAGE_KEYS.taskFilterMode] ||
    changes[STORAGE_KEYS.apiToken]
  ) {
    wakeWaitLoop = true;
  }
});

chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === "keepalive") {
    ensureRecoveredIfWanted();
  }
});

chrome.runtime.onInstalled.addListener(async () => {
  await migrateDefaultAllModeOnce();
  ensureRecoveredIfWanted();
});

chrome.runtime.onStartup.addListener(() => {
  ensureRecoveredIfWanted();
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.type === "START") {
    startLoop(true).then(() => sendResponse({ ok: true, running: true }));
    return true;
  }
  if (msg?.type === "STOP") {
    stopLoop().then(() => sendResponse({ ok: true, running: false }));
    return true;
  }
  if (msg?.type === "PING") {
    ensureRecoveredIfWanted().then(() => sendResponse({ ok: true, running }));
    return true;
  }
  return false;
});
