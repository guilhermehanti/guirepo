import assert from "node:assert/strict";
import { normalizeChannelKey } from "../src/http.mjs";
assert.equal(normalizeChannelKey("COMBATE ❪OP2❫"), "combate");
assert.equal(normalizeChannelKey("ESPN 2"), "espn-2");
const card = (name) => `<article data-channel-card><h4>${name}</h4><a href="https://player.example/${name}"></a></article>`;
globalThis.fetch = async (raw) => {
  const u = new URL(raw); let body = "", status = 200;
  if (u.pathname === "/api/live/channels") body = JSON.stringify({data:[{id:"combate",name:"Combate"}]});
  else if (u.pathname === "/api/live/eventos") body = JSON.stringify({data:[{id:"game",title:"Internacional x RB Bragantino",status:"live",start_time:"2026-11-30 18:30:00",embeds:[{slug:"combate",name:"Combate"}]}]});
  else if (u.pathname === "/api/resolve/combate") body = JSON.stringify({directStreams:[{src:"https://media.example/live.php?id=1"},{src:"https://media.example/live.php?id=2"}]});
  else if (u.hostname === "media.example") {if(u.searchParams.get("id")==="1") body="#EXTM3U\n#EXTINF:6,\nsegment.ts"; else if(u.pathname.endsWith(".ts")) body="video"; else status=403;}
  else if (u.hostname === "reidosembeds.lat" && u.pathname === "/") body = u.search ? card("Combate") : card("Band Sports")+'<a rel="next" href="/?page=2">Next</a>';
  else if (u.pathname === "/json.php") body = JSON.stringify([{nome:"COMBATE ❪OP2❫",url:"https://alternative.example/combate"}]);
  else if (u.pathname === "/sports") body = JSON.stringify({data:[{id:"game2",title:"Brasileirao Internacional Bragantino",status:"live",start_time:"2026-11-30 18:30:00",embeds:[{provider:"Combate",embed_url:"https://alternative.example/game"}]}]});
  else status=404;
  return new Response(body,{status});
};
const {getUnifiedChannels,getUnifiedEvents,resolveStreamsById}=await import("../src/aggregator.mjs");
const channels=await getUnifiedChannels(true); const combate=channels.find(c=>c.key==="combate");
assert.ok(combate.sources.some(s=>s.provider==="reidosembeds"));
assert.ok(combate.sources.some(s=>s.provider==="tvacabo"));
assert.ok(!channels.some(c=>c.key==="combate-op2"));
const streams=await resolveStreamsById(combate.id);
assert.equal(streams.filter(s=>s.url.startsWith("https://media.example/")).length,2);
assert.ok(streams.some(s=>s.label.includes("Disponibilidade nao confirmada")));
const events=await getUnifiedEvents(); assert.equal(events.length,1); assert.equal(events[0].entries.length,2);
console.log("Regression checks passed: pagination, aliases, query identity, uncertain streams, event matching.");

const snapshots = new Map();
globalThis.caches = {default:{
  async match(key){return snapshots.get(key)?.clone();},
  async put(key,response){snapshots.set(key,response.clone());}
}};
await getUnifiedChannels(true);
assert.ok(snapshots.size);
let coldRequests=0;const previousFetch=globalThis.fetch;
globalThis.fetch=(...args)=>{coldRequests++;return previousFetch(...args);};
const cold=await import("../src/aggregator.mjs?cold-isolate-test");
const [first,second]=await Promise.all([cold.getUnifiedChannels(),cold.getUnifiedChannels()]);
assert.ok(first.some(c=>c.key==="combate"));assert.equal(first.length,second.length);assert.equal(coldRequests,0);
console.log("Shared Worker catalog cache passed: new isolate and concurrent requests need no upstream rebuild.");
