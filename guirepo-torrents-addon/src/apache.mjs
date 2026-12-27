import {
  decodeHtmlEntities,
  detectAudio,
  detectQuality,
  fetchWithTimeout,
  normalizeText,
  pad2,
  parseMagnet,
  stripTags,
  titleSimilarity
} from "./utils.mjs";

const BASE_URL = "https://apachetorrents.com";

// Short-lived cache of recent listings from homepage + /series/ or /filmes/
// (ApacheTorrents' own search index lags behind brand-new posts by days!)
const RECENT_CACHE = new Map();
const RECENT_TTL_MS = 10 * 60 * 1000;

function slugifyTitle(title) {
  return normalizeText(title).replace(/\s+/g, "-");
}

function extractSearchCandidates(html) {
  const map = new Map();

  // 1. Parse JSON-LD ItemList (contains exact @type Movie/TVSeries, name, copyrightYear)
  const ldRegex = /<script[^>]+type="application\/ld\+json"[^>]*>([\s\S]*?)<\/script>/gi;
  let lm;
  while ((lm = ldRegex.exec(html)) !== null) {
    try {
      const parsed = JSON.parse(lm[1]);
      const items = parsed?.itemListElement || parsed?.mainEntity?.itemListElement || [];
      if (!Array.isArray(items)) continue;
      for (const entry of items) {
        const item = entry?.item || entry;
        const url = item?.url || entry?.url;
        if (!url || !/^https:\/\/apachetorrents\.com\/[a-z0-9-]+-baixar-torrent\/$/i.test(url)) continue;
        const slug = /\/([a-z0-9-]+-baixar-torrent)\/$/i.exec(url)?.[1];
        if (!slug) continue;
        const ldType = String(item?.["@type"] || "").toLowerCase();
        const ldYear = Number(item?.copyrightYear || item?.datePublished?.slice?.(0, 4)) || null;
        const name = decodeHtmlEntities(item?.name || entry?.name || "");
        map.set(url, {
          url,
          slug,
          label: name,
          ldType: ldType === "tvseries" ? "series" : ldType === "movie" ? "movie" : null,
          ldYear
        });
      }
    } catch {
      // ignore malformed json-ld block
    }
  }

  // 2. Parse <h2 class="capa-titulo"><a ...>Title (Filme de 2026)</a></h2> (richest label)
  const h2Regex = /<h2[^>]*class="[^"]*capa-titulo[^"]*"[^>]*>\s*<a[^>]+href="(https:\/\/apachetorrents\.com\/([a-z0-9-]+-baixar-torrent)\/)"[^>]*>([\s\S]*?)<\/a>/gi;
  let m;
  while ((m = h2Regex.exec(html)) !== null) {
    const url = m[1];
    const slug = m[2];
    const label = stripTags(m[3]);
    const existing = map.get(url);
    if (existing) {
      if (label) existing.label = label;
    } else {
      map.set(url, { url, slug, label, ldType: null, ldYear: null });
    }
  }

  // 3. Fallback: any remaining baixar-torrent links with visible text or title
  const linkRegex = /<a[^>]+href="(https:\/\/apachetorrents\.com\/([a-z0-9-]+-baixar-torrent)\/)"[^>]*>([\s\S]*?)<\/a>/gi;
  while ((m = linkRegex.exec(html)) !== null) {
    const url = m[1];
    if (map.has(url)) continue;
    const slug = m[2];
    const rawText = stripTags(m[3]);
    const titleAttr = /title="([^"]+)"/i.exec(m[0])?.[1];
    const label = decodeHtmlEntities(rawText || titleAttr || slug.replace(/-baixar-torrent$/, "").replace(/-/g, " "));
    map.set(url, { url, slug, label, ldType: null, ldYear: null });
  }

  return [...map.values()];
}

async function getRecentCandidates(type) {
  const key = type === "series" ? "series" : "movie";
  const cached = RECENT_CACHE.get(key);
  if (cached && Date.now() - cached.ts < RECENT_TTL_MS) return cached.items;

  const urls = type === "series"
    ? [`${BASE_URL}/`, `${BASE_URL}/series/`]
    : [`${BASE_URL}/`, `${BASE_URL}/filmes/`];

  const pages = await Promise.all(
    urls.map((u) =>
      fetchWithTimeout(u, {}, 5500)
        .then((r) => (r.ok ? r.text() : ""))
        .catch(() => "")
    )
  );

  const merged = new Map();
  for (const html of pages) {
    if (!html) continue;
    for (const c of extractSearchCandidates(html)) {
      if (!merged.has(c.url)) merged.set(c.url, c);
    }
  }

  const items = [...merged.values()];
  RECENT_CACHE.set(key, { ts: Date.now(), items });
  return items;
}

