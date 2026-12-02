import assert from 'node:assert/strict';
import {resolveEmbedTvPlayer, getEmbedTvCatalog, isEmbedTvPlayerUrl} from '../src/providers/embedtv.mjs';
const requested=[];
globalThis.fetch=async(raw)=>{
 const u=new URL(raw);requested.push(u.href);
 if(u.hostname==='embedtv.my') return new Response('<section><h2>Esportes</h2><article data-id="combate" data-busca="Combate"><input readonly value="https://delna76eiyecm.cloudfront.net/combate"></article></section>');
 if(u.hostname==='w1.ebtv.lat')return new Response('const src = "https://video.example/live.txt";');
 return new Response('retired player',{status:404});
};
for(const url of ['https://delna76eiyecm.cloudfront.net/combate','https://ww0.embedtv.cc/combate','https://embedtv.my/combate','/combate']){
 const sources=await resolveEmbedTvPlayer(url);
 assert.equal(sources.length,1,`Legacy player must resolve: ${url}`);
 assert.equal(sources[0].url,'https://video.example/live.txt');
 assert.equal(requested.at(-1),'https://w1.ebtv.lat/combate');
}
const c=await getEmbedTvCatalog({strict:true});
assert.equal(c.channels[0].target.playerUrl,'https://w1.ebtv.lat/combate','New snapshots must not store retired player hosts');
console.log('EmbedTV regression passed: saved CloudFront players, old domains, relative links and catalog targets.');
import { configureCatalogStorage } from '../src/catalog-store.mjs';
import { resolveStreamsById } from '../src/aggregator.mjs';
const target={kind:'embedtv',playerUrl:'https://delna76eiyecm.cloudfront.net/combate'};
configureCatalogStorage({get:async key=>({items:key.endsWith('channels')?[{id:'grtv:ch:combate',key:'combate',name:'Combate',sources:[{provider:'embedtv',name:'Combate',target}]}]:[{id:'grtv:ev:test',title:'A x B',entries:[{provider:'embedtv',playerUrl:target.playerUrl}]}]})});
for(const id of ['grtv:ch:combate','grtv:ev:test']){
 const sources=await resolveStreamsById(id,{probe:false});
 assert.equal(sources.length,1,`Worker saved catalog resolution: ${id}`);
 assert.equal(sources[0].source,'EmbedTV');
}
console.log('Worker channel and event resolution passed using a persisted legacy catalog.');
import {resolveBrFlixChannel} from '../src/providers/brflixtv.mjs';
import {resolveTvaCaboTarget} from '../src/providers/tvacabo.mjs';
import {resolveRedeCanaisTvChannel} from '../src/providers/redecanaistv.mjs';
let alias='https://delna76eiyecm.cloudfront.net/combate';
let gaNested=false;
const api='https://www10.redecanaistv.in/wp-json/dooplayer/v1/';
globalThis.fetch=async raw=>{
 const u=new URL(raw);requested.push(u.href);
 if(u.hostname==='brflix.online')return Response.json({directStreams:[],fallbackEmbeds:[{embedUrl:alias,provider:'EmbedTV'}]});
 if(u.hostname==='wrapper.example')return new Response(`<iframe src="${alias}"></iframe>`);
 if(u.hostname==='www10.redecanaistv.in'&&u.pathname.startsWith('/wp-json/'))return Response.json({embed_url:alias});
 if(u.hostname==='www10.redecanaistv.in')return new Response(`<script>var dtAjax = {"player_api":"${api}"};</script><li data-post="1" data-nume="1" data-type="movie"></li>`);
 if(u.hostname==='redecanais.ga')return new Response(gaNested&&!u.pathname.startsWith('/player/')?'<iframe src="/player/live.php"></iframe>':`<iframe src="${alias}"></iframe>`);
 if(u.hostname.endsWith('ebtv.lat'))return new Response('const src = "https://video.example/live.txt";');
 return new Response('retired host',{status:404});
};
for(alias of ['https://delna76eiyecm.cloudfront.net/combate','https://old.embedtv.cc/combate','https://w1.ebtv.lat/combate','https://hash.ebtv.lat/combate']){
 for(const [provider,resolve] of [
  ['BRFlix TV',()=>resolveBrFlixChannel('combate')],
  ['TV a Cabo',()=>resolveTvaCaboTarget('https://wrapper.example/combate')],
  ['RedeCanais TV',()=>resolveRedeCanaisTvChannel('https://www10.redecanaistv.in/channel/combate')],
  ['RedeCanais TV',()=>{gaNested=false;return resolveRedeCanaisTvChannel('https://redecanais.ga/canais-de-tv/combate.html');}],
  ['RedeCanais TV',()=>{gaNested=true;return resolveRedeCanaisTvChannel('https://redecanais.ga/canais-de-tv/combate.html');}]
 ]){
  const start=requested.length;const streams=await resolve();
  assert.equal(streams.length,1,`${provider} must recognize ${new URL(alias).hostname}`);
  assert.equal(streams[0].source,provider,'Provider badge must be preserved');
  assert.equal(streams[0].url,'https://video.example/live.txt');
  assert.equal(streams[0].referer,'https://w1.ebtv.lat/');
  assert.ok(!requested.slice(start).some(u=>new URL(u).hostname==='delna76eiyecm.cloudfront.net'),'No request to retired frontend');
 }
}
console.log('Shared EmbedTV integration passed: BRFlix, TV a Cabo and both RedeCanais paths preserve provider identity across current and legacy players.');

for(const url of ['https://media.example/live.m3u8','https://w1.ebtv.lat/live.txt','https://embedtv.my.fake.example/combate','https://other.example/?next=w1.ebtv.lat','ftp://w1.ebtv.lat/combate'])assert.equal(isEmbedTvPlayerUrl(url),false,url);
console.log('Media URLs and unrelated hosts are excluded from player conversion.');
