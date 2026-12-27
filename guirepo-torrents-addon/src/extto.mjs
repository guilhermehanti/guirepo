import {
  detectAudio,
  detectQuality,
  fetchWithTimeout,
  normalizeText,
  pad2,
  parseMagnet,
  stripTags
} from "./utils.mjs";

const BASE_URL = "https://extto.org";

function parseExttoRows(html) {
  const rows = [];
  const trRegex = /<tr[^>]*>([\s\S]*?)<\/tr>/gi;
  let m;
  while ((m = trRegex.exec(html)) !== null) {
    const tr = m[1];
    const magnetMatch = /href="(magnet:\?xt=urn:btih:[^"]+)"/i.exec(tr);
    if (!magnetMatch) continue;

    const parsed = parseMagnet(magnetMatch[1]);
    if (!parsed) continue;

    const titleMatch = /class="torrent-title-link"[^>]*>([\s\S]*?)<\/a>/i.exec(tr);
    const title = stripTags(titleMatch?.[1] || parsed.displayName);
    if (!title) continue;

    const hrefMatch = /href="(\/post-detail\/[^"]+)"[^>]*class="torrent-title-link"|class="torrent-title-link"[^>]*href="(\/post-detail\/[^"]+)"/i.exec(tr);
    const detailUrl = hrefMatch?.[1] || hrefMatch?.[2] || null;

    const sizeMatch = /Size<\/span>\s*<span>([^<]+)<\/span>/i.exec(tr);
    const size = stripTags(sizeMatch?.[1] || "");

    const seedsMatch = /Seeds<\/span>\s*<span[^>]*>([^<]+)<\/span>/i.exec(tr);
    const seeds = parseInt(stripTags(seedsMatch?.[1] || "0").replace(/[^\d]/g, ""), 10) || 0;

    const leechsMatch = /Leechs<\/span>\s*<span[^>]*>([^<]+)<\/span>/i.exec(tr);
    const leechs = parseInt(stripTags(leechsMatch?.[1] || "0").replace(/[^\d]/g, ""), 10) || 0;

    const srcAlt = /class="source-link-tor"[^>]*>\s*<img[^>]+alt="([^"]+)"/i.exec(tr)?.[1] || "";

    rows.push({
      title,
      infoHash: parsed.infoHash,
      sources: parsed.sources,
      size,
      seeds,
      leechs,
      trackerSite: srcAlt,
      detailUrl
    });
  }
  return rows;
}

function matchesSeriesTitle(prefix, target) {
  if (!prefix || !target) return false;
  const cleanPrefix = prefix.replace(/\b(?:19|20)\d{2}\b/g, " ").replace(/\s+/g, " ").trim();
  if (!cleanPrefix) return false;
  if (cleanPrefix === target) return true;
  if (cleanPrefix.startsWith(`${target} `)) {
    const rest = cleanPrefix.slice(target.length + 1).trim();
    // Allow short country/edition suffix like "us", "uk", "au", "remastered", "complete"
    if (/^(?:us|uk|au|ca|br|pt|complete|remastered|uncut|extended)$/.test(rest)) return true;
  }
  const a = new Set(cleanPrefix.split(" ").filter((w) => w.length > 1));
  const b = new Set(target.split(" ").filter((w) => w.length > 1));
  if (!a.size || !b.size) return false;
  let inter = 0;
  for (const w of a) if (b.has(w)) inter++;
  const union = new Set([...a, ...b]).size;
  return inter / union >= 0.75;
}

function classifySeriesRow(title, meta, season, episode, fromImdb = false) {
  const norm = normalizeText(title);
  const s = Number(season);
  const e = Number(episode);
  const s2 = pad2(s);
  const e2 = pad2(e);

  // Verify title matches show name for browse results (prevents unrelated browse noise)
  if (!fromImdb && meta) {
    const origNorm = normalizeText(meta.origTitle || "");
    const ptNorm = normalizeText(meta.ptTitle || "");
    const prefix = norm.split(/\bs\d{1,2}|\bseason\s*\d|\b\d{1,2}x\d{1,2}/)[0].trim();
    const ok = matchesSeriesTitle(prefix, origNorm) || matchesSeriesTitle(prefix, ptNorm);
    if (!ok) return null;
  }

  // Exact single episode: S01E01 or 1x01
  const exactEp = new RegExp(`\\b(?:s0?${s}e0?${e}|${s}x0?${e})\\b`, "i");
  const epRange = new RegExp(`\\bs0?${s}e0?(\\d+)[\\s-]+(?:e)?0?(\\d+)\\b`, "i").exec(norm);
  if (epRange) {
    const a = Number(epRange[1]);
    const b = Number(epRange[2]);
    if (e >= a && e <= b) return { match: true, isExactEp: a === b, isPack: b > a };
    return null;
  }
  if (exactEp.test(norm)) {
    // Reject if another episode is explicitly bound (already handled range above)
    return { match: true, isExactEp: true, isPack: false };
  }

  // Reject other explicit episodes
  if (/\bs\d{1,2}e\d{1,2}\b|\b\d{1,2}x\d{1,2}\b/i.test(norm)) return null;

  // Season range pack: S01-S05 or Season 1-5
  const sRange = /\b(?:s0?(\d+)\s*[-to]+\s*s?0?(\d+)|season\s*0?(\d+)\s*[-to]+\s*0?(\d+))\b/i.exec(norm);
  if (sRange) {
    const a = Number(sRange[1] || sRange[3]);
    const b = Number(sRange[2] || sRange[4]);
    if (s >= a && s <= b) return { match: true, isExactEp: false, isPack: true };
    return null;
  }

  // Exact season pack: S01 / Season 1 / Season 01
  if (new RegExp(`\\b(?:s${s2}|season\\s*0?${s})\\b`, "i").test(norm)) {
    return { match: true, isExactEp: false, isPack: true };
  }

  return null;
}

