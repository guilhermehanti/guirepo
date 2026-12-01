import assert from "node:assert/strict";
import worker from "../worker.mjs";
import { refreshCatalogs, updateProvider } from "../src/catalog-refresh.mjs";
import { configureCatalogStorage } from "../src/catalog-store.mjs";
import { getBrFlixEvents } from "../src/providers/brflixtv.mjs";

const records = new Map();
const writes = [];
const env = {CATALOG:{
  async get(key) { return records.has(key) ? JSON.parse(records.get(key)) : null; },
  async put(key, value) { records.set(key, value); writes.push(key); }
}};
let upstreamCalls = 0;
globalThis.fetch = async () => { upstreamCalls++; throw new Error("Unexpected upstream catalog request"); };
const request = () => new Request("https://addon.example/catalog/channel/grtv-canais.json");
assert.ok((await (await worker.fetch(request(), env)).json()).metas.length);
assert.equal(upstreamCalls, 0, "Cold catalog requests use bundled fallback, never scrape upstream");

const keys = ["brflixtv", "embedtv", "redecanaistv", "tvacabo", "reidosembeds"];
const calls = [];
const channels = Object.fromEntries(keys.map(provider => [provider, async () => {
  calls.push(provider);
  return [{provider, providerLabel:provider, name:"New Channel", target:{url:`https://${provider}.example/channel`}}];
}]));
const start = Date.UTC(2026, 10, 30, 12, 2);
await refreshCatalogs({cron:"2,12,22,32,42 * * * *", scheduledTime:start}, env, {channels});
assert.deepEqual(calls, ["brflixtv"], "Only one channel provider refreshed per slot");
assert.equal(writes.length, 1);
const saved = JSON.parse(records.get("catalog:v1:channels"));
assert.ok(saved.items.some(item => item.name === "New Channel"));
assert.ok(saved.items.some(item => item.sources.some(source => source.provider === "embedtv")), "Other providers preserved");

const event = {provider:"brflixtv", providerLabel:"BRFlix TV", title:"Team A x Team B", sortKey:"2026113013:00", timeStr:"13:00", targets:[]};
const events = {brflixtv:async () => [event], tvacabo:async () => [], embedtv:async () => [], reidosembeds:async () => []};
await refreshCatalogs({cron:"*/5 * * * *", scheduledTime:start}, env, {events});
assert.equal(JSON.parse(records.get("catalog:v1:events")).items.length, 1);
assert.equal(writes.length, 2, "One write per agenda refresh, not one write per provider");
events.brflixtv = async () => { throw new Error("Provider unavailable"); };
await refreshCatalogs({cron:"*/5 * * * *", scheduledTime:start + 300_000}, env, {events});
assert.equal(JSON.parse(records.get("catalog:v1:events")).items.length, 1, "Failure preserves last valid agenda");
events.brflixtv = async () => [];
await refreshCatalogs({cron:"*/5 * * * *", scheduledTime:start + 600_000}, env, {events});
assert.equal(JSON.parse(records.get("catalog:v1:events")).items.length, 0, "Successful empty agenda removes finished events");

let attempts = 0;
const fail = async () => { attempts++; throw new Error("offline"); };
const failed = await updateProvider({items:[event]}, fail, start, 300_000, true);
const failedAgain = await updateProvider(failed, fail, start + 300_000, 300_000, true);
await updateProvider(failedAgain, fail, start + 600_000, 300_000, true);
assert.equal(attempts, 2, "Repeated failure delays next retry");
globalThis.fetch = async () => new Response("blocked", {status:403});
await assert.rejects(getBrFlixEvents({strict:true}));
assert.deepEqual(await getBrFlixEvents(), []);
configureCatalogStorage(undefined);
console.log("Catalog scheduling passed: no request-time scrape, one provider per slot, persistent fallback, empty agenda removal, bounded writes and backoff.");
