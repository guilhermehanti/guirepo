import assert from "node:assert/strict";
import { resolveBrFlixChannel } from "../src/providers/brflixtv.mjs";
import { resolveRedeCanaisTvChannel } from "../src/providers/redecanaistv.mjs";
import { resolveTvaCaboTarget } from "../src/providers/tvacabo.mjs";

const exact = "https://brflix.online/api/stream-proxy?url=http%3A%2F%2Frfc-infinite.top%2Flive%2F1.m3u8&mode=live";
const encoded = Buffer.from(JSON.stringify({u:["https://video.example/secure/hbo/index.m3u8"]})).toString("base64").split("").reverse().join("");
globalThis.fetch = async (raw, options={}) => {
  const u = new URL(raw);
  let body="";
  if(u.pathname.startsWith("/api/resolve/")) return Response.json({directStreams:[
    {src:"http://rfc-infinite.top/live/1.m3u8",proxiedUrl:exact,label:"HD"},
    {src:"https://cdn.cloudfront-net.lat/error.txt",label:"Reserva"}
  ]});
  if(u.hostname==="www10.redecanaistv.in" && u.pathname.startsWith("/ao-vivo/")) body='<script>var dtAjax = {"player_api":"https://www10.redecanaistv.in/wp-json/dooplayer/v1/"};</script><li data-post="1" data-type="movie" data-nume="2"></li>';
  else if(u.pathname.startsWith("/wp-json/")) return Response.json({embed_url:"https://rdcanais.cc/hbo"});
  else if(u.hostname==="rdcanais.cc") body='<iframe src="https://temperosdatia.site/tv/hbo.html"></iframe>';
  else if(u.hostname==="temperosdatia.site") {
    assert.match(options.headers.Referer,/rdcanais\.cc/);
    body=`<div data-c="${encoded}"></div>`;
  } else if(u.hostname==="redecanaistv.by") return new Response("",{status:503});
  else if(u.hostname==="redecanais.ga") body='var SRC = "https://video.example/sbt.m3u8";';
  else return new Response("",{status:404});
  return new Response(body);
};
const br=await resolveBrFlixChannel("sample");
assert.equal(br[0].url,exact,"Preserve the exact proxy URL supplied to the website player");
assert.equal(br.length,2,"Keep backup alternatives");
const rd=await resolveRedeCanaisTvChannel({url:"https://www10.redecanaistv.in/ao-vivo/hbo/",option:"2"});
assert.equal(rd.length,1,"Read signed URLs from the current data-c player");
assert.equal(rd[0].url,"https://video.example/secure/hbo/index.m3u8");
assert.equal(rd[0].renewable,true);
assert.equal(rd[0].referer,"https://temperosdatia.site/tv/hbo.html");
const tv=await resolveTvaCaboTarget("https://redecanaistv.by/player.php?canal=sbt","SBT");
assert.equal(tv[0]?.url,"https://video.example/sbt.m3u8","Use the current GA fallback");
console.log("Provider playback passed: exact BRFlix proxy, backups, data-c, renewal metadata and GA fallback.");
