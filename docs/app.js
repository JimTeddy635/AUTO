(() => {
  const OWNER = "JimTeddy635";
  const REPO = "AUTO";
  const API_URL = `https://api.github.com/repos/${OWNER}/${REPO}/releases/latest`;
  const RELEASES_PAGE = `https://github.com/${OWNER}/${REPO}/releases`;
  const SOURCE_ZIP = `https://github.com/${OWNER}/${REPO}/archive/refs/heads/main.zip`;

  const el = (id) => document.getElementById(id);

  function formatMb(bytes) {
    const n = Number(bytes || 0);
    if (!Number.isFinite(n) || n <= 0) return "";
    if (n < 1024 * 1024) return `${Math.max(1, Math.round(n / 1024))} Ko`;
    return `${(n / (1024 * 1024)).toFixed(1)} Mo`;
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

  function setStatus(kind, text) {
    const pill = el("releaseStatus");
    pill.className = `status-pill ${kind}`;
    el("releaseStatusText").textContent = text;
  }

  function showNotice(htmlText) {
    const box = el("releaseNotice");
    box.textContent = "";
    const parts = htmlText.split("__LINK__");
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

  async function loadLatestRelease() {
    const apkBtn = el("apkDownloadBtn");
    const extBtn = el("extDownloadBtn");
    const apkMeta = el("apkMeta");
    const extMeta = el("extMeta");

    try {
      const res = await fetch(API_URL, {
        headers: { Accept: "application/vnd.github+json" }
      });

      if (!res.ok) {
        setStatus("is-warn", "Aucune release publique détectée");
        apkBtn.href = RELEASES_PAGE;
        apkBtn.classList.remove("is-disabled");
        apkBtn.removeAttribute("aria-disabled");
        el("apkBtnLabel").textContent = "Ouvrir GitHub Releases";
        extBtn.href = SOURCE_ZIP;
        showNotice(
          res.status === 404
            ? "Le dépôt est encore privé ou aucune version .apk n'a encore été publiée. Dès que tu publies une version dans __LINK__ (ou lances l'action GitHub), le téléchargement direct s'active automatiquement ici."
            : "Impossible de vérifier automatiquement la dernière version. Ouvre __LINK__ pour télécharger directement."
        );
        return;
      }

      const release = await res.json();
      const assets = Array.isArray(release.assets) ? release.assets : [];
      const tag = release.tag_name || release.name || "latest";
      const pubDate = formatDateFr(release.published_at);

      const apkAsset = assets.find((a) => String(a.name || "").toLowerCase().endsWith(".apk"));
      const extAsset = assets.find((a) => {
        const n = String(a.name || "").toLowerCase();
        return n.endsWith(".zip") && (n.includes("chrome") || n.includes("ext") || n.includes("pr-social") || n.includes("pr.social"));
      }) || assets.find((a) => String(a.name || "").toLowerCase().endsWith(".zip"));

      if (apkAsset && apkAsset.browser_download_url) {
        apkBtn.href = apkAsset.browser_download_url;
        apkBtn.classList.remove("is-disabled");
        apkBtn.removeAttribute("aria-disabled");
        apkBtn.setAttribute("download", apkAsset.name);
        const sizeStr = formatMb(apkAsset.size);
        el("apkBtnLabel").textContent = sizeStr ? `Télécharger l’APK (${sizeStr})` : "Télécharger l’APK Android";
        apkMeta.textContent = `${tag} • Android 7.0+ • ${sizeStr || "APK complet"}`;
        setStatus("is-ready", `Version ${tag} prête au téléchargement`);
      } else {
        apkBtn.href = release.html_url || RELEASES_PAGE;
        apkBtn.classList.remove("is-disabled");
        apkBtn.removeAttribute("aria-disabled");
        el("apkBtnLabel").textContent = "Voir les fichiers sur GitHub";
        setStatus("is-warn", `Release ${tag} sans fichier .apk`);
        showNotice(
          "Une release existe mais ne contient pas encore de fichier .apk. Ajoute AutoClick-Video.apk dans __LINK__ pour activer le téléchargement direct en 1 clic."
        );
      }

      if (extAsset && extAsset.browser_download_url) {
        extBtn.href = extAsset.browser_download_url;
        extBtn.setAttribute("download", extAsset.name);
        const extSize = formatMb(extAsset.size);
        el("extBtnLabel").textContent = extSize ? `Télécharger l’extension (${extSize})` : "Télécharger l’extension (.zip)";
        extMeta.textContent = `${tag} • Chrome Manifest V3${extSize ? ` • ${extSize}` : ""}`;
      } else {
        extBtn.href = SOURCE_ZIP;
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
      showNotice(
        "Impossible de joindre GitHub pour le moment. Tu peux accéder directement à __LINK__."
      );
    }
  }

  loadLatestRelease();
})();
