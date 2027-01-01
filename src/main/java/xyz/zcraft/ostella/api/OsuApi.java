package xyz.zcraft.ostella.api;

import com.google.gson.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.ostella.config.AppConfig;
import xyz.zcraft.ostella.config.ConfiguredProxy;
import xyz.zcraft.ostella.data.TokenData;
import xyz.zcraft.ostella.data.mp.MultiplayerRoomScore;
import xyz.zcraft.ostella.data.score.ScoreFilter;
import xyz.zcraft.ostella.data.score.ScoreType;
import xyz.zcraft.ostella.db.SetMetaStore;
import xyz.zcraft.ostella.db.UserStatisticsStore;
import xyz.zcraft.ostella.db.data.UserStatRecord;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.ErrorCode;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.osu.model.*;
import xyz.zcraft.osu.model.multiplayer.Match;
import xyz.zcraft.osu.model.multiplayer.Room;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

public class OsuApi {
    public static final int MAX_USER_SCORES_LIMIT = 200;
    private static final Logger LOG = LogManager.getLogger(OsuApi.class);
    private static volatile HttpClient client = HttpClient.newBuilder().build();
    private static final String BASE_URL = "https://osu.ppy.sh/api/v2";
    private static final Gson GSON = new Gson();
    private static final int USER_SCORES_PAGE_LIMIT = 100;
    private static final CopyOnWriteArrayList<Consumer<UserStatRecord>> USER_STAT_OBSERVERS = new CopyOnWriteArrayList<>();

    public static void setProxy(ConfiguredProxy proxy) {
        if (client != null && !client.isTerminated()) {
            try {
                client.close();
            } catch (Exception e) {
                LOG.error("Error closing old HTTP client", e);
            }
        }

        client = HttpClient.newBuilder().proxy(proxy.getProxy()).build();
    }

    private static void observeUser(User user) {
        if (user == null || ApiActivity.isBackground()) return;
        final UserStatRecord record = UserStatRecord.from(user);
        UserStatisticsStore.updateStat(record);
        UserStatisticsStore.recordHistory(record);
    }

