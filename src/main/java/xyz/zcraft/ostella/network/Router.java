package xyz.zcraft.ostella.network;

import com.google.gson.*;
import io.javalin.http.Context;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.NotNull;
import xyz.zcraft.ostella.api.OsuApi;
import xyz.zcraft.ostella.cache.CacheControlRequest;
import xyz.zcraft.ostella.cache.CacheControlResult;
import xyz.zcraft.ostella.config.AppConfig;
import xyz.zcraft.ostella.config.PpCalculatorConfig;
import xyz.zcraft.ostella.data.score.ScoreId;
import xyz.zcraft.ostella.db.SetMetaStore;
import xyz.zcraft.ostella.exception.ApiException;
import xyz.zcraft.ostella.network.controller.*;
import xyz.zcraft.ostella.service.*;
import xyz.zcraft.ostella.util.RequestUtil;
import xyz.zcraft.ostella.util.TokenManager;
import xyz.zcraft.ostella.util.VersionInfo;
import xyz.zcraft.osu.model.BeatmapExtended;
import xyz.zcraft.osu.model.Beatmapset;
import xyz.zcraft.osu.model.Mod;
import xyz.zcraft.osu.model.Score;
import xyz.zcraft.osu.parser.BeatmapParser;
import xyz.zcraft.osu.parser.OsuParser;
import xyz.zcraft.osu.parser.data.beatmap.OsuBeatmap;
import xyz.zcraft.osu.parser.exception.AnalyzeException;
import xyz.zcraft.osu.parser.exception.ParseException;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public class Router implements Closeable {
    static final Logger LOG = LogManager.getLogger(Router.class);
    public final RenderService renderer;
    public final AsyncService executor;
    public final xyz.zcraft.ostella.service.AutoCacheService autoCache;
    public final TokenManager tokenManager;
    public final ReplayService replayService;
    public final AppConfig conf;
    public final ReplayController replayController;
    public final ScoreController scoreController;
    public final xyz.zcraft.ostella.whatif.WhatIfService whatIf;
    final Gson GSON = new Gson();
    final BeatmapController beatmapController;
    final BeatmapsetController beatmapsetController;
    final LeaderboardController leaderboardController;
    final AnalyzeController analyzeController;
    final MultiplayerController multiplayerController;
    final UserController userController;
    final AddPpController addPpController;
    final WhatIfController whatIfController;
    private final HashMap<String, PpCalculatorService> ppCalculatorServices;

    public Router(AppConfig conf, TokenManager tokenManager) throws IOException {
        this.conf = conf;
        this.tokenManager = tokenManager;
        this.executor = new AsyncService(
                conf.ostella().requestPerSecond(),
                conf.ostella().replayRequestIntervalMillis(),
                conf.ostella().replayMaxConcurrent());

        CacheService.initialize(this.executor);
        this.autoCache = new xyz.zcraft.ostella.service.AutoCacheService(executor, tokenManager);

        this.renderer = new RenderService(conf.ostella().renderWorkers());

        this.whatIf = xyz.zcraft.ostella.whatif.WhatIfService.create(tokenManager, executor);
        this.whatIfController = new WhatIfController(whatIf);

        this.beatmapController = new BeatmapController(this);
        this.scoreController = new ScoreController(this);
        this.beatmapsetController = new BeatmapsetController(this);
        this.leaderboardController = new LeaderboardController(this);
        this.analyzeController = new AnalyzeController(this);
        this.multiplayerController = new MultiplayerController(this);
        this.userController = new UserController(this);
        this.addPpController = new AddPpController(this);

        this.replayService = new ReplayService(conf);
        this.replayController = new ReplayController(this);

        this.ppCalculatorServices = new HashMap<>();

        Set<Integer> ids = new HashSet<>();
        for (PpCalculatorConfig ppCalculator : conf.ppCalculators()) {
            if (!ids.add(ppCalculator.id()) || ppCalculatorServices.containsKey(ppCalculator.name())) {
                throw new IllegalArgumentException("Duplicate PP calculator id or name: " + ppCalculator.name());
            }
            ppCalculatorServices.put(ppCalculator.name(), new PpCalculatorService(ppCalculator, conf.osu()));
        }

        LOG.info("Router created");
    }

    void listPpCalculators(Context ctx) {
        record Calculator(int id, String name, String description, String date, String commit) {
        }
        RequestUtil.putResult(ctx, conf.ppCalculators().stream()
                .map(p -> new Calculator(p.id(), p.name(), p.description(), p.date(), p.commit())).toList());
    }

    public Calculators calculators(Context ctx) {
        var target = calculator(RequestUtil.requireString(ctx, "version"));
        String baseName = ctx.queryParam("baseVersion");
        var base = baseName == null ? null : calculator(baseName);
        if (base != null && base.getId() >= target.getId()) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Base calculator id must be smaller than target id");
        }
        return new Calculators(base, target);
    }

    private PpCalculatorService calculator(String name) {
        var calculator = ppCalculatorServices.get(name);
        if (calculator == null) {
            throw new ApiException(ErrorCode.ILLEGAL_ARGUMENT, "Calculator '%s' not found".formatted(name));
        }
        return calculator;
    }

    public record Calculators(PpCalculatorService base, PpCalculatorService target) {
        public String label() {
            return base == null ? target.getName() : base.getName() + " → " + target.getName();
        }
    }

    public static void ensurePp(Score score) {
        if (score.getPp() == null) {
            Long beatmapId;
            if ((beatmapId = score.getBeatmapId()) == null) {
                beatmapId = score.getBeatmap().getId();
            }
            try {
                final Path beatmapPath = CacheService.getBeatmapPath(beatmapId);
                final OsuBeatmap osuBeatmap = BeatmapParser.parseBeatmap(beatmapPath);
                ensurePp(score, osuBeatmap);
            } catch (ParseException e) {
                LOG.error("Failed to estimate pp for score id: {}", score.getId(), e);
            }
        }

        CacheService.tryCache(score);
    }

    public static void ensurePp(Score score, OsuBeatmap osuBeatmap) {
        if (score.getPp() == null) {
            try {
                score.setPp(OsuParser.estimatePp(score, osuBeatmap));
            } catch (AnalyzeException e) {
                LOG.error("Failed to estimate pp for score id: {}", score.getId(), e);
            }
        }
    }

    public Path getReplayBlocking(Long id) {
        return executor.enqueueAsync(() -> {
            try {
                return CacheService.getReplayBlocking(tokenManager.getTokenData(), id);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }).join();
    }

    protected void getServerStatus(@NotNull Context context) {
        final int onlineWorkers = replayService.probeWorkers().size();
        final int configuredWorkers = conf.replayRender().workers().size();
        context.future(() -> executor
                .enqueueAsync(() -> OsuApi.isOsuApiHealthy(tokenManager.getTokenData()))
                .thenAccept(r -> context.status(200)
                        .result(new Response(
                                true,
                                "Server is running!",
                                GSON.toJsonTree(Map.of(
                                        "ostella", true,
                                        "ostella_version", VersionInfo.getVersion(),
                                        "all_render_workers", configuredWorkers,
                                        "online_render_workers", onlineWorkers,
                                        "osu_api", r
                                ))).toString())));

    }

    public void controlCache(@NotNull Context context) {
        CacheControlRequest request;
        try {
            request = GSON.fromJson(context.body(), CacheControlRequest.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid cache control body", e);
        }
        context.contentType("application/json").result(GSON.toJson(controlCache(request)));
    }

    public CacheControlResult controlCache(CacheControlRequest request) {
        boolean fetch = request != null && "FETCH".equalsIgnoreCase(request.operation());
        CacheControlResult local = fetch
                ? CacheService.fetch(request, tokenManager.getTokenData())
                : CacheService.control(request);
        if (List.of("BEATMAP-JSON", "BEATMAPSET-JSON").contains(local.type())) return local;
        List<CacheControlResult.CacheNodeResult> nodes = new ArrayList<>(local.nodes());
        Path fetchedPath = fetch && !local.nodes().isEmpty()
                && List.of("FETCHED", "PRESENT").contains(local.nodes().getFirst().status())
                ? CacheService.existingCachePath(request.type(), request.id())
                : null;
        nodes.addAll(fetch
                ? replayService.fetchCacheWorkers(request, fetchedPath)
                : replayService.controlCacheWorkers(request));
        return new CacheControlResult(local.operation(), local.type(), local.id(), nodes);
    }

    protected void getDaily(@NotNull Context context) {
        context.future(() -> executor.enqueueAsync(() -> OsuApi.getRooms(tokenManager.getTokenData()))
                .thenApply(rooms -> {
                    if (rooms == null || rooms.isEmpty()) {
                        throw new ApiException(ErrorCode.NO_ROOM_FOUND, "No rooms found");
                    }
                    return rooms.stream().filter(room -> Objects.equals(room.getCategory(), "daily_challenge")).findFirst()
                            .orElseThrow(() -> new ApiException(ErrorCode.NO_ROOM_FOUND, "Daily challenge room not found!"));
                })
                .thenApply(room -> {
                    final BeatmapExtended beatmap = room.getCurrentPlaylistItem().getBeatmap();

                    JsonObject data = new JsonObject();
                    data.addProperty("name", room.getName());
                    data.addProperty("participant_count", room.getParticipantCount());
                    data.addProperty("title", beatmap.getBeatmapset().getTitle());
                    data.addProperty("difficulty_rating", beatmap.getDifficultyRating());
                    data.addProperty("version", beatmap.getVersion());

                    StringBuilder modStr = new StringBuilder();
                    for (Mod mod : room.getCurrentPlaylistItem().getRequiredMods()) {
                        modStr.append(mod.getAcronym()).append(" ");
                    }

                    data.addProperty("required_mods", modStr.toString().trim());
                    return data;
                })
                .thenAccept(data -> context.status(200).result(new Response(true, "Success", data).toString())));
    }

    @Override
    public void close() {
        beatmapsetController.close();
        ppCalculatorServices.values().forEach(PpCalculatorService::close);
        whatIf.close();
        autoCache.close();
        executor.close();
        renderer.close();
        replayService.close();
    }

    public JsonArray getScoresArr(List<Score> scores) {
        JsonArray scoresArr = new JsonArray();
        for (Score score : scores) {
            JsonObject scoreObj = new JsonObject();
            scoreObj.addProperty("username", score.getUser().getUsername());
            scoreObj.addProperty("rank", score.getRank());
            scoreObj.addProperty("accuracy", score.getAccuracy());
            scoreObj.addProperty("pp", String.format("%.2fpp", score.getPp()));
            scoreObj.addProperty("id", ScoreId.format(score));
            scoresArr.add(scoreObj);
        }
        return scoresArr;
    }

    public void enrichScoreFields(List<Score> scores, boolean override) {
        for (Score score : scores) {
            if (score.getBeatmap() == null || override) {
                score.setBeatmap(CacheService.getBeatmapJsonCache(score.getBeatmapId()).orElseGet(
                        () -> {
                            var beatmap = executor.enqueueAsync(() -> OsuApi.getBeatmap(tokenManager.getTokenData(), score.getBeatmapId())).join();
                            CacheService.tryCache(beatmap);
                            return beatmap;
                        }
                ));
            }

            if ((score.getBeatmapset() == null || override) && score.getBeatmap() != null) {
                score.setBeatmapset(CacheService.getBeatmapsetJsonCache(score.getBeatmap().getBeatmapsetId()).orElseGet(
                        () -> {
                            var beatmapset = executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), score.getBeatmap().getBeatmapsetId())).join();
                            CacheService.tryCache(beatmapset);
                            return beatmapset;
                        }
                ));
            }
        }
    }

    public CompletableFuture<Score> getScore(long id) {
        try {
            final Optional<Score> scoreJsonCache = CacheService.getScoreJsonCache(id);

            if (scoreJsonCache.isPresent()) {
                LOG.debug("Score {} found in cache", id);
                return CompletableFuture.completedFuture(scoreJsonCache.get());
            }
        } catch (IOException e) {
            LOG.warn("Failed to get score from cache for score id {}: {}", id, e.getMessage());
        }

        if (ScoreId.isLocal(id)) {
            return CompletableFuture.completedFuture(null);
        }

        return executor.enqueueAsync(() -> OsuApi.getScore(tokenManager.getTokenData(), id))
                .thenApply(s -> {
                    Optional.ofNullable(s)
                            .map(Score::getBeatmapset)
                            .map(List::of)
                            .ifPresent(SetMetaStore::upsertBeatmapset);
                    return s;
                });
    }

    public void renderCustomTemplate(@NotNull Context context) {
        final String templateName = context.pathParam("templateName");

        final JsonObject data = JsonParser.parseString(context.body()).getAsJsonObject();

        final HashMap<String, CompletableFuture<Object>> variablesFuture = new HashMap<>();

        final JsonElement score = data.remove("@score");
        if (score != null) {
            final long scoreId = ScoreId.parse(score.getAsString());
            variablesFuture.put(
                    "score",
                    getScore(scoreId).thenApply(value -> value)
            );
        }

        final JsonElement user = data.remove("@user");
        if (user != null) {
            final long userId = user.getAsLong();
            variablesFuture.put(
                    "user",
                    executor.enqueueAsync(() -> OsuApi.getUser(tokenManager.getTokenData(), userId))
            );
        }

        final JsonElement beatmap = data.remove("@beatmap");
        if (beatmap != null) {
            final long beatmapId = beatmap.getAsLong();
            variablesFuture.put(
                    "beatmap",
                    executor.enqueueAsync(() -> OsuApi.getBeatmap(tokenManager.getTokenData(), beatmapId))
            );
        }

        final JsonElement beatmapset = data.remove("@beatmapset");
        if (beatmapset != null) {
            final long beatmapsetId = beatmapset.getAsLong();
            variablesFuture.put(
                    "beatmapset",
                    executor.enqueueAsync(() -> OsuApi.getBeatmapset(tokenManager.getTokenData(), beatmapsetId))
            );
        }

        data.entrySet().forEach(entry -> {
            final String key = entry.getKey();
            final JsonElement value = entry.getValue();
            final Object obj;
            if (value == null || value.isJsonNull()) {
                obj = null;
            } else if (value.isJsonArray()) {
                obj = value.getAsJsonArray();
            } else if (value.isJsonObject()) {
                obj = value.getAsJsonObject();
            } else {
                final JsonPrimitive prim = value.getAsJsonPrimitive();
                if (prim.isBoolean()) {
                    obj = prim.getAsBoolean();
                } else if (prim.isNumber()) {
                    obj = prim.getAsNumber();
                } else {
                    obj = prim.getAsString();
                }
            }
            variablesFuture.put(key, CompletableFuture.completedFuture(obj));
        });

        context.future(() -> CompletableFuture.allOf(variablesFuture.values().toArray(new CompletableFuture[0]))
                .thenApply(_ -> {
                    HashMap<String, Object> variables = new HashMap<>();
                    for (Map.Entry<String, CompletableFuture<Object>> entry : variablesFuture.entrySet()) {
                        try {
                            variables.put(entry.getKey(), entry.getValue().get());
                        } catch (Exception e) {
                            throw new RuntimeException("Failed to get variable " + entry.getKey(), e);
                        }
                    }
                    return variables;
                })
                .thenCompose(variables -> ImageResponse.respond(context, variables,
                        values -> renderer.renderCustomTemplate(templateName, values), renderer.getRenderExecutor()))
        );
    }

    public Score fillBeatmaps(Score score) {
        score.setBeatmap(
                CacheService.getBeatmapJsonCache(score.getBeatmapId())
                        .orElseGet(() -> {
                            final BeatmapExtended beatmap = OsuApi.getBeatmap(tokenManager.getTokenData(), score.getBeatmapId());
                            CacheService.tryCache(beatmap);
                            return beatmap;
                        })
        );

        if (score.getBeatmap() != null) {
            score.setBeatmapset(
                    CacheService.getBeatmapsetJsonCache(score.getBeatmap().getBeatmapsetId())
                            .orElseGet(() -> {
                                final Beatmapset beatmapset = OsuApi.getBeatmapset(tokenManager.getTokenData(), score.getBeatmap().getBeatmapsetId());
                                CacheService.tryCache(beatmapset);
                                return beatmapset;
                            })
            );
        }

        return score;
    }
}
