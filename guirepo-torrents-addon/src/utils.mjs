const TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb";
export const USER_AGENT =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

export const DEFAULT_TRACKERS = [
  "udp://tracker.opentrackr.org:1337/announce",
  "http://tracker.opentrackr.org:1337/announce",
  "udp://open.stealth.si:80/announce",
  "udp://tracker.torrent.eu.org:451/announce",
  "udp://open.demonii.com:1337/announce",
  "udp://exodus.desync.com:6969/announce",
  "udp://tracker.qu.ax:6969/announce",
  "udp://open.tracker.cl:1337/announce",
  "udp://explodie.org:6969/announce",
  "udp://tracker.dler.org:6969/announce",
  "udp://tracker.bittor.pw:1337/announce",
  "udp://tracker.tiny-vps.com:6969/announce",
  "udp://tracker.theoks.net:6969/announce",
  "udp://tracker.dump.cl:6969/announce",
  "https://tracker.gbitt.info:443/announce",
  "https://tracker.tamersunion.org:443/announce"
];

const DEAD_TRACKER_RE = /(?:9\.rarbg\.|tracker\.coppersurfer\.tk|torrent\.gresille\.org|glotorrents\.pw|tracker\.piratepublic\.com|tracker\.leechers-paradise\.org)/i;

const metaCache = new Map();
const META_TTL_MS = 15 * 60 * 1000;

