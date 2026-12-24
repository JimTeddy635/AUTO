(() => {
  const OWNER = "JimTeddy635";
  const REPO = "AUTO";
  const API_URL = `https://api.github.com/repos/${OWNER}/${REPO}/releases/latest`;
  const RELEASES_PAGE = `https://github.com/${OWNER}/${REPO}/releases`;
  const SOURCE_ZIP = `https://github.com/${OWNER}/${REPO}/archive/refs/heads/main.zip`;

  const el = (id) => document.getElementById(id);

  let latestApkUrl = RELEASES_PAGE;
  let latestExtUrl = SOURCE_ZIP;
  let toastTimer = null;

  function formatSize(bytes) {
    const n = Number(bytes || 0);
    if (!Number.isFinite(n) || n <= 0) return "";
    if (n < 1024 * 1024) return `${Math.max(1, Math.round(n / 1024))} Ko`;
    return `${(n / (1024 * 1024)).toFixed(1)} Mo`;
  }

  function formatCount(count) {
    const n = Number(count || 0);
    if (!Number.isFinite(n) || n < 0) return "—";
    return n.toLocaleString("fr-FR");
  }

  function formatDateFr(iso) {
    if (!iso) return "";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return "";
    return d.toLocaleDateString("fr-FR", {
      day: "2-digit",
      month: "long",
      year: "numeric"
    });
  }

  function showToast(message) {
    const toast = el("toast");
    if (!toast) return;
    toast.textContent = message;
    toast.classList.add("is-visible");
    window.clearTimeout(toastTimer);
    toastTimer = window.setTimeout(() => {
      toast.classList.remove("is-visible");
    }, 2400);
  }

  async function copyToClipboard(text, okMessage) {
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(text);
      } else {
        const input = document.createElement("textarea");
        input.value = text;
        input.setAttribute("readonly", "");
        input.style.position = "fixed";
        input.style.opacity = "0";
        document.body.appendChild(input);
        input.select();
        document.execCommand("copy");
        document.body.removeChild(input);
      }
      showToast(okMessage);
    } catch (_) {
      showToast("Impossible de copier automatiquement");
    }
  }

  function setStatus(kind, text) {
    const pill = el("releaseStatus");
    if (!pill) return;
    pill.className = `status-pill ${kind}`;
    el("releaseStatusText").textContent = text;
  }

  function showNotice(templateText) {
    const box = el("releaseNotice");
    if (!box) return;
    box.textContent = "";
    const parts = templateText.split("__LINK__");
    box.appendChild(document.createTextNode(parts[0]));
    if (parts.length > 1) {
      const a = document.createElement("a");
      a.href = RELEASES_PAGE;
      a.target = "_blank";
      a.rel = "noopener noreferrer";
      a.textContent = "GitHub Releases";
      box.appendChild(a);
      box.appendChild(document.createTextNode(parts[1]));
    }
    box.classList.remove("hidden");
  }

  function initSpotlight() {
    const cards = document.querySelectorAll(".spotlight-card");
    cards.forEach((card) => {
      card.addEventListener("pointermove", (e) => {
        const rect = card.getBoundingClientRect();
        card.style.setProperty("--mx", `${e.clientX - rect.left}px`);
        card.style.setProperty("--my", `${e.clientY - rect.top}px`);
      });
    });
  }

  function initTabs() {
    const buttons = document.querySelectorAll(".tab-btn");
    const panels = document.querySelectorAll(".tab-panel");
    buttons.forEach((btn) => {
      btn.addEventListener("click", () => {
        const targetId = btn.getAttribute("aria-controls");
        buttons.forEach((b) => {
          const active = b === btn;
          b.classList.toggle("is-active", active);
          b.setAttribute("aria-selected", active ? "true" : "false");
        });
        panels.forEach((panel) => {
          panel.classList.toggle("is-active", panel.id === targetId);
        });
      });
    });
  }

  function initReveal() {
    const targets = document.querySelectorAll(".reveal");
    if (!("IntersectionObserver" in window)) {
      targets.forEach((t) => t.classList.add("is-visible"));
      return;
    }
    const observer = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            entry.target.classList.add("is-visible");
            observer.unobserve(entry.target);
          }
        });
      },
      { threshold: 0.08 }
    );
    targets.forEach((t) => observer.observe(t));
  }

  function initCopyButtons() {
    const copyApkBtn = el("copyApkBtn");
    const copyExtBtn = el("copyExtBtn");
    if (copyApkBtn) {
      copyApkBtn.addEventListener("click", () => {
        copyToClipboard(latestApkUrl, "Lien APK copié dans le presse-papiers");
      });
    }
    if (copyExtBtn) {
      copyExtBtn.addEventListener("click", () => {
        copyToClipboard(latestExtUrl, "Lien de l’extension copié");
      });
    }
  }

  async function loadLatestRelease() {
    const apkBtn = el("apkDownloadBtn");
    const heroApkBtn = el("heroApkBtn");
    const extBtn = el("extDownloadBtn");
    const apkMeta = el("apkMeta");
    const extMeta = el("extMeta");

    try {
      const res = await fetch(API_URL, {
        headers: { Accept: "application/vnd.github+json" }
      });

      if (!res.ok) {
        setStatus("is-warn", "Aucune release publique détectée");
        el("statVersion").textContent = "En attente";
        el("statDownloads").textContent = "—";
        apkBtn.href = RELEASES_PAGE;
        apkBtn.classList.remove("is-disabled");
        apkBtn.removeAttribute("aria-disabled");
        el("apkBtnLabel").textContent = "Ouvrir GitHub Releases";
        el("heroApkLabel").textContent = "Voir les versions";
        extBtn.href = SOURCE_ZIP;
        latestApkUrl = RELEASES_PAGE;
        latestExtUrl = SOURCE_ZIP;
        showNotice(
          res.status === 404
            ? "Aucune version .apk publiée pour le moment. Dès que la compilation automatique sur GitHub se termine, le téléchargement direct s’active ici dans __LINK__."
            : "Impossible de vérifier automatiquement la dernière version. Ouvre __LINK__ pour accéder aux fichiers."
        );
        return;
      }

      const release = await res.json();
      const assets = Array.isArray(release.assets) ? release.assets : [];
      const tag = release.tag_name || release.name || "latest";
      const pubDate = formatDateFr(release.published_at);
      const totalDownloads = assets.reduce((sum, a) => sum + Number(a.download_count || 0), 0);

      el("navVersionBadge").textContent = tag;
      el("statVersion").textContent = tag;
      el("statDownloads").textContent = formatCount(totalDownloads);

      const apkAsset = assets.find((a) => String(a.name || "").toLowerCase().endsWith(".apk"));
      const extAsset =
        assets.find((a) => {
          const n = String(a.name || "").toLowerCase();
          return n.endsWith(".zip") && (n.includes("chrome") || n.includes("ext") || n.includes("pr-social") || n.includes("pr.social"));
        }) || assets.find((a) => String(a.name || "").toLowerCase().endsWith(".zip"));

      if (apkAsset && apkAsset.browser_download_url) {
        latestApkUrl = apkAsset.browser_download_url;
        apkBtn.href = latestApkUrl;
        apkBtn.classList.remove("is-disabled");
        apkBtn.removeAttribute("aria-disabled");
        apkBtn.setAttribute("download", apkAsset.name);
        heroApkBtn.href = latestApkUrl;
        heroApkBtn.setAttribute("download", apkAsset.name);
        const sizeStr = formatSize(apkAsset.size);
        el("apkBtnLabel").textContent = sizeStr ? `Télécharger l’APK (${sizeStr})` : "Télécharger l’APK Android";
        el("heroApkLabel").textContent = sizeStr ? `Télécharger l’APK • ${sizeStr}` : "Télécharger l’APK";
        apkMeta.textContent = `${tag} • Android 7.0+ • ${sizeStr || "APK complet"}`;
        el("statSize").textContent = sizeStr || "Universel";
        el("apkFootMeta").textContent = `${formatCount(apkAsset.download_count)} téléchargement(s) • Fichier ${apkAsset.name}`;
        setStatus("is-ready", `Version ${tag} prête au téléchargement direct`);
      } else {
        latestApkUrl = release.html_url || RELEASES_PAGE;
        apkBtn.href = latestApkUrl;
        apkBtn.classList.remove("is-disabled");
        apkBtn.removeAttribute("aria-disabled");
        el("apkBtnLabel").textContent = "Voir les fichiers sur GitHub";
        setStatus("is-warn", `Release ${tag} sans fichier .apk`);
        showNotice(
          "Une release existe mais ne contient pas encore de fichier .apk. Ajoutez AutoClick-Video.apk dans __LINK__ pour activer le téléchargement direct en 1 clic."
        );
      }

      if (extAsset && extAsset.browser_download_url) {
        latestExtUrl = extAsset.browser_download_url;
        extBtn.href = latestExtUrl;
        extBtn.setAttribute("download", extAsset.name);
        const extSize = formatSize(extAsset.size);
        el("extBtnLabel").textContent = extSize ? `Télécharger l’extension (${extSize})` : "Télécharger l’extension (.zip)";
        extMeta.textContent = `${tag} • Chrome Manifest V3${extSize ? ` • ${extSize}` : ""}`;
        el("extFootMeta").textContent = `${formatCount(extAsset.download_count)} téléchargement(s) • Chrome, Brave, Edge & Arc`;
      } else {
        latestExtUrl = SOURCE_ZIP;
        extBtn.href = SOURCE_ZIP;
      }

      if (release.body && String(release.body).trim()) {
        el("changelogTag").textContent = tag;
        el("changelogContent").textContent = String(release.body).trim();
        el("releaseNotesBox").classList.remove("hidden");
      }

      if (pubDate) {
        el("releaseDateLabel").textContent = `Publiée le ${pubDate} • ${tag}`;
      }
    } catch (_) {
      setStatus("is-warn", "Connexion GitHub indisponible");
      apkBtn.href = RELEASES_PAGE;
      apkBtn.classList.remove("is-disabled");
      apkBtn.removeAttribute("aria-disabled");
      el("apkBtnLabel").textContent = "Ouvrir GitHub Releases";
      extBtn.href = SOURCE_ZIP;
      latestApkUrl = RELEASES_PAGE;
      latestExtUrl = SOURCE_ZIP;
      showNotice(
        "Impossible de joindre GitHub pour le moment. Vous pouvez accéder directement à __LINK__."
      );
    }
  }

  initSpotlight();
  initTabs();
  initReveal();
  initCopyButtons();
  loadLatestRelease();
})();
