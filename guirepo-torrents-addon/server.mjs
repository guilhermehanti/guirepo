import http from "node:http";
import { handleRequest } from "./src/addon.mjs";

const PORT = Number(process.env.PORT || 7005);

const server = http.createServer(async (req, res) => {
  try {
    const host = req.headers.host || `127.0.0.1:${PORT}`;
    const url = `http://${host}${req.url || "/"}`;
    const webReq = new Request(url, {
      method: req.method,
      headers: req.headers
    });
    const webRes = await handleRequest(webReq);
    const headersObj = {};
    webRes.headers.forEach((v, k) => {
      headersObj[k] = v;
    });
    res.writeHead(webRes.status, headersObj);
    const buf = Buffer.from(await webRes.arrayBuffer());
    res.end(buf);
  } catch (err) {
    res.writeHead(500, { "Content-Type": "application/json; charset=utf-8" });
    res.end(JSON.stringify({ error: String(err?.message || err) }));
  }
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`GuiRepo Torrents Addon running at http://0.0.0.0:${PORT}/manifest.json`);
});
