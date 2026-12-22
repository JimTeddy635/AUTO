/**
 * Client officiel PR.social Public API v1 (https://api.pr.social/api/v1)
 * Partagé entre background.js (via importScripts) et popup.js (via <script>).
 */
const PrSocialApi = (() => {
  const BASE_URL = "https://api.pr.social/api/v1";

  function sanitizeToken(raw) {
    return String(raw || "").trim().replace(/^["'\s]+|["'\s]+$/g, "");
  }

  function normalizeAccountIdentity(raw) {
    const trimmed = String(raw || "").trim().replace(/^["'\s]+|["'\s]+$/g, "");
    if (!trimmed) return "";
    let extracted = trimmed;
    if (
      /instagram\.com\//i.test(trimmed) ||
      /tiktok\.com\//i.test(trimmed) ||
      /(?:x|twitter)\.com\//i.test(trimmed)
    ) {
      extracted = trimmed
        .split("?")[0]
        .split("#")[0]
        .replace(/\/+$/, "")
        .split("/")
        .pop() || "";
    }
    return extracted.trim().replace(/^@+/, "").toLowerCase();
  }

  function normalizeSocialUrl(raw) {
    const trimmed = String(raw || "").trim();
    if (!trimmed) return "";
    if (/^https?:\/\//i.test(trimmed)) return trimmed;
    return "https://" + trimmed;
  }

  function inferPlatform(hint) {
    const low = String(hint || "").toLowerCase();
    if (
      low.includes("instagram") ||
      low.includes("instagr.am") ||
      /(?:^|[\s_\-/])ig(?:$|[\s_\-/])/.test(low)
    ) {
      return "INSTAGRAM";
    }
    if (
      low.includes("tiktok") ||
      low.includes("tik_tok") ||
      low.includes("tik tok") ||
      /(?:^|[\s_\-/])tt(?:$|[\s_\-/])/.test(low)
    ) {
      return "TIKTOK";
    }
    const trimmedLow = low.trim();
    if (
      low.includes("twitter") ||
      low.includes("x.com") ||
      low.includes("x/twitter") ||
      low.includes("twitter/x") ||
      trimmedLow === "x" ||
      /^x\s+(?:follow|like|abonn|suivre|j'aime|repost|retweet)/i.test(trimmedLow)
    ) {
      return "TWITTER";
    }
    return "OTHER";
  }

  function inferTaskKind(hint) {
    const low = String(hint || "").toLowerCase();
    if (low.includes("comment") || low.includes("share") || low.includes("repost")) return "OTHER";
    if (low.includes("like") || low.includes("j'aime") || low.includes("aime")) return "LIKE";
    if (low.includes("follow") || low.includes("subscrib") || low.includes("abonn") || low.includes("suivre")) {
      return "FOLLOW";
    }
    return "OTHER";
  }

  function translateError(rawCode) {
    const low = String(rawCode || "").toLowerCase();
    if (low.includes("invalid") && low.includes("token")) {
      return "Clé API PR.social (prsa_...) invalide.";
    }
    if (low.includes("not_confirmed") || low.includes("unconfirmed")) {
      return "Compte non confirmé : PR.social exige 1 premier J'aime pour activer ce compte.";
    }
    if (low.includes("account_check_pending")) {
      return "Vérification qualité du profil en cours sur PR.social.";
    }
    if (low.includes("check_failed")) {
      return "Vérification qualité refusée par PR.social (profil privé ou incomplet).";
    }
    if (low.includes("service_not_for_software")) {
      return "Service non ouvert à l'API automatique.";
    }
    if (low.includes("service_id_invalid")) {
      return "Service inactif ou invalide.";
    }
    if (low.includes("platform_not_allowed")) {
      return "Ce réseau n'est pas autorisé sur votre clé API.";
    }
    if (low.includes("account_limit")) {
      return `Cadence atteinte pour ce compte (${rawCode}).`;
    }
    if (low.includes("account_paused")) {
      return "Repos temporaire du compte Instagram après actions non détectées.";
    }
    if (low.includes("confirm_unavailable")) {
      return "Aucun post de confirmation disponible pour le moment.";
    }
    if (low.includes("order_not_taken")) {
      return "Assignation expirée (TTL 600s) ou déjà libérée.";
    }
    if (low.includes("completion_not_registered")) {
      return "Tâche déjà terminée ou annulée par le client.";
    }
    if (low.includes("unlinked")) {
      return "Compte dissocié de votre clé API PR.social.";
    }
    if (low.includes("banned") || low.includes("blocked")) {
      return "Compte bloqué ou suspendu sur PR.social.";
    }
    if (low.includes("on_site")) {
      return "Ce compte est déjà lié à votre profil principal sur pr.social.";
    }
    if (low.includes("taken")) {
      return "Ce compte est déjà lié à une autre clé API PR.social.";
    }
    if (low.includes("no_order") || low.includes("no order") || low.includes("empty") || low.includes("no_task")) {
      return "Aucune tâche disponible sur ce service.";
    }
    if (low.includes("account") && low.includes("not_found")) {
      return "Compte social introuvable dans votre flotte PR.social.";
    }
    if (low.includes("flood")) {
      return "Cadence API atteinte (flood) — respect de retry_after.";
    }
    if (low.includes("pause") || low.includes("limit") || low.includes("cooldown") || low.includes("pacing")) {
      return `Pause/limite temporaire PR.social (${rawCode}).`;
    }
    if (low.includes("not_done") || low.includes("not_follow") || low.includes("not_like")) {
      return "Action sociale non détectée par PR.social.";
    }
    if (low.includes("service_unavailable") || low.includes("maintenance")) {
      return "API PR.social temporairement indisponible / en maintenance.";
    }
    return `PR.social API : ${rawCode}`;
  }

  function firstNonBlank(obj, keys) {
    if (!obj || typeof obj !== "object") return "";
    for (const key of keys) {
      const val = obj[key];
      if (val !== undefined && val !== null) {
        const s = String(val).trim();
        if (s && s.toLowerCase() !== "null") return s;
      }
    }
    return "";
  }

  function extractArray(body, keys) {
    if (Array.isArray(body)) return body;
    if (!body || typeof body !== "object") return [];
    const search = [...keys, "response", "result"];
    for (const k of search) {
      if (Array.isArray(body[k])) return body[k];
    }
    const nested = body.response || body.data || body.result;
    if (nested && typeof nested === "object") {
      for (const k of keys) {
        if (Array.isArray(nested[k])) return nested[k];
      }
    }
    return [];
  }

  function parseConfirmInfo(body, headerRetrySec) {
    if (!body || typeof body !== "object") return null;
    const c = body.confirm || body.response?.confirm || body.data?.confirm;
    if (!c || typeof c !== "object") return null;
    return {
      state: firstNonBlank(c, ["state", "status"]).toLowerCase(),
      how: firstNonBlank(c, ["how", "message", "hint"]),
      postUrl: normalizeSocialUrl(firstNonBlank(c, ["post_url", "url", "link"])),
      retryAfterSec: Math.max(0, Number(c.retry_after || headerRetrySec || 0) || 0),
      until: firstNonBlank(c, ["until"])
    };
  }

  async function requestJson(url) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    try {
      const res = await fetch(url, {
        method: "GET",
        headers: { Accept: "application/json" },
        signal: controller.signal
      });
      const retryHeader = Number(res.headers.get("Retry-After") || 0) || 0;
      const text = await res.text();
      let json = null;
      try {
        json = JSON.parse(text);
      } catch (_) {
        json = null;
      }
      const businessError =
        json && typeof json.error === "string" && json.error.trim()
          ? json.error.trim()
          : null;
      const retryAfterSec =
        Number(json?.retry_after || json?.confirm?.retry_after || retryHeader || 0) || 0;
      return {
        httpCode: res.status,
        json,
        text,
        businessError,
        retryAfterSec
      };
    } finally {
      clearTimeout(timer);
    }
  }

  async function checkHealth() {
    const raw = await requestJson(`${BASE_URL}/health`);
    return raw.httpCode >= 200 && raw.httpCode < 300 && !raw.businessError;
  }

  async function fetchServices(apiToken) {
    const token = sanitizeToken(apiToken);
    const raw = await requestJson(`${BASE_URL}/services?api_token=${encodeURIComponent(token)}`);
    if (raw.businessError) throw new Error(translateError(raw.businessError));
    if (raw.httpCode < 200 || raw.httpCode >= 300) throw new Error(`HTTP ${raw.httpCode}`);
    const arr = extractArray(raw.json, ["services", "data", "items"]);
    return arr
      .map((obj) => {
        const id = Number(obj?.service_id ?? obj?.id ?? -1);
        if (!Number.isFinite(id) || id <= 0) return null;
        const name = firstNonBlank(obj, ["name", "title", "service", "description"]);
        const socialHint = firstNonBlank(obj, ["platform", "social", "network", "social_network", "platform_slug", "category"]);
        const typeHint = firstNonBlank(obj, ["type", "action", "task_type", "kind"]);
        const rawAvail = obj?.available;
        const available = rawAvail !== undefined && rawAvail !== null && Number.isFinite(Number(rawAvail))
          ? Number(rawAvail)
          : -1;
        const delaySec = Math.min(300, Math.max(5, Number(obj?.delay ?? 15) || 15));
        return {
          serviceId: id,
          name,
          platform: inferPlatform(`${socialHint} ${name}`),
          taskKind: inferTaskKind(`${typeHint} ${name}`),
          rewardUsd: Number(obj?.reward ?? obj?.price ?? obj?.rate ?? 0) || 0,
          available,
          delaySec
        };
      })
      .filter(Boolean);
  }

  async function fetchAccounts(apiToken) {
    const token = sanitizeToken(apiToken);
    const raw = await requestJson(`${BASE_URL}/accounts?api_token=${encodeURIComponent(token)}`);
    if (raw.businessError) throw new Error(translateError(raw.businessError));
    if (raw.httpCode < 200 || raw.httpCode >= 300) throw new Error(`HTTP ${raw.httpCode}`);
    const arr = extractArray(raw.json, ["accounts", "data", "items"]);
    return arr
      .map((obj) => {
        const identity = normalizeAccountIdentity(
          firstNonBlank(obj, ["account_identity", "identity", "username", "login", "handle", "account", "id"])
        );
        if (!identity) return null;
        const platform = inferPlatform(firstNonBlank(obj, ["platform", "social", "network", "social_network", "platform_slug", "site", "url", "profile_url"]));
        const statusHint = firstNonBlank(obj, ["status", "state", "account_status"]).toLowerCase();
        const checkStatus = firstNonBlank(obj, ["check_status"]).toLowerCase();
        const checkReason = firstNonBlank(obj, ["check_reason"]);
        const verdictHint = checkStatus || firstNonBlank(obj, ["verdict", "check_verdict"]).toLowerCase();
        const confirmState = (
          firstNonBlank(obj?.confirm, ["state", "status"]) ||
          firstNonBlank(obj, ["confirm_state", "confirmation_state"])
        ).toLowerCase();

        const statusBlocked =
          statusHint.includes("pause") ||
          statusHint.includes("ban") ||
          statusHint.includes("block") ||
          statusHint.includes("unlink") ||
          statusHint.includes("disab") ||
          statusHint.includes("inactive") ||
          statusHint.includes("deleted") ||
          Boolean(obj?.paused);

        const verdictFailed =
          checkStatus === "failed" ||
          (verdictHint &&
            !["passed", "skipped", "ok", "pending", "none"].includes(verdictHint) &&
            (verdictHint.includes("fail") ||
              verdictHint.includes("reject") ||
              verdictHint.includes("ban") ||
              verdictHint.includes("block")));

        let isConfirmed = true;
        if (typeof obj?.confirmed === "boolean") isConfirmed = obj.confirmed;
        else if (typeof obj?.is_confirmed === "boolean") isConfirmed = obj.is_confirmed;
        else if (confirmState) isConfirmed = ["confirmed", "passed", "ok"].includes(confirmState);
        else if (statusHint.includes("not_confirmed") || statusHint.includes("unconfirmed")) {
          isConfirmed = false;
        }

        return {
          identity,
          platform,
          available: !statusBlocked && !verdictFailed,
          isConfirmed,
          rawStatus: statusHint,
          verdict: verdictHint,
          checkStatus,
          checkReason,
          confirmState
        };
      })
      .filter(Boolean);
  }

  async function fetchAccountsConfirm(apiToken, requestSystemPost = false) {
    const token = sanitizeToken(apiToken);
    let url = `${BASE_URL}/accounts/confirm?api_token=${encodeURIComponent(token)}`;
    if (requestSystemPost) url += "&post=1";
    const raw = await requestJson(url);
    if (raw.businessError) throw new Error(translateError(raw.businessError));
    if (raw.httpCode < 200 || raw.httpCode >= 300) throw new Error(`HTTP ${raw.httpCode}`);

    const items = extractArray(raw.json, ["accounts", "items", "data", "confirm"]);
    const out = [];
    const parseEntry = (obj) => {
      if (!obj || typeof obj !== "object") return;
      const identity = normalizeAccountIdentity(
        firstNonBlank(obj, ["account_identity", "identity", "username", "account", "login"])
      );
      const platformHint = firstNonBlank(obj, ["platform", "social", "network"]);
      const c = obj.confirm && typeof obj.confirm === "object" ? obj.confirm : obj;
      const state = (
        firstNonBlank(c, ["state", "confirm_state", "status"]) ||
        firstNonBlank(obj, ["state", "confirm_state", "status"])
      ).toLowerCase();
      const rawStatus = firstNonBlank(obj, ["status"]).toLowerCase();
      const postUrl = normalizeSocialUrl(
        firstNonBlank(c, ["post_url", "url", "link"]) || firstNonBlank(obj, ["post_url", "url", "link"])
      );
      const retryAfterSec = Math.max(0, Number(c.retry_after || obj.retry_after || 0) || 0);
      const how = firstNonBlank(c, ["how", "message", "hint"]);
      if (identity || postUrl) {
        out.push({
          identity,
          platform: inferPlatform(platformHint || postUrl),
          state,
          postUrl,
          retryAfterSec,
          how,
          rawStatus,
          isConfirmed: state === "confirmed" || rawStatus === "confirmed"
        });
      }
    };

    if (items.length > 0) {
      items.forEach(parseEntry);
    } else if (raw.json && typeof raw.json === "object") {
      parseEntry(raw.json.confirm || raw.json.account || raw.json.response || raw.json.data || raw.json);
    }
    return out;
  }

  async function fetchAccountLimits(apiToken, usernames = []) {
    const token = sanitizeToken(apiToken);
    let url = `${BASE_URL}/accounts/limits?api_token=${encodeURIComponent(token)}`;
    const normList = Array.from(
      new Set((usernames || []).map(normalizeAccountIdentity).filter(Boolean))
    );
    if (normList.length > 0) {
      url += `&usernames=${encodeURIComponent(normList.join(","))}`;
    }
    const raw = await requestJson(url);
    if (raw.businessError) throw new Error(translateError(raw.businessError));
    if (raw.httpCode < 200 || raw.httpCode >= 300) throw new Error(`HTTP ${raw.httpCode}`);
    if (raw.json && raw.json.limited === false) return [];
    const arr = extractArray(raw.json, ["accounts", "data", "items"]);
    return arr
      .map((obj) => {
        const identity = normalizeAccountIdentity(
          firstNonBlank(obj, ["username", "account_identity", "identity"])
        );
        if (!identity) return null;
        const parseAction = (a) => ({
          waitSec: Math.max(0, Number(a?.wait || 0) || 0),
          limit: firstNonBlank(a, ["limit"]).toLowerCase(),
          hourUsed: Number(a?.hour?.used || 0) || 0,
          hourCap: Number(a?.hour?.cap || 0) || 0,
          dayUsed: Number(a?.day?.used || 0) || 0,
          dayCap: Number(a?.day?.cap || 0) || 0
        });
        return {
          identity,
          like: parseAction(obj?.like),
          follow: parseAction(obj?.follow),
          warmup: Boolean(obj?.warmup),
          restUntil: firstNonBlank(obj, ["rest_until"])
        };
      })
      .filter(Boolean);
  }

  async function getOrder(apiToken, serviceId, accountIdentity) {
    const token = sanitizeToken(apiToken);
    let url = `${BASE_URL}/getOrder?api_token=${encodeURIComponent(token)}`;
    if (serviceId && serviceId > 0) url += `&service_id=${serviceId}`;
    const cleanAccount = normalizeAccountIdentity(accountIdentity);
    if (cleanAccount) url += `&account_identity=${encodeURIComponent(cleanAccount)}`;

    const raw = await requestJson(url);
    if (raw.httpCode === 401 || raw.httpCode === 403) {
      return { kind: "AUTH_ERROR", message: `Clé API PR.social refusée (${raw.httpCode}).` };
    }
    if (raw.httpCode === 429) {
      const sec = Math.min(3600, Math.max(10, raw.retryAfterSec || 30));
      return {
        kind: "PLATFORM_PAUSED",
        message: `Limite IP API (429), pause ${sec}s`,
        retryAfterSec: sec,
        isGlobalRateLimit: true
      };
    }
    if (raw.businessError) {
      const low = raw.businessError.toLowerCase();
      const confirmInfo = parseConfirmInfo(raw.json, raw.retryAfterSec);
      const retryAfterSec = raw.retryAfterSec || 0;
      const limitType = String(raw.json?.limit || "").toLowerCase();
      if (low.includes("api_token_invalid") || low.includes("token") || low.includes("auth") || low.includes("unauthorized") || low.includes("invalid_key")) {
        return { kind: "AUTH_ERROR", message: translateError(raw.businessError) };
      }
      if (low === "platform_not_allowed") {
        return { kind: "PLATFORM_NOT_ALLOWED", message: translateError(raw.businessError) };
      }
      if (low === "service_not_for_software" || low === "service_id_invalid") {
        return { kind: "SERVICE_DISABLED", code: raw.businessError, message: translateError(raw.businessError) };
      }
      if (low === "service_unavailable") {
        return {
          kind: "PLATFORM_PAUSED",
          message: translateError(raw.businessError),
          retryAfterSec: Math.min(300, Math.max(15, retryAfterSec || 45)),
          isGlobalRateLimit: true
        };
      }
      if (low.includes("not_confirmed") || low.includes("unconfirmed") || low.includes("account_confirm")) {
        return { kind: "ACCOUNT_NOT_CONFIRMED", message: translateError(raw.businessError), confirmInfo };
      }
      if (low === "account_check_pending") {
        return {
          kind: "ACCOUNT_CHECK_PENDING",
          message: translateError(raw.businessError),
          retryAfterSec: Math.min(600, Math.max(45, retryAfterSec || 120))
        };
      }
      if (
        low.includes("check_failed") ||
        low.includes("not_found") ||
        low.includes("unlinked") ||
        low.includes("banned") ||
        low.includes("blocked") ||
        low.includes("private") ||
        low.includes("account_disabled")
      ) {
        return {
          kind: "ACCOUNT_BLOCKED",
          code: raw.businessError,
          message: translateError(raw.businessError),
          retryAfterSec: Math.max(60, retryAfterSec || 300)
        };
      }
      if (low === "account_limit" || low === "account_paused") {
        return {
          kind: "ACCOUNT_LIMIT",
          code: raw.businessError,
          limitType: limitType || (low === "account_paused" ? "rest" : "pace"),
          message: translateError(limitType ? `${raw.businessError} (${limitType})` : raw.businessError),
          retryAfterSec: Math.min(86400, Math.max(10, retryAfterSec || 60))
        };
      }
      if (low.includes("no_order") || low.includes("no order") || low.includes("empty") || low.includes("no_task")) {
        return {
          kind: "EMPTY_QUEUE",
          message: "Aucune tâche sur ce service.",
          retryAfterSec: Math.min(300, Math.max(15, retryAfterSec || 60))
        };
      }
      if (
        low.includes("flood") ||
        low.includes("limit") ||
        low.includes("cooldown") ||
        low.includes("pause") ||
        low.includes("wait") ||
        low.includes("pacing")
      ) {
        return {
          kind: "PLATFORM_PAUSED",
          message: translateError(raw.businessError),
          retryAfterSec: Math.min(3600, Math.max(10, retryAfterSec || 60)),
          isGlobalRateLimit: false
        };
      }
      return { kind: "FAILURE", message: translateError(raw.businessError) };
    }

    if (raw.httpCode < 200 || raw.httpCode >= 300) {
      return { kind: "FAILURE", message: `Erreur HTTP ${raw.httpCode}` };
    }

    const root = raw.json || {};
    const orderObj = root.response || root.order || root.data || root.result || root;
    const orderId = firstNonBlank(orderObj, ["order_id", "id", "task_id", "assignment_id"]);
    const targetUrl = normalizeSocialUrl(
      firstNonBlank(orderObj, ["url", "target_url", "link", "target", "target_link", "object_url"])
    );
    if (!orderId || !targetUrl) {
      return { kind: "EMPTY_QUEUE", message: "File API vide.", retryAfterSec: 25 };
    }
    const socialHint = firstNonBlank(orderObj, ["social", "platform", "network", "site"]);
    const typeHint = firstNonBlank(orderObj, ["type", "action", "task_type", "service_name", "name"]);
    return {
      kind: "SUCCESS",
      order: {
        orderId,
        url: targetUrl,
        platform: inferPlatform(`${socialHint} ${targetUrl}`),
        taskKind: inferTaskKind(`${typeHint} ${targetUrl}`),
        accountIdentity: normalizeAccountIdentity(
          firstNonBlank(orderObj, ["account_identity", "account", "username"])
        ) || cleanAccount,
        serviceId: Number(orderObj.service_id || serviceId || 0) || null,
        rewardUsd: Number(orderObj.reward ?? orderObj.price ?? 0) || 0,
        retryAfterSec: Math.min(300, Math.max(0, Number(orderObj.retry_after ?? root.retry_after ?? 0) || 0))
      }
    };
  }

  async function checkOrder(apiToken, orderId, accountIdentity) {
    const token = sanitizeToken(apiToken);
    let url = `${BASE_URL}/check?api_token=${encodeURIComponent(token)}&order_id=${encodeURIComponent(orderId)}`;
    const cleanAccount = normalizeAccountIdentity(accountIdentity);
    if (cleanAccount) url += `&account_identity=${encodeURIComponent(cleanAccount)}`;

    const raw = await requestJson(url);
    if (raw.businessError) {
      const low = raw.businessError.toLowerCase();
      if (low.includes("wait") || low.includes("pending") || low.includes("retry") || low.includes("try_again")) {
        return { kind: "PENDING", message: translateError(raw.businessError) };
      }
      return { kind: "REJECTED", code: raw.businessError, message: translateError(raw.businessError) };
    }
    if (raw.httpCode < 200 || raw.httpCode >= 300) {
      return { kind: "NETWORK_FAILURE", message: `HTTP ${raw.httpCode} lors de /check` };
    }
    const payload = raw.json?.response || raw.json || {};
    const status = String(payload.status || "").toLowerCase();
    const okFlag = payload.ok !== false;
    const verifiedFlag = payload.verified !== undefined ? Boolean(payload.verified) : okFlag;
    if (status === "on_check") {
      return {
        kind: "VERIFIED",
        message: "Acceptée (vérification PR.social en cours).",
        rewardUsd: Number.isFinite(Number(payload.reward)) ? Number(payload.reward) : null
      };
    }
    if (status.includes("pending") || status.includes("wait") || status.includes("processing")) {
      return { kind: "PENDING", message: "Vérification en cours sur PR.social." };
    }
    if (!okFlag || !verifiedFlag || status.includes("fail") || status.includes("reject")) {
      return { kind: "REJECTED", code: status || "rejected", message: "Action non validée par PR.social." };
    }
    return {
      kind: "VERIFIED",
      message: "Tâche validée par PR.social.",
      rewardUsd: Number.isFinite(Number(payload.reward)) ? Number(payload.reward) : null
    };
  }

  async function ignoreOrder(apiToken, orderId, accountIdentity) {
    const token = sanitizeToken(apiToken);
    let url = `${BASE_URL}/ignore?api_token=${encodeURIComponent(token)}&order_id=${encodeURIComponent(orderId)}`;
    const cleanAccount = normalizeAccountIdentity(accountIdentity);
    if (cleanAccount) url += `&account_identity=${encodeURIComponent(cleanAccount)}`;
    try {
      const raw = await requestJson(url);
      return raw.httpCode >= 200 && raw.httpCode < 300 && !raw.businessError;
    } catch (_) {
      return false;
    }
  }

  async function cancelOrder(apiToken, orderId, accountIdentity) {
    const token = sanitizeToken(apiToken);
    let url = `${BASE_URL}/cancel?api_token=${encodeURIComponent(token)}&order_id=${encodeURIComponent(orderId)}`;
    const cleanAccount = normalizeAccountIdentity(accountIdentity);
    if (cleanAccount) url += `&account_identity=${encodeURIComponent(cleanAccount)}`;
    try {
      const raw = await requestJson(url);
      return raw.httpCode >= 200 && raw.httpCode < 300 && !raw.businessError;
    } catch (_) {
      return false;
    }
  }

  async function testConnection(apiToken) {
    const token = sanitizeToken(apiToken);
    try {
      const healthy = await checkHealth();
      if (!healthy) {
        return { healthy: false, errorMessage: "Serveur PR.social injoignable." };
      }
      if (!token) {
        return { healthy: true, errorMessage: "Renseignez votre api_token (prsa_...)." };
      }
      const services = await fetchServices(token);
      const supported = services.filter(
        (s) =>
          (s.platform === "INSTAGRAM" || s.platform === "TIKTOK" || s.platform === "TWITTER") &&
          (s.taskKind === "FOLLOW" || s.taskKind === "LIKE")
      );
      let accounts = [];
      let accountsWarning = null;
      try {
        accounts = await fetchAccounts(token);
      } catch (e) {
        accountsWarning = e.message || "Impossible de lire /accounts.";
      }
      const igAccounts = accounts
        .filter((a) => a.platform === "INSTAGRAM")
        .sort((a, b) => Number(b.available && b.isConfirmed) - Number(a.available && a.isConfirmed))
        .map((a) => a.identity);
      const ttAccounts = accounts
        .filter((a) => a.platform === "TIKTOK")
        .sort((a, b) => Number(b.available && b.isConfirmed) - Number(a.available && a.isConfirmed))
        .map((a) => a.identity);
      const xAccounts = accounts
        .filter((a) => a.platform === "TWITTER")
        .sort((a, b) => Number(b.available && b.isConfirmed) - Number(a.available && a.isConfirmed))
        .map((a) => a.identity);
      const unconfirmed = accounts
        .filter((a) => (a.platform === "INSTAGRAM" || a.platform === "TIKTOK" || a.platform === "TWITTER") && !a.isConfirmed)
        .map((a) => {
          const p = a.platform === "INSTAGRAM" ? "IG" : a.platform === "TIKTOK" ? "TikTok" : "X";
          return `${p} @${a.identity}`;
        });

      if (!accountsWarning && unconfirmed.length > 0) {
        accountsWarning = `Confirmation requise (1er J'aime) : ${unconfirmed.join(", ")}`;
      }
      return {
        healthy: true,
        servicesCount: services.length,
        supportedServicesCount: supported.length,
        accountsCount: accounts.length,
        instagramAccounts: igAccounts,
        tiktokAccounts: ttAccounts,
        twitterAccounts: xAccounts,
        unconfirmedAccounts: unconfirmed,
        accountsWarning,
        errorMessage: null
      };
    } catch (e) {
      return {
        healthy: true,
        errorMessage: e.message || "Erreur de connexion PR.social."
      };
    }
  }

  return {
    sanitizeToken,
    normalizeAccountIdentity,
    normalizeSocialUrl,
    checkHealth,
    fetchServices,
    fetchAccounts,
    fetchAccountsConfirm,
    fetchAccountLimits,
    getOrder,
    checkOrder,
    ignoreOrder,
    cancelOrder,
    testConnection
  };
})();
