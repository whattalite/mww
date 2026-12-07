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

                // 1. Проверяем, есть ли ник в списке хелперов (/helpers или /users)
                JsonElement helperEl = fetchNodeIgnoreCase("/helpers", nick);
                String sourceBranch = "/helpers/";
                if (helperEl == null || helperEl.isJsonNull()) {
                    helperEl = fetchNodeIgnoreCase("/users", nick);
                    sourceBranch = "/users/";
                }

                if (helperEl == null || helperEl.isJsonNull()) {
                    authState = AuthState.NOT_FOUND;
                    detailedStatus = "Ник не найден в списке хелперов";
                    return authState;
                }

                boolean allowed = true;
                String legacyHwid = "";
                if (helperEl.isJsonObject()) {
                    JsonObject obj = helperEl.getAsJsonObject();
                    allowed = !obj.has("allowed") || obj.get("allowed").getAsBoolean();
                    if (obj.has("hwid") && !obj.get("hwid").isJsonNull()) {
                        legacyHwid = obj.get("hwid").getAsString().trim();
                    }
                } else if (helperEl.isJsonPrimitive() && helperEl.getAsJsonPrimitive().isBoolean()) {
                    allowed = helperEl.getAsBoolean();
                }

                if (!allowed) {
                    authState = AuthState.NOT_FOUND;
                    detailedStatus = "Доступ для ника отключён";
                    return authState;
                }

                // 2. Проверяем оккупацию ника в /bindings/<nick>.json
                String bindingUrl = FIREBASE_URL + "/bindings/" + encodePath(keyLower) + ".json";
                HttpRequest bindGet = HttpRequest.newBuilder(URI.create(bindingUrl))
                        .timeout(Duration.ofSeconds(8))
                        .GET()
                        .build();
                HttpResponse<String> bindResp = HTTP.send(bindGet, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (bindResp.statusCode() != 200) {
                    authState = AuthState.ERROR;
                    detailedStatus = "HTTP " + bindResp.statusCode() + " при проверке привязки";
                    return authState;
                }

                boolean isOccupied = false;
                String boundHwid = legacyHwid;

                String bindBody = bindResp.body();
                if (bindBody != null && !bindBody.equals("null") && !bindBody.isBlank()) {
                    JsonElement bindEl = JsonParser.parseString(bindBody);
                    if (bindEl.isJsonObject()) {
                        JsonObject bObj = bindEl.getAsJsonObject();
                        isOccupied = bObj.has("occupied") && bObj.get("occupied").getAsBoolean();
                        if (bObj.has("hwid") && !bObj.get("hwid").isJsonNull()) {
                            String h = bObj.get("hwid").getAsString().trim();
                            if (!h.isEmpty()) {
                                boundHwid = h;
                            }
                        }
                    }
                }

                // 3. Если ник уже оккупирован и HWID не совпадает с текущим ПК — жёсткий отказ
                if ((isOccupied || !boundHwid.isEmpty()) && !boundHwid.equals(localHwid)) {
                    authState = AuthState.HWID_MISMATCH;
                    detailedStatus = "Ник уже оккупирован другим ПК";
                    return authState;
                }

                // 4. Оккупируем ник за текущим ПК (если ещё не был закреплён)
                if (!isOccupied || boundHwid.isEmpty()) {
                    JsonObject bindPayload = new JsonObject();
                    bindPayload.addProperty("nick", nick);
                    bindPayload.addProperty("hwid", localHwid);
                    bindPayload.addProperty("occupied", true);
                    bindPayload.addProperty("claimedAt", System.currentTimeMillis());

                    HttpRequest putReq = HttpRequest.newBuilder(URI.create(bindingUrl))
                            .timeout(Duration.ofSeconds(8))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(GSON.toJson(bindPayload), StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<String> putResp = HTTP.send(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (putResp.statusCode() < 200 || putResp.statusCode() >= 300) {
                        authState = AuthState.ERROR;
                        detailedStatus = "Не удалось закрепить ник (HTTP " + putResp.statusCode() + ")";
                        return authState;
                    }

                    if (helperEl.isJsonObject()) {
                        String exactKey = findExactKeyInBranch(sourceBranch.substring(0, sourceBranch.length() - 1), nick);
                        if (exactKey != null) {
                            JsonObject patch = new JsonObject();
                            patch.addProperty("hwid", localHwid);
                            patch.addProperty("occupied", true);
                            HttpRequest patchReq = HttpRequest.newBuilder(URI.create(FIREBASE_URL + sourceBranch + encodePath(exactKey) + ".json"))
                                    .timeout(Duration.ofSeconds(6))
                                    .header("Content-Type", "application/json")
                                    .method("PATCH", HttpRequest.BodyPublishers.ofString(GSON.toJson(patch), StandardCharsets.UTF_8))
                                    .build();
                            HTTP.send(patchReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                        }
                    }
                }

                AutoModerClient.config.myNick = nick;
                AutoModerClient.saveConfig();
                helpersCache.add(keyLower);
                authState = AuthState.AUTHORIZED;
                detailedStatus = "Авторизован (ник закреплён)";

                syncAllAsync();
                return authState;
            } catch (Exception e) {
                authState = AuthState.ERROR;
                detailedStatus = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                return authState;
            }
        });
    }

    public static void adminUnlockNick(String nick) {
        if (nick == null || nick.isBlank()) return;
        String keyLower = nick.trim().toLowerCase(Locale.ROOT);
        CompletableFuture.runAsync(() -> {
            try {
                HttpRequest delBind = HttpRequest.newBuilder(URI.create(FIREBASE_URL + "/bindings/" + encodePath(keyLower) + ".json"))
                        .timeout(Duration.ofSeconds(6))
                        .DELETE()
                        .build();
                HTTP.send(delBind, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

                JsonObject patch = new JsonObject();
                patch.addProperty("hwid", "");
                patch.addProperty("occupied", false);
                for (String branch : List.of("/helpers", "/users")) {
                    String exactKey = findExactKeyInBranch(branch, nick.trim());
                    if (exactKey != null) {
                        HttpRequest patchReq = HttpRequest.newBuilder(URI.create(FIREBASE_URL + branch + "/" + encodePath(exactKey) + ".json"))
                                .timeout(Duration.ofSeconds(6))
                                .header("Content-Type", "application/json")
                                .method("PATCH", HttpRequest.BodyPublishers.ofString(GSON.toJson(patch), StandardCharsets.UTF_8))
                                .build();
                        HTTP.send(patchReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) {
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
            loadHelpersFromBranch("/helpers.json", freshHelpers);
            loadHelpersFromBranch("/users.json", freshHelpers);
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
                String helperUrl = FIREBASE_URL + "/helpers/" + encodePath(key) + ".json";
                String userUrl = FIREBASE_URL + "/users/" + encodePath(key) + ".json";
                String bindUrl = FIREBASE_URL + "/bindings/" + encodePath(key) + ".json";
                if (add) {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(helperUrl))
                            .timeout(Duration.ofSeconds(6))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("true", StandardCharsets.UTF_8))
                            .build();
                    HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                } else {
                    for (String u : List.of(helperUrl, userUrl, bindUrl)) {
                        HttpRequest req = HttpRequest.newBuilder(URI.create(u))
                                .timeout(Duration.ofSeconds(6))
                                .DELETE()
                                .build();
                        HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    }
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
