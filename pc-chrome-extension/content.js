/**
 * Script exécuté dans la fenêtre dédiée Instagram / TikTok pour réaliser
 * un clic Follow / Like réel, humanisé et vérifié après clic.
 */
(() => {
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const rand = (min, max) => Math.floor(Math.random() * (max - min + 1)) + min;

  function norm(text) {
    return String(text || "")
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .replace(/[\u2018\u2019\u201A\u201B\u02BC\u00B4`]/g, "'")
      .replace(/\u00a0/g, " ")
      .toLowerCase()
      .replace(/\s+/g, " ")
      .trim();
  }

  function isVisible(el) {
    if (!el || !el.getBoundingClientRect) return false;
    const rect = el.getBoundingClientRect();
    if (rect.width < 12 || rect.height < 12) return false;
    const style = window.getComputedStyle(el);
    return style.visibility !== "hidden" && style.display !== "none" && Number(style.opacity || 1) > 0.05;
  }

  function getClickable(el) {
    if (!el) return null;
    return el.closest('button, [role="button"], a[role="button"]') || el;
  }

  async function dismissPopups() {
    const dismissLabels = new Set([
      "plus tard",
      "pas maintenant",
      "not now",
      "non merci",
      "no thanks",
      "ignorer",
      "fermer",
      "close",
      "refuser les cookies optionnels",
      "decline optional cookies",
      "autoriser tous les cookies",
      "accept all cookies",
      "accepter tout"
    ]);
    const buttons = Array.from(document.querySelectorAll('button, [role="button"]')).filter(isVisible);
    for (const btn of buttons) {
      const label = norm(btn.innerText || btn.getAttribute("aria-label"));
      if (dismissLabels.has(label)) {
        try {
          btn.click();
          await sleep(rand(450, 800));
          return true;
        } catch (_) {
          // ignore
        }
      }
    }
    return false;
  }

  async function humanClick(el) {
    if (!el) return false;
    try {
      el.scrollIntoView({ block: "center", inline: "center", behavior: "instant" });
    } catch (_) {
      // ignore
    }
    await sleep(rand(140, 260));
    const rect = el.getBoundingClientRect();
    if (rect.width < 6 || rect.height < 6) return false;
    const x = Math.max(2, Math.min(window.innerWidth - 2, rect.left + rect.width * (0.35 + Math.random() * 0.3)));
    const y = Math.max(2, Math.min(window.innerHeight - 2, rect.top + rect.height * (0.35 + Math.random() * 0.3)));
    const opts = { bubbles: true, cancelable: true, view: window, clientX: x, clientY: y, button: 0 };
    try {
      el.dispatchEvent(new PointerEvent("pointerover", opts));
      el.dispatchEvent(new MouseEvent("mouseover", opts));
      await sleep(rand(60, 140));
      el.dispatchEvent(new PointerEvent("pointerdown", opts));
      el.dispatchEvent(new MouseEvent("mousedown", opts));
      await sleep(rand(55, 130));
      el.dispatchEvent(new PointerEvent("pointerup", opts));
      el.dispatchEvent(new MouseEvent("mouseup", opts));
    } catch (_) {
      // Fallback au clic direct
    }
    if (typeof el.click === "function") {
      el.click();
    } else {
      el.dispatchEvent(new MouseEvent("click", opts));
    }
    return true;
  }

  function detectPageIssue() {
    const href = String(window.location.href || "").toLowerCase();
    const bodyText = norm(document.body?.innerText || "").slice(0, 3500);

    if (
      href.includes("/accounts/login") ||
      href.includes("/login/") ||
      href.includes("tiktok.com/login") ||
      href.includes("/i/flow/login") ||
      href.includes("x.com/login") ||
      href.includes("twitter.com/login") ||
      href.includes("/challenge/")
    ) {
      return { status: "LOGIN_REQUIRED", reason: "login_required" };
    }

    if (
      bodyText.includes("reessayez plus tard") ||
      bodyText.includes("try again later") ||
      bodyText.includes("action bloquee") ||
      bodyText.includes("action blocked") ||
      bodyText.includes("nous limitons la frequence") ||
      bodyText.includes("we limit how often") ||
      bodyText.includes("trop vite") ||
      bodyText.includes("too fast") ||
      bodyText.includes("temporairement bloque")
    ) {
      return { status: "RATE_LIMITED", reason: "action_blocked_or_too_fast" };
    }

    if (
      bodyText.includes("desole, cette page n'est pas disponible") ||
      bodyText.includes("sorry, this page isn't available") ||
      bodyText.includes("ce lien que vous avez suivi") ||
      bodyText.includes("page introuvable") ||
      bodyText.includes("page not found") ||
      bodyText.includes("couldn't find this account") ||
      bodyText.includes("impossible de trouver ce compte") ||
      bodyText.includes("this account is private") ||
      bodyText.includes("ce compte est prive") ||
      bodyText.includes("video currently unavailable") ||
      bodyText.includes("video indisponible") ||
      bodyText.includes("contenu supprime") ||
      bodyText.includes("content isn't available") ||
      bodyText.includes("cette publication n'est plus disponible") ||
      bodyText.includes("post isn't available") ||
      bodyText.includes("this post is unavailable") ||
      bodyText.includes("this account doesn't exist") ||
      bodyText.includes("ce compte n'existe pas") ||
      bodyText.includes("this page doesn't exist") ||
      bodyText.includes("ce post est indisponible") ||
      bodyText.includes("compte suspendu") ||
      bodyText.includes("account suspended")
    ) {
      return { status: "IGNORABLE", reason: "unavailable_or_private" };
    }

    const hasPwdInput = Boolean(document.querySelector('input[name="password"], input[type="password"]'));
    const hasProfileControls = Boolean(
      document.querySelector('header button, [data-e2e="follow-button"], [data-e2e="user-follow-button"], [data-e2e="like-icon"], [data-testid$="-follow"], [data-testid$="-unfollow"], [data-testid="like"], [data-testid="unlike"]')
    );
    if (hasPwdInput && !hasProfileControls) {
      return { status: "LOGIN_REQUIRED", reason: "login_required" };
    }

    return null;
  }

  function findFollowStateAndButton(platform) {
    const alreadyLabels = new Set([
      "suivi",
      "suivie",
      "suivi(e)",
      "abonnee",
      "abonne",
      "abonne(e)",
      "following",
      "requested",
      "demande envoyee",
      "demande",
      "amis",
      "friends"
    ]);
    const followLabels = new Set([
      "suivre",
      "follow",
      "s'abonner",
      "s abonner",
      "suivre en retour",
      "follow back"
    ]);

    if (platform === "TWITTER") {
      const xScope = document.querySelector('[data-testid="primaryColumn"]') || document.body;
      const xUnfollow = xScope.querySelector('[data-testid$="-unfollow"]');
      if (xUnfollow && isVisible(xUnfollow)) {
        const rect = xUnfollow.getBoundingClientRect();
        if (rect.top < window.innerHeight * 0.72) {
          return { alreadyDone: true, button: null };
        }
      }
      const xFollow = Array.from(xScope.querySelectorAll('[data-testid$="-follow"]')).find((btn) => {
        if (!isVisible(btn)) return false;
        const rect = btn.getBoundingClientRect();
        return rect.top < window.innerHeight * 0.75 && !btn.closest('[aria-label*="Who to follow" i], [aria-label*="Suggestions" i]');
      });
      if (xFollow) {
        const label = norm(xFollow.innerText || xFollow.getAttribute("aria-label"));
        if (alreadyLabels.has(label) || label.startsWith("following") || label.startsWith("abonne")) {
          return { alreadyDone: true, button: null };
        }
        return { alreadyDone: false, button: xFollow };
      }
    }

    if (platform === "TIKTOK") {
      const ttBtn = document.querySelector(
        '[data-e2e="follow-button"], [data-e2e="user-follow-button"], [data-e2e="browse-follow"]'
      );
      if (ttBtn && isVisible(ttBtn)) {
        const label = norm(ttBtn.innerText || ttBtn.getAttribute("aria-label"));
        if (alreadyLabels.has(label) || label.startsWith("unfollow") || label.startsWith("ne plus suivre")) {
          return { alreadyDone: true, button: null };
        }
        if (followLabels.has(label) || label.includes("follow") || label.includes("suivre") || label.includes("abonn")) {
          return { alreadyDone: false, button: ttBtn };
        }
        return { alreadyDone: false, button: ttBtn };
      }
    }

    const headerScope =
      document.querySelector("header") ||
      document.querySelector("main") ||
      document.body;
    const scopeBtns = Array.from(
      headerScope.querySelectorAll('button, [role="button"]')
    ).filter(isVisible);
    const pool = scopeBtns.length
      ? scopeBtns
      : Array.from(document.querySelectorAll('button, [role="button"], a[role="button"]')).filter(isVisible);

    // 1. Cherche le bouton d'abonnement actif dans l'en-tête
    for (const btn of pool) {
      const rect = btn.getBoundingClientRect();
      if (rect.top > window.innerHeight * 0.78 || rect.height > 72) continue;
      const label = norm(btn.innerText || btn.textContent || btn.getAttribute("aria-label"));
      if (!label || label.length > 32) continue;
      if (
        label.includes("message") ||
        label.includes("contacter") ||
        label.includes("partager") ||
        label.includes("share") ||
        label.includes("suggestion")
      ) {
        continue;
      }
      if (followLabels.has(label)) {
        return { alreadyDone: false, button: btn };
      }
    }

    // 2. Sinon vérifie si déjà abonné
    for (const btn of pool) {
      const rect = btn.getBoundingClientRect();
      if (rect.top > window.innerHeight * 0.72 || rect.height > 72) continue;
      const label = norm(btn.innerText || btn.textContent || btn.getAttribute("aria-label"));
      if (alreadyLabels.has(label)) {
        return { alreadyDone: true, button: null };
      }
    }

    return { alreadyDone: false, button: null };
  }

  function findLikeStateAndButton(platform) {
    if (platform === "TWITTER") {
      const articles = Array.from(document.querySelectorAll('article[data-testid="tweet"]')).filter(isVisible);
      const statusMatch = String(window.location.href || "").match(/\/status\/(\d+)/i);
      const statusId = statusMatch ? statusMatch[1] : "";
      const mainTweet =
        (statusId && articles.find((a) => a.querySelector(`a[href*="/status/${statusId}"]`))) ||
        articles[0] ||
        document.body;
      const xUnlike = mainTweet.querySelector('[data-testid="unlike"]');
      if (xUnlike && isVisible(xUnlike)) {
        return { alreadyDone: true, button: null };
      }
      const xLike = mainTweet.querySelector('[data-testid="like"]');
      if (xLike && isVisible(xLike)) {
        return { alreadyDone: false, button: getClickable(xLike) };
      }
    }

    if (platform === "TIKTOK") {
      const ttLike = document.querySelector(
        '[data-e2e="like-icon"], [data-e2e="browse-like-icon"], [data-e2e="feed-like-icon"]'
      );
      if (ttLike && isVisible(ttLike)) {
        const btn = getClickable(ttLike);
        const pressed = btn.getAttribute("aria-pressed");
        if (pressed === "true") return { alreadyDone: true, button: null };
        const aria = norm(btn.getAttribute("aria-label") || ttLike.getAttribute("aria-label") || "");
        if (aria.includes("unlike") || aria.includes("retirer") || aria.includes("je n'aime plus")) {
          return { alreadyDone: true, button: null };
        }
        return { alreadyDone: false, button: btn };
      }
    }

    // Instagram : cibler en priorité le cœur principal du post / reel (pas les petits cœurs de commentaires)
    const scope =
      document.querySelector("article") ||
      document.querySelector("main") ||
      document.body;
    const getAccessibleLabel = (el) => {
      const aria = el.getAttribute("aria-label");
      if (aria) return norm(aria);
      if (el.tagName && el.tagName.toLowerCase() === "svg") {
        const titleEl = el.querySelector("title");
        if (titleEl && titleEl.textContent) return norm(titleEl.textContent);
      }
      return "";
    };

    const candidates = Array.from(
      scope.querySelectorAll('svg, button[aria-label], div[role="button"][aria-label]')
    ).filter(isVisible);

    const unlikeLabels = new Set(["je n'aime plus", "unlike", "retirer le j'aime"]);
    const likeLabels = new Set(["j'aime", "like"]);

    // 1. Vérifier d'abord le grand cœur "Je n'aime plus" / "Unlike"
    for (const el of candidates) {
      const rect = el.getBoundingClientRect();
      if (rect.width < 18 || rect.height < 18 || rect.width > 56 || rect.height > 56) continue;
      if (el.closest("ul")) continue; // Exclut les commentaires sur Instagram
      const aria = getAccessibleLabel(el);
      if (unlikeLabels.has(aria)) {
        return { alreadyDone: true, button: null };
      }
    }

    // 2. Chercher le grand cœur "J'aime" / "Like" (hors commentaires)
    let fallbackBtn = null;
    for (const el of candidates) {
      const rect = el.getBoundingClientRect();
      if (rect.width < 18 || rect.height < 18 || rect.width > 56 || rect.height > 56) continue;
      if (el.closest("ul")) continue;
      const aria = getAccessibleLabel(el);
      if (
        likeLabels.has(aria) ||
        aria.startsWith("j'aime la video") ||
        aria.startsWith("like video") ||
        aria.startsWith("j'aime cette publication")
      ) {
        const clickable = getClickable(el);
        if (clickable) {
          // Privilégie la taille standard d'un cœur principal (20–56px)
          if (rect.width >= 20 && rect.height >= 20) {
            return { alreadyDone: false, button: clickable };
          }
          if (!fallbackBtn) fallbackBtn = clickable;
        }
      }
    }

    return { alreadyDone: false, button: fallbackBtn };
  }

  async function runTask(task) {
    if (window.__prSocialBusy) {
      return { status: "IGNORABLE", reason: "tab_busy" };
    }
    window.__prSocialBusy = true;
    try {
      const platform = task.platform;
      const isLike = task.taskKind === "LIKE";
      const finder = () =>
        isLike ? findLikeStateAndButton(platform) : findFollowStateAndButton(platform);

      // Attente progressive du rendu SPA (React/Next hydration)
      for (let i = 0; i < 18; i++) {
        await sleep(rand(700, 1000));
        await dismissPopups();
        const issue = detectPageIssue();
        if (issue) return issue;
        const probe = finder();
        if (probe.alreadyDone || probe.button) break;
      }

      const preIssue = detectPageIssue();
      if (preIssue) return preIssue;

      // Délai d'observation humain
      await sleep(isLike ? rand(1800, 3400) : rand(1100, 2200));

      const state = finder();
      if (state.alreadyDone) {
        await sleep(rand(700, 1400));
        return { status: "COMPLETED", note: "already_done" };
      }
      if (!state.button) {
        return { status: "IGNORABLE", reason: "button_not_found" };
      }

      const clicked = await humanClick(state.button);
      if (!clicked) {
        return { status: "IGNORABLE", reason: "click_failed" };
      }

      // Vérifie que l'action a bien été enregistrée dans l'interface avant de valider /check
      let confirmed = false;
      for (let checkIdx = 0; checkIdx < 4; checkIdx++) {
        await sleep(rand(650, 950));
        const postIssue = detectPageIssue();
        if (postIssue) return postIssue;
        const after = finder();
        if (after.alreadyDone) {
          confirmed = true;
          break;
        }
        // Si une popup est apparue, la fermer et re-tester
        if (checkIdx === 1) {
          await dismissPopups();
        }
      }

      if (!confirmed) {
        return { status: "IGNORABLE", reason: "click_not_confirmed" };
      }

      // Petit scroll humain optionnel après abonnement
      if (!isLike && Math.random() < 0.45) {
        window.scrollBy({ top: rand(120, 280), behavior: "smooth" });
        await sleep(rand(600, 1300));
      } else {
        await sleep(rand(600, 1200));
      }

      return { status: "COMPLETED", note: "clicked_confirmed" };
    } finally {
      window.__prSocialBusy = false;
    }
  }

  window.__prSocialRunTask = runTask;
})();
