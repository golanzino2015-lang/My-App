const express = require("express");
const crypto = require("crypto");
const fs = require("fs");
const path = require("path");

const PORT = process.env.PORT || 3000;
const DATA_FILE = process.env.DATA_FILE || path.join(__dirname, "data.json");

// ---------- storage (a JSON file) ----------
function load() {
  try {
    return JSON.parse(fs.readFileSync(DATA_FILE, "utf8"));
  } catch {
    return { adminKey: null, keys: {}, links: {} };
  }
}
const db = load();
db.keys ||= {};
db.links ||= {};
function save() {
  const tmp = DATA_FILE + ".tmp";
  fs.writeFileSync(tmp, JSON.stringify(db, null, 2));
  fs.renameSync(tmp, DATA_FILE);
}

// Admin key: from the ADMIN_KEY environment variable, or generated once and saved.
let ADMIN_KEY = process.env.ADMIN_KEY;
if (!ADMIN_KEY) {
  if (!db.adminKey) {
    db.adminKey = "ADMIN-" + crypto.randomBytes(12).toString("hex").toUpperCase();
    save();
  }
  ADMIN_KEY = db.adminKey;
  console.log(`Admin key: ${ADMIN_KEY}  (set ADMIN_KEY to choose your own)`);
}

function sameText(a, b) {
  const ha = crypto.createHash("sha256").update(String(a)).digest();
  const hb = crypto.createHash("sha256").update(String(b)).digest();
  return crypto.timingSafeEqual(ha, hb);
}
function newBuyerKey() {
  const part = () => crypto.randomBytes(3).toString("hex").toUpperCase();
  return `BUYER-${part()}-${part()}-${part()}-${part()}`;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const PLACE_RE = /^\d{1,20}$/;

function robloxUrl(link) {
  const params = new URLSearchParams({ placeId: link.placeId });
  if (link.jobId) params.set("gameInstanceId", link.jobId);
  return "https://www.roblox.com/games/start?" + params.toString();
}

// ---------- app ----------
const app = express();
app.disable("x-powered-by");
app.use(express.json({ limit: "10kb" }));

function requireAdmin(req, res, next) {
  const key = req.get("x-admin-key") || "";
  if (!key || !sameText(key, ADMIN_KEY)) return res.status(401).json({ error: "Wrong admin key" });
  next();
}
function requireBuyer(req, res, next) {
  const key = (req.get("x-key") || "").trim();
  if (!key || !Object.hasOwn(db.keys, key)) return res.status(401).json({ error: "Invalid key" });
  req.buyerKey = key;
  next();
}

// --- admin API ---
app.post("/api/admin/check", requireAdmin, (req, res) => res.json({ ok: true }));

app.get("/api/admin/keys", requireAdmin, (req, res) => {
  const counts = {};
  for (const l of Object.values(db.links)) counts[l.owner] = (counts[l.owner] || 0) + 1;
  const keys = Object.entries(db.keys)
    .map(([key, k]) => ({ key, label: k.label, createdAt: k.createdAt, links: counts[key] || 0 }))
    .sort((a, b) => b.createdAt - a.createdAt);
  res.json({ keys });
});

app.post("/api/admin/keys", requireAdmin, (req, res) => {
  const label = String(req.body?.label || "").trim().slice(0, 60);
  const key = newBuyerKey();
  db.keys[key] = { label, createdAt: Date.now() };
  save();
  res.json({ key, label });
});

app.delete("/api/admin/keys/:key", requireAdmin, (req, res) => {
  const key = req.params.key;
  if (!Object.hasOwn(db.keys, key)) return res.status(404).json({ error: "Key not found" });
  delete db.keys[key];
  for (const [id, l] of Object.entries(db.links)) if (l.owner === key) delete db.links[id];
  save();
  res.json({ ok: true });
});

// --- buyer API ---
app.post("/api/buyer/check", requireBuyer, (req, res) => res.json({ ok: true }));

app.get("/api/links", requireBuyer, (req, res) => {
  const links = Object.entries(db.links)
    .filter(([, l]) => l.owner === req.buyerKey)
    .map(([id, l]) => ({ id, placeId: l.placeId, jobId: l.jobId, createdAt: l.createdAt, clicks: l.clicks || 0 }))
    .sort((a, b) => b.createdAt - a.createdAt);
  res.json({ links });
});

app.post("/api/links", requireBuyer, (req, res) => {
  const placeId = String(req.body?.placeId || "").trim();
  const jobId = String(req.body?.jobId || "").trim();
  if (!PLACE_RE.test(placeId)) return res.status(400).json({ error: "Place ID must be a number" });
  if (jobId && !UUID_RE.test(jobId))
    return res.status(400).json({ error: "Job ID must look like xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx" });
  const id = crypto.randomUUID();
  db.links[id] = { placeId, jobId: jobId.toLowerCase(), owner: req.buyerKey, createdAt: Date.now(), clicks: 0 };
  save();
  res.json({ id });
});

app.delete("/api/links/:id", requireBuyer, (req, res) => {
  const link = db.links[req.params.id];
  if (!link || link.owner !== req.buyerKey) return res.status(404).json({ error: "Link not found" });
  delete db.links[req.params.id];
  save();
  res.json({ ok: true });
});

// --- game name + icon from Roblox (fetched by the server, cached 1 hour) ---
const gameCache = new Map();
async function getJson(url) {
  const r = await fetch(url, { signal: AbortSignal.timeout(6000) });
  if (!r.ok) throw new Error(`HTTP ${r.status}`);
  return r.json();
}
async function gameInfo(placeId) {
  const hit = gameCache.get(placeId);
  if (hit && Date.now() - hit.at < 3600_000) return hit.info;
  const info = { placeId, name: null, image: null };
  const [thumb, uni] = await Promise.allSettled([
    getJson(`https://thumbnails.roblox.com/v1/places/gameicons?placeIds=${placeId}&returnPolicy=PlaceHolder&size=512x512&format=Png&isCircular=false`),
    getJson(`https://apis.roblox.com/universes/v1/places/${placeId}/universe`),
  ]);
  if (thumb.status === "fulfilled") {
    const t = thumb.value?.data?.[0];
    if (t?.state === "Completed" && t.imageUrl) info.image = t.imageUrl;
  }
  if (uni.status === "fulfilled" && uni.value?.universeId) {
    try {
      const g = await getJson(`https://games.roblox.com/v1/games?universeIds=${uni.value.universeId}`);
      info.name = g?.data?.[0]?.name || null;
    } catch {}
  }
  if (info.name || info.image) gameCache.set(placeId, { at: Date.now(), info });
  return info;
}
app.get("/api/game/:placeId", requireBuyer, async (req, res) => {
  const placeId = req.params.placeId;
  if (!PLACE_RE.test(placeId)) return res.status(400).json({ error: "Place ID must be a number" });
  res.json(await gameInfo(placeId));
});

// --- pages ---
const pub = path.join(__dirname, "public");
app.get("/admin", (req, res) => res.sendFile(path.join(pub, "admin.html")));
app.get("/", (req, res) => res.sendFile(path.join(pub, "index.html")));
app.use("/static", express.static(pub));

// --- the generated links: instant redirect ---
app.get("/:id", (req, res) => {
  const id = req.params.id;
  const link = UUID_RE.test(id) && db.links[id.toLowerCase()];
  if (!link) return res.status(404).sendFile(path.join(pub, "404.html"));
  link.clicks = (link.clicks || 0) + 1;
  save();
  res.set("Cache-Control", "no-store");
  res.redirect(302, robloxUrl(link));
});

app.listen(PORT, () => console.log(`Running on http://localhost:${PORT}`));
