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
            .connectTimeout(Duration.ofSeconds(6))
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
                String resolvedKey = keyLower;
                String url = FIREBASE_URL + "/users/" + encodePath(resolvedKey) + ".json";

                HttpRequest getReq = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(6))
                        .GET()
                        .build();
                HttpResponse<String> getResp = HTTP.send(getReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

                if (getResp.statusCode() != 200) {
                    authState = AuthState.ERROR;
                    detailedStatus = "HTTP " + getResp.statusCode();
                    return authState;
                }

                String body = getResp.body();
                JsonElement targetElement = (body != null && !body.equals("null") && !body.isBlank())
                        ? JsonParser.parseString(body)
                        : null;

                // Если по ключу в нижнем регистре пусто — ищем в /users.json без учёта регистра
                if (targetElement == null || targetElement.isJsonNull()) {
                    HttpRequest allReq = HttpRequest.newBuilder(URI.create(FIREBASE_URL + "/users.json"))
                            .timeout(Duration.ofSeconds(6))
                            .GET()
                            .build();
                    HttpResponse<String> allResp = HTTP.send(allReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    if (allResp.statusCode() == 200 && allResp.body() != null && !allResp.body().equals("null")) {
                        JsonObject allUsers = JsonParser.parseString(allResp.body()).getAsJsonObject();
                        for (Map.Entry<String, JsonElement> entry : allUsers.entrySet()) {
                            if (entry.getKey().trim().equalsIgnoreCase(nick)) {
                                resolvedKey = entry.getKey();
                                targetElement = entry.getValue();
                                url = FIREBASE_URL + "/users/" + encodePath(resolvedKey) + ".json";
                                break;
                            }
                        }
                    }
                }

                if (targetElement == null || targetElement.isJsonNull()) {
                    authState = AuthState.NOT_FOUND;
                    detailedStatus = "Ник не найден в базе";
                    return authState;
                }

                JsonObject userObj;
                if (targetElement.isJsonObject()) {
                    userObj = targetElement.getAsJsonObject();
                } else if (targetElement.isJsonPrimitive() && targetElement.getAsJsonPrimitive().isBoolean()) {
                    if (!targetElement.getAsBoolean()) {
                        authState = AuthState.NOT_FOUND;
                        detailedStatus = "Доступ отключён";
                        return authState;
                    }
                    userObj = new JsonObject();
                    userObj.addProperty("allowed", true);
                    userObj.addProperty("hwid", "");
                } else {
                    authState = AuthState.ERROR;
                    detailedStatus = "Неверный формат записи в Firebase";
                    return authState;
                }

                boolean allowed = !userObj.has("allowed") || userObj.get("allowed").getAsBoolean();
                if (!allowed) {
                    authState = AuthState.NOT_FOUND;
                    detailedStatus = "Доступ отключён";
                    return authState;
                }

                String savedHwid = (userObj.has("hwid") && !userObj.get("hwid").isJsonNull())
                        ? userObj.get("hwid").getAsString().trim()
                        : "";

                if (savedHwid.isEmpty()) {
                    JsonObject patch = new JsonObject();
                    patch.addProperty("hwid", localHwid);
                    patch.addProperty("nick", nick);
                    patch.addProperty("lastLogin", System.currentTimeMillis());

                    HttpRequest patchReq = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(6))
                            .header("Content-Type", "application/json")
                            .method("PATCH", HttpRequest.BodyPublishers.ofString(GSON.toJson(patch), StandardCharsets.UTF_8))
                            .build();
                    HTTP.send(patchReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                } else if (!savedHwid.equals(localHwid)) {
                    authState = AuthState.HWID_MISMATCH;
                    detailedStatus = "Привязан к другому ПК";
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
                detailedStatus = "Ошибка: " + e.getClass().getSimpleName() + (e.getMessage() != null ? " (" + e.getMessage() + ")" : "");
                return authState;
            }
        });
    }

    public static CompletableFuture<Void> syncAllAsync() {
        return CompletableFuture.runAsync(() -> {
            try {
                HttpRequest helpersReq = HttpRequest.newBuilder(URI.create(FIREBASE_URL + "/users.json"))
                        .timeout(Duration.ofSeconds(6))
                        .GET()
                        .build();
                HttpResponse<String> helpersResp = HTTP.send(helpersReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (helpersResp.statusCode() == 200 && helpersResp.body() != null && !helpersResp.body().equals("null")) {
                    JsonObject usersObj = JsonParser.parseString(helpersResp.body()).getAsJsonObject();
                    Set<String> freshHelpers = new HashSet<>();
                    for (Map.Entry<String, JsonElement> entry : usersObj.entrySet()) {
                        if (entry.getValue().isJsonObject()) {
                            JsonObject u = entry.getValue().getAsJsonObject();
                            boolean allowed = !u.has("allowed") || u.get("allowed").getAsBoolean();
                            if (allowed) {
                                freshHelpers.add(entry.getKey().toLowerCase(Locale.ROOT));
                            }
                        }
                    }
                    helpersCache.clear();
                    helpersCache.addAll(freshHelpers);
                }
            } catch (Exception ignored) {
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
