import { decodeHtmlEntities, fetchWithTimeout, normalizeText, stripTags } from "./utils.mjs";

const TORRENT_CACHE = new Map();
const TORRENT_CACHE_TTL_MS = 30 * 60 * 1000;
const TORRENT_CACHE_MAX = 250;

const VIDEO_EXT_RE = /\.(mkv|mp4|avi|mov|m4v|ts|m2ts|webm|wmv|flv)$/i;
const IGNORE_VIDEO_RE = /\b(sample|trailer|preview|bonus|extra|extras|featurette|deleted|promo|comandotorrents\.com|bludv|torrentdosfilmes|wolverdon|vacatorrent)\b/i;

const utf8Decoder = new TextDecoder("utf-8", { fatal: false });
const asciiDecoder = new TextDecoder("ascii", { fatal: false });

function bytesToUtf8(u8) {
  return utf8Decoder.decode(u8);
}

function bytesToAscii(u8) {
  return asciiDecoder.decode(u8);
}

function findByte(u8, byteVal, from) {
  for (let i = from; i < u8.length; i++) {
    if (u8[i] === byteVal) return i;
  }
  return -1;
}

// Zero-dependency bencode decoder (works in both Node.js and Cloudflare Workers)
function bdecode(u8, offset = 0, depth = 0, rawDictKeys = false) {
  if (offset >= u8.length || depth > 20) throw new Error("Invalid bencode");
  const ch = u8[offset];

  if (ch === 0x69) {
    // Integer: i<num>e
    const end = findByte(u8, 0x65, offset + 1);
    if (end < 0) throw new Error("Unterminated int");
    return [Number(bytesToAscii(u8.subarray(offset + 1, end))), end + 1];
  }

  if (ch === 0x6c) {
    // List: l...e
    const arr = [];
    let pos = offset + 1;
    while (pos < u8.length && u8[pos] !== 0x65) {
      const [val, next] = bdecode(u8, pos, depth + 1, rawDictKeys);
      arr.push(val);
      pos = next;
    }
    if (pos >= u8.length) throw new Error("Unterminated list");
    return [arr, pos + 1];
  }

  if (ch === 0x64) {
    // Dict: d...e
    const obj = {};
    let pos = offset + 1;
    while (pos < u8.length && u8[pos] !== 0x65) {
      const [keyBytes, next1] = bdecode(u8, pos, depth + 1, rawDictKeys);
      const key = rawDictKeys && keyBytes.length === 20
        ? Array.from(keyBytes, (b) => b.toString(16).padStart(2, "0")).join("")
        : bytesToUtf8(keyBytes);
      // Skip large binary 'pieces' field quickly for speed/memory
      const [val, next2] = bdecode(u8, next1, depth + 1, rawDictKeys);
      if (key !== "pieces") {
        obj[key] = val;
      }
      pos = next2;
    }
    if (pos >= u8.length) throw new Error("Unterminated dict");
    return [obj, pos + 1];
  }

  // Byte string: <len>:<bytes>
  const colon = findByte(u8, 0x3a, offset);
  if (colon < 0) throw new Error("Invalid byte string");
  const len = Number(bytesToAscii(u8.subarray(offset, colon)));
  if (!Number.isFinite(len) || len < 0) throw new Error("Invalid length");
  const start = colon + 1;
  const end = start + len;
  if (end > u8.length) throw new Error("Truncated byte string");
  return [u8.subarray(start, end), end];
}

const SCRAPE_CACHE = new Map();
const SCRAPE_TTL_MS = 5 * 60 * 1000;

function hexToInfoHashQuery(hex) {
  let out = "";
  for (let i = 0; i < hex.length; i += 2) {
    out += `%${hex.slice(i, i + 2)}`;
  }
  return out;
}

// Live HTTP tracker scrape (pure HTTP — works on both Node.js and Cloudflare Workers!)
export async function scrapeLiveSeeders(hashes) {
  const result = new Map();
  const toFetch = [];
  const now = Date.now();

  for (const raw of hashes || []) {
    const h = String(raw || "").toLowerCase();
    if (!/^[a-f0-9]{40}$/.test(h)) continue;
    const cached = SCRAPE_CACHE.get(h);
    if (cached && now - cached.ts < SCRAPE_TTL_MS) {
      result.set(h, cached.data);
    } else if (!toFetch.includes(h)) {
      toFetch.push(h);
    }
  }

  if (!toFetch.length) return result;

  try {
    const qs = toFetch.slice(0, 20).map((h) => `info_hash=${hexToInfoHashQuery(h)}`).join("&");
    const resp = await fetchWithTimeout(
      `http://tracker.opentrackr.org:1337/scrape?${qs}`,
      { headers: { Accept: "*/*" } },
      3500
    );
    if (resp.ok) {
      const u8 = new Uint8Array(await resp.arrayBuffer());
      if (u8.length > 10 && u8[0] === 0x64) {
        const [decoded] = bdecode(u8, 0, 0, true);
        const filesMap = decoded?.files;
        if (filesMap && typeof filesMap === "object") {
          for (const [hashHex, stats] of Object.entries(filesMap)) {
            if (!/^[a-f0-9]{40}$/.test(hashHex) || !stats) continue;
            const data = {
              seeds: Number(stats.complete) || 0,
              leechers: Number(stats.incomplete) || 0,
              completed: Number(stats.downloaded) || 0
            };
            SCRAPE_CACHE.set(hashHex, { ts: now, data });
            result.set(hashHex, data);
          }
        }
      }
    }
  } catch {
    // non-fatal
  }

  return result;
}

