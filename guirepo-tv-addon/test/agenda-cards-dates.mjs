import assert from "node:assert/strict";
import { encode, decode } from "fast-png";
import { formatEventTitle, loadUnifiedEvents } from "../src/aggregator.mjs";
import { eventCardResponse, eventPoster, resolveSportMeta } from "../src/event-cards.mjs";
import { getEmbedTvCatalog } from "../src/providers/embedtv.mjs";
import { getReiDosEmbedsEvents } from "../src/providers/reidosembeds.mjs";
import { getTvaCaboEvents } from "../src/providers/tvacabo.mjs";

const solid = (rgb) =>
  encode({
    width: 2,
    height: 2,
    channels: 4,
    data: new Uint8Array([...rgb, 255, ...rgb, 255, ...rgb, 255, ...rgb, 255])
  });

// 1. Date labels in BRT (UTC-3): 2026-12-23T01:30:00Z is 2026-12-22 22:30 BRT
const nowBrtLateEvening = Date.UTC(2026, 11, 23, 1, 30, 0);
assert.equal(
  formatEventTitle({ statusBadge: "AO VIVO", day: "20261222", timeStr: "22:00", title: "Inter x Lazio", competition: "Supercopa" }, nowBrtLateEvening),
  "[AO VIVO - Hoje 22:00] Inter x Lazio (Supercopa)"
);
assert.equal(
  formatEventTitle({ statusBadge: "EM BREVE", day: "20261223", timeStr: "16:30", title: "Virtus x Real", competition: "Euroliga" }, nowBrtLateEvening),
  "[EM BREVE - Amanhã 16:30] Virtus x Real (Euroliga)"
);
assert.equal(
  formatEventTitle({ statusBadge: "EM BREVE", day: "20261226", timeStr: "19:00", title: "A x B", competition: "Liga" }, nowBrtLateEvening),
  "[EM BREVE - 26/12 19:00] A x B (Liga)"
);
assert.equal(
  formatEventTitle({ statusBadge: "EM BREVE", day: "99999999", timeStr: "19:00", title: "A x B", competition: "" }, nowBrtLateEvening),
  "[EM BREVE - 19:00] A x B"
);
console.log("1. BRT date formatting (Hoje / Amanhã / DD/MM / fallback) passed.");

// 2. EmbedTV event parsing: date (Hoje, Amanhã, DD/MM), competition, both team crests and clean "A x B" title
const embedHtml = `
<section>
  <h2>Eventos</h2>
  <article data-id="espn4" data-busca="Primeira Liga Sporting CP Estoril">
    <div openPlayer><span>Hoje · 17:45</span><span><span class="truncate">Primeira Liga</span></span></div>
    <div openPlayer>
      <div><img src="https://imagecache.365scores.com/image/upload/f_png,w_34,h_34,dpr_2/v2/Competitors/890"><span>Sporting CP</span></div>
      <span>vs</span>
      <div><img src="https://imagecache.365scores.com/image/upload/f_png,w_34,h_34,dpr_2/v2/Competitors/909"><span>Estoril</span></div>
    </div>
    <input readonly value="//e.ebtv2.lat/espn4">
  </article>
  <article data-id="xsports" data-busca="Euroliga Virtus Bologna Real Madrid">
    <div openPlayer><span>Amanhã · 16:30</span><span><span class="truncate">Euroliga</span></span></div>
    <div openPlayer>
      <div><img src="https://imagecache.365scores.com/image/upload/f_png,w_34,h_34,dpr_2/v2/Competitors/288"><span>Virtus Bologna</span></div>
      <span>vs</span>
      <div><img src="https://imagecache.365scores.com/image/upload/f_png,w_34,h_34,dpr_2/v2/Competitors/204"><span>Real Madrid</span></div>
    </div>
    <input readonly value="//e.ebtv2.lat/xsports">
  </article>
  <article data-id="nba1" data-busca="NBA Celtics Knicks">
    <div openPlayer><span>25/12 · 20:00</span><span><span class="truncate">NBA</span></span></div>
    <div openPlayer>
      <div><img src="https://imagecache.365scores.com/image/upload/f_png,w_34,h_34,dpr_2/v2/Competitors/101"><span>Celtics</span></div>
      <span>vs</span>
      <div><img src="https://imagecache.365scores.com/image/upload/f_png,w_34,h_34,dpr_2/v2/Competitors/102"><span>Knicks</span></div>
    </div>
    <input readonly value="//e.ebtv2.lat/nba1">
  </article>
</section>`;

globalThis.fetch = async () => new Response(embedHtml);
const emCatalog = await getEmbedTvCatalog({ strict: true, nowMs: nowBrtLateEvening });
assert.equal(emCatalog.events.length, 3);
assert.equal(emCatalog.events[0].title, "Sporting CP x Estoril");
assert.equal(emCatalog.events[0].competition, "Primeira Liga");
assert.equal(emCatalog.events[0].sortKey, "2026122217:45");
assert.equal(emCatalog.events[0].card.homeName, "Sporting CP");
assert.equal(emCatalog.events[0].card.awayName, "Estoril");
assert.match(emCatalog.events[0].card.homeLogo, /Competitors\/890$/);
assert.match(emCatalog.events[0].card.awayLogo, /Competitors\/909$/);
assert.equal(emCatalog.events[0].poster, null);
assert.equal(emCatalog.events[1].sortKey, "2026122316:30");
assert.equal(emCatalog.events[2].sortKey, "2026122520:00");
console.log("2. EmbedTV dual-logo cards, competition, clean titles and BRT dates passed.");