function cleanApacheSlug(slug) {
  return slug
    .replace(/-baixar-torrent$/i, "")
    .replace(/-(?:dublado|dublada|legendado|legendada|dual-audio|tri-audio|4k|uhd|1080p|720p|imax|open-matte|cam|hdcam|camrip|web-dl|bluray|remux|completa|completo|todos-os-filmes|versao-do-cinema|versao-de-cinema|versao-estendida)+$/gi, "")
    .replace(/-(?:cam|hdcam|4k|uhd|1080p|720p|dublado|dublada|legendado|legendada|dual-audio)(?=-|$)/gi, "")
    .replace(/-/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

function matchesSeasonSlug(slug, label, season) {
  const text = normalizeText(`${slug} ${label}`);
  // Match multi-season packs like "1 ate 5 temporada" or "1 a 5 temporada"
  const rangeMatch = /\b(\d+)\s*(?:ate|a|-)\s*(\d+)\s*(?:a\s*)?temporada/.exec(text);
  if (rangeMatch) {
    const start = Number(rangeMatch[1]);
    const end = Number(rangeMatch[2]);
    if (season >= start && season <= end) return 2;
  }
  // Match specific season like "1a temporada", "1 temporada", "temporada 1", "s01"
  const exactRe = new RegExp(`\\b(?:0?${season}a?\\s*temporada|temporada\\s*0?${season}|s0?${season})\\b`);
  if (exactRe.test(text)) return 3;
  // If another explicit season is mentioned, reject
  if (/\b\d+a?\s*temporada\b|\btemporada\s*\d+\b/.test(text)) return -1;
  return 1;
}

function extractCardMediaInfo(cand) {
  const label = cand.label || "";
  const slug = cand.slug || "";
  const norm = normalizeText(`${label} ${slug}`);
  const isBookOrGame =
    /\(\s*(?:livro|ebook|hq|quadrinho|jogo|game|software|programa|musica|album)\b|todos-os-livros/i.test(label) ||
    /todos-os-livros/.test(slug);
  const isCardMovie = /\(\s*filme\s+de\s+(\d{4})/i.exec(label);
  const isCardSeries = /\(\s*s[eé]rie\s+de\s+(\d{4})/i.exec(label);
  const isCardAnime = /\(\s*anime\s+de\s+(\d{4})/i.exec(label);
  const yearRange = /\b((?:19|20)\d{2})\s*\/\s*((?:19|20)\d{2})\b/.exec(label);
  const cardYear =
    Number(isCardMovie?.[1] || isCardSeries?.[1] || isCardAnime?.[1] || cand.ldYear || 0) || null;
  const yearStart = yearRange ? Number(yearRange[1]) : cardYear;
  const yearEnd = yearRange ? Number(yearRange[2]) : cardYear;
  const hasSeasonWord = /\b\d*a?-?temporada\b|\btemporada\b|\bepisodio\b|\bs0?\d{1,2}\b/i.test(norm);

  const isMovie = Boolean(isCardMovie || (cand.ldType === "movie" && !hasSeasonWord));
  const isSeries = Boolean(isCardSeries || isCardAnime || cand.ldType === "series" || hasSeasonWord);

  return {
    isBookOrGame,
    isMovie,
    isSeries,
    cardYear,
    yearStart,
    yearEnd
  };
}

function scoreCandidate(cand, meta, type, season) {
  const card = extractCardMediaInfo(cand);
  if (card.isBookOrGame) return -1;

  // Strict media-type separation
  if (type === "movie" && card.isSeries) return -1;
  if (type === "series") {
    if (card.isMovie && !card.isSeries) return -1;
    if (!card.isSeries) return -1;
  }

  // Year verification when available
  const metaYear = Number(meta.year) || 0;
  let yearBonus = 0;
  if (metaYear && card.cardYear) {
    if (type === "movie") {
      const inRange = card.yearStart && card.yearEnd && metaYear >= card.yearStart - 1 && metaYear <= card.yearEnd + 1;
      if (!inRange && Math.abs(card.cardYear - metaYear) > 2) return -1;
      if (card.cardYear === metaYear) yearBonus = 0.15;
    } else if (type === "series") {
      // Later-season posts (e.g. S08 of a 2011 show labeled "Série de 2019") have cardYear >= metaYear,
      // while a post published before the show existed (e.g. 2021 vs 2026) cannot be this series!
      if (card.cardYear < metaYear - 2) return -1;
      if (Number(season) === 1 && card.cardYear > metaYear + 5) return -1;
      if (card.cardYear === metaYear) yearBonus = 0.12;
    }
  }

  const slugClean = cleanApacheSlug(cand.slug)
    .replace(/\b\d+a?\s*temporada\b/gi, " ")
    .replace(/\s+/g, " ")
    .trim();
  const labelClean = (cand.label || "")
    .replace(/\([^)]*\)/g, " ")
    .replace(/\b(?:baixar|download|torrent|dublado|dublada|legendado|legendada|dual\s*[aá]udio|tri\s*[aá]udio|1080p|720p|4k|uhd|hd|cam|hdcam|camrip|completo|completa|\d+a?\s*temporada)\b/gi, " ")
    .replace(/\s+/g, " ")
    .trim();

  const targets = [meta.ptTitle, meta.origTitle].filter(Boolean);
  let sim = 0;
  for (const t of targets) {
    sim = Math.max(sim, titleSimilarity(slugClean, t), titleSimilarity(labelClean, t));
  }
  if (sim < 0.58) return -1;

  sim += yearBonus;

  if (type === "series") {
    const seasonScore = matchesSeasonSlug(cand.slug, cand.label, season);
    if (seasonScore < 0) return -1;
    sim += seasonScore * 0.12;
  }

  // Prefer single movie over "todos-os-filmes" packs
  if (type === "movie" && /todos-os-filmes|colecao|trilogia/i.test(cand.slug)) {
    sim -= 0.25;
  }

  return sim;
}

function episodeMatchesBlock(descText, season, episode) {
  const norm = normalizeText(descText);
  const ep = Number(episode);
  const s = Number(season);
  const s2 = pad2(s);

  // If the block explicitly specifies a season number (e.g. "2a temporada" or "temporada 3"), it MUST match our season
  const explicitSeasons = [...norm.matchAll(/\b0?(\d+)a?\s*temporada\b|\btemporada\s*0?(\d+)\b/g)]
    .map((m) => Number(m[1] || m[2]));
  if (explicitSeasons.length > 0 && !explicitSeasons.includes(s)) {
    return { match: false, isPack: false };
  }

  // Full season pack (always valid for matching season)
  if (/\b(temporada\s*completa|completa|todos\s*os\s*episodios|pack)\b/.test(norm)) {
    return { match: true, isPack: true };
  }

  // S01E01 format
  const sxe = new RegExp(`\\bs0?${s}e0?${ep}\\b`, "i");
  if (sxe.test(norm)) return { match: true, isPack: false };

  // Reject other explicit SxxExx
  if (/\bs\d{1,2}e\d{1,2}\b/i.test(norm)) return { match: false, isPack: false };

  // "01º E 02º EPISÓDIO" or "EPISÓDIO 01" or "EP 01 AO 04"
  const epRange = /\b0?(\d+)\s*(?:o|º)?\s*(?:e|a|ao|-)\s*0?(\d+)\s*(?:o|º)?\s*episodio/.exec(norm);
  if (epRange) {
    const a = Number(epRange[1]);
    const b = Number(epRange[2]);
    if (ep >= a && ep <= b) return { match: true, isPack: b > a };
    return { match: false, isPack: false };
  }

  const singleEp = /\b(?:episodio|ep)\s*0?(\d+)\b|\b0?(\d+)\s*(?:o|º)?\s*episodio\b/.exec(norm);
  if (singleEp) {
    const found = Number(singleEp[1] || singleEp[2]);
    return { match: found === ep, isPack: false };
  }

  // If no explicit episode number, treat as season pack if S<season> or temporada is mentioned
  if (new RegExp(`\\b(s${s2}|${s}a?\\s*temporada)\\b`).test(norm)) {
    return { match: true, isPack: true };
  }

  // Otherwise include as fallback
  return { match: true, isPack: true };
}

function parseDetailPage(html, pageUrl, imdbId, type, season, episode) {
  // Verify IMDB ID if page embeds one
  const pageImdb = /imdb\.com\/title\/(tt\d+)/i.exec(html)?.[1]?.toLowerCase();
  if (pageImdb && imdbId && pageImdb !== imdbId.toLowerCase()) {
    return [];
  }

  const pageTitle = stripTags(/<h1[^>]*>([\s\S]*?)<\/h1>/i.exec(html)?.[1] || /<title>([\s\S]*?)<\/title>/i.exec(html)?.[1] || "");

  // Extract size info from page metadata if present (e.g. "Tamanho: 2.4 GB")
  const pageSizeMatch = /tamanho[^<\d]{0,20}(\d+(?:[.,]\d+)?\s*(?:GB|MB))/i.exec(stripTags(html));
  const pageSize = pageSizeMatch ? pageSizeMatch[1].replace(",", ".") : null;

  const streams = [];
  const seenHashes = new Set();

  // Split download blocks or scan paragraphs containing magnet links
  const dlStart = html.indexOf('id="download"');
  const section = dlStart >= 0 ? html.slice(dlStart) : html;

  let currentVersion = "";
  const tokenRegex = /<p[^>]*class="[^"]*download-versao[^"]*"[^>]*>([\s\S]*?)<\/p>|<p[^>]*class="[^"]*download-desc[^"]*"[^>]*>([\s\S]*?)<\/p>|<a[^>]+href="(magnet:\?xt=urn:btih:[^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
  let m;
  while ((m = tokenRegex.exec(section)) !== null) {
    if (m[1]) {
      currentVersion = stripTags(m[1]);
      continue;
    }

    const blockHtml = m[2] || m[0];
    const magnetMatches = [...blockHtml.matchAll(/href="(magnet:\?xt=urn:btih:[^"]+)"/gi)];
    if (!magnetMatches.length && m[3]) {
      magnetMatches.push([m[0], m[3]]);
    }
    if (!magnetMatches.length) continue;

    const descText = m[2] ? stripTags(m[2].replace(/<a[\s\S]*?<\/a>/gi, " ")) : stripTags(m[4] || "");
    const combinedMeta = `${currentVersion} ${descText} ${pageTitle}`;

    let epCheck = { match: true, isPack: false };
    if (type === "series") {
      epCheck = episodeMatchesBlock(descText || pageTitle, season, episode);
      if (!epCheck.match) continue;
    }

    for (const mm of magnetMatches) {
      const parsed = parseMagnet(mm[1]);
      if (!parsed || seenHashes.has(parsed.infoHash)) continue;
      seenHashes.add(parsed.infoHash);

      const fullText = `${combinedMeta} ${parsed.displayName}`;
      const quality = detectQuality(fullText);
      const audio = detectAudio(fullText, { assumePtBr: true });
      if (!audio.badges.length && /dublad/i.test(currentVersion)) {
        audio.badges.push("🇧🇷 Dublado");
        audio.isPtBr = true;
      } else if (!audio.badges.length && /legendad/i.test(currentVersion)) {
        audio.badges.push("Legendado");
      }

      const inlineSizeMatch = /\b(\d+(?:[.,]\d+)?\s*(?:GB|MB))\b/i.exec(descText);
      const inlineSize = inlineSizeMatch ? inlineSizeMatch[1].replace(",", ".") : null;
      const xlSize = parsed.exactLength > 10 * 1024 * 1024
        ? (parsed.exactLength >= 1024 ** 3
            ? `${(parsed.exactLength / 1024 ** 3).toFixed(2)} GB`
            : `${Math.round(parsed.exactLength / 1024 ** 2)} MB`)
        : null;
      const resolvedInlineSize = inlineSize || xlSize;
      const metaLine = [
        audio.badges.join(" • ") || "🇧🇷 PT-BR",
        quality.tags.join(" "),
        epCheck.isPack ? "📦 Pack" : null,
        resolvedInlineSize ? `💾 ${resolvedInlineSize}` : null
      ].filter(Boolean).join(" | ");

      const displayTitle = descText || parsed.displayName || pageTitle;

      streams.push({
        sourceSite: "ApacheTorrents",
        infoHash: parsed.infoHash,
        sources: parsed.sources,
        name: `ApacheTorrents\n${quality.res}`,
        description: `${displayTitle}\n${metaLine}`,
        qualityRank: quality.rank,
        isPtBr: audio.isPtBr || true,
        isPack: Boolean(epCheck.isPack),
        isExactEp: type === "series" ? !epCheck.isPack : false,
        hasExactSize: Boolean(resolvedInlineSize),
        pageSizeFallback: pageSize,
        seeders: 100, // ApacheTorrents does not expose seeder counts on HTML; prioritize PT-BR sources
        behaviorHints: {
          bingeGroup: `apache-${quality.res}-${audio.isPtBr ? "ptbr" : "leg"}`
        }
      });
    }
  }

  // Only apply generic page-level size when the page has a single torrent (multi-quality pages have different sizes per magnet!)
  if (streams.length === 1 && !streams[0].hasExactSize && streams[0].pageSizeFallback) {
    streams[0].description += ` | 💾 ${streams[0].pageSizeFallback}`;
  }

  return streams;
}

export async function searchApache(meta, imdbId, type, season, episode) {
  if (!meta) return [];

  const queries = [];
  const addQ = (q) => {
    const clean = String(q || "").trim();
    if (clean.length >= 2 && !queries.some((x) => x.toLowerCase() === clean.toLowerCase())) {
      queries.push(clean);
    }
  };
  addQ(meta.ptTitle);
  const ptBase = meta.ptTitle?.split(/[:–-]/)[0]?.trim();
  if (ptBase && ptBase.length >= 3) addQ(ptBase);
  addQ(meta.origTitle);

  const allCandidates = new Map();

  // Merge recent homepage + category listings (catches new releases not yet indexed by Apache's search)
  const [recentItems, searchResults] = await Promise.all([
    getRecentCandidates(type).catch(() => []),
    Promise.all(
      queries.slice(0, 2).map((q) =>
        fetchWithTimeout(`${BASE_URL}/index.php?busca=${encodeURIComponent(q)}`, {}, 7000)
          .then((r) => (r.ok ? r.text() : ""))
          .then((html) => (html ? extractSearchCandidates(html) : []))
          .catch(() => [])
      )
    )
  ]);

  for (const cand of [...recentItems, ...searchResults.flat()]) {
    if (!allCandidates.has(cand.url)) {
      allCandidates.set(cand.url, cand);
    }
  }

  let ranked = [...allCandidates.values()]
    .map((c) => ({ ...c, score: scoreCandidate(c, meta, type, season) }))
    .filter((c) => c.score >= 0.58)
    .sort((a, b) => b.score - a.score)
    .slice(0, 3);

  // Fallback: probe deterministic slug if search + recent cache missed it
  if (!ranked.length) {
    const baseSlugs = [...new Set([slugifyTitle(meta.ptTitle), slugifyTitle(meta.origTitle)].filter(Boolean))];
    const probeUrls = [];
    for (const s of baseSlugs.slice(0, 2)) {
      if (type === "series" && season) {
        probeUrls.push(`${BASE_URL}/${s}-${season}a-temporada-baixar-torrent/`);
        probeUrls.push(`${BASE_URL}/${s}-${season}-temporada-baixar-torrent/`);
      } else {
        probeUrls.push(`${BASE_URL}/${s}-baixar-torrent/`);
      }
    }
    ranked = probeUrls.slice(0, 3).map((url) => ({ url, score: 0.7 }));
  }

  const detailResults = await Promise.allSettled(
    ranked.map(async (cand) => {
      const resp = await fetchWithTimeout(cand.url, {}, 7500);
      if (!resp.ok) return [];
      const html = await resp.text();
      return parseDetailPage(html, cand.url, imdbId, type, season, episode);
    })
  );

  const streams = [];
  const seen = new Set();
  for (const r of detailResults) {
    if (r.status !== "fulfilled") continue;
    for (const s of r.value) {
      if (seen.has(s.infoHash)) continue;
      seen.add(s.infoHash);
      streams.push(s);
    }
  }

  return streams.sort((a, b) => b.qualityRank - a.qualityRank);
}
