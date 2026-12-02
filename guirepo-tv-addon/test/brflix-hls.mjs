import assert from 'node:assert/strict';
import {handleRequest} from '../src/addon.mjs';
import {configureCatalogStorage} from '../src/catalog-store.mjs';
const base='https://addon.example';
const originals=['https://rfc-infinite.top/live/351.m3u8','https://apontaaimeupatrao.lat/live/351.m3u8','http://rfc-infinite.top/live/351.m3u8','http://apontaaimeupatrao.lat/live/351.m3u8'];
let network=0;
globalThis.fetch=async raw=>{network++;const u=new URL(raw);if(u.hostname==='brflix.online')return Response.json({directStreams:[...originals.map(src=>({src})),{src:'https://other.example/live.m3u8'}]});return new Response('',{status:404});};
for(const original of originals){
 const req=new Request(base+'/brflix.m3u8?u='+encodeURIComponent(original));const before=network;
 const res=await handleRequest(req);assert.equal(res.status,200);
 assert.match(res.headers.get('content-type'),/application\/vnd.apple.mpegurl/);
 assert.equal((await res.text()).trim().split('\n').at(-1),original,'Keep renewable origin rather than a redirected signed URL');
 assert.equal(network,before,'Bootstrap must not fetch upstream playlists or video');
}
const head=await handleRequest(new Request(base+'/brflix.m3u8?u='+encodeURIComponent(originals[0]),{method:'HEAD'}));assert.equal(head.status,200);assert.equal(await head.text(),'');
for(const bad of ['https://other.example/live','https://rfc-infinite.top.evil.example/live','https://user:pass@rfc-infinite.top/live','https://rfc-infinite.top/live\n#EXT-X-ENDLIST','']){
 const r=await handleRequest(new Request(base+'/brflix.m3u8?u='+encodeURIComponent(bad)));assert.equal(r.status,400,bad);
}
configureCatalogStorage({get:async()=>({items:[{id:'grtv:ch:sample',key:'sample',name:'Sample',sources:[{provider:'brflixtv',name:'Sample',target:{kind:'channel',slug:'sample'}}]}]})});
const result=await(await handleRequest(new Request(base+'/stream/channel/grtv%3Ach%3Asample.json'))).json();
assert.equal(result.streams.length,originals.length+1);
for(let i=0;i<originals.length;i++){
 const s=result.streams[i];const url=new URL(s.url);assert.equal(url.pathname,'/brflix.m3u8');assert.equal(url.searchParams.get('u'),originals[i]);
 assert.equal(s.behaviorHints.filename,'live.m3u8');assert.equal(s.behaviorHints.proxyHeaders.request.Referer,'https://brflix.online/');
}
assert.equal(result.streams.at(-1).url,'https://other.example/live.m3u8','Unrelated BRFlix backends keep their existing route');
console.log('BRFlix stable HLS passed: renewable URL retained, both backends, headers, host restrictions and no upstream traffic.');