// 3. TV a Cabo date extraction from start_time & start_timestamp
globalThis.fetch = async (url) => {
  if (String(url).includes("esporte.html")) return new Response('fetch("https://api.reidoscanais.love/sports")');
  return Response.json({
    data: [
      {
        id: "sporting-x-estoril-praia",
        title: "Sporting x Estoril Praia",
        competition: "Liga Portugal",
        status: "live",
        start_time: "2026-12-22 17:45:00",
        start_timestamp: 1797972300,
        poster: "https://i.imgur.com/xxmWo7P.jpeg",
        embeds: [{ provider: "ESPN", embed_url: "https://player.example/1" }]
      },
      {
        id: "inter-x-lazio",
        title: "Inter de Milão x Lazio",
        competition: "Supercopa da Itália",
        status: "upcoming",
        start_time: "",
        start_timestamp: Math.floor(Date.UTC(2026, 11, 23, 20, 0, 0) / 1000),
        poster: "https://i.imgur.com/jRDPBpt.jpeg",
        embeds: [{ provider: "ESPN", embed_url: "https://player.example/2" }]
      }
    ]
  });
};
const tvEvents = await getTvaCaboEvents({ strict: true });
assert.equal(tvEvents.length, 2);
assert.equal(tvEvents[0].sortKey, "2026122217:45");
assert.equal(tvEvents[1].sortKey, "2026122317:00");
console.log("3. TV a Cabo YYYYMMDD date keys passed.");

// 4. Rei dos Embeds dual-logo card + real competition extraction
const rdeHtml = `
<article data-event-card>
  <img src="https://reidosembeds.lat/img/bg/bg-post-event.png" alt="Famalicao x Porto">
  <div>AO VIVO</div>
  <img src="https://reidosembeds.lat/img/team/111.png" alt="Time 1">
  <img src="https://reidosembeds.lat/img/team/222.png" alt="Time 2">
  <h3>Famalicão x Porto</h3>
  <span>Liga Portugal</span>
  <span>22/12/2026</span>
  <span>17:45</span>
  <a href="https://reidosembeds.lat/eventos/famalicao-x-porto">Abrir</a>
</article>`;
globalThis.fetch = async (url) => new Response(String(url).includes("page=1") ? rdeHtml : "");
const rdeEvents = await getReiDosEmbedsEvents({ strict: true });
assert.equal(rdeEvents.length, 1);
assert.equal(rdeEvents[0].competition, "Liga Portugal");
assert.equal(rdeEvents[0].sortKey, "2026122217:45");
assert.equal(rdeEvents[0].card.homeLogo, "https://reidosembeds.lat/img/team/111.png");
assert.equal(rdeEvents[0].card.awayLogo, "https://reidosembeds.lat/img/team/222.png");
assert.equal(rdeEvents[0].card.homeName, "Famalicão");
assert.equal(rdeEvents[0].card.awayName, "Porto");
console.log("4. Rei dos Embeds dual-logo cards and competition extraction passed.");

// 5. Aggregator merges Sporting x Estoril Praia (TV a Cabo) + Sporting CP x Estoril (EmbedTV)
const unified = await loadUnifiedEvents(true, [[], tvEvents, emCatalog.events, rdeEvents]);
const sportingEvents = unified.filter((e) => /sporting/i.test(e.title));
assert.equal(sportingEvents.length, 1, "Sporting match must deduplicate across TV a Cabo and EmbedTV");
assert.equal(sportingEvents[0].entries.length, 2);
assert.equal(sportingEvents[0].day, "20261222");
assert.equal(sportingEvents[0].isLive, true);
console.log("5. Cross-provider deduplication (Sporting x Estoril Praia + Sporting CP x Estoril) passed.");

// 6. Event card rendering: non-BRFlix dual logos, superflixapi.my, reidosembeds.lat, i.imgur.com JPEG, 429 redirect
const cacheMap = new Map();
globalThis.caches = {
  default: {
    async match(key) { return cacheMap.get(key.url)?.clone(); },
    async put(key, res) { cacheMap.set(key.url, res.clone()); }
  }
};

