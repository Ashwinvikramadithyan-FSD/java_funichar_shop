/* demo-api.js - GitHub Pages demo only.
   Replaces the Java server: /api/send-otp, /api/verify-otp, /api/me and /api/logout
   are answered here in the browser (login is saved in this browser's localStorage). */
(function () {
  const OWNER_CODE = "1317", OTP_MS = 60000, MAX_TRIES = 3, SESSION_MS = 24 * 60 * 60 * 1000;
  const OWNER_PATTERN = new RegExp("^(.+?)\\s*" + OWNER_CODE + "$");
  const get = k => { try { return JSON.parse(localStorage.getItem("demo_" + k)); } catch (e) { return null; } };
  const set = (k, v) => localStorage.setItem("demo_" + k, JSON.stringify(v));
  const del = k => localStorage.removeItem("demo_" + k);
  const reply = (status, body) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
  const err = (status, msg) => reply(status, { ok: false, error: msg });
  const real = window.fetch.bind(window);

  window.fetch = async function (url, opts) {
    const m = String(url).match(/(?:^|\/)api\/(send-otp|verify-otp|me|logout)$/);
    if (!m) return real(url, opts);
    const route = m[1], body = (() => { try { return JSON.parse((opts && opts.body) || "{}"); } catch (e) { return {}; } })();
    const now = Date.now();

    if (route === "send-otp") {
      const rawName = String(body.name || "").trim(), phone = String(body.phone || "");
      let name = rawName, owner = false;
      const o = rawName.match(OWNER_PATTERN);
      if (o) { owner = true; name = o[1].trim(); }          // name ending with 1317 = owner login
      if (name.length < 2 || name.length > 50 || !/^\d{10}$/.test(phone)) return err(400, "Enter a valid name and 10-digit phone number.");
      const code = String(Math.floor(Math.random() * 1000000)).padStart(6, "0");
      set("otp", { phone, name, owner, code, tries: 0, exp: now + OTP_MS });
      return reply(200, { ok: true, demoOtp: code });
    }

    if (route === "verify-otp") {
      const rec = get("otp");
      if (!rec || rec.phone !== String(body.phone || "") || rec.exp < now) return err(410, "OTP expired. Please click Resend OTP.");
      if (rec.tries >= MAX_TRIES) return err(429, "Too many wrong attempts. Please click Resend OTP.");
      if (rec.code !== String(body.otp || "")) {
        rec.tries++; set("otp", rec);
        const left = MAX_TRIES - rec.tries;
        if (left <= 0) return err(429, "Too many wrong attempts. Please click Resend OTP.");
        return err(401, "Incorrect OTP. " + left + " attempt" + (left === 1 ? "" : "s") + " left.");
      }
      del("otp");
      const role = rec.owner ? "owner" : "customer";
      set("session", { name: rec.name, phone: rec.phone, role, exp: now + SESSION_MS });
      return reply(200, { ok: true, name: rec.name, role, redirect: rec.owner ? "owner.html" : "furnichar_shop.html" });
    }

    if (route === "me") {
      const s = get("session");
      if (!s || s.exp < now) return err(401, "Not logged in");
      return reply(200, { ok: true, name: s.name, phone: s.phone, role: s.role });
    }

    del("session");            // logout
    return reply(200, { ok: true });
  };
})();