/* shared.js - used by furnichar_shop.html and owner.html
   rating rules, order stages / tracking times, delivery boys and map distance (shortest road path) */
const SH = (() => {
  const MIN_PER_KM = 5;            // 1 km of road = 5 minutes of delivery time
  const DEMO_PLACED_MS = 30000;    // "Order Placed" stage lasts this long (or 10% of a very short trip)
  const BASE_REVIEWS = 30;         // every product starts with 30 reviews

  /* ---------- reviews: the rating comes from how many reviews the product has ---------- */
  const ratingFor = n => n > 500 ? 5 : n >= 102 ? 4.7 : n > 70 ? 3.6 : 2.5;
  const starStr = r => { const k = Math.max(0, Math.min(5, Math.round(r))); return "★".repeat(k) + "☆".repeat(5 - k); };
  const fmtRating = r => Number(r).toFixed(1);

  /* ---------- delivery boys ---------- */
  const BOYS = [["Murugan", "98400 11122"], ["Selvam", "98400 33344"], ["Ravi", "98400 55566"]];
  const boyOf = id => BOYS[(parseInt(String(id).slice(2)) || 0) % BOYS.length];

  /* ---------- order stages (o needs placedAt, deliveryAt, cancelled) ---------- */
  const placedPhase = o => Math.min(DEMO_PLACED_MS, Math.max(0, (o.deliveryAt - o.placedAt) * 0.1));
  function stage(o, now = Date.now()) {
    if (o.cancelled) return { stage: -1, key: "cancelled", pct: 0 };
    const total = Math.max(1, o.deliveryAt - o.placedAt), el = now - o.placedAt, P = placedPhase(o);
    const pct = Math.min(100, Math.max(3, el / total * 100));
    if (now >= o.deliveryAt) return { stage: 4, key: "delivered", pct: 100 };
    if (el < P) return { stage: 0, key: "placed", pct };
    const f = (el - P) / Math.max(1, total - P);
    return { stage: f < .25 ? 1 : f < .8 ? 2 : 3, key: "way", pct };
  }
  /* the date + time every step starts: placed, dispatched, in transit, out for delivery, delivered */
  function stepTimes(o) {
    const total = o.deliveryAt - o.placedAt, P = placedPhase(o), r = total - P;
    return [o.placedAt, o.placedAt + P, o.placedAt + P + .25 * r, o.placedAt + P + .8 * r, o.deliveryAt];
  }
  const durationMs = km => Math.max(60000, Math.round(km * MIN_PER_KM * 60000));
  function fmtDur(ms) {
    const m = Math.max(1, Math.round(ms / 60000));
    const d = Math.floor(m / 1440), h = Math.floor(m % 1440 / 60), mm = m % 60;
    return [d ? d + " d" : "", h ? h + " h" : "", mm || (!d && !h) ? mm + " min" : ""].filter(Boolean).join(" ");
  }
  const fmtKm = km => (km < 10 ? km.toFixed(1) : Math.round(km).toLocaleString("en-IN")) + " km";

  /* ---------- map: find a place, then the shortest road path between two places ---------- */
  const CITIES = {
    "mumbai":[19.076,72.8777], "delhi":[28.6139,77.209], "bengaluru":[12.9716,77.5946], "bangalore":[12.9716,77.5946],
    "chennai":[13.0827,80.2707], "hyderabad":[17.385,78.4867], "kolkata":[22.5726,88.3639], "pune":[18.5204,73.8567],
    "coimbatore":[11.0168,76.9558], "madurai":[9.9252,78.1198], "tiruchirappalli":[10.7905,78.7047], "trichy":[10.7905,78.7047],
    "salem":[11.6643,78.146], "erode":[11.341,77.7172], "tiruppur":[11.1085,77.3411], "vellore":[12.9165,79.1325],
    "tirunelveli":[8.7139,77.7567], "puducherry":[11.9416,79.8083], "kochi":[9.9312,76.2673], "thiruvananthapuram":[8.5241,76.9366],
    "ahmedabad":[23.0225,72.5714], "jaipur":[26.9124,75.7873], "lucknow":[26.8467,80.9462], "surat":[21.1702,72.8311],
    "nagpur":[21.1458,79.0882], "mysuru":[12.2958,76.6394], "mysore":[12.2958,76.6394], "visakhapatnam":[17.6868,83.2185],
    "chandigarh":[30.7333,76.7794], "bhopal":[23.2599,77.4126], "indore":[22.7196,75.8577], "patna":[25.5941,85.1376]
  };
  const cacheGet = k => { try { return (JSON.parse(localStorage.getItem("geoCache")) || {})[k]; } catch (e) { return undefined; } };
  const cacheSet = (k, v) => { try { const c = JSON.parse(localStorage.getItem("geoCache")) || {}; c[k] = v; localStorage.setItem("geoCache", JSON.stringify(c)); } catch (e) {} };
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  async function getJson(url, ms = 9000) {
    const ac = new AbortController(), t = setTimeout(() => ac.abort(), ms);
    try { const r = await fetch(url, { signal: ac.signal }); if (!r.ok) throw new Error("http " + r.status); return await r.json(); }
    finally { clearTimeout(t); }
  }
  /* "Flat 4, Anna Street, Gandhipuram, Coimbatore" -> also tries "Gandhipuram, Coimbatore", then "Coimbatore" */
  function variants(text) {
    const parts = text.split(",").map(s => s.trim()).filter(Boolean), out = [];
    if (parts.length > 1) for (let i = 0; i < parts.length && out.length < 4; i++) out.push(parts.slice(i).join(", "));
    else { const w = (parts[0] || "").split(" ").filter(Boolean); for (let i = 0; i < w.length && out.length < 3; i++) out.push(w.slice(i).join(" ")); }
    return out;
  }
  /* returns {ok:true, lat, lng, label} or {ok:false, reason:"notfound"|"network"} */
  async function geocode(text) {
    const norm = String(text || "").trim().replace(/\s+/g, " "), key = "g:" + norm.toLowerCase();
    if (norm.length < 3) return { ok: false, reason: "notfound" };
    const hit = cacheGet(key); if (hit) return hit;
    let network = false, tries = 0;
    for (const q of variants(norm)) {
      if (tries++) await sleep(1100);   // be gentle with the free map service
      try {
        const rows = await getJson("https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&countrycodes=in&q=" + encodeURIComponent(q));
        if (rows && rows[0]) { const r = { ok: true, lat: +rows[0].lat, lng: +rows[0].lon, label: norm }; cacheSet(key, r); return r; }
      } catch (e) { network = true; break; }
    }
    const low = norm.toLowerCase(), city = Object.keys(CITIES).find(c => new RegExp("\\b" + c + "\\b").test(low));
    if (city) return { ok: true, lat: CITIES[city][0], lng: CITIES[city][1], label: norm, approx: true };
    return { ok: false, reason: network ? "network" : "notfound" };
  }
  const haversine = (a, b) => {
    const R = 6371, rad = x => x * Math.PI / 180, dLat = rad(b.lat - a.lat), dLng = rad(b.lng - a.lng);
    const h = Math.sin(dLat / 2) ** 2 + Math.cos(rad(a.lat)) * Math.cos(rad(b.lat)) * Math.sin(dLng / 2) ** 2;
    return 2 * R * Math.asin(Math.sqrt(h));
  };
  /* shortest road path in km between two {lat,lng}; falls back to straight line x 1.3 if the route service is down */
  async function roadKm(a, b) {
    const key = ["r", a.lat.toFixed(3), a.lng.toFixed(3), b.lat.toFixed(3), b.lng.toFixed(3)].join(":");
    const hit = cacheGet(key); if (hit) return hit;
    try {
      const d = await getJson(`https://router.project-osrm.org/route/v1/driving/${a.lng},${a.lat};${b.lng},${b.lat}?overview=false`);
      if (d && d.routes && d.routes[0]) { const r = { km: d.routes[0].distance / 1000, mode: "road" }; cacheSet(key, r); return r; }
    } catch (e) {}
    return { km: haversine(a, b) * 1.3, mode: "estimate" };
  }

  return { MIN_PER_KM, BASE_REVIEWS, ratingFor, starStr, fmtRating, BOYS, boyOf, stage, stepTimes, placedPhase, durationMs, fmtDur, fmtKm, geocode, roadKm, haversine };
})();