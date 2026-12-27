import { getStreams } from "../src/addon.mjs";

const cases = [
  { label: "Planeta do Tesouro (movie)", type: "movie", id: "tt0133240" },
  { label: "Matrix (movie)", type: "movie", id: "tt0133093" },
  { label: "The Pitt S01E01 (series)", type: "series", id: "tt31938062:1:1" },
  { label: "Breaking Bad S01E01 (series)", type: "series", id: "tt0903747:1:1" }
];

for (const tc of cases) {
  const t0 = Date.now();
  const streams = await getStreams(tc.type, tc.id);
  const ms = Date.now() - t0;
  const apacheCount = streams.filter((s) => s.name.startsWith("ApacheTorrents")).length;
  const exttoCount = streams.filter((s) => s.name.startsWith("ExtTo")).length;
  console.log(`\n=== ${tc.label} (${ms}ms) -> total=${streams.length} (Apache=${apacheCount}, ExtTo=${exttoCount}) ===`);
  for (const s of streams.slice(0, 6)) {
    console.log(`  [${s.name.replace("\n", " ")}] ${s.description.replace(/\n/g, " — ")} (hash=${s.infoHash.slice(0, 10)}...)`);
  }
}