function toStremioStream(row, extraTag = "") {
  const quality = detectQuality(row.title);
  const audio = detectAudio(`${row.title} ${row.trackerSite || ""}`);
  const metaParts = [
    `👤 ${row.seeds}`,
    row.size ? `💾 ${row.size}` : null,
    audio.badges.length ? audio.badges.join(" • ") : null,
    quality.tags.length ? quality.tags.join(" ") : null,
    extraTag || null,
    row.trackerSite ? `🌐 ${row.trackerSite}` : null
  ].filter(Boolean);

  return {
    sourceSite: "ExtTo",
    infoHash: row.infoHash,
    sources: row.sources,
    name: `ExtTo\n${quality.res}`,
    description: `${row.title}\n${metaParts.join(" | ")}`,
    qualityRank: quality.rank,
    isPtBr: audio.isPtBr,
    seeders: row.seeds,
    isPack: Boolean(row.isPack),
    isExactEp: Boolean(row.isExactEp),
    detailUrl: row.detailUrl || null,
    behaviorHints: {
      bingeGroup: `extto-${quality.res}`
    }
  };
}

export async function searchExtto(meta, imdbId, type, season, episode) {
  const seen = new Map();
  const hashMeta = new Map();

  if (type === "movie") {
    try {
      const resp = await fetchWithTimeout(`${BASE_URL}/imdb-detail/${encodeURIComponent(imdbId)}/`, {}, 8500);
      if (resp.ok) {
        const html = await resp.text();
        for (const row of parseExttoRows(html)) {
          if (!hashMeta.has(row.infoHash)) hashMeta.set(row.infoHash, { detailUrl: row.detailUrl, seeds: row.seeds, size: row.size });
          if (!seen.has(row.infoHash)) seen.set(row.infoHash, row);
        }
      }
    } catch {
      // fallback to browse below
    }

    if (seen.size === 0 && meta?.origTitle) {
      try {
        const q = `${meta.origTitle} ${meta.year || ""}`.trim();
        const resp = await fetchWithTimeout(`${BASE_URL}/browse/?q=${encodeURIComponent(q)}`, {}, 8500);
        if (resp.ok) {
          const html = await resp.text();
          for (const row of parseExttoRows(html)) {
            if (!hashMeta.has(row.infoHash)) hashMeta.set(row.infoHash, { detailUrl: row.detailUrl, seeds: row.seeds, size: row.size });
            if (!seen.has(row.infoHash)) seen.set(row.infoHash, row);
          }
        }
      } catch {
        // ignore
      }
    }

    const rows = [...seen.values()];
    const active = rows.filter((r) => r.seeds > 0);
    const list = (active.length ? active : rows)
      .map((r) => toStremioStream(r))
      .sort((a, b) => {
        if (a.isPtBr !== b.isPtBr) return a.isPtBr ? -1 : 1;
        if (b.qualityRank !== a.qualityRank) return b.qualityRank - a.qualityRank;
        return b.seeders - a.seeders;
      })
      .slice(0, 18);

    return { streams: list, hashMeta };
  }

  // TV Series: run episode browse + IMDB season packs in parallel
  const s2 = pad2(season);
  const e2 = pad2(episode);
  const tasks = [
    fetchWithTimeout(`${BASE_URL}/imdb-detail/${encodeURIComponent(imdbId)}/`, {}, 8500)
      .then((r) => (r.ok ? r.text() : ""))
      .catch(() => "")
  ];

  if (meta?.origTitle) {
    const epQuery = `${meta.origTitle} S${s2}E${e2}`;
    tasks.push(
      fetchWithTimeout(`${BASE_URL}/browse/?q=${encodeURIComponent(epQuery)}`, {}, 8500)
        .then((r) => (r.ok ? r.text() : ""))
        .catch(() => "")
    );
  }

  const pages = await Promise.all(tasks);
  for (let i = 0; i < pages.length; i++) {
    const html = pages[i];
    if (!html) continue;
    const fromImdb = i === 0;
    for (const row of parseExttoRows(html)) {
      if (!hashMeta.has(row.infoHash)) hashMeta.set(row.infoHash, { detailUrl: row.detailUrl, seeds: row.seeds, size: row.size });
      const cls = classifySeriesRow(row.title, meta, season, episode, fromImdb);
      if (!cls) continue;
      const existing = seen.get(row.infoHash);
      if (!existing || (cls.isExactEp && !existing.isExactEp) || row.seeds > existing.seeds) {
        seen.set(row.infoHash, { ...row, ...cls });
      }
    }
  }

  const rows = [...seen.values()];
  const active = rows.filter((r) => r.seeds > 0);
  const list = (active.length ? active : rows)
    .map((r) => toStremioStream(r, r.isPack ? "📦 Pack" : ""))
    .sort((a, b) => {
      if (a.isPtBr !== b.isPtBr) return a.isPtBr ? -1 : 1;
      if (a.isExactEp !== b.isExactEp) return a.isExactEp ? -1 : 1;
      if (b.qualityRank !== a.qualityRank) return b.qualityRank - a.qualityRank;
      return b.seeders - a.seeders;
    })
    .slice(0, 18);

  return { streams: list, hashMeta };
}
