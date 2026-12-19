import com.mongodb.client.*;
import com.mongodb.client.model.*;
import com.sun.net.httpserver.*;
import org.bson.Document;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ShopServer {

    static final boolean DEMO_MODE = true;   // true = OTP is returned to the page + printed in console (no SMS)
    static final int PORT = 8080, OTP_SECONDS = 60, MAX_TRIES = 3;
    static final long SESSION_MS = 24L * 60 * 60 * 1000;
    static final Path PUBLIC_DIR = Paths.get("public").toAbsolutePath().normalize();
    static final SecureRandom RNG = new SecureRandom();

    // Owner login: name ending with this code, e.g. "Ashwin 1317"
    static final String OWNER_CODE = "1317";
    static final Pattern OWNER_PATTERN = Pattern.compile("^(.+?)\\s*" + OWNER_CODE + "$");
    // Optional: set OWNER_PHONE so only your phone number can log in as owner
    static final String OWNER_PHONE = System.getenv().getOrDefault("OWNER_PHONE", "");

    static MongoCollection<Document> otps, customers, sessions;

    public static void main(String[] args) throws Exception {
        String uri = System.getenv().getOrDefault("MONGO_URI", "mongodb://localhost:27017");
        MongoDatabase db = MongoClients.create(uri).getDatabase("furniture_shop");
        otps = db.getCollection("otps");
        customers = db.getCollection("customers");
        sessions = db.getCollection("sessions");

        // MongoDB auto-deletes expired documents
        IndexOptions ttl = new IndexOptions().expireAfter(0L, TimeUnit.SECONDS);
        otps.createIndex(Indexes.ascending("expiresAt"), ttl);
        sessions.createIndex(Indexes.ascending("expiresAt"), ttl);
        sessions.createIndex(Indexes.ascending("token"), new IndexOptions().unique(true));
        customers.createIndex(Indexes.ascending("phone"), new IndexOptions().unique(true));

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/api/send-otp", ShopServer::sendOtp);
        server.createContext("/api/verify-otp", ShopServer::verifyOtp);
        server.createContext("/api/me", ShopServer::me);
        server.createContext("/api/logout", ShopServer::logout);
        server.createContext("/", ShopServer::staticFiles);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("Open  http://localhost:" + PORT);
    }

    // ---------- POST /api/send-otp  {name, phone} ----------
    static void sendOtp(HttpExchange ex) throws IOException {
        try {
            if (!ex.getRequestMethod().equals("POST")) { json(ex, 405, err("POST only")); return; }
            Document in = readBody(ex);
            String rawName = Optional.ofNullable(in.getString("name")).orElse("").trim();
            String phone = Optional.ofNullable(in.getString("phone")).orElse("");

            // name ending with 1317  ->  owner login
            boolean owner = false;
            String name = rawName;
            Matcher m = OWNER_PATTERN.matcher(rawName);
            if (m.matches()) { owner = true; name = m.group(1).trim(); }

            if (name.length() < 2 || name.length() > 50 || !phone.matches("\\d{10}")) {
                json(ex, 400, err("Enter a valid name and 10-digit phone number.")); return;
            }
            if (owner && !OWNER_PHONE.isEmpty() && !OWNER_PHONE.equals(phone)) {
                json(ex, 403, err("Owner access is not allowed for this phone number.")); return;
            }

            String code = String.format("%06d", RNG.nextInt(1_000_000));
            Date exp = new Date(System.currentTimeMillis() + OTP_SECONDS * 1000L);

            otps.replaceOne(Filters.eq("phone", phone),
                new Document("phone", phone).append("name", name).append("owner", owner)
                    .append("code", code).append("tries", 0).append("expiresAt", exp),
                new ReplaceOptions().upsert(true));

            System.out.println("OTP for " + phone + " = " + code + (owner ? "  (owner login)" : ""));
            Document out = new Document("ok", true);
            if (DEMO_MODE) out.append("demoOtp", code);
            json(ex, 200, out);
        } catch (Exception e) {
            e.printStackTrace();
            json(ex, 400, err("Bad request."));
        }
    }

    // ---------- POST /api/verify-otp  {phone, otp} ----------
    static void verifyOtp(HttpExchange ex) throws IOException {
        try {
            if (!ex.getRequestMethod().equals("POST")) { json(ex, 405, err("POST only")); return; }
            Document in = readBody(ex);
            String phone = Optional.ofNullable(in.getString("phone")).orElse("");
            String code = Optional.ofNullable(in.getString("otp")).orElse("");

            Document rec = otps.find(Filters.eq("phone", phone)).first();
            if (rec == null || rec.getDate("expiresAt").before(new Date())) {
                json(ex, 410, err("OTP expired. Please click Resend OTP.")); return;
            }
            int tries = rec.getInteger("tries", 0);
            if (tries >= MAX_TRIES) {
                json(ex, 429, err("Too many wrong attempts. Please click Resend OTP.")); return;
            }
            boolean match = MessageDigest.isEqual(
                rec.getString("code").getBytes(StandardCharsets.UTF_8),
                code.getBytes(StandardCharsets.UTF_8));
            if (!match) {
                otps.updateOne(Filters.eq("phone", phone), Updates.inc("tries", 1));
                int left = MAX_TRIES - tries - 1;
                if (left <= 0) { json(ex, 429, err("Too many wrong attempts. Please click Resend OTP.")); return; }
                json(ex, 401, err("Incorrect OTP. " + left + " attempt" + (left == 1 ? "" : "s") + " left."));
                return;
            }

            // ---- correct OTP ----
            otps.deleteOne(Filters.eq("phone", phone));
            String name = rec.getString("name");
            boolean owner = rec.getBoolean("owner", false);
            String role = owner ? "owner" : "customer";
            Date now = new Date();

            if (!owner) {   // only real customers are saved in the customers list
                customers.updateOne(Filters.eq("phone", phone),
                    Updates.combine(Updates.set("name", name), Updates.set("lastLogin", now),
                                    Updates.setOnInsert("registeredAt", now)),
                    new UpdateOptions().upsert(true));
            }

            byte[] raw = new byte[32];
            RNG.nextBytes(raw);
            String token = HexFormat.of().formatHex(raw);
            sessions.insertOne(new Document("token", token).append("phone", phone).append("name", name)
                .append("role", role).append("expiresAt", new Date(now.getTime() + SESSION_MS)));

            ex.getResponseHeaders().add("Set-Cookie",
                "session=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + (SESSION_MS / 1000));
            json(ex, 200, new Document("ok", true).append("name", name).append("role", role)
                .append("redirect", owner ? "/owner.html" : "/furnichar_shop.html"));
        } catch (Exception e) {
            e.printStackTrace();
            json(ex, 400, err("Bad request."));
        }
    }

    // ---------- GET /api/me  -> who is logged in ----------
    static void me(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        Document s = getSession(ex);
        if (s == null) { json(ex, 401, err("Not logged in")); return; }
        json(ex, 200, new Document("ok", true).append("name", s.getString("name"))
            .append("phone", s.getString("phone")).append("role", s.getString("role")));
    }

    // ---------- POST /api/logout ----------
    static void logout(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) { json(ex, 405, err("POST only")); return; }
        Document s = getSession(ex);
        if (s != null) sessions.deleteOne(Filters.eq("token", s.getString("token")));
        ex.getResponseHeaders().add("Set-Cookie", "session=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0");
        json(ex, 200, new Document("ok", true));
    }

    // ---------- static files (public/) ----------
    static void staticFiles(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            // already logged in (session cookie still valid)? go straight to the right page, no second login
            if (path.equals("/") || path.equals("/security.html")) {
                Document s = getSession(ex);
                if (s != null) { redirect(ex, "owner".equals(s.getString("role")) ? "/owner.html" : "/furnichar_shop.html"); return; }
                if (path.equals("/")) { redirect(ex, "/security.html"); return; }
                ex.getResponseHeaders().set("Cache-Control", "no-store");
            }

            Path file = PUBLIC_DIR.resolve(path.substring(1)).normalize();
            if (!file.startsWith(PUBLIC_DIR) || !Files.isRegularFile(file)) {
                byte[] nf = "Not found".getBytes();
                ex.sendResponseHeaders(404, nf.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(nf); }
                return;
            }

            boolean shopPage = path.equals("/furnichar_shop.html");
            boolean ownerPage = path.equals("/owner.html");
            if (shopPage || ownerPage) {
                Document sess = getSession(ex);
                if (sess == null) { redirect(ex, "/security.html"); return; }                       // not verified
                if (ownerPage && !"owner".equals(sess.getString("role"))) { redirect(ex, "/furnichar_shop.html"); return; } // customer tried owner page
            }

            byte[] data = Files.readAllBytes(file);
            ex.getResponseHeaders().set("Content-Type", contentType(path));
            if (shopPage || ownerPage) ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(data); }
        } catch (Exception e) {
            ex.sendResponseHeaders(400, -1);
            ex.close();
        }
    }

    static Document getSession(HttpExchange ex) {
        String cookie = ex.getRequestHeaders().getFirst("Cookie");
        if (cookie == null) return null;
        for (String part : cookie.split(";")) {
            part = part.trim();
            if (part.startsWith("session=")) {
                String token = part.substring(8);
                return sessions.find(Filters.and(Filters.eq("token", token),
                        Filters.gt("expiresAt", new Date()))).first();
            }
        }
        return null;
    }

    // ---------- helpers ----------
    static Document readBody(HttpExchange ex) throws IOException {
        return Document.parse(new String(ex.getRequestBody().readNBytes(10_000), StandardCharsets.UTF_8));
    }
    static Document err(String m) { return new Document("ok", false).append("error", m); }
    static void json(HttpExchange ex, int code, Document body) throws IOException {
        byte[] b = body.toJson().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
    static void redirect(HttpExchange ex, String to) throws IOException {
        ex.getResponseHeaders().set("Location", to);
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }
    static String contentType(String p) {
        p = p.toLowerCase();
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".css"))  return "text/css; charset=utf-8";
        if (p.endsWith(".js"))   return "application/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".png"))  return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".svg"))  return "image/svg+xml";
        if (p.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }
}