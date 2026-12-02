import assert from 'node:assert/strict';
import {resolveEmbedTvPlayer, getEmbedTvCatalog} from '../src/providers/embedtv.mjs';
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