export function formatBytes(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return "";
  const gb = bytes / (1024 * 1024 * 1024);
  if (gb >= 1) return `${gb.toFixed(2)} GB`;
  const mb = bytes / (1024 * 1024);
  return `${Math.round(mb)} MB`;
}

function parseHumanSize(str) {
  const m = /(\d+(?:[.,]\d+)?)\s*(TB|GB|MB|KB|bytes?|B)\b/i.exec(String(str || "").replace(/\u00a0/g, " "));
  if (!m) return 0;
  const val = parseFloat(m[1].replace(",", "."));
  if (!Number.isFinite(val)) return 0;
  const unit = m[2].toUpperCase();
  if (unit === "TB") return Math.round(val * 1024 ** 4);
  if (unit === "GB") return Math.round(val * 1024 ** 3);
  if (unit === "MB") return Math.round(val * 1024 ** 2);
  if (unit === "KB") return Math.round(val * 1024);
  return Math.round(val);
}

async function fetchExttoDetailFiles(detailUrl) {
  if (!detailUrl) return null;
  const fullUrl = detailUrl.startsWith("http") ? detailUrl : `https://extto.org${detailUrl}`;
  try {
    const resp = await fetchWithTimeout(fullUrl, {}, 6500);
    if (!resp.ok) return null;
    const html = await resp.text();
    const files = [];
    const trRe = /<tr[^>]*>([\s\S]*?)<\/tr>/gi;
    let m;
    while ((m = trRe.exec(html)) !== null) {
      const tr = m[1];
      const fileMatch = /class="[^"]*file-line-td[^"]*"[^>]*title="([^"]+)"/i.exec(tr);
      if (!fileMatch) continue;
      const fullPath = decodeHtmlEntities(fileMatch[1]).trim();
      const parts = fullPath.split(/[\\/]/).filter(Boolean);
      const name = parts[parts.length - 1] || fullPath;
      const sizeText = stripTags(tr.replace(/<td[^>]*file-line-td[\s\S]*?<\/td>/i, ""));
      const size = parseHumanSize(sizeText);
      files.push({
        idx: files.length,
        path: fullPath,
        name,
        size
      });
    }
    return files.length ? files : null;
  } catch {
    return null;
  }
}

export async function fetchTorrentFiles(infoHash, exttoDetailUrl = null) {
  const hash = String(infoHash || "").toLowerCase();
  if (!/^[a-f0-9]{40}$/.test(hash)) return null;

  const cached = TORRENT_CACHE.get(hash);
  if (cached && Date.now() - cached.ts < TORRENT_CACHE_TTL_MS) {
    // If previously missed without a detailUrl, allow retry when detailUrl is now available
    if (cached.files || !exttoDetailUrl) {
      return cached.files;
    }
  }

  let files = null;

  // 1. Primary: exact bencoded .torrent from itorrents.org (~20KB)
  try {
    const resp = await fetchWithTimeout(
      `https://itorrents.org/torrent/${hash.toUpperCase()}.torrent`,
      { headers: { Accept: "application/x-bittorrent,*/*" } },
      4500
    );
    if (resp.ok) {
      const ab = await resp.arrayBuffer();
      const u8 = new Uint8Array(ab);
      if (u8.length > 50 && u8[0] === 0x64) {
        const [decoded] = bdecode(u8);
        const info = decoded?.info;
        if (info && Array.isArray(info.files)) {
          files = info.files.map((f, idx) => {
            const parts = Array.isArray(f.path) ? f.path.map(bytesToUtf8) : [];
            const fullPath = parts.join("/");
            const name = parts[parts.length - 1] || fullPath;
            return {
              idx,
              path: fullPath,
              name,
              size: Number(f.length) || 0
            };
          });
        } else if (info && info.name) {
          const name = bytesToUtf8(info.name);
          files = [{ idx: 0, path: name, name, size: Number(info.length) || 0 }];
        }
      }
    }
  } catch {
    files = null;
  }

  // 2. Fallback (release-day torrents not yet on itorrents.org): ExtTo detail page file table
  if (!files && exttoDetailUrl) {
    files = await fetchExttoDetailFiles(exttoDetailUrl);
  }

  if (TORRENT_CACHE.size >= TORRENT_CACHE_MAX) {
    const firstKey = TORRENT_CACHE.keys().next().value;
    TORRENT_CACHE.delete(firstKey);
  }
  TORRENT_CACHE.set(hash, { ts: Date.now(), files });
  return files;
}

