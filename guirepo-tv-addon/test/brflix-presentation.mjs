import assert from 'node:assert/strict';
import { encode, decode } from 'fast-png';
import { compareStreamPriority } from '../src/aggregator.mjs';
import { renderEventCard, eventPoster, eventCardResponse } from '../src/event-cards.mjs';
const br={source:'BRFlix TV',url:'https://cdn.example/error.txt'};
const other={source:'EmbedTV',url:'https://cdn.example/live.m3u8'};
assert.ok(compareStreamPriority(br,other)<0);
assert.ok(compareStreamPriority({...br,source:'EmbedTV + BRFlix TV'},other)<0);
const ev={id:'grtv:ev:a-x-b:20261201',poster:'old.png',entries:[{provider:'brflixtv',card:{homeLogo:'https://imagecache.365scores.com/a.png',awayLogo:'https://imagecache.365scores.com/b.png',homeName:'A',awayName:'B'}}]};
assert.match(eventPoster(ev,'https://addon.example'),/^https:\/\/addon.example\/event-card\//);
assert.match(eventPoster({...ev,entries:[]},'https://addon.example'),/event-card\/.*v=4/);
const solid=(rgb)=>encode({width:2,height:2,channels:4,data:new Uint8Array([...rgb,255,...rgb,255,...rgb,255,...rgb,255])});
const image=decode(renderEventCard(solid([255,0,0]),solid([0,0,255]),ev.entries[0].card,true));
const pixel=(x,y)=>Array.from(image.data.slice((y*image.width+x)*4,(y*image.width+x)*4+3));
assert.deepEqual(pixel(100,90),[255,0,0]);
assert.deepEqual(pixel(380,90),[0,0,255]);
console.log('BRFlix priority and two-team PNG cards passed.');

let requests=0;
const saved=new Map();
globalThis.caches={default:{async match(key){return saved.get(key.url)?.clone();},async put(key,res){saved.set(key.url,res.clone());}}};
globalThis.fetch=async(url,options)=>{assert.equal(options.redirect,'manual','Workers require manual redirects with current compatibility date');requests++;return new Response(solid([255,0,0]));};
const req=new Request(eventPoster(ev,'https://addon.example'));
assert.equal((await eventCardResponse(req,ev)).headers.get('content-type'),'image/png');
assert.equal((await eventCardResponse(req,ev)).status,200);
assert.equal(requests,2,'Cached card must not fetch logos again');
assert.equal((await eventCardResponse(req,null)).status,404);
const forbidden={...ev,poster:'https://safe.example/fallback.png',entries:[{provider:'brflixtv',card:{...ev.entries[0].card,homeLogo:'https://private.example/a.png'}}]};
const fallback=await eventCardResponse(new Request('https://addon.example/event-card/other.png'),forbidden);
assert.equal(fallback.status,200);
assert.equal(fallback.headers.get('content-type'),'image/png');
assert.equal(fallback.headers.get('cache-control'),'public, max-age=300');
assert.ok(requests<=3,'Unapproved image host must not be fetched');
console.log('Card cache, unavailable events and image host restrictions passed.');

// Current BRFlix agenda mixes PNG and SVG logos from these hosts.
const current={...ev,entries:[{provider:'brflixtv',card:{...ev.entries[0].card,
  homeLogo:'https://superflixapi.boats/img/team/9922.png',
  awayLogo:'https://upload.wikimedia.org/wikipedia/en/thumb/a/aa/Logo.svg/1200px-Logo.svg.png'}}]};
globalThis.fetch=async()=>new Response(solid([0,255,0]));
assert.equal((await eventCardResponse(new Request('https://addon.example/event-card/current.png'),current)).status,200);
const noPoster={id:'grtv:ev:odisha-x-bengaluru:20261204',title:'Odisha x Bengaluru',entries:[]};
assert.match(eventPoster(noPoster,'https://addon.example'),/event-card/);
assert.equal((await eventCardResponse(new Request('https://addon.example/event-card/no-poster.png'),noPoster)).headers.get('content-type'),'image/png');

const {readFile}=await import('node:fs/promises');
const {configureCardSvgRenderer}=await import('../src/event-cards.mjs');
configureCardSvgRenderer(await readFile(new URL('../node_modules/@resvg/resvg-wasm/index_bg.wasm',import.meta.url)));
const svgCard={...current,entries:[{provider:'brflixtv',card:{...current.entries[0].card,homeLogo:'https://superflixapi.boats/img/team/logo.svg'}}]};
globalThis.fetch=async url=>String(url).endsWith('.svg')
  ? new Response('<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100"><rect width="100" height="100" fill="red"/></svg>',{headers:{'Content-Type':'image/svg+xml'}})
  : new Response(solid([0,0,255]));
const svgResult=await eventCardResponse(new Request('https://addon.example/event-card/svg.png'),svgCard);
assert.equal(svgResult.status,200);
assert.equal(svgResult.headers.get('cache-control'),'public, max-age=86400');
const svgImage=decode(new Uint8Array(await svgResult.arrayBuffer()));
assert.deepEqual(Array.from(svgImage.data.slice((90*480+100)*4,(90*480+100)*4+3)),[255,0,0]);
globalThis.fetch=async()=>new Response('unavailable',{status:503});
const failed=await eventCardResponse(new Request('https://addon.example/event-card/outage.png'),current);
assert.equal(failed.status,200);
assert.equal(failed.headers.get('cache-control'),'public, max-age=300');
const failedImage=decode(new Uint8Array(await failed.arrayBuffer()));
assert.ok(failedImage.data.some((v,i)=>i%4!==3 && v>16),'Fallback must contain visible text');
console.log('Current logo hosts, SVG rasterization, missing posters and upstream outage fallback passed.');

// Events without team crests must not bypass the addon image endpoint.
const golf={id:'grtv:ev:world-champions-cup:20261204',title:'World Champions Cup: dia 2',competition:'Golfe',poster:'https://superflixapi.boats/img/bg/bg-post-event-golf.png',entries:[]};
assert.match(eventPoster(golf,'https://addon.example'),/event-card\/.*v=4/);
let posterFetches=0;
globalThis.fetch=async(url,options)=>{
  assert.equal(String(url),golf.poster);
  assert.equal(options.redirect,'manual');
  posterFetches++;return new Response(solid([21,72,143]),{headers:{'Content-Type':'image/png'}});
};
const golfRequest=new Request(eventPoster(golf,'https://addon.example'));
const golfResponse=await eventCardResponse(golfRequest,golf);
assert.equal(golfResponse.status,200);
assert.equal(golfResponse.headers.get('cache-control'),'public, max-age=86400');
const golfImage=decode(new Uint8Array(await golfResponse.arrayBuffer()));
assert.deepEqual(Array.from(golfImage.data.slice(0,3)),[21,72,143]);
await eventCardResponse(golfRequest,golf);
assert.equal(posterFetches,1,'External poster must be shared from cache');
globalThis.fetch=async()=>new Response('Forbidden',{status:403});
const golfFallback=await eventCardResponse(new Request('https://addon.example/event-card/golf-failed.png'),golf);
assert.equal(golfFallback.status,200);
assert.equal(golfFallback.headers.get('cache-control'),'public, max-age=300');
assert.equal(golfFallback.headers.get('content-type'),'image/png');
console.log('Non-team event posters use cached addon images and recover with a generated card.');
