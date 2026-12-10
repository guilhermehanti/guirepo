import assert from "node:assert/strict";
import {handleRequest} from "../src/addon.mjs";

const originalFetch = globalThis.fetch;
let upstreamCalls = 0;
try {
  globalThis.fetch = async () => {
    upstreamCalls++;
    return new Response('#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI="key.bin"\n#EXTINF:6,\nvideo.woff\n');
  };
  const response = await handleRequest(new Request(
    "https://addon.example/hls.m3u8?u=https%3A%2F%2Fcdn.example%2Findex.txt"
  ));
  const playlist = await response.text();
  assert.equal(response.status, 200);
  assert.ok(playlist.includes("https://cdn.example/video.woff"));
  assert.ok(playlist.includes('URI="https://cdn.example/key.bin"'));
  assert.ok(!playlist.includes("/seg."));
  for (const route of ["/seg", "/seg.ts"]) {
    const previous = upstreamCalls;
    const legacy = await handleRequest(new Request(
      `https://addon.example${route}?u=https%3A%2F%2Fcdn.example%2Fvideo.woff`
    ));
    assert.equal(legacy.status, 307);
    assert.equal(legacy.headers.get("Location"), "https://cdn.example/video.woff");
    assert.equal(await legacy.text(), "");
    assert.equal(upstreamCalls, previous);
  }
  globalThis.fetch = async () => new Response("not a playlist");
  const invalid = await handleRequest(new Request(
    "https://addon.example/hls.m3u8?u=https%3A%2F%2Fcdn.example%2Fbad.txt"
  ));
  assert.equal(invalid.status, 502);
  console.log("Direct media passed: segments and keys stay upstream; legacy routes never fetch video.");
} finally {
  globalThis.fetch = originalFetch;
}
