package xyz.zcraft.ostella.network.controller;

import com.google.gson.*;
import io.javalin.http.Context;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.NonNull;
import xyz.zcraft.ostella.api.OsuApi;
import xyz.zcraft.ostella.data.SearchResultItem;
import xyz.zcraft.ostella.db.SetMetaStore;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.*;
import xyz.zcraft.ostella.service.AsyncService;
import xyz.zcraft.ostella.service.CacheService;
import xyz.zcraft.ostella.service.MusicMatchService;
import xyz.zcraft.ostella.service.RenderService;
import xyz.zcraft.ostella.util.MusicMetaUtil;
import xyz.zcraft.ostella.util.TokenManager;
import xyz.zcraft.osu.model.Beatmap;
import xyz.zcraft.osu.model.BeatmapExtended;
import xyz.zcraft.osu.model.Beatmapset;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static xyz.zcraft.ostella.util.RequestUtil.*;

public class BeatmapsetController implements AutoCloseable {
    private static final Gson GSON = new Gson();
    private static final Logger LOG = LogManager.getLogger(BeatmapsetController.class);
    private static final Set<String> SEARCH_STATUSES = Set.of(
            "any", "leaderboard", "ranked", "qualified", "loved", "pending", "wip", "graveyard"
    );
    private static final Set<String> SEARCH_SORTS = Set.of(
            "relevance_desc", "title_desc", "title_asc", "artist_desc", "artist_asc",
            "difficulty_desc", "difficulty_asc", "ranked_desc", "ranked_asc",
            "rating_desc", "rating_asc", "plays_desc", "plays_asc",
            "favourites_desc", "favourites_asc", "updated_desc", "updated_asc"
    );
    public final RenderService renderer;
    public final AsyncService executor;
    public final TokenManager tokenManager;
    public final Router router;
    public final AtomicBoolean doCacheMeta = new AtomicBoolean(true);

    private final ConcurrentLinkedDeque<String> queryQueue = new ConcurrentLinkedDeque<>();
    private final ScheduledExecutorService scheduler;

