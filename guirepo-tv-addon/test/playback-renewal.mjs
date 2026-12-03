import assert from "node:assert/strict";
import {loadUnifiedChannels} from "../src/aggregator.mjs";
import {handleRequest} from "../src/addon.mjs";

let now=Date.now(), tokenPosts=0, segmentFetches=0, expired=false, unavailable=false;
Date.now=()=>now;
const shared=new Map();
globalThis.caches={default:{
  async match(key){const hit=shared.get(String(key.url||key));return hit && hit.until>now ? hit.response.clone():undefined;},
  async put(key,response){const ttl=Number(/max-age=(\d+)/.exec(response.headers.get("cache-control"))?.[1]||0);shared.set(String(key.url||key),{response:response.clone(),until:now+ttl*1000});}
}};
globalThis.fetch=async(raw, options={})=>{
  const u=new URL(raw);
  if(u.hostname==="reidosembeds.lat") return new Response('<iframe id="play-inner-frame" src="https://player.example/sample"></iframe>');
  if(u.hostname==="player.example" && u.pathname==="/sample") return new Response('var sources = [{"src":"","ref":"/token","label":"HD"}];');
  if(u.hostname==="player.example" && u.pathname==="/token") {
    assert.equal(options.method,"POST");tokenPosts++;
    return Response.json({src:`https://video.example/lease-${tokenPosts}/master.m3u8`});
  }
  if(u.hostname==="video.example") {
    if(unavailable || (expired && u.pathname.includes("lease-1"))) return new Response("Expired",{status:403});
    if(u.pathname.endsWith("master.m3u8"))return new Response('#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000\nv/mono.m3u8\n');
    if(u.pathname.endsWith("mono.m3u8"))return new Response('#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nsegment.ts\n');
    segmentFetches++;return new Response("video");
  }
  return new Response("",{status:404});
};
await loadUnifiedChannels(true,[[],[],[],[],[{provider:"reidosembeds",providerLabel:"Rei dos Embeds",name:"Sample",target:{kind:"reidosembeds",url:"https://reidosembeds.lat/sample"}}]]);
const base="https://addon.example";
const listed=await(await handleRequest(new Request(base+"/stream/channel/grtv%3Ach%3Asample.json"))).json();
const entry=listed.streams.find(s=>s.name==="Rei dos Embeds");
assert.equal(new URL(entry.url).pathname,"/live.m3u8","Expose a stable renewable playlist");
assert.equal(tokenPosts,1);
let master=await handleRequest(new Request(entry.url));assert.equal(master.status,200);
const child=(await master.text()).split("\n").find(l=>l&&!l.startsWith("#"));
assert.equal(new URL(child).pathname,"/live.m3u8","Keep child playlists inside the renewal path");
let media=await handleRequest(new Request(child));assert.equal(media.status,200);
assert.match(await media.text(),/https:\/\/video\.example\/lease-1\/v\/segment.ts/);
expired=true;now+=6000;
const retries=await Promise.all(Array.from({length:10},()=>handleRequest(new Request(child))));
for(const response of retries){assert.equal(response.status,200);assert.match(await response.text(),/lease-2\/v\/segment.ts/);}
assert.equal(tokenPosts,2,"Concurrent viewers share one token renewal");
assert.equal(segmentFetches,0,"The Worker must not fetch direct video segments");
now+=6000;
const cold=await import("../src/playback.mjs?cold-isolate");
assert.equal((await cold.handleRenewablePlaylist(new Request(child),base)).status,200);
assert.equal(tokenPosts,2,"A cold isolate reuses the shared refreshed lease");
const before=tokenPosts;
for(const query of ["id=https://evil.example&p=reidosembeds&label=HD","id=grtv:ch:sample&p=arbitrary&label=HD","id=grtv:ch:sample&p=reidosembeds&label=HD&path=../0"]){
  assert.equal((await handleRequest(new Request(base+"/live.m3u8?"+query))).status,400);
}
assert.equal(tokenPosts,before);
unavailable=true;now+=6000;
assert.equal((await handleRequest(new Request(child))).status,403,"Preserve upstream failure after one renewal");
const failedPosts=tokenPosts;
await Promise.all(Array.from({length:10},()=>handleRequest(new Request(child))));
assert.equal(tokenPosts,failedPosts,"Back off repeated failures");
console.log("Playback renewal passed: expiring master/child, shared refresh, bounded retries, direct media and input validation.");

// Distinct options with identical labels must keep distinct stable URLs.
unavailable=false;
const previousFetch=globalThis.fetch;
globalThis.fetch=async(raw,options)=>{
  const u=new URL(raw);
  if(u.hostname==="reidosembeds.lat" && u.pathname==="/twins") return new Response('<iframe src="https://player.example/twins"></iframe>');
  if(u.hostname==="player.example" && u.pathname==="/twins") return new Response('var sources = '+JSON.stringify([
    {src:"https://video.example/twinsA/master.m3u8",ref:"/tokenA",label:"HD"},
    {src:"https://video.example/twinsB/master.m3u8",ref:"/tokenB",label:"HD"}
  ])+';');
  return previousFetch(raw,options);
};
await loadUnifiedChannels(true,[[],[],[],[],[{provider:"reidosembeds",name:"Twins",target:{kind:"reidosembeds",url:"https://reidosembeds.lat/twins"}}]]);
const twins=(await(await handleRequest(new Request(base+"/stream/channel/grtv%3Ach%3Atwins.json"))).json()).streams.filter(s=>s.name==="Rei dos Embeds");
assert.equal(twins.length,2);
assert.equal(new Set(twins.map(s=>s.url)).size,2,"Duplicate labels must not collapse alternatives");
for(let i=0;i<twins.length;i++) {
  const root=await(await handleRequest(new Request(twins[i].url))).text();
  const nested=root.split("\n").find(l=>l&&!l.startsWith("#"));
  const body=await(await handleRequest(new Request(nested))).text();
  assert.ok(body.includes(i===0 ? "/twinsA/" : "/twinsB/"));
}
console.log("Shared-cache recovery and same-label alternatives passed.");