    private static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        if (ApiActivity.isBackground()) {
            ApiActivity.checkBackground();
            HttpRequest bounded = HttpRequest.newBuilder(request, (_, _) -> true)
                    .timeout(Duration.ofSeconds(30)).build();
            return client.send(bounded, handler);
        }
        ApiActivity.begin();
        try {
            return client.send(request, handler);
        } finally {
            ApiActivity.end();
        }
    }

    public static TokenData getToken(AppConfig conf) {
        try {
            final JsonObject payload = new JsonObject();
            payload.addProperty("client_id", conf.osu().clientId());
            payload.addProperty("client_secret", conf.osu().clientSecret());
            payload.addProperty("grant_type", "client_credentials");
            payload.addProperty("scope", "public");

            final HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://osu.ppy.sh/oauth/token"))
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                throw new ApiException(ErrorCode.TOKEN_FETCH_FAILED, "osu! OAuth returned status " + response.statusCode());
            }
            final JsonElement parsed = JsonParser.parseString(response.body());
            if (parsed == null || !parsed.isJsonObject()) {
                throw new ApiException(ErrorCode.TOKEN_FETCH_FAILED, "Invalid token response JSON");
            }
            final JsonObject asJsonObject = parsed.getAsJsonObject();
            if (!asJsonObject.has("access_token") || !asJsonObject.has("expires_in")) {
                throw new ApiException(ErrorCode.TOKEN_FETCH_FAILED, "Missing token fields in response");
            }
            return new TokenData(
                    asJsonObject.get("access_token").getAsString(),
                    System.currentTimeMillis(),
                    asJsonObject.get("expires_in").getAsLong()
            );
        } catch (Exception e) {
            throw new ApiException(ErrorCode.TOKEN_FETCH_FAILED, "Failed to fetch token", e);
        }
    }

    public static Score getScore(TokenData tokenData, long scoreId) {
        LOG.debug("Fetching score with id {}", scoreId);

        try {
            final var request = newRequestBuilder(tokenData, "/scores/" + scoreId)
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() >= 400) {
                throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "osu! API returned status " + response.statusCode() + " for score " + scoreId);
            }
            final String body = response.body();
            final JsonElement parsed = JsonParser.parseString(body);
            if (parsed == null || !parsed.isJsonObject() || parsed.getAsJsonObject().has("error")) {
                return null;
            }

            final Score score = GSON.fromJson(body, Score.class);

            try {
                CacheService.cacheScoreJson(score);
                LOG.debug("Score {} cached", scoreId);
            } catch (IOException e) {
                LOG.warn("Failed to cache score for score id {}", scoreId, e);
            }

            return score;
        } catch (JsonSyntaxException | InterruptedException | IOException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "Failed to get score id " + scoreId, e);
        }
    }

    public static Score getLegacyScore(TokenData tokenData, long legacyScoreId) {
        LOG.debug("Fetching legacy score with id {}", legacyScoreId);

        try {
            final var request = newRequestBuilder(tokenData, "/scores/osu/" + legacyScoreId)
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() >= 400) {
                throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "osu! API returned status " + response.statusCode() + " for legacy score " + legacyScoreId);
            }
            final String body = response.body();
            final JsonElement parsed = JsonParser.parseString(body);
            if (parsed == null || !parsed.isJsonObject() || parsed.getAsJsonObject().has("error")) {
                return null;
            }

            // Not cached for now

            return GSON.fromJson(body, Score.class);
        } catch (JsonSyntaxException | InterruptedException | IOException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "Failed to get score id " + legacyScoreId, e);
        }
    }

    public static List<Score> getUserScores(TokenData tokenData, long uid, ScoreType mode, int limit) {
        return getUserScores(tokenData, uid, mode, limit, 0);
    }

    public static List<Score> getUserScores(TokenData tokenData, long uid, ScoreType mode, int limit, int offset) {
        LOG.debug("Fetching {} scores for user id {} in mode {}", mode.name().toLowerCase(), uid, mode.name().toLowerCase());
        try {
            String type = switch (mode) {
                case RECENT_PASS, RECENT -> "recent";
                case BEST -> "best";
                case FIRSTS -> "firsts";
                case PINNED -> "pinned";
            };
            boolean fail = switch (mode) {
                case RECENT_PASS, BEST, FIRSTS, PINNED -> false;
                case RECENT -> true;
            };
            final List<Score> scores = new ArrayList<>(limit);
            for (UserScoresPage page : userScoresPages(limit, offset)) {
                final String url = userScoresUrl(uid, type, fail, page);
                final var request = newRequestBuilder(tokenData, url).GET().build();
                final HttpResponse<String> send = send(request, HttpResponse.BodyHandlers.ofString());

                if (send.statusCode() == 404) {
                    throw new ApiException(ErrorCode.NO_USER_FOUND, "User not found for uid " + uid);
                }
                if (send.statusCode() >= 400) {
                    throw new ApiException(
                            ErrorCode.SCORE_FETCH_FAILED,
                            "osu! API returned status " + send.statusCode() + " for user " + uid + " scores"
                    );
                }

                JsonArray pageScores = JsonParser.parseString(send.body()).getAsJsonArray();
                for (JsonElement element : pageScores) {
                    final Score score = GSON.fromJson(element, Score.class);
                    if (score.getBeatmap() != null) {
                        score.getBeatmap().setBeatmapset(score.getBeatmapset());
                    }
                    scores.add(score);
                }

                if (pageScores.size() < page.limit()) {
                    break;
                }
            }
            return List.copyOf(scores);
        } catch (JsonSyntaxException | InterruptedException | IOException e) {
            throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "Failed to fetch scores for user id " + uid, e);
        }
    }

    static List<UserScoresPage> userScoresPages(int limit) {
        return userScoresPages(limit, 0);
    }

    static List<UserScoresPage> userScoresPages(int limit, int offset) {
        if (limit <= 0 || offset < 0 || (long) offset + limit > MAX_USER_SCORES_LIMIT) {
            throw new ApiException(
                    ErrorCode.ILLEGAL_ARGUMENT,
                    "Score range must be within positions 1 to " + MAX_USER_SCORES_LIMIT
            );
        }

        List<UserScoresPage> pages = new ArrayList<>(2);
        int endOffset = offset + limit;
        for (int pageOffset = offset; pageOffset < endOffset; pageOffset += USER_SCORES_PAGE_LIMIT) {
            pages.add(new UserScoresPage(Math.min(USER_SCORES_PAGE_LIMIT, endOffset - pageOffset), pageOffset));
        }
        return List.copyOf(pages);
    }

    static String userScoresUrl(long uid, String type, boolean includeFails, UserScoresPage page) {
        return "/users/%d/scores/%s?mode=osu&limit=%d%s&include_fails=%d".formatted(
                uid,
                type,
                page.limit(),
                page.offset() == 0 ? "" : "&offset=" + page.offset(),
                includeFails ? 1 : 0
        );
    }

    public static Score getUserBeatmapScore(TokenData tokenData, long uid, long beatmapId, String mods) {
        LOG.debug("Fetching score for user id {} on beatmap {} mod {}", uid, beatmapId, mods);
        try {
            var requestedMods = ModSettings.parse(mods);
            if (requestedMods.stream().anyMatch(mod -> mod.getSettings() != null && !mod.getSettings().isEmpty())) {
                var filter = ScoreFilter.parse("mod~" + ModSettings.format(requestedMods),
                        (id) -> {
                            try {
                                return CacheService.getReplayBlocking(tokenData, id);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        });
                final String url = "/beatmaps/%s/scores/users/%s/all?ruleset=osu&legacy_only=0";
                var request = newRequestBuilder(tokenData, url.formatted(beatmapId, uid)).GET().build();
                var response = JsonParser.parseString(send(request, HttpResponse.BodyHandlers.ofString()).body()).getAsJsonObject();
                if (!response.has("scores")) return null;
                Score matched = response.getAsJsonArray("scores").asList().stream()
                        .map(value -> GSON.fromJson(value, Score.class))
                        .filter(score -> filter.matches(score, () -> null, null))
                        .max(java.util.Comparator.comparingLong(score -> score.getTotalScore() == null ? 0 : score.getTotalScore()))
                        .orElse(null);
                return matched != null && matched.getBeatmap() == null ? getScore(tokenData, matched.getId()) : matched;
            }
            String url = "/beatmaps/%s/scores/users/%s?mode=osu";

            if (mods != null && !mods.isBlank()) {
                url += "&mods=" + URLEncoder.encode(requestedMods.isEmpty() ? "NM" : ModSettings.format(requestedMods), StandardCharsets.UTF_8);
            }

            final var request = newRequestBuilder(tokenData, String.format(url, beatmapId, uid))
                    .GET()
                    .build();

            final HttpResponse<String> httpResponse = send(request, HttpResponse.BodyHandlers.ofString());
            if (httpResponse.statusCode() == 404) {
                return null;
            }
            if (httpResponse.statusCode() >= 400) {
                throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "osu! API returned status " + httpResponse.statusCode() + " for beatmap " + beatmapId + " score");
            }
            final String body = httpResponse.body();
            final JsonElement parsed = JsonParser.parseString(body);
            if (parsed == null || !parsed.isJsonObject()) {
                return null;
            }
            final JsonObject obj = parsed.getAsJsonObject();
            if (obj.has("error") || !obj.has("score") || !obj.get("score").isJsonObject()) {
                return null;
            }

            return GSON.fromJson(obj.get("score").getAsJsonObject(), Score.class);
        } catch (JsonSyntaxException | InterruptedException | IOException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "Failed to fetch scores for " + uid + " on beatmap " + beatmapId, e);
        }
    }

    public static List<Score> getUserBeatmapScores(TokenData tokenData, long uid, long beatmapId) {
        LOG.debug("Fetching score for user id {} on beatmap id {}", uid, beatmapId);
        try {
            final String url = "/beatmaps/%s/scores/users/%s/all?ruleset=osu&legacy_only=0";
            var request = newRequestBuilder(tokenData, url.formatted(beatmapId, uid)).GET().build();
            var httpResponse = send(request, HttpResponse.BodyHandlers.ofString());
            if (httpResponse.statusCode() == 404) {
                return List.of();
            }
            if (httpResponse.statusCode() >= 400) {
                throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "osu! API returned status " + httpResponse.statusCode() + " for beatmap " + beatmapId + " scores");
            }
            var parsed = JsonParser.parseString(httpResponse.body());
            if (parsed == null || !parsed.isJsonObject()) return List.of();
            var response = parsed.getAsJsonObject();
            if (!response.has("scores") || !response.get("scores").isJsonArray()) return null;
            return response.getAsJsonArray("scores").asList().stream()
                    .map(value -> GSON.fromJson(value, Score.class)).toList();
        } catch (JsonSyntaxException | InterruptedException | IOException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "Failed to fetch scores for " + uid + " on beatmap " + beatmapId, e);
        }
    }

    public static Score getUserBeatmapScore(TokenData tokenData, long uid, long beatmapId) {
        return getUserBeatmapScore(tokenData, uid, beatmapId, null);
    }

    public static Room getCurrentRoom(String auth) {
        LOG.debug("Getting current room");
        try {
            final var request = newRequestBuilder(auth, "/rooms?mode=participated&type_group=realtime&is_active=true")
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new ApiException(
                        ErrorCode.UNAUTHORIZED,
                        "Unauthorized to fetch current room: status " + response.statusCode()
                );
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.ROOM_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " while fetching current room"
                );
            }

            final JsonElement jsonElement = JsonParser.parseString(response.body());
            if (!jsonElement.isJsonArray()) {
                if (jsonElement.isJsonObject() && jsonElement.getAsJsonObject().has("error")) {
                    return null;
                }
                throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Unexpected response while fetching current room");
            }

            final JsonArray arr = jsonElement.getAsJsonArray();

            if (arr.isEmpty()) {
                return null;
            }

            return GSON.fromJson(arr.get(0), Room.class);
        } catch (JsonSyntaxException | InterruptedException | IOException e) {
            throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Failed to fetch current room", e);
        }
    }

    public static UserExtended getUser(TokenData tokenData, long uid) {
        LOG.debug("Fetching user with id {}", uid);
        long requestedAt = System.currentTimeMillis();
        try {
            final var request = newRequestBuilder(tokenData, "/users/" + uid + "/osu")
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.USER_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for user " + uid
                );
            }

            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            final UserExtended userExtended = GSON.fromJson(json, UserExtended.class);
            observeUser(userExtended);
            return userExtended;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.USER_FETCH_FAILED, "Network failed to get user id " + uid, e);
        }
    }

    public static UserExtended getUser(TokenData tokenData, String username) {
        LOG.debug("Fetching user with username {}", username);
        long requestedAt = System.currentTimeMillis();
        try {
            final var request = newRequestBuilder(tokenData, "/users/@" + URLEncoder.encode(username.replace(" ", "_"), StandardCharsets.UTF_8))
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.USER_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for user @" + username
                );
            }

            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            final UserExtended userExtended = GSON.fromJson(json, UserExtended.class);
            observeUser(userExtended);
            return userExtended;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.USER_FETCH_FAILED, "Network failed to get user @" + username, e);
        }
    }

    public static List<User> getUsers(TokenData tokenData, List<Long> uids) {
        LOG.debug("Fetching users with ids {}", () -> Arrays.toString(uids.toArray()));
        StringBuilder sb = new StringBuilder("?");
        for (Long id : uids) {
            sb.append("ids[]=").append(id).append("&");
        }
        long requestedAt = System.currentTimeMillis();
        try {
            final var request = newRequestBuilder(tokenData, "/users" + sb)
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.USER_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for user " + Arrays.toString(uids.toArray())
                );
            }

            final String body = response.body();

            final JsonElement parsed = JsonParser.parseString(body);
            if (parsed == null || !parsed.isJsonObject()) {
                return List.of();
            }
            final JsonElement usersElem = parsed.getAsJsonObject().get("users");
            if (usersElem == null || !usersElem.isJsonArray()) {
                return List.of();
            }
            final JsonArray users = usersElem.getAsJsonArray();
            final LinkedList<User> userList = new LinkedList<>();
            users.forEach(u -> userList.add(GSON.fromJson(u, User.class)));
            userList.forEach(OsuApi::observeUser);
            return userList;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.USER_FETCH_FAILED, "Failed to get users with ids " + uids, e);
        }
    }

    public static List<Beatmapset> searchBeatmapset(TokenData tokenData, String queryString) {
        return searchBeatmapset(tokenData, queryString, null, null);
    }

    public static List<Beatmapset> searchBeatmapset(TokenData tokenData, String queryString, String status, String sort) {
        LOG.debug("Fetching beatmapsets for query {} status={} sort={}", queryString, status, sort);
        try {
            StringBuilder endpoint = new StringBuilder("/beatmapsets/search?m=0&q=")
                    .append(URLEncoder.encode(queryString, StandardCharsets.UTF_8));
            if (status != null && !status.isBlank() && !"leaderboard".equalsIgnoreCase(status)) {
                endpoint.append("&s=").append(URLEncoder.encode(status, StandardCharsets.UTF_8));
            }
            if (sort != null && !sort.isBlank()) {
                endpoint.append("&sort=").append(URLEncoder.encode(sort, StandardCharsets.UTF_8));
            }
            final var request = newRequestBuilder(tokenData, endpoint.toString())
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.BEATMAP_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " query " + queryString
                );
            }

            final String body = response.body();

            final LinkedList<Beatmapset> beatmapsets = new LinkedList<>();

            JsonParser.parseString(body).getAsJsonObject().get("beatmapsets").getAsJsonArray()
                    .forEach(e -> beatmapsets.add(GSON.fromJson(e, Beatmapset.class)));

            return beatmapsets;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.BEATMAPSET_FETCH_FAILED, "Failed to search beatmapsets with query " + queryString, e);
        }
    }

    public static List<Room> getRooms(TokenData tokenData) {
        LOG.debug("Fetching multiplayer rooms");
        try {
            final var request = newRequestBuilder(tokenData, "/rooms")
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.ROOM_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " getting rooms"
                );
            }

            final String body = response.body();

            final LinkedList<Room> rooms = new LinkedList<>();
            JsonParser.parseString(body).getAsJsonArray().forEach(
                    s -> rooms.add(GSON.fromJson(s, Room.class)));

            return rooms;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Failed to fetch rooms", e);
        }
    }

    public static Beatmapset getBeatmapset(TokenData tokenData, long setId) {
        LOG.debug("Fetching beatmapset with id {}", setId);
        try {
            final var request = newRequestBuilder(tokenData, "/beatmapsets/" + setId)
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.BEATMAPSET_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for beatmapset " + setId
                );
            }

            final String body = response.body();
            if (JsonParser.parseString(body).getAsJsonObject().has("error")) {
                return null;
            }
            final Beatmapset beatmapset = GSON.fromJson(body, Beatmapset.class);
            SetMetaStore.upsertBeatmapset(beatmapset);
            return beatmapset;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.BEATMAPSET_FETCH_FAILED, "Failed to get beatmapset id " + setId, e);
        }
    }

    public static Beatmapset getBeatmapsetFromBeatmap(TokenData tokenData, long beatmapId) {
        LOG.debug("Fetching beatmapset for beatmap id {}", beatmapId);
        try {
            final var request = newRequestBuilder(tokenData, "/beatmapsets/lookup?beatmap_id=" + beatmapId)
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.BEATMAPSET_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for beatmap " + beatmapId
                );
            }

            final String body = response.body();
            if (JsonParser.parseString(body).getAsJsonObject().has("error")) {
                return null;
            }
            final Beatmapset beatmapset = GSON.fromJson(body, Beatmapset.class);
            SetMetaStore.upsertBeatmapset(beatmapset);
            return beatmapset;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.BEATMAPSET_FETCH_FAILED, "Failed to get beatmapset for beatmap id " + beatmapId, e);
        }
    }

    public static BeatmapExtended getBeatmap(TokenData tokenData, long beatmapId) {
        LOG.debug("Fetching beatmap with id {}", beatmapId);
        try {
            final var request = newRequestBuilder(tokenData, "/beatmaps/" + beatmapId)
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.BEATMAP_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for beatmap " + beatmapId
                );
            }

            final String body = response.body();
            if (JsonParser.parseString(body).getAsJsonObject().has("error")) {
                return null;
            }
            return GSON.fromJson(body, BeatmapExtended.class);
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.BEATMAP_FETCH_FAILED, "Failed to get beatmap id " + beatmapId, e);
        }
    }

    public static Room getRoom(TokenData tokenData, long roomId) {
        LOG.debug("Fetching multiplayer room {}", roomId);
        try {
            final var request = newRequestBuilder(tokenData, "/rooms/" + roomId)
                    .GET()
                    .build();
            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                throw new ApiException(ErrorCode.NO_ROOM_FOUND, "Multiplayer room " + roomId + " was not found");
            }
            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.ROOM_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for room " + roomId
                );
            }

            Room room = GSON.fromJson(response.body(), Room.class);
            if (room == null || room.getId() <= 0) {
                throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Invalid response for room " + roomId);
            }
            return room;
        } catch (JsonSyntaxException | IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Failed to fetch room " + roomId, e);
        }
    }

    public static Room.PlaylistItem getRoomEventPlaylistItem(
            TokenData tokenData, long roomId, long playlistItemId
    ) {
        return getRoomEventPlaylistItems(tokenData, roomId).stream()
                .filter(item -> item.getId() == playlistItemId)
                .findFirst()
                .orElse(null);
    }

    public static List<Room.PlaylistItem> getRoomEventPlaylistItems(
            TokenData tokenData, long roomId
    ) {
        var items = new LinkedHashMap<Long, Room.PlaylistItem>();
        Long before = null;
        while (true) {
            JsonObject page = getRoomEventsPage(tokenData, roomId, before);
            if (page == null) return List.copyOf(items.values());
            eventPlaylistItems(page.toString()).forEach(item -> items.putIfAbsent(item.getId(), item));
            JsonArray events = page.getAsJsonArray("events");
            if (events.isEmpty()) {
                if (before != null) {
                    throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Incomplete event history for room " + roomId);
                }
                return List.copyOf(items.values());
            }
            long oldest = events.get(0).getAsJsonObject().get("id").getAsLong();
            if (oldest <= page.get("first_event_id").getAsLong()) {
                return List.copyOf(items.values());
            }
            if (before != null && oldest >= before) {
                throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Incomplete event history for room " + roomId);
            }
            before = oldest;
        }
    }

    private static JsonObject getRoomEventsPage(TokenData tokenData, long roomId, Long before) {
        LOG.debug("Fetching events for multiplayer room {}", roomId);
        try {
            String endpoint = "/rooms/" + roomId + "/events";
            if (before != null) {
                endpoint += "?before=" + before;
            }
            final var request = newRequestBuilder(tokenData, endpoint)
                    .GET()
                    .build();
            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.ROOM_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for room events " + roomId
                );
            }

            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (JsonSyntaxException | IOException | InterruptedException e) {
            throw new ApiException(
                    ErrorCode.ROOM_FETCH_FAILED,
                    "Failed to fetch events for room " + roomId,
                    e
            );
        }
    }

    static Room.PlaylistItem eventPlaylistItem(String body, long playlistItemId) {
        return eventPlaylistItems(body).stream()
                .filter(item -> item.getId() == playlistItemId)
                .findFirst()
                .orElse(null);
    }

    static List<Room.PlaylistItem> eventPlaylistItems(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        JsonArray playlistItems = root.has("playlist_items") && root.get("playlist_items").isJsonArray()
                ? root.getAsJsonArray("playlist_items")
                : new JsonArray();
        List<Room.PlaylistItem> result = new ArrayList<>(playlistItems.size());
        for (JsonElement element : playlistItems) {
            if (!element.isJsonObject()) {
                continue;
            }
            result.add(GSON.fromJson(element, Room.PlaylistItem.class));
        }
        return List.copyOf(result);
    }

    public static Match getMatch(TokenData tokenData, long matchId) {
        return getMatch(tokenData, matchId, false);
    }

    public static Match getMatchWithHistory(TokenData tokenData, long matchId) {
        return getMatch(tokenData, matchId, true);
    }

    private static Match getMatch(TokenData tokenData, long matchId, boolean includeHistory) {
        MatchPage latest = getMatchPage(tokenData, matchId, null);
        Match match = latest.match();
        if (!includeHistory || match.getEvents() == null || match.getEvents().isEmpty()) {
            return match;
        }

        long firstEventId = latest.firstEventId();
        var events = new LinkedList<>(match.getEvents());
        if (events.getFirst().getId() == firstEventId) {
            return match;
        }

        var users = new LinkedHashMap<Long, User>();
        match.getUsers().forEach(user -> users.put(user.getId(), user));
        while (events.getFirst().getId() > firstEventId) {
            long before = events.getFirst().getId();
            Match page = getMatchPage(tokenData, matchId, before).match();
            if (page.getEvents() == null || page.getEvents().isEmpty()
                    || page.getEvents().getLast().getId() >= before) {
                throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Incomplete event history for match " + matchId);
            }
            events.addAll(0, page.getEvents());
            page.getUsers().forEach(user -> users.putIfAbsent(user.getId(), user));
        }
        match.setEvents(List.copyOf(events));
        match.setUsers(List.copyOf(users.values()));
        return match;
    }

    private static MatchPage getMatchPage(TokenData tokenData, long matchId, Long before) {
        LOG.debug("Fetching stable multiplayer match {}", matchId);
        try {
            String endpoint = "/matches/" + matchId + "?limit=101";
            if (before != null) {
                endpoint += "&before=" + before;
            }
            final var request = newRequestBuilder(tokenData, endpoint)
                    .GET()
                    .build();
            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                throw new ApiException(ErrorCode.NO_ROOM_FOUND, "Multiplayer match " + matchId + " was not found");
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.ROOM_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for match " + matchId
                );
            }

            JsonObject page = GSON.fromJson(response.body(), JsonObject.class);
            Match match = GSON.fromJson(page, Match.class);
            if (match == null || match.getMatch() == null || match.getMatch().getId() <= 0) {
                throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Invalid response for match " + matchId);
            }
            return new MatchPage(match, page.get("first_event_id").getAsLong());
        } catch (JsonSyntaxException | IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.ROOM_FETCH_FAILED, "Failed to fetch match " + matchId, e);
        }
    }

    public static List<MultiplayerRoomScore> getRoomPlaylistScores(
            TokenData tokenData, long roomId, long playlistItemId
    ) {
        LOG.debug("Fetching scores for multiplayer room {} playlist item {}", roomId, playlistItemId);
        try {
            String endpoint = "/rooms/%d/playlist/%d/scores?limit=100&sort=score_desc"
                    .formatted(roomId, playlistItemId);
            final var request = newRequestBuilder(tokenData, endpoint).GET().build();
            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                throw new ApiException(ErrorCode.NO_SCORE_FOUND, "No scores for playlist item " + playlistItemId);
            }
            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.SCORE_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for room scores"
                );
            }

            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonArray scoreArray = root.has("scores") && root.get("scores").isJsonArray()
                    ? root.getAsJsonArray("scores")
                    : new JsonArray();
            List<MultiplayerRoomScore> scores = new ArrayList<>(scoreArray.size());
            for (JsonElement element : scoreArray) {
                JsonObject object = element.getAsJsonObject();
                Score score = GSON.fromJson(object, Score.class);
                if (score.getBeatmap() != null && score.getBeatmapset() != null) {
                    score.getBeatmap().setBeatmapset(score.getBeatmapset());
                }
                Integer position = object.has("position") && !object.get("position").isJsonNull()
                        ? object.get("position").getAsInt()
                        : null;
                scores.add(new MultiplayerRoomScore(score, position, multiplayerTeam(object)));
            }
            return List.copyOf(scores);
        } catch (JsonSyntaxException | IOException | InterruptedException e) {
            throw new ApiException(
                    ErrorCode.SCORE_FETCH_FAILED,
                    "Failed to fetch scores for room " + roomId + " playlist item " + playlistItemId,
                    e
            );
        }
    }

    private static String multiplayerTeam(JsonObject score) {
        if (score.has("team") && !score.get("team").isJsonNull()) {
            return score.get("team").getAsString();
        }
        if (score.has("match") && score.get("match").isJsonObject()) {
            JsonObject match = score.getAsJsonObject("match");
            if (match.has("team") && !match.get("team").isJsonNull()) {
                return match.get("team").getAsString();
            }
        }
        return null;
    }

    public static BeatmapExtended getBeatmapByChecksum(TokenData tokenData, String checksum) {
        LOG.debug("Fetching beatmap with checksum {}", checksum);
        try {
            final var request = newRequestBuilder(tokenData,
                    "/beatmaps/lookup?checksum=" + URLEncoder.encode(checksum, StandardCharsets.UTF_8))
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.BEATMAP_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for beatmap checksum " + checksum
                );
            }

            final JsonElement body = JsonParser.parseString(response.body());
            if (!body.isJsonObject() || body.getAsJsonObject().has("error")) {
                return null;
            }
            return GSON.fromJson(body, BeatmapExtended.class);
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.BEATMAP_FETCH_FAILED, "Failed to get beatmap checksum " + checksum, e);
        }
    }

    public static List<Score> getLatestPassedScores(TokenData tokenData) {
        LOG.debug("Fetching all passed scores");
        try {
            final var request = newRequestBuilder(tokenData, "/scores?ruleset=osu")
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.SCORE_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for all passed scores"
                );
            }

            final String body = response.body();
            final JsonElement rootElem = JsonParser.parseString(body);
            final JsonObject rootObj = rootElem.getAsJsonObject();

            if (rootObj.has("error")) {
                return null;
            }

            final JsonArray scoreArr = rootObj.get("scores").getAsJsonArray();

            List<Score> scores = new ArrayList<>(scoreArr.size());

            for (JsonElement jsonElement : scoreArr) {
                scores.add(GSON.fromJson(jsonElement, Score.class));
            }

            return scores;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.SCORE_FETCH_FAILED, "Failed to get all passed scores", e);
        }
    }

    public static byte[] getBeatmapBytes(long beatmapId) {
        LOG.debug("Fetching beatmap bytes with id {}", beatmapId);
        try {
            final var request = HttpRequest.newBuilder()
                    .uri(URI.create("https://osu.ppy.sh/osu/%s".formatted(beatmapId)))
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.BEATMAP_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for beatmap " + beatmapId
                );
            }

            return response.body();
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.BEATMAP_FETCH_FAILED, "Failed to get beatmap bytes for beatmap id " + beatmapId, e);
        }
    }

    private static HttpRequest.Builder newRequestBuilder(TokenData tokenData, String path) {
        return newRequestBuilder("Bearer " + tokenData.token(), path);
    }

    private static HttpRequest.Builder newRequestBuilder(String auth, String endpoint) {
        return HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + endpoint))
                .header("Content-Type", "application/json")
                .header("X-Api-Version", "20250410")
                .header("Accept", "application/json")
                .header("Authorization", auth);
    }

    public static byte[] getImageBytes(String url) {
        try {
            final var request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for img " + url
                );
            }

            return response.body();
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.IMAGE_FETCH_FAILED, "Failed to get image bytes for url " + url, e);
        }
    }

    public static byte[] getReplayBytes(TokenData tokenData, long id) {
        try {
            final var request = newRequestBuilder(tokenData, "/scores/" + id + "/download")
                    .GET()
                    .build();

            final HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() == 404) {
                throw new ApiException(
                        ErrorCode.REPLAY_UNAVAILABLE,
                        "Replay unavailable for score " + id
                );
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.REPLAY_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for replay " + id
                );
            }

            return response.body();
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.REPLAY_FETCH_FAILED, "Failed to get replay bytes for score id " + id, e);
        }
    }

    public static boolean isOsuApiHealthy(TokenData tokenData) {
        try {
            HttpRequest request = newRequestBuilder(tokenData, "/users/2/osu")
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    public static List<UserRelation> getFriends(String auth) {
        LOG.debug("Fetching friends");
        try {
            final var request = newRequestBuilder(auth, "/friends")
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.USER_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for friend list"
                );
            }

            final JsonArray users = JsonParser.parseString(response.body()).getAsJsonArray();
            final LinkedList<UserRelation> userList = new LinkedList<>();
            users.forEach(u -> userList.add(GSON.fromJson(u, UserRelation.class)));
            return userList;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.USER_FETCH_FAILED, "Network failed to get friend list", e);
        }
    }

    public static User getSelf(String auth) {
        LOG.debug("Fetching self");
        long requestedAt = System.currentTimeMillis();
        try {
            final var request = newRequestBuilder(auth, "/me")
                    .GET()
                    .build();

            final HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                return null;
            }

            if (response.statusCode() >= 400) {
                throw new ApiException(
                        ErrorCode.USER_FETCH_FAILED,
                        "osu! API returned status " + response.statusCode() + " for self data"
                );
            }

            final var json = JsonParser.parseString(response.body()).getAsJsonObject();
            final User user = GSON.fromJson(json, User.class);
            observeUser(user);
            return user;
        } catch (IOException | InterruptedException e) {
            throw new ApiException(ErrorCode.USER_FETCH_FAILED, "Network failed to get self data", e);
        }
    }

    private record MatchPage(Match match, long firstEventId) {
    }

    record UserScoresPage(int limit, int offset) {
    }
}