export function decodeHtmlEntities(str = "") {
  return String(str)
    .replace(/&amp;/g, "&")
    .replace(/&quot;/g, '"')
    .replace(/&#0*39;|&apos;/g, "'")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&nbsp;|\u00a0/g, " ")
    .replace(/&#(\d+);/g, (_, n) => String.fromCharCode(Number(n)))
    .replace(/&#x([0-9a-fA-F]+);/g, (_, h) => String.fromCharCode(parseInt(h, 16)));
}

export function stripTags(html = "") {
  return decodeHtmlEntities(String(html).replace(/<[^>]+>/g, " "))
    .replace(/\s+/g, " ")
    .trim();
}

export function normalizeText(raw = "") {
  return String(raw)
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .replace(/\s+/g, " ")
    .trim();
}

export function base32ToHex(base32) {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  const clean = String(base32 || "").toUpperCase().replace(/[^A-Z2-7]/g, "");
  let bits = 0;
  let value = 0;
  let hex = "";
  for (let i = 0; i < clean.length; i++) {
    const idx = alphabet.indexOf(clean[i]);
    if (idx === -1) return null;
    value = (value << 5) | idx;
    bits += 5;
    if (bits >= 8) {
      bits -= 8;
      hex += ((value >>> bits) & 0xff).toString(16).padStart(2, "0");
    }
  }
  return hex.length === 40 ? hex.toLowerCase() : null;
}

export function parseMagnet(rawMagnet) {
  const decoded = decodeHtmlEntities(String(rawMagnet || "").trim());
  const btihMatch = /xt=urn:btih:([A-Za-z0-9]{32,40})/i.exec(decoded);
  if (!btihMatch) return null;

  let hash = btihMatch[1];
  if (hash.length === 32 && /^[A-Z2-7]{32}$/i.test(hash)) {
    hash = base32ToHex(hash);
  } else if (hash.length === 40 && /^[0-9a-f]{40}$/i.test(hash)) {
    hash = hash.toLowerCase();
  } else {
    return null;
  }
  if (!hash) return null;

  let displayName = "";
  const dnMatch = /[?&]dn=([^&]+)/i.exec(decoded);
  if (dnMatch) {
    try {
      displayName = decodeURIComponent(dnMatch[1].replace(/\+/g, " ")).trim();
    } catch {
      displayName = dnMatch[1].trim();
    }
  }

  // Put verified live trackers FIRST, then append non-dead trackers from the magnet link
  const trackers = new Set(DEFAULT_TRACKERS);
  const trRegex = /[?&]tr=([^&]+)/gi;
  let m;
  while ((m = trRegex.exec(decoded)) !== null) {
    if (trackers.size >= 24) break;
    try {
      const tr = decodeURIComponent(m[1]).trim();
      if (
        (tr.startsWith("udp://") || tr.startsWith("http://") || tr.startsWith("https://")) &&
        !DEAD_TRACKER_RE.test(tr)
      ) {
        trackers.add(tr);
      }
    } catch {
      // ignore malformed tracker
    }
  }

  const xlMatch = /[?&]xl=(\d+)/i.exec(decoded);
  const exactLength = xlMatch ? Number(xlMatch[1]) || 0 : 0;

  const sources = [...trackers].map((t) => `tracker:${t}`);
  sources.push(`dht:${hash}`);

  return { infoHash: hash, displayName, exactLength, sources };
}

export function detectQuality(text = "") {
  const t = String(text);
  let res = "SD";
  let rank = 1;
  if (/\b(2160p|4k|uhd)\b/i.test(t)) {
    res = "4K";
    rank = 4;
  } else if (/\b1080p\b/i.test(t)) {
    res = "1080p";
    rank = 3;
  } else if (/\b720p\b/i.test(t)) {
    res = "720p";
    rank = 2;
  } else if (/\b(480p|dvdrip|hdcam|camrip|telesync|hdts)\b/i.test(t)) {
    res = /\b(hdcam|camrip|telesync|hdts)\b/i.test(t) ? "CAM" : "480p";
    rank = 0;
  }

  const tags = [];
  if (/\b(hdr10\+?|hdr|dv|dovi|dolby\.?vision)\b/i.test(t)) tags.push("HDR");
  if (/\b(remux)\b/i.test(t)) tags.push("REMUX");
  else if (/\b(bluray|blu-ray|bdrip|brrip)\b/i.test(t)) tags.push("BluRay");
  else if (/\b(web-dl|webdl|webrip)\b/i.test(t)) tags.push("WEB-DL");
  if (/\b(x265|h\.?265|hevc)\b/i.test(t)) tags.push("HEVC");
  else if (/\b(av1)\b/i.test(t)) tags.push("AV1");

  return { res, rank, tags };
}

export function detectAudio(text = "", { assumePtBr = false } = {}) {
  const raw = String(text);
  const t = normalizeText(raw);
  const badges = [];
  let isPtBr = false;

  const isForeignNonPt = /\b(hindi|tamil|telugu|punjabi|malayalam|kannada|bengali|marathi|urdu|katmoviehd|vegamovies|bollyflix|hdhub4u|dual\s*latino|esp\s*lat|latino|castellano)\b/.test(t);
  const hasPtSignal =
    assumePtBr ||
    /\b(dublado|dublada|nacional|pt\s*br|ptbr|portugues|brazilian|brrip.*dual|bludv|comandotorrents|comando|filmes\s*torrent|torrentdosfilmes|lapumia|redecanais)\b/.test(t) ||
    /dual\s*[áa]udio/i.test(raw) && /[áãéíóúç]/i.test(raw);

  if (/\b(tri\s*audio|triaudio)\b/.test(t) && !isForeignNonPt && hasPtSignal) {
    badges.push("🇧🇷 Tri-Áudio");
    isPtBr = true;
  } else if (/\b(dual\s*audio|dualaudio|dual)\b/.test(t) && !isForeignNonPt && hasPtSignal) {
    badges.push("🇧🇷 Dual Áudio");
    isPtBr = true;
  } else if (/\b(dublado|dublada|nacional|pt\s*br|ptbr|portugues|brazilian)\b/.test(t) && !isForeignNonPt) {
    badges.push("🇧🇷 Dublado");
    isPtBr = true;
  } else if (/\b(dual\s*audio|dualaudio)\b/.test(t)) {
    badges.push("Dual Audio");
  }

  if (/\b(legendado|legendada)\b/.test(t)) {
    badges.push("Legendado");
  }
  if (!isPtBr && /\b(multi)\b/.test(t)) {
    badges.push("Multi");
  }
  if (/\b(5\s*1|ddp5\s*1|dd5\s*1|ac3|atmos|dts)\b/.test(t)) {
    badges.push("5.1");
  }

  return { badges, isPtBr };
}

export async function fetchWithTimeout(url, options = {}, timeoutMs = 9000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    return await fetch(url, {
      redirect: "follow",
      ...options,
      headers: {
        "User-Agent": USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language": "pt-BR,pt;q=0.9,en;q=0.8",
        ...(options.headers || {})
      },
      signal: controller.signal
    });
  } finally {
    clearTimeout(timer);
  }
}

export async function fetchTmdbMeta(imdbId, type) {
  const key = `${type}:${imdbId}`;
  const cached = metaCache.get(key);
  if (cached && Date.now() - cached.ts < META_TTL_MS) return cached.data;

  const urls = [
    `https://api.themoviedb.org/3/find/${encodeURIComponent(imdbId)}?api_key=${TMDB_API_KEY}&external_source=imdb_id&language=pt-BR`,
    `https://brflix.lat/tmdb-cached/find/${encodeURIComponent(imdbId)}?external_source=imdb_id&language=pt-BR`
  ];

  for (const url of urls) {
    try {
      const resp = await fetchWithTimeout(url, {
        headers: { Accept: "application/json" }
      }, 6000);
      if (!resp.ok) continue;
      const json = await resp.json();
      const arr = type === "series"
        ? (json.tv_results?.length ? json.tv_results : json.movie_results)
        : (json.movie_results?.length ? json.movie_results : json.tv_results);
      const item = arr?.[0];
      if (!item) continue;

      const ptTitle = (item.title || item.name || "").trim();
      const origTitle = (item.original_title || item.original_name || ptTitle).trim();
      const dateStr = item.release_date || item.first_air_date || "";
      const year = /^\d{4}/.test(dateStr) ? Number(dateStr.slice(0, 4)) : null;

      const data = { imdbId, ptTitle, origTitle, year, tmdbId: item.id };
      metaCache.set(key, { ts: Date.now(), data });
      return data;
    } catch {
      // try next mirror
    }
  }
  return null;
}

export function pad2(n) {
  return String(Number(n)).padStart(2, "0");
}

export function titleSimilarity(a, b) {
  const na = normalizeText(a);
  const nb = normalizeText(b);
  if (!na || !nb) return 0;
  if (na === nb) return 1.0;
  if (na.includes(nb) || nb.includes(na)) {
    const ratio = Math.min(na.length, nb.length) / Math.max(na.length, nb.length);
    return Math.max(0.78, ratio);
  }
  const tokensA = new Set(na.split(" ").filter((w) => w.length > 1 || /^\d+$/.test(w)));
  const tokensB = new Set(nb.split(" ").filter((w) => w.length > 1 || /^\d+$/.test(w)));
  if (!tokensA.size || !tokensB.size) return 0;
  let hits = 0;
  for (const t of tokensA) if (tokensB.has(t)) hits++;
  return (2 * hits) / (tokensA.size + tokensB.size);
}