function fileMatchesSeasonEpisode(filePath, fileName, season, episode, singleSeasonContext) {
  const normPath = normalizeText(filePath);
  const normName = normalizeText(fileName);
  const s = Number(season);
  const e = Number(episode);

  // 1. Explicit S01E05 / S1E5 / 1x05 / S01E05E06 / S01E05-E06
  const exactSxe = new RegExp(`\\bs0?${s}\\s*e0?${e}(?!\\d)|\\b0?${s}x0?${e}(?!\\d)`, "i");
  if (exactSxe.test(normName) || exactSxe.test(normPath)) {
    return 3;
  }

  // Multi-episode range in single file (e.g., S01E04-E06)
  const sxeRange = new RegExp(`\\bs0?${s}e0?(\\d+)[\\s-]+e?0?(\\d+)\\b`, "i").exec(normName);
  if (sxeRange) {
    const a = Number(sxeRange[1]);
    const b = Number(sxeRange[2]);
    if (e >= a && e <= b) return 2;
    return 0;
  }

  // If file explicitly names a different SxxExx or NxNN, reject immediately
  if (/\bs\d{1,2}\s*e\d{1,2}\b|\b\d{1,2}x\d{1,2}\b/i.test(normName)) {
    return 0;
  }

  // Check if path specifies a different season folder
  const folderSeasons = [
    ...normPath.matchAll(/\b(?:season\s*0?(\d+)|s0?(\d+)|0?(\d+)a?\s*temporada|temporada\s*0?(\d+)|temp\s*0?(\d+))\b/gi)
  ].map((m) => Number(m[1] || m[2] || m[3] || m[4] || m[5]));
  if (folderSeasons.length > 0 && !folderSeasons.includes(s)) {
    return 0;
  }

  const seasonConfirmed = folderSeasons.includes(s) || singleSeasonContext;
  if (!seasonConfirmed) return 0;

  // 2. Episode-only patterns inside a season-confirmed folder/torrent
  const epOnly = [
    new RegExp(`\\b(?:ep|episodio|episode)\\s*0?${e}(?!\\d)`, "i"),
    new RegExp(`\\be0?${e}(?!\\d)`, "i"),
    new RegExp(`^0?${e}\\b`),
    new RegExp(`\\b-\\s*0?${e}\\b`)
  ];
  if (epOnly.some((re) => re.test(normName))) {
    return 2;
  }

  return 0;
}

export function findEpisodeFile(files, season, episode) {
  if (!Array.isArray(files) || !files.length) return null;

  const videos = files.filter((f) => VIDEO_EXT_RE.test(f.name));
  if (!videos.length) return null;

  const maxSize = Math.max(...videos.map((v) => v.size || 0));
  const candidates = videos.filter((v) => {
    if (maxSize > 80 * 1024 * 1024 && v.size > 0 && v.size < 25 * 1024 * 1024) return false;
    if (IGNORE_VIDEO_RE.test(v.name) && videos.length > 1) return false;
    return true;
  });
  const pool = candidates.length ? candidates : videos;

  // Detect whether torrent spans multiple seasons
  const distinctSeasons = new Set();
  for (const v of pool) {
    const np = normalizeText(v.path);
    for (const m of np.matchAll(/\bs0?(\d{1,2})\s*e\d{1,2}\b|\b0?(\d{1,2})a?\s*temporada\b|\bseason\s*0?(\d{1,2})\b/gi)) {
      distinctSeasons.add(Number(m[1] || m[2] || m[3]));
    }
  }
  const singleSeasonContext = distinctSeasons.size <= 1;

  let best = null;
  let bestScore = 0;
  for (const v of pool) {
    const score = fileMatchesSeasonEpisode(v.path, v.name, season, episode, singleSeasonContext);
    if (score > bestScore || (score > 0 && score === bestScore && v.size > (best?.size || 0))) {
      best = v;
      bestScore = score;
    }
  }

  return best;
}

export function findMainMovieFile(files) {
  if (!Array.isArray(files) || !files.length) return null;
  const videos = files.filter((f) => VIDEO_EXT_RE.test(f.name) && !IGNORE_VIDEO_RE.test(f.name));
  const pool = videos.length ? videos : files.filter((f) => VIDEO_EXT_RE.test(f.name));
  if (!pool.length) return null;
  return pool.reduce((a, b) => ((b.size || 0) > (a.size || 0) ? b : a));
}