    public BeatmapsetController(Router router) {
        this.router = router;
        this.renderer = router.renderer;
        this.tokenManager = router.tokenManager;
        this.executor = router.executor;

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "set-meta-fetch");
            thread.setDaemon(true);
            return thread;
        });

        scheduler.scheduleWithFixedDelay(() -> executor.tryBackground(doCacheMeta::get, () -> {
            final String q = queryQueue.pollFirst();
            if (q == null) {
                return;
            }
            var found = OsuApi.searchBeatmapset(tokenManager.getTokenData(), q);
            if (found != null) {
                SetMetaStore.upsertBeatmapset(found);
            }
        }), 0, 2, TimeUnit.SECONDS);

    }

    static List<SearchQuery> parseSearchQueries(String body) {
        try {
            JsonElement root = JsonParser.parseString(body);
            if (!root.isJsonObject() || !root.getAsJsonObject().has("queries")
                    || !root.getAsJsonObject().get("queries").isJsonArray()) {
                throw new IllegalArgumentException("Body must contain a queries array");
            }
            JsonArray array = root.getAsJsonObject().getAsJsonArray("queries");
            if (array.isEmpty() || array.size() > 100) {
                throw new IllegalArgumentException("queries must contain 1..100 items");
            }
            List<SearchQuery> queries = new ArrayList<>(array.size());
            for (JsonElement element : array) {
                if (element.isJsonObject()) {
                    JsonObject object = element.getAsJsonObject();
                    String title = searchText(object.get("title"), "title");
                    String artist = object.has("artist") ? searchText(object.get("artist"), "artist") : null;
                    queries.add(new SearchQuery.Meta(title, artist));
                } else {
                    queries.add(new SearchQuery.Literal(searchText(element, "query")));
                }
            }
            return List.copyOf(queries);
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, e.getMessage());
        }
    }

    private static String searchText(JsonElement element, String field) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(field + " must be a string");
        }
        String value = element.getAsString().strip();
        if (value.length() > 256 || MusicMetaUtil.normalize(value).isEmpty()) {
            throw new IllegalArgumentException(field + " must contain searchable text and be at most 256 characters");
        }
        return value;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    public void lookupBeatmapset(@NotNull Context context) {
        if (context.queryParam("of") != null) {
            lookupBeatmapsetOfRefAsync(context);
        } else if (context.queryParam("m") != null) {
            lookupBeatmapsetOfMapAsync(context);
        } else {
            lookupBeatmapsetOfIdAsync(context);
        }
    }

    private @NonNull Beatmap convertToShort(BeatmapExtended beatmap) {
        final Beatmap e = new Beatmap();
        e.setBeatmapsetId(beatmap.getBeatmapsetId());
        e.setDifficultyRating(beatmap.getDifficultyRating());
        e.setId(beatmap.getId());
        e.setMode(beatmap.getMode());
        e.setStatus(beatmap.getStatus());
        e.setTopUserTagIds(beatmap.getTopUserTagIds());
        e.setTotalLength(beatmap.getTotalLength());
        e.setUserId(beatmap.getUserId());
        e.setVersion(beatmap.getVersion());
        return e;
    }

    private void lookupBeatmapsetFromCurrentRoom(@NonNull Context context) {
        final String auth = context.header(Headers.OSU_AUTHORIZATION);

        Long roomId = MultiplayerLookup.roomId(context.queryParam("room"));

        if (roomId == null && auth == null) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }

        context.future(() -> executor
                .enqueueAsync(() -> roomId == null ? OsuApi.getCurrentRoom(auth)
                        : OsuApi.getRoom(tokenManager.getTokenData(), roomId))
                .thenApply(MultiplayerLookup::currentItem)
                .thenCompose(item -> executor.enqueueAsync(() ->
                        OsuApi.getBeatmapsetFromBeatmap(tokenManager.getTokenData(), item.getBeatmapId())))
                .thenApply(beatmapset -> {
                    if (beatmapset == null) throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND);
                    return beatmapset;
                })
                .thenAccept(beatmapset -> context.status(200).result(
                        new Response(true, "Success", beatmapsetLookupData(beatmapset)).toString()
                )));
    }

    private void lookupBeatmapsetFromSomeScore(@NonNull Context context) {
        context.future(() -> router.scoreController.getScoreFromRefAsync(context)
                .thenCompose(score -> {
                    if (score == null) throw new ApiException(ErrorCode.NO_SCORE_FOUND);
                    return executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), score.getBeatmapset().getId()));
                })
                .thenAccept(beatmapset -> context.status(200).result(
                        new Response(true, "Success", beatmapsetLookupData(beatmapset)).toString()
                )));
    }

    private void lookupBeatmapsetOfMapAsync(@NotNull Context context) {
        final long m = requireLong(context, "m");
        context.future(() -> executor.enqueueAsync(() -> OsuApi.getBeatmapsetFromBeatmap(tokenManager.getTokenData(), m))
                .thenAccept(beatmapset -> context.status(200).result(
                        new Response(true, "Success", beatmapsetLookupData(beatmapset)).toString()
                )));
    }

    public void getBeatmapsetById(@NotNull Context context) {
        final long ms = requirePathLong(context, "beatmapsetId");
        final var verbosity = ResponseVerbosity.forJson(context);

        context.future(() -> executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), ms))
                .thenApply(beatmapset -> prepareBeatmapsetResponse(beatmapset, context))
                .thenCompose(beatmapset -> ImageResponse.respond(
                        context, beatmapset, verbosity::project, renderer::renderBeatmapset,
                        renderer.getRenderExecutor())));
    }

    private void lookupBeatmapsetOfIdAsync(@NotNull Context context) {
        final long ms = requireLong(context, "ms");
        context.future(() -> executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), ms))
                .thenAccept(beatmapset -> context.status(200).result(
                        new Response(true, "Success", beatmapsetLookupData(beatmapset)).toString()
                )));
    }

    private JsonObject beatmapsetLookupData(Beatmapset beatmapset) {
        if (beatmapset == null) throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND);

        beatmapset.getBeatmaps().sort(Comparator.comparingDouble(Beatmap::getDifficultyRating));
        final JsonObject data = new JsonObject();
        data.addProperty("beatmapset_id", beatmapset.getId());

        final JsonArray beatmapIds = new JsonArray();
        for (BeatmapExtended beatmap : beatmapset.getBeatmaps()) {
            beatmapIds.add(beatmap.getId());
        }

        data.add("beatmap_ids", beatmapIds);
        return data;
    }

    private void lookupBeatmapsetOfRefAsync(@NotNull Context context) {
        final String of = requireString(context, "of");
        if ("mp".equals(of)) {
            lookupBeatmapsetFromCurrentRoom(context);
        } else {
            lookupBeatmapsetFromSomeScore(context);
        }
    }

    private Beatmapset prepareBeatmapsetResponse(Beatmapset beatmapset, Context context) {
        if (beatmapset == null) throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND);
        beatmapset.getBeatmaps().sort(Comparator.comparingDouble(Beatmap::getDifficultyRating));
        context.header("X-Beatmapset-Id", beatmapset.getId().toString())
                .header("X-Beatmap-Ids", beatmapset.getBeatmaps().stream()
                        .map(BeatmapExtended::getId)
                        .map(String::valueOf)
                        .collect(Collectors.joining(",")))
                .header("X-Beatmap-Stars", beatmapset.getBeatmaps().stream()
                        .map(BeatmapExtended::getDifficultyRating)
                        .map(d -> String.format("%.2f", d))
                        .collect(Collectors.joining(",")));

        CacheService.tryCache(beatmapset);
        return beatmapset;
    }

    public void downloadBeatmapset(@NotNull Context context) {
        final long ms = requirePathLong(context, "beatmapsetId");
        context.future(() -> executor.enqueueAsync(() -> {
            context.contentType("application/zip");
            context.header("Content-Disposition", "attachment; filename=\"" + ms + ".osz\"");
            try {
                CacheService.extractBeatmapset(ms, context.outputStream());
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return null;
        }));
    }

    public void getBeatmapsetBg(@NotNull Context context) {
        final long ms = requirePathLong(context, "beatmapsetId");
        final boolean json = ImageResponse.wantsJson(context);
        context.future(() -> executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), ms))
                .thenAccept(beatmapset -> {
                    if (beatmapset == null) throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND);
                    context.header("X-Beatmapset-Id", beatmapset.getId().toString());
                    final String cover = beatmapset.getCovers().getCover();
                    if (json) {
                        putResult(context, java.util.Map.of("beatmapset_id", ms, "url", cover));
                        return;
                    }
                    try {
                        var connection = URI.create(cover).toURL().openConnection();
                        String contentType = connection.getContentType();
                        context.contentType(contentType == null ? "application/octet-stream" : contentType)
                                .result(connection.getInputStream());
                    } catch (IOException e) {
                        context.status(500).contentType("application/json").result(Response.error("Failed to parse bg url", ErrorCode.IMAGE_FETCH_FAILED).toString());
                    }
                }));
    }

    private static String normalizeSearchOption(String value, Set<String> allowed, String name) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Invalid " + name + ": " + value);
        }
        return normalized;
    }

    public void searchBeatmapset(@NotNull Context context) {
        final String query = requireString(context, "q");
        final String rawStatus = context.queryParam("status") != null
                ? context.queryParam("status")
                : context.queryParam("s");
        final String status = normalizeSearchOption(rawStatus, SEARCH_STATUSES, "status");
        final String sort = normalizeSearchOption(context.queryParam("sort"), SEARCH_SORTS, "sort");

        context.future(() -> executor.enqueueAsync(() -> OsuApi.searchBeatmapset(tokenManager.getTokenData(), query, status, sort))
                .thenApply(result -> {
                    SetMetaStore.upsertBeatmapset(result);
                    if (result == null || result.isEmpty()) throw new ApiException(ErrorCode.NO_BEATMAPSET_FOUND);
                    final List<SearchResultItem> list = result.stream().map(SearchResultItem::fromBeatmapset).toList();
                    final var ids = list.stream().map(SearchResultItem::beatmapsetId).map(String::valueOf).toList();
                    context.header("X-Beatmapset-Ids", String.join(",", ids));
                    return list;
                })
                .thenAccept(
                        result -> context.status(200).result(
                                new Response(true, "Query successful", GSON.toJsonTree(result)).toString()
                        )
                ));
    }

    public void getBeatmapsets(@NotNull Context context) {
        final JsonElement body = JsonParser.parseString(context.body());
        final var idArr = body.getAsJsonObject().getAsJsonArray("ids");

        if (idArr == null || idArr.isEmpty()) {
            context.status(400).result(Response.error("Missing 'ids' array in request body", ErrorCode.ILLEGAL_ARGUMENT).toString());
            return;
        }

        context.future(() -> {
            List<CompletableFuture<Beatmapset>> beatmapsetFutures = new ArrayList<>(idArr.size());
            for (JsonElement jsonElement : idArr) {
                final long id = jsonElement.getAsLong();
                beatmapsetFutures.add(
                        CompletableFuture.supplyAsync(
                                () -> CacheService.getBeatmapsetJsonCache(id)
                                        .orElseGet(() -> {
                                            Beatmapset fetched = OsuApi.getBeatmapset(tokenManager.getTokenData(), id);
                                            if (fetched != null) CacheService.tryCache(fetched);
                                            return fetched;
                                        })
                        )
                );
            }

            return CompletableFuture.allOf(beatmapsetFutures.toArray(new CompletableFuture[0]))
                    .thenApply(_ -> {
                        JsonArray resultArr = new JsonArray();
                        for (var future : beatmapsetFutures) {
                            try {
                                final Beatmapset beatmapset = future.join();
                                if (beatmapset == null) {
                                    continue;
                                }

                                final List<Beatmap> beatmaps = new ArrayList<>(beatmapset.getBeatmaps().size());
                                for (BeatmapExtended beatmap : beatmapset.getBeatmaps()) {
                                    final Beatmap e = convertToShort(beatmap);
                                    beatmaps.add(e);
                                }

                                beatmapset.setConverts(null);
                                beatmapset.setRecentFavourites(null);
                                beatmapset.setRelatedUsers(null);

                                final var obj = GSON.toJsonTree(beatmapset).getAsJsonObject();
                                obj.add("beatmaps", GSON.toJsonTree(beatmaps));

                                resultArr.add(obj);
                            } catch (CompletionException e) {
                                if (e.getCause() instanceof ApiException apiEx) {
                                    if (apiEx.getErrorCode() == ErrorCode.NO_BEATMAPSET_FOUND || apiEx.getErrorCode() == ErrorCode.BEATMAPSET_FETCH_FAILED) {
                                        LOG.warn("Beatmapset not found for one of the requested ids: {}", apiEx.getMessage());
                                    }
                                }
                                LOG.error("Error fetching beatmapset data", e);
                            }
                        }
                        return resultArr;
                    }).thenAccept(usersArr -> context.status(200).result(new Response(true, "Success", usersArr).toString()));
        });
    }

    public void searchBeatmapsetBatch(@NotNull Context context) {
        final List<SearchQuery> queries = parseSearchQueries(context.body());
        context.future(() -> CompletableFuture.supplyAsync(() -> {
            List<MusicMatchService.Result> results = new ArrayList<>(queries.size());
            for (SearchQuery query : queries) {
                if (query instanceof SearchQuery.Meta meta) {
                    results.add(MusicMatchService.match(meta.getTitle(), meta.getArtist()));
                } else if (query instanceof SearchQuery.Literal literal) {
                    results.add(MusicMatchService.match(literal.getQuery(), null));
                }
            }
            return results;
        }).thenAccept(results -> context.status(200).result(
                new Response(true, "Query successful", GSON.toJsonTree(results)).toString())));
    }

    public void cacheBeatmapsetMeta(@NotNull Context ctx) {
        final List<String> queries = parseSearchQueries(ctx.body()).stream()
                .map(query -> {
                    if (query instanceof SearchQuery.Meta meta) {
                        return MusicMetaUtil.baseTitle(meta.title);
                    } else if (query instanceof SearchQuery.Literal literal) {
                        return literal.getQuery();
                    }
                    return null;
                })
                .filter(Objects::nonNull)
                .toList();
        queryQueue.addAll(queries);
        putResult(ctx, "count", queries.size());
    }

    public static class SearchQuery {
        private SearchQuery() {
        }

        @Data
        @EqualsAndHashCode(callSuper = true)
        public static class Literal extends SearchQuery {
            private final String query;
        }

        @Data
        @EqualsAndHashCode(callSuper = true)
        public static class Meta extends SearchQuery {
            private final String title;
            private final String artist;
        }
    }
}