// 6a. EmbedTV & Rei dos Embeds cards render BOTH team crests
globalThis.fetch = async (url) => {
  const s = String(url);
  if (s.includes("890") || s.includes("111.png") || s.includes("superflixapi.my/img/team/1.png")) return new Response(solid([255, 0, 0]));
  if (s.includes("909") || s.includes("222.png") || s.includes("superflixapi.my/img/team/2.png")) return new Response(solid([0, 0, 255]));
  return new Response("not found", { status: 404 });
};
for (const ev of [
  sportingEvents[0],
  { id: "grtv:ev:rde-test:20261222", title: "Famalicão x Porto", isLive: true, entries: [rdeEvents[0]] },
  {
    id: "grtv:ev:brflix-my:20261222",
    title: "Chelsea x Aston Villa",
    isLive: false,
    entries: [{ provider: "brflixtv", card: { homeLogo: "https://superflixapi.my/img/team/1.png", awayLogo: "https://superflixapi.my/img/team/2.png", homeName: "Chelsea", awayName: "Aston Villa" } }]
  }
]) {
  const res = await eventCardResponse(new Request(eventPoster(ev, "https://addon.example")), ev);
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("content-type"), "image/png");
  assert.equal(res.headers.get("cache-control"), "public, max-age=86400");
  const img = decode(new Uint8Array(await res.arrayBuffer()));
  const px = (x, y) => Array.from(img.data.slice((y * img.width + x) * 4, (y * img.width + x) * 4 + 3));
  assert.deepEqual(px(100, 90), [255, 0, 0], `Home crest missing for ${ev.id}`);
  assert.deepEqual(px(380, 90), [0, 0, 255], `Away crest missing for ${ev.id}`);
  // Verify colorful sports broadcast backdrop (not flat #101010), sport badge at top-center (y=12..26), and team name above crests (y=40..54)
  const bgCorner = px(240, 200);
  assert.ok(bgCorner[2] > bgCorner[0] + 20, `Broadcast backdrop missing for ${ev.id}`);
  let sportBadgePixels = 0;
  for (let y = 12; y <= 26; y++) {
    for (let x = 180; x <= 300; x++) {
      const p = px(x, y);
      if (p[0] === 255 && p[1] === 255 && p[2] === 255) sportBadgePixels++;
    }
  }
  assert.ok(sportBadgePixels > 20, `Sport badge must be rendered at top-center for ${ev.id}`);
  let topTextPixels = 0;
  for (let y = 40; y <= 54; y++) {
    for (let x = 30; x <= 200; x++) {
      const p = px(x, y);
      if (p[0] === 255 && p[1] === 255 && p[2] === 255) topTextPixels++;
    }
  }
  assert.ok(topTextPixels > 20, `Team name must be rendered above crest for ${ev.id}`);
}

// 6e. Sport label resolution across competitions and explicit upstream categories
assert.equal(resolveSportMeta({ competition: "Liga Portugal" }).label, "FUTEBOL");
assert.equal(resolveSportMeta({ competition: "Euroliga" }).label, "BASQUETE");
assert.equal(resolveSportMeta({ competition: "Superliga Feminina" }).label, "VOLEI");
assert.equal(resolveSportMeta({ competition: "NCAAF" }).label, "FUT. AMERICANO");
assert.equal(resolveSportMeta({ competition: "NHL" }).label, "HOQUEI");
assert.equal(resolveSportMeta({ competition: "UFC 320" }).label, "UFC / MMA");
assert.equal(resolveSportMeta({ sport: "Tênis", competition: "ATP" }).label, "TENIS");

// 6b. TV a Cabo i.imgur.com JPEG banner passthrough
const fakeJpeg = new Uint8Array([0xff, 0xd8, 0xff, 0xdb, 0x00, 0x43, 0x00, 0xff, 0xd9]);
globalThis.fetch = async () => new Response(fakeJpeg, { headers: { "Content-Type": "image/jpeg" } });
const interEv = unified.find((e) => /inter/i.test(e.title));
const jpegRes = await eventCardResponse(new Request(eventPoster(interEv, "https://addon.example")), interEv);
assert.equal(jpegRes.status, 200);
assert.equal(jpegRes.headers.get("content-type"), "image/jpeg");
assert.equal(jpegRes.headers.get("cache-control"), "public, max-age=86400");

// 6c. i.imgur.com 429 datacenter block falls back to 302 redirect so client fetches banner directly
globalThis.fetch = async () => new Response("rate limited", { status: 429 });
const redirRes = await eventCardResponse(new Request("https://addon.example/event-card/inter-429.png"), interEv);
assert.equal(redirRes.status, 302);
assert.equal(redirRes.headers.get("location"), "https://i.imgur.com/jRDPBpt.jpeg");

// 6d. Single team crest URL in poster must NOT be served as a stretched full-screen banner
let stretchedFetched = false;
globalThis.fetch = async () => { stretchedFetched = true; return new Response(solid([0, 255, 0])); };
const singleCrestPosterEv = {
  id: "grtv:ev:single-crest:20261222",
  title: "Time A x Time B",
  poster: "https://reidosembeds.lat/img/team/4131.png",
  entries: []
};
const singleRes = await eventCardResponse(new Request("https://addon.example/event-card/single-crest.png"), singleCrestPosterEv);
assert.equal(singleRes.status, 200);
assert.equal(stretchedFetched, false, "Single team crest must not be stretched via loadPoster");
console.log("6. Multi-provider cards, superflixapi.my, reidosembeds.lat, i.imgur.com JPEG/302 and anti-zoom guard passed.");