// Missing playback cache resolves only the selected provider, never all catalogs.
shared.clear();
const trackedFetch=globalThis.fetch, coldHosts=[];
globalThis.fetch=(raw,options)=>{coldHosts.push(new URL(raw).hostname);return trackedFetch(raw,options);};
const isolated=await import("../src/playback.mjs?empty-isolate");
assert.equal((await isolated.handleRenewablePlaylist(new Request(twins[1].url),base)).status,200);
assert.ok(coldHosts.length>0);
assert.ok(coldHosts.every(h=>["reidosembeds.lat","player.example","video.example"].includes(h)));
assert.equal((await isolated.handleRenewablePlaylist(new Request(twins[1].url,{method:"POST"}),base)).status,405);

// A data-c source refreshes its signed master by reloading the original player.
let dataPages=0;
expired=false;unavailable=false;
const existingFetch=globalThis.fetch;
globalThis.fetch=async(raw,options={})=>{
  const u=new URL(raw);
  if(u.hostname==="www10.redecanaistv.in" && u.pathname==="/ao-vivo/hbo/")return new Response('<script>var dtAjax = {"player_api":"https://www10.redecanaistv.in/wp-json/dooplayer/v1/"};</script><li data-post="1" data-nume="2" data-type="movie"></li>');
  if(u.hostname==="www10.redecanaistv.in" && u.pathname.startsWith("/wp-json/"))return Response.json({embed_url:"https://rdcanais.cc/hbo"});
  if(u.hostname==="rdcanais.cc")return new Response('<iframe src="https://temperosdatia.site/tv/hbo.html"></iframe>');
  if(u.hostname==="temperosdatia.site") {
    assert.equal(options.headers.Referer,"https://rdcanais.cc/hbo");
    dataPages++;
    const encoded=Buffer.from(JSON.stringify({u:[`https://video.example/data-lease-${dataPages}/master.m3u8`]})).toString("base64").split("").reverse().join("");
    return new Response(`<div data-c="${encoded}"></div>`);
  }
  return existingFetch(raw,options);
};
await loadUnifiedChannels(true,[[],[],[{provider:"redecanaistv",name:"HBO 2",target:{kind:"redecanaistv",url:"https://www10.redecanaistv.in/ao-vivo/hbo/",option:"2"}}],[],[]]);
const configured=(await(await handleRequest(new Request(base+"/stream/channel/grtv%3Ach%3Ahbo-2.json"))).json()).streams.find(s=>s.name==="RedeCanais TV");
const configuredMaster=await(await handleRequest(new Request(configured.url))).text();
const configuredChild=configuredMaster.split("\n").find(l=>l&&!l.startsWith("#"));
assert.equal((await handleRequest(new Request(configuredChild))).status,200);
expired=true;now+=6000;
const configuredResponse=await handleRequest(new Request(configuredChild));
assert.equal(configuredResponse.status,200);
assert.match(await configuredResponse.text(),/data-lease-2/);
assert.equal(dataPages,2,"Reload the player once on expiry");
const beforeHead=dataPages;
assert.equal(await(await handleRequest(new Request(configuredChild,{method:"HEAD"}))).text(),"");
assert.equal(dataPages,beforeHead,"HEAD must not resolve upstream sources");
assert.equal(segmentFetches,0);
console.log("Selected-provider cache miss, signed data-c renewal and lightweight HEAD passed.");

// Two alternatives expiring together must not overwrite one another's new lease.
const fetchBeforeTwinsExpiry=globalThis.fetch;
const twinPosts={A:0,B:0};
globalThis.fetch=async(raw,options)=>{
  const u=new URL(raw);
  if(u.hostname==="video.example" && /\/twins[AB]\//.test(u.pathname))return new Response("Expired",{status:403});
  const token=/^\/token([AB])$/.exec(u.pathname);
  if(u.hostname==="player.example" && token) {
    twinPosts[token[1]]++;
    return Response.json({src:`https://video.example/renewed${token[1]}/master.m3u8`});
  }
  return fetchBeforeTwinsExpiry(raw,options);
};
now+=6000;
for(const response of await Promise.all(twins.map(stream=>handleRequest(new Request(stream.url)))))assert.equal(response.status,200);
now+=3000;
for(const response of await Promise.all(twins.map(stream=>handleRequest(new Request(stream.url)))))assert.equal(response.status,200);
assert.deepEqual(twinPosts,{A:1,B:1},"Concurrent alternative renewals must retain both leases");
console.log("Concurrent alternative renewal isolation passed.");
