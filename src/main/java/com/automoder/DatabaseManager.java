package com.automoder;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public class DatabaseManager {

    public enum AuthState {
        UNKNOWN,
        CHECKING,
        AUTHORIZED,
        NOT_FOUND,
        HWID_MISMATCH,
        ERROR
    }

    public record PlayerNote(String nick, String text, String author, long updatedAt) {}

    private static final String FIREBASE_URL = "https://auto-punish-default-rtdb.europe-west1.firebasedatabase.app";
    private static final String ADMIN_KEY = "fish_N_ships01";
    private static final Gson GSON = new GsonBuilder().create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    private static volatile AuthState authState = AuthState.UNKNOWN;
    private static volatile String detailedStatus = "Ожидание проверки";

    private static final Set<String> helpersCache = ConcurrentHashMap.newKeySet();
    private static final Map<String, PlayerNote> notesCache = new ConcurrentHashMap<>();

    public static boolean isAuthorized() {
        return authState == AuthState.AUTHORIZED;
    }

    public static AuthState getAuthState() {
        return authState;
    }

    public static String getDetailedStatus() {
        return detailedStatus;
    }

    public static boolean checkAdminKey(String key) {
        return key != null && ADMIN_KEY.equals(key.trim());
    }

    public static Set<String> getHelpersSnapshot() {
        return new LinkedHashSet<>(helpersCache);
    }

    public static boolean isHelper(String nick) {
        if (nick == null || nick.isBlank()) return false;
        return helpersCache.contains(nick.trim().toLowerCase(Locale.ROOT));
    }

    public static Collection<PlayerNote> getAllNotesSnapshot() {
        return new ArrayList<>(notesCache.values());
    }

    public static PlayerNote getNote(String nick) {
        if (nick == null || nick.isBlank()) return null;
        return notesCache.get(nick.trim().toLowerCase(Locale.ROOT));
    }

    public static void verifySavedNickAsync() {
        String saved = AutoModerClient.config.myNick;
        if (saved == null || saved.isBlank()) {
            authState = AuthState.NOT_FOUND;
            detailedStatus = "Ник не привязан";
            syncAllAsync();
            return;
        }
        registerNickAsync(saved);
    }

    public static CompletableFuture<AuthState> registerNickAsync(String rawNick) {
        if (rawNick == null || rawNick.isBlank()) {
            authState = AuthState.NOT_FOUND;
            detailedStatus = "Пустой ник";
            return CompletableFuture.completedFuture(authState);
        }

        String nick = rawNick.trim();
        String keyLower = nick.toLowerCase(Locale.ROOT);
        authState = AuthState.CHECKING;
        detailedStatus = "Проверка " + nick + "...";

        return CompletableFuture.supplyAsync(() -> {
            try {
                String localHwid = getMachineHwid();
                String resolvedBranch = "/users/";
                String resolvedKey = keyLower;
                JsonElement targetElement = fetchNodeIgnoreCase("/users", nick);

                if (targetElement == null || targetElement.isJsonNull()) {
                    resolvedBranch = "/helpers/";
                    targetElement = fetchNodeIgnoreCase("/helpers", nick);
                }

                if (targetElement == null || targetElement.isJsonNull()) {
                    authState = AuthState.NOT_FOUND;
                    detailedStatus = "Ник не найден ни в /users, ни в /helpers";
                    return authState;
                }

                // Определяем точный ключ для PATCH
                String exactKey = findExactKeyInBranch(resolvedBranch.substring(0, resolvedBranch.length() - 1), nick);
                if (exactKey != null) {
                    resolvedKey = exactKey;
                }
                String targetUrl = FIREBASE_URL + resolvedBranch + encodePath(resolvedKey) + ".json";

                JsonObject userObj = new JsonObject();
                if (targetElement.isJsonObject()) {
                    userObj = targetElement.getAsJsonObject();
                } else if (targetElement.isJsonPrimitive()) {
                    if (targetElement.getAsJsonPrimitive().isBoolean() && !targetElement.getAsBoolean()) {
                        authState = AuthState.NOT_FOUND;
                        detailedStatus = "Доступ отключён";
                        return authState;
                    }
                    userObj.addProperty("allowed", true);
                    userObj.addProperty("hwid", "");
                }

                boolean allowed = !userObj.has("allowed") || userObj.get("allowed").getAsBoolean();
                if (!allowed) {
                    authState = AuthState.NOT_FOUND;
                    detailedStatus = "Доступ отключён (allowed=false)";
                    return authState;
                }

                String savedHwid = (userObj.has("hwid") && !userObj.get("hwid").isJsonNull())
                        ? userObj.get("hwid").getAsString().trim()
                        : "";

                if (savedHwid.isEmpty()) {
                    JsonObject patch = new JsonObject();
                    patch.addProperty("hwid", localHwid);
                    patch.addProperty("nick", nick);
                    patch.addProperty("allowed", true);
                    patch.addProperty("lastLogin", System.currentTimeMillis());

                    HttpRequest patchReq = HttpRequest.newBuilder(URI.create(targetUrl))
                            .timeout(Duration.ofSeconds(8))
                            .header("Content-Type", "application/json")
                            .method("PATCH", HttpRequest.BodyPublishers.ofString(GSON.toJson(patch), StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<String> patchResp = HTTP.send(patchReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (patchResp.statusCode() < 200 || patchResp.statusCode() >= 300) {
                        authState = AuthState.ERROR;
                        detailedStatus = "Ошибка записи HWID (HTTP " + patchResp.statusCode() + ")";
                        return authState;
                    }
                } else if (!savedHwid.equals(localHwid)) {
                    authState = AuthState.HWID_MISMATCH;
                    detailedStatus = "Ник уже привязан к другому ПК";
                    return authState;
                }

                AutoModerClient.config.myNick = nick;
                AutoModerClient.saveConfig();
                helpersCache.add(keyLower);
                authState = AuthState.AUTHORIZED;
                detailedStatus = "Авторизован";

                syncAllAsync();
                return authState;
            } catch (Exception e) {
                authState = AuthState.ERROR;
                detailedStatus = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                return authState;
            }
        });
    }

    private static JsonElement fetchNodeIgnoreCase(String branchPath, String nick) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(FIREBASE_URL + branchPath + ".json"))
                .timeout(Duration.ofSeconds(8))
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " при чтении " + branchPath);
        }
        String body = resp.body();
        if (body == null || body.equals("null") || body.isBlank()) {
            return null;
        }
        JsonElement root = JsonParser.parseString(body);
        if (root.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject().entrySet()) {
                if (entry.getKey().trim().equalsIgnoreCase(nick)) {
                    return entry.getValue();
                }
            }
        } else if (root.isJsonArray()) {
            for (JsonElement item : root.getAsJsonArray()) {
                if (item != null && item.isJsonPrimitive() && item.getAsString().trim().equalsIgnoreCase(nick)) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("allowed", true);
                    obj.addProperty("hwid", "");
                    return obj;
                }
            }
        }
        return null;
    }

    private static String findExactKeyInBranch(String branchPath, String nick) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(FIREBASE_URL + branchPath + ".json?shallow=true"))
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().equals("null")) {
                JsonElement el = JsonParser.parseString(resp.body());
                if (el.isJsonObject()) {
                    for (String k : el.getAsJsonObject().keySet()) {
                        if (k.trim().equalsIgnoreCase(nick)) {
                            return k;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static CompletableFuture<Void> syncAllAsync() {
        return CompletableFuture.runAsync(() -> {
            Set<String> freshHelpers = new HashSet<>();
            loadHelpersFromBranch("/users.json", freshHelpers);
            loadHelpersFromBranch("/helpers.json", freshHelpers);
            if (!freshHelpers.isEmpty()) {
                helpersCache.clear();
                helpersCache.addAll(freshHelpers);
            }

            try {
                HttpRequest notesReq = HttpRequest.newBuilder(URI.create(FIREBASE_URL + "/notes.json"))
                        .timeout(Duration.ofSeconds(6))
                        .GET()
                        .build();
                HttpResponse<String> notesResp = HTTP.send(notesReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (notesResp.statusCode() == 200) {
                    Map<String, PlayerNote> freshNotes = new ConcurrentHashMap<>();
                    String body = notesResp.body();
                    if (body != null && !body.equals("null") && !body.isBlank()) {
                        JsonObject notesObj = JsonParser.parseString(body).getAsJsonObject();
                        for (Map.Entry<String, JsonElement> entry : notesObj.entrySet()) {
                            if (entry.getValue().isJsonObject()) {
                                JsonObject n = entry.getValue().getAsJsonObject();
                                String nick = n.has("nick") ? n.get("nick").getAsString() : entry.getKey();
                                String text = n.has("text") ? n.get("text").getAsString() : "";
                                String author = n.has("author") ? n.get("author").getAsString() : "Staff";
                                long updated = n.has("updatedAt") ? n.get("updatedAt").getAsLong() : 0L;
                                if (!text.isBlank()) {
                                    freshNotes.put(entry.getKey().toLowerCase(Locale.ROOT), new PlayerNote(nick, text, author, updated));
                                }
                            }
                        }
                    }
                    notesCache.clear();
                    notesCache.putAll(freshNotes);
                }
            } catch (Exception ignored) {
            }
        });
    }

    private static void loadHelpersFromBranch(String path, Set<String> target) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(FIREBASE_URL + path))
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().equals("null")) {
                JsonElement root = JsonParser.parseString(resp.body());
                if (root.isJsonObject()) {
                    for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject().entrySet()) {
                        JsonElement val = entry.getValue();
                        if (val.isJsonObject()) {
                            JsonObject u = val.getAsJsonObject();
                            boolean allowed = !u.has("allowed") || u.get("allowed").getAsBoolean();
                            if (allowed) {
                                target.add(entry.getKey().trim().toLowerCase(Locale.ROOT));
                            }
                        } else if (val.isJsonPrimitive()) {
                            if (!val.getAsJsonPrimitive().isBoolean() || val.getAsBoolean()) {
                                target.add(entry.getKey().trim().toLowerCase(Locale.ROOT));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static CompletableFuture<Boolean> saveSharedNoteAsync(String nick, String text, String author) {
        String cleanNick = nick.trim();
        String key = cleanNick.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        PlayerNote note = new PlayerNote(cleanNick, text.trim(), author, now);
        notesCache.put(key, note);

        return CompletableFuture.supplyAsync(() -> {
            try {
                JsonObject obj = new JsonObject();
                obj.addProperty("nick", note.nick());
                obj.addProperty("text", note.text());
                obj.addProperty("author", note.author());
                obj.addProperty("updatedAt", note.updatedAt());

                String url = FIREBASE_URL + "/notes/" + encodePath(key) + ".json";
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(6))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(GSON.toJson(obj), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return resp.statusCode() >= 200 && resp.statusCode() < 300;
            } catch (Exception e) {
                return false;
            }
        });
    }

    public static CompletableFuture<Boolean> deleteSharedNoteAsync(String nick) {
        String key = nick.trim().toLowerCase(Locale.ROOT);
        notesCache.remove(key);

        return CompletableFuture.supplyAsync(() -> {
            try {
                String url = FIREBASE_URL + "/notes/" + encodePath(key) + ".json";
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(6))
                        .DELETE()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return resp.statusCode() >= 200 && resp.statusCode() < 300;
            } catch (Exception e) {
                return false;
            }
        });
    }

    public static void adminSetHelper(String nick, boolean add) {
        if (nick == null || nick.isBlank()) return;
        String cleanNick = nick.trim();
        String key = cleanNick.toLowerCase(Locale.ROOT);

        if (add) {
            helpersCache.add(key);
        } else {
            helpersCache.remove(key);
        }

        CompletableFuture.runAsync(() -> {
            try {
                String url = FIREBASE_URL + "/users/" + encodePath(key) + ".json";
                if (add) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("nick", cleanNick);
                    obj.addProperty("allowed", true);
                    obj.addProperty("hwid", "");

                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(6))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(GSON.toJson(obj), StandardCharsets.UTF_8))
                            .build();
                    HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                } else {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(6))
                            .DELETE()
                            .build();
                    HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                }
            } catch (Exception ignored) {
            }
        });
    }

    private static String encodePath(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String getMachineHwid() {
        try {
            String raw = System.getProperty("os.name", "")
                    + "|" + System.getProperty("os.arch", "")
                    + "|" + System.getProperty("user.name", "")
                    + "|" + System.getenv("COMPUTERNAME")
                    + "|" + System.getenv("PROCESSOR_IDENTIFIER");
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString().substring(0, 24);
        } catch (Exception e) {
            return "unknown_hwid";
        }
    }
}
