import { searchApache } from "./apache.mjs";
import { searchExtto } from "./extto.mjs";
import { fetchTorrentFiles, findEpisodeFile, findMainMovieFile, formatBytes, scrapeLiveSeeders } from "./torrentMeta.mjs";
import { fetchTmdbMeta } from "./utils.mjs";

export const MANIFEST = {
  id: "com.guirepo.torrents",
  version: "1.0.0",
  name: "GuiRepo Torrents",
  description: "Torrents PT-BR (ApacheTorrents) e Internacionais (ExtTo) para NuvioTV e Stremio",
  logo: "https://github.com/guilhermehanti.png",
  resources: ["stream"],
  types: ["movie", "series"],
  idPrefixes: ["tt"],
  catalogs: [],
  behaviorHints: {
    configurable: false,
    configurationRequired: false
  }
};

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
  "Access-Control-Allow-Headers": "*"
};

function jsonResponse(data, maxAge = 300) {
  return new Response(JSON.stringify(data), {
    status: 200,
    headers: {
      ...CORS_HEADERS,
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": `public, max-age=${maxAge}`
    }
  });
}

function landingHtml(origin) {
  const manifestUrl = `${origin}/manifest.json`;
  const stremioUrl = manifestUrl.replace(/^https?:\/\//, "stremio://");
  return `<!doctype html>
<html lang="pt-BR">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>GuiRepo Torrents Addon</title>
<style>
  body { font-family: system-ui, sans-serif; background: #11151c; color: #e8eef5; display: grid; place-items: center; min-height: 100vh; margin: 0; padding: 24px; }
  .card { max-width: 560px; width: 100%; background: #1a212d; border: 1px solid #2b3648; border-radius: 16px; padding: 28px; box-shadow: 0 12px 32px rgba(0,0,0,.35); }
  h1 { margin: 0 0 8px; font-size: 1.5rem; }
  p { color: #9fb0c7; line-height: 1.5; }
  code { display: block; background: #0d1117; border: 1px solid #2b3648; border-radius: 8px; padding: 12px; margin: 16px 0; word-break: break-all; color: #7dd3fc; }
  a.btn { display: inline-block; background: #2563eb; color: #fff; text-decoration: none; font-weight: 600; padding: 12px 20px; border-radius: 10px; }
</style>
</head>
<body>
  <div class="card">
    <h1>GuiRepo Torrents</h1>
    <p>Addon Stremio / NuvioTV com fontes de <strong>ApacheTorrents</strong> (PT-BR Dublado / Dual) e <strong>ExtTo</strong>.</p>
    <code>${manifestUrl}</code>
    <a class="btn" href="${stremioUrl}">Instalar no Stremio / Nuvio</a>
  </div>
</body>
</html>`;
}

function parseStreamId(rawId) {
  const clean = decodeURIComponent(rawId).replace(/\.json$/i, "");
  const parts = clean.split(":");
  const imdbId = parts[0];
  if (!/^tt\d{5,10}$/i.test(imdbId)) return null;
  const season = parts[1] ? Number(parts[1]) : null;
  const episode = parts[2] ? Number(parts[2]) : null;
  return { imdbId: imdbId.toLowerCase(), season, episode };
}

export async function getStreams(type, rawId) {
  const parsed = parseStreamId(rawId);
  if (!parsed) return [];
  const { imdbId, season, episode } = parsed;
  if (type === "series" && (!season || !episode)) return [];

  const meta = await fetchTmdbMeta(imdbId, type);

  const [apacheRes, exttoRes] = await Promise.allSettled([
    searchApache(meta, imdbId, type, season, episode),
    searchExtto(meta, imdbId, type, season, episode)
  ]);

  const apacheStreams = apacheRes.status === "fulfilled" ? apacheRes.value : [];
  const exttoOut = exttoRes.status === "fulfilled" ? exttoRes.value : { streams: [], hashMeta: new Map() };
  const exttoStreams = exttoOut.streams || [];
  const exttoHashMeta = exttoOut.hashMeta || new Map();

  // Enrich ApacheTorrents hashes with ExtTo detailUrl, size & seeders from ALL ExtTo rows (even beyond top 18)
  for (const item of apacheStreams) {
    const info = exttoHashMeta.get(item.infoHash);
    if (!info) continue;
    if (!item.detailUrl && info.detailUrl) item.detailUrl = info.detailUrl;
    if (!item.hasExactSize && info.size && !item.description.includes("💾")) {
      item.description += ` | 💾 ${info.size}`;
      item.hasExactSize = true;
    }
    if (info.seeds > 0) {
      item.seeders = info.seeds;
      if (!item.description.includes("👤")) {
        const parts = item.description.split("\n");
        parts[1] = `👤 ${info.seeds} | ${parts[1] || ""}`;
        item.description = parts.join("\n");
      }
    }
  }

  // Live HTTP tracker scrape for ApacheTorrents hashes that don't have seeder counts from ExtTo
  const hashesNeedingSeeds = apacheStreams
    .filter((s) => !s.description.includes("👤"))
    .map((s) => s.infoHash);
  const scrapePromise = hashesNeedingSeeds.length
    ? scrapeLiveSeeders(hashesNeedingSeeds)
    : Promise.resolve(new Map());

  // Deduplicate first (merge ExtTo detailUrl & seeders onto matching ApacheTorrents hash!)
  const byHash = new Map();
  for (const item of [...apacheStreams, ...exttoStreams]) {
    if (!item?.infoHash) continue;
    const existing = byHash.get(item.infoHash);
    if (!existing) {
      byHash.set(item.infoHash, item);
    } else {
      if (!existing.detailUrl && item.detailUrl) {
        existing.detailUrl = item.detailUrl;
      }
      if (item.sourceSite === "ExtTo" && item.seeders > 0 && existing.sourceSite === "ApacheTorrents") {
        existing.seeders = item.seeders;
        if (!existing.description.includes("👤")) {
          const parts = existing.description.split("\n");
          parts[1] = `👤 ${item.seeders} | ${parts[1] || ""}`;
          existing.description = parts.join("\n");
        }
      }
    }
  }
  const rawCombined = [...byHash.values()];

  // Run fileIdx/size resolution AND live seeder scrape in parallel
  const metaTask = type === "series"
    ? Promise.allSettled(
        rawCombined
          .filter((s) => s.isPack || s.sourceSite === "ApacheTorrents")
          .slice(0, 8)
          .map(async (item) => {
            const files = await fetchTorrentFiles(item.infoHash, item.detailUrl || null);
            if (!files || !files.length) return;

            const match = findEpisodeFile(files, season, episode);
            if (match) {
              item.fileIdx = match.idx;
              item.resolvedEpisode = true;
              item.behaviorHints = {
                ...(item.behaviorHints || {}),
                filename: match.name,
                ...(match.size ? { videoSize: match.size } : {})
              };
              const epSize = formatBytes(match.size);
              const lines = (item.description || "").split("\n");
              const metaLine = (lines[1] || "")
                .replace(/\s*\|\s*📦\s*Pack/gi, "")
                .replace(/📦\s*Pack\s*\|\s*/gi, "")
                .replace(/📦\s*Pack/gi, "")
                .replace(/💾\s*\d+(?:[.,]\d+)?\s*(?:GB|MB)/i, epSize ? `💾 ${epSize}` : "")
                .replace(/\s*\|\s*\|\s*/g, " | ")
                .replace(/^\s*\|\s*|\s*\|\s*$/g, "")
                .trim();
              const finalMeta = epSize && !metaLine.includes("💾")
                ? `${metaLine} | 💾 ${epSize}`
                : metaLine;
              item.description = `${match.name}\n${finalMeta}`;
            } else if (files.length > 1) {
              // Torrent metadata was fetched and definitely does NOT contain this SxxExx
              item._drop = true;
            } else if (files.length === 1) {
              // Single-file torrent: verify it isn't explicitly a different episode/season
              const onlyName = files[0].name || "";
              const otherSxe = /\bs0?(\d{1,2})\s*e0?(\d{1,2})\b/i.exec(onlyName);
              if (otherSxe && (Number(otherSxe[1]) !== Number(season) || Number(otherSxe[2]) !== Number(episode))) {
                item._drop = true;
              } else {
                item.fileIdx = 0;
                item.resolvedEpisode = true;
                item.behaviorHints = {
                  ...(item.behaviorHints || {}),
                  filename: onlyName,
                  ...(files[0].size ? { videoSize: files[0].size } : {})
                };
              }
            }
          })
      )
    : Promise.allSettled(
        rawCombined
          .filter((s) => s.sourceSite === "ApacheTorrents" && !s.hasExactSize)
          .slice(0, 6)
          .map(async (item) => {
            const files = await fetchTorrentFiles(item.infoHash, item.detailUrl || null);
            if (!files || !files.length) return;
            const main = findMainMovieFile(files);
            if (!main) return;
            if (files.length > 1) item.fileIdx = main.idx;
            item.behaviorHints = {
              ...(item.behaviorHints || {}),
              filename: main.name,
              ...(main.size ? { videoSize: main.size } : {})
            };
            const realSize = formatBytes(main.size);
            if (realSize) {
              const lines = (item.description || "").split("\n");
              const metaLine = (lines[1] || "")
                .replace(/💾\s*\d+(?:[.,]\d+)?\s*(?:GB|MB)/i, `💾 ${realSize}`)
                .trim();
              lines[1] = metaLine.includes("💾") ? metaLine : `${metaLine} | 💾 ${realSize}`;
              item.description = lines.join("\n");
            }
          })
      );

  const [, liveSeedsMap] = await Promise.all([metaTask, scrapePromise]);

  // Apply live tracker seeders onto ApacheTorrents streams that still lack 👤
  for (const item of rawCombined) {
    if (item.sourceSite !== "ApacheTorrents" || item.description.includes("👤")) continue;
    const stats = liveSeedsMap.get(item.infoHash);
    if (!stats) continue;
    item.seeders = stats.seeds;
    const parts = (item.description || "").split("\n");
    parts[1] = `👤 ${stats.seeds} | ${parts[1] || ""}`;
    item.description = parts.join("\n");
  }

  // Sort: exact/resolved episodes before unresolved packs, while keeping ApacheTorrents PT-BR prioritized
  const filtered = rawCombined.filter((s) => !s._drop);
  if (type === "series") {
    filtered.sort((a, b) => {
      const aReady = a.resolvedEpisode || a.isExactEp ? 1 : 0;
      const bReady = b.resolvedEpisode || b.isExactEp ? 1 : 0;
      if (aReady !== bReady) return bReady - aReady;
      const aApache = a.sourceSite === "ApacheTorrents" ? 1 : 0;
      const bApache = b.sourceSite === "ApacheTorrents" ? 1 : 0;
      if (aApache !== bApache) return bApache - aApache;
      if (a.isPtBr !== b.isPtBr) return a.isPtBr ? -1 : 1;
      if (b.qualityRank !== a.qualityRank) return b.qualityRank - a.qualityRank;
      return (b.seeders || 0) - (a.seeders || 0);
    });
  }

  return filtered.map((item) => {
    const out = {
      name: item.name,
      description: item.description,
      infoHash: item.infoHash,
      sources: item.sources,
      behaviorHints: item.behaviorHints
    };
    if (typeof item.fileIdx === "number") {
      out.fileIdx = item.fileIdx;
    }
    return out;
  });
}

export async function handleRequest(request) {
  if (request.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: CORS_HEADERS });
  }

  const url = new URL(request.url);
  const path = url.pathname;

  if (path === "/" || path === "/configure") {
    return new Response(landingHtml(url.origin), {
      status: 200,
      headers: { ...CORS_HEADERS, "Content-Type": "text/html; charset=utf-8" }
    });
  }

  if (path === "/manifest.json") {
    return jsonResponse(MANIFEST, 3600);
  }

  const streamMatch = /^\/stream\/(movie|series)\/(.+?)\.json$/i.exec(path);
  if (streamMatch) {
    const type = streamMatch[1].toLowerCase();
    const id = streamMatch[2];
    const streams = await getStreams(type, id);
    return jsonResponse({ streams }, 300);
  }

  return new Response(JSON.stringify({ error: "Not Found" }), {
    status: 404,
    headers: { ...CORS_HEADERS, "Content-Type": "application/json; charset=utf-8" }
  });
}
