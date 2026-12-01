import assert from "node:assert/strict";
const api = "https://www10.redecanaistv.in/wp-json/dooplayer/v1/";
let requested = [];
globalThis.fetch = async raw => {
  const u = new URL(raw); let body="";
  if(u.hostname==="redecanais.ga") body='<a href="https://redecanais.ga/canais-de-tv/hbo.html"><img alt="HBO" src="/hbo.png"><span>HBO</span></a>';
  else if(u.hostname==="www10.redecanaistv.in" && u.pathname==="/") body='<article><h3><a href="https://www10.redecanaistv.in/ao-vivo/hbo/">HBO</a></h3></article>';
  else if(u.pathname==="/ao-vivo/hbo/") body=`<script>var dtAjax = {"player_api":"${api}"};</script>`+["HBO","HBO 2","HBO Plus"].map((n,i)=>`<li data-nume="${i+1}" data-post="1" data-type="movie"><span class="title">${n}</span></li>`).join("");
  else if(u.pathname.startsWith("/wp-json/")) {requested.push(u.pathname);body=JSON.stringify({embed_url:"https://old.embedtv.cc/hbo2"});}
  else if(u.hostname==="w1.ebtv.lat") body='const src = "https://media.example/hbo2.m3u8?token=1";';
  return new Response(body,{status:200});
};
const {getRedeCanaisTvChannels,resolveRedeCanaisTvChannel}=await import("../src/providers/redecanaistv.mjs");
const {resolveEmbedTvPlayer}=await import("../src/providers/embedtv.mjs");
const channels=await getRedeCanaisTvChannels();assert.equal(channels.length,4);
assert.ok(channels.some(c=>c.name==="HBO Plus" && c.target.option==="3"));
const hbo2=channels.find(c=>c.name==="HBO 2");const streams=await resolveRedeCanaisTvChannel(hbo2.target);
assert.deepEqual(requested,["/wp-json/dooplayer/v1/1/movie/2"]);
assert.equal(streams.length,1);assert.equal(streams[0].source,"RedeCanais TV");
const embed=await resolveEmbedTvPlayer("https://w1.ebtv.lat/hbo2");
assert.equal(streams[0].url,embed[0].url);assert.equal(streams[0].referer,embed[0].referer);assert.deepEqual(streams[0].headers,embed[0].headers);
console.log("RedeCanais tests passed: GA catalog, split grouped channels, isolated option, shared EmbedTV identity.");
