import { fetchPage, USER_AGENT } from "./http.mjs";

function md5(bytes) {
  const buffer = new Uint8Array(Math.ceil((bytes.length + 9) / 64) * 64);
  buffer.set(bytes);
  buffer[bytes.length] = 128;
  const view = new DataView(buffer.buffer);
  view.setUint32(buffer.length - 8, bytes.length * 8, true);
  const shifts = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21];
  const state = [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476];
  for (let offset = 0; offset < buffer.length; offset += 64) {
    let [a, b, c, d] = state;
    for (let i = 0; i < 64; i++) {
      let f, index;
      if (i < 16) { f = (b & c) | (~b & d); index = i; }
      else if (i < 32) { f = (d & b) | (~d & c); index = (5 * i + 1) % 16; }
      else if (i < 48) { f = b ^ c ^ d; index = (3 * i + 5) % 16; }
      else { f = c ^ (b | ~d); index = (7 * i) % 16; }
      const sum = (a + f + Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296) +
        view.getUint32(offset + index * 4, true)) | 0;
      const shift = shifts[Math.floor(i / 16) * 4 + i % 4];
      [a, b, c, d] = [d, (b + ((sum << shift) | (sum >>> (32 - shift)))) | 0, b, c];
    }
    [a, b, c, d].forEach((value, i) => { state[i] = (state[i] + value) | 0; });
  }
  const result = new DataView(new ArrayBuffer(16));
  state.forEach((value, i) => result.setInt32(i * 4, value, true));
  return [...new Uint8Array(result.buffer)].map(b => b.toString(16).padStart(2, "0")).join("");
}

const utf8 = new TextEncoder();
const latin1 = text => Uint8Array.from(text, char => char.charCodeAt(0) & 255);
const base64 = bytes => btoa(String.fromCharCode(...new Uint8Array(bytes))).replace(/=+$/, "");

async function crypt(bytes, keyHex, operation) {
  const keyBytes = utf8.encode(keyHex);
  const key = await crypto.subtle.importKey("raw", keyBytes, "AES-CTR", false, [operation]);
  return crypto.subtle[operation](
    { name: "AES-CTR", counter: keyBytes.slice(0, 16), length: 128 }, key, bytes
  );
}

export async function extractMmaRingen(url, label) {
  try {
    const page = await fetchPage(url, { referer: "https://watchmmafull.com/" });
    const encoded = page.text.match(/(?:const|var|let)\s+datas\s*=\s*["']([^"']+)/)?.[1];
    if (!encoded) return [];
    const data = JSON.parse(atob(encoded));
    const seed = `${data.user_id}:${data.slug}:${data.md5_id}`;
    const media = typeof data.media === "object" ? data.media : JSON.parse(
      new TextDecoder().decode(await crypt(latin1(data.media), md5(utf8.encode(seed)), "decrypt"))
    );
    const streams = [];
    for (const source of media.mp4.sources.filter(source => source.status)) {
      const domain = media.mp4.domains.find(domain =>
        source.sub && domain.includes(source.sub) && /^[a-zA-Z0-9.-]+$/.test(domain)
      );
      if (!domain || !Number.isSafeInteger(source.size) || source.size <= 0) continue;
      const route = `/mp4/${data.md5_id}/${source.res_id}/${source.size}?v=${data.slug}`;
      const key = md5(Uint8Array.from(String(source.size), Number));
      const token = base64(utf8.encode(base64(await crypt(utf8.encode(route), key, "encrypt"))));
      streams.push({
        name: `${label} • MmaRingen (${source.label})`,
        title: "Abyss • MP4 direto",
        url: `https://${domain}/sora/${source.size}/${token}`,
        behaviorHints: {
          notWebReady: true,
          proxyHeaders: { request: { Referer: new URL(url).origin + "/", "User-Agent": USER_AGENT } }
        }
      });
    }
    return streams;
  } catch {
    return [];
  }
}
