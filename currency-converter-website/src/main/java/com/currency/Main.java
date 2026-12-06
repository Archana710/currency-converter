package com.currency;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Currency Converter Website - Java backend.
 *
 * Public:   GET /api/rates, GET /api/convert, GET /api/chart, POST /api/register, POST /api/login, GET /api/me
 * Logged in: GET /api/history, POST /api/history/clear, GET /api/favorites,
 *            POST /api/favorites/add, POST /api/favorites/remove, POST /api/logout
 */
public class Main {

    private static final RateService rates = new RateService();
    private static final Database db = new Database();
    private static final int SESSION_SECONDS = 7 * 24 * 60 * 60; // 7 days

    interface Route {
        void handle(HttpExchange ex) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        db.init();

        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));

        server.createContext("/api/rates", safe(Main::handleRates));
        server.createContext("/api/convert", safe(Main::handleConvert));
        server.createContext("/api/chart", safe(Main::handleChart));
        server.createContext("/api/register", safe(Main::handleRegister));
        server.createContext("/api/login", safe(Main::handleLogin));
        server.createContext("/api/logout", safe(Main::handleLogout));
        server.createContext("/api/me", safe(Main::handleMe));
        server.createContext("/api/history/clear", safe(Main::handleHistoryClear));
        server.createContext("/api/history", safe(Main::handleHistory));
        server.createContext("/api/favorites/add", safe(Main::handleFavoriteAdd));
        server.createContext("/api/favorites/remove", safe(Main::handleFavoriteRemove));
        server.createContext("/api/favorites", safe(Main::handleFavorites));
        server.createContext("/", safe(Main::handleStatic));

        server.start();
        System.out.println("Server started: http://localhost:" + port);
    }

    // =============== Currency APIs ===============

    private static void handleRates(HttpExchange ex) throws Exception {
        rates.refreshIfNeeded();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("base", "USD");
        out.put("source", rates.getSource());
        out.put("rates", rates.getRates());
        json(ex, 200, out);
    }

    private static void handleConvert(HttpExchange ex) throws Exception {
        rates.refreshIfNeeded();

        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String from = q.getOrDefault("from", "").toUpperCase();
        String to = q.getOrDefault("to", "").toUpperCase();

        if (!rates.supports(from) || !rates.supports(to)) {
            error(ex, 400, "Invalid currency code");
            return;
        }

        double amount;
        try {
            amount = Double.parseDouble(q.getOrDefault("amount", ""));
        } catch (NumberFormatException e) {
            error(ex, 400, "Amount must be a number");
            return;
        }
        if (Double.isNaN(amount) || Double.isInfinite(amount) || amount < 0) {
            error(ex, 400, "Amount must be zero or more");
            return;
        }

        double result = round(rates.convert(amount, from, to), 2);
        double rate = round(rates.convert(1, from, to), 6);
        amount = round(amount, 2);

        // Save to history only if the user is logged in
        Database.UserInfo user = currentUser(ex);
        if (user != null) {
            db.addHistory(user.id(), from, to, amount, result, rate);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("amount", amount);
        out.put("result", result);
        out.put("rate", rate);
        out.put("source", rates.getSource());
        out.put("saved", user != null);
        json(ex, 200, out);
    }

    private static void handleChart(HttpExchange ex) throws Exception {
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String from = q.getOrDefault("from", "").toUpperCase();
        String to = q.getOrDefault("to", "").toUpperCase();

        if (!rates.supports(from) || !rates.supports(to)) {
            error(ex, 400, "Invalid currency code");
            return;
        }
        if (from.equals(to)) {
            error(ex, 400, "Choose two different currencies");
            return;
        }

        try {
            List<Map<String, Object>> points = rates.history(from, to);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("from", from);
            out.put("to", to);
            out.put("points", points);
            json(ex, 200, out);
        } catch (Exception e) {
            System.out.println("Chart error: " + e.getMessage());
            error(ex, 502, "Rate history is not available right now");
        }
    }

    // =============== Login APIs ===============

    private static void handleRegister(HttpExchange ex) throws Exception {
        if (!isMethod(ex, "POST")) return;

        Map<String, String> form = readForm(ex);
        String username = form.getOrDefault("username", "").trim().toLowerCase();
        String password = form.getOrDefault("password", "");

        if (!username.matches("[a-z0-9_]{3,30}")) {
            error(ex, 400, "Username must be 3-30 characters: letters, numbers or underscore");
            return;
        }
        if (password.length() < 6 || password.length() > 100) {
            error(ex, 400, "Password must be at least 6 characters");
            return;
        }
        if (!db.createUser(username, Security.hashPassword(password))) {
            error(ex, 409, "This username is already taken");
            return;
        }

        Database.UserRecord user = db.findUser(username);
        startSession(ex, user.id(), user.username());
    }

    private static void handleLogin(HttpExchange ex) throws Exception {
        if (!isMethod(ex, "POST")) return;

        Map<String, String> form = readForm(ex);
        String username = form.getOrDefault("username", "").trim().toLowerCase();
        String password = form.getOrDefault("password", "");

        Database.UserRecord user = db.findUser(username);
        if (user == null || !Security.verifyPassword(password, user.passwordHash())) {
            error(ex, 401, "Wrong username or password");
            return;
        }
        startSession(ex, user.id(), user.username());
    }

    private static void handleLogout(HttpExchange ex) throws Exception {
        if (!isMethod(ex, "POST")) return;
        db.deleteSession(getCookie(ex, "session"));
        setSessionCookie(ex, "", 0);
        json(ex, 200, Map.of("ok", true));
    }

    private static void handleMe(HttpExchange ex) throws Exception {
        Database.UserInfo user = currentUser(ex);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("loggedIn", user != null);
        if (user != null) {
            out.put("username", user.username());
        }
        json(ex, 200, out);
    }

    private static void startSession(HttpExchange ex, long userId, String username) throws Exception {
        String token = db.createSession(userId);
        setSessionCookie(ex, token, SESSION_SECONDS);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("username", username);
        json(ex, 200, out);
    }

    // =============== History APIs (login required) ===============

    private static void handleHistory(HttpExchange ex) throws Exception {
        Database.UserInfo user = requireUser(ex);
        if (user == null) return;
        json(ex, 200, db.getHistory(user.id()));
    }

    private static void handleHistoryClear(HttpExchange ex) throws Exception {
        if (!isMethod(ex, "POST")) return;
        Database.UserInfo user = requireUser(ex);
        if (user == null) return;
        db.clearHistory(user.id());
        json(ex, 200, Map.of("ok", true));
    }

    // =============== Favourite APIs (login required) ===============

    private static void handleFavorites(HttpExchange ex) throws Exception {
        Database.UserInfo user = requireUser(ex);
        if (user == null) return;
        json(ex, 200, db.getFavorites(user.id()));
    }

    private static void handleFavoriteAdd(HttpExchange ex) throws Exception {
        if (!isMethod(ex, "POST")) return;
        Database.UserInfo user = requireUser(ex);
        if (user == null) return;

        Map<String, String> form = readForm(ex);
        String from = form.getOrDefault("from", "").toUpperCase();
        String to = form.getOrDefault("to", "").toUpperCase();
        if (!rates.supports(from) || !rates.supports(to) || from.equals(to)) {
            error(ex, 400, "Choose two different valid currencies");
            return;
        }
        db.addFavorite(user.id(), from, to);
        json(ex, 200, Map.of("ok", true));
    }

    private static void handleFavoriteRemove(HttpExchange ex) throws Exception {
        if (!isMethod(ex, "POST")) return;
        Database.UserInfo user = requireUser(ex);
        if (user == null) return;

        Map<String, String> form = readForm(ex);
        db.removeFavorite(user.id(), form.getOrDefault("from", "").toUpperCase(),
                form.getOrDefault("to", "").toUpperCase());
        json(ex, 200, Map.of("ok", true));
    }

    // =============== Website files (static folder) ===============

    private static void handleStatic(HttpExchange ex) throws Exception {
        String path = ex.getRequestURI().getPath();
        if (path.equals("/")) {
            path = "/index.html";
        }

        Path base = Paths.get("static").toAbsolutePath().normalize();
        Path file = base.resolve(path.substring(1)).normalize();

        if (!file.startsWith(base) || !Files.isRegularFile(file)) {
            send(ex, 404, "text/plain; charset=utf-8", "404 - Not Found");
            return;
        }

        byte[] data = Files.readAllBytes(file);
        ex.getResponseHeaders().set("Content-Type", contentType(file.toString()));
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(data);
        }
    }

    // =============== Helpers ===============

    private static HttpHandler safe(Route route) {
        return ex -> {
            try {
                route.handle(ex);
            } catch (Exception e) {
                e.printStackTrace();
                try {
                    error(ex, 500, "Server error");
                } catch (Exception ignored) {
                    // response was already started
                }
            } finally {
                ex.close();
            }
        };
    }

    private static Database.UserInfo currentUser(HttpExchange ex) throws Exception {
        return db.getSessionUser(getCookie(ex, "session"));
    }

    private static Database.UserInfo requireUser(HttpExchange ex) throws Exception {
        Database.UserInfo user = currentUser(ex);
        if (user == null) {
            error(ex, 401, "Please login first");
        }
        return user;
    }

    private static boolean isMethod(HttpExchange ex, String method) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase(method)) {
            error(ex, 405, "Method not allowed");
            return false;
        }
        return true;
    }

    private static String getCookie(HttpExchange ex, String name) {
        List<String> headers = ex.getRequestHeaders().get("Cookie");
        if (headers == null) return null;
        for (String header : headers) {
            for (String part : header.split(";")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && kv[0].equals(name)) {
                    return kv[1];
                }
            }
        }
        return null;
    }

    private static void setSessionCookie(HttpExchange ex, String token, int maxAgeSeconds) {
        boolean https = "https".equalsIgnoreCase(ex.getRequestHeaders().getFirst("X-Forwarded-Proto"));
        ex.getResponseHeaders().add("Set-Cookie",
                "session=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + maxAgeSeconds
                        + (https ? "; Secure" : ""));
    }

    private static Map<String, String> readForm(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readNBytes(10_000), StandardCharsets.UTF_8);
        return parseQuery(body);
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null || raw.isEmpty()) return map;
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            String key = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
            String val = kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "";
            map.put(key, val);
        }
        return map;
    }

    private static double round(double value, int places) {
        double factor = Math.pow(10, places);
        return Math.round(value * factor) / factor;
    }

    private static String contentType(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        send(ex, status, "application/json; charset=utf-8", Json.toJson(body));
    }

    private static void error(HttpExchange ex, int status, String message) throws IOException {
        json(ex, status, Map.of("error", message));
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
